package app.kumo.leitor

import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Um diário curto, só para achar defeito. Fica no aparelho. */
object Diario {
    private var arq: File? = null
    fun abre(pasta: File) { arq = File(pasta, "diario.txt") }
    /** O fim do diário, para a pessoa mandar junto com um relato. */
    @Synchronized fun fim(n: Int): List<String> = try { arq?.takeIf { it.exists() }?.readLines()?.filter { it.isNotBlank() }?.takeLast(n).orEmpty() } catch (_: Exception) { emptyList() }
    @Synchronized fun anota(t: String) {
        Log.i("Kumo", t)
        val a = arq ?: return
        try { if (a.length() > 200_000) a.delete(); a.appendText(SimpleDateFormat("dd/MM HH:mm:ss ", Locale.ROOT).format(Date()) + t + "\n") } catch (_: Exception) { }
    }
}
