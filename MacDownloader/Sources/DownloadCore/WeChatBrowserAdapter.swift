import Foundation
import AVFoundation
import WebKit

public enum WeChatBrowserAdapter {
    public static func supports(_ url: URL) -> Bool {
        guard ["http", "https"].contains(url.scheme?.lowercased()), url.user == nil,
              url.password == nil, url.port == nil else { return false }
        switch url.host?.lowercased() {
        case "mp.weixin.qq.com": return url.path == "/s" || url.path.hasPrefix("/s/")
        case "weixin.qq.com": return url.path.hasPrefix("/sph/")
        case "channels.weixin.qq.com": return url.path.hasPrefix("/finder-preview/pages/")
        default: return false
        }
    }

    public static func onlineResolver(for url: URL) -> URL? {
        guard supports(url), url.host?.lowercased() == "weixin.qq.com",
              url.path.range(of: #"^/sph/[A-Za-z0-9_-]{1,128}$"#, options: .regularExpression) != nil else { return nil }
        var endpoint = URLComponents(string: "https://ynvan.com/api/parse")
        endpoint?.queryItems = [URLQueryItem(name: "url", value: "https://weixin.qq.com" + url.path)]
        return endpoint?.url
    }

    @MainActor static func resolve(_ url: URL) async throws -> VideoMetadata {
        guard let scriptURL = Bundle.main.url(forResource: "wechat-media", withExtension: "js") else {
            throw DownloadError.missingTool("微信视频解析组件")
        }
        let script = try String(contentsOf: scriptURL, encoding: .utf8)
        let configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = .nonPersistent()
        configuration.mediaTypesRequiringUserActionForPlayback = .all
        configuration.preferences.javaScriptCanOpenWindowsAutomatically = false
        let view = WKWebView(frame: CGRect(x: 0, y: 0, width: 990, height: 660), configuration: configuration)
        let navigation = WeChatNavigation(source: url)
        view.navigationDelegate = navigation
        defer { view.stopLoading(); view.navigationDelegate = nil }
        var components = URLComponents(url: url, resolvingAgainstBaseURL: false)
        components?.scheme = "https"
        guard let address = components?.url else { throw DownloadError.invalidMetadata }
        view.load(URLRequest(url: address, timeoutInterval: 20))
        let online = onlineResolver(for: url)
        for attempt in 0..<60 {
            try await Task.sleep(nanoseconds: 400_000_000)
            if let online, attempt == 18 || navigation.failure != nil {
                view.stopLoading()
                return try await resolveOnline(online, source: address)
            }
            if let error = navigation.failure { throw error }
            guard let page = view.url, navigation.allows(page) else { continue }
            if let raw = try? await view.evaluateJavaScript(script) as? String, raw.utf8.count < 256_000 {
                if let online, (try? JSONDecoder().decode(Page.self, from: Data(raw.utf8)))?.coverOnly == true {
                    view.stopLoading()
                    return try await resolveOnline(online, source: address)
                }
                return try decode(raw, source: url)
            }
        }
        throw WeChatPageError(message: "微信页面没有返回可下载的视频。请在原文中确认视频可以播放后重试。")
    }

    private struct OnlineResponse: Decodable {
        struct Media: Decodable {
            struct Format: Decodable { let url: String? }
            let source, share_url, title, cover_url, video_url: String?
            let formats: [Format]?
            let download_format: Format?
        }
        let code: Int?
        let data: Media?
    }

    private static func tencentMedia(_ value: String?) -> URL? {
        guard let value, let url = URL(string: value), url.scheme == "https",
              url.host?.lowercased().hasSuffix(".video.qq.com") == true,
              url.port == nil, url.user == nil, url.password == nil else { return nil }
        return url
    }

    private static func resolveOnline(_ endpoint: URL, source: URL) async throws -> VideoMetadata {
        let response = try await AnonymousHTTPClient().fetch(endpoint, headers: ["Accept": "application/json"])
        if response.statusCode == 429 { throw WeChatPageError(message: "视频号解析请求过多，请稍后重试。") }
        guard response.statusCode == 200, response.finalURL.host == endpoint.host,
              response.data.count <= 512_000,
              let reply = try? JSONDecoder().decode(OnlineResponse.self, from: response.data),
              reply.code == 200, let media = reply.data, media.source == "wechat-channels",
              media.share_url == "https://weixin.qq.com" + source.path,
              let title = media.title?.split(whereSeparator: { $0.isWhitespace }).joined(separator: " "),
              !title.isEmpty else { throw WeChatPageError(message: "视频号在线解析暂时不可用，请稍后重试。") }
        guard tencentMedia(media.video_url) != nil else {
            throw WeChatPageError(message: "这条视频号作品只返回了封面，暂时无法下载视频。")
        }
        let cover = tencentMedia(media.cover_url)
        let addresses = [media.download_format?.url, media.video_url] + (media.formats ?? []).prefix(8).map(\.url)
        var visited = Set<URL>(), formats = [MediaFormat]()
        var duration: Double?
        for address in addresses {
            try Task.checkCancellation()
            guard let url = tencentMedia(address), url != cover, visited.insert(url).inserted else { continue }
            guard let (size, seconds) = try? await dimensions(of: url) else { continue }
            let width = Int(size.width), height = Int(size.height)
            if formats.contains(where: { $0.width == width && $0.height == height }) { continue }
            formats.append(MediaFormat(id: "wechat-\(formats.count)", fileExtension: "mp4",
                                       width: width, height: height, resolvedURL: url))
            duration = seconds
        }
        try Task.checkCancellation()
        guard !formats.isEmpty else { throw WeChatPageError(message: "视频号媒体地址已失效或无法播放，请重新解析。") }
        return VideoMetadata(id: source.lastPathComponent, sourceURL: source, title: String(title.prefix(300)),
                             thumbnailURL: cover, duration: duration, formats: formats, extractor: "微信视频号",
                             httpHeaders: ["Referer": "https://channels.weixin.qq.com/"])
    }

    private static func dimensions(of url: URL) async throws -> (CGSize, Double) {
        let asset = AVURLAsset(url: url)
        return try await withTaskCancellationHandler {
            try await withThrowingTaskGroup(of: (CGSize, Double).self) { group in
                group.addTask {
                    guard let track = try await asset.loadTracks(withMediaType: .video).first else { throw DownloadError.invalidMetadata }
                    let size = try await track.load(.naturalSize), seconds = try await asset.load(.duration).seconds
                    guard size.width > 0, size.width <= 65535, size.height > 0, size.height <= 65535,
                          seconds.isFinite && seconds > 0 else { throw DownloadError.invalidMetadata }
                    return (size, seconds)
                }
                group.addTask {
                    try await Task.sleep(nanoseconds: 6_000_000_000)
                    asset.cancelLoading()
                    throw DownloadError.invalidMetadata
                }
                defer { group.cancelAll() }
                guard let result = try await group.next() else { throw DownloadError.invalidMetadata }
                return result
            }
        } onCancel: { asset.cancelLoading() }
    }

    private struct Page: Decodable {
        struct Format: Decodable { let url: URL; let width, height: Int?; let filesize: Int64? }
        let coverOnly: Bool?
        let message, id, title, extractor: String?
        let formats: [Format]?
        let duration: Double?
        let thumbnail: URL?
        let http_headers: [String: String]?
    }

    static func decode(_ raw: String, source: URL) throws -> VideoMetadata {
        let page = try JSONDecoder().decode(Page.self, from: Data(raw.utf8))
        if let message = page.message { throw WeChatPageError(message: String(message.prefix(200))) }
        guard let id = page.id, !id.isEmpty, let title = page.title, !title.isEmpty else { throw DownloadError.invalidMetadata }
        let article = source.host?.lowercased() == "mp.weixin.qq.com"
        let formats = (page.formats ?? []).prefix(16).enumerated().compactMap { index, entry -> MediaFormat? in
            let url = entry.url, host = url.host?.lowercased() ?? ""
            guard url.scheme == "https", url.user == nil, url.password == nil, url.port == nil,
                  article ? host == "mpvideo.qpic.cn" : host.hasSuffix(".video.qq.com") else { return nil }
            return MediaFormat(id: "wechat-\(index)", fileExtension: "mp4", width: entry.width, height: entry.height,
                               fileSize: entry.filesize, resolvedURL: url)
        }
        guard !formats.isEmpty else { throw DownloadError.invalidMetadata }
        var headers = ["Referer": article ? "https://mp.weixin.qq.com/" : "https://channels.weixin.qq.com/"]
        headers["User-Agent"] = page.http_headers?["User-Agent"]
        return VideoMetadata(id: id, sourceURL: source, title: title, thumbnailURL: page.thumbnail,
                             duration: page.duration, formats: formats, extractor: article ? "微信公众号" : "微信视频号",
                             httpHeaders: headers)
    }
}

private struct WeChatPageError: LocalizedError {
    let message: String
    var errorDescription: String? { message }
}

@MainActor private final class WeChatNavigation: NSObject, WKNavigationDelegate {
    let source: URL
    var failure: Error?
    init(source: URL) { self.source = source }
    func allows(_ url: URL) -> Bool {
        guard url.scheme == "https", url.user == nil, url.password == nil, url.port == nil else { return false }
        if source.host?.lowercased() == "mp.weixin.qq.com" { return url.host?.lowercased() == "mp.weixin.qq.com" }
        return WeChatBrowserAdapter.supports(url) && url.host?.lowercased() != "mp.weixin.qq.com"
    }
    func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction,
                 decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
        guard let frame = action.targetFrame, let url = action.request.url else { decisionHandler(.cancel); return }
        decisionHandler(!frame.isMainFrame || allows(url) ? .allow : .cancel)
    }
    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        if (error as NSError).code != NSURLErrorCancelled { failure = error }
    }
}
