package app.kumo.leitor

import android.content.Context
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** Uma visita leve ao site de cada extensão da lista, para a pessoa saber se ele está no ar antes de instalar. O que viu vale 12 horas. */
class Olhada(ctx: Context, private val motor: Motor, private val net: Rede, private val ua: () -> String) {
    private class Vista(val u: String, val s: String, val ms: Long, val t: Long)
    private val arq = File(ctx.filesDir, "visitas.json"); private val vistas = ConcurrentHashMap<String, Vista>(); private val vagas = Semaphore(6, true)
    private val rede = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS).callTimeout(8, TimeUnit.SECONDS).build()
    private val porta = Regex("_cf_chl_opt|cf-chl-|<title>\\s*Just a moment", RegexOption.IGNORE_CASE); private val robo = Regex("captcha|challenge|ddos-guard|just a moment|attention required|verify you are human|are you a robot", RegexOption.IGNORE_CASE)
    init { try { val d = JSONObject(arq.readText()); for (k in d.keys()) { val a = d.getJSONArray(k); vistas[k] = Vista(a.getString(0), a.getString(1), a.getLong(2), a.getLong(3)) } } catch (_: Exception) { } }

    fun olha(p: String, nova: Boolean): JSONObject {
        val u = motor.site(p); val site = u.toHttpUrlOrNull()?.host.orEmpty().removePrefix("www.")
        fun r(s: String, ms: Long) = JSONObject().put("p", p).put("s", s).put("ms", ms).put("site", site)
        if (site == "") return r("", 0)
        vistas[p]?.takeIf { !nova && it.u == u && System.currentTimeMillis() - it.t < 12 * 3_600_000L }?.let { return r(it.s, it.ms) }
        vagas.acquire()
        try {
            if (net.estado() == 0) return r("", 0).put("off", 1)
            val a = System.currentTimeMillis(); val (s, ms) = visita(u); if (s == "fora" && net.estado() < 2) return r("", 0).put("off", 1) // foi a internet da pessoa que caiu, não o site
            vistas[p] = Vista(u, s, ms, a); guarda(); return r(s, ms)
        } finally { vagas.release() }
    }
    private fun visita(u: String): Pair<String, Long> {
        val a = System.currentTimeMillis()
        return try {
            rede.newCall(Request.Builder().url(u).header("User-Agent", ua()).header("Accept", "text/html,application/xhtml+xml,*/*;q=0.8").header("Accept-Language", "pt-BR,pt;q=0.9,en;q=0.6").build()).execute().use { r ->
                val ms = System.currentTimeMillis() - a; val t = try { val s = r.body.source(); s.request(65536); s.buffer.snapshot(minOf(s.buffer.size, 65536L).toInt()).utf8() } catch (_: IOException) { "" }
                val pede = r.header("cf-mitigated") != null || porta.containsMatchIn(t) || (r.code == 403 || r.code == 429 || r.code == 503) && robo.containsMatchIn(t)
                (if (pede) "robo" else if (r.code in 200..399) "ok" else "fora") to ms
            }
        } catch (_: Exception) { "fora" to System.currentTimeMillis() - a }
    }
    @Synchronized private fun guarda() { try { val d = JSONObject(); for ((k, v) in vistas) d.put(k, JSONArray(listOf(v.u, v.s, v.ms, v.t))); val t = File(arq.path + ".parte"); t.writeText(d.toString()); t.renameTo(arq) } catch (e: IOException) { Diario.anota("visitas: $e") } }
}
