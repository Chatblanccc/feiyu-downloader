package io.feather.videodownloader.android.web

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import io.feather.videodownloader.android.core.NoSavedSession
import io.feather.videodownloader.android.core.Site
import io.feather.videodownloader.android.core.readBounded
import java.io.File
import java.io.RandomAccessFile

class CookieVault(private val context: Context) {
    private val root=File(context.noBackupFilesDir,"site-cookies").apply { mkdirs() }
    private fun source(site: Site, mode: String) = AtomicFile(File(root,
        if (mode=="file") "${site.name}.txt" else "${site.name}.session"))
    private fun preference(site: Site) = AtomicFile(File(root,"${site.name}.preferred"))

    private fun write(file: AtomicFile, bytes: ByteArray) {
        val output=file.startWrite()
        try {
            output.write(bytes)
            file.finishWrite(output)
        } catch(e:Throwable) {
            file.failWrite(output)
            throw e
        }
    }
    // The login Activity lives in a separate process. Serialize publication of source and preference.
    private fun <T> access(action: () -> T): T = synchronized(lock) {
        RandomAccessFile(File(root,".lock"),"rw").use { file -> file.channel.lock().use { action() } }
    }
    private fun save(site: Site, mode: String, bytes: ByteArray) = access {
        write(source(site,mode),bytes)
        write(preference(site),mode.toByteArray())
    }

    fun import(site: Site, uri: Uri) {
        val text=context.contentResolver.openInputStream(uri)!!.use { it.readBounded(1024*1024) }.toString(Charsets.UTF_8)
        check(text.take(1024).contains("HTTP Cookie File")) { "请选择 Netscape 格式的 Cookie 文本文件。" }
        val lines=text.lineSequence().filter { line ->
            if(line.startsWith('#') && !line.startsWith("#HttpOnly_")) false else {
                val p=line.removePrefix("#HttpOnly_").split('\t')
                p.size==7 && allowed(site,p[0].trimStart('.'))
            }
        }.toList()
        check(lines.isNotEmpty()) { "文件中没有${site.label}网站的 Cookie。" }
        if (site==Site.X) {
            val now=System.currentTimeMillis()/1000
            val usable=lines.any { line ->
                val p=line.removePrefix("#HttpOnly_").split('\t')
                val host=p[0].trimStart('.').lowercase()
                val expires=p[4].toLongOrNull()
                val matchesHost=host=="api.x.com" || (host=="x.com" && p[1].equals("TRUE",true))
                val path=p[2].trimEnd('/')
                matchesHost && (path.isEmpty() || path=="/1.1") && p[5]=="auth_token" &&
                    p[6].isNotBlank() && expires!=null && (expires==0L || expires>now)
            }
            check(usable) { "文件中缺少可用于 X 官方 API 的有效登录 Cookie。请在 X 登录后重新导出。" }
        }
        save(site,"file",("# Netscape HTTP Cookie File\n"+lines.joinToString("\n")+"\n").toByteArray())
    }

    // Called only after the account owner confirms in the login Activity. Later WebView browsing
    // (including a cancelled account switch) cannot modify the accepted task credentials.
    fun approveWebSession(site: Site, cookiesFor: (String) -> String?) {
        // Ask WebView what it would send to each actual first-party host, without widening
        // any Cookie's Domain. Bilibili's yt-dlp extractor uses api.bilibili.com/x/player/.
        val hosts=when(site) {
            Site.BILIBILI -> listOf(site.domain,"api.bilibili.com")
            Site.X -> listOf(site.domain,"api.x.com","twitter.com")
            else -> listOf(site.domain)
        }
        val rows=hosts.flatMap { host ->
            cookiesFor("https://$host/").orEmpty().split(';').mapNotNull { entry ->
                val pair=entry.trim().split('=',limit=2)
                if (pair.size!=2 || pair[0].isBlank() || entry.any { it=='\n' || it=='\r' || it=='\t' }) null
                else "$host\tFALSE\t/\tTRUE\t0\t${pair[0]}\t${pair[1]}"
            }
        }
        if (rows.isEmpty()) throw NoSavedSession()
        if (site==Site.X && rows.none { row ->
                val p=row.split('\t')
                p[0]=="api.x.com" && p[5]=="auth_token" && p[6].isNotBlank()
            }) error("请先在 X 登录，再确认能够打开原帖。")
        val bytes=("# Netscape HTTP Cookie File\n"+rows.joinToString("\n")+"\n").toByteArray()
        check(bytes.size<=1024*1024) { "网站会话数据过大。" }
        save(site,"session",bytes)
    }

    fun hasImported(site: Site)=source(site,"file").baseFile.isFile
    fun clearImported(site: Site)=access { source(site,"file").delete() }
    fun clearWebSessions()=access { Site.entries.forEach { source(it,"session").delete() } }

    fun preferredSource(site: Site): String? = access {
        val preferred=try { preference(site).openRead().bufferedReader().use { it.readLine() } }
            catch (_:java.io.FileNotFoundException) { null }
        val order=if(preferred=="session") listOf("session","file") else listOf("file","session")
        order.firstOrNull { mode -> source(site,mode).baseFile.isFile && (site!=Site.YOUTUBE || mode=="file") }
    }

    fun snapshot(site: Site?, mode: String, id: String): File? {
        if (mode=="none") return null
        requireNotNull(site) { "这个网站暂不支持登录状态。" }
        require(mode=="file" || mode=="session")
        val destination=File(context.cacheDir,"cookie-$id.txt")
        try {
            access {
                val input=try { source(site,mode).openRead() }
                    catch (_:java.io.FileNotFoundException) { throw NoSavedSession() }
                input.use { stream -> destination.outputStream().use { stream.copyTo(it) } }
            }
            return destination
        } catch(e:Throwable) {
            destination.delete()
            throw e
        }
    }
    companion object {
        private val lock=Any()
        fun allowed(site: Site,host: String): Boolean {
            val domain=site.domain.removePrefix("www.")
            return host==domain || host.endsWith(".$domain") || (site==Site.X && (host=="twitter.com" || host.endsWith(".twitter.com")))
        }
    }
}
