package io.feather.videodownloader.android

import android.app.Application
import androidx.lifecycle.*
import io.feather.videodownloader.android.core.*
import io.feather.videodownloader.android.data.*
import io.feather.videodownloader.android.download.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.UUID

data class SiteLoginPrompt(val source:String, val optional:Boolean=false) : java.io.Serializable {
    val site:Site get()=requireNotNull(credentialSite(source))
}

class MainViewModel(application: Application, private val saved: SavedStateHandle):AndroidViewModel(application) {
    private val app=application as FeiyuApp
    private val dao=app.database.tasks()
    val tasks=dao.observe().stateIn(viewModelScope,SharingStarted.WhileSubscribed(5000),emptyList())
    val allowMobile=app.settings.allowMobile.stateIn(viewModelScope,SharingStarted.WhileSubscribed(5000),false)
    val text=saved.getStateFlow("input","");val quality=MutableStateFlow(Quality.BEST)
    val xPreviewPost=saved.getStateFlow<String?>("xPreviewPost",null)
    val loginPrompt=saved.getStateFlow<SiteLoginPrompt?>("loginPrompt",null)
    private val handledLoginRequests=mutableSetOf<String>()
    private var waiting=emptyList<DownloadTask>()
    val preview=MutableStateFlow<MediaInfo?>(null);val busy=MutableStateFlow(false);val ready=MutableStateFlow(false)
    val message=MutableStateFlow<String?>(null);val tab=MutableStateFlow(0)
    private var previewJob: Job?=null
    private var previewRevision=0L
    init {
        viewModelScope.launch { try{if(!DownloadService.running)MediaPublisher(app,dao).recover();ready.value=true}catch(_:Exception){message.value="无法读取任务记录，请检查手机剩余空间后重新打开应用。"} }
        viewModelScope.launch {
            dao.observe().collect { records ->
                waiting=records.asReversed().filter { it.status.awaitsLogin }
                val live=records.filter { it.status.active || it.status==TaskState.QUEUED || it.status.awaitsLogin }
                    .mapTo(mutableSetOf()) { it.id }
                handledLoginRequests.removeAll { !it.startsWith("preview:") && it !in live }
                showNextLogin()
            }
        }
        viewModelScope.launch { app.downloadNotice.filterNotNull().collect{message.value=it} }
    }
    fun setInput(value:String) {
        saved["input"]=value
        saved.remove<String>("pendingPreview")?.let { oldUrl ->
            handledLoginRequests.remove("preview:$oldUrl")
            val oldSite=credentialSite(oldUrl)
            if (oldSite!=null && loginPrompt.value?.source==oldUrl && waiting.none { credentialSite(it.source)==oldSite }) {
                saved["loginPrompt"]=null
                showNextLogin()
            }
        }
        saved["xPreviewPost"]=null
        previewRevision++
        preview.value=null
        busy.value=false
        previewJob?.cancel()
    }
    private fun pendingLogins():List<Pair<String,SiteLoginPrompt>> = buildList {
        saved.get<String>("pendingPreview")?.let { url ->
            if (credentialSite(url)!=null) add("preview:$url" to SiteLoginPrompt(url,saved["previewOptional"] ?: false))
        }
        waiting.forEach { task -> if (credentialSite(task.source)!=null) {
            add(task.id to SiteLoginPrompt(task.source,task.status==TaskState.WAITING_X_MEDIA))
        } }
    }
    private fun showNextLogin() {
        if (loginPrompt.value==null) pendingLogins().firstOrNull { (key,prompt) -> !prompt.optional && key !in handledLoginRequests }
            ?.let { (_,prompt) -> saved["loginPrompt"]=prompt }
    }
    fun reauthorizeX(task:DownloadTask) {
        if (credentialSite(task.source)!=Site.X) return
        viewModelScope.launch {
            if(dao.offerXReauthorization(task.id,X_MEDIA_MESSAGE)>0) showLogin(task.source)
        }
    }
    fun showLogin(url:String) {
        if (credentialSite(url)!=null) saved["loginPrompt"]=SiteLoginPrompt(url)
    }
    private fun handleLoginRequests(site:Site) {
        pendingLogins().forEach { (id,prompt) -> if(prompt.site==site) handledLoginRequests.add(id) }
        if (loginPrompt.value?.site==site) saved["loginPrompt"]=null
    }
    fun dismissLogin(site:Site) {
        if (loginPrompt.value?.site!=site) return
        handleLoginRequests(site)
        showNextLogin()
    }
    fun importAndContinue(site:Site, uri:android.net.Uri) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { io.feather.videodownloader.android.web.CookieVault(app).import(site, uri) }
                loginFinished(site)
            } catch (e:Exception) {
                message.value=e.message
                dismissLogin(site)
            }
        }
    }
    fun loginFinished(site:Site) {
        handleLoginRequests(site)
        viewModelScope.launch {
            ready.first { it }
            val resumed=dao.resumeLoginTasks(site)
            handledLoginRequests.addAll(resumed)
            if (resumed.isNotEmpty()) {
                runCatching { DownloadService.start(app) }.onFailure {
                    dao.interruptLoginTasks(resumed)
                    message.value="请回到飞羽任务页重试下载。"
                }
            }
            val pending=saved.get<String>("pendingPreview")
            if (pending!=null && credentialSite(pending)==site && ShareLinks.parse(text.value).firstOrNull()==pending) {
                inspect(false)
            }
            showNextLogin()
        }
    }
    fun inspect(allowPrompt:Boolean=true){
        val revision=++previewRevision
        val input=text.value
        previewJob?.cancel()
        previewJob=viewModelScope.launch {
            val id="preview-${UUID.randomUUID()}";busy.value=true;preview.value=null;message.value=null
            try {
                val url=ShareLinks.parse(input).firstOrNull() ?: error("请粘贴视频链接或完整分享文案。")
                if (allowPrompt) handledLoginRequests.remove("preview:$url")
                saved.remove<String>("pendingPreview")
                saved["xPreviewPost"]=null
                val info=app.engine.authenticated(id,url,"auto") { cookie -> app.engine.probe(id,url,cookie) }
                if(revision==previewRevision) preview.value=info
            } catch(e:CancellationException){throw e}
            catch(e:LoginNeeded){
                if(revision!=previewRevision)return@launch
                val original=ShareLinks.parse(input).first()
                saved["pendingPreview"]=original
                saved["previewOptional"]=e.optional
                if (e.optional) saved["xPreviewPost"]=original
                message.value=e.message
                showNextLogin()
            }
            catch(e:XMediaUnavailable) {
                if (revision==previewRevision) {
                    val original=ShareLinks.parse(input).first()
                    if (isXPost(original)) {
                        saved["pendingPreview"]=original
                        saved["previewOptional"]=true
                        saved["xPreviewPost"]=original
                    }
                    message.value=e.message
                }
            }
            catch(e:Exception){if(revision==previewRevision) message.value=readableError(e.message ?: "解析失败")}
            finally{withContext(NonCancellable+Dispatchers.IO){app.engine.cancel(id);app.engine.cleanup(id)};if(revision==previewRevision) busy.value=false}
        }
    }
    fun enqueue(){viewModelScope.launch {
        if(!ready.value)return@launch
        message.value=null
        try {
            val urls=ShareLinks.parse(text.value);check(urls.isNotEmpty()){"请先粘贴视频链接或分享文案。"}
            val existing=dao.all().filter{it.status.active || it.status==TaskState.QUEUED || it.status.awaitsLogin}.map{it.source}.toSet()
            val added=urls.filterNot{it in existing}.map { DownloadTask(source=it,quality=quality.value.name) }
            check(added.isNotEmpty()){"这些链接已在任务列表中。"}
            added.forEach { dao.put(it) }
            try { DownloadService.start(app) } catch(e:Exception){added.forEach{dao.put(it.copy(state=TaskState.INTERRUPTED.name,error="无法启动后台任务，请回到应用后重试。"))};throw e}
            setInput("");tab.value=1
        } catch(e:Exception){message.value=readableError(e.message ?: "无法添加任务")}
    } }
    fun retry(task:DownloadTask){viewModelScope.launch {
        if(task.status.active || task.status==TaskState.QUEUED)return@launch
        handledLoginRequests.remove(task.id)
        dao.put(task.copy(state=TaskState.QUEUED.name,authentication="auto",error=null,outputUri=null,pendingUri=null,bytes=0,total=null,speed=null,eta=null))
        runCatching{DownloadService.start(app,task.id)}.onFailure{dao.put(task.copy(state=TaskState.INTERRUPTED.name,error="请在应用前台重试。"))}
    }}
    fun cancel(task:DownloadTask){DownloadService.cancel(app,task.id)}
    fun remove(task:DownloadTask){viewModelScope.launch{if(!task.status.active && task.status!=TaskState.QUEUED && dao.removeIfState(task.id,task.state)>0){withContext(Dispatchers.IO){app.engine.cleanup(task.id)}}}}
    fun mobile(value:Boolean){viewModelScope.launch{app.settings.setMobile(value)}}
    override fun onCleared(){previewJob?.cancel();super.onCleared()}
}
