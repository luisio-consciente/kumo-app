package app.kumo.leitor

import org.json.JSONObject

/** Lê JSON sem refazer os valores: o texto de cada pedaço continua idêntico ao que a página escreveu, e os aparelhos comparam igual. */
class Cru(private val s: String) {
    private var i = 0
    private fun erro(): Nothing = throw IllegalArgumentException("JSON estragado perto de $i")
    private fun espaco() { while (i < s.length && s[i] <= ' ') i++ }
    private fun ve(): Char { espaco(); if (i >= s.length) erro(); return s[i] }
    private fun come(c: Char) { if (ve() != c) erro(); i++ }
    private fun pulaTexto() { i++; while (true) { if (i >= s.length) erro(); val c = s[i++]; if (c == '\\') i++ else if (c == '"') return } }
    fun texto(): String {
        if (ve() != '"') erro(); val j = i; pulaTexto(); val t = s.substring(j + 1, i - 1); if ('\\' !in t) return t
        val b = StringBuilder(t.length); var k = 0
        while (k < t.length) { val c = t[k++]; if (c != '\\') { b.append(c); continue }; when (val e = t[k++]) { 'n' -> b.append('\n'); 't' -> b.append('\t'); 'r' -> b.append('\r'); 'b' -> b.append('\b'); 'f' -> b.append('\u000c'); 'u' -> { b.append(t.substring(k, k + 4).toInt(16).toChar()); k += 4 }; else -> b.append(e) } }
        return b.toString()
    }
    private fun pula() {
        when (ve()) {
            '"' -> pulaTexto()
            '{', '[' -> { var n = 0; while (true) { if (i >= s.length) erro(); val c = s[i]; if (c == '"') { pulaTexto(); continue }; i++; if (c == '{' || c == '[') n++ else if (c == '}' || c == ']') { n--; if (n == 0) return } } }
            else -> while (i < s.length && s[i] !in ",]} \n\r\t") i++
        }
    }
    fun cru(): String { espaco(); val j = i; pula(); if (i == j) erro(); return s.substring(j, i) }
    fun objeto(f: (String) -> Unit) { come('{'); if (ve() == '}') { i++; return }; while (true) { val k = texto(); come(':'); f(k); if (ve() == ',') { i++; continue }; come('}'); return } }
    fun lista(f: (Int) -> Unit) { come('['); if (ve() == ']') { i++; return }; var n = 0; while (true) { f(n++); if (ve() == ',') { i++; continue }; come(']'); return } }
}

/** Um pedaço do progresso: a hora da última mudança e o valor, como texto JSON. */
class Pedaco(val hora: Long, val valor: String) {
    fun perde(b: Pedaco) = b.hora > hora || b.hora == hora && b.valor > valor
    override fun toString() = "[$hora,$valor]"
}

fun aspas(s: String): String = JSONObject.quote(s)

/** {"chave":[hora,valor], …} */
fun pedacos(c: Cru): LinkedHashMap<String, Pedaco> {
    val m = LinkedHashMap<String, Pedaco>()
    c.objeto { k -> var h = 0L; var v = "null"; var n = 0; c.lista { j -> val x = c.cru(); if (j == 0) h = x.toDoubleOrNull()?.toLong() ?: 0L else if (j == 1) v = x; n++ }; if (n == 2) m[k] = Pedaco(h, v) }
    return m
}
fun Map<String, Pedaco>.emTexto(): String { val b = StringBuilder("{"); for ((k, v) in this) { if (b.length > 1) b.append(','); b.append(aspas(k)).append(':').append(v) }; return b.append('}').toString() }
