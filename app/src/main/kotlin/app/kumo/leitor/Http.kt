package app.kumo.leitor

import eu.kanade.tachiyomi.network.HttpException
import kotlinx.coroutines.TimeoutCancellationException
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Um pedido da página. Corpo grande vai para um arquivo temporário, e não para a memória. */
class Pedido(val metodo: String, val caminho: String, val busca: Map<String, String>, val cab: Map<String, String>, val corpo: ByteArray, val arquivo: File?) {
    val texto get() = String(corpo, Charsets.UTF_8)
}

class Resposta(val status: Int, val tipo: String, val corpo: ByteArray = ByteArray(0), val arquivo: File? = null, val cab: Map<String, String> = emptyMap(), val fluxo: ((OutputStream) -> Unit)? = null, val depois: (() -> Unit)? = null)

/** [diz] é o que a pessoa lê. Com [fim], pedir de novo não adianta. */
class Falha(val status: Int, m: String, val diz: String? = null, causa: Throwable? = null, val fim: Boolean = false) : Exception(m, causa)

/* ---------- o erro em palavras simples ---------- */
private fun cadeia(e: Throwable) = generateSequence(e) { it.cause }.take(6)
private fun inteira(e: Throwable) = cadeia(e).joinToString(" ") { "${it.javaClass.simpleName} ${it.message}" }
fun temRobo(e: Throwable) = Regex("cloudflare|captcha|turnstile|challenge", RegexOption.IGNORE_CASE).containsMatchIn(inteira(e))
fun cheio(e: Throwable) = inteira(e).let { "ENOSPC" in it || "No space left" in it }
/** Nem chegou a haver resposta: pode ser a internet da pessoa, e não a fonte. */
fun semResposta(e: Throwable) = cadeia(e).any { it is IOException || it is TimeoutCancellationException } && !temRobo(e) && !cheio(e)
fun claro(e: Throwable): String {
    if (e is Falha) return e.diz ?: "O MangaDex não respondeu"
    val m = inteira(e)
    return when {
        cheio(e) -> "O celular encheu"
        temRobo(e) -> "Este site pede verificação contra robô e não abre aqui"
        "Timeout" in m || "InterruptedIO" in m -> "A fonte demorou demais"
        "UnknownHost" in m || "ConnectException" in m || "SSL" in m -> "Sem resposta da fonte. Confira a internet"
        else -> cadeia(e).filterIsInstance<HttpException>().firstOrNull()?.let { "O site respondeu com erro ${it.code}" } ?: "A fonte não respondeu"
    }
}

/** O servidor de dentro do app: atende só neste aparelho, e só a página do Kumo, que tem a chave sorteada a cada vez que ele abre. */
class Http(private val chave: String, private val pastaTemp: File, private val atende: (Pedido) -> Resposta) {
    var porta = 0; private set
    private lateinit var porto: ServerSocket
    private val gente = Executors.newCachedThreadPool { Thread(it, "kumo-http").apply { isDaemon = true } }
    private val vez = AtomicInteger()

    fun liga(preferida: Int) {
        val casa = InetAddress.getByName("127.0.0.1")
        porto = ServerSocket()
        porto.reuseAddress = true
        try { porto.bind(InetSocketAddress(casa, preferida), 64) } catch (_: BindException) { porto = ServerSocket(0, 64, casa) }
        porta = porto.localPort
        gente.execute {
            while (!porto.isClosed) try { val c = porto.accept(); gente.execute { conversa(c) } } catch (_: IOException) { if (porto.isClosed) break }
        }
    }

    private fun linha(e: InputStream): String? {
        val b = ByteArrayOutputStream(120)
        while (true) {
            val c = e.read()
            if (c < 0) return if (b.size() == 0) null else b.toString("ISO-8859-1")
            if (c == '\n'.code) return b.toString("ISO-8859-1").trimEnd('\r')
            b.write(c); if (b.size() > 16384) throw IOException("linha grande demais")
        }
    }

    private fun conversa(c: Socket) {
        c.use {
            c.tcpNoDelay = true; c.soTimeout = 65000
            val entra = BufferedInputStream(c.getInputStream(), 1 shl 16); val sai = BufferedOutputStream(c.getOutputStream(), 1 shl 16)
            try {
                while (true) {
                    val l = linha(entra)?.split(' ') ?: return; if (l.size < 3) return
                    val cab = HashMap<String, String>()
                    while (true) { val h = linha(entra) ?: return; if (h.isEmpty()) break; val i = h.indexOf(':'); if (i > 0) cab[h.substring(0, i).trim().lowercase()] = h.substring(i + 1).trim(); if (cab.size > 80) return }
                    val tam = cab["content-length"]?.toLongOrNull() ?: 0L; if (tam < 0 || tam > 1_500_000_000L) return
                    var arq: File? = null; var corpo = ByteArray(0)
                    if (tam > 6_000_000L) { // arquivo que a pessoa trouxe
                        pastaTemp.mkdirs(); arq = File(pastaTemp, "corpo-${vez.incrementAndGet()}.tmp")
                        arq.outputStream().use { o -> val b = ByteArray(1 shl 16); var falta = tam; while (falta > 0) { val n = entra.read(b, 0, minOf(falta, b.size.toLong()).toInt()); if (n < 0) throw EOFException(); o.write(b, 0, n); falta -= n } }
                    } else if (tam > 0) { corpo = ByteArray(tam.toInt()); var o = 0; while (o < corpo.size) { val n = entra.read(corpo, o, corpo.size - o); if (n < 0) throw EOFException(); o += n } }
                    val u = l[1]; val q = u.indexOf('?')
                    val busca = HashMap<String, String>(); if (q >= 0) for (p in u.substring(q + 1).split('&')) { val i = p.indexOf('='); if (p.isNotEmpty()) busca[dec(if (i < 0) p else p.substring(0, i))] = if (i < 0) "" else dec(p.substring(i + 1)) }
                    val p = Pedido(l[0], if (q >= 0) u.substring(0, q) else u, busca, cab, corpo, arq)
                    val r = if (!meu(p)) Resposta(403, "text/plain", "recusado".toByteArray()) else try { atende(p) } catch (e: Falha) { Resposta(e.status, "text/plain; charset=utf-8", (e.diz ?: "o MangaDex não respondeu").toByteArray()) } catch (e: Throwable) { Diario.anota("pedido ${p.caminho}: $e"); Resposta(502, "text/plain; charset=utf-8", "o MangaDex não respondeu".toByteArray()) }
                    arq?.delete()
                    if (!manda(sai, p, r)) return
                    if (cab["connection"].equals("close", true)) return
                }
            } catch (_: IOException) { }
        }
    }

    private fun meu(p: Pedido): Boolean { // outro app do celular não tem a chave; outro site aberto no app não consegue usar
        val vem = p.cab["sec-fetch-site"]; val casa = p.cab["host"] ?: ""
        if (casa != "127.0.0.1:$porta" && casa != "localhost:$porta") return false
        if (vem != null && vem != "same-origin" && !(vem == "none" && p.metodo == "GET")) return false
        return (p.cab["cookie"] ?: "").split(';').any { it.trim() == "kumo=$chave" }
    }

    private fun manda(sai: OutputStream, p: Pedido, r: Resposta): Boolean {
        val arq = r.arquivo; val total = arq?.length() ?: r.corpo.size.toLong(); var de = 0L; var ate = total - 1; var st = r.status
        val faixa = if (st == 200 && r.fluxo == null) Regex("bytes=(\\d+)-(\\d*)").matchEntire(p.cab["range"] ?: "") else null
        if (faixa != null) { de = faixa.groupValues[1].toLong(); ate = faixa.groupValues[2].toLongOrNull()?.coerceAtMost(total - 1) ?: (total - 1); if (de in 0..ate) st = 206 else { de = 0; ate = total - 1 } }
        val t = StringBuilder("HTTP/1.1 $st ${if (st < 400) "OK" else "Erro"}\r\nContent-Type: ${r.tipo}\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\n")
        for ((k, v) in r.cab) t.append("$k: $v\r\n")
        if (r.fluxo != null) t.append("Connection: close\r\n\r\n") else { if (st == 206) t.append("Content-Range: bytes $de-$ate/$total\r\n"); t.append("Accept-Ranges: bytes\r\nContent-Length: ${ate - de + 1}\r\n\r\n") }
        sai.write(t.toString().toByteArray())
        if (r.fluxo != null) { sai.flush(); r.fluxo.invoke(sai); return false }
        if (p.metodo != "HEAD") {
            if (arq != null) arq.inputStream().use { e -> var pula = de; while (pula > 0) { val n = e.skip(pula); if (n <= 0) break; pula -= n }; val b = ByteArray(1 shl 16); var falta = ate - de + 1; while (falta > 0) { val n = e.read(b, 0, minOf(falta, b.size.toLong()).toInt()); if (n < 0) break; sai.write(b, 0, n); falta -= n } }
            else sai.write(r.corpo, de.toInt(), (ate - de + 1).toInt())
        }
        sai.flush(); r.depois?.invoke(); return true
    }
}

fun dec(s: String): String = try { URLDecoder.decode(s, "UTF-8") } catch (_: IllegalArgumentException) { s }
