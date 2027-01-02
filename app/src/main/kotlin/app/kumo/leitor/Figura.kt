package app.kumo.leitor

import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/** Traz uma imagem de um endereço qualquer da internet. Só https, só imagem de verdade, e nunca fala com a rede de dentro de casa, nem se o site mandar para lá. */
class Figura(private val ua: () -> String) {
    private class DeCasa : UnknownHostException("endereço de dentro de casa")
    private val nomes = object : Dns { override fun lookup(hostname: String): List<InetAddress> = Dns.SYSTEM.lookup(hostname).onEach { if (!publico(it)) throw DeCasa() } }
    private val rede = OkHttpClient.Builder().dns(nomes).followRedirects(false).followSslRedirects(false).connectTimeout(12, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).callTimeout(40, TimeUnit.SECONDS).build()

    private fun publico(a: InetAddress): Boolean {
        if (a.isLoopbackAddress || a.isAnyLocalAddress || a.isLinkLocalAddress || a.isSiteLocalAddress || a.isMulticastAddress) return false
        val b = a.address.map { it.toInt() and 255 }
        if (b.size == 4) return b[0] != 0 && b[0] < 240 && !(b[0] == 100 && b[1] in 64..127) && !(b[0] == 192 && b[1] == 0 && b[2] == 0)
        fun v4(i: Int) = publico(InetAddress.getByAddress(a.address.copyOfRange(i, i + 4)))
        return when { // dentro de um endereço novo pode vir um antigo
            b[0] and 0xfe == 0xfc -> false
            b[0] == 0x20 && b[1] == 0x02 -> v4(2)
            b[0] == 0 && b[1] == 0x64 && b[2] == 0xff && b[3] == 0x9b || b.take(10).all { it == 0 } -> v4(12)
            else -> true
        }
    }

    /** [de]: de que página a imagem é pedida; vazio, do próprio site dela. */
    fun traz(u: String, de: String = ""): ByteArray {
        var vai = u.toHttpUrlOrNull()
        for (volta in 0..5) {
            val h = vai?.takeIf { it.isHttps } ?: throw Falha(400, "endereço que não serve", "Esse endereço não serve", fim = true)
            try { nomes.lookup(h.host) } catch (e: DeCasa) { throw Falha(400, "endereço de dentro de casa", "Esse endereço não serve", e, true) } // um número de IP não passa pela busca de nomes: confere aqui
            rede.newCall(Request.Builder().url(h).header("User-Agent", if (h.host.endsWith("mangadex.org") || h.host.endsWith("mangadex.network")) UA else ua()) // o MangaDex desvia quem se diz navegador
                .header("Accept", "image/avif,image/webp,image/*,*/*;q=0.8").header("Referer", de.ifEmpty { h.resolve("/").toString() }).build()).execute().use { r ->
                if (!r.isRedirect) {
                    if (!r.isSuccessful) throw Falha(502, "imagem ${r.code}", "O site respondeu com erro ${r.code}")
                    val s = r.body.source(); if (r.body.contentLength() > MAX || s.request(MAX + 1)) throw Falha(413, "imagem grande", "Essa imagem é grande demais")
                    val b = s.buffer.readByteArray(); if (tipoDe(b) == "") throw Falha(415, "não é imagem", "Esse endereço não é de uma imagem"); return b
                }
                vai = r.header("Location")?.let { h.resolve(it) }
            }
        }
        throw Falha(502, "voltas demais", "Esse endereço não serve")
    }
    private companion object { const val MAX = 12 * 1048576L }
}
