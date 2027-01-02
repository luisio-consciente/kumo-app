package app.kumo.leitor

import android.content.ActivityNotFoundException
import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/** Os caminhos que a página do Kumo chama. São os mesmos do servidor.mjs do PC. */
class Porta(private val app: Kumo) {
    private val meu = File(app.filesDir, "meu.json"); private val rPacote = Regex("[\\w.]{5,150}"); private val rFonte = Regex("-?\\d{1,20}"); private val rIcone = Regex("/ext/icone/([\\w.]{5,150})"); private val rRepo = Regex("https://[^\\s\"\\\\]{8,300}\\.(json|pb)")
    private fun js(b: Any) = Resposta(200, "application/json; charset=utf-8", (if (b is ByteArray) b else b.toString().toByteArray()))
    private fun texto(s: Int, t: String) = Resposta(s, "text/plain; charset=utf-8", t.toByteArray())
    private fun peca(n: String): ByteArray? = try { app.assets.open("kumo/$n").use { it.readBytes() } } catch (_: IOException) { null }

    private val casca = """<script>window.chrome=window.chrome||{};{const p=window.kumoPonte,L=[];if(p){p.onmessage=e=>{const d=JSON.parse(e.data);for(const f of L)f({data:d})};window.chrome.webview={postMessage:x=>p.postMessage(JSON.stringify(x)),addEventListener:(t,f)=>{if(t==='message')L.push(f)}}}}</script>"""
    private fun pagina(): ByteArray {
        val b = app.renova.pagina { peca("index.html")!! }; val k = JSONObject().put("v", app.renova.versao).put("nota", app.renova.nota).put("ex", 0).put("cel", 1).put("aparelho", Build.MODEL.take(40))
        try { val d = JSONObject(meu.readText()); d.optJSONArray("calendario")?.let { k.put("calendario", it) }; d.optJSONArray("cob")?.let { k.put("cob", it) } } catch (_: Exception) { }
        return String(b).replace("<!--KUMO-->", "<script>window.KUMO=${k.toString().replace("<", "\\u003c")}</script>$casca").toByteArray()
    }

    fun atende(p: Pedido): Resposta {
        val u = p.caminho; val m = app.motor
        if (p.metodo == "GET" || p.metodo == "HEAD") {
            if (u == "/") return Resposta(200, "text/html; charset=utf-8", pagina())
            if (u == "/catalogo.json" || u == "/capas.json") return peca(u.substring(1))?.let { js(it) } ?: texto(404, "não achei")
            if (u.startsWith("/sons/") && Regex("/sons/[a-z0-9-]+\\.ogg").matches(u)) return peca(u.substring(1))?.let { Resposta(200, "audio/ogg", it) } ?: texto(404, "não achei")
            if (u == "/favicon.ico") return Resposta(204, "image/x-icon")
            if (u == "/quem") return js(JSONObject().put("kumo", 1).put("cel", 1).put("v", app.renova.versao))
        }
        if (u == "/ext/tenho" && p.metodo == "GET") return js(m.tenho())
        app.pronto.get(); if (p.metodo != "POST") return serve(p, u, m)
        app.ocupados.incrementAndGet(); try { return serve(p, u, m) } finally { app.ocupados.decrementAndGet() }
    }
    private fun serve(p: Pedido, u: String, m: Motor): Resposta {
        if (u.startsWith("/ext/")) {
            val o = u.substring(5)
            if (p.metodo == "GET") {
                rIcone.matchEntire(u)?.let { val b = m.icone(it.groupValues[1]); return Resposta(200, tipoDe(b).ifEmpty { "image/png" }, b) }
                return when (o) {
                    "estado" -> js(m.estado()); "lista" -> js(m.lista("nova" in p.busca)); "repos" -> js(m.repos()); "fontes" -> js(m.fontes(app.acervo.linguas(p.busca["l"] ?: "pt-br,en")))
                    "olha" -> { val e = p.busca["p"] ?: ""; if (rPacote.matches(e)) js(app.olhada.olha(e, "nova" in p.busca)) else texto(400, "Essa extensão não existe") }
                    "teste" -> { val f = p.busca["f"] ?: ""; if (rFonte.matches(f)) js(m.testa(f)) else texto(400, "Essa fonte não existe") }
                    "busca" -> { val f = p.busca["f"] ?: ""; val q = (p.busca["q"] ?: "").trim().take(100); if (!rFonte.matches(f)) texto(404, "não achei") else if (q.length < 2) js("[]") else js(app.acervo.lista("ext$f|${q.lowercase()}") { m.busca(f, q) }) }
                    "vitrine" -> { val f = p.busca["f"] ?: ""; val n = (p.busca["p"]?.toIntOrNull() ?: 1).coerceIn(1, 500); val novas = p.busca["o"] == "novas"; if (!rFonte.matches(f)) texto(404, "não achei") else js(app.acervo.lista("extv$f|$novas|$n", "nova" in p.busca) { m.vitrine(f, novas, n) }) }
                    else -> texto(404, "não achei")
                }
            }
            if (p.metodo == "PUT") {
                val d = JSONObject(p.texto.ifBlank { "{}" })
                when (o) {
                    "motor", "desliga" -> return js(m.estado())
                    "muda" -> if (rPacote.matches(d.optString("p")) && d.optString("o") in listOf("install", "update", "uninstall")) { val r = m.muda(d.getString("p"), d.getString("o")); app.acervo.esqueceListas("ext"); app.acervo.esqueceCapas(); return js(r) }
                    "repo" -> if (rRepo.matches(d.optString("u"))) { if (d.optInt("tira") == 1) m.tiraRepo(d.getString("u")) else m.poeRepo(d.getString("u")); return js(m.repos()) }
                }
            }
            return texto(400, "Esse endereço não serve")
        }
        val P = app.acervo.pastas
        if (P.tem) {
            if (p.metodo == "GET" && u == "/pastas") { val a = try { P.agora().dir.path } catch (_: Falha) { "" }; return js(JSONObject().put("aqui", a).put("lugares", JSONArray(P.lugares().map { l -> JSONObject().put("n", l.nome).put("p", l.dir.path).put("livre", Math.round((l.dir.parentFile?.usableSpace ?: 0L) / 1e8) / 10.0) }))) }
            if (p.metodo == "POST") when (u) {
                "/salvar" -> { val num = p.busca["num"] ?: ""; val obra = p.busca["obra"] ?: ""; if (obra != "" && NUM.matches(num)) { val a = P.avulsa(obra, num, p.busca["resto"] ?: "Página", p.arquivo?.readBytes() ?: p.corpo); return js(JSONObject().put("onde", P.mostra(a)).put("pasta", P.mostra(a.parentFile!!)).put("arq", a.name)) } }
                "/destino" -> { P.escolhe(JSONObject(p.texto).optString("p")); return js(app.acervo.guardados()) }
                "/galeria" -> { P.naGaleria(JSONObject(p.texto).optInt("v") == 1, app.acervo.salvos.values); return js(app.acervo.guardados()) }
                "/abrepasta" -> { val d = JSONObject(p.texto.ifBlank { "{}" }); val dir = if (d.txt("obra") != "") P.salvas(d.txt("obra"), d.txt("num")) else if (d.txt("id") != "") app.acervo.pastaDe(d.txt("id")) else P.agora().dir; P.abre(dir); return js("{\"ok\":1}") }
                "/exporta" -> return js(app.acervo.naPasta(JSONObject(p.texto).optString("id")))
            }
        }
        if (p.metodo == "GET" && u == "/registro") return js(JSONObject().put("l", JSONArray(Diario.fim(90))))
        if (p.metodo == "POST" && u == "/fora") { // o formulário de relatos do Kumo, no navegador da pessoa; nenhum outro endereço sai por aqui
            val x = JSONObject(p.texto).optString("u"); val casa = "https://github.com/luisio-consciente/kumo-app/issues"
            if (x != casa && !x.startsWith("$casa/") && !x.startsWith("$casa?")) return texto(400, "Esse endereço não serve")
            try { app.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(x)).addCategory(Intent.CATEGORY_BROWSABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: ActivityNotFoundException) { return texto(502, "Não achei um navegador neste celular") }
            return js("{\"ok\":1}")
        }
        if (p.metodo == "POST" && u == "/salvar") return js(JSONObject().put("onde", salva(p.busca["nome"] ?: "kumo", p.arquivo?.readBytes() ?: p.corpo)))
        if (p.metodo == "POST" && u == "/exporta") return js(exporta(JSONObject(p.texto).optString("id")))
        if (p.metodo == "PUT" && u == "/meu") { val d = JSONObject(p.texto); meu.writeText(JSONObject().put("calendario", d.optJSONArray("calendario") ?: JSONArray()).put("cob", d.optJSONArray("cob") ?: JSONArray()).toString()); return js("{\"ok\":1}") }
        if (p.metodo == "GET" && u == "/meu") return if (meu.exists()) js(meu.readBytes()) else js("{}")
        return app.acervo.atende(p) ?: texto(404, "não achei")
    }

    /** Uma página ou um recorte vai para a pasta Downloads, onde a pessoa procura. */
    private fun salva(nome: String, b: ByteArray): String {
        val n = nome.replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1f]"), " ").trim().take(150).ifEmpty { "kumo" }; val tipo = tipoDe(b).ifEmpty { MimeTypeMap.getSingleton().getMimeTypeFromExtension(n.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream" }
        if (Build.VERSION.SDK_INT >= 29) {
            val r = app.contentResolver; val v = ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, n); put(MediaStore.MediaColumns.MIME_TYPE, tipo); put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS); put(MediaStore.MediaColumns.IS_PENDING, 1) }
            val u = r.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: throw Falha(502, "sem lugar", "Não consegui salvar")
            try { r.openOutputStream(u)!!.use { it.write(b) }; v.clear(); v.put(MediaStore.MediaColumns.IS_PENDING, 0); r.update(u, v, null, null) } catch (e: IOException) { r.delete(u, null, null); throw e }
            return "Downloads"
        }
        val d = File(app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: app.filesDir, n); d.parentFile?.mkdirs(); d.writeBytes(b); return d.path
    }

    /** Os capítulos guardados de uma obra vão para Download/Kumo, onde qualquer outro app acha. Os que já estão lá, iguais, não vão de novo. */
    private fun exporta(id: String): JSONObject {
        val S = app.acervo.salvos.values.filter { it.info.optString("id") == id && it.arq.exists() }; if (S.isEmpty()) throw Falha(404, "nada guardado", "Esta obra não tem capítulo guardado neste celular"); var pasta = ""; var novos = 0
        for (s in S) {
            val nome = s.arq.name; val obra = s.arq.parentFile?.name ?: "Kumo"; val tam = s.arq.length()
            if (Build.VERSION.SDK_INT < 29) { val d = File(app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: app.filesDir, "Kumo/$obra/$nome"); pasta = d.parent ?: ""; if (d.length() != tam) { d.parentFile?.mkdirs(); s.arq.copyTo(d, true); novos++ }; continue }
            pasta = "${Environment.DIRECTORY_DOWNLOADS}/Kumo/$obra"; val r = app.contentResolver; val onde = MediaStore.Downloads.EXTERNAL_CONTENT_URI; var velho: Uri? = null; var igual = false
            r.query(onde, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.SIZE), "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?", arrayOf("$pasta/", nome), null)?.use { c -> if (c.moveToFirst()) { velho = ContentUris.withAppendedId(onde, c.getLong(0)); igual = c.getLong(1) == tam } }
            if (igual) continue
            val v = ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, nome); put(MediaStore.MediaColumns.MIME_TYPE, MimeTypeMap.getSingleton().getMimeTypeFromExtension("cbz") ?: "application/octet-stream"); put(MediaStore.MediaColumns.RELATIVE_PATH, "$pasta/"); put(MediaStore.MediaColumns.IS_PENDING, 1) }
            val u = velho ?: r.insert(onde, v) ?: throw Falha(502, "sem lugar", "Não consegui gravar na pasta Download")
            try { r.openOutputStream(u, "wt")!!.use { o -> s.arq.inputStream().use { it.copyTo(o, 1 shl 16) } }; if (velho == null) r.update(u, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null); novos++ } catch (e: IOException) { if (velho == null) r.delete(u, null, null); throw Falha(502, "exportar: $e", if (cheio(e)) "O celular encheu" else "Não consegui gravar na pasta Download", e) }
        }
        return JSONObject().put("n", S.size).put("novos", novos).put("pasta", pasta)
    }
}
