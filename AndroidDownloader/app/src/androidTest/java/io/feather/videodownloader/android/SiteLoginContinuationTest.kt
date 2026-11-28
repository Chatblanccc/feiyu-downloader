package io.feather.videodownloader.android

import android.content.ContextWrapper
import android.net.Uri
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.feather.videodownloader.android.core.*
import io.feather.videodownloader.android.data.*
import io.feather.videodownloader.android.web.CookieVault
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class SiteLoginContinuationTest {
    @Test fun importRequeuesMatchingWaitersAndKeepsTheOriginalTaskSettings() = runBlocking {
        val target=InstrumentationRegistry.getInstrumentation().targetContext
        val fixture=File(target.cacheDir, "auth-test-${UUID.randomUUID()}").apply { mkdirs() }
        val context=object: ContextWrapper(target) {
            override fun getNoBackupFilesDir()=fixture
            override fun getCacheDir()=fixture
        }
        val db=Room.inMemoryDatabaseBuilder(target,TaskDatabase::class.java).build()
        val dao=db.tasks()
        try {
            val waiting=DownloadTask(source="https://youtu.be/example",quality=Quality.P720.name)
            val unrelated=DownloadTask(source="https://b23.tv/example",state=TaskState.WAITING_LOGIN.name)
            val vault=CookieVault(context)
            val gate=runCatching {
                withSiteAuthentication(waiting.source,waiting.authentication,vault::preferredSource) { throw SiteRequiresLogin() }
            }.exceptionOrNull() as LoginNeeded
            dao.put(waiting.copy(state=TaskState.WAITING_LOGIN.name,error=gate.message))
            dao.put(unrelated)
            val file=File(fixture,"fixture.txt")
            file.writeText("# Netscape HTTP Cookie File\n.youtube.com\tTRUE\t/\tTRUE\t0\tfixture\tsynthetic\n.x.com\tTRUE\t/\tTRUE\t0\tother\tdifferent\n")
            vault.import(gate.site,Uri.fromFile(file))
            assertEquals(listOf(waiting.id),dao.resumeLoginTasks(gate.site))
            assertTrue(dao.resumeLoginTasks(gate.site).isEmpty())
            val resumed=requireNotNull(dao.get(waiting.id))
            assertEquals(waiting.quality,resumed.quality)
            assertEquals(TaskState.QUEUED,resumed.status)
            assertEquals(TaskState.WAITING_LOGIN,dao.get(unrelated.id)?.status)
            val mode=withSiteAuthentication(resumed.source,resumed.authentication,vault::preferredSource) { source ->
                if(source=="none") throw SiteRequiresLogin()
                val snapshot=requireNotNull(vault.snapshot(gate.site,source,"fixture"))
                assertTrue(snapshot.readText().contains("synthetic"))
                assertFalse(snapshot.readText().contains("different"))
                source
            }
            assertEquals("file",mode)
            // Visiting or cancelling a login window never publishes its live WebView data.
            val site=Site.BILIBILI
            assertNull(vault.preferredSource(site))
            assertTrue(runCatching { vault.snapshot(site,"session","no-confirmation") }.exceptionOrNull() is NoSavedSession)
            vault.approveWebSession(site) { url -> when(url) {
                "https://www.bilibili.com/" -> "shared=confirmed-account; page_only=page"
                "https://api.bilibili.com/" -> "shared=confirmed-account; api_only=api"
                else -> error("Unexpected cookie scope")
            } }
            val imported=File(fixture,"site.txt")
            imported.writeText("# Netscape HTTP Cookie File\n.bilibili.com\tTRUE\t/\tTRUE\t0\tfixture\timported-account\n")
            vault.import(site,Uri.fromFile(imported))
            assertEquals("file",vault.preferredSource(site))
            assertTrue(runCatching { vault.approveWebSession(site) { null } }.exceptionOrNull() is NoSavedSession)
            val earlier=requireNotNull(vault.snapshot(site,"session","earlier")).readText()
            assertTrue(earlier.contains("confirmed-account"))
            assertTrue(earlier.contains("api.bilibili.com\tFALSE\t/\tTRUE\t0\tshared\tconfirmed-account"))
            assertFalse(earlier.contains("api.bilibili.com\tFALSE\t/\tTRUE\t0\tpage_only"))
            vault.approveWebSession(site) { "fixture=second-confirmed" }
            assertEquals("session",vault.preferredSource(site))
            val douyin=File(fixture,"douyin.txt").apply {
                writeText("# Netscape HTTP Cookie File\n.douyin.com\tTRUE\t/\tTRUE\t0\tfixture\tdouyin-test\n")
            }
            vault.import(Site.DOUYIN,Uri.fromFile(douyin))
            val sites=listOf("https://b23.tv/first","https://v.douyin.com/second","https://www.bilibili.com/video/third")
            val captured=sites.mapIndexed { index, url -> withSiteAuthentication(url,"auto",vault::preferredSource) { mode ->
                val scoped=credentialSite(url)!!
                val copy=requireNotNull(vault.snapshot(scoped,mode,"mix-$index")).readText()
                if(scoped==Site.DOUYIN) { assertTrue(copy.contains("douyin-test"));assertFalse(copy.contains("second-confirmed")) }
                else { assertTrue(copy.contains("second-confirmed"));assertFalse(copy.contains("douyin-test")) }
                mode
            } }
            assertEquals(listOf("session","file","session"),captured)
            val originalX=DownloadTask(source="https://x.com/example/status/12345",state=TaskState.WAITING_X_MEDIA.name)
            dao.put(originalX)
            assertTrue(dao.resumeLoginTasks(Site.DOUYIN).isEmpty())
            assertEquals(listOf(originalX.id),dao.resumeLoginTasks(Site.X))
            assertEquals(originalX.source,dao.get(originalX.id)?.source)
            vault.approveWebSession(Site.X) { url ->
                if (url=="https://api.x.com/") "auth_token=synthetic-previous" else "guest_id=visitor"
            }
            val guest=runCatching { vault.approveWebSession(Site.X) { "guest_id=visitor" } }
            assertTrue(guest.isFailure)
            val wrongScope=File(fixture,"wrong-scope.txt").apply {
                writeText("# Netscape HTTP Cookie File\nx.com\tFALSE\t/\tTRUE\t0\tauth_token\thost-only\n")
            }
            assertTrue(runCatching { vault.import(Site.X,Uri.fromFile(wrongScope)) }.isFailure)
            assertEquals("session",vault.preferredSource(Site.X))
            assertTrue(requireNotNull(vault.snapshot(Site.X,"session","retained")).readText().contains("synthetic-previous"))
            val pendingOriginal=DownloadTask(source="https://x.com/test/status/54321",state=TaskState.WAITING_LOGIN.name)
            dao.put(pendingOriginal)
            // Synthetic guest and account responses exercise the same retry logic used by the queue.
            val xGrant=File(fixture,"x-confirmed.txt").apply {
                writeText("# Netscape HTTP Cookie File\n.x.com\tTRUE\t/\tTRUE\t0\tauth_token\tsynthetic-approved\n")
            }
            vault.import(Site.X,Uri.fromFile(xGrant))
            assertEquals(listOf(pendingOriginal.id),dao.resumeLoginTasks(Site.X))
            val original=requireNotNull(dao.get(pendingOriginal.id))
            assertEquals(pendingOriginal.source,original.source)
            val authorized=withSiteAuthentication(original.source,original.authentication,vault::preferredSource) { mode ->
                val scoped=requireNotNull(vault.snapshot(Site.X,mode,original.id))
                assertTrue(scoped.readText().contains("synthetic-approved"))
                assertFalse(scoped.readText().contains("synthetic-previous"))
                "video-fixture"
            }
            assertEquals("video-fixture",authorized)
            vault.clearWebSessions()
            assertEquals("file",vault.preferredSource(site))
        } finally {
            db.close()
            fixture.deleteRecursively()
        }
    }
}
