import Foundation

public enum LoginSite: RawRepresentable, CaseIterable, Hashable, Sendable, Identifiable {
    case bilibili, youtube, x, douyin, kuaishou, tiktok, xiaohongshu, instagram, facebook, vimeo, weibo
    case host(String)
    public static let allCases: [LoginSite] = [.bilibili, .youtube, .x, .douyin, .kuaishou, .tiktok, .xiaohongshu, .instagram, .facebook, .vimeo, .weibo]
    public var rawValue: String { domains[0] }
    public init?(rawValue: String) {
        guard let value = Self.identify(URL(string: "https://" + rawValue)), value.rawValue == rawValue else { return nil }
        self = value
    }
    public var id: String { rawValue }
    public var name: String {
        switch self {
        case .bilibili: return "哔哩哔哩"
        case .youtube: return "YouTube"
        case .x: return "X"
        case .douyin: return "抖音"
        case .kuaishou: return "快手"
        case .tiktok: return "TikTok"
        case .xiaohongshu: return "小红书"
        case .instagram: return "Instagram"
        case .facebook: return "Facebook"
        case .vimeo: return "Vimeo"
        case .weibo: return "微博"
        case .host(let host): return host
        }
    }
    private var domains: [String] {
        switch self {
        case .bilibili: return ["bilibili.com", "b23.tv"]
        case .youtube: return ["youtube.com", "youtu.be"]
        case .x: return ["x.com", "twitter.com"]
        case .douyin: return ["douyin.com", "iesdouyin.com"]
        case .kuaishou: return ["kuaishou.com"]
        case .tiktok: return ["tiktok.com"]
        case .xiaohongshu: return ["xiaohongshu.com", "xhslink.com"]
        case .instagram: return ["instagram.com"]
        case .facebook: return ["facebook.com", "fb.watch"]
        case .vimeo: return ["vimeo.com"]
        case .weibo: return ["weibo.com", "weibo.cn"]
        case .host(let host): return [host]
        }
    }
    public var home: URL { URL(string: "https://" + domains[0] + "/")! }

    public func owns(domain: String) -> Bool {
        let host = domain.lowercased()
        if case .host(let exact) = self { return exact == host }
        return domains.contains { host == $0 || host.hasSuffix("." + $0) }
    }

    public static func identify(_ url: URL?) -> LoginSite? {
        guard let url, url.scheme?.lowercased() == "https", url.port == nil || url.port == 443,
              url.user == nil, url.password == nil, let host = url.host else { return nil }
        if let known = allCases.first(where: { $0.owns(domain: host) }) { return known }
        let name = host.lowercased()
        let labels = name.split(separator: ".", omittingEmptySubsequences: false)
        guard labels.count >= 2, name.utf8.count <= 253, let tld = labels.last, tld.utf8.contains(where: { (97...122).contains($0) }),
              labels.allSatisfy({ !$0.isEmpty && $0.utf8.count <= 63 && $0.first != "-" && $0.last != "-" &&
                  $0.utf8.allSatisfy({ (97...122).contains($0) || (48...57).contains($0) || $0 == 45 }) }),
              !["weixin.qq.com", "ynvan.com", "t.co", "bit.ly", "tinyurl.com", "t.cn", "local", "localhost"].contains(where: { name == $0 || name.hasSuffix("." + $0) }) else { return nil }
        return .host(name)
    }

    public func allowsLoginNavigation(_ url: URL) -> Bool {
        if Self.identify(url) == self { return true }
        return self == .youtube && url.scheme == "https" && url.user == nil && url.password == nil
            && (url.port == nil || url.port == 443) && url.host?.lowercased() == "accounts.google.com"
    }

    public static func sites(in urls: [URL]) -> [LoginSite] {
        var seen = Set<LoginSite>()
        return urls.compactMap(identify).filter { seen.insert($0).inserted }
    }

    public static func isXPost(_ url: URL?) -> Bool {
        guard let url, identify(url) == .x else { return false }
        return url.path.range(of: #"/status(?:es)?/[0-9]+(?:/|$)"#, options: .regularExpression) != nil
    }

    /// Validate even previously stored data. Keep Netscape host-only and HttpOnly flags.
    public func scopedCookies(_ text: String, now: Date = Date()) throws -> String {
        guard text.utf8.count <= 16 * 1024 * 1024 else { throw DownloadError.invalidCookieFile }
        var rows = ["# Netscape HTTP Cookie File"]
        var hasXLogin = false
        let httpOnly = "#HttpOnly_"
        for raw in text.components(separatedBy: .newlines) {
            if raw.isEmpty || (raw.hasPrefix("#") && !raw.hasPrefix(httpOnly)) { continue }
            let line = raw.hasPrefix(httpOnly) ? String(raw.dropFirst(httpOnly.count)) : raw
            let fields = line.components(separatedBy: "\t")
            guard fields.count == 7, fields[2].hasPrefix("/"), !fields[5].isEmpty,
                  ["TRUE", "FALSE"].contains(fields[1]), ["TRUE", "FALSE"].contains(fields[3]),
                  let expiry = Int64(fields[4]), expiry == 0 || Double(expiry) > now.timeIntervalSince1970,
                  !raw.unicodeScalars.contains(where: { CharacterSet.controlCharacters.contains($0) && $0.value != 9 }) else { continue }
            let bare = fields[0].hasPrefix(".") ? String(fields[0].dropFirst()) : fields[0]
            guard !bare.isEmpty, bare.split(separator: ".", omittingEmptySubsequences: false).allSatisfy({ !$0.isEmpty }),
                  bare.utf8.allSatisfy({ (65...90).contains($0) || (97...122).contains($0) || (48...57).contains($0) || $0 == 45 || $0 == 46 }),
                  owns(domain: bare) else { continue }
            if self == .x, fields[5] == "auth_token", !fields[6].trimmingCharacters(in: .whitespaces).isEmpty,
               Self.applies(domain: bare.lowercased(), subdomains: fields[1] == "TRUE", path: fields[2], toHost: "api.x.com", requestPath: "/1.1/") {
                hasXLogin = true
            }
            if case .host = self {
                var exact = fields
                exact[0] = (raw.hasPrefix(httpOnly) ? httpOnly : "") + bare
                exact[1] = "FALSE"
                rows.append(exact.joined(separator: "\t"))
            } else { rows.append(raw) }
        }
        if self == .x && !hasXLogin { throw DownloadError.xLoginIncomplete }
        guard rows.count > 1 else { throw DownloadError.missingSiteCookies }
        return rows.joined(separator: "\n") + "\n"
    }

    private static func applies(domain: String, subdomains: Bool, path: String, toHost host: String, requestPath: String) -> Bool {
        (host == domain || (subdomains && host.hasSuffix("." + domain))) &&
            (requestPath == path || requestPath.hasPrefix(path.hasSuffix("/") ? path : path + "/"))
    }

    /// Match the original cookie Domain and Path before sending it to a first-party API.
    func requestCookies(_ text: String, url: URL) throws -> String? {
        guard Self.identify(url) == self, let host = url.host?.lowercased() else { return nil }
        let lines = try scopedCookies(text).split(separator: "\n").dropFirst()
        let values = lines.compactMap { row -> (Int, String)? in
            let raw = row.hasPrefix("#HttpOnly_") ? row.dropFirst(10) : row[...]
            let fields = raw.split(separator: "\t", omittingEmptySubsequences: false)
            let domain = fields[0].drop(while: { $0 == "." }).lowercased()
            let path = String(fields[2]), requestPath = url.path.isEmpty ? "/" : url.path
            guard Self.applies(domain: domain, subdomains: fields[1] == "TRUE", path: path, toHost: host, requestPath: requestPath),
                  fields[5].utf8.allSatisfy({ (33...126).contains($0) && !"()<>@,;:\\\"/[]?={} ".utf8.contains($0) }),
                  fields[6].utf8.allSatisfy({ (33...126).contains($0) && $0 != 34 && $0 != 44 && $0 != 59 && $0 != 92 }) else { return nil }
            return (path.count, fields[5] + "=" + fields[6])
        }
        guard !values.isEmpty else { return nil }
        return values.sorted { $0.0 > $1.0 }.map(\.1).joined(separator: "; ")
    }
}

/// Start with the authorization for this link. Offer one interactive retry on an explicit login challenge.
public enum SiteLoginFlow {
    public static func run<T>(url: URL?, wasGated: Bool = false, signInForXPost: Bool = false,
                              saved: (LoginSite) async throws -> String?,
                              request: (LoginSite, String?) async throws -> String,
                              operation: (CookieSource) async throws -> T) async throws -> (T, Bool) {
        try Task.checkCancellation()
        guard let site = LoginSite.identify(url) else { return (try await operation(.none), false) }
        let previous: String?
        do { previous = try await saved(site) }
        catch let storageError {
            try Task.checkCancellation()
            if wasGated || signInForXPost || storageError is CancellationError { throw storageError }
            do { return (try await operation(.none), false) }
            catch { throw (error as? DownloadError)?.requiresSiteLogin == true ? storageError : error }
        }
        let explicit = signInForXPost && LoginSite.isXPost(url)
        if !explicit && (previous != nil || !wasGated) {
            try Task.checkCancellation()
            let source = previous.map { CookieSource.site(site, $0) } ?? .none
            do { return (try await operation(source), previous != nil) }
            catch { guard (error as? DownloadError)?.requiresSiteLogin == true else { throw error } }
        }
        try Task.checkCancellation()
        let fresh = try await request(site, previous)
        try Task.checkCancellation()
        return (try await operation(.site(site, fresh)), true)
    }
}
