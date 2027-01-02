package app.kumo.leitor

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.TreeMap
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * O que o Kumo faz sozinho no celular: olhar se saiu capítulo novo e deixar os próximos já baixados, só no Wi-Fi.
 * Quem decide é a página, que manda um plano com as obras e o ponto de cada uma; aqui o plano é cumprido, com o app aberto ou fechado.
 */
class Rotina(private val app: Kumo, private val rede: Rede) {
    private val arqPlano = File(app.filesDir, "rotina.json"); private val arqMem = File(app.filesDir, "rotina-memoria.json")
    @Volatile private var plano = le(arqPlano); private val mem = le(arqMem)
    private val fio = Executors.newSingleThreadExecutor { Thread(it, "kumo-rotina").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    /** Há o que contar à página: capítulo novo, ou uma fonte que não deixou baixar. */
    var avisa: () -> Unit = {}
    private var comWifi = false

    private fun le(a: File) = try { if (a.exists()) JSONObject(a.readText()) else JSONObject() } catch (e: Exception) { Diario.anota("rotina: $e"); JSONObject() }
    private fun poe(a: File, d: String) { try { val t = File(a.path + ".parte"); t.writeText(d); if (!t.renameTo(a)) throw IOException("não troquei o arquivo") } catch (e: IOException) { Diario.anota("rotina: $e") } }
    private fun grupo(k: String): JSONObject = mem.optJSONObject(k) ?: JSONObject().also { mem.put(k, it) }
    private fun grava() = synchronized(mem) {
        val velho = System.currentTimeMillis() - 3 * DIA; val t = grupo("tentou"); for (k in t.keys().asSequence().toList()) if (t.optLong(k) < velho) t.remove(k)
        val n = grupo("nao"); for (k in n.keys().asSequence().toList().sortedByDescending { n.optLong(it) }.drop(400)) n.remove(k)
        poe(arqMem, mem.toString())
    }
    private fun obras(): List<JSONObject> { val a = plano.optJSONArray("obras") ?: return emptyList(); return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.filter { EOBRA.matches(it.txt("id")) } }

    /* ---------- o que a página pede ---------- */
    fun novo(p: JSONObject) = fio.execute {
        try { plano = p; poe(arqPlano, p.toString()); marca(); app.pronto.get(); limpa(); abastece { true } } catch (e: Throwable) { Diario.anota("rotina: $e") }
        app.tela.post { avisa() }
    }
    fun estado(): JSONObject = synchronized(mem) {
        val n = grupo("novos"); JSONObject().put("t", "rotina").put("erros", JSONObject(grupo("erros").toString())).put("novos", JSONArray(n.keys().asSequence().map { k -> JSONObject(n.getJSONObject(k).toString()).put("k", k) }.toList())).put("quadros", Quadro.quantos(app)).put("fixa", if (Quadro.pode(app)) 1 else 0)
    }
    /** A página já mostrou os capítulos novos: o aviso do sistema não precisa repetir. */
    fun contou() { synchronized(mem) { mem.remove("novos") }; grava(); Avisos.tira(app, 4) }
    /** A pessoa apagou ou cancelou o que veio sozinho: não volta. */
    fun dispensa(caps: List<String>) { if (caps.isEmpty()) return; synchronized(mem) { val t = System.currentTimeMillis(); for (c in caps) grupo("nao").put(c, t) }; grava() }
    fun naoDeu(g: Pega, motivo: String) { synchronized(mem) { grupo("tentou").put(g.cap, System.currentTimeMillis()); grupo("erros").put(g.obra, "capítulo ${g.num}: $motivo") }; grava(); app.tela.post { avisa() } }
    fun deu(g: Pega) { if (synchronized(mem) { grupo("erros").remove(g.obra) } != null) { grava(); app.tela.post { avisa() } } }
    /** Chegou o Wi-Fi com o app vivo: é a hora de abastecer. */
    fun redeMudou() { val w = rede.wifi(); if (w == comWifi) return; comWifi = w; if (w && plano.optInt("auto") > 0) fio.execute { try { app.pronto.get(); abastece { true } } catch (e: Throwable) { Diario.anota("rotina: $e") } } }

    /* ---------- com o app fechado: o Android acorda o Kumo umas quatro vezes por dia ---------- */
    private fun marca() {
        val js = app.getSystemService(JobScheduler::class.java) ?: return
        fun um(id: Int, quer: Boolean, f: JobInfo.Builder.() -> Unit) {
            val tem = js.getPendingJob(id) != null; if (!quer) { if (tem) js.cancel(id); return }; if (tem) return // marcar de novo zeraria a contagem
            js.schedule(JobInfo.Builder(id, ComponentName(app, Ronda::class.java)).setPeriodic(6 * 3600_000L, 2 * 3600_000L).setPersisted(true).setRequiresBatteryNotLow(true).apply(f).build())
        }
        um(VIGIA, plano.optInt("vigia") == 1 && obras().any { it.optInt("v") == 1 }) { setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY) }
        um(ABASTECE, plano.optInt("auto") > 0) { setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED); setRequiresStorageNotLow(true) }
    }
    fun ronda(qual: Int, viva: () -> Boolean) {
        fio.submit(Callable { app.pronto.get(); app.motor.abre(); if (qual == VIGIA) olha(viva) else { limpa(); abastece(viva) } }).get()
        if (qual == ABASTECE) { val t = System.currentTimeMillis(); while (viva() && app.acervo.fila.corre() != false && System.currentTimeMillis() - t < 8 * 60000L) Thread.sleep(1000) } // enquanto baixa, o Android mantém o Kumo acordado
    }

    /* ---------- os capítulos de uma obra, um por número, na tradução que a pessoa usa ---------- */
    private class Cap(val n: Double, val o: JSONObject)
    private fun capitulos(o: JSONObject, nova: Boolean): List<Cap>? = try {
        val a = app.acervo.capitulosDe(o.txt("id"), nova, o.txt("l")); val L = (0 until a.length()).map { a.getJSONObject(it) }; val tem = L.any { it.txt("c") != "" }
        val M = TreeMap<Double, ArrayList<JSONObject>>(); val qtd = HashMap<String, Int>()
        L.forEachIndexed { k, x ->
            val n = if (tem) x.txt("c").toDoubleOrNull() ?: -1.0 else k + 1.0
            if (n >= 0) { val T = M.getOrPut(n) { ArrayList() }; val j = T.indexOfFirst { it.txt("g") == x.txt("g") }; if (j < 0) { T.add(x); qtd.merge(x.txt("g"), 1, Int::plus) } else if (x.txt("d") > T[j].txt("d")) T[j] = x }
        }
        val g = o.txt("g"); M.map { (n, T) -> Cap(n, T.firstOrNull { g != "" && it.txt("g") == g } ?: T.maxByOrNull { qtd[it.txt("g")] ?: 0 }!!) }
    } catch (e: Throwable) { Diario.anota("rotina, ${o.txt("t")}: $e"); null }

    /* ---------- deixar os próximos baixados ---------- */
    private fun abastece(viva: () -> Boolean) {
        val quantos = plano.optInt("auto"); if (quantos !in 1..10 || !rede.wifi()) return; val ac = app.acervo
        if (ac.pasta.usableSpace in 1L until 1_500_000_000L) { synchronized(mem) { grupo("erros").put("Espaço", "o celular está quase cheio") }; grava(); return }
        for (o in obras().filter { it.optInt("b") == 1 }.take(10)) {
            if (!viva() || !rede.wifi()) return
            val id = o.txt("id"); val c = o.optDouble("c", 1.0); val fim = o.optInt("fim") == 1; val L = capitulos(o, false) ?: continue
            val ja = ac.salvos.values.filter { it.info.txt("id") == id }.mapNotNull { it.info.txt("num").toDoubleOrNull() }.toSet(); val desde = System.currentTimeMillis() - DIA / 2
            val lote = L.filter { if (fim) it.n > c else it.n >= c }.take(quantos).filter { x -> val cap = x.o.txt("id"); x.n !in ja && !ac.fila.conhece(cap) && synchronized(mem) { !grupo("nao").has(cap) && grupo("tentou").optLong(cap) < desde } }
            if (lote.isNotEmpty()) ac.fila.guarda(JSONArray(lote.map { x -> JSONObject().put("id", id).put("cap", x.o.txt("id")).put("num", enxuto(x.n)).put("obra", o.txt("t")).put("vol", x.o.txt("v")).put("tit", x.o.txt("t")).put("grupo", x.o.txt("g")).put("q", plano.txt("q")).put("auto", 1).also { if (x.o.txt("l") != "") it.put("l", x.o.txt("l")) } }))
        }
    }
    /** O que veio sozinho e já foi lido sai. O que a pessoa baixou por conta dela fica. */
    private fun limpa() {
        if (plano.optInt("apaga") != 1) return; val O = obras().associateBy { it.txt("id") }
        val sai = app.acervo.salvos.values.filter { s -> val o = O[s.info.txt("id")]; val n = s.info.txt("num").toDoubleOrNull(); s.info.optInt("auto") == 1 && o != null && n != null && o.optDouble("c", 0.0).let { c -> n < c || n == c && o.optInt("fim") == 1 && o.optInt("b") == 0 } }.map { it.info.txt("cap") }
        if (sai.isNotEmpty()) app.acervo.apagar(JSONArray(sai))
    }

    /* ---------- saiu capítulo novo? ---------- */
    private fun olha(viva: () -> Boolean) {
        if (plano.optInt("vigia") != 1) return; var saiu = false
        for (o in obras().filter { it.optInt("v") == 1 }.take(60)) {
            if (!viva()) break; val L = capitulos(o, true); if (L.isNullOrEmpty()) continue; val max = Math.floor(L.last().n).toInt(); val k = o.txt("k"); val kv = o.txt("l").let { if (it == "" || it.startsWith("pt-br")) k else "$k~$it" } // cada língua tem a sua conta: trocar de língua não é capítulo novo
            synchronized(mem) {
                val antes = maxOf(grupo("visto").optInt(kv, -1), o.optInt("max", -1)); if (max > antes) grupo("visto").put(kv, max)
                if (antes >= 0 && max > antes) { saiu = true; val n = grupo("novos"); n.put(k, JSONObject().put("t", o.txt("t")).put("de", n.optJSONObject(k)?.optInt("de") ?: (antes + 1)).put("ate", max)) } // na primeira vez só se aprende onde a obra está
            }
            Thread.sleep(400)
        }
        grava(); if (!saiu) return
        if (app.naFrente) app.tela.post { avisa() } else synchronized(mem) { val n = grupo("novos"); Avisos.saiu(app, n.keys().asSequence().map { it to n.getJSONObject(it) }.toList()) }
    }

    companion object { const val VIGIA = 71; const val ABASTECE = 72; private const val DIA = 86_400_000L }
}

/** O Android chama aqui na hora marcada, mesmo com o Kumo fechado. */
class Ronda : JobService() {
    @Volatile private var chega = false
    override fun onStartJob(p: JobParameters): Boolean {
        val app = application as Kumo; chega = false
        Thread({ try { app.rotina.ronda(p.jobId) { !chega } } catch (e: Throwable) { Diario.anota("ronda: $e") } finally { jobFinished(p, false) } }, "kumo-ronda").start(); return true
    }
    override fun onStopJob(p: JobParameters): Boolean { chega = true; return false }
}
