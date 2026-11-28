package io.feather.videodownloader.android.core

import java.net.URI

class SiteRequiresLogin : IllegalStateException("网站要求使用有访问权限的账号登录。")
class NoSavedSession : IllegalStateException("该网站没有可用的登录状态。")
class LoginNeeded(val site: Site) : IllegalStateException("请登录${site.label}有访问权限的账号后继续。")

// Limit automatic use to supported first-party HTTPS links. WeChat shares may use a public parser.
internal fun credentialSite(url: String): Site? {
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    if (!uri.scheme.equals("https", true) || uri.userInfo != null || uri.port !in listOf(-1, 443)) return null
    return Site.from(url)?.takeUnless { it == Site.WECHAT }
}

internal fun explicitLoginError(errors: String): Boolean {
    val error = errors.lineSequence().lastOrNull { it.startsWith("ERROR:", true) }?.lowercase() ?: return false
    if (listOf("not a bot", "not a robot", "captcha", "too many requests", "http error 429",
            "not necessarily logged in", "not available in your country", "not available in your region",
            "has been removed", "has been deleted", "unsupported url").any(error::contains)) return false
    return listOf("login required", "login is required", "requires login", "requires authentication",
        "authentication required", "log in to", "sign in to", "please log in", "please login",
        "log into an account", "you must be logged in", "you need to log in", "please sign in",
        "video is private", "protected tweet", "protected account", "confirm your age",
        "only available to registered",
        "only available for registered", "members-only", "members only", "private video",
        "fresh cookies are required", "fresh cookies required", "http error 401:", "需要登录", "请先登录").any(error::contains)
}

// Keep the winning source for the whole operation, including the actual media download.
internal suspend fun <T> withSiteAuthentication(
    url: String,
    requested: String,
    preferredSource: suspend (Site) -> String?,
    run: suspend (String) -> T
): T {
    if (requested != "auto") {
        val mode = if (Site.from(url)==Site.WECHAT) "none" else requested
        try { return run(mode) }
        catch (missing:NoSavedSession) { throw credentialSite(url)?.let(::LoginNeeded) ?: missing }
        catch (gate:SiteRequiresLogin) {
            if (mode=="none") throw gate
            throw credentialSite(url)?.let(::LoginNeeded) ?: gate
        }
    }
    try {
        return run("none")
    } catch (gate: SiteRequiresLogin) {
        val site = credentialSite(url) ?: throw gate
        val source = preferredSource(site) ?: throw LoginNeeded(site)
        try {
            return run(source)
        } catch (_:NoSavedSession) {
            throw LoginNeeded(site)
        } catch (_:SiteRequiresLogin) {
            throw LoginNeeded(site)
        }
    }
}
