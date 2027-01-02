package app.kumo.leitor

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.SourceFactory
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import mihon.data.dalvik.DelegateLastClassLoaderCompat
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)
fun hexa(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

/** As extensões do Tachiyomi rodando no próprio aparelho, com o carregador do Mihon. Nada vem instalado: a pessoa diz de que lista e escolhe. */
class Motor(private val ctx: Context, private val rede: NetworkHelper) {
    lateinit var acervo: Acervo
    private val casa = File(ctx.filesDir, "extensoes").apply { mkdirs() }; private val lojas = File(ctx.filesDir, "lojas").apply { mkdirs() }; private val icones = File(ctx.cacheDir, "icones").apply { mkdirs() }
    private val arqRepos = File(ctx.filesDir, "repos.json"); private val arqObras = File(ctx.filesDir, "obras-ext.json"); private val json = Json { ignoreUnknownKeys = true }

    class Ext(val p: String, val nome: String, val versao: String, val cod: Long, val a: Int, val fontes: List<Source>)
    private class Obra(val fid: String, val url: String, var t: String, var capa: String)
    private class Cap(val s: Source, val c: SChapter)
    private class Folhas(val t: Long, val L: List<Page>)
    private val tem = ConcurrentHashMap<String, Ext>(); private val fonte = ConcurrentHashMap<String, Source>(); private val quebradas = ConcurrentHashMap<String, String>()
    private val obras = ConcurrentHashMap<Int, Obra>(); private val caps = ConcurrentHashMap<Long, Cap>(); private val folhas = object : LinkedHashMap<Long, Folhas>(16, .75f, true) { override fun removeEldestEntry(e: Map.Entry<Long, Folhas>) = size > 12 }
    private val trancas = ConcurrentHashMap<Long, Any>(); private var cat: Map<String, Item> = emptyMap(); private var nomes: Map<String, String> = emptyMap(); private var catEm = 0L; private var carregou = false

    /* ---------- pedidos à fonte, com a resposta em palavras simples ---------- */
    private fun <T> pede(ms: Long = 60000, f: suspend () -> T): T = try { runBlocking(Dispatchers.IO) { withTimeout(ms) { f() } } } catch (e: Falha) { throw e } catch (e: Throwable) { Diario.anota("extensão: $e"); throw Falha(502, e.toString(), claro(e), e) }
    private fun baixa(u: String, max: Long = 60_000_000): ByteArray = rede.client.newCall(Request.Builder().url(u).header("User-Agent", UA).build()).execute().use { r -> if (!r.isSuccessful) throw HttpException(r.code); if (r.body.contentLength() > max) throw IOException("grande demais"); r.body.bytes() }

    /* ---------- listas de extensões ---------- */
    private fun enderecos(): List<String> = try { JSONArray(arqRepos.readText()).let { a -> List(a.length()) { a.getString(it) } } } catch (_: Exception) { emptyList() }
    private fun poeEnderecos(L: List<String>) { arqRepos.writeText(JSONArray(L).toString()); catEm = 0 }
    private fun arqLoja(u: String) = File(lojas, hexa(sha(u.toByteArray())).take(24) + ".json")
    @Synchronized private fun abreCat(nova: Boolean) {
        if (!nova && System.currentTimeMillis() - catEm < 3_600_000) return
        val m = LinkedHashMap<String, Item>(); val n = LinkedHashMap<String, String>(); var erro: Throwable? = null; var fresco = true
        for (u in enderecos()) {
            val a = arqLoja(u)
            val c = try { LeLoja(::baixa).abre(u).also { a.writeText(json.encodeToString(Catalogo.serializer(), it)) } } catch (e: Throwable) { erro = e; fresco = false; try { json.decodeFromString(Catalogo.serializer(), a.readText()) } catch (_: Exception) { null } } // sem internet vale a última lista
            if (c != null) { n[u] = c.nome; for (i in c.itens) { val j = m[i.p]; if (j == null || j.cod < i.cod) m[i.p] = i } }
        }
        if (m.isEmpty() && erro != null) throw Falha(502, erro.toString(), if (erro is Falha) erro.diz else claro(erro))
        cat = m; nomes = n; catEm = if (fresco) System.currentTimeMillis() else 0
    }
    fun repos(): JSONArray = JSONArray(enderecos().map { JSONObject().put("n", nomes[it] ?: it.removePrefix("https://").substringBefore('/')).put("u", it) })
    fun poeRepo(u: String) { val L = enderecos(); if (u in L) return; val c = try { LeLoja(::baixa).abre(u) } catch (e: Falha) { throw e } catch (e: Throwable) { throw Falha(502, e.toString(), if (e is IOException || e is HttpException) claro(e) else "Esse endereço não é uma lista de extensões") }; arqLoja(u).writeText(json.encodeToString(Catalogo.serializer(), c)); poeEnderecos(L + u) }
    fun tiraRepo(u: String) { poeEnderecos(enderecos() - u); arqLoja(u).delete() }

    /* ---------- extensões instaladas: um arquivo só de leitura para cada uma, dentro da pasta privada do app ---------- */
    @Suppress("DEPRECATION")
    private val bandeiras = PackageManager.GET_CONFIGURATIONS or PackageManager.GET_META_DATA or PackageManager.GET_SIGNATURES or (if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else 0)
    private fun olha(a: File): PackageInfo? = ctx.packageManager.getPackageArchiveInfo(a.absolutePath, bandeiras)?.takeIf { p -> p.reqFeatures.orEmpty().any { it.name == "tachiyomi.extension" } }
    @Suppress("DEPRECATION")
    private fun assinaturas(p: PackageInfo): List<String> = (if (Build.VERSION.SDK_INT >= 28) p.signingInfo?.let { if (it.hasMultipleSigners()) it.apkContentsSigners else it.signingCertificateHistory } else p.signatures).orEmpty().filterNotNull().map { hexa(sha(it.toByteArray())) }

    private fun carrega(a: File): Ext {
        val p = olha(a) ?: throw IllegalStateException("não é uma extensão"); val m = p.applicationInfo?.metaData ?: throw IllegalStateException("extensão sem dados"); val versao = p.versionName.orEmpty()
        val lib = m.getFloat("tachiyomix.extensionLib").takeUnless { it == 0f }?.toString()?.toDouble() ?: versao.substringBeforeLast('.').toDoubleOrNull()
        if (lib == null || lib < 1.4 || lib > 1.6) throw Falha(502, "biblioteca $lib", "Esta extensão pede uma versão mais nova do Kumo")
        val cl = DelegateLastClassLoaderCompat(a.absolutePath, null, ctx.classLoader)
        val fontes = (m.getString("tachiyomi.extension.class") ?: throw IllegalStateException("extensão sem fonte")).split(';').map { it.trim() }.flatMap { c ->
            when (val o = Class.forName(if (c.startsWith(".")) p.packageName + c else c, false, cl).getDeclaredConstructor().newInstance()) { is Source -> listOf(o); is SourceFactory -> o.createSources(); else -> throw IllegalStateException("fonte estranha: ${o.javaClass}") }
        }
        val nome = m.getString("tachiyomix.name") ?: cat[p.packageName]?.n ?: fontes.firstOrNull()?.name ?: p.packageName
        return Ext(p.packageName, nome, versao, PackageInfoCompat.getLongVersionCode(p), if (m.getInt("tachiyomix.contentWarning") > 0 || m.getInt("tachiyomi.extension.nsfw") == 1) 1 else 0, fontes)
    }
    private fun poe(e: Ext) { tira(e.p); tem[e.p] = e; for (s in e.fontes) fonte[s.id.toString()] = s }
    private fun tira(p: String) { tem.remove(p)?.fontes?.forEach { fonte.remove(it.id.toString()) } }
    /** Abre as extensões já instaladas. Uma que quebre não derruba as outras. */
    @Synchronized fun abre() {
        if (carregou) return; carregou = true
        try { val d = JSONObject(arqObras.readText()); for (k in d.keys()) { val o = d.getJSONArray(k); obras[k.toInt()] = Obra(o.getString(0), o.getString(1), o.getString(2), o.optString(3)) } } catch (_: Exception) { }
        for (a in casa.listFiles().orEmpty()) { if (a.name.endsWith(".parte")) { a.delete(); continue }; if (!a.name.endsWith(".ext")) continue; if (a.canWrite()) a.setReadOnly(); try { poe(carrega(a)) } catch (e: Throwable) { Diario.anota("extensão ${a.name}: $e"); quebradas[a.name.removeSuffix(".ext")] = e.toString() } }
    }
    private fun achaFonte(id: String): Source { abre(); return fonte[id] ?: throw Falha(502, "sem a fonte $id", "Falta instalar neste celular a extensão desta obra", fim = true) }
    /** As extensões que estão neste aparelho, só pelos nomes dos arquivos. */
    fun tenho(): JSONArray = JSONArray(casa.list().orEmpty().filter { it.endsWith(".ext") }.map { it.removeSuffix(".ext") }.sorted())
    /** O endereço do site de uma extensão, da lista ou dela mesma. */
    fun site(p: String): String {
        if (cat.isEmpty()) try { abreCat(false) } catch (_: Falha) { }
        return cat[p]?.site?.takeIf { it != "" } ?: tem[p]?.fontes.orEmpty().filterIsInstance<HttpSource>().sortedBy { if (it.lang == "pt-BR") 0 else if (it.lang == "pt") 1 else 2 }.firstNotNullOfOrNull { s -> try { s.baseUrl.takeIf { it.startsWith("http") } } catch (_: Throwable) { null } }.orEmpty()
    }

    private fun enxuta(p: String): JSONObject? {
        val e = tem[p]; val i = cat[p]; if (e == null && i == null) return null; val inst = e != null || quebradas.containsKey(p)
        return JSONObject().put("p", p).put("n", i?.n ?: e!!.nome).put("l", i?.l ?: e!!.fontes.map { it.lang }.toSet().let { if (it.size == 1) it.first() else "all" }).put("v", e?.versao ?: i!!.v).put("a", i?.a ?: e!!.a).put("i", if (inst) 1 else 0).put("u", if (inst && i != null && i.cod > (e?.cod ?: 0)) 1 else 0).put("o", if (i == null) 1 else 0)
    }
    fun estado(): JSONObject = JSONObject().put("tem", true).put("obra", JSONObject.NULL).put("pesa", 0).put("ligado", false).put("ligando", false).put("mb", 0)
    fun lista(nova: Boolean): JSONArray { abre(); abreCat(nova); return JSONArray((cat.keys + tem.keys).mapNotNull { enxuta(it) }) }

    fun muda(p: String, o: String): JSONObject {
        abre()
        if (o == "uninstall") { tira(p); quebradas.remove(p); File(casa, "$p.ext").delete(); return enxuta(p) ?: JSONObject().put("p", p).put("i", 0).put("u", 0) }
        abreCat(false); val i = cat[p] ?: throw Falha(404, "sem a extensão $p", "Essa extensão saiu da lista"); val tmp = File(casa, "$p.parte"); val alvo = File(casa, "$p.ext")
        try {
            pede(120000) { tmp.writeBytes(baixa(i.apk)) }
            val info = olha(tmp); if (info == null || info.packageName != p) throw Falha(502, "pacote errado", "O arquivo não é essa extensão, então joguei fora")
            if (i.chave !in assinaturas(info)) throw Falha(502, "assinatura errada", "A assinatura não é a da lista, então joguei fora")
            val antes = if (alvo.exists()) olha(alvo) else null; if (antes != null && PackageInfoCompat.getLongVersionCode(info) < PackageInfoCompat.getLongVersionCode(antes)) throw Falha(502, "versão velha", "A versão da lista é mais antiga que a instalada")
            tmp.setReadOnly(); val e = try { carrega(tmp) } catch (e: Falha) { throw e } catch (e: Throwable) { Diario.anota("instalar $p: $e"); throw Falha(502, e.toString(), "Esta extensão não abriu neste celular") }
            val unica = File(casa, "$p.ext"); if (!tmp.renameTo(unica)) { unica.delete(); if (!tmp.renameTo(unica)) throw IOException("não troquei") }
            quebradas.remove(p); poe(try { carrega(unica) } catch (_: Throwable) { e })
        } catch (e: IOException) { throw Falha(502, e.toString(), claro(e)) } finally { tmp.delete() }
        return enxuta(p)!!
    }
    /** De cada extensão, a fonte na primeira língua da pessoa; sem ela, a que junta tudo, e depois a segunda língua. */
    fun fontes(Q: List<String>): JSONArray {
        abre(); val r = JSONArray()
        for (e in tem.values.sortedBy { it.nome.lowercase() }) { val L = e.fontes.filter { it is CatalogueSource }; val q = { l: String -> L.filter { it.lang.equals(l, true) } }; val b = { l: String -> L.filter { it.lang.substringBefore('-').equals(l.substringBefore('-'), true) } }; for (s in (listOf(q(Q[0]), b(Q[0]), q("all")) + Q.drop(1).flatMap { listOf(q(it), b(it)) } + listOf(q("en"), L.take(1))).firstOrNull { it.isNotEmpty() }.orEmpty()) r.put(JSONObject().put("id", s.id.toString()).put("n", s.name).put("l", s.lang).put("a", e.a).put("p", e.p)) }
        return r
    }
    fun icone(p: String): ByteArray {
        val a = File(icones, "$p.png"); if (a.exists()) return a.readBytes()
        if (cat.isEmpty()) try { abreCat(false) } catch (_: Falha) { }
        val u = cat[p]?.icone?.takeIf { it.startsWith("https://") } ?: throw Falha(404, "sem ícone"); return pede(20000) { baixa(u, 3_000_000) }.also { if (tipoDe(it) != "") a.writeBytes(it) }
    }

    /* ---------- obras: o número é tirado da fonte e do endereço, então a mesma obra tem sempre o mesmo ---------- */
    private fun numero(fid: String, url: String): Int { val h = sha("$fid|$url".toByteArray()); var n = 0L; for (i in 0 until 6) n = n shl 8 or (h[i].toLong() and 0xff); return (100_000_000 + n % 900_000_000).toInt() }
    private fun guardaObras() = synchronized(arqObras) { val d = JSONObject(); for ((k, o) in obras.entries.sortedByDescending { it.key }.take(1500)) d.put(k.toString(), JSONArray(listOf(o.fid, o.url, o.t, o.capa))); val t = File(arqObras.path + ".parte"); t.writeText(d.toString()); t.renameTo(arqObras) }
    private fun obraN(n: Int): Obra {
        abre(); obras[n]?.let { return it }
        val o = acervo.obraGuardada("x-$n") ?: throw Falha(404, "sem a obra $n", "Não achei esta obra. Procure ela de novo pelo nome"); val f = o.optString("fid"); val u = o.optString("url"); if (f == "" || u == "") throw Falha(404, "obra sem endereço", "Esta obra veio sem o endereço da fonte")
        return Obra(f, u, o.optString("t"), https(o.optString("cu"))).also { obras[n] = it }
    }
    private fun https(u: String?): String = u?.takeIf { it.startsWith("https://") }.orEmpty()
    /** O endereço da capa, só com o que já está guardado. */
    fun origem(n: Int): String { abre(); return https(obras[n]?.capa).ifEmpty { https(acervo.obraGuardada("x-$n")?.optString("cu")) } }
    private fun seguro(f: () -> String?): String = try { f().orEmpty() } catch (_: UninitializedPropertyAccessException) { "" }
    private fun daObra(n: Int, fid: String, url: String, s: Source, m: SManga, t: String): JSONObject {
        val g = m.genre.orEmpty(); val st = when (m.status) { SManga.ONGOING -> "o"; SManga.COMPLETED, SManga.PUBLISHING_FINISHED -> "c"; SManga.ON_HIATUS -> "h"; SManga.CANCELLED -> "x"; else -> "" }; val nada = JSONArray()
        return JSONObject().put("id", "x-$n").put("m", t).put("pt", nada).put("en", nada).put("ro", nada).put("es", nada).put("lg", if (Regex("manhwa|webtoon", RegexOption.IGNORE_CASE).containsMatchIn(g)) "ko" else if (Regex("manhua", RegexOption.IGNORE_CASE).containsMatchIn(g)) "zh" else "ja").put("ano", 0).put("st", st)
            .put("nt", if (Regex("manhwa|webtoon|manhua|\\bmang[aá]\\b", RegexOption.IGNORE_CASE).containsMatchIn(g)) 0 else 1).put("autor", m.author?.takeIf { it.isNotBlank() } ?: m.artist.orEmpty()).put("capa", if (obras[n]?.capa.isNullOrEmpty()) "" else "c").put("fim", 0).put("tem", 0).put("ext", s.name).put("fid", fid).put("url", url).put("cu", https(obras[n]?.capa))
    }
    private fun entra(fid: String, s: Source, m: SManga): JSONObject? {
        val url = seguro { m.url }; val t = seguro { m.title }; if (url == "" || t == "") return null; val n = acervo.numeroDe(fid, url) ?: numero(fid, url); val capa = m.thumbnail_url.orEmpty()
        val o = obras[n]; if (o == null) obras[n] = Obra(fid, url, t, capa) else { o.t = t; if (capa != "") o.capa = capa }
        return daObra(n, fid, url, s, m, t)
    }
    fun busca(f: String, q: String): JSONArray { val s = achaFonte(f); val L = pede { s.getSearchManga(1, q, s.getFilterList()) }.mangas.take(24).mapNotNull { entra(f, s, it) }; guardaObras(); return JSONArray(L) }
    /** O que a fonte tem, sem procurar por nome: as mais lidas ou as novas, uma página de cada vez. */
    fun vitrine(f: String, novas: Boolean, p: Int): JSONObject {
        val s = achaFonte(f); if (novas && !s.supportsLatest) throw Falha(404, "sem novas", "Essa fonte não separa as novidades")
        var r = pede { if (novas) s.getLatestUpdates(p) else s.getPopularManga(p) }
        if (!novas && p == 1 && r.mangas.isEmpty()) r = pede { s.getSearchManga(1, "", s.getFilterList()) }
        val L = r.mangas.mapNotNull { entra(f, s, it) }; guardaObras(); return JSONObject().put("L", JSONArray(L)).put("mais", if (r.hasNextPage) 1 else 0)
    }
    private fun manga(o: Obra) = SManga.create().apply { url = o.url; title = o.t.ifEmpty { "Sem nome" } }
    fun obra(n: Int): JSONObject {
        val o = obraN(n); val s = achaFonte(o.fid); val m = pede { s.getMangaUpdate(manga(o), emptyList(), true, false) }.manga
        val t = seguro { m.title }; if (t != "" && o.t == "") o.t = t; if (!m.thumbnail_url.isNullOrEmpty()) o.capa = m.thumbnail_url!!; guardaObras(); return daObra(n, o.fid, o.url, s, m, o.t)
    }
    fun capa(n: Int): ByteArray {
        val o = obraN(n); val s = achaFonte(o.fid); val h = s as? HttpSource; val antes = o.capa
        fun traz() = pede(45000) { (h?.client ?: rede.client).newCall(if (h != null) GET(o.capa, h.headers) else GET(o.capa)).execute().use { if (!it.isSuccessful) throw HttpException(it.code); it.body.bytes() } }
        if (antes != "") try { return traz() } catch (e: Falha) { if (temRobo(e)) throw e }
        obra(n); if (o.capa == "" || o.capa == antes) throw Falha(404, "sem capa"); return traz() // o endereço mudou: a fonte disse o novo
    }
    fun capitulos(n: Int): JSONArray {
        val o = obraN(n); val s = achaFonte(o.fid); val L = pede(90000) { s.getMangaUpdate(manga(o), emptyList(), false, true) }.chapters.reversed(); val r = JSONArray(); if (L.isEmpty()) throw Falha(502, "sem capítulos", "Esta fonte não tem capítulos desta obra")
        L.forEachIndexed { k, c ->
            val url = seguro { c.url }; if (url == "") return@forEachIndexed; val nome = seguro { c.name }; val h = sha("${o.fid}|$url".toByteArray()); var id = 0L; for (i in 0 until 6) id = id shl 8 or (h[i].toLong() and 0xff); caps[id] = Cap(s, c)
            val num = numeroCap(o.t, nome, c.chapter_number.toDouble()); val txt = if (num >= 0) enxuto(num) else (k + 1).toString()
            r.put(JSONObject().put("id", "e0000000-0000-4000-8000-" + "%012x".format(id)).put("c", txt).put("v", Regex("vol(?:ume|\\.)?\\s*(\\d+)", RegexOption.IGNORE_CASE).find(nome)?.groupValues?.get(1) ?: "")
                .put("t", nome.replace(Regex("^\\s*(vol\\S*\\s*\\d+\\s*)?(cap[ií]tulo|cap\\.?|chapter|ch\\.?|epis[oó]dio|ep\\.?|#)?\\s*[\\d.,]+\\s*[:–-]?\\s*", RegexOption.IGNORE_CASE), "").take(120)).put("p", 0).put("d", if (c.date_upload > 0) Instant.ofEpochMilli(c.date_upload).toString() else "").put("g", c.scanlator.orEmpty()))
        }
        return r
    }
    /** O endereço das páginas vence, então a lista vale por 10 minutos; com [desde], só se foi pedida depois dessa hora. */
    private fun lista(n: Long, desde: Long = 0): List<Page> {
        fun boa(): List<Page>? = synchronized(folhas) { folhas[n]?.takeIf { it.t >= desde && System.currentTimeMillis() - it.t < 600000 }?.L }
        return boa() ?: synchronized(trancas.computeIfAbsent(n) { Any() }) { boa() ?: listaNova(n) } // três páginas ao mesmo tempo fazem um pedido só
    }
    private fun listaNova(n: Long): List<Page> {
        val c = caps[n] ?: throw Falha(404, "sem o capítulo", "Abra a obra de novo para achar este capítulo"); val t = System.currentTimeMillis(); val L = pede(90000) { c.s.getPageList(c.c) }
        if (L.isEmpty()) throw Falha(502, "sem páginas", "A fonte não mandou as páginas deste capítulo"); synchronized(folhas) { folhas[n] = Folhas(t, L) }; return L
    }
    fun paginas(n: Long, desde: Long = 0): Int = lista(n, desde).size
    /** Os capítulos das extensões só existem na memória. Depois que o app fecha, a lista da obra é pedida de novo para achar o que estava na fila. */
    fun garante(n: Long, obra: String) {
        if (caps.containsKey(n)) return
        capitulos(obra.removePrefix("x-").toIntOrNull() ?: throw Falha(404, "sem a obra $obra", "Não achei a obra deste capítulo", fim = true))
        if (!caps.containsKey(n)) throw Falha(404, "sem o capítulo", "Este capítulo saiu da fonte", fim = true)
    }
    fun imagem(n: Long, i: Int): ByteArray {
        val p = lista(n).getOrNull(i) ?: throw Falha(404, "sem essa página"); val s = caps[n]?.s as? HttpSource ?: throw Falha(502, "fonte sem imagem", fim = true)
        return pede(60000) { if (p.imageUrl.isNullOrEmpty()) p.imageUrl = s.getImageUrl(p); s.getImage(p).use { it.body.bytes() } }
    }

    /** Um teste de verdade de uma extensão: mostra obras, abre uma, pega um capítulo e a primeira imagem. Nada fica guardado. */
    fun testa(f: String): JSONObject {
        val a = System.currentTimeMillis(); var passo = "busca"; var ate = 0L
        fun <T> tenta(g: suspend () -> T): T = pede((ate - System.currentTimeMillis()).coerceAtLeast(1)) { g() }
        fun comeca(p: String) { passo = p; ate = System.currentTimeMillis() + 25000 }
        fun fim(erro: String) = JSONObject().put("f", f).put("ok", if (erro == "") 1 else 0).put("passo", passo).put("ms", System.currentTimeMillis() - a).put("erro", erro)
        try {
            val s = achaFonte(f); val h = s as? HttpSource; comeca("busca")
            val M = (try { tenta { s.getPopularManga(1) }.mangas } catch (e: Falha) { if (temRobo(e)) throw e; emptyList<SManga>() }).ifEmpty { comeca("busca"); tenta { s.getSearchManga(1, "a", s.getFilterList()) }.mangas }
            if (M.isEmpty()) return fim("Esta fonte não mostrou nenhuma obra")
            comeca("capitulos"); var C: List<SChapter> = emptyList(); var erro: Falha? = null
            for (m in M.take(3)) { try { C = tenta { s.getMangaUpdate(m, emptyList(), false, true) }.chapters } catch (e: Falha) { erro = e }; if (C.isNotEmpty()) break }
            if (C.isEmpty()) return fim(erro?.diz ?: "As obras desta fonte vieram sem capítulos")
            comeca("paginas"); var P: List<Page> = emptyList(); erro = null
            for (c in listOf(C.last(), C.first()).distinct()) { try { P = tenta { s.getPageList(c) } } catch (e: Falha) { erro = e }; if (P.isNotEmpty()) break } // o primeiro capítulo costuma ser aberto para todos
            if (P.isEmpty()) return fim(erro?.diz ?: "O capítulo veio sem páginas")
            comeca("imagem"); if (h == null) return fim("Esta fonte não mostra imagens")
            val p = P[0]; val b = tenta { if (p.imageUrl.isNullOrEmpty()) p.imageUrl = h.getImageUrl(p); h.getImage(p).use { it.body.bytes() } }
            return fim(if (tipoDe(b) == "") "A página veio, mas não é uma imagem" else "")
        } catch (e: Throwable) { return fim(claro(e)) }
    }
}

fun enxuto(n: Double): String = "%.3f".format(java.util.Locale.ROOT, n).trimEnd('0').trimEnd('.')

/** O número do capítulo a partir do nome, na mesma regra do Tachiyomi: assim o PC e o celular dão o mesmo número. */
fun numeroCap(obra: String, nome: String, dado: Double): Double {
    if (dado == -2.0 || dado > -1.0) return dado
    val s = nome.lowercase().replace(obra.lowercase(), "").trim().replace(',', '.').replace('-', '.').replace(Regex("\\s(?=extra|special|omake)"), "")
    val num = Regex("([0-9]+)(\\.[0-9]+)?(\\.?[a-z]+)?"); val todos = num.findAll(s).toList(); if (todos.isEmpty()) return dado
    fun vale(m: MatchResult): Double {
        val base = m.groupValues[1].toDouble(); val dec = m.groupValues[2]; val letra = m.groupValues[3].trimStart('.')
        return base + when { dec != "" -> dec.toDouble(); letra == "" -> 0.0; "extra" in letra -> .99; "omake" in letra -> .98; "special" in letra -> .97; letra.length == 1 -> (letra[0] - 'a' + 1).let { if (it < 10) it / 10.0 else 0.0 }; else -> 0.0 }
    }
    if (todos.size > 1) { val limpo = Regex("\\b(?:v|ver|vol|version|volume|season|s)[^a-z]?[0-9]+").replace(s, ""); (Regex("(?<=ch\\.) *${num.pattern}").find(limpo) ?: num.find(limpo))?.let { return vale(it) } }
    return vale(todos[0])
}
