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
            vault.clearWebSessions()
            assertEquals("file",vault.preferredSource(site))
        } finally {
            db.close()
            fixture.deleteRecursively()
        }
    }
}
