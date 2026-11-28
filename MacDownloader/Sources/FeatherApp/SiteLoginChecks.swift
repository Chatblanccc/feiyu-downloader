import DownloadCore
import Foundation

@MainActor private final class FixtureLoginWindow: SiteLoginPresenting {
    let site: LoginSite
    let save: (String) throws -> Void
    let dismiss: () -> Void
    init(site: LoginSite, save: @escaping (String) throws -> Void, dismiss: @escaping () -> Void) {
        self.site = site; self.save = save; self.dismiss = dismiss
    }
    func show() {}
    func close() {}
}

private actor LoginFixtureEngine: DownloadServing {
    var accepted: String = "alpha"
    func expire() { accepted = "beta" }
    func resolve(shareText: String, authentication: CookieSource) async throws -> VideoMetadata {
        let url = URL(string: shareText)!
        if url.lastPathComponent != "public" {
            guard case .site(.bilibili, let rows) = authentication, rows.contains("\t" + accepted + "\n") else {
                throw DownloadError.processFailed(1, "Login required")
            }
        }
        return VideoMetadata(id: url.lastPathComponent, sourceURL: url, title: "Offline site login")
    }
    func download(metadata: VideoMetadata, quality: DownloadQuality, directory: URL, authentication: CookieSource,
                  onProgress: @escaping @Sendable (DownloadProgress) -> Void) async throws -> DownloadResult {
        let file = directory.appendingPathComponent(metadata.id + ".mp4")
        try Data("fixture".utf8).write(to: file)
        return DownloadResult(fileURL: file)
    }
}

@MainActor enum SiteLoginChecks {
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
        try logins.forget(.bilibili)
        let forgotten = try logins.saved(.bilibili)
        checks["forgetRemovesOnlyFixtureLogin"] = forgotten == nil && logins.authorized.isEmpty
        await model.shutdown()
        return checks
    }
}
