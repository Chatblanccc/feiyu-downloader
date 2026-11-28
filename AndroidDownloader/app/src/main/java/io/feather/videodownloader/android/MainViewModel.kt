package io.feather.videodownloader.android

import android.app.Application
import androidx.lifecycle.*
import io.feather.videodownloader.android.core.*
import io.feather.videodownloader.android.data.*
import io.feather.videodownloader.android.download.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.UUID

class MainViewModel(application: Application, private val saved: SavedStateHandle):AndroidViewModel(application) {
    private val app=application as FeiyuApp
    private val dao=app.database.tasks()
    val tasks=dao.observe().stateIn(viewModelScope,SharingStarted.WhileSubscribed(5000),emptyList())
    val allowMobile=app.settings.allowMobile.stateIn(viewModelScope,SharingStarted.WhileSubscribed(5000),false)
    val text=saved.getStateFlow("input","");val quality=MutableStateFlow(Quality.BEST)
    val loginSite=saved.getStateFlow<String?>("loginSite",null)
    private val promptedSites=mutableSetOf<Site>()
    private var waiting=emptyList<DownloadTask>()
    val preview=MutableStateFlow<MediaInfo?>(null);val busy=MutableStateFlow(false);val ready=MutableStateFlow(false)
    val message=MutableStateFlow<String?>(null);val tab=MutableStateFlow(0)
    private var previewJob: Job?=null
    init {
        viewModelScope.launch { try{if(!DownloadService.running)MediaPublisher(app,dao).recover();ready.value=true}catch(_:Exception){message.value="无法读取任务记录，请检查手机剩余空间后重新打开应用。"} }
        viewModelScope.launch {
            dao.observe().collect { records ->
                waiting=records.filter { it.status==TaskState.WAITING_LOGIN }
                showNextLogin()
            }
        }
        viewModelScope.launch { app.downloadNotice.filterNotNull().collect{message.value=it} }
    }
    fun setInput(value:String){saved["input"]=value;saved.remove<String>("pendingPreview");preview.value=null;previewJob?.cancel()}
    private fun showNextLogin() {
        if (loginSite.value != null) return
        val pending = buildList {
            saved.get<String>("pendingPreview")?.let { credentialSite(it) }?.let { add(it) }
            waiting.mapNotNullTo(this) { credentialSite(it.source) }
        }
        pending.firstOrNull { it !in promptedSites }?.let(::showLogin)
    }
    fun showLogin(site:Site) {
        promptedSites.add(site)
        saved["loginSite"]=site.name
    }
    fun dismissLogin() {
        loginSite.value?.let { promptedSites.add(Site.valueOf(it)) }
        saved["loginSite"]=null
        showNextLogin()
    }
    fun importAndContinue(site:Site, uri:android.net.Uri) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { io.feather.videodownloader.android.web.CookieVault(app).import(site, uri) }
                loginFinished(site)
            } catch (e:Exception) {
                message.value=e.message
                dismissLogin()
            }
        }
    }
    fun loginFinished(site:Site) {
        promptedSites.add(site)
        if (loginSite.value==site.name) saved["loginSite"]=null
        viewModelScope.launch {
            ready.first { it }
            val resumed=dao.resumeLoginTasks(site)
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
        previewJob?.cancel()
        previewJob=viewModelScope.launch {
            val id="preview-${UUID.randomUUID()}";busy.value=true;preview.value=null;message.value=null
            try {
                val url=ShareLinks.parse(text.value).firstOrNull() ?: error("请粘贴视频链接或完整分享文案。")
                if (allowPrompt) credentialSite(url)?.let(promptedSites::remove)
                saved.remove<String>("pendingPreview")
                preview.value=app.engine.authenticated(id,url,"auto") { cookie -> app.engine.probe(id,url,cookie) }
            } catch(e:CancellationException){throw e}
            catch(e:LoginNeeded){
                saved["pendingPreview"]=ShareLinks.parse(text.value).firstOrNull()
                message.value=e.message
                showNextLogin()
            }
            catch(e:Exception){message.value=readableError(e.message ?: "解析失败")}
            finally{withContext(NonCancellable+Dispatchers.IO){app.engine.cancel(id);app.engine.cleanup(id)};busy.value=false}
        }
    }
    fun enqueue(){viewModelScope.launch {
        if(!ready.value)return@launch
        message.value=null
        try {
            val urls=ShareLinks.parse(text.value);check(urls.isNotEmpty()){"请先粘贴视频链接或分享文案。"}
            val existing=dao.all().filter{it.status.active || it.status==TaskState.QUEUED || it.status==TaskState.WAITING_LOGIN}.map{it.source}.toSet()
            val added=urls.filterNot{it in existing}.map { DownloadTask(source=it,quality=quality.value.name) }
            check(added.isNotEmpty()){"这些链接已在任务列表中。"}
            added.mapNotNull { credentialSite(it.source) }.forEach(promptedSites::remove)
            added.forEach { dao.put(it) }
            try { DownloadService.start(app) } catch(e:Exception){added.forEach{dao.put(it.copy(state=TaskState.INTERRUPTED.name,error="无法启动后台任务，请回到应用后重试。"))};throw e}
            setInput("");tab.value=1
        } catch(e:Exception){message.value=readableError(e.message ?: "无法添加任务")}
    } }
    fun retry(task:DownloadTask){viewModelScope.launch {
        if(task.status.active || task.status==TaskState.QUEUED)return@launch
        dao.put(task.copy(state=TaskState.QUEUED.name,error=null,outputUri=null,pendingUri=null,bytes=0,total=null,speed=null,eta=null))
        runCatching{DownloadService.start(app,task.id)}.onFailure{dao.put(task.copy(state=TaskState.INTERRUPTED.name,error="请在应用前台重试。"))}
    }}
    fun cancel(task:DownloadTask){DownloadService.cancel(app,task.id)}
    fun remove(task:DownloadTask){viewModelScope.launch{if(!task.status.active && task.status!=TaskState.QUEUED && dao.removeIfState(task.id,task.state)>0){withContext(Dispatchers.IO){app.engine.cleanup(task.id)}}}}
    fun mobile(value:Boolean){viewModelScope.launch{app.settings.setMobile(value)}}
    override fun onCleared(){previewJob?.cancel();super.onCleared()}
}
