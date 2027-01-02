package app.kumo.leitor

import android.content.Context
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

const val UA = "manga-reader-prototype/0.1"
private const val MB = 1048576L
private const val ID = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
val EUID = Regex(ID)
val LINGUA = Regex("[a-z]{2,3}(-[a-z]{2,4})?")
val EOBRA = Regex("(?:$ID|x-\\d{1,9}|b-[a-z0-9-]{1,60})")
private val XCAP = Regex("e0000000-0000-4000-8000-([0-9a-f]{12})") // capítulo de extensão: no fim, o número dele no motor
val NUM = Regex("\\d{1,5}(\\.\\d{1,3})?")
fun JSONObject.txt(k: String): String = if (isNull(k)) "" else optString(k)

fun tipoDe(b: ByteArray): String = when {
    b.size < 12 -> ""
    b[0] == 0xff.toByte() && b[1] == 0xd8.toByte() -> "image/jpeg"
    b[0] == 0x89.toByte() && b[1] == 0x50.toByte() -> "image/png"
    String(b, 0, 3, Charsets.ISO_8859_1) == "GIF" -> "image/gif"
    String(b, 8, 4, Charsets.ISO_8859_1) == "WEBP" -> "image/webp"
    String(b, 4, 8, Charsets.ISO_8859_1).let { it == "ftypavif" || it == "ftypavis" } -> "image/avif"
    else -> ""
}

/**
 * O mesmo serviço que o servidor.mjs faz no PC: capas, capítulos e páginas do MangaDex na hora de mostrar, os capítulos guardados e o progresso.
 * As páginas lidas ficam só no cache do app, com teto, e o Android pode apagar esse cache quando quiser.
 */
class Acervo(private val ctx: Context, val rede: OkHttpClient, val motor: Motor, private val net: Rede, ua: () -> String) {
    var api = "https://api.mangadex.org"; var capas = "https://uploads.mangadex.org"; var relato = "https://api.mangadex.network/report"; var fas = "https://backend.deviantart.com/rss.xml?type=deviation&q="
    val dados: File = ctx.filesDir
    val pasta: File = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "Kumo")
    private val fundo = Executors.newFixedThreadPool(4) { Thread(it, "kumo-fundo").apply { isDaemon = true } }
    private val json = "application/json".toMediaType(); private val figura = Figura(ua)
    val fila = Fila(ctx, this, net)
    /** A pessoa tirou capítulos que o Kumo tinha baixado sozinho. */
    var dispensa: (List<String>) -> Unit = {}

    /* ---------- respeito aos limites do MangaDex: 4 consultas por segundo, 35 capítulos por minuto, 6 imagens ao mesmo tempo ---------- */
    private var prox = 0L; private val portas = ArrayDeque<Long>(); private var usando = 0; private val espera = ArrayDeque<Pair<CountDownLatch, Boolean>>()
    private fun vez() { val d = synchronized(this) { val t = maxOf(System.currentTimeMillis(), prox); prox = t + 250; t - System.currentTimeMillis() }; if (d > 0) Thread.sleep(d) }
    /** Contar capítulo para a busca espera a vez; quem tocou em Ler passa na frente. */
    private val contas = Any()
    private fun vezConta() { synchronized(contas) { while (true) { val d = synchronized(this) { val t = System.currentTimeMillis(); if (prox <= t) { prox = t + 250; 0L } else prox - t }; if (d <= 0L) break; Thread.sleep(d) } } }
    private fun vezPorta() {
        while (true) {
            val d = synchronized(portas) { val a = System.currentTimeMillis(); while (portas.isNotEmpty() && a - portas.first() > 60000) portas.removeFirst(); if (portas.size < 35) { portas.addLast(a); 0L } else 60000 - (a - portas.first()) + 50 }
            if (d == 0L) break; Thread.sleep(d)
        }
        vez()
    }
    /** Seis de cada vez; o que é só adiantado nunca passa de quatro, para sobrar vaga a quem está esperando na tela. */
    private fun passa() { while (true) { val p = espera.firstOrNull() ?: return; if (usando >= (if (p.second) 6 else 4)) return; usando++; espera.removeFirst(); p.first.countDown() } }
    private fun entra(ja: Boolean) { val l = CountDownLatch(1); synchronized(espera) { if (ja) espera.addFirst(l to true) else espera.addLast(l to false); passa() }; l.await() }
    private fun sai() = synchronized(espera) { usando--; passa() }

    private fun busca(u: String) = rede.newCall(Request.Builder().url(u).header("User-Agent", UA).build()).execute()
    /** A escolha da pessoa em Fontes vale aqui também, com o app aberto ou fechado. Só as capas do catálogo continuam. */
    private fun semMdx() { if (synchronized(this) { itens["s:mdx"]?.valor?.trim() } == "0") throw Falha(403, "desligado", "O MangaDex está desligado. Ligue em Fontes.", fim = true) }
    private fun api(u: String): JSONObject = (if (u.startsWith("/cover")) Unit else semMdx()).let { busca(api + u) }.use { r ->
        if (r.code == 429) synchronized(this) { prox = maxOf(prox, (r.header("x-ratelimit-retry-after")?.toLongOrNull() ?: (System.currentTimeMillis() / 1000 + 60)) * 1000) }
        if (!r.isSuccessful) throw Falha(if (r.code == 404) 404 else 502, "API ${r.code}")
        JSONObject(r.body.string())
    }

    /* ---------- listas, por 10 minutos ---------- */
    private class Lista(val t: Long, val f: FutureTask<ByteArray>)
    private val listas = LinkedHashMap<String, Lista>()
    fun lista(k: String, nova: Boolean = false, f: () -> Any): ByteArray {
        if (nova) { // o botão de recarregar pede de novo à fonte; se não der, vale a que estava guardada
            val antes = synchronized(listas) { listas[k] }
            try { val b = f().toString().toByteArray(); synchronized(listas) { listas[k] = Lista(System.currentTimeMillis(), FutureTask { b }.also { it.run() }) }; return b } catch (e: Throwable) { return (try { antes?.f?.takeIf { it.isDone }?.get() } catch (_: ExecutionException) { null }) ?: throw e }
        }
        var minha: FutureTask<ByteArray>? = null
        val l = synchronized(listas) { listas[k]?.takeIf { System.currentTimeMillis() - it.t < 600000 } ?: Lista(System.currentTimeMillis(), FutureTask { f().toString().toByteArray() }).also { minha = it.f; listas[k] = it; if (listas.size > 300) listas.remove(listas.keys.first()) } }
        minha?.run()
        try { return l.f.get() } catch (e: ExecutionException) { synchronized(listas) { if (listas[k] === l) listas.remove(k) }; throw e.cause ?: e }
    }
    fun esqueceListas(prefixo: String) = synchronized(listas) { listas.keys.removeAll { it.startsWith(prefixo) } }

    /* ---------- MangaDex ---------- */
    private inline fun JSONArray.cada(f: (JSONObject) -> Unit) { for (i in 0 until length()) f(getJSONObject(i)) }

    private fun volumes(id: String): JSONArray { // todas as capas de volume da obra, português primeiro
        class C(val f: String, val v: String, val l: String) { val n = if (v == "") 1e6 else v.toDoubleOrNull() ?: 1e5 }
        val L = ArrayList<C>(); var off = 0
        while (off < 500) { vez(); val d = api("/cover?manga[]=$id&limit=100&offset=$off&order[volume]=asc"); d.getJSONArray("data").cada { val a = it.getJSONObject("attributes"); L.add(C(a.txt("fileName"), a.txt("volume"), a.txt("locale"))) }; if (off + 100 >= d.getInt("total")) break; off += 100 }
        L.sortWith(compareBy({ if (it.l == "pt-br") 0 else 1 }, { it.n }, { it.l }))
        return JSONArray(L.map { JSONObject().put("f", it.f).put("v", it.v).put("l", it.l) })
    }
    /** Em que línguas procurar, na ordem que a pessoa escolheu. Vale a primeira que tiver capítulo. */
    fun linguas(l: String?): List<String> = (l ?: "").split(",").filter { LINGUA.matches(it) }.take(4).ifEmpty { listOf("pt-br") }
    private fun naLingua(k: String, id: String, l: String) = if (l == "pt-br") "$k$id" else "$k$id~$l"
    fun capitulosDe(id: String, nova: Boolean, l: String? = null): JSONArray {
        if (id.startsWith("x-")) return JSONArray(String(lista("caps$id", nova) { motor.capitulos(id.substring(2).toInt()) }))
        for (g in linguas(l)) { val L = JSONArray(String(lista(naLingua("caps", id, g), nova) { capitulos(id, g) })); if (L.length() > 0) { if (g != "pt-br") L.cada { it.put("l", g) }; return L } }
        return JSONArray()
    }
    private fun capitulos(id: String, l: String): JSONArray { // só o que tem página nesta língua, com o nome de quem traduziu
        val L = JSONArray(); var off = 0
        while (off < 6000) {
            vez(); val d = api("/manga/$id/feed?translatedLanguage[]=$l&limit=500&offset=$off&order[chapter]=asc&includes[]=scanlation_group&contentRating[]=safe&contentRating[]=suggestive&contentRating[]=erotica")
            d.getJSONArray("data").cada { c ->
                val a = c.getJSONObject("attributes"); if (a.optInt("pages") > 0 && a.txt("externalUrl") == "") {
                    val g = ArrayList<String>(); c.getJSONArray("relationships").cada { x -> if (x.txt("type") == "scanlation_group") x.optJSONObject("attributes")?.txt("name")?.takeIf { it != "" }?.let { g.add(it) } }
                    L.put(JSONObject().put("id", c.getString("id")).put("c", a.txt("chapter")).put("v", a.txt("volume")).put("t", a.txt("title")).put("p", a.getInt("pages")).put("d", a.txt("readableAt")).put("g", g.joinToString(" e ")))
                }
            }
            if (off + 500 >= d.getInt("total")) break; off += 500
        }
        return L
    }
    private fun obraDe(m: JSONObject): JSONObject { // uma obra do MangaDex, só com o que a tela usa
        val a = m.getJSONObject("attributes"); val alt = a.optJSONArray("altTitles") ?: JSONArray()
        fun q(vararg l: String): List<String> { val r = ArrayList<String>(); alt.cada { t -> for (k in t.keys()) if (k in l) r.add(t.getString(k)) }; return r }
        val rel = m.getJSONArray("relationships"); fun r(t: String): List<JSONObject> { val x = ArrayList<JSONObject>(); rel.cada { if (it.txt("type") == t) x.add(it) }; return x }
        val tit = a.getJSONObject("title"); val linguas = a.optJSONArray("availableTranslatedLanguages") ?: JSONArray(); val tem = (0 until linguas.length()).any { linguas.optString(it) == "pt-br" }
        return JSONObject().put("id", m.getString("id")).put("m", tit.keys().asSequence().firstOrNull()?.let { tit.getString(it) } ?: "").put("pt", JSONArray(q("pt-br", "pt").take(3))).put("en", JSONArray(q("en").take(4))).put("ro", JSONArray(q("ja-ro", "ko-ro", "zh-ro").take(2))).put("es", JSONArray(q("es-la", "es").take(2)))
            .put("lg", a.txt("originalLanguage")).put("ano", a.optInt("year")).put("st", mapOf("ongoing" to "o", "completed" to "c", "hiatus" to "h", "cancelled" to "x")[a.txt("status")] ?: "").put("fim", a.txt("lastChapter").toDoubleOrNull() ?: 0).put("tem", if (tem) 1 else 0).put("lgs", JSONArray((0 until linguas.length()).filter { !linguas.isNull(it) }.map { linguas.optString(it) }))
            .put("autor", r("author").mapNotNull { it.optJSONObject("attributes")?.txt("name")?.takeIf { n -> n != "" } }.distinct().take(2).joinToString(", ")).put("capa", r("cover_art").firstOrNull()?.optJSONObject("attributes")?.txt("fileName") ?: "")
    }
    private val com = "includes[]=cover_art&includes[]=author&contentRating[]=safe&contentRating[]=suggestive&contentRating[]=erotica"
    private fun procura(q: String): JSONArray { vez(); val L = JSONArray(); api("/manga?title=${URLEncoder.encode(q, "UTF-8")}&limit=12&order[relevance]=desc&$com").getJSONArray("data").cada { L.put(obraDe(it)) }; return L }
    private fun umaObra(id: String): JSONObject { vez(); return obraDe(api("/manga/$id?$com").getJSONObject("data")) }
    private fun quanto(id: String, l: String): JSONObject { // quantos capítulos inteiros há nesta língua
        vezConta(); val vs = api("/manga/$id/aggregate?translatedLanguage[]=$l").optJSONObject("volumes"); val n = HashSet<Double>(); var max = 0.0
        if (vs != null) for (v in vs.keys()) { val cs = vs.getJSONObject(v).optJSONObject("chapters") ?: continue; for (c in cs.keys()) { val x = cs.getJSONObject(c).txt("chapter").toDoubleOrNull() ?: continue; if (x >= 0) { max = maxOf(max, x); if (x % 1.0 == 0.0) n.add(x) } } }
        if (n.isEmpty()) return JSONObject().put("pt", 0).put("max", 0); vezConta() // esta conta inclui capítulo que é só link para o site oficial; aqui se vê quantos têm página de verdade
        val c = api("/manga/$id/feed?translatedLanguage[]=$l&limit=1&includeExternalUrl=0&includeEmptyPages=0&contentRating[]=safe&contentRating[]=suggestive&contentRating[]=erotica")
        return JSONObject().put("pt", minOf(n.size, c.optInt("total"))).put("max", max)
    }

    private class Casa(val base: String, val hash: String, val o: List<String>, val e: List<String>, val ext: Long = -1)
    private class CasaEm(val t: Long, val f: FutureTask<Casa>)
    private val casas = LinkedHashMap<String, CasaEm>()
    private fun casa(id: String, desde: Long = 0): Casa { // em que servidor estão as páginas; o endereço vale 15 min. Com [desde], só serve o que foi pedido depois dessa hora
        var minha: FutureTask<Casa>? = null
        val c = synchronized(casas) { casas[id]?.takeIf { it.t >= desde && System.currentTimeMillis() - it.t < 600000 } ?: CasaEm(System.currentTimeMillis(), FutureTask { achaCasa(id, desde) }).also { minha = it.f; casas[id] = it; if (casas.size > 80) casas.remove(casas.keys.first()) } }
        minha?.run()
        try { return c.f.get() } catch (e: ExecutionException) { synchronized(casas) { if (casas[id] === c) casas.remove(id) }; throw e.cause ?: e }
    }
    fun esquece(id: String) { synchronized(casas) { casas.remove(id) } } // a fonte calou: quem tentar de novo não se pendura no pedido velho
    private fun casaNova(id: String) { // recarregar: se a nova não vier, fica a que havia
        val antes = synchronized(casas) { casas[id] }
        try { casa(id, System.currentTimeMillis()) } catch (e: Throwable) { if (antes == null || !antes.f.isDone) throw e; try { antes.f.get() } catch (_: ExecutionException) { throw e }; synchronized(casas) { casas[id] = CasaEm(System.currentTimeMillis(), antes.f) } }
    }
    private fun achaCasa(id: String, desde: Long): Casa {
        XCAP.matchEntire(id)?.let { val n = it.groupValues[1].toLong(16); val T = motor.paginas(n, desde); val L = List(T) { i -> i.toString() }; return Casa("", "", L, L, n) }
        vezPorta(); val d = api("/at-home/server/$id"); val b = d.getString("baseUrl"); val c = d.getJSONObject("chapter")
        if (api.startsWith("https://api.mangadex.org") && !Regex("^https://([\\w-]+\\.)+?mangadex\\.(org|network)(:\\d+)?(/.*)?$").matches(b)) throw Falha(502, "servidor estranho")
        fun l(k: String) = c.getJSONArray(k).let { a -> List(a.length()) { a.getString(it) } }
        return Casa(b, c.getString("hash"), l("data"), l("dataSaver"))
    }
    private fun relata(url: String, certo: Boolean, bytes: Int, ms: Long, cache: Boolean) { // o MangaDex pede para saber se cada imagem dos servidores voluntários chegou bem
        if ("mangadex.network" !in url) return
        fundo.execute { try { rede.newCall(Request.Builder().url(relato).header("User-Agent", UA).post(JSONObject().put("url", url).put("success", certo).put("bytes", bytes).put("duration", ms).put("cached", cache).toString().toRequestBody(json)).build()).execute().close() } catch (_: IOException) { } }
    }

    /* ---------- páginas lidas: no cache do app, com teto; a mais antiga sai primeiro ---------- */
    private val cache = File(ctx.cacheDir, "paginas").apply { mkdirs() }
    private val tem = LinkedHashMap<String, Long>(256, .75f, true); private var peso = 0L; private var teto = 300 * MB
    init { cache.listFiles()?.sortedBy { it.lastModified() }?.forEach { if (it.name.endsWith(".tmp")) it.delete() else { tem[it.name] = it.length(); peso += it.length() } } }
    private fun pega(k: String): ByteArray? { synchronized(tem) { tem[k] ?: return null }; return try { File(cache, k).readBytes().also { if (it.isEmpty()) throw IOException() } } catch (_: IOException) { synchronized(tem) { tem.remove(k)?.let { peso -= it } }; null } }
    private fun lembra(k: String, b: ByteArray): ByteArray {
        try { val t = File(cache, "$k.${Thread.currentThread().id}.tmp"); t.writeBytes(b); if (t.renameTo(File(cache, k))) synchronized(tem) { peso += b.size - (tem.put(k, b.size.toLong()) ?: 0L); enxuga() } else t.delete() } catch (_: IOException) { } // celular cheio: segue sem guardar
        return b
    }
    private fun enxuga() { val i = tem.entries.iterator(); while (peso > teto && i.hasNext()) { val e = i.next(); File(cache, e.key).delete(); peso -= e.value; i.remove() } }

    private val andando = ConcurrentHashMap<String, FutureTask<ByteArray>>() // dois pedidos da mesma página viram um só
    fun pagina(id: String, i: Int, q: String, ja: Boolean): ByteArray {
        salvos[id]?.let { s -> try { return doDisco(s, i) } catch (e: Falha) { val a = salvos[id]; if (a != null && a !== s) return doDisco(a, i); if (!s.solto) throw e } } // a pessoa tirou a imagem da pasta: vem da fonte
        val k = "${id}_${i}_$q"; (pega(k) ?: fila.folha(id, i, q))?.let { return it }
        val nova = FutureTask { baixa(id, i, q, ja, k) }; val f = andando.putIfAbsent(k, nova) ?: nova.also { try { it.run() } finally { andando.remove(k) } }
        try { return f.get() } catch (e: ExecutionException) { if (ja && f !== nova && (e.cause as? Falha)?.status != 404) return pagina(id, i, q, true); throw e.cause ?: e } // a adiantada falhou na única tentativa dela: quem está lendo tenta por conta própria
    }
    private fun baixa(id: String, i: Int, q: String, ja: Boolean, k: String): ByteArray {
        var erro: Throwable = Falha(502, "sem imagem"); var desde = 0L
        for (t in 0 until (if (ja) 3 else 1)) { // se um servidor falhar, pede outro; o que é só adiantado tenta uma vez
            val c = casa(id, desde); try { return lembra(k, umaVez(c, i, q, ja)) } catch (e: Throwable) { if (e is Falha && (e.fim || e.status == 404) || temRobo(e)) throw e; erro = e; desde = System.currentTimeMillis() }
        }
        throw erro
    }
    /** Uma página, numa tentativa só. */
    private fun umaVez(c: Casa, i: Int, q: String, ja: Boolean, vaga: Boolean = true): ByteArray {
        val L = if (q == "o") c.o else c.e; if (i >= L.size) throw Falha(404, "sem essa página"); if (vaga) entra(ja)
        try {
            if (c.ext >= 0) { val b = motor.imagem(c.ext, i); if (tipoDe(b) == "") throw Falha(502, "imagem estranha", "A fonte mandou uma página que não é imagem"); return b }
            val u = "${c.base}/${if (q == "o") "data" else "data-saver"}/${c.hash}/${L[i]}"; val a = System.currentTimeMillis()
            try {
                val r = busca(u); val b = r.use { if (it.isSuccessful) it.body.bytes() else ByteArray(0) }; val bom = tipoDe(b) != ""; relata(u, bom, b.size, System.currentTimeMillis() - a, r.header("x-cache")?.startsWith("HIT", true) == true)
                if (!bom) throw Falha(502, "imagem ${r.code}", if (r.isSuccessful) "A fonte mandou uma página que não é imagem" else "O site respondeu com erro ${r.code}"); return b
            } catch (e: IOException) { relata(u, false, 0, System.currentTimeMillis() - a, false); throw e }
        } finally { if (vaga) sai() }
    }
    /** Para guardar: quantas páginas tem, e cada uma delas numa tentativa só. Quem insiste, com calma, é a fila. */
    fun paginas(g: Pega, desde: Long): Int { XCAP.matchEntire(g.cap)?.let { motor.garante(it.groupValues[1].toLong(16), g.id) }; return casa(g.cap, desde).o.size }
    fun folha(id: String, i: Int, q: String, desde: Long): ByteArray = pega("${id}_${i}_$q") ?: umaVez(casa(id, desde), i, q, false, false) // a fila tem as suas três vagas: uma fonte travada na leitura não a deixa no zero
    private fun quantas(id: String) = salvos[id]?.pg?.size ?: casa(id).o.size
    private fun adianta(id: String, i: Int, q: String, total: Int, n: Int) { if (!salvos.containsKey(id)) for (j in 1..n) if (i + j < total) fundo.execute { try { pagina(id, i + j, q, false) } catch (_: Throwable) { } } }

    /* ---------- guardados: o que a pessoa pede vira uma pasta de imagens, num lugar à vista; o que o Kumo baixa sozinho, um CBZ dentro dele ---------- */
    val pastas = Pastas(ctx)
    val salvos = ConcurrentHashMap<String, Salvo>()
    fun completo(cap: String) = salvos[cap]?.let { it.info.optInt("falta") == 0 } ?: false
    private fun xml(s: String) = buildString { for (c in s) if (c in "<>&\"'") append("&#${c.code};") else append(c) }
    fun doDisco(s: Salvo, i: Int): ByteArray {
        val n = s.pg.getOrNull(i) ?: throw Falha(404, "sem essa página")
        if (s.solto) { val b = try { File(s.arq, n).readBytes() } catch (e: IOException) { if (pastas.sumiu(s)) synchronized(gravando) { salvos.remove(s.info.optString("cap"), s); pastas.registra(salvos) }; throw Falha(404, "a página saiu da pasta: $e") }; if (tipoDe(b) == "") throw Falha(404, "a página da pasta não é imagem"); return b }
        try { ZipFile(s.arq).use { z -> return z.getInputStream(z.getEntry(n)).readBytes() } } catch (e: IOException) { if (!s.arq.exists()) { salvos.remove(s.info.optString("cap"), s); throw Falha(404, "o arquivo saiu do lugar") }; throw e }
    }
    private fun le(arq: File) { ZipFile(arq).use { z ->
        val info = z.getEntry("kumo.json")?.let { JSONObject(String(z.getInputStream(it).readBytes())) } ?: return
        val pg = z.entries().asSequence().map { it.name }.filter { it != "kumo.json" && it != "ComicInfo.xml" }.toList(); val cap = info.optString("cap"); if (EUID.matches(cap)) salvos[cap] = Salvo(arq, info, pg)
    } }
    fun acha() { pasta.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }?.forEach { d -> d.listFiles()?.forEach { a -> if (a.name.endsWith(".cbz")) try { le(a) } catch (e: Exception) { Diario.anota("guardado estragado: ${a.name} $e") } else if (a.name.endsWith(".parte")) a.delete() } }
        if (pastas.tem) { val P = pastas.le(); for ((k, s) in P) { salvos[k]?.arq?.delete(); salvos[k] = s }; try { pastas.registra(salvos) } catch (e: IOException) { Diario.anota("lista das pastas: $e") } }
    }
    private val gravando = Any()
    /** O que a pessoa pediu vai para a pasta. O que o Kumo baixou sozinho fica dentro dele, porque sai depois de lido. */
    fun poe(info: JSONObject, total: Int, pega: (Int) -> ByteArray) {
        if (pastas.tem && (info.optInt("auto") != 1 || salvos[info.getString("cap")]?.solto == true)) try { return solta(info.put("auto", 0), total, pega) } catch (e: IOException) { Diario.anota("pasta: $e") } // o aparelho não deixou: o capítulo não se perde
        grava(info, total, pega)
    }
    private fun solta(info: JSONObject, total: Int, pega: (Int) -> ByteArray) { synchronized(gravando) {
        val cap = info.getString("cap"); val velho = salvos[cap]?.takeIf { !it.solto }; pastas.grava(info, total, salvos, { s -> if (s != null) salvos[cap] = s; pastas.registra(salvos) }, pega); velho?.arq?.let { it.delete(); it.parentFile?.delete() }
    } }
    /** A pessoa pediu à mão um que o Kumo já tinha baixado sozinho: ele vai para a pasta e deixa de sair depois de lido. */
    fun adota(cap: String) {
        val s = salvos[cap] ?: return; if (!pastas.tem || s.solto || s.info.optInt("auto") != 1) return
        fundo.execute { try { solta(JSONObject(s.info.toString()).put("auto", 0), s.pg.size) { doDisco(s, it) }; fila.mudou() } catch (e: Throwable) { Diario.anota("pasta: $e") } }
    }
    /** Os capítulos desta obra que ainda estão dentro do Kumo saem para a pasta. */
    fun naPasta(id: String): JSONObject {
        val S = salvos.values.filter { it.info.optString("id") == id }; if (S.isEmpty()) throw Falha(404, "nada guardado", "Esta obra não tem capítulo guardado neste celular"); var novos = 0
        for (s in S) if (!s.solto) { solta(JSONObject(s.info.toString()).put("auto", 0), s.pg.size) { doDisco(s, it) }; novos++ }
        return guardados().put("novos", novos)
    }
    fun pastaDe(id: String): File = salvos.values.filter { it.solto && it.info.optString("id") == id }.maxByOrNull { it.info.optLong("quando") }?.arq?.parentFile ?: pastas.agora().dir
    fun grava(info: JSONObject, total: Int, pega: (Int) -> ByteArray) = synchronized(gravando) { // monta ao lado e só troca o nome no fim
        val id = info.getString("id"); val num = info.getString("num"); val nome = limpo(info.getString("obra")); val outra = salvos.values.any { it.arq.parentFile?.name == nome && it.info.optString("id") != id }
        val dir = File(pasta, if (outra) "$nome (${id.take(4)})" else nome).apply { mkdirs() }; val base = "$nome - Cap $num"; val meu = info.optInt("meu") == 1
        val arq = File(dir, base + (if (meu) " (meu)" else "") + ".cbz"); val tmp = File(dir, arq.name + ".parte"); var certo = false
        try {
            ZipOutputStream(tmp.outputStream().buffered(1 shl 16)).use { z ->
                fun poe(n: String, b: ByteArray) { z.putNextEntry(ZipEntry(n).apply { method = ZipEntry.STORED; size = b.size.toLong(); compressedSize = size; crc = CRC32().apply { update(b) }.value }); z.write(b); z.closeEntry() }
                poe("kumo.json", info.put("quando", System.currentTimeMillis()).toString().toByteArray())
                val vol = info.optString("vol"); val tit = info.optString("tit"); val gr = info.optString("grupo")
                poe("ComicInfo.xml", ("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<ComicInfo><Series>${xml(info.getString("obra"))}</Series><Number>${xml(num)}</Number>" + (if (Regex("\\d+").matches(vol)) "<Volume>$vol</Volume>" else "") + (if (tit != "") "<Title>${xml(tit)}</Title>" else "") + (if (gr != "") "<Translator>${xml(gr)}</Translator>" else "") + "<PageCount>$total</PageCount><LanguageISO>${info.txt("l").ifEmpty { "pt-BR" }}</LanguageISO></ComicInfo>").toByteArray())
                for (i in 0 until total) { val b = pega(i); val t = mapOf("image/jpeg" to "jpg", "image/png" to "png", "image/gif" to "gif", "image/webp" to "webp", "image/avif" to "avif")[tipoDe(b)] ?: "jpg"; poe("$base - Pag ${(i + 1).toString().padStart(3, '0')}.$t", b) }
            }
            certo = true
        } finally { if (!certo) { tmp.delete(); dir.delete() } }
        if (!tmp.renameTo(arq)) { arq.delete(); tmp.renameTo(arq) }
        val antes = salvos[info.getString("cap")]; salvos.entries.removeAll { it.value.arq == arq }; le(arq); if (antes?.solto == true) { pastas.apaga(antes); pastas.registra(salvos) }
    }
    fun guardados(): JSONObject = fila.estado(JSONObject().put("pasta", if (pastas.tem) try { pastas.agora().nome } catch (_: Falha) { "Kumo" } else "Kumo, neste celular").put("pastas", if (pastas.tem) 1 else 0).put("galeria", if (pastas.galeria) 1 else 0).put("itens", JSONArray(salvos.values.map { s -> JSONObject(s.info.toString()).put("n", s.pg.size).put("falta", s.info.optInt("falta")).put("solto", if (s.solto) 1 else 0).put("mb", Math.round(s.bytes() * 10.0 / MB) / 10.0) })))
    fun apagar(L: JSONArray) { synchronized(gravando) { var solto = false; for (i in 0 until L.length()) { val s = salvos.remove(L.optString(i)) ?: continue; if (s.solto) { pastas.apaga(s); solto = true } else { s.arq.delete(); s.arq.parentFile?.delete() } }; if (solto) pastas.registra(salvos) } } // a pasta da obra só sai se ficou vazia

    /* ---------- arquivos da própria pessoa: CBZ, ZIP ou imagens viram capítulos da obra ---------- */
    private val natural = Comparator<String> { a, b ->
        val x = Regex("\\d+|\\D+").findAll(a.lowercase()).map { it.value }.toList(); val y = Regex("\\d+|\\D+").findAll(b.lowercase()).map { it.value }.toList()
        for (i in 0 until minOf(x.size, y.size)) { val p = x[i]; val q = y[i]; val c = if (p[0].isDigit() && q[0].isDigit()) p.trimStart('0').let { m -> val n = q.trimStart('0'); if (m.length != n.length) m.length - n.length else m.compareTo(n) } else p.compareTo(q); if (c != 0) return@Comparator c }
        x.size - y.size
    }
    private fun numDe(s: String) = Regex("(?:cap(?:[ií]tulo|\\.)?|ch(?:apter|\\.)?|#)[ ._-]*(\\d{1,4}(?:[.,]\\d{1,2})?)", RegexOption.IGNORE_CASE).find(s)?.groupValues?.get(1)?.replace(',', '.')?.replace(Regex("^0+(?=\\d)"), "")
    private fun traz(p: Pedido): JSONArray { // [4 bytes: tamanho do cabeçalho][cabeçalho JSON][arquivos um atrás do outro]
        val arq = p.arquivo ?: File(ctx.cacheDir, "traz-${UUID.randomUUID()}.tmp").apply { writeBytes(p.corpo) }; val sobra = ArrayList<File>(); if (p.arquivo == null) sobra.add(arq); val feitos = JSONArray()
        try {
            RandomAccessFile(arq, "r").use { r ->
                val t = r.readInt(); if (t !in 2..5_000_000) throw Falha(400, "pedido estranho"); val c = JSONObject(String(ByteArray(t).also { r.readFully(it) })); val A = c.getJSONArray("arquivos"); if (!EOBRA.matches(c.getString("id"))) throw Falha(400, "pedido estranho")
                class Folha(val nome: String, val b: () -> ByteArray)
                fun pedaco(de: Long, tam: Int) = ByteArray(tam).also { b -> synchronized(r) { r.seek(de); r.readFully(b) } }
                val folhas = ArrayList<Folha>(); var o = 4L + t; val partes = List(A.length()) { i -> val a = A.getJSONObject(i); Triple(a.optString("nome"), o, a.getLong("tam")).also { o += it.third } }; var zip: ZipFile? = null
                if (partes.size == 1 && partes[0].third > 22 && pedaco(partes[0].second, 4).contentEquals(byteArrayOf(0x50, 0x4b, 3, 4))) {
                    val z = File(ctx.cacheDir, "traz-${UUID.randomUUID()}.zip"); sobra.add(z); r.seek(partes[0].second); z.outputStream().use { s -> val b = ByteArray(1 shl 16); var falta = partes[0].third; while (falta > 0) { val n = r.read(b, 0, minOf(falta, b.size.toLong()).toInt()); if (n < 0) break; s.write(b, 0, n); falta -= n } }
                    val f = try { ZipFile(z).also { it.entries().asSequence().count() } } catch (_: IllegalArgumentException) { ZipFile(z, Charsets.ISO_8859_1) } catch (_: ZipException) { try { ZipFile(z, Charsets.ISO_8859_1) } catch (_: ZipException) { throw Falha(415, "não é um CBZ ou ZIP", "Esse arquivo não abriu") } }; zip = f
                    for (e in f.entries()) if (!e.isDirectory && Regex("\\.(jpe?g|png|webp|gif|avif)$", RegexOption.IGNORE_CASE).containsMatchIn(e.name) && !Regex("(^|/)(__MACOSX|\\._)").containsMatchIn(e.name)) folhas.add(Folha(e.name) { f.getInputStream(e).readBytes() })
                } else for ((n, de, tam) in partes) if (tam in 12..80 * MB && tipoDe(pedaco(de, 12)) != "") folhas.add(Folha(n) { pedaco(de, tam.toInt()) })
                if (folhas.isEmpty()) throw Falha(415, "nenhuma imagem dentro", "Não achei nenhuma imagem nesse arquivo"); folhas.sortWith { a, b -> natural.compare(a.nome, b.nome) }
                val G = folhas.groupBy { it.nome.substringBeforeLast('/', "") }; val sep = if (G.size > 1 && G.keys.all { numDe(it) != null }) G.map { numDe(it.key)!! to it.value } else listOf(c.optString("num") to folhas) // volume com uma pasta por capítulo vira vários
                try { for ((num, L) in sep) { if (!NUM.matches(num)) throw Falha(400, "falta o número do capítulo"); grava(JSONObject().put("id", c.getString("id")).put("cap", UUID.randomUUID().toString()).put("obra", c.optString("obra").take(200)).put("num", num).put("vol", "").put("tit", "").put("grupo", "Meus arquivos").put("q", "o").put("meu", 1), L.size, { L[it].b() }); feitos.put(num.toDouble()) } } finally { zip?.close() }
            }
        } finally { sobra.forEach { it.delete() } }
        return feitos
    }

    /* ---------- biblioteca: o progresso num arquivo só; em cada pedaço vale a mudança mais nova ---------- */
    private val bibArq = File(dados, "biblioteca.json"); private val bibAntes = File(dados, "biblioteca-antes.json"); private var itens = LinkedHashMap<String, Pedaco>(); private var gostos = ""; private var dia = ""; private val ouvintes = CopyOnWriteArrayList<LinkedBlockingQueue<String>>()
    fun leBib() {
        for (a in listOf(bibArq, bibAntes)) if (a.exists()) try { val c = Cru(a.readText()); var m = LinkedHashMap<String, Pedaco>(); c.objeto { k -> when (k) { "itens" -> m = pedacos(c); "gostos" -> gostos = c.cru(); "dia" -> dia = c.texto(); else -> c.cru() } }; itens = m; return } catch (e: Exception) { Diario.anota("biblioteca: $e"); try { a.copyTo(File(a.path + ".ruim"), true) } catch (_: IOException) { } }
    }
    @Synchronized private fun bibTexto() = "{\"v\":2,\"itens\":${itens.emTexto()},\"dia\":${aspas(dia)}" + (if (gostos != "") ",\"gostos\":$gostos" else "") + "}"
    @Synchronized private fun gravaBib() { val hoje = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT).format(java.util.Date()); if (dia != hoje) { try { bibArq.copyTo(bibAntes, true) } catch (_: IOException) { }; dia = hoje }; val t = File(bibArq.path + ".parte"); t.outputStream().use { it.write(bibTexto().toByteArray()); it.fd.sync() }; if (!t.renameTo(bibArq)) { bibArq.delete(); t.renameTo(bibArq) } }
    @Synchronized private fun mudaBib(t: String): Int {
        val c = Cru(t); var de = ""; var vem: Map<String, Pedaco> = emptyMap(); var g = ""; c.objeto { k -> when (k) { "de" -> de = c.cru(); "itens" -> vem = pedacos(c); "gostos" -> g = c.cru(); else -> c.cru() } }
        val novos = LinkedHashMap<String, Pedaco>(); for ((k, v) in vem) if (k.length in 3..399 && k[1] == ':' && (k[0] in 'a'..'z' || k[0] == 'T') && v.hora > 0) { val a = itens[k]; if (a == null || a.perde(v)) { itens[k] = v; novos[k] = v } }
        if (g.startsWith("{")) gostos = g; if (novos.isNotEmpty()) { val m = "{\"de\":${if (de.startsWith("\"")) de else "\"\""},\"itens\":${novos.emTexto()}}"; for (o in ouvintes) o.offer(m) }
        if (novos.isNotEmpty() || g != "") gravaBib(); return novos.size
    }
    /** O que a biblioteca sabe de uma obra: serve para achar a de extensão pelo endereço, e não pelo número. */
    /** Uma obra que veio do PC tem o número de lá: a mesma fonte com o mesmo endereço continua sendo ela. */
    @Synchronized fun numeroDe(fid: String, url: String): Int? { for ((k, v) in itens) if (k.startsWith("o:x-") && url in v.valor.replace("\\/", "/")) try { val d = JSONObject(v.valor); if (d.optString("fid") == fid && d.optString("url") == url) return k.substring(4).toIntOrNull() } catch (_: Exception) { }; return null }
    @Synchronized fun obraGuardada(id: String): JSONObject? = itens["o:$id"]?.takeIf { it.valor.startsWith("{") }?.let { JSONObject(it.valor) }

    /* ---------- atendimento ---------- */
    private fun J(b: Any) = Resposta(200, "application/json; charset=utf-8", if (b is ByteArray) b else b.toString().toByteArray())
    private val nada = Resposta(404, "text/plain; charset=utf-8", "não achei".toByteArray())
    private fun img(b: ByteArray) = Resposta(200, tipoDe(b).ifEmpty { "image/jpeg" }, b)
    private val capinhas = File(dados, "capas").apply { mkdirs() }
    private fun nomeDe(k: String) = hexa(MessageDigest.getInstance("SHA-1").digest(k.toByteArray())).take(20) + ".jpg"
    private fun minhaCapa(k: String) = File(capinhas, "minha-" + nomeDe(k))
    private val semCapa = ConcurrentHashMap<Int, Long>()
    fun esqueceCapas() = semCapa.clear()
    /** A capa de uma obra de extensão: a guardada; depois a extensão; depois o endereço que veio junto com a biblioteca de outro aparelho. */
    private fun capaX(n: Int): ByteArray? {
        val a = File(capinhas, "x-$n.jpg"); if (a.exists()) return a.readBytes(); if (net.estado() == 0 || System.currentTimeMillis() - (semCapa[n] ?: 0L) < 600000) return null
        val b = (try { motor.capa(n).takeIf { tipoDe(it) != "" } } catch (_: Throwable) { null }) ?: direta(motor.origem(n)); if (b == null) semCapa[n] = System.currentTimeMillis() else a.writeBytes(b); return b
    }
    private fun direta(u: String): ByteArray? {
        val h = u.toHttpUrlOrNull()?.host ?: return null
        for (de in listOf("https://${Site.dominio(h)}/", "")) try { return figura.traz(u, de) } catch (e: Exception) { Diario.anota("capa direta: $e") }
        return null
    }
    /** A imagem de um endereço, guardada por ele. A página pode trocar por uma versão menor. */
    private fun capaUrl(p: Pedido): Resposta {
        val u = (p.busca["u"] ?: "").trim(); if (!u.startsWith("https://") || u.length > 6000) throw Falha(400, "endereço que não serve", "Esse endereço não serve"); val a = File(capinhas, "u-" + nomeDe(u))
        if (p.metodo == "PUT") { if (tipoDe(p.corpo) != "image/jpeg" || p.corpo.size > 3 * MB) throw Falha(415, "não é uma imagem", "Isso não é uma imagem"); a.writeBytes(p.corpo); return J("{\"ok\":1}") }
        if (a.exists()) return img(a.readBytes())
        val b = figura.traz(u); a.writeBytes(b)
        synchronized(semCapa) { val G = capinhas.listFiles { _, x -> x.startsWith("u-") }.orEmpty(); var total = G.sumOf { it.length() }; for (x in G.filter { it.length() > MB && it != a }.sortedBy { it.lastModified() }) { if (total <= 120 * MB) break; total -= x.length(); x.delete() } } // as que só foram olhadas, inteiras, não enchem o celular
        return img(b)
    }
    private fun lote(p: Pedido): JSONArray = p.texto.trim().let { if (it.startsWith("[")) JSONArray(it) else if (it == "" || it == "{}") JSONArray() else JSONArray("[$it]") }
    private val rCapa = Regex("/capa/($ID)/([0-9a-f-]{36}\\.(?:jpe?g|png|gif|webp))", RegexOption.IGNORE_CASE); private val rCapaX = Regex("/capa/x-(\\d{1,9})/c"); private val rOrigem = Regex("/capaorigem/x-(\\d{1,9})"); private val rPag = Regex("/pagina/($ID)/(\\d{1,4})"); private val rLista = Regex("/(capas|capitulos|paginas|quanto|obra)/($ID|x-\\d{1,9}|b-[a-z0-9-]{1,60})")

    fun atende(p: Pedido): Resposta? {
        val u = p.caminho
        when (p.metodo) {
            "POST" -> return when (u) {
                "/traz" -> { val f = traz(p); J(guardados().put("feitos", f)) }
                "/guardar" -> { fila.guarda(lote(p)); J(guardados()) }
                "/cancelar" -> { val L = lote(p); dispensa(fila.sozinhos(L)); fila.cancela(L); J(guardados()) }
                "/pausa" -> { fila.pausa(JSONObject(p.texto).optInt("v") == 1); J(guardados()) }
                "/denovo" -> { fila.denovo(lote(p)); J(guardados()) }
                "/tirafalha" -> { fila.tiraFalha(lote(p)); J(guardados()) }
                "/apagar" -> { val L = lote(p); dispensa((0 until L.length()).map { L.optString(it) }.filter { salvos[it]?.info?.optInt("auto") == 1 }); apagar(L); J(guardados()) }
                else -> null
            }
            "PUT" -> return when {
                u == "/biblioteca" -> J(JSONObject().put("n", mudaBib(p.texto)))
                u == "/capaurl" -> capaUrl(p)
                u.startsWith("/minhacapa/") -> { if (tipoDe(p.corpo) != "image/jpeg") throw Falha(415, "não é uma imagem"); minhaCapa(dec(u.substring(11))).writeBytes(p.corpo); J("{\"ok\":1}") }
                else -> null
            }
        }
        if (p.metodo != "GET" && p.metodo != "HEAD") return Resposta(405, "text/plain", "recusado".toByteArray())
        when (u) {
            "/biblioteca" -> return J(bibTexto())
            "/guardados" -> return J(guardados())
            "/capaurl" -> return capaUrl(p)
            "/fas" -> { val s = (p.busca["q"] ?: "").trim().take(100); if (s.length < 2) throw Falha(400, "falta o nome"); return Resposta(200, "text/xml; charset=utf-8", lista("fas" + s.lowercase()) { rede.newCall(Request.Builder().url(fas + URLEncoder.encode(s, "UTF-8")).header("User-Agent", "Kumo").build()).execute().use { if (!it.isSuccessful) throw Falha(502, "DeviantArt ${it.code}", "O DeviantArt não respondeu"); it.body.string() } }) } // artes de fã: o feed público, com o nome de quem desenhou
            "/busca" -> { semMdx(); val s = (p.busca["q"] ?: "").trim().take(100); return if (s.length < 2) J("[]") else J(lista("busca" + s.lowercase()) { procura(s) }) }
            "/memoria" -> { val t = p.busca["teto"]?.toLongOrNull(); return synchronized(tem) { if (t != null && t in 50..2000) { teto = t * MB; enxuga() }; if ("limpa" in p.busca) { tem.keys.forEach { File(cache, it).delete() }; tem.clear(); peso = 0 }; J(JSONObject().put("mb", Math.round(peso * 10.0 / MB) / 10.0).put("itens", tem.size).put("teto", teto / MB)) } }
            "/avisos" -> return Resposta(200, "text/event-stream", fluxo = { o -> val f = LinkedBlockingQueue<String>(); ouvintes.add(f); try { o.write(":\n\n".toByteArray()); o.flush(); while (true) { val m = f.poll(20, TimeUnit.SECONDS); o.write((if (m == null) ":\n\n" else "data: $m\n\n").toByteArray()); o.flush() } } catch (_: IOException) { } finally { ouvintes.remove(f) } })
        }
        if (u.startsWith("/minhacapa/")) { val a = minhaCapa(dec(u.substring(11))); return if (a.exists()) Resposta(200, "image/jpeg", arquivo = a) else nada }
        rPag.matchEntire(u)?.let { m -> val id = m.groupValues[1]; val i = m.groupValues[2].toInt(); val q = if (p.busca["q"] == "o") "o" else "e"; val b = pagina(id, i, q, true); return Resposta(200, tipoDe(b), b, depois = { fundo.execute { try { adianta(id, i, q, quantas(id), 4) } catch (_: Throwable) { } } }) }
        rCapaX.matchEntire(u)?.let { m -> return capaX(m.groupValues[1].toInt())?.let { img(it) } ?: nada }
        rOrigem.matchEntire(u)?.let { m -> return J(JSONObject().put("u", motor.origem(m.groupValues[1].toInt()))) }
        rCapa.matchEntire(u)?.let { m ->
            val id = m.groupValues[1]; val k = "$id/${m.groupValues[2]}.${if ("g" in p.busca) 512 else 256}.jpg"; val c = "capa_" + k.replace('/', '_'); val off = File(capinhas, "$id.jpg")
            val b = pega(c) ?: try { entra(true); try { busca("$capas/covers/$k").use { if (!it.isSuccessful) throw Falha(502, "sem capa"); lembra(c, it.body.bytes()) } } finally { sai() } } catch (e: Exception) { if (off.exists()) off.readBytes() else throw e } // sem internet, usa a capa que foi junto com o capítulo
            if (!off.exists() && salvos.values.any { it.info.optString("id") == id }) off.writeBytes(b); return img(b)
        }
        rLista.matchEntire(u)?.let { m ->
            val oque = m.groupValues[1]; val id = m.groupValues[2]; val x = if (id.startsWith("x-")) id.substring(2).toInt() else 0; if (x == 0 && (oque == "quanto" || oque == "obra")) semMdx()
            if (id.startsWith("b-") && oque != "capitulos") return nada; val nova = "nova" in p.busca
            return when (oque) {
                "paginas" -> { if (nova && !salvos.containsKey(id)) casaNova(id); J(JSONObject().put("n", quantas(id))) }
                "capas" -> if (x > 0) J("[]") else J(lista("capas$id", nova) { volumes(id) })
                "obra" -> J(lista("obra$id", nova) { if (x > 0) motor.obra(x) else umaObra(id) })
                "quanto" -> if (x > 0) { val L = JSONArray(String(lista("caps$id") { motor.capitulos(x) })); val n = HashSet<String>(); var max = 0.0; L.cada { n.add(it.txt("c")); max = maxOf(max, it.txt("c").toDoubleOrNull() ?: 0.0) }; J(JSONObject().put("pt", n.size).put("max", Math.floor(max))) } else { var r = JSONObject(); val Q = linguas(p.busca["l"]); for (g in Q) { r = JSONObject(String(lista(naLingua("quanto", id, g)) { quanto(id, g) })).put("l", g); if (r.optInt("pt") > 0) break }; if (r.optInt("pt") == 0) r.put("l", Q[0]); J(r) }
                else -> {
                    val meus = salvos.values.filter { it.info.optString("id") == id }.map { s -> val i = s.info; JSONObject().put("id", i.getString("cap")).put("c", i.optString("num")).put("v", i.optString("vol")).put("t", i.optString("tit")).put("p", s.pg.size).put("d", "").put("g", i.optString("grupo")).put("meu", i.optInt("meu")).also { if (i.txt("l") != "") it.put("l", i.txt("l")) } }
                    var L = JSONArray(); if (x > 0 || EUID.matches(id)) try { if (x == 0) semMdx(); L = capitulosDe(id, nova, p.busca["l"]); if (nova) esqueceListas("quanto$id") } catch (e: Throwable) { if (meus.isEmpty()) throw e; return J(JSONArray(meus.map { it.put("off", 1) })) } // sem internet, só o que está guardado
                    val ja = HashSet<String>(); L.cada { ja.add(it.getString("id")) }; val daqui = if (L.length() > 0) L.getJSONObject(0).txt("l") else null; for (s in meus) if (s.getString("id") !in ja && (x > 0 || s.optInt("meu") == 1 || daqui == null || s.txt("l") == daqui)) L.put(s); J(L) // o guardado em outra língua continua em Downloads
                }
            }
        }
        return null
    }
}
