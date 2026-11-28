package io.feather.videodownloader.android.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SiteAuthenticationTest {
    private val link = "https://b23.tv/example"

    @Test fun successiveAndBatchedLinksUseTheirOwnGrantOnTheFirstAttempt() = runBlocking {
        val sources=mapOf(Site.BILIBILI to "file",Site.DOUYIN to "session")
        val links=listOf(link,"https://v.douyin.com/example","https://www.bilibili.com/video/fixture")
        val attempted=mutableListOf<String>()
        for (url in links) withSiteAuthentication(url,"auto",sources::get) { mode -> attempted.add(mode) }
        assertEquals(listOf("file","session","file"),attempted)
        assertEquals(listOf(Site.BILIBILI,Site.DOUYIN),ShareLinks.detectedSites(links.joinToString(" ")))
        assertEquals(listOf(Site.DOUYIN),ShareLinks.detectedSites(links[1]))
    }

    @Test fun missingGrantCanStillOpenPublicContent() = runBlocking {
        assertEquals("none",withSiteAuthentication(link,"auto",{ null }) { it })
    }

    @Test fun removedGrantGivesPublicPathAChanceAndUnsupportedAdaptersStayAnonymous() = runBlocking {
        val modes=mutableListOf<String>()
        withSiteAuthentication(link,"auto",{ "session" }) { mode ->
            modes.add(mode); if (mode=="session") throw NoSavedSession()
        }
        assertEquals(listOf("session","none"),modes)
        modes.clear()
        withSiteAuthentication("https://v.kuaishou.com/test","auto",{ "file" }) { mode ->
            modes.add(mode); if(mode=="file") throw UnsupportedVideoLink()
        }
        assertEquals(listOf("file","none"),modes)
    }

    @Test fun ambiguousTwitterMediaOffersTheOriginalPostOneAuthorizedAttempt() = runBlocking {
        val original="https://twitter.com/example/status/12345"
        assertTrue(isXPost(original));assertFalse(isXPost("https://x.com/home"))
        assertFalse(isXPost("https://x.com.example.test/example/status/123"))
        assertTrue(xVisibilityFailure("ERROR: [twitter+feiyu] 12345: FEIYU_X_GUEST_UNAVAILABLE") is SiteRequiresLogin)
        assertTrue((xVisibilityFailure("ERROR: [twitter+feiyu] 12345: FEIYU_X_ACCOUNT_UNAVAILABLE") as XMediaUnavailable).accountChecked)
        for (invalid in listOf("[other] 12345","[twitter] 12345","[twitter+foreign] 12345","[twitter+feiyu] text"))
            assertNull(xVisibilityFailure("ERROR: $invalid: FEIYU_X_GUEST_UNAVAILABLE"))
        assertNull(xVisibilityFailure("ERROR: [twitter+feiyu] 12345: FEIYU_X_GUEST_UNAVAILABLE trailing"))
        assertNull(xVisibilityFailure("ERROR: [twitter+feiyu] FEIYU_X_GUEST_UNAVAILABLE"))
        assertTrue(twitterMediaUnavailable("ERROR: [twitter+feiyu] 12345: No video could be found in this tweet"))
        for (message in listOf("No video could be found in this tweet","Video #2 is unavailable")) {
            assertTrue(twitterMediaUnavailable("ERROR: [twitter] 12345: $message"))
        }
        for (message in listOf("Media #2 is not a video","Twitter API says: This Post was deleted by its author",
                "HTTP Error 429: Too Many Requests","Requested tweet is unavailable")) {
            assertFalse(twitterMediaUnavailable("ERROR: [twitter] 12345: $message"))
        }
        assertFalse(twitterMediaUnavailable("ERROR: [other] 12345: No video could be found in this tweet"))
        val attempts=mutableListOf<String>()
        val optional=runCatching {
            withSiteAuthentication(original,"auto",{ null }) { mode -> attempts.add(mode);throw XMediaUnavailable() }
        }.exceptionOrNull() as LoginNeeded
        assertEquals(Site.X,optional.site);assertTrue(optional.optional)
        val exhausted=runCatching {
            withSiteAuthentication(original,"auto",{ "session" }) { mode -> attempts.add(mode);throw XMediaUnavailable() }
        }.exceptionOrNull()
        assertTrue(exhausted is XMediaUnavailable)
        assertEquals(listOf("none","session"),attempts)
    }

    @Test fun onlyExplicitGatesEnableAccountUse() {
        for (text in listOf("This video is only available for registered users", "Log into an account that has access",
            "NSFW tweet requires authentication", "This video is for premium members only", "Fresh cookies are required"))
            assertTrue(text, explicitLoginError("ERROR: [site] $text"))
        for (text in listOf("HTTP Error 403: Forbidden", "Sign in to confirm you're not a bot",
            "Connection timed out", "HTTP Error 429", "Fresh cookies (not necessarily logged in) are needed", "Use --cookies-from-browser to set cookies"))
            assertFalse(text, explicitLoginError("ERROR: [site] $text"))
    }

    @Test fun deniedPreferredAccountRequestsLoginWithoutSwitchingAccounts() = runBlocking {
        val modes=mutableListOf<String>()
        val failure=runCatching {
            withSiteAuthentication(link,"auto",{ site -> assertEquals(Site.BILIBILI,site); "file" }) { mode ->
                modes.add(mode)
                throw SiteRequiresLogin()
            }
        }.exceptionOrNull()
        assertEquals(Site.BILIBILI,(failure as LoginNeeded).site)
        assertEquals(listOf("file"),modes)
    }

    @Test fun missingSessionRequestsOnlyTheMatchingWebsite() = runBlocking {
        val tried=mutableListOf<String>()
        val failure=runCatching {
            withSiteAuthentication(link, "auto", { null }) { mode ->
                tried.add(mode)
                if(mode=="none") throw SiteRequiresLogin() else throw NoSavedSession()
            }
        }.exceptionOrNull()
        assertEquals(Site.BILIBILI, (failure as LoginNeeded).site)
        assertEquals(listOf("none"),tried)
    }

    @Test fun networksAndUnapprovedSitesNeverTryCredentials() = runBlocking {
        val failure=runCatching { withSiteAuthentication(link, "auto", { null }) { error("network") } }
        assertEquals("network", failure.exceptionOrNull()?.message)
        for (url in listOf("https://weixin.qq.com/sph/test","https://bilibili.com.evil.test/video",
                "http://bilibili.com/video","https://bilibili.com:1234/video")) {
            val error=runCatching { withSiteAuthentication(url,"auto",{ error("Unexpected lookup") }) { throw SiteRequiresLogin() } }
            assertTrue(error.exceptionOrNull() is SiteRequiresLogin)
        }
    }

    @Test fun youtubeRequestsImportWhenNoneIsAvailable() = runBlocking {
        val modes=mutableListOf<String>()
        val error=runCatching {
            withSiteAuthentication("https://youtu.be/fixture","auto",{ null }) { mode ->
                modes.add(mode); throw SiteRequiresLogin()
            }
        }.exceptionOrNull()
        assertEquals(listOf("none"),modes)
        assertEquals(Site.YOUTUBE,(error as LoginNeeded).site)
    }
}
