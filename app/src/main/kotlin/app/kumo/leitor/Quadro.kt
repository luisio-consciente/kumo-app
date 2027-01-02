package app.kumo.leitor

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.graphics.BitmapFactory
import android.util.Base64
import android.widget.RemoteViews
import org.json.JSONObject
import java.io.File

/** O quadrinho da tela inicial: a capa do que a pessoa está lendo. Um toque abre na página em que ela parou. */
class Quadro : AppWidgetProvider() {
    override fun onUpdate(c: Context, m: AppWidgetManager, ids: IntArray) { m.updateAppWidget(ids, vista(c)); conta(c) }
    override fun onDeleted(c: Context, ids: IntArray) = conta(c)
    /** Quem está com as Configurações abertas vê na hora que o quadrinho entrou ou saiu. */
    private fun conta(c: Context) { (c.applicationContext as Kumo).let { a -> a.tela.postDelayed({ a.rotina.avisa() }, 300) } }

    companion object {
        private fun texto(c: Context) = File(c.filesDir, "lendo.json"); private fun capa(c: Context) = File(c.filesDir, "lendo.jpg")
        private fun gerente(c: Context): AppWidgetManager? = try { AppWidgetManager.getInstance(c) } catch (_: Exception) { null }
        private fun eu(c: Context) = ComponentName(c, Quadro::class.java)
        private fun ids(c: Context): IntArray = try { gerente(c)?.getAppWidgetIds(eu(c)) } catch (_: Exception) { null } ?: IntArray(0)
        fun quantos(c: Context) = ids(c).size
        fun pode(c: Context) = try { gerente(c)?.isRequestPinAppWidgetSupported == true } catch (_: Exception) { false }
        /** O Android mostra a janela dele para a pessoa pôr o quadrinho na tela inicial. */
        fun poeNaTela(c: Context) = try { pode(c) && gerente(c)!!.requestPinAppWidget(eu(c), null, null) } catch (e: Exception) { Diario.anota("quadro: $e"); false }

        fun vista(c: Context): RemoteViews {
            val d = try { JSONObject(texto(c).readText()) } catch (_: Exception) { JSONObject() }; val v = RemoteViews(c.packageName, R.layout.quadro); val b = try { BitmapFactory.decodeFile(capa(c).path) } catch (_: Exception) { null }
            v.setTextViewText(R.id.quadro_t, d.txt("t").ifEmpty { "Kumo" }); v.setTextViewText(R.id.quadro_s, d.txt("s").ifEmpty { "O que você estiver lendo aparece aqui" })
            if (b != null) v.setImageViewBitmap(R.id.quadro_capa, b) else v.setImageViewResource(R.id.quadro_capa, R.drawable.quadro_vazio)
            v.setContentDescription(android.R.id.background, if (d.txt("t") == "") "Abrir o Kumo" else "Continuar lendo ${d.txt("t")}, ${d.txt("s")}")
            v.setOnClickPendingIntent(android.R.id.background, Avisos.abre(c, "continuar")); return v
        }
        fun guarda(c: Context, m: JSONObject) {
            try {
                val b = m.txt("img").substringAfter("base64,", "").let { if (it == "") null else Base64.decode(it, Base64.DEFAULT) }
                if (b != null && b.size < 400_000 && tipoDe(b) == "image/jpeg") capa(c).writeBytes(b) else capa(c).delete()
                texto(c).writeText(JSONObject().put("t", m.txt("n").take(120)).put("s", m.txt("s").take(80)).toString())
                val q = ids(c); if (q.isNotEmpty()) gerente(c)?.updateAppWidget(q, vista(c))
            } catch (e: Exception) { Diario.anota("quadro: $e") }
        }
    }
}
