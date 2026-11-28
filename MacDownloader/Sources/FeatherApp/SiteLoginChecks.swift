import DownloadCore
import AppKit
import Foundation
import WebKit

@MainActor private final class FixtureLoginWindow: SiteLoginPresenting {
    let site: LoginSite
    let save: (String) throws -> Void
    let dismiss: () -> Void
    init(site: LoginSite, save: @escaping (String) throws -> Void, dismiss: @escaping () -> Void) {
        self.site = site; self.save = save; self.dismiss = dismiss
    }
    private(set) var url: URL?
    func show(url: URL) { self.url = url }
    func close() {}
}

private actor LoginFixtureEngine: DownloadServing {
    struct Call: Equatable {
        let stage: String
        let url: URL
        let site: LoginSite?
    }
    private(set) var calls: [Call] = []
    var accepted: String = "alpha"
    func expire() { accepted = "beta" }
    func resetCalls() { calls = [] }
    private func record(_ stage: String, url: URL, auth: CookieSource) {
        if case .site(let site, _) = auth { calls.append(Call(stage: stage, url: url, site: site)) }
        else { calls.append(Call(stage: stage, url: url, site: nil)) }
    }
    func resolve(shareText: String, authentication: CookieSource) async throws -> VideoMetadata {
        guard let url = ShareLinkParser.urls(in: shareText).first else { throw DownloadError.noURL }
        record("preview", url: url, auth: authentication)
        if LoginSite.isXPost(url) {
            if url.lastPathComponent == "456" || url.lastPathComponent == "457" {
                guard case .site(.x, _) = authentication else { throw DownloadError.xGuestUnavailable }
                if url.lastPathComponent == "457" { throw DownloadError.xAccountUnavailable }
                return VideoMetadata(id: url.lastPathComponent, sourceURL: url, title: "Visible X fixture")
            }
            let error = DownloadError.processFailed(1, "ERROR: [twitter] fixture: No video could be found in this tweet")
            guard case .site(.x, let rows) = authentication, rows.contains("\tx-account\n"), url.lastPathComponent != "999" else { throw error }
        } else if !url.lastPathComponent.hasPrefix("public") {
            guard case .site(.bilibili, let rows) = authentication, rows.contains("\t" + accepted + "\n") else {
                throw DownloadError.processFailed(1, "Login required")
            }
        }
        return VideoMetadata(id: url.lastPathComponent, sourceURL: url, title: "Offline site login")
    }
    func download(metadata: VideoMetadata, quality: DownloadQuality, directory: URL, authentication: CookieSource,
                  onProgress: @escaping @Sendable (DownloadProgress) -> Void) async throws -> DownloadResult {
        record("download", url: metadata.sourceURL, auth: authentication)
        let file = directory.appendingPathComponent(metadata.id + ".mp4")
        try Data("fixture".utf8).write(to: file)
        return DownloadResult(fileURL: file)
    }
}

@MainActor enum SiteLoginChecks {
    // Optional acceptance check. Use a disposable profile and a caller-supplied post so a real
    // link never ships in a fixture. Stop at the official login window without entering an account.
    static func checkLiveGuestPost(_ text: String, in directory: URL) async throws -> [String: Bool] {
        guard AppTools.testDataDirectory != nil, let post = URL(string: text), LoginSite.isXPost(post) else { throw DownloadError.noURL }
        let model = ApplicationModel(historyFile: directory.appendingPathComponent("live-x-task.json"))
        model.destination = directory.appendingPathComponent("live-x-downloads")
        model.shareText = post.absoluteString
        model.enqueueInput()
        let taskID = model.items[0].id
        var loginWindow: NSWindow?
        for _ in 0..<900 {
            if let window = NSApp.windows.first(where: { $0.isVisible && $0.title.hasPrefix("X · ") }),
               let webView = pageView(in: window.contentView),
               LoginSite.identify(webView.url) == .x {
                loginWindow = window
                break
            }
            if model.items[0].state == .failed || model.items[0].state == .completed { break }
            try await Task.sleep(nanoseconds: 100_000_000)
        }
        guard let loginWindow else {
            await model.shutdown()
            return ["liveGuestPostOpenedOfficialXLogin": false]
        }
        loginWindow.close()
        try await wait { model.items[0].state == .cancelled }
        let checks = ["liveGuestPostOpenedOfficialXLogin": true,
                      "liveGuestCancellationPreservedOriginalTask": model.items.count == 1 && model.items[0].id == taskID,
                      "liveCheckUsedNoAccountAndSavedNoVideo": model.siteLogins.authorized.isEmpty && model.items[0].fileURL == nil]
        await model.shutdown()
        return checks
    }

    private static func pageView(in view: NSView?) -> WKWebView? {
        if let page = view as? WKWebView { return page }
        return view?.subviews.lazy.compactMap { pageView(in: $0) }.first
    }
    private static func wait(_ condition: () -> Bool) async throws {
        for _ in 0..<300 {
            if condition() { return }
            try await Task.sleep(nanoseconds: 10_000_000)
        }
        throw DownloadError.timedOut
    }
    static func run(directory: URL) async throws -> [String: Bool] {
        var windows: [FixtureLoginWindow] = []
        let logins = SiteLogins(isolatedWindow: { site, save, dismiss in
            let window = FixtureLoginWindow(site: site, save: save, dismiss: dismiss)
            windows.append(window)
            return window
        })
        let engine = LoginFixtureEngine()
        let model = ApplicationModel(engine: engine, historyFile: directory.appendingPathComponent("site-login.json"), siteLogins: logins)
        model.destination = directory
        var checks: [String: Bool] = [:]
        let first = ".bilibili.com\tTRUE\t/\tTRUE\t0\tfixture\talpha"
        let next = ".bilibili.com\tTRUE\t/\tTRUE\t0\tfixture\tbeta"

        model.shareText = "https://b23.tv/private-one"
        model.enqueueInput()
        let jobID = model.items[0].id
        try await wait { windows.count == 1 }
        windows[0].dismiss()
        try await wait { model.items[0].state == .cancelled }
        let absent = try logins.saved(.bilibili)
        checks["closingFirstLoginLeavesNoAuthorization"] = logins.authorized.isEmpty && absent == nil
        model.retry(jobID)
        try await wait { windows.count == 2 }
        do {
            try windows[0].save(first)
            checks["closedPromptCannotAuthorizeItsReplacement"] = false
        } catch is CancellationError {
            checks["closedPromptCannotAuthorizeItsReplacement"] = logins.authorized.isEmpty
        }
        try windows[1].save(first)
        try await wait { model.items[0].state == .completed }
        checks["siteLoginResumesTheOriginalDownloadID"] = model.items.count == 1 && model.items[0].id == jobID && model.items[0].fileURL != nil

        model.shareText = "https://www.bilibili.com/video/private-two"
        model.resolvePreview()
        try await wait { model.preview != nil }
        model.enqueuePreview()
        let previewID = model.items[0].id
        try await wait { model.items[0].state == .completed }
        checks["previewAndDownloadReuseTheAuthorizedSite"] = windows.count == 2 && model.items[0].id == previewID

        await engine.expire()
        model.shareText = "https://b23.tv/private-three"
        model.enqueueInput()
        let nextID = model.items[0].id
        try await wait { windows.count == 3 }
        let retained = try logins.saved(.bilibili)
        windows[2].dismiss()
        try await wait { model.items[0].state == .cancelled }
        let unchanged = try logins.saved(.bilibili)
        checks["closingExpiredLoginPreservesAuthorization"] = retained != nil && unchanged == retained
        model.retry(nextID)
        try await wait { windows.count == 4 }
        let joined = Task { try await logins.request(.bilibili, replacing: retained) }
        await Task.yield()
        try windows[3].save(next)
        let shared = try await joined.value
        try await wait { model.items[0].state == .completed }
        checks["expiredLoginSharedAndSameTaskResumed"] = windows.count == 4 && shared.contains("\tbeta\n") && model.items[0].id == nextID
        let authorizeDouyin = Task { try await logins.request(.douyin, replacing: nil) }
        try await wait { windows.count == 5 }
        try windows[4].save(".douyin.com\tTRUE\t/\tTRUE\t0\tfixture\tdouyin")
        _ = try await authorizeDouyin.value

        let mixed = "B站分享【视频】https://b23.tv/public-a，复制打开抖音看看 https://v.douyin.com/public-b/ ； 哔哩哔哩 https://www.bilibili.com/video/public-c"
        let links = ShareLinkParser.urls(in: mixed)
        guard links.count == 3 else { throw DownloadError.invalidMetadata }
        let priorCount = model.items.count
        model.shareText = mixed
        checks["recognizedAllSitesFromNaturalShareText"] = LoginSite.sites(in: model.extractedURLs) == [.bilibili, .douyin]
        await engine.resetCalls()
        model.resolvePreview()
        try await wait { model.preview?.sourceURL == links[0] }
        let previewCalls = await engine.calls
        checks["mixedPreviewImmediatelyUsesFirstLinksOwnAccount"] = previewCalls == [.init(stage: "preview", url: links[0], site: .bilibili)]
        await engine.resetCalls()
        model.enqueueInput()
        try await wait { model.items.count == priorCount + 3 && model.items.prefix(3).allSatisfy { $0.state == .completed } }
        let calls = await engine.calls
        let expected = links.flatMap { url in ["preview", "download"].map { LoginFixtureEngine.Call(stage: $0, url: url, site: LoginSite.identify(url)) } }
        checks["mixedBatchAutomaticallySwitchesBilibiliDouyinBilibili"] = calls == expected && windows.count == 5
        model.shareText = links[0].absoluteString
        model.resolvePreview()
        try await wait { model.preview != nil }
        model.shareText = links[1].absoluteString
        checks["nativeTextEditInvalidatesPreviousSitesPreview"] = model.preview == nil

        let post = URL(string: "https://x.com/example/status/123")!
        model.shareText = "一条 X 帖子 " + post.absoluteString
        model.enqueueInput()
        let xID = model.items[0].id
        try await wait { model.items[0].state == .failed }
        checks["ambiguousXPostOffersInlineLoginWithoutOpeningAnUnrequestedWindow"] =
            model.items[0].error == DownloadError.xMediaVisibilityMessage && model.items[0].canTryXAccount && windows.count == 5
        model.retry(xID, withXAccount: true)
        try await wait { windows.count == 6 }
        checks["XLoginWindowTargetsOnlyTheFailedPost"] = windows[5].site == .x && windows[5].url == post
        do {
            try windows[5].save(".x.com\tTRUE\t/\tTRUE\t0\tguest\tfake")
            checks["XGuestCookiesCannotBeSavedAsAnAccount"] = false
        } catch DownloadError.xLoginIncomplete {
            checks["XGuestCookiesCannotBeSavedAsAnAccount"] = windows.count == 6 && !logins.authorized.contains(.x)
        }
        try windows[5].save(".x.com\tTRUE\t/\tTRUE\t0\tauth_token\tx-account")
        try await wait { model.items[0].state == .completed }
        checks["XLoginResumesSameQueueItem"] = model.items[0].id == xID

        let ambiguous = URL(string: "https://twitter.com/example/status/999")!
        model.shareText = ambiguous.absoluteString
        model.resolvePreview()
        try await wait { model.xPreviewRecovery == ambiguous }
        model.resolvePreview(withXAccount: true)
        try await wait { windows.count == 7 }
        try windows[6].save(".x.com\tTRUE\t/\tTRUE\t0\tauth_token\tx-account")
        try await wait { !model.isResolving }
        checks["unresolvedXPostDoesNotLoopOnRepeatedLogin"] = model.previewError == DownloadError.xMediaVisibilityMessage && model.xPreviewRecovery == nil
        model.shareText = "https://x.com/example/status/457"
        model.enqueueInput()
        try await wait { model.items[0].state == .failed }
        checks["accountTombstoneEndsWithoutAnotherLogin"] = model.items[0].error == DownloadError.xAccountUnavailable.localizedDescription &&
            !model.items[0].canTryXAccount && windows.count == 7
        try logins.forget(.x)
        let unavailable = URL(string: "https://x.com/example/status/456")!
        model.shareText = unavailable.absoluteString
        model.enqueueInput()
        let gatedID = model.items[0].id
        try await wait { windows.count == 8 }
        checks["guestTombstoneOpensOriginalXPostAutomatically"] = windows[7].url == unavailable && windows[7].site == .x
        windows[7].dismiss()
        try await wait { model.items[0].state == .cancelled }
        checks["cancellingXLoginPreservesOtherSites"] = logins.authorized == [.douyin, .bilibili]
        model.retry(gatedID)
        try await wait { windows.count == 9 }
        try windows[8].save(".x.com\tTRUE\t/\tTRUE\t0\tauth_token\tx-account")
        try await wait { model.items[0].state == .completed }
        checks["guestTombstoneContinuesSameJobAfterAuthorization"] = model.items[0].id == gatedID && windows.count == 9
        try logins.forget(.bilibili)
        let forgotten = try logins.saved(.bilibili)
        checks["forgetRemovesOnlyFixtureLogin"] = forgotten == nil && logins.authorized == [.douyin, .x]
        await model.shutdown()
        return checks
    }
}
