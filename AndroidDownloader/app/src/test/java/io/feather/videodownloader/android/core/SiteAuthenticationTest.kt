package io.feather.videodownloader.android.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SiteAuthenticationTest {
    private val link = "https://b23.tv/example"

    @Test fun publicLinkNeverLooksUpAnAccount() = runBlocking {
        assertEquals("none", withSiteAuthentication(link, "auto", { error("Unexpected account lookup") }) { it })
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
        assertEquals(listOf("none","file"),modes)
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
        val failure=runCatching { withSiteAuthentication(link, "auto", { error("Unexpected lookup") }) { error("network") } }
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
