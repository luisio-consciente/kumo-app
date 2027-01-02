package app.kumo.leitor

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Base64
import androidx.core.content.pm.PackageInfoCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.util.concurrent.TimeUnit

/** Procura versão nova, confere a assinatura de quem publica e deixa o pacote pronto. Quem instala é o Android, com a confirmação da pessoa. */
class Renova(private val app: Kumo) {
    var onde = "https://github.com/luisio-consciente/kumo-app/releases/download/atual/"; var provaChave = ""
    var fase = ""; private set; var pct = 0; private set; var nova = ""; private set; var notaNova = ""; private set; @Volatile private var andando = false
    var avisa: () -> Unit = {}; var recarrega: () -> Unit = {}
    private var codigo = 0; private var quer = false; private var marcada = false; private var pediu = 0L; @Volatile private var ultima = 0L
    private val luz = (app.getSystemService(Context.POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Kumo:versao").apply { setReferenceCounted(false) }
    private val pref = app.getSharedPreferences("versao", Context.MODE_PRIVATE); private val apk = File(app.cacheDir, "kumo-novo.apk")
    var sozinho: Boolean get() = pref.getBoolean("sozinho", true); set(v) = pref.edit().putBoolean("sozinho", v).apply()
    val nota: String get() = pref.getString("nota-${BuildConfig.VERSION_CODE}", "") ?: ""
    private val rede by lazy { OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(40, TimeUnit.SECONDS).build() }

    /* ---------- a página nova sem APK novo ----------
       Quase tudo no Kumo é a página. Quando só ela muda, vem um arquivo assinado por quem publica, que passa a ser mostrado no lugar da que veio no APK.
       Sem instalar nada, o Android não pergunta nada. "casca" é o menor número de APK que serve para aquela página. */
    private val folha = File(app.filesDir, "miolo.html")
    /** a versão pronta é só da página */
    @Volatile var soPagina = false; private set
    /** a versão que está na tela */
    @Volatile var versao: String = BuildConfig.VERSION_NAME; private set
    private fun maior(a: String, b: String): Boolean { val x = a.split('.').map { it.toIntOrNull() ?: 0 }; val y = b.split('.').map { it.toIntOrNull() ?: 0 }; for (i in 0 until 3) { val d = (x.getOrElse(i) { 0 }).compareTo(y.getOrElse(i) { 0 }); if (d != 0) return d > 0 }; return false }
    private fun guardada(): JSONObject? = try { pref.getString("miolo", null)?.let { JSONObject(it) } } catch (_: Exception) { null }
    private fun largaFolha() { pref.edit().remove("miolo").remove("mioloVezes").commit(); folha.delete() }
    /** A página a mostrar. A guardada tem três chances de abrir; se não abrir, volta a do APK e aquela versão não entra mais. */
    @Synchronized fun pagina(deFabrica: () -> ByteArray): ByteArray {
        versao = BuildConfig.VERSION_NAME; val f = guardada() ?: return deFabrica()
        try {
            val v = f.getString("v"); val vezes = pref.getInt("mioloVezes", 0)
            if (maior(v, BuildConfig.VERSION_NAME) && f.getInt("casca") <= BuildConfig.VERSION_CODE) {
                if (vezes >= 3) { pref.edit().putString("mioloRuim", v).commit(); Diario.anota("a página $v não abriu três vezes; voltei para a do app") }
                else { val b = folha.readBytes(); if (hexa(MessageDigest.getInstance("SHA-256").digest(b)) == f.getJSONObject("p").getString("s")) { pref.edit().putInt("mioloVezes", vezes + 1).commit(); versao = v; if (soPagina && nova == v) { soPagina = false; nova = ""; fase = "em dia" }; return b } }
            }
        } catch (e: Exception) { Diario.anota("página guardada: $e") }
        largaFolha(); return deFabrica()
    }
    /** A página abriu e falou com o app: está boa. */
    fun viva() { if (pref.getInt("mioloVezes", 0) != 0) pref.edit().putInt("mioloVezes", 0).apply() }
    private fun texto(nome: String): String? = rede.newCall(Request.Builder().url(onde + nome).header("User-Agent", "Kumo").build()).execute().use { if (it.code == 404) null else if (!it.isSuccessful) throw IOException("lista ${it.code}") else it.body.string() }
    private fun soAPagina() {
        val d = JSONObject(texto("kumo-miolo.json") ?: run { muda("em dia"); return }); val m = d.getString("m"); if (!assinada(m, d.getString("a"))) throw IllegalStateException("a assinatura não confere"); val f = JSONObject(m); val v = f.getString("v")
        if (f.getString("app") != "kumo-miolo" || !maior(v, versao) || f.getInt("casca") > BuildConfig.VERSION_CODE || v == pref.getString("mioloRuim", "")) { muda("em dia"); return }
        val p = f.getJSONObject("p"); val total = p.getInt("t"); if (total !in 1..20_000_000) throw IllegalStateException("grande demais")
        if (guardada()?.optString("v") != v || !folha.exists()) {
            pct = 0; muda("baixando"); val b = java.io.ByteArrayOutputStream(total)
            rede.newCall(Request.Builder().url(onde + p.getString("u")).header("User-Agent", "Kumo").build()).execute().use { r -> if (!r.isSuccessful) throw IOException("página ${r.code}")
                java.util.zip.GZIPInputStream(r.body.byteStream()).use { e -> val x = ByteArray(1 shl 16); while (true) { val n = e.read(x); if (n < 0) break; if (b.size() + n > total) throw IllegalStateException("veio maior"); b.write(x, 0, n) } } }
            val c = b.toByteArray(); if (hexa(MessageDigest.getInstance("SHA-256").digest(c)) != p.getString("s")) throw IllegalStateException("a página veio diferente")
            synchronized(this) { val t = File(app.filesDir, "miolo.tmp"); t.writeBytes(c); pref.edit().remove("miolo").commit(); if (!t.renameTo(folha)) { folha.delete(); if (!t.renameTo(folha)) throw IOException("não deu para guardar a página") }; pref.edit().putString("miolo", m).putInt("mioloVezes", 0).commit() }
        }
        soPagina = true; nova = v; notaNova = f.optString("nota"); muda("pronta")
    }

    fun estado(): JSONObject {
        val d = JSONObject().put("t", "versao").put("v", versao).put("pagina", soPagina).put("fase", fase).put("pct", pct).put("nova", nova).put("nota", notaNova).put("sozinho", sozinho)
        val antes = pref.getInt("codigo", 0); if (antes != BuildConfig.VERSION_CODE) { pref.edit().putInt("codigo", BuildConfig.VERSION_CODE).apply(); if (antes in 1 until BuildConfig.VERSION_CODE) { apk.delete(); d.put("chegou", versao).put("chegouNota", nota) } }
        val vista = pref.getString("vista", "") ?: ""; if (vista != versao) { pref.edit().putString("vista", versao).apply(); if (vista != "" && maior(versao, vista)) d.put("chegou", versao) }
        return d
    }
    private fun muda(f: String) { fase = f; app.tela.post { avisa(); val ja = quer; if (f != "procurando" && f != "baixando") quer = false; if (f == "pronta" && ja) instala() else espreita() } }
    private fun assinada(m: String, a: String): Boolean = try {
        val k = JSONObject(provaChave.ifEmpty { app.assets.open("chave-publica.json").use { String(it.readBytes()) } }); fun n(x: String) = BigInteger(1, Base64.decode(k.getString(x), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP))
        Signature.getInstance("SHA256withRSA").run { initVerify(KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(n("n"), n("e")))); update(m.toByteArray()); verify(Base64.decode(a, Base64.DEFAULT)) }
    } catch (e: Exception) { Diario.anota("assinatura: $e"); false }

    fun procura(pedida: Boolean) { if (!andando && (pedida || sozinho) && fase != "pronta") { andando = true; ultima = SystemClock.elapsedRealtime(); Thread({ try { vai() } finally { andando = false } }, "kumo-versao").start() } }
    private fun vai() {
        if (fase == "") muda("procurando") else muda("procurando")
        try {
            val t = rede.newCall(Request.Builder().url(onde + "kumo-celular.json").header("User-Agent", "Kumo").build()).execute().use { if (!it.isSuccessful) throw IOException("lista ${it.code}"); it.body.string() }
            val d = JSONObject(t); val m = d.getString("m"); if (!assinada(m, d.getString("a"))) throw IllegalStateException("a assinatura não confere"); val f = JSONObject(m)
            if (f.getString("app") != "kumo-celular" || f.getInt("n") <= BuildConfig.VERSION_CODE) { soAPagina(); return }
            soPagina = false
            val a = f.getJSONObject("apk"); val certo = a.getString("s"); val total = a.getLong("t"); if (total > 300_000_000) throw IllegalStateException("grande demais")
            if (apk.length() != total || soma(apk) != certo) { val h = MessageDigest.getInstance("SHA-256"); pct = 0; muda("baixando") // se já veio inteiro da outra vez, não baixa de novo
            rede.newCall(Request.Builder().url(onde + a.getString("u")).header("User-Agent", "Kumo").build()).execute().use { r ->
                if (!r.isSuccessful) throw IOException("pacote ${r.code}")
                r.body.byteStream().use { e -> apk.outputStream().use { s -> val b = ByteArray(1 shl 16); var n = 0L; while (true) { val x = e.read(b); if (x < 0) break; n += x; if (n > total) throw IllegalStateException("veio maior"); h.update(b, 0, x); s.write(b, 0, x); val p = (n * 100 / total).toInt(); if (p != pct) { pct = p; app.tela.post { avisa() } } } } }
            }
            if (hexa(h.digest()) != certo) throw IllegalStateException("o pacote veio diferente") }
            val i = app.packageManager.getPackageArchiveInfo(apk.path, 0); if (i == null || i.packageName != app.packageName || PackageInfoCompat.getLongVersionCode(i) != f.getLong("n")) throw IllegalStateException("não é o Kumo")
            nova = f.getString("v"); notaNova = f.optString("nota"); pref.edit().putString("nota-${f.getInt("n")}", notaNova).apply(); codigo = f.getInt("n"); muda("pronta")
        } catch (e: Exception) { apk.delete(); ultima = 0L; Diario.anota("versão: $e"); muda(if (e is IOException && e.message?.startsWith("lista") != true) "sem rede" else "falhou") }
    }

    private fun soma(a: File): String { val h = MessageDigest.getInstance("SHA-256"); a.inputStream().use { e -> val b = ByteArray(1 shl 16); while (true) { val n = e.read(b); if (n < 0) break; h.update(b, 0, n) } }; return hexa(h.digest()) }

    /* ---------- com o app vivo, procura ao abrir e a cada 6 horas; a versão pronta entra sozinha quando ninguém está usando ---------- */
    fun vez() { if (ultima == 0L || SystemClock.elapsedRealtime() - ultima > 6 * 3_600_000L) procura(false) }
    fun ronda() { app.tela.postDelayed({ vez(); ronda() }, 3_600_000L) }
    private fun livre() = fase == "pronta" && !soPagina && sozinho && Build.VERSION.SDK_INT >= 31 && !app.naFrente && !app.escolhendo && app.acervo.fila.corre() == false && pref.getInt("tentei", 0) != codigo
    private val aplica: Runnable = object : Runnable {
        override fun run() {
            if (livre() && app.ocupados.get() > 0) { app.tela.postDelayed(this, 30000); return }
            marcada = false; if (livre()) { pref.edit().putInt("tentei", codigo).commit(); instala(false) } // uma tentativa por versão
        }
    }
    /** Fora da tela há meio minuto e sem nada baixando: é a hora. Só na linha da tela. */
    fun espreita() {
        val l = livre(); if (l == marcada) return; marcada = l; app.tela.removeCallbacks(aplica)
        if (l) { luz.acquire(50000L); app.tela.postDelayed(aplica, 30000) }
    }
    /** A pessoa tocou no aviso da versão nova. */
    fun toque() { if (fase == "pronta") instala() else { quer = true; procura(true) } }
    fun podeMostrar() = app.naFrente || pediu > 0 && SystemClock.elapsedRealtime() - pediu < 8000
    /** O Android quis a confirmação e o Kumo está fora da tela: fica para quando a pessoa tocar no aviso. */
    fun faltaToque(sessao: Int) { try { app.packageManager.packageInstaller.abandonSession(sessao) } catch (e: Exception) { Diario.anota("sessão: $e") }; if (nova != "") { muda("pronta"); Avisos.poe(app, 3, "Kumo $nova pronto", "Toque para atualizar", "versao") } }

    fun instala(pessoa: Boolean = true) {
        if (soPagina) { app.tela.post { recarrega() }; return }
        if (pessoa) pediu = SystemClock.elapsedRealtime()
        if (!apk.exists()) { fase = ""; procura(true); return }
        Thread {
            try {
                val pi = app.packageManager.packageInstaller; val p = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL); p.setAppPackageName(app.packageName); if (Build.VERSION.SDK_INT >= 31) p.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                val id = pi.createSession(p)
                pi.openSession(id).use { s -> s.openWrite("kumo", 0, apk.length()).use { o -> apk.inputStream().use { it.copyTo(o) }; s.fsync(o) }
                    s.commit(PendingIntent.getBroadcast(app, id, Intent(app, Instalou::class.java), PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)).intentSender) }
            } catch (e: Exception) { Diario.anota("instalar: $e"); muda("falhou") }
        }.start()
    }
    fun naoDeu(m: String) { Diario.anota("instalar: $m"); muda("pronta") }
}

class Instalou : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        when (val s = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> { val r = (c.applicationContext as Kumo).renova; if (!r.podeMostrar()) { r.faltaToque(i.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, 0)); return }; @Suppress("DEPRECATION") val v: Intent? = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java) else i.getParcelableExtra(Intent.EXTRA_INTENT); if (v != null) c.startActivity(v.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            PackageInstaller.STATUS_SUCCESS -> { }
            else -> (c.applicationContext as Kumo).renova.naoDeu("$s ${i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}")
        }
    }
}
