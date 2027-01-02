package app.kumo.leitor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import org.json.JSONObject
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

/** Enquanto há capítulo baixando, um aviso segura o app vivo com a tela apagada. Ele mesmo se encerra: parar o serviço por fora, logo depois de ligar, faz o Android derrubar o app. */
class Baixando : Service() {
    private var vez = 0; private var solto = false
    override fun onCreate() { super.onCreate(); eu = this }
    override fun onBind(i: Intent?): IBinder? = null
    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        val app = application as Kumo; vez = id; pedido = false; solto = false
        try { ServiceCompat.startForeground(this, 1, aviso(app), if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0) } catch (e: Exception) { Diario.anota("aviso: $e"); cansou = true; solto = true; stopSelf(id); return START_NOT_STICKY }
        if (i?.action == "pausa") app.acervo.fila.pausa(true)
        if (app.acervo.fila.corre() == false) { fim(); return START_NOT_STICKY }
        return START_STICKY
    }
    private fun fim() { if (solto) return; solto = true; ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE); stopSelf(vez) }
    override fun onTimeout(id: Int, tipo: Int) { cansou = true; fim() } // o Android dá seis horas por dia; o resto da fila fica para quando a pessoa abrir o Kumo
    override fun onDestroy() { if (eu === this) eu = null; super.onDestroy() }

    companion object {
        private var eu: Baixando? = null; private var pedido = false; private var ultimo = 0L
        /** O Android não deixou ligar o aviso: só insiste quando o Kumo voltar para a tela. */
        var cansou = false
        private fun aviso(app: Kumo): Notification {
            val g = app.acervo.fila.fazendo; val n = app.acervo.fila.quantos(); val pausa = PendingIntent.getService(app, 1, Intent(app, Baixando::class.java).setAction("pausa"), PendingIntent.FLAG_IMMUTABLE)
            return NotificationCompat.Builder(app, "guardar").setSmallIcon(R.drawable.aviso).setColor(0xFFFFD21A.toInt()).setContentTitle(if (g != null) "${g.obra}, cap. ${g.num}" else "Guardando capítulos")
                .setContentText(if (g?.espera == "internet") "Esperando a internet voltar" else if (n > 1) "Faltam $n capítulos" else "Para ler sem internet").setProgress(g?.n ?: 0, g?.feitas ?: 0, g == null || g.n == 0)
                .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(Avisos.abre(app, "downloads")).addAction(0, "Pausar", pausa).build()
        }
        fun confere(app: Kumo) { // só na linha da tela
            val s = eu?.takeIf { !it.solto }; val corre = app.acervo.fila.corre() ?: return
            if (!corre) { if (!pedido) s?.fim(); return } // se o serviço ainda está nascendo, ele mesmo vê que a fila parou
            if (s == null) { if (!pedido && !cansou) { try { app.startForegroundService(Intent(app, Baixando::class.java)); pedido = true } catch (e: Exception) { cansou = true; Diario.anota("aviso: $e") } }; return }
            val a = System.currentTimeMillis(); if (a - ultimo > 700) { ultimo = a; try { Avisos.nm(app).notify(1, aviso(app)) } catch (_: SecurityException) { } }
        }
    }
}

/** Os avisos que ficam até a pessoa ver. Com o Kumo na tela eles não saem: a própria página conta. */
object Avisos {
    fun nm(c: Context) = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    fun canais(c: Context) = nm(c).createNotificationChannels(listOf(NotificationChannel("guardar", "Guardar capítulos", NotificationManager.IMPORTANCE_LOW), NotificationChannel("avisos", "Avisos", NotificationManager.IMPORTANCE_DEFAULT), NotificationChannel("novos", "Capítulo novo", NotificationManager.IMPORTANCE_DEFAULT)))
    /** Um toque que abre o Kumo já no lugar certo. */
    fun abre(c: Context, onde: String, k: String = ""): PendingIntent = PendingIntent.getActivity(c, (onde + k).hashCode(), Intent(c, Tela::class.java).setAction("abre").putExtra("onde", onde).putExtra("k", k).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    fun tira(c: Context, id: Int) = nm(c).cancel(id)
    /** Saiu capítulo do que a pessoa está lendo: cada obra com o nome de quem ela é na biblioteca e de que capítulo até que capítulo. */
    fun saiu(c: Context, L: List<Pair<String, JSONObject>>) {
        if (L.isEmpty()) return; fun um(d: JSONObject) = d.optInt("de").let { de -> val ate = d.optInt("ate"); d.optString("t") + if (de < ate) ", cap. $de a $ate" else ", cap. $ate" }
        val so = L.size == 1 && L[0].second.let { it.optInt("de") == it.optInt("ate") }; val t = L.take(3).joinToString("; ") { um(it.second) } + when (val x = L.size - 3) { in 1..1 -> " e mais 1 obra"; in 2..9999 -> " e mais $x obras"; else -> "" }
        poe(c, 4, if (so) "Saiu capítulo novo" else "Saíram capítulos novos", t, if (L.size == 1) "obra" else "novos", "novos", if (L.size == 1) L[0].first else "")
    }
    fun poe(c: Context, id: Int, titulo: String, texto: String, onde: String, canal: String = "avisos", k: String = "") {
        try { nm(c).notify(id, NotificationCompat.Builder(c, canal).setSmallIcon(R.drawable.aviso).setColor(0xFFFFD21A.toInt()).setContentTitle(titulo).setContentText(texto).setStyle(NotificationCompat.BigTextStyle().bigText(texto)).setAutoCancel(true).setContentIntent(abre(c, onde, k)).build()) } catch (e: SecurityException) { Diario.anota("aviso: $e") }
    }
    fun baixou(c: Context, prontos: List<Pega>, perdidos: Int) {
        val falhou = if (perdidos == 1) "1 capítulo não baixou" else "$perdidos capítulos não baixaram"
        if (prontos.isEmpty()) poe(c, 2, falhou, "Toque para ver", "downloads") else poe(c, 2, if (prontos.size == 1) "Pronto para ler sem internet" else "Prontos para ler sem internet", resumo(prontos) + (if (perdidos > 0) ". $falhou" else ""), "downloads")
    }
    private fun resumo(L: List<Pega>): String {
        val G = L.groupBy { it.obra }; val t = G.entries.take(2).joinToString("; ") { (obra, C) ->
            val n = C.map { it.num.toDouble() }.distinct().sorted(); val seguidos = n.zipWithNext().all { (a, b) -> b - a <= 1.0 }
            "$obra, " + when { n.size == 1 -> "cap. ${enxuto(n[0])}"; seguidos -> "cap. ${enxuto(n.first())} a ${enxuto(n.last())}"; n.size < 5 -> "cap. " + n.dropLast(1).joinToString(", ") { enxuto(it) } + " e " + enxuto(n.last()); else -> "${n.size} capítulos" }
        }
        return t + when (val x = G.size - 2) { in 1..1 -> " e mais 1 obra"; in 2..9999 -> " e mais $x obras"; else -> "" }
    }
}
