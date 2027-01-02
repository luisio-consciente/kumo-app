package app.kumo.leitor

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities

/** Se há internet agora, e um jeito de esperar ela voltar sem ficar perguntando. */
class Rede(ctx: Context) {
    private val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val sino = Object()
    @Volatile var mudou: () -> Unit = {} // antes do registro: o Android já avisa, noutra linha de execução, enquanto esta classe ainda se monta
    init {
        try {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(n: Network) = toca()
                override fun onCapabilitiesChanged(n: Network, c: NetworkCapabilities) = toca()
                override fun onLost(n: Network) = toca()
            })
        } catch (e: Exception) { Diario.anota("rede: $e") }
    }
    fun toca() { synchronized(sino) { sino.notifyAll() }; mudou() }
    fun espera(ms: Long) = synchronized(sino) { sino.wait(ms) }
    /** Wi-Fi ou cabo, sem cobrança por uso. O roteador de outro celular conta como internet paga. */
    fun wifi(): Boolean {
        val c = try { cm.activeNetwork?.let { cm.getNetworkCapabilities(it) } } catch (_: Exception) { return false } ?: return false
        return c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) && (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
    }
    /** 0: sem internet; 1: ligado, mas o Android ainda não confirmou que ela funciona; 2: com internet. */
    fun estado(): Int {
        val c = try { cm.activeNetwork?.let { cm.getNetworkCapabilities(it) } } catch (_: Exception) { return 2 }
        return when { c == null || !c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) -> 0; c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) -> 2; else -> 1 }
    }
}
