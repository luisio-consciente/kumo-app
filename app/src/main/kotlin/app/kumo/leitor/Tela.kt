package app.kumo.leitor

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject

/** A janela do app: a mesma página do Kumo do PC, e por cima dela, quando a pessoa pede, um site. */
class Tela : ComponentActivity() {
    val app get() = application as Kumo
    lateinit var raiz: FrameLayout; private set
    private var web: WebView? = null; private var ponte: JavaScriptReplyProxy? = null; private var site: Site? = null
    var cor = Color.rgb(7, 8, 13); private set
    private var pagina = false; private var pedido = ""; private var lugar = ""; private var escolhe: ValueCallback<Array<Uri>>? = null; private var cheio: View? = null; private var fechaCheio: WebChromeClient.CustomViewCallback? = null
    private var imersa = false; private var siteCheio = false; private var teclasDeSom = false
    private val apaga = Runnable { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    private val arquivos = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val f = escolhe; escolhe = null; val d = r.data; val L = ArrayList<Uri>()
        if (r.resultCode == Activity.RESULT_OK && d != null) { d.clipData?.let { c -> for (i in 0 until c.itemCount) c.getItemAt(i).uri?.let { L.add(it) } }; if (L.isEmpty()) d.data?.let { L.add(it) } }
        f?.onReceiveValue(if (L.isEmpty()) null else L.toTypedArray())
    }
    private val avisos = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private var camera: PermissionRequest? = null
    private val pedeCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> val p = camera; camera = null; try { if (ok) p?.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE)) else p?.deny() } catch (e: Exception) { Diario.anota("câmera: $e") } }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b); WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= 28) window.attributes = window.attributes.apply { layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES }
        raiz = FrameLayout(this).apply { setBackgroundColor(cor) }; setContentView(raiz)
        ViewCompat.setOnApplyWindowInsetsListener(raiz) { v, i ->
            val s = i.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()); val t = i.getInsets(WindowInsetsCompat.Type.ime()); if (cheio != null) v.setPadding(0, 0, 0, 0) else v.setPadding(s.left, s.top, s.right, maxOf(s.bottom, t.bottom)); WindowInsetsCompat.CONSUMED
        }
        montaPagina(); vePedido(intent)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) { override fun handleOnBackPressed() = volta() })
        app.renova.avisa = { diz(app.renova.estado()) }; app.renova.recarrega = { pagina = false; web?.reload() }; app.rotina.avisa = { diz(app.rotina.estado()) }
    }
    override fun onNewIntent(i: Intent) { super.onNewIntent(i); vePedido(i) }
    private fun vaiPara(h: String) { if (pagina) web?.evaluateJavascript("location.hash=${JSONObject.quote(h)};0", null) else lugar = h }
    private fun vePedido(i: Intent?) { // um toque num aviso do Kumo, ou um endereço que veio pelo Compartilhar de outro app
        if (i?.action == "abre") { i.action = null; if ((i.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0) when (i.getStringExtra("onde")) { "downloads" -> vaiPara("downloads"); "versao" -> { vaiPara("versao"); app.renova.toque() }; "continuar" -> vaiPara("continuar"); "novos" -> vaiPara("novos"); "obra" -> vaiPara("abre:" + Uri.encode(i.getStringExtra("k").orEmpty())) }; return }
        if (i?.action != Intent.ACTION_SEND) return; val u = Regex("https?://\\S+").find(i.getStringExtra(Intent.EXTRA_TEXT) ?: "")?.value ?: return; i.action = null
        if (pagina) diz(JSONObject().put("t", "pede").put("u", u)) else pedido = u
    }
    private fun volta() {
        if (cheio != null) { fechaCheio?.onCustomViewHidden(); return }
        val w = web; if (w == null || !pagina) { moveTaskToBack(true); return }
        w.evaluateJavascript("window.kumoVolta?kumoVolta():0") { r -> if (r == null || r == "0" || r == "null") moveTaskToBack(true) }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun montaPagina() {
        val w = try { WebView(this) } catch (e: Throwable) { Diario.anota("WebView: $e"); recadoGrande("O Android System WebView está se atualizando.\nFeche o Kumo e abra de novo em um minuto."); return }
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) { recadoGrande("Atualize o app \"Android System WebView\" na Play Store e abra o Kumo de novo."); return }
        web = w; w.setBackgroundColor(cor); w.overScrollMode = View.OVER_SCROLL_NEVER; w.isVerticalScrollBarEnabled = false; w.isHapticFeedbackEnabled = false
        w.settings.apply { javaScriptEnabled = true; domStorageEnabled = true; mediaPlaybackRequiresUserGesture = false; allowFileAccess = false; textZoom = minOf(textZoom, 115); setSupportZoom(false) }
        WebViewCompat.addWebMessageListener(w, "kumoPonte", setOf(app.casa)) { _, m, _, principal, volta -> if (principal) { ponte = volta; try { m.data?.let { recado(JSONObject(it)) } } catch (e: Exception) { Diario.anota("recado: $e") } } }
        w.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                val u = r.url.toString(); if (u == app.casa || u.startsWith(app.casa + "/")) return false
                if (r.isForMainFrame) { if (u.startsWith("http")) diz(JSONObject().put("t", "pede").put("u", u)); return true }; return !u.startsWith("http")
            }
            override fun onReceivedError(v: WebView, r: WebResourceRequest, e: WebResourceError) { if (r.isForMainFrame) { Diario.anota("página: ${e.description}"); v.postDelayed({ if (web === v) v.loadUrl(app.casa + "/") }, 600) } }
            override fun onRenderProcessGone(v: WebView, d: RenderProcessGoneDetail): Boolean { Diario.anota("a página caiu, travou=${d.didCrash()}"); derruba(v); if (web === v) { web = null; ponte = null; pagina = false; site?.fecha(); site = null; if (!isDestroyed) montaPagina() }; return true }
        }
        w.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(v: WebView, f: ValueCallback<Array<Uri>>, p: FileChooserParams): Boolean {
                escolhe?.onReceiveValue(null); escolhe = f; val so = p.acceptTypes.orEmpty().filter { it.isNotBlank() }; val soImagem = so.isNotEmpty() && so.all { it.startsWith("image/") }
                val i = Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType(if (soImagem) "image/*" else "*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, p.mode == FileChooserParams.MODE_OPEN_MULTIPLE)
                return try { arquivos.launch(i); true } catch (e: Exception) { escolhe = null; Diario.anota("arquivos: $e"); false }
            }
            override fun onConsoleMessage(m: ConsoleMessage): Boolean { if (m.messageLevel() == ConsoleMessage.MessageLevel.ERROR) Diario.anota("página: ${m.message()} (${m.lineNumber()})"); return true }
            /** A câmera só para a página do próprio Kumo (ler o quadrado do PC), e só com o sim da pessoa na pergunta do Android. */
            override fun onPermissionRequest(r: PermissionRequest) {
                if (r.origin.toString().trimEnd('/') != app.casa || r.resources.toList() != listOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE)) { r.deny(); return }
                if (checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) r.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
                else { camera?.deny(); camera = r; try { pedeCamera.launch(android.Manifest.permission.CAMERA) } catch (e: Exception) { camera = null; r.deny() } }
            }
            override fun onPermissionRequestCanceled(r: PermissionRequest) { if (camera === r) camera = null }
            override fun onShowCustomView(v: View, c: CustomViewCallback) = poeCheio(v, c)
            override fun onHideCustomView() = tiraCheio()
        }
        raiz.addView(w, 0, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        CookieManager.getInstance().setCookie(app.casa, "kumo=${app.chave}; Path=/; HttpOnly; SameSite=Strict") { w.loadUrl(app.casa + "/") }
    }
    private fun derruba(v: WebView) { (v.parent as? FrameLayout)?.removeView(v); try { v.destroy() } catch (_: Exception) { } }
    private fun recadoGrande(t: String) { raiz.addView(TextView(this).apply { text = t; textSize = 18f; setTextColor(Color.WHITE); textAlignment = View.TEXT_ALIGNMENT_CENTER; setPadding(60, 0, 60, 0) }, FrameLayout.LayoutParams(MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, android.view.Gravity.CENTER)) }

    fun poeCheio(v: View, c: WebChromeClient.CustomViewCallback) { if (cheio != null) { c.onCustomViewHidden(); return }; cheio = v; fechaCheio = c; raiz.addView(v, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)); v.setBackgroundColor(Color.BLACK); barras() }
    fun tiraCheio() { cheio?.let { raiz.removeView(it) }; cheio = null; fechaCheio = null; barras() }
    /** Na leitura as barras do Android saem; puxar da borda mostra por um instante. */
    private fun barras() {
        val c = WindowCompat.getInsetsController(window, raiz); c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (imersa || siteCheio || cheio != null) c.hide(WindowInsetsCompat.Type.systemBars()) else c.show(WindowInsetsCompat.Type.systemBars()); ViewCompat.requestApplyInsets(raiz)
    }
    private fun pinta(c: Int) { cor = c; raiz.setBackgroundColor(c); web?.setBackgroundColor(c); val claro = ColorUtils.calculateLuminance(c) > .5; WindowCompat.getInsetsController(window, raiz).apply { isAppearanceLightStatusBars = claro; isAppearanceLightNavigationBars = claro } }

    fun diz(d: JSONObject) { val p = ponte ?: return; try { p.postMessage(d.toString()) } catch (e: Exception) { Diario.anota("ponte: $e") } }
    private fun JSONObject.n(k: String) = optDouble(k, 0.0).let { if (it.isNaN()) 0.0 else it }
    private fun recado(m: JSONObject) {
        when (m.optString("a")) {
            "pronto" -> { pagina = true; if (lugar != "") { vaiPara(lugar); lugar = "" }; if (pedido != "") { diz(JSONObject().put("t", "pede").put("u", pedido)); pedido = "" } }
            "rotina" -> { val p = m.optJSONObject("p"); if (p != null) app.rotina.novo(p) else diz(app.rotina.estado()) }
            "contou" -> app.rotina.contou()
            "lendo" -> Thread { Quadro.guarda(app, m) }.start()
            "quadro" -> { val foi = Quadro.poeNaTela(this); diz(app.rotina.estado().put("pos", if (foi) 1 else 0)) }
            "versao" -> { app.renova.viva(); diz(app.renova.estado()) }
            "procura" -> app.renova.procura(true)
            "sozinho" -> { app.renova.sozinho = m.optString("v") == "1"; diz(app.renova.estado()); app.renova.procura(false) }
            "reabre" -> if (m.optInt("so") == 0 || !app.escolhendo) app.renova.instala()
            "cor" -> try { pinta(Color.parseColor(m.optString("c"))) } catch (_: IllegalArgumentException) { }
            "abre" -> (site ?: Site(this).also { site = it }).abre(m.optString("u"), m.n("y"))
            "lugar" -> { val d = m.n("d").coerceAtLeast(.5); site?.lugar((m.n("x") * d).toInt(), (m.n("y") * d).toInt(), (m.n("w") * d).toInt(), (m.n("h") * d).toInt()); site ?: run { lugarCedo = m } }
            "fecha" -> { site?.fecha(); site = null; siteCheio = false; barras() }
            "volta" -> site?.volta()
            "avanca" -> site?.avanca()
            "recarrega" -> site?.recarrega()
            "para" -> site?.para()
            "vai" -> site?.vai(m.optString("u"), m.n("y"))
            "rola" -> site?.rola(m.n("y"))
            "baixa" -> site?.baixa(m.optString("u"))
            "filtro" -> { filtro = m; site?.filtro(m.n("verm"), m.n("brilho"), m.n("quente")) }
            "responde" -> site?.responde(m.optString("v") == "1")
            "escolhe" -> { val s = site; if (s != null) s.escolhe() else diz(JSONObject().put("t", "imagem").put("u", "").put("w", 0).put("h", 0).put("de", "")) }
            "limpa" -> Site.limpa(this) { diz(JSONObject().put("t", "limpou").put("certo", it)) }
            "tamanho" -> Thread { val mb = Site.peso(this); runOnUiThread { diz(JSONObject().put("t", "tamanho").put("mb", mb)) } }.start()
            "cheia" -> { siteCheio = !siteCheio; barras() }
            "imersa" -> { val v = m.optInt("v") == 1; if (v != imersa) { imersa = v; barras() } }
            "acesa" -> { lendo = m.optInt("v") == 1; if (lendo) acende() else { raiz.removeCallbacks(apaga); apaga.run() } }
            "volume" -> teclasDeSom = m.optInt("v") == 1
            "copia" -> (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Kumo", m.optString("x")))
            "avisos" -> if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) avisos.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    var lugarCedo: JSONObject? = null; private set
    var filtro: JSONObject? = null; private set

    private var lendo = false; private var toque = 0L
    private fun acende() { toque = SystemClock.uptimeMillis(); window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); raiz.removeCallbacks(apaga); raiz.postDelayed(apaga, 10 * 60000L) } // lendo, a tela não apaga; dez minutos sem toque e ela volta ao normal
    override fun dispatchTouchEvent(e: MotionEvent): Boolean { if (lendo && SystemClock.uptimeMillis() - toque > 5000) acende(); return super.dispatchTouchEvent(e) }
    override fun dispatchKeyEvent(e: KeyEvent): Boolean { // virar a página com os botões de volume, se a pessoa ligar isso
        if (teclasDeSom && imersa && (e.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || e.keyCode == KeyEvent.KEYCODE_VOLUME_UP)) { if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) web?.evaluateJavascript("window.kumoVira&&kumoVira(${if (e.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) 1 else -1})", null); return true }
        return super.dispatchKeyEvent(e)
    }
    override fun onStop() { web?.evaluateJavascript("window.kumoSite&&kumoSite.anota();window.kumoBib&&kumoBib.fecha();0", null); web?.onPause(); site?.dorme(); super.onStop(); app.escolhendo = escolhe != null; app.naTela(false) }
    override fun onStart() { super.onStart(); web?.onResume(); site?.acorda(); app.naTela(true); raiz.postDelayed({ app.renova.vez() }, 12000) }
    override fun onDestroy() { app.renova.avisa = {}; app.renova.recarrega = {}; raiz.removeCallbacks(apaga); site?.fecha(); site = null; web?.let { derruba(it) }; web = null; ponte = null; super.onDestroy() }
}
