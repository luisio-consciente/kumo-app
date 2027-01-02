package app.kumo.leitor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Um capítulo a guardar. Com [para], quem baixa ele larga na página em que está; com [joga], as páginas que já vieram saem também. */
class Pega(val id: String, val cap: String, val num: String, val obra: String, val vol: String, val tit: String, val grupo: String, val q: String, val auto: Boolean = false, val l: String = "") {
    @Volatile var n = 0; @Volatile var feitas = 0; @Volatile var falta = 0; @Volatile var espera = ""; @Volatile var para = false; @Volatile var joga = false; @Volatile var larga = false; @Volatile var cedeu = false; @Volatile var boa = 0L; @Volatile var vez = 0; val fim get() = para || larga; @Volatile var quedas = 0; var parados = 0; var erro = ""; var nova = false
    fun texto(): JSONObject = JSONObject().put("cap", cap).put("id", id).put("obra", obra).put("num", num).put("auto", if (auto) 1 else 0).also { if (l != "") it.put("l", l) }
    fun outra(): Pega = Pega(id, cap, num, obra, vol, tit, grupo, q, auto, l).also { it.n = n }
}

/**
 * Os capítulos que a pessoa mandou guardar: um de cada vez, até três páginas juntas. A fila, as falhas e as páginas que já vieram ficam em disco,
 * então, se o Android fecha o app no meio, tudo continua de onde estava quando ele abre de novo.
 */
class Fila(private val ctx: Context, private val acervo: Acervo, private val rede: Rede) {
    private val arq = File(ctx.filesDir, "fila.json"); private val casa = File(ctx.filesDir, "baixando")
    private val pedidos = ArrayDeque<Pega>(); private val falhas = LinkedHashMap<String, Pega>(); private var feitos = ArrayList<Pega>(); private var andando = false; private var aberta = false; private var pausada = false
    @Volatile var fazendo: Pega? = null; private set
    var mudou: () -> Unit = {}; var acabou: (List<Pega>, Int) -> Unit = { _, _ -> }; var deuSo: (Pega) -> Unit = {}; var naoDeuSo: (Pega, String) -> Unit = { _, _ -> }

    /* ---------- sem isto, com a tela apagada o aparelho dorme no meio do capítulo ---------- */
    private val luz = (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Kumo:guardar").apply { setReferenceCounted(false) }
    @Suppress("DEPRECATION")
    private val wifi = try { (ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.createWifiLock(if (Build.VERSION.SDK_INT >= 34) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF, "Kumo:guardar")?.apply { setReferenceCounted(false) } } catch (e: Exception) { Diario.anota("trava: $e"); null }
    private fun segura(sim: Boolean) {
        synchronized(pedidos) {
            try {
                if (!sim) { if (luz.isHeld) luz.release(); if (wifi?.isHeld == true) wifi.release() } else if (andando) { luz.acquire(20 * 60000L); wifi?.acquire() }
            } catch (e: Exception) { Diario.anota("trava: $e") }
        }
    }

    /* ---------- em disco ---------- */
    private fun pasta(g: Pega) = File(casa, "${g.cap}_${g.q}")
    private fun conta(g: Pega) = pasta(g).list()?.count { x -> x.all { it.isDigit() } } ?: 0
    /** Uma página que já veio de um capítulo que ainda está baixando: quem está lendo não precisa pedir de novo. */
    fun folha(cap: String, i: Int, q: String): ByteArray? { val a = File(casa, "${cap}_$q/$i"); return try { if (a.length() > 0) a.readBytes() else null } catch (_: IOException) { null } }
    private fun pegaDe(o: JSONObject): Pega? {
        val id = o.txt("id"); val cap = o.txt("cap"); val num = o.txt("num"); if (!EOBRA.matches(id) || !EUID.matches(cap) || !NUM.matches(num)) return null
        return Pega(id, cap, num, o.txt("obra").take(200), o.txt("vol"), o.txt("tit").take(200), o.txt("grupo").take(200), if (o.txt("q") == "o") "o" else "e", o.optInt("auto") == 1, o.txt("l").takeIf { LINGUA.matches(it) && it != "pt-br" } ?: "")
    }
    private fun inteiro(g: Pega): JSONObject = g.texto().put("vol", g.vol).put("tit", g.tit).put("grupo", g.grupo).put("q", g.q).put("n", g.n).put("feitas", g.feitas).put("quedas", g.quedas).put("erro", g.erro).put("nova", g.nova)
    private fun anota() {
        synchronized(pedidos) {
            try {
                val d = JSONObject().put("pausa", pausada); for ((k, L) in listOf("fila" to agora(), "falhas" to falhas.values.toList(), "feitos" to feitos.toList())) d.put(k, JSONArray(L.map { inteiro(it) }))
                val t = File(arq.path + ".parte"); t.outputStream().use { it.write(d.toString().toByteArray()); it.fd.sync() }; if (!t.renameTo(arq)) throw IOException("não troquei o arquivo")
            } catch (e: IOException) { Diario.anota("fila: $e") }
        }
    }
    /** Lê o que ficou da última vez. Só começa a baixar em [abre], com as extensões já no lugar. */
    fun le() {
        val d = try { if (arq.exists()) JSONObject(arq.readText()) else JSONObject() } catch (e: Exception) { Diario.anota("fila: $e"); JSONObject() }
        fun ficou(k: String): List<Pega> {
            val L = ArrayList<Pega>(); val a = d.optJSONArray(k) ?: return L
            for (i in 0 until a.length()) { val o = a.optJSONObject(i) ?: continue; val g = pegaDe(o) ?: continue; g.n = o.optInt("n"); g.erro = o.txt("erro"); g.nova = o.optBoolean("nova"); g.feitas = conta(g); g.quedas = if (g.feitas > o.optInt("feitas")) 0 else o.optInt("quedas"); L.add(g) }
            return L
        }
        synchronized(pedidos) {
            for (g in ficou("fila")) if (!acervo.completo(g.cap) && pedidos.none { it.cap == g.cap }) pedidos.addLast(g)
            for (g in ficou("falhas")) falhas[g.cap] = g
            feitos.addAll(ficou("feitos")); pausada = d.optBoolean("pausa") && pedidos.isNotEmpty()
            val usa = (pedidos.toList() + falhas.values).map { pasta(it).name }.toSet(); casa.listFiles()?.forEach { if (it.name !in usa) it.deleteRecursively() }
        }
    }
    fun abre() { synchronized(pedidos) { aberta = true }; liga(); mudou() }

    /* ---------- o que a página pede ---------- */
    private fun agora(): List<Pega> = listOfNotNull(fazendo?.takeIf { !it.para }) + pedidos.toList()
    private fun naVez(cap: String) = agora().any { it.cap == cap }
    private fun quais(L: JSONArray) = List(L.length()) { L.optString(it) }
    fun quantos() = synchronized(pedidos) { agora().count { it === fazendo || podeJa(it) } }
    fun conhece(cap: String) = synchronized(pedidos) { naVez(cap) || falhas.containsKey(cap) }
    fun sozinhos(L: JSONArray) = synchronized(pedidos) { val so = quais(L); agora().filter { it.auto && (so.isEmpty() || it.cap in so) }.map { it.cap } }
    /** Há o que baixar agora: nem vazia, nem em pausa. Antes de ler o disco ainda não se sabe. */
    fun corre(): Boolean? = synchronized(pedidos) { if (!aberta) null else !pausada && (fazendo?.para == false || pedidos.any { podeJa(it) }) }
    /** O que o Kumo resolveu baixar sozinho só anda no Wi-Fi; o que a pessoa pediu anda em qualquer internet. */
    private fun podeJa(g: Pega) = !g.auto || rede.wifi()
    private class Cedeu : Exception("sem Wi-Fi")
    /** A rede mudou: o que esperava o Wi-Fi pode ter chegado à vez. */
    fun redeMudou() { if (synchronized(pedidos) { pedidos.any { it.auto } }) { liga(); mudou() } }
    fun estado(d: JSONObject): JSONObject = synchronized(pedidos) {
        d.put("pausa", if (pausada) 1 else 0).put("fila", JSONArray(agora().map { it.texto().put("feitas", it.feitas).put("n", it.n).put("falta", it.falta).put("vez", it.vez).put("espera", it.espera.ifEmpty { if (it !== fazendo && !podeJa(it)) "wifi" else if (it === fazendo && it.boa > 0 && agoraMs() - it.boa > teto / 10) "fonte" else "" }) }))
            .put("falhas", JSONArray(falhas.values.map { it.texto().put("erro", it.erro).put("feitas", it.feitas).put("n", it.n) }))
    }
    fun guarda(L: JSONArray) {
        synchronized(pedidos) {
            for (i in 0 until minOf(L.length(), 200)) { val g = L.optJSONObject(i)?.let { pegaDe(it) } ?: continue; if (acervo.completo(g.cap)) { if (!g.auto) acervo.adota(g.cap); continue }; if (naVez(g.cap)) { if (g.auto || !pedidos.removeAll { it.cap == g.cap && it.auto }) continue } // pedido à mão: deixa de esperar o Wi-Fi
                val f = falhas.remove(g.cap); if (f != null && f.q == g.q) g.n = f.n; mudas.remove(g.id); g.feitas = conta(g); val k = if (g.auto) -1 else pedidos.indexOfFirst { it.auto }; if (k < 0) pedidos.addLast(g) else pedidos.add(k, g) } // o pedido da pessoa passa na frente
        }
        anota(); liga(); mudou()
    }
    /** As falhas e os capítulos com página faltando voltam para a fila; só o que falta é pedido. Lista vazia: todas as falhas. */
    fun denovo(L: JSONArray) {
        synchronized(pedidos) {
            for (c in quais(L).ifEmpty { falhas.keys.toList() }) {
                if (naVez(c)) continue
                val f = falhas.remove(c); val g = if (f != null) f.outra() else acervo.salvos[c]?.info?.takeIf { it.optInt("falta") > 0 }?.let { pegaDe(it) }
                if (g != null) { mudas.remove(g.id); g.feitas = conta(g); pedidos.addLast(g) }
            }
        }
        anota(); liga(); mudou()
    }
    fun tiraFalha(L: JSONArray) { synchronized(pedidos) { for (c in quais(L).ifEmpty { falhas.keys.toList() }) { val f = falhas.remove(c); if (f != null && !naVez(c)) pasta(f).deleteRecursively() } }; anota(); mudou() }
    /** Tira da fila sem virar falha, e joga fora as páginas que já tinham vindo. Lista vazia: tudo, as falhas também. */
    fun cancela(L: JSONArray) {
        val so = quais(L).toSet(); val tudo = so.isEmpty()
        synchronized(pedidos) {
            val f = fazendo; if (f != null && (tudo || f.cap in so)) { f.joga = true; f.para = true }
            val sai = pedidos.filter { tudo || it.cap in so }.toMutableList(); pedidos.removeAll(sai.toSet()); if (tudo) { sai.addAll(falhas.values); falhas.clear(); feitos = ArrayList() }
            for (g in sai) if (g.cap != f?.cap) pasta(g).deleteRecursively() // a do que está baixando sai quando ele largar
            if (agora().isEmpty()) pausada = false
        }
        rede.toca(); anota(); mudou()
    }
    /** Em pausa, o capítulo que estava baixando volta para a frente da fila com as páginas que já vieram. */
    fun pausa(sim: Boolean) {
        synchronized(pedidos) {
            pausada = sim && agora().isNotEmpty(); val f = fazendo
            if (pausada && f != null && !f.para) { f.para = true; pedidos.addFirst(f.outra().also { it.feitas = conta(f) }) }
        }
        rede.toca(); anota(); liga(); mudou()
    }

    /* ---------- o trabalho ---------- */
    private fun liga() { synchronized(pedidos) { if (aberta && !andando && !pausada && pedidos.any { podeJa(it) }) { andando = true; segura(true); Thread({ trabalha() }, "kumo-fila").start() } } }
    private fun trabalha() {
        while (true) {
            var prontos: List<Pega> = emptyList(); var perdidos = 0
            val g = synchronized(pedidos) {
                val x = if (pausada) null else pedidos.firstOrNull { podeJa(it) }?.also { pedidos.remove(it) }; fazendo = x
                if (x == null) { andando = false; if (!pausada) { prontos = feitos; feitos = ArrayList(); perdidos = falhas.values.count { it.nova }; for (f in falhas.values) f.nova = false } }
                x
            }
            anota(); mudou()
            if (g == null) { if (prontos.isNotEmpty() || perdidos > 0) acabou(prontos, perdidos); synchronized(pedidos) { if (!andando) segura(false) }; return }
            val e: Throwable? = try { baixa(g); null } catch (x: Throwable) { x }
            synchronized(pedidos) {
                fazendo = null; g.espera = ""
                if (e == null) { if (!g.auto) feitos.add(g); pedidos.removeAll { it.cap == g.cap }; pasta(g).deleteRecursively() }
                else if (g.joga) pasta(g).deleteRecursively()
                else if (e is Cedeu) { if (!g.para) pedidos.addFirst(g.outra().also { it.feitas = conta(it) }) }
                else if (!g.para && g.auto) { Diario.anota("sozinho ${g.obra} ${g.num}: $e"); pasta(g).deleteRecursively(); pedidos.removeAll { it.auto && it.id == g.id } } // ninguém pediu: não vira falha na tela, e a obra fica para outra hora
                else if (!g.para) { Diario.anota("guardar ${g.obra} ${g.num}: $e"); g.erro = motivo(e); g.falta = 0; g.quedas = 0; g.nova = true; falhas[g.cap] = g // em pausa, quem ficou na fila é a cópia
                    if (g.larga && g.feitas == 0) { if ((mudas.merge(g.id, 1, Int::plus) ?: 1) > 1) { val L = pedidos.filter { it.id == g.id }; pedidos.removeAll(L.toSet()); for (x in L) { x.erro = g.erro; x.nova = true; falhas[x.cap] = x }; mudas.remove(g.id) } }
                }
                if (pedidos.isEmpty()) pausada = false
            }
            if (g.auto) { if (e == null) deuSo(g) else if (e !is Cedeu && !g.para && !g.joga) naoDeuSo(g, motivo(e)) }
        }
    }
    /* A fonte pode ficar muda sem dar erro nenhum. Dois minutos sem chegar nada e o capítulo vira falha; a mesma obra de novo espera só meio, e depois disso o resto dela nem tenta. */
    @Volatile var teto = 120_000L; private val mudas = ConcurrentHashMap<String, Int>()
    private fun agoraMs() = SystemClock.uptimeMillis()
    private fun calou(g: Pega): Boolean { if (rede.estado() == 0) g.boa = agoraMs(); return agoraMs() - g.boa > if (mudas.containsKey(g.id)) teto / 4 else teto } // esperar a internet não conta
    private fun muda(e: Throwable? = null) = Falha(504, "a fonte calou", "A fonte parou de responder", e)
    private fun <T> comTeto(g: Pega, f: () -> T): T {
        val r = AtomicReference<Result<T>>(); val t = Thread({ r.set(runCatching(f)) }, "kumo-lista").apply { isDaemon = true; start() }
        while (t.isAlive && !g.para) { t.join(200); if (t.isAlive && calou(g)) { g.larga = true; acervo.esquece(g.cap); throw muda() } }
        return (r.get() ?: throw Parou()).getOrThrow()
    }
    private fun motivo(e: Throwable) = (if (e is Falha && e.status == 404 && e.diz == null) "Este capítulo saiu da fonte" else claro(e)).replaceFirstChar { it.lowercase() }.trimEnd('.')

    private fun baixa(g: Pega) {
        if (g.quedas >= 3) throw Falha(500, "três quedas", "O Kumo fechou três vezes neste capítulo", fim = true)
        g.quedas++; g.falta = 0; g.vez = 0; g.boa = agoraMs(); anota(); val d = pasta(g).apply { mkdirs() }; if (d.usableSpace in 1L until 60_000_000L) throw Falha(507, "ENOSPC", "O celular encheu", fim = true)
        fun tenho(i: Int) = File(d, "$i").length() > 0
        val era = g.n
        if (era == 0 || (0 until era).any { !tenho(it) }) { // com todas as páginas no disco só falta montar
            val t = comTeto(g) { comCalma(g) { acervo.paginas(g, it) } }; g.boa = agoraMs(); if (t == 0) throw Falha(502, "sem páginas", "A fonte não mandou as páginas deste capítulo")
            if (era > 0 && era != t) { d.deleteRecursively(); d.mkdirs() } // a fonte mudou o capítulo: as páginas de antes não servem
            g.n = t
        }
        val n = g.n; val velho = acervo.salvos[g.cap]?.takeIf { it.pg.size == n && it.info.optInt("falta") > 0 }; val boas = HashSet<Int>() // guardado com página faltando: as boas saem dele
        if (velho != null) { boas.addAll(0 until n); val a = velho.info.optJSONArray("faltam") ?: JSONArray(); for (k in 0 until a.length()) boas.remove(a.optInt(k)); if (velho.solto) boas.removeAll { !File(velho.arq, velho.pg[it]).exists() } }
        val quero = (0 until n).filter { it !in boas && !tenho(it) }; g.feitas = n - quero.size; mudou()
        val prox = AtomicInteger(); val erros = ConcurrentHashMap<Int, Throwable>(); val chega = AtomicBoolean()
        val gente = List(minOf(3, quero.size)) {
            Thread({
                while (!g.fim && !chega.get()) {
                    val i = quero.getOrNull(prox.getAndIncrement()) ?: break
                    try {
                        val b = comCalma(g) { acervo.folha(g.cap, i, g.q, it) }; val t = File(d, "$i.${Thread.currentThread().id}.parte"); t.writeBytes(b); if (!t.renameTo(File(d, "$i"))) throw IOException("não guardei a página")
                        synchronized(g) { g.feitas++ }; g.quedas = 0; g.vez = 0; g.boa = agoraMs(); mudas.remove(g.id)
                    } catch (e: Throwable) {
                        if (g.fim) break
                        Diario.anota("página ${i + 1} de ${g.obra} ${g.num}: $e"); erros[i] = e; g.falta = erros.size; if (!insiste(e) || erros.size * 5 > n && agoraMs() - g.boa > teto / 4) chega.set(true) // muita página perdida só encerra se nada mais está chegando
                    }
                    segura(true); mudou()
                }
            }, "kumo-pagina").apply { isDaemon = true; start() }
        }
        for (t in gente) while (t.isAlive && !g.fim) { t.join(200); if (t.isAlive && calou(g)) { g.larga = true; acervo.esquece(g.cap) } }
        if (g.para) throw Parou(); if (g.cedeu) throw Cedeu(); erros.values.firstOrNull { !insiste(it) }?.let { throw it }
        val faltam = (0 until n).filter { it !in boas && !tenho(it) }; val f = faltam.size
        if (f * 5 > n) { val e = if (g.larga) muda(erros.values.firstOrNull()) else erros.values.firstOrNull() ?: IOException("sem as páginas"); if (f == n) throw e; throw Falha(502, "vieram ${n - f} de $n: $e", "Só ${if (n - f == 1) "veio 1" else "vieram ${n - f}"} de $n páginas. ${claro(e)}", e) }
        val info = g.texto().put("vol", g.vol).put("tit", g.tit).put("grupo", g.grupo).put("q", g.q); if (f > 0) info.put("falta", f).put("faltam", JSONArray(faltam)); g.falta = f
        acervo.poe(info, n, { i -> if (g.para) throw Parou(); if (velho != null && i in boas) acervo.doDisco(velho, i) else if (tenho(i)) File(d, "$i").readBytes() else naoVeio(i) })
    }

    /** O que não muda se pedir de novo: o capítulo saiu, falta a extensão, o site quer saber se é robô, o celular encheu. */
    private fun insiste(e: Throwable) = !(e is Falha && (e.fim || e.status == 404)) && !temRobo(e) && !cheio(e) && generateSequence(e) { it.cause }.take(6).none { it is LinkageError }
    private class Parou : Exception("largou")
    private val esperas = longArrayOf(1000, 4000, 12000)
    /** Faz e, se não der, tenta de novo com calma; [f] recebe a partir de que hora a lista de páginas serve. Sem internet espera ela voltar, e isso não conta como tentativa. */
    private fun <T> comCalma(g: Pega, f: (Long) -> T): T {
        var vez = 0; var desde = 0L; var escuro = 0
        while (true) {
            if (rede.estado() == 0) {
                vez = 0; if (g.quedas > 0) { g.quedas = 0; anota() } // esperando a internet, fechar o app não é queda
                parado(g, "internet") { segura(false); while (rede.estado() == 0 && !g.fim) rede.espera(5000); if (!g.fim) segura(true) }
            }
            if (g.fim) throw Parou()
            if (!podeJa(g)) { g.cedeu = true; g.larga = true; throw Cedeu() }
            try { return f(desde) } catch (e: Throwable) {
                if (e is Cedeu) throw e; if (g.fim) throw Parou(); if (!insiste(e)) throw e
                val r = rede.estado(); if (semResposta(e) && r < 2 && escuro++ < 40) { if (r == 1) parado(g, "internet") { rede.espera(15000) }; continue }
                if (vez >= esperas.size) throw e
                if (vez % 2 == 0) desde = System.currentTimeMillis() // o endereço das páginas pode ter vencido
                parado(g, "tentando") { var ms = esperas[vez]; while (ms > 0 && !g.fim) { Thread.sleep(200); ms -= 200 } }; vez++; g.vez = vez + 1
            }
        }
    }
    private fun parado(g: Pega, que: String, f: () -> Unit) {
        synchronized(g) { g.parados++; g.espera = que }; mudou()
        try { f() } finally { synchronized(g) { if (--g.parados == 0) g.espera = "" }; mudou() }
    }

    /** A folha que entra no lugar de uma página que não veio. */
    private fun naoVeio(i: Int): ByteArray {
        val b = Bitmap.createBitmap(800, 1200, Bitmap.Config.ARGB_8888); val c = Canvas(b); c.drawColor(0xFF12141C.toInt())
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFD21A.toInt(); textSize = 52f; textAlign = Paint.Align.CENTER; typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD) }
        c.drawText("Esta página não veio", 400f, 590f, p); p.color = 0xFFA9B0C6.toInt(); p.textSize = 34f; p.typeface = Typeface.DEFAULT; c.drawText("Página ${i + 1}", 400f, 650f, p)
        return ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 88, it); b.recycle() }.toByteArray()
    }
}
