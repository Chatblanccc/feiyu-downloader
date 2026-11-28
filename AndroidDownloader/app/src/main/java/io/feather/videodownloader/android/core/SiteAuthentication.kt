package io.feather.videodownloader.android.core

import java.net.URI

class SiteRequiresLogin : IllegalStateException("网站要求使用有访问权限的账号登录。")
internal class UnsupportedVideoLink : IllegalStateException("暂时无法解析这个链接，请使用单个视频的分享链接。")
class NoSavedSession : IllegalStateException("该网站没有可用的登录状态。")
class XMediaUnavailable(val accountChecked:Boolean=false) : IllegalStateException(X_MEDIA_MESSAGE)
const val X_MEDIA_MESSAGE = "X 未返回这条帖子的媒体信息。请打开原帖确认它包含视频，且你的账号可以观看。"
class LoginNeeded(val site: Site, val optional: Boolean = false) :
    IllegalStateException(if (optional) X_MEDIA_MESSAGE else "请登录${site.label}有访问权限的账号后继续。")

internal fun isXPost(url:String):Boolean {
    if (credentialSite(url)!=Site.X) return false
    return Regex("""/(?:[^/]+/status(?:es)?|i/web/status)/[0-9]+(?:/(?:video|photo)/[0-9]+)?/?""")
        .matches(URI(url).path.orEmpty())
}

internal fun xVisibilityFailure(errors:String):Exception? {
    val line=errors.lineSequence().lastOrNull { it.startsWith("ERROR:",true) } ?: return null
    val marker=Regex("""ERROR: \[twitter\+feiyu] [0-9]+: (FEIYU_X_(?:GUEST|ACCOUNT)_UNAVAILABLE)""")
        .matchEntire(line.trimEnd())?.groupValues?.get(1) ?: return null
    return if (marker=="FEIYU_X_GUEST_UNAVAILABLE") SiteRequiresLogin() else XMediaUnavailable(accountChecked=true)
}

internal fun twitterMediaUnavailable(errors: String): Boolean {
    val error=errors.lineSequence().lastOrNull { it.startsWith("ERROR:",true) }?.trim() ?: return false
    return Regex("""ERROR:\s*\[twitter(?:\+feiyu)?]\s*(?:\d+:\s*)?(?:No video could be found in this tweet|Video #\d+ is unavailable)\.?""",
        RegexOption.IGNORE_CASE).matches(error)
}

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
        "cookies have expired", "cookies are no longer valid", "session has expired",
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
    val site=credentialSite(url) ?: return run("none")
    val mode=if (requested=="auto") preferredSource(site) ?: "none" else requested
    try {
        return run(mode)
    } catch (missing:NoSavedSession) {
        if (requested!="auto" || mode=="none") throw LoginNeeded(site)
        // The grant was removed between lookup and snapshot. Public videos may still be accessible.
    } catch (unsupported:UnsupportedVideoLink) {
        // These platforms have a separate first-party public resolver. Keep that resolver anonymous.
        if (mode=="none" || site !in setOf(Site.KUAISHOU,Site.DOUYIN,Site.TIKTOK)) throw unsupported
    } catch (unavailable:XMediaUnavailable) {
        if (!unavailable.accountChecked && site==Site.X && mode=="none" && requested!="none") throw LoginNeeded(site, optional=true)
        throw unavailable
    } catch (gate:SiteRequiresLogin) {
        if (requested=="none") throw gate
        throw LoginNeeded(site)
    }
    try {
        return run("none")
    } catch (unavailable:XMediaUnavailable) {
        if (!unavailable.accountChecked && site==Site.X) throw LoginNeeded(site,optional=true)
        throw unavailable
    } catch (_:SiteRequiresLogin) {
        throw LoginNeeded(site)
    }
}
