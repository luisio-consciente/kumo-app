package app.kumo.leitor

import android.webkit.WebView
import org.json.JSONObject
import java.io.File

/** Só na montagem de prova: um arquivo prova.json troca os endereços por servidores de mentira. */
object Prova {
    fun ajusta(app: Kumo) {
        WebView.setWebContentsDebuggingEnabled(true)
        val a = File(app.getExternalFilesDir(null), "prova.json"); if (!a.exists()) return; val d = JSONObject(a.readText())
        d.optString("api").takeIf { it != "" }?.let { app.acervo.api = it }; d.optString("capas").takeIf { it != "" }?.let { app.acervo.capas = it }; d.optString("relato").takeIf { it != "" }?.let { app.acervo.relato = it }
        d.optString("fas").takeIf { it != "" }?.let { app.acervo.fas = it }
        d.optLong("teto").takeIf { it > 0 }?.let { app.acervo.fila.teto = it }
        d.optString("onde").takeIf { it != "" }?.let { app.renova.onde = it }; d.optString("chave").takeIf { it != "" }?.let { app.renova.provaChave = it }
    }
}
