import AppKit
import DownloadCore
import Security
import SwiftUI
import WebKit

enum LoginIssue: LocalizedError {
    case dismissed, storage
    var errorDescription: String? {
        switch self {
        case .dismissed: return "已取消网站登录，可以稍后重试。"
        case .storage: return "无法访问本机钥匙串中的网站登录，请检查钥匙串后重试。"
        }
    }
}

@MainActor protocol SiteLoginPresenting: AnyObject {
    var site: LoginSite { get }
    func show()
    func close()
}

@MainActor final class SiteLogins: ObservableObject {
    typealias WindowFactory = (LoginSite, @escaping (String) throws -> Void, @escaping () -> Void) -> any SiteLoginPresenting
    @Published private(set) var authorized: Set<LoginSite>
    private var isolatedCookies: [LoginSite: String]?
    private let makeWindow: WindowFactory

    init(isolatedWindow: WindowFactory? = nil) {
        let isolated = AppTools.testDataDirectory != nil || isolatedWindow != nil
        isolatedCookies = isolated ? [:] : nil
        authorized = isolated ? [] : Set((AppTools.preferences?.stringArray(forKey: "authorizedSites") ?? []).compactMap(LoginSite.init(rawValue:)))
        makeWindow = isolatedWindow ?? { SiteLoginWindow(site: $0, save: $1, dismiss: $2) }
    }
    private struct Waiter {
        let id: UUID
        let site: LoginSite
        let continuation: CheckedContinuation<String, Error>
    }
    private var waiters: [Waiter] = []
    private var login: (any SiteLoginPresenting)?
    private var promptID: UUID?

    private func key(_ site: LoginSite) -> [String: Any] {
        [kSecClass as String: kSecClassGenericPassword,
         kSecAttrService as String: "com.featherdownloader.app.site-login",
         kSecAttrAccount as String: site.rawValue]
    }

    func saved(_ site: LoginSite) throws -> String? {
        guard authorized.contains(site) else { return nil }
        if let isolatedCookies { return isolatedCookies[site].flatMap { try? site.scopedCookies($0) } }
        var query = key(site)
        query[kSecReturnData as String] = true
        var result: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess, let data = result as? Data, let text = String(data: data, encoding: .utf8) else { throw LoginIssue.storage }
        // Expired cookies give the user a fresh login prompt.
        return try? site.scopedCookies(text)
    }

    private func save(_ text: String, site: LoginSite) throws {
        if isolatedCookies != nil {
            isolatedCookies?[site] = text
            authorized.insert(site)
            return
        }
        let data = Data(text.utf8)
        let key = key(site)
        let values = [kSecValueData as String: data]
        var status = SecItemUpdate(key as CFDictionary, values as CFDictionary)
        if status == errSecItemNotFound {
            var item = key
            item[kSecValueData as String] = data
            item[kSecAttrAccessible as String] = kSecAttrAccessibleWhenUnlockedThisDeviceOnly
            status = SecItemAdd(item as CFDictionary, nil)
        }
        guard status == errSecSuccess else { throw LoginIssue.storage }
        authorized.insert(site)
        persistSites()
    }

    func forget(_ site: LoginSite) throws {
        if isolatedCookies != nil {
            isolatedCookies?.removeValue(forKey: site)
            authorized.remove(site)
            return
        }
        let status = SecItemDelete(key(site) as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else { throw LoginIssue.storage }
        authorized.remove(site)
        persistSites()
    }

    private func persistSites() {
        AppTools.preferences?.set(authorized.map(\.rawValue).sorted(), forKey: "authorizedSites")
    }

    func request(_ site: LoginSite, replacing previous: String?) async throws -> String {
        try Task.checkCancellation()
        // A concurrent task may have completed the site's login since our original attempt.
        if let current = try saved(site), current != previous { return current }
        let id = UUID()
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                waiters.append(Waiter(id: id, site: site, continuation: continuation))
                showNext()
            }
        } onCancel: { Task { @MainActor [weak self] in self?.cancel(id) } }
    }

    private func cancel(_ id: UUID) {
        guard let index = waiters.firstIndex(where: { $0.id == id }) else { return }
        let waiter = waiters.remove(at: index)
        waiter.continuation.resume(throwing: CancellationError())
        if let login, !waiters.contains(where: { $0.site == login.site }) {
            self.login = nil
            promptID = nil
            login.close()
        }
        showNext()
    }

    private func showNext() {
        guard login == nil, let site = waiters.first?.site else { return }
        let id = UUID()
        promptID = id
        let window = makeWindow(site, { [weak self] text in
            guard let self, self.promptID == id else { throw CancellationError() }
            let scoped = try site.scopedCookies(text)
            try self.save(scoped, site: site)
            self.finish(site, result: .success(scoped))
        }, { [weak self] in
            guard let self, self.promptID == id else { return }
            self.finish(site, result: .failure(LoginIssue.dismissed))
        })
        login = window
        window.show()
    }

    private func finish(_ site: LoginSite, result: Result<String, Error>) {
        guard let window = login, window.site == site else { return }
        login = nil
        promptID = nil
        let matching = waiters.filter { $0.site == site }
        waiters.removeAll { $0.site == site }
        window.close()
        for waiter in matching { waiter.continuation.resume(with: result) }
        showNext()
    }

    func importFile(for site: LoginSite) throws {
        guard let text = try Self.selectFile() else { return }
        let scoped = try site.scopedCookies(text)
        try save(scoped, site: site)
        if login?.site == site { finish(site, result: .success(scoped)) }
    }

    static func selectFile() throws -> String? {
        let panel = NSOpenPanel()
        panel.title = "选择该网站的 Netscape 格式 Cookie 文件"
        panel.allowsMultipleSelection = false
        guard panel.runModal() == .OK, let url = panel.url else { return nil }
        guard let size = try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize,
              size <= 16 * 1024 * 1024,
              let text = try? String(contentsOf: url, encoding: .utf8),
              text.prefix(1024).contains("HTTP Cookie File") else { throw DownloadError.invalidCookieFile }
        return text
    }
}

@MainActor private final class SiteLoginWindow: NSObject, SiteLoginPresenting, NSWindowDelegate, WKNavigationDelegate, WKUIDelegate {
    let site: LoginSite
    let web: WKWebView
    private let window: NSWindow
    private let hint = NSTextField(labelWithString: "")
    private let save: (String) throws -> Void
    private let dismiss: () -> Void
    private var active = true

    init(site: LoginSite, save: @escaping (String) throws -> Void, dismiss: @escaping () -> Void) {
        self.site = site
        self.save = save
        self.dismiss = dismiss
        let config = WKWebViewConfiguration()
        config.websiteDataStore = .nonPersistent()
        config.mediaTypesRequiringUserActionForPlayback = .all
        config.preferences.javaScriptCanOpenWindowsAutomatically = false
        web = WKWebView(frame: .zero, configuration: config)
        window = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 900, height: 660),
                          styleMask: [.titled, .closable, .resizable], backing: .buffered, defer: false)
        super.init()
        window.title = "登录" + site.name
        window.isReleasedWhenClosed = false
        window.minSize = NSSize(width: 660, height: 420)
        window.delegate = self
        web.navigationDelegate = self
        web.uiDelegate = self
        let done = NSButton(title: "登录后继续", target: self, action: #selector(confirm))
        let file = NSButton(title: "导入该网站的 Cookie 文件…", target: self, action: #selector(importFile))
        let cancel = NSButton(title: "取消", target: self, action: #selector(cancel))
        let buttons = NSStackView(views: [file, cancel, done])
        let content = NSStackView(views: [web, hint, buttons])
        content.orientation = .vertical
        content.edgeInsets = NSEdgeInsets(top: 8, left: 12, bottom: 12, right: 12)
        content.spacing = 8
        hint.stringValue = "在" + site.name + "官网完成登录，然后点击「登录后继续」。该站登录将保存在本机钥匙串。"
        hint.lineBreakMode = .byWordWrapping
        hint.maximumNumberOfLines = 2
        window.contentView = content
        web.widthAnchor.constraint(equalTo: content.widthAnchor, constant: -24).isActive = true
        window.center()
    }

    func show() {
        window.makeKeyAndOrderFront(nil)
        web.load(URLRequest(url: site.home))
    }

    func close() {
        let shouldClose = active
        active = false
        window.delegate = nil
        web.stopLoading()
        if shouldClose { window.close() }
    }

    func windowWillClose(_ notification: Notification) {
        guard active else { return }
        active = false
        dismiss()
    }
    @objc private func cancel() { dismiss() }

    @objc private func importFile() {
        do { if let text = try SiteLogins.selectFile() { try save(text) } }
        catch { hint.stringValue = error.localizedDescription }
    }

    @objc private func confirm() {
        Task { @MainActor [weak self] in
            guard let self else { return }
            let cookies = await web.configuration.websiteDataStore.httpCookieStore.allCookies()
            guard active else { return }
            let rows = cookies.compactMap { cookie -> String? in
                let domain = cookie.domain
                let bare = domain.hasPrefix(".") ? String(domain.dropFirst()) : domain
                guard self.site.owns(domain: bare) else { return nil }
                let fields = [(cookie.isHTTPOnly ? "#HttpOnly_" : "") + domain, domain.hasPrefix(".") ? "TRUE" : "FALSE",
                              cookie.path, cookie.isSecure ? "TRUE" : "FALSE",
                              String(Int64(cookie.expiresDate?.timeIntervalSince1970 ?? 0)), cookie.name, cookie.value]
                guard fields.allSatisfy({ $0.rangeOfCharacter(from: .controlCharacters) == nil }) else { return nil }
                return fields.joined(separator: "\t")
            }
            do { try save(rows.joined(separator: "\n")) }
            catch { hint.stringValue = error.localizedDescription }
        }
    }

    func webView(_ webView: WKWebView, decidePolicyFor navigationAction: WKNavigationAction,
                 decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
        guard let url = navigationAction.request.url, url.scheme == "https" || url.absoluteString == "about:blank" else {
            decisionHandler(.cancel); return
        }
        if navigationAction.targetFrame?.isMainFrame != false, !site.allowsLoginNavigation(url) {
            hint.stringValue = "此登录方式需要跳转到其他网站。可在自己的浏览器登录后，导入该站点的 Cookie 文件。"
            decisionHandler(.cancel); return
        }
        decisionHandler(.allow)
    }

    func webView(_ webView: WKWebView, createWebViewWith configuration: WKWebViewConfiguration,
                 for navigationAction: WKNavigationAction, windowFeatures: WKWindowFeatures) -> WKWebView? {
        if let url = navigationAction.request.url, site.allowsLoginNavigation(url) { webView.load(navigationAction.request) }
        return nil
    }

    func webView(_ webView: WKWebView, decidePolicyFor navigationResponse: WKNavigationResponse,
                 decisionHandler: @escaping (WKNavigationResponsePolicy) -> Void) {
        let allowed = !navigationResponse.isForMainFrame || navigationResponse.response.url.map(site.allowsLoginNavigation) == true
        decisionHandler(allowed && navigationResponse.canShowMIMEType ? .allow : .cancel)
    }

    func webView(_ webView: WKWebView, didCommit navigation: WKNavigation!) {
        if let host = webView.url?.host { window.title = site.name + " · " + host }
    }
}

@MainActor private final class SiteLoginSelection: ObservableObject {
    @Published var site: LoginSite = .bilibili
    @Published var error: String?
}

struct SiteLoginSettings: View {
    @ObservedObject var logins: SiteLogins
    let currentSite: LoginSite?
    @StateObject private var selection = SiteLoginSelection()
    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            Label("网站登录", systemImage: "person.crop.circle").font(.system(size: 13, weight: .semibold))
            Text("公开链接直接下载。网站明确要求登录时，飞羽会使用该站已保存的登录，首次使用时打开官网。")
                .font(.system(size: 12)).foregroundStyle(.secondary)
            HStack {
                Picker("网站", selection: $selection.site) {
                    ForEach(sites) { Text($0.name).tag($0) }
                }.fixedSize()
                Text(logins.authorized.contains(selection.site) ? "已保存登录" : "尚未保存").font(.caption).foregroundStyle(.secondary)
                Spacer()
                Button("导入文件…") {
                    do { try logins.importFile(for: selection.site); selection.error = nil }
                    catch { selection.error = error.localizedDescription }
                }
                Button("忘记登录") {
                    do { try logins.forget(selection.site); selection.error = nil }
                    catch { selection.error = error.localizedDescription }
                }.disabled(!logins.authorized.contains(selection.site))
            }
            if let error = selection.error { Text(error).foregroundStyle(.red).font(.caption) }
        }.onAppear { if let currentSite { selection.site = currentSite } }
    }

    private var sites: [LoginSite] {
        let others = logins.authorized.union([selection.site] + [currentSite].compactMap { $0 }).subtracting(LoginSite.allCases)
        return LoginSite.allCases + others.sorted { $0.name < $1.name }
    }
}
