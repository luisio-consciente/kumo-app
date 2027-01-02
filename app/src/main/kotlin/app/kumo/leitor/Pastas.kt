package app.kumo.leitor

import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** Um nome que serve de pasta ou de arquivo em qualquer aparelho. */
fun limpo(s: String) = s.replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1f]"), " ").replace(Regex("\\s+"), " ").trim().take(80).trim('.', ' ').ifEmpty { "Sem nome" }

/**
 * Onde ficam os capítulos que a pessoa pede: uma pasta por mangá e uma por capítulo, com as páginas em imagem, num lugar que os outros apps também abrem.
 * Do Android 11 em diante um app escreve em Download e em Documents sem pedir permissão nenhuma. Antes dele, tudo continua dentro do Kumo.
 */
class Pastas(private val ctx: Context) {
    val tem = Build.VERSION.SDK_INT >= 30
    class Lugar(val nome: String, val dir: File)
    private val ajuste = File(ctx.filesDir, "pasta.json"); private val lista = File(ctx.filesDir, "guardados.json")
    private var escolhida = ""; @Volatile var galeria = false; private set
    /** Os capítulos de um cartão que não está no celular agora: continuam na lista, para quando ele voltar. */
    private val fora = LinkedHashMap<String, JSONObject>()

    init { try { if (ajuste.exists()) JSONObject(ajuste.readText()).let { escolhida = it.txt("raiz"); galeria = it.optInt("galeria") == 1 } } catch (e: Exception) { Diario.anota("pasta: $e") } }
    private fun escreve(a: File, t: String) { val p = File(a.path + ".parte"); p.outputStream().use { it.write(t.toByteArray()); it.fd.sync() }; if (!p.renameTo(a)) throw IOException("não troquei o arquivo") }
    private fun anota() = escreve(ajuste, JSONObject().put("raiz", escolhida).put("galeria", if (galeria) 1 else 0).toString())

    /* ---------- o lugar ---------- */
    fun lugares(): List<Lugar> {
        if (!tem || Build.VERSION.SDK_INT < 30) return emptyList(); val L = ArrayList<Lugar>(); val nomes = MediaStore.getExternalVolumeNames(ctx)
        for (v in (ctx.getSystemService(Context.STORAGE_SERVICE) as StorageManager).storageVolumes.sortedBy { !it.isPrimary }) {
            val d = v.directory ?: continue; if (v.state != Environment.MEDIA_MOUNTED || v.mediaStoreVolumeName !in nomes) continue; val onde = if (v.isPrimary) "" else (v.getDescription(ctx) ?: "Cartão de memória") + "/"
            L.add(Lugar("${onde}Downloads/Kumo", File(d, "${Environment.DIRECTORY_DOWNLOADS}/Kumo"))); L.add(Lugar("${onde}Documentos/Kumo", File(d, "${Environment.DIRECTORY_DOCUMENTS}/Kumo")))
        }
        return L
    }
    /** O lugar escolhido; se ele é de um cartão que saiu, o de fábrica. */
    fun agora(): Lugar = lugares().let { L -> L.firstOrNull { it.dir.path == escolhida } ?: L.firstOrNull() ?: throw Falha(507, "sem lugar", "Não achei a memória do celular", fim = true) }
    fun escolhe(p: String) { val l = lugares().firstOrNull { it.dir.path == p } ?: throw Falha(404, "lugar", "Esse lugar não está no celular agora"); if (!l.dir.isDirectory && !l.dir.mkdirs()) throw Falha(502, "lugar", "O Android não deixou criar a pasta ali"); escolhida = p; anota() }
    private fun montado(d: File) = lugares().any { d.path.startsWith(it.dir.path + "/") }
    fun mostra(a: File): String { val l = lugares().firstOrNull { a.path.startsWith(it.dir.path) } ?: return a.path; return l.nome + a.path.removePrefix(l.dir.path) }

    /* ---------- a lista do que está nas pastas; dentro delas só há imagem ---------- */
    private var montando: JSONObject? = null
    fun le(): Map<String, Salvo> {
        val r = LinkedHashMap<String, Salvo>(); if (!tem || !lista.exists()) return r
        val d = try { JSONObject(lista.readText()) } catch (e: Exception) { Diario.anota("lista das pastas: $e"); return r }
        val c = d.optJSONObject("caps") ?: JSONObject()
        for (k in c.keys()) { val o = c.optJSONObject(k) ?: continue; val dir = File(o.txt("dir")); if (!montado(dir)) { fora[k] = o; continue }; if (!dir.isDirectory) { if (lugares().none { dir.path.startsWith(it.dir.path) && it.dir.parentFile?.isDirectory == true }) fora[k] = o; continue } // a pessoa apagou a pasta, ou a memória ainda não respondeu
            val P = o.optJSONArray("pg") ?: continue; val T = o.optJSONArray("tam") ?: continue; r[k] = Salvo(dir, o.optJSONObject("info") ?: continue, List(P.length()) { P.getString(it) }, List(T.length()) { T.getLong(it) }) }
        d.optJSONObject("montando")?.let { m -> val cap = m.txt("cap"); if (cap !in r && cap !in fora) { val dir = File(m.txt("dir")); dir.listFiles()?.forEach { if (it.name.startsWith(m.txt("base"))) it.delete() }; some(dir) } } // o Android fechou o Kumo no meio: a fila refaz
        return r
    }
    fun registra(S: Map<String, Salvo>) {
        val c = JSONObject(); for ((k, o) in fora) if (k !in S) c.put(k, o)
        for ((k, s) in S) if (s.solto) c.put(k, JSONObject().put("dir", s.arq.path).put("info", s.info).put("pg", JSONArray(s.pg)).put("tam", JSONArray(s.tam)))
        escreve(lista, JSONObject().put("caps", c).put("montando", montando ?: JSONObject.NULL).toString())
    }
    fun sumiu(s: Salvo) = montado(s.arq) && !s.arq.exists()
    /** A pasta vazia sai, e a do mangá também; o aviso à galeria não conta como coisa da pessoa. */
    private fun some(d: File) { val m = File(d, NAO); if (d.list()?.all { it == NAO } == true) { m.delete(); d.delete(); d.parentFile?.delete() } }
    /** Só sai o que o Kumo pôs e continua igual: a imagem que a pessoa editou fica. */
    fun apaga(s: Salvo) { for ((n, t) in s.pg.zip(s.tam.orEmpty())) File(s.arq, n).let { if (it.length() == t) it.delete() }; some(s.arq) }

    /* ---------- gravar ---------- */
    private val tres = { n: String -> n.substringBefore('.').padStart(3, '0') + (if ('.' in n) "." + n.substringAfter('.') else "") }
    private fun igual(a: File, b: ByteArray) = a.length() == b.size.toLong() && try { a.readBytes().contentEquals(b) } catch (_: IOException) { false }
    private fun poe(a: File, b: ByteArray) { if (igual(a, b)) return; FileOutputStream(a).use { it.write(b) }; if (a.length() != b.size.toLong()) throw IOException("a página não ficou inteira") }
    private fun ext(b: ByteArray) = mapOf("image/png" to "png", "image/gif" to "gif", "image/webp" to "webp", "image/avif" to "avif")[tipoDe(b)] ?: "jpg"
    private fun avisaGaleria(L: List<File>) { if (L.isNotEmpty()) MediaScannerConnection.scanFile(ctx, L.map { it.path }.toTypedArray(), null, null) }

    fun grava(info: JSONObject, total: Int, S: Map<String, Salvo>, registra: (Salvo?) -> Unit, pega: (Int) -> ByteArray): Salvo {
        val cap = info.getString("cap"); val id = info.getString("id"); val num = info.getString("num"); val nome = limpo(info.getString("obra")); val velho = S[cap]?.takeIf { it.solto }; val base = "$nome - Cap $num - Pag "
        val outra = S.values.any { it.solto && it.arq.parentFile?.name == nome && it.info.optString("id") != id }; val obra = velho?.arq?.parentFile ?: File(agora().dir, if (outra) "$nome (${id.take(4)})" else nome)
        val doutro = S.filterKeys { it != cap }.values.filter { it.solto }.map { it.arq.path }.toSet(); var erro: IOException? = null
        for (k in 1..9) {
            val dir = if (velho != null && k == 1) velho.arq else File(obra, "Capítulo " + tres(num) + (if (info.optInt("meu") == 1) " (meu)" else if (info.optString("l") != "") " (${limpo(java.util.Locale.forLanguageTag(info.optString("l").substringBefore('-')).getDisplayLanguage(java.util.Locale.forLanguageTag("pt-BR")))})" else "") + (if (k > 1) " ($k)" else "")); if (dir.path in doutro || dir != velho?.arq && dir.list()?.any { it.startsWith(base) } == true) continue // outra tradução do mesmo capítulo, ou páginas que a pessoa editou e ficaram ali
            val pg = ArrayList<String>(); val tam = ArrayList<Long>(); montando = JSONObject().put("cap", cap).put("dir", dir.path).put("base", base); registra(null); var certo = false
            try {
                fun tenta(f: () -> Unit): Boolean = try { f(); true } catch (e: IOException) { if (cheio(e) || dir.usableSpace in 1L until 5_000_000L) throw Falha(507, "ENOSPC", "O celular encheu", e, fim = true); erro = e; false }
                if (!tenta { if (!dir.isDirectory && !dir.mkdirs()) throw IOException("não criei ${dir.name}") }) continue
                if (!galeria) esconde(dir)
                var foi = true
                for (i in 0 until total) { val b = emJpg(pega(i)); val n = base + (i + 1).toString().padStart(3, '0') + "." + ext(b); if (!tenta { poe(File(dir, n), b) }) { foi = false; break }; pg.add(n); tam.add(b.size.toLong()) }
                if (!foi) continue // ali já há arquivo de outra instalação do Kumo, que este não pode trocar: vai para uma pasta ao lado
                certo = true
            } finally { if (!certo) { for (n in pg) if (velho == null || n !in velho.pg) File(dir, n).delete(); montando = null; some(dir); registra(null) } }
            if (velho != null) for (n in velho.pg) if (n !in pg) File(velho.arq, n).delete() // a folha de aviso deu lugar à página
            montando = null; val s = Salvo(dir, info.put("quando", System.currentTimeMillis()), pg, tam); registra(s); if (galeria) avisaGaleria(pg.map { File(dir, it) }); return s
        }
        throw erro ?: IOException("sem pasta para o capítulo")
    }

    fun salvas(obra: String, num: String) = File(agora().dir, "${limpo(obra)}/Capítulo ${limpo(tres(num))} - Salvas")
    /** Uma página ou um quadro que a pessoa salvou à parte: fica ao lado do capítulo, sempre à vista da galeria, e não sai junto com ele. */
    fun avulsa(obra: String, num: String, resto: String, b0: ByteArray): File {
        val b = emJpg(b0); val nome = limpo(obra); val dir = salvas(obra, num); if (!dir.isDirectory && !dir.mkdirs()) throw Falha(502, "pasta", "O Android não deixou criar a pasta"); var erro: IOException? = null
        for (k in 1..99) {
            val a = File(dir, "$nome - Cap $num - ${limpo(resto)}${if (k > 1) " ($k)" else ""}.${ext(b)}")
            if (a.exists()) { if (igual(a, b)) return a; continue }
            try { poe(a, b); avisaGaleria(listOf(a)); return a } catch (e: IOException) { if (cheio(e)) throw Falha(507, "ENOSPC", "O celular encheu", e, fim = true); erro = e }
        }
        throw Falha(502, "salvar: $erro", "Não consegui salvar", erro)
    }

    private fun esconde(d: File) { try { File(d, NAO).let { if (!it.exists()) it.createNewFile() } } catch (e: IOException) { Diario.anota("galeria: $e") } }
    fun naGaleria(sim: Boolean, S: Collection<Salvo>) {
        galeria = sim; anota(); val L = S.filter { it.solto }
        for (s in L) if (sim) File(s.arq, NAO).delete() else esconde(s.arq)
        avisaGaleria(L.flatMap { s -> s.pg.map { File(s.arq, it) } })
    }

    /** O app de arquivos do celular, aberto na pasta. */
    fun abre(d: File) {
        val l = lugares().firstOrNull { d.path.startsWith(it.dir.path) } ?: throw Falha(404, "pasta", "Essa pasta saiu do lugar"); if (!d.isDirectory && !(d == l.dir && d.mkdirs())) throw Falha(404, "pasta", "Essa pasta saiu do lugar")
        val m = Regex("/storage/(?:emulated/\\d+|([^/]+))/(.+)").matchEntire(d.path); val doc = m?.let { "${it.groupValues[1].ifEmpty { "primary" }}:${it.groupValues[2]}" }
        val L = ArrayList<Intent>(); if (doc != null) L.add(Intent(Intent.ACTION_VIEW).setDataAndType(DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", doc), DocumentsContract.Document.MIME_TYPE_DIR).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)); L.add(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))
        for (i in L) try { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return } catch (e: ActivityNotFoundException) { Diario.anota("abrir pasta: $e") } catch (e: SecurityException) { Diario.anota("abrir pasta: $e") }
        throw Falha(502, "sem app de arquivos", "Abra o app de arquivos do celular e procure ${mostra(d)}")
    }

    companion object {
        private const val NAO = ".nomedia" // com ele na pasta, a galeria não mostra as páginas do capítulo
        /** WebP e AVIF não abrem em vários programas de vídeo: viram JPG. Se não der, a página fica como veio. */
        fun emJpg(b: ByteArray): ByteArray {
            val t = tipoDe(b); if (t != "image/webp" && t != "image/avif") return b
            return try {
                val m = BitmapFactory.decodeByteArray(b, 0, b.size) ?: return b; val f = if (!m.hasAlpha()) m else Bitmap.createBitmap(m.width, m.height, Bitmap.Config.ARGB_8888).also { val c = Canvas(it); c.drawColor(Color.WHITE); c.drawBitmap(m, 0f, 0f, null); m.recycle() }
                val o = ByteArrayOutputStream(b.size * 2); val foi = f.compress(Bitmap.CompressFormat.JPEG, 95, o); f.recycle(); if (foi && o.size() > 0) o.toByteArray() else b
            } catch (e: Throwable) { Diario.anota("jpg: $e"); b }
        }
    }
}

/** Um capítulo guardado: um CBZ dentro do Kumo ou, com [tam], uma pasta de imagens. */
class Salvo(val arq: File, val info: JSONObject, val pg: List<String>, val tam: List<Long>? = null) { val solto get() = tam != null; fun bytes() = tam?.sum() ?: arq.length() }
