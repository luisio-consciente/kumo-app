package app.kumo.leitor

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.os.Message
import android.view.View
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.webkit.ProfileStore
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Um site aberto dentro do Kumo. Ele não conversa com o app: quem conta o endereço, o título e a altura é esta classe. */
class Site(private val t: Tela) {
    private var v: WebView? = null; private var alvoY = 0.0; private val livres = HashSet<String>(); private var nosso = ""; private var ida = false; private var deixa = ""; private var carregando = false; private var ultimo = ""
    private var filtroJs = ""; private var fixo: ScriptHandler? = null; private var pergunta: JsResult? = null; private var x = 0; private var y = 0; private var w = 0; private var h = 0
    private val olho = object : Runnable { override fun run() { olha(); t.raiz.postDelayed(this, 450) } }
    private fun diz(tipo: String, f: JSONObject.() -> Unit = {}) = t.diz(JSONObject().put("t", tipo).apply(f))
    private fun daqui(u: Uri) = u.host == "127.0.0.1" || u.host == "localhost" || u.host == "[::1]" || u.host == "::1"

    @SuppressLint("SetJavaScriptEnabled")
    private fun monta(): WebView? {
        v?.let { return it }
        val s = try { WebView(t) } catch (e: Throwable) { Diario.anota("site: $e"); diz("erro") { put("m", "Não consegui abrir a janela do site") }; return null }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) try { WebViewCompat.setProfile(s, PERFIL) } catch (e: Exception) { Diario.anota("perfil: $e") } // cookies e contas dos sites ficam separados do Kumo
        s.setBackgroundColor(t.cor); s.visibility = View.INVISIBLE
        s.settings.apply { javaScriptEnabled = true; domStorageEnabled = true; useWideViewPort = true; loadWithOverviewMode = true; builtInZoomControls = true; displayZoomControls = false; setSupportMultipleWindows(true); javaScriptCanOpenWindowsAutomatically = false; allowFileAccess = false; allowContentAccess = false }
        CookieManager.getInstance().setAcceptThirdPartyCookies(s, false)
        s.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(a: WebView, r: WebResourceRequest): Boolean {
                val u = r.url; if (u.scheme != "http" && u.scheme != "https") return u.scheme != "about"; if (daqui(u)) return true; if (!r.isForMainFrame) return false
                val d = dominio(u.host ?: ""); if (d !in livres && r.isRedirect && ida) livres.add(d) // o endereço que a pessoa abriu mudou de casa
                if (d !in livres && u.toString() != deixa) { barrou("salto", u.toString()); return true }; return false
            }
            override fun shouldInterceptRequest(a: WebView, r: WebResourceRequest): WebResourceResponse? = if (daqui(r.url)) WebResourceResponse("text/plain", "utf-8", 403, "Recusado", emptyMap(), "".byteInputStream()) else null // nem com o Kumo
            override fun onPageStarted(a: WebView, u: String, i: Bitmap?) {
                val e = Uri.parse(u); if ((e.scheme == "http" || e.scheme == "https") && dominio(e.host ?: "") !in livres && u != deixa) { a.stopLoading(); if (a.canGoBack()) a.goBack(); barrou("salto", u); return }
                if (u != nosso && !ida) alvoY = 0.0; carregando = true; ultimo = ""; olha()
            }
            override fun onPageCommitVisible(a: WebView, u: String) { ida = false; roda(filtroJs); val p = alvoY; alvoY = 0.0; if (p > 0) rola(p); ultimo = ""; olha() }
            override fun onPageFinished(a: WebView, u: String) { ida = false; carregando = false; ultimo = ""; olha() }
            override fun doUpdateVisitedHistory(a: WebView, u: String, r: Boolean) { ultimo = ""; olha() }
            override fun onReceivedError(a: WebView, r: WebResourceRequest, e: WebResourceError) { if (r.isForMainFrame && e.errorCode != ERROR_UNKNOWN) { carregando = false; diz("erro") { put("m", "O site não respondeu") } } }
            override fun onRenderProcessGone(a: WebView, d: RenderProcessGoneDetail): Boolean { Diario.anota("o site caiu, travou=${d.didCrash()}"); val u = a.url; larga(); if (u != null) nosso = u; diz("erro") { put("m", "O site travou. Toque em tentar de novo") }; return true }
        }
        s.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(a: WebView, dialogo: Boolean, gesto: Boolean, m: Message): Boolean { // janela nova: se for do mesmo site, abre aqui; se for propaganda, para na porta
                val f = WebView(t); var foi = false
                f.webViewClient = object : WebViewClient() { override fun shouldOverrideUrlLoading(b: WebView, r: WebResourceRequest): Boolean { if (!foi) { foi = true; val u = r.url; if ((u.scheme == "http" || u.scheme == "https") && !daqui(u)) { if (dominio(u.host ?: "") in livres) a.loadUrl(u.toString()) else barrou("janela", u.toString()) }; b.post { b.destroy() } }; return true } }
                (m.obj as WebView.WebViewTransport).webView = f; m.sendToTarget(); f.postDelayed({ if (!foi) { foi = true; f.destroy() } }, 8000); return true
            }
            override fun onJsAlert(a: WebView, u: String, m: String, r: JsResult): Boolean { r.confirm(); return true } // alerta de site não trava a leitura
            override fun onJsBeforeUnload(a: WebView, u: String, m: String, r: JsResult): Boolean { r.confirm(); return true }
            override fun onJsConfirm(a: WebView, u: String, m: String, r: JsResult): Boolean { responde(false); pergunta = r; diz("pergunta") { put("de", Uri.parse(u).host ?: u); put("m", m.take(600)) }; return true }
            override fun onJsPrompt(a: WebView, u: String, m: String, d: String?, r: JsPromptResult): Boolean { r.cancel(); return true }
            override fun onPermissionRequest(r: PermissionRequest) = r.deny()
            override fun onGeolocationPermissionsShowPrompt(o: String, c: GeolocationPermissions.Callback) = c.invoke(o, false, false)
            override fun onReceivedTitle(a: WebView, x: String?) { ultimo = ""; olha() }
            override fun onShowCustomView(x: View, c: CustomViewCallback) = t.poeCheio(x, c)
            override fun onHideCustomView() = t.tiraCheio()
        }
        s.setDownloadListener { u, ua, cd, mime, _ -> if (deixa != "" && (u == deixa || URLUtil.isNetworkUrl(u))) { deixa = ""; guarda(u, ua, cd, mime) } else barrou("arquivo", u) }
        t.raiz.addView(s, 1, FrameLayout.LayoutParams(1, 1)); v = s; if (w == 0) t.lugarCedo?.let { m -> val d = m.optDouble("d", 1.0); lugar((m.optDouble("x") * d).toInt(), (m.optDouble("y") * d).toInt(), (m.optDouble("w") * d).toInt(), (m.optDouble("h") * d).toInt()) } else poeLugar()
        t.filtro?.let { filtro(it.optDouble("verm", 0.0), it.optDouble("brilho", 1.0), it.optDouble("quente", 0.0)) }
        return s
    }
    private fun barrou(que: String, u: String) = diz("barrou") { put("que", que); put("u", u) }
    private fun guarda(u: String, ua: String?, cd: String?, mime: String?) { // a pessoa mandou baixar: vai para Downloads, pelo próprio Android
        try { val n = URLUtil.guessFileName(u, cd, mime); (t.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(DownloadManager.Request(Uri.parse(u)).setTitle(n).setMimeType(mime).addRequestHeader("User-Agent", ua ?: "").setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED).setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, n)) } catch (e: Exception) { Diario.anota("baixar: $e"); diz("erro") { put("m", "Não consegui baixar o arquivo") } }
    }

    fun abre(u: String, y: Double) {
        val e = Uri.parse(u); if (e.scheme != "http" && e.scheme != "https" || e.host.isNullOrEmpty() || daqui(e)) { diz("erro") { put("m", "Esse endereço não abre aqui") }; return }
        val s = monta() ?: return; livres.clear(); vai(s, e, y); s.visibility = View.VISIBLE; t.raiz.removeCallbacks(olho); t.raiz.post(olho)
    }
    private fun vai(s: WebView, e: Uri, y: Double) { livres.add(dominio(e.host ?: "")); alvoY = y; nosso = e.toString(); ida = true; ultimo = ""; s.loadUrl(nosso) }
    fun vai(u: String, y: Double) { val e = Uri.parse(u); if (e.scheme == "http" || e.scheme == "https") if (!daqui(e)) monta()?.let { it.visibility = View.VISIBLE; vai(it, e, y) } }
    fun volta() { v?.let { if (it.canGoBack()) it.goBack() } }
    fun avanca() { v?.let { if (it.canGoForward()) it.goForward() } }
    fun recarrega() { val s = v; if (s == null) vai(nosso, 0.0) else s.reload() }
    fun para() { v?.stopLoading(); carregando = false; ultimo = "" }
    fun baixa(u: String) { deixa = u; v?.loadUrl(u) }
    fun responde(sim: Boolean) { val p = pergunta ?: return; pergunta = null; if (sim) p.confirm() else p.cancel() }
    fun lugar(a: Int, b: Int, c: Int, d: Int) { x = a; y = b; w = c; h = d; poeLugar() }
    private fun poeLugar() { val s = v ?: return; val p = s.layoutParams as FrameLayout.LayoutParams; if (p.leftMargin != x || p.topMargin != y || p.width != w || p.height != h) { p.leftMargin = x; p.topMargin = y; p.width = w.coerceAtLeast(1); p.height = h.coerceAtLeast(1); s.layoutParams = p } }
    private fun roda(js: String) { if (js != "") v?.evaluateJavascript(js, null) }
    fun rola(y: Double) = roda(VOLTA.replace("@", y.toLong().toString()))
    fun filtro(verm: Double, brilho: Double, quente: Double) { // o mesmo filtro do leitor, por cima do site
        val b = brilho.coerceIn(.2, 1.0) * 255; val k = 1 - verm.coerceIn(0.0, 1.0); val q = quente.coerceIn(0.0, 1.0); val js = FILTRO.replace("@", "${b.toInt()},${(b * k * (1 - .12 * q)).toInt()},${(b * k * (1 - .42 * q)).toInt()}"); if (js == filtroJs) return; filtroJs = js; roda(js)
        val s = v ?: return; if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) try { fixo?.remove(); fixo = WebViewCompat.addDocumentStartJavaScript(s, js, setOf("*")) } catch (e: Exception) { Diario.anota("filtro: $e") }
    }
    private fun olha() {
        val s = v ?: return
        s.evaluateJavascript(ROLAGEM) { r ->
            if (v !== s) return@evaluateJavascript; val a = try { JSONArray(r) } catch (_: Exception) { JSONArray("[0,0]") }
            val d = JSONObject().put("t", "site").put("u", s.url ?: nosso).put("titulo", s.title.orEmpty().let { if (it == s.url) "" else it }).put("y", a.optDouble(0, 0.0)).put("max", a.optDouble(1, 0.0)).put("volta", s.canGoBack()).put("avanca", s.canGoForward()).put("carregando", carregando); val x = d.toString(); if (x != ultimo) { ultimo = x; t.diz(d) }
        }
    }
    /** A maior imagem à vista no site, para a pessoa usar de capa. */
    fun escolhe() {
        val s = v
        fun nada() = diz("imagem") { put("u", "").put("w", 0).put("h", 0).put("de", s?.url ?: nosso) }
        if (s == null) { nada(); return }
        s.evaluateJavascript(ESCOLHE) { r -> val o = try { JSONObject(r) } catch (_: Exception) { null }; if (o == null) nada() else diz("imagem") { put("u", o.optString("u")).put("w", o.optInt("w")).put("h", o.optInt("h")).put("de", s.url ?: nosso) } }
    }
    fun dorme() { t.raiz.removeCallbacks(olho); v?.onPause() }
    fun acorda() { v?.let { it.onResume(); t.raiz.removeCallbacks(olho); t.raiz.post(olho) } }
    private fun larga() { t.raiz.removeCallbacks(olho); responde(false); val s = v ?: return; v = null; fixo = null; t.raiz.removeView(s); try { s.destroy() } catch (_: Exception) { } }
    fun fecha() { v?.let { it.stopLoading(); it.clearCache(true) }; larga() } // as imagens que o navegador guardou saem do celular; os cookies ficam

    companion object {
        private const val PERFIL = "sites"
        // procura entre imagens, fundos e quadros desenhados; o que não tem endereço de internet vira uma cópia pequena
        private const val ESCOLHE = """(()=>{const M=120,K=400000,V=window.visualViewport,x0=V?V.offsetLeft:0,y0=V?V.offsetTop:0,x1=x0+(V?V.width:innerWidth),y1=y0+(V?V.height:innerHeight),L=[];
const marca=/(^|[^a-z])(logo(tipo)?s?|icons?|icones?|favicon|avatars?|sprites?|emojis?)([^a-z]|$)/i,arquivo=/(^|[^a-z])(logo(tipo)?s?|icons?|icones?|favicon)([^a-z]|$)/i,nome=u=>/^data:|^blob:/.test(u)?'':u.split(/[?#]/)[0].split('/').pop();
const ve=(e,u,f)=>{const r=e.getBoundingClientRect(),w=Math.min(r.right,x1)-Math.max(r.left,x0),h=Math.min(r.bottom,y1)-Math.max(r.top,y0);if(r.width<M||r.height<M||w<40||h<40||marca.test((e.id||'')+' '+(e.getAttribute('class')||''))||arquivo.test(nome(u)))return;const c=getComputedStyle(e);if(c.visibility==='hidden'||c.display==='none'||+c.opacity===0)return;L.push([w*h,f])};
const pinta=(e,w,h)=>{if(w&&h)for(const m of[1200,900,600,400])for(const q of[.86,.7])try{const z=Math.min(1,m/Math.max(w,h)),c=document.createElement('canvas');c.width=Math.max(1,Math.round(w*z));c.height=Math.max(1,Math.round(h*z));c.getContext('2d').drawImage(e,0,0,c.width,c.height);const u=c.toDataURL('image/jpeg',q);if(u.length<=K)return{u,w:c.width,h:c.height}}catch{return null}return null};
const fora=(u,w,h,e)=>{let x;try{x=new URL(u,document.baseURI)}catch{return null}if(x.protocol==='https:')return{u:x.href,w,h};if(x.protocol==='http:')return{u:'https:'+x.href.slice(5),w,h};if(/^data:image\/(png|jpe?g|webp|gif|avif)[;,]/i.test(u)&&u.length<=K)return{u,w,h};return e?pinta(e,w,h):null};
for(const e of document.images){const u=e.currentSrc||e.src||'';ve(e,u,()=>{if(u&&(e.naturalWidth>=50||e.naturalHeight>=50))return fora(u,e.naturalWidth,e.naturalHeight,e);for(const k of['data-src','data-lazy-src','data-original','data-url','data-cfsrc']){const x=(e.getAttribute(k)||'').trim();if(x)return fora(x,0,0)}return null})}
for(const e of document.querySelectorAll('canvas'))ve(e,'',()=>pinta(e,e.width,e.height));
let n=0;for(const e of document.querySelectorAll('body *')){if(++n>6000)break;if(e.offsetWidth<M||e.offsetHeight<M)continue;const m=/url\((["']?)(.*?)\1\)/.exec(getComputedStyle(e).backgroundImage);if(m)ve(e,m[2],()=>fora(m[2],e.offsetWidth,e.offsetHeight))}
L.sort((a,b)=>b[0]-a[0]);for(const[,f]of L){const r=f();if(r)return r}return null})()"""
        private const val ALVO = "let e=document.scrollingElement||document.documentElement;const K=Symbol.for('rolagem');if(e&&e.scrollHeight<=innerHeight+8){let x=window[K]&&window[K].isConnected?window[K]:null;if(!x&&!(window[Symbol.for('vez')]=((window[Symbol.for('vez')]||0)+1)%4))x=[...document.querySelectorAll('main,section,article,div')].find(q=>q.clientHeight>innerHeight*.5&&q.scrollHeight>q.clientHeight+200&&/auto|scroll/.test(getComputedStyle(q).overflowY));if(x){window[K]=x;e=x}}"
        private const val ROLAGEM = "(()=>{$ALVO;return e?[Math.round(e.scrollTop),Math.round(e.scrollHeight-e.clientHeight)]:[0,0]})()"
        // volta para a altura em que a leitura parou; as imagens chegam aos poucos, então tenta por alguns segundos e desiste se a pessoa rolar
        private const val VOLTA = "(y=>{const t0=Date.now();let para=0,ok=0;for(const q of['wheel','touchstart','keydown','mousedown'])addEventListener(q,()=>{para=1},{once:true,passive:true});const f=()=>{if(para||Date.now()-t0>20000)return;$ALVO;if(e){const m=e.scrollHeight-e.clientHeight;e.scrollTop=Math.min(y,m);ok=m>=y-2&&Math.abs(e.scrollTop-y)<4?ok+1:0;if(ok>12)return}setTimeout(f,250)};f()})(@)"
        private const val FILTRO = "((r,g,b)=>{if(window!==window.top)return;const id='kumo-filtro',liga=r+g+b<765,f=()=>{let d=document.getElementById(id);if(!liga){d&&d.remove();return}if(!d){d=document.createElement('div');d.id=id;document.documentElement.append(d)}d.style.cssText='all:initial;position:fixed;inset:0;pointer-events:none;z-index:2147483647;mix-blend-mode:multiply;background:rgb('+r+','+g+','+b+')'};if(document.documentElement)f();else new MutationObserver((m,o)=>{if(document.documentElement){o.disconnect();f()}}).observe(document,{childList:true})})(@)"

        /** O domínio que se registra: leitor.site.com.br vira site.com.br. */
        fun dominio(h: String): String { val p = h.lowercase().removeSuffix(".").split('.'); if (p.size <= 2 || p.all { x -> x.all { it.isDigit() } }) return p.joinToString("."); val n = if (p.last().length == 2 && p[p.size - 2].let { it.length <= 3 || it == "blog" || it == "info" || it == "gouv" }) 3 else 2; return p.takeLast(n).joinToString(".") }
        private fun tam(f: File): Long = if (f.isDirectory) f.listFiles().orEmpty().sumOf { tam(it) } else f.length()
        fun peso(t: Tela): Double { val d = File(t.dataDir, "app_webview"); val L = d.listFiles().orEmpty().filter { it.name.startsWith("Profile") }; return Math.round((if (L.isEmpty()) tam(File(d, "Default/Cookies")) else L.sumOf { tam(it) }) / 104857.6) / 10.0 }
        fun limpa(t: Tela, fim: (Boolean) -> Unit) {
            try {
                if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) { val p = ProfileStore.getInstance().getOrCreateProfile(PERFIL); p.webStorage.deleteAllData(); p.cookieManager.removeAllCookies { p.cookieManager.flush(); fim(true) } }
                else { val c = CookieManager.getInstance(); WebStorage.getInstance().getOrigins { m -> for (k in m.keys) if (k.toString().trimEnd('/') != t.app.casa) WebStorage.getInstance().deleteOrigin(k.toString()) }; c.removeAllCookies { c.setCookie(t.app.casa, "kumo=${t.app.chave}; Path=/; HttpOnly; SameSite=Strict"); fim(true) } }
            } catch (e: Exception) { Diario.anota("limpar: $e"); fim(false) }
        }
    }
}
