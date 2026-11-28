package io.feather.videodownloader.android.web

import android.app.Activity
import android.os.*
import android.webkit.*
import android.widget.*
import android.view.ViewGroup
import io.feather.videodownloader.android.core.Site

class SiteSessionActivity : Activity() {
    private var view: WebView?=null
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val site=runCatching{Site.valueOf(intent.getStringExtra("site") ?: "")}.getOrElse{finish();return}
        val manager=CookieManager.getInstance();manager.setAcceptCookie(true)
        if(intent.getBooleanExtra("clear",false)) {
            manager.removeAllCookies { manager.flush();WebStorage.getInstance().deleteAllData();finish() };return
        }
        val layout=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(16,16,16,0)}
        layout.addView(TextView(this).apply{text="${site.label} · ${site.domain}\n请自行完成登录或验证，完成后返回飞羽。";textSize=15f;setPadding(8,8,8,12)})
        val continuing=intent.getBooleanExtra("continue",false)
        layout.addView(Button(this).apply {
            text=if(continuing) "完成登录并继续" else "完成，返回飞羽下载"
            setOnClickListener {
                try {
                    CookieVault(this@SiteSessionActivity).approveWebSession(site,manager::getCookie)
                    manager.flush()
                } catch(e:Exception) {
                    Toast.makeText(this@SiteSessionActivity,e.message ?: "无法保存网站登录状态。",Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                setResult(RESULT_OK, android.content.Intent().putExtra("site",site.name))
                finish()
            }
        })
        if(continuing) layout.addView(Button(this).apply {
            text="改用已导出的 Cookie 文件"
            setOnClickListener {
                setResult(RESULT_OK, android.content.Intent().putExtra("site",site.name).putExtra("import",true))
                finish()
            }
        })
        if(continuing) layout.addView(Button(this).apply {
            text="稍后"
            setOnClickListener { setResult(RESULT_CANCELED);finish() }
        })
        val web=WebView(this);view=web
        web.settings.javaScriptEnabled=true;web.settings.domStorageEnabled=true
        web.settings.allowFileAccess=false;web.settings.allowContentAccess=false
        web.settings.mediaPlaybackRequiresUserGesture=true
        manager.setAcceptThirdPartyCookies(web,false)
        web.webViewClient=object:WebViewClient(){
            override fun shouldOverrideUrlLoading(v:WebView,r:WebResourceRequest):Boolean {
                val u=r.url;val h=u.host ?: return true
                if(u.scheme!="https")return true
                if(h=="accounts.google.com") {
                    Toast.makeText(this@SiteSessionActivity,"Google 不支持此内嵌登录方式，可返回后主动导入 Cookie 文件。",Toast.LENGTH_LONG).show();return true
                }
                val root=site.domain.removePrefix("www.")
                return !(h==root || h.endsWith(".$root") || (site==Site.X && (h=="twitter.com" || h.endsWith(".twitter.com"))))
            }
        }
        layout.addView(web,LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,0,1f));setContentView(layout)
        val post=intent.getStringExtra("source")?.takeIf {
            site==Site.X && io.feather.videodownloader.android.core.credentialSite(it)==Site.X
        }
        web.loadUrl(post ?: "https://${site.domain}/")
    }
    override fun onDestroy(){view?.apply{stopLoading();clearHistory();destroy()};view=null;super.onDestroy()}
}
