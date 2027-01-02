// O formato da lista de extensões é o do Mihon (Apache-2.0).
@file:OptIn(ExperimentalSerializationApi::class)

package app.kumo.leitor

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNames
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoNumber
import java.io.ByteArrayInputStream
import java.util.zip.GZIPInputStream

@Serializable
class Loja(@ProtoNumber(1) val name: String = "", @ProtoNumber(2) val badgeLabel: String = "", @ProtoNumber(3) val signingKey: String = "", @ProtoNumber(101) val extensionList: Exts? = null, @ProtoNumber(102) val extensionListUrl: String? = null) {
    @Serializable class Exts(@ProtoNumber(1) val extensions: List<Ext> = emptyList())
    @Serializable class Ext(@ProtoNumber(1) val name: String = "", @ProtoNumber(2) val packageName: String = "", @ProtoNumber(3) val resources: Onde = Onde(), @ProtoNumber(4) val extensionLib: String = "", @ProtoNumber(5) val versionCode: Long = 0, @ProtoNumber(6) val versionName: String = "", @ProtoNumber(7) val contentWarning: Aviso = Aviso.SAFE, @ProtoNumber(8) val sources: List<Fonte> = emptyList())
    @Serializable class Onde(@ProtoNumber(1) val apkUrl: String = "", @ProtoNumber(2) val iconUrl: String = "")
    @Serializable class Fonte(@ProtoNumber(1) val id: Long = 0, @ProtoNumber(2) val name: String = "", @ProtoNumber(3) val language: String = "", @ProtoNumber(4) val homeUrl: String = "")
    @Serializable enum class Aviso {
        @ProtoNumber(0) @JsonNames("CONTENT_WARNING_UNSPECIFIED") UNSPECIFIED,
        @ProtoNumber(1) @JsonNames("CONTENT_WARNING_SAFE") SAFE,
        @ProtoNumber(2) @JsonNames("CONTENT_WARNING_MIXED") MIXED,
        @ProtoNumber(3) @JsonNames("CONTENT_WARNING_NSFW") NSFW,
    }
}

/** O formato antigo: index.min.json, com repo.json ao lado. */
@Serializable class Antiga(val name: String = "", val pkg: String = "", val apk: String = "", val lang: String = "", val code: Long = 0, val version: String = "", val nsfw: Int = 0, val sources: List<De> = emptyList()) { @Serializable class De(val lang: String = "", val baseUrl: String = "") }
@Serializable class Repo(@SerialName("index_v2") val nova: String? = null, val meta: Meta? = null) { @Serializable class Meta(val name: String = "", val signingKeyFingerprint: String = "") }

/** Uma linha da lista de extensões, venha de que formato vier. */
@Serializable class Item(val p: String, val n: String, val l: String, val v: String, val cod: Long, val a: Int, val apk: String, val icone: String, val chave: String, val site: String = "")
@Serializable class Catalogo(val nome: String, val itens: List<Item>)

private val rSite = Regex("https?://[\\w.-]+[^\\s,#]*")
/** O endereço do site: o da fonte em português ou, sem ela, o da primeira que disser um. */
private fun siteDe(L: List<Pair<String, String>>): String {
    val B = L.mapNotNull { (lingua, u) -> rSite.matchAt(u.trim(), 0)?.let { lingua.lowercase() to it.value } }
    return (B.firstOrNull { it.first == "pt-br" } ?: B.firstOrNull { it.first == "pt" } ?: B.firstOrNull())?.second.orEmpty()
}

/** Busca uma lista no endereço dado; [pega] traz os bytes. */
class LeLoja(private val pega: (String) -> ByteArray) {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; coerceInputValues = true }
    private val proto = ProtoBuf
    private fun solto(u: String): ByteArray { val b = pega(u); return if (b.size > 2 && b[0] == 0x1f.toByte() && b[1] == 0x8b.toByte()) GZIPInputStream(ByteArrayInputStream(b)).use { it.readBytes() } else b }
    private fun primeiro(b: ByteArray) = b.firstOrNull { it > 32 }?.toInt()?.toChar()

    fun abre(u: String, volta: Int = 0): Catalogo {
        val b = solto(u); val c = primeiro(b)
        if (c == '[') return antiga(u.removeSuffix("/index.min.json"), json.decodeFromString(ListSerializer(Antiga.serializer()), String(b)))
        if (c == '{') {
            val r = try { json.decodeFromString(Repo.serializer(), String(b)) } catch (_: IllegalArgumentException) { Repo() }
            if (r.nova != null && volta < 3) return abre(r.nova, volta + 1)
            if (r.meta != null) { val base = u.substringBeforeLast('/'); return antiga(base, json.decodeFromString(ListSerializer(Antiga.serializer()), String(solto("$base/index.min.json"))), r.meta) }
        }
        val l = if (c == '{') json.decodeFromString(Loja.serializer(), String(b)) else proto.decodeFromByteArray(Loja.serializer(), b)
        val e = l.extensionList ?: l.extensionListUrl?.let { x -> val y = solto(x); if (primeiro(y) == '{') json.decodeFromString(Loja.Exts.serializer(), String(y)) else proto.decodeFromByteArray(Loja.Exts.serializer(), y) } ?: Loja.Exts()
        if (l.signingKey.isBlank()) throw Falha(502, "lista sem assinatura", "Essa lista não diz quem assina as extensões")
        return Catalogo(l.name, e.extensions.map { x -> Item(x.packageName, x.name.removePrefix("Tachiyomi: "), x.sources.map { it.language }.toSet().let { s -> if (s.size == 1) s.first() else "all" }, x.versionName, x.versionCode, if (x.contentWarning >= Loja.Aviso.MIXED) 1 else 0, x.resources.apkUrl, x.resources.iconUrl, l.signingKey.lowercase(), siteDe(x.sources.map { it.language to it.homeUrl })) })
    }
    private fun antiga(base: String, L: List<Antiga>, m: Repo.Meta? = null): Catalogo {
        val meta = m ?: json.decodeFromString(Repo.serializer(), String(solto("$base/repo.json"))).meta ?: throw Falha(502, "lista sem dono", "Essa lista não diz quem assina as extensões")
        return Catalogo(meta.name, L.map { Item(it.pkg, it.name.removePrefix("Tachiyomi: "), it.lang, it.version, it.code, it.nsfw, "$base/apk/${it.apk}", "$base/icon/${it.pkg}.png", meta.signingKeyFingerprint.lowercase(), siteDe(it.sources.map { s -> s.lang to s.baseUrl })) })
    }
}
