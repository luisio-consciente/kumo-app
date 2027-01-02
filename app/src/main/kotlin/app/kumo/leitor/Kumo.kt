package app.kumo.leitor

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import eu.kanade.tachiyomi.network.JavaScriptEngine
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import okhttp3.OkHttpClient
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.api.addSingletonFactory
import java.io.File
import java.security.SecureRandom
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class Kumo : Application() {
    val chave = hexa(ByteArray(24).also { SecureRandom().nextBytes(it) })
    lateinit var acervo: Acervo; private set
    lateinit var motor: Motor; private set
    lateinit var renova: Renova; private set
    lateinit var http: Http; private set
    val casa get() = "http://127.0.0.1:${http.porta}"
    lateinit var olhada: Olhada; private set
    lateinit var rotina: Rotina; private set
    /** Os guardados e a fila já foram lidos do disco. Quem precisa deles espera aqui. */
    val pronto = FutureTask { acervo.acha(); acervo.fila.le(); true }
    val tela = Handler(Looper.getMainLooper())
    /** O Kumo está na tela. Os avisos do sistema e a versão nova esperam ele sair dela. */
    @Volatile var naFrente = false; private set
    /** Pedidos demorados andando e escolha de arquivo aberta: hora ruim para trocar de versão. */
    val ocupados = AtomicInteger(); @Volatile var escolhendo = false
    fun naTela(sim: Boolean) { naFrente = sim; if (sim) { Baixando.cansou = false; Baixando.confere(this) }; renova.espreita() }

    @OptIn(ExperimentalSerializationApi::class)
    override fun onCreate() {
        super.onCreate(); Diario.abre(filesDir)
        val rede = NetworkHelper(this); val net = Rede(this)
        // o que as extensões do Tachiyomi pedem ao app
        Injekt.addSingleton<Application>(this); Injekt.addSingleton<Context>(this); Injekt.addSingleton(rede); Injekt.addSingleton(JavaScriptEngine(this))
        Injekt.addSingletonFactory { Json { ignoreUnknownKeys = true; explicitNulls = false } }; Injekt.addSingletonFactory<ProtoBuf> { ProtoBuf }
        File(cacheDir, "entrada").deleteRecursively()
        motor = Motor(this, rede); acervo = Acervo(this, OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).callTimeout(2, TimeUnit.MINUTES).build(), motor, net, rede::defaultUserAgentProvider); motor.acervo = acervo; renova = Renova(this); olhada = Olhada(this, motor, net, rede::defaultUserAgentProvider)
        rotina = Rotina(this, net); net.mudou = { acervo.fila.redeMudou(); rotina.redeMudou() }; acervo.dispensa = rotina::dispensa; acervo.fila.deuSo = rotina::deu; acervo.fila.naoDeuSo = rotina::naoDeu
        Avisos.canais(this); Prova.ajusta(this); acervo.leBib()
        acervo.fila.mudou = { tela.post { Baixando.confere(this); renova.espreita() } }
        acervo.fila.acabou = { prontos, perdidos -> if (!naFrente) Avisos.baixou(this, prontos, perdidos) }
        http = Http(chave, File(cacheDir, "entrada"), Porta(this)::atende); http.liga(4747)
        Thread({ pronto.run(); try { motor.abre() } finally { acervo.fila.abre() } }, "kumo-abre").start()
        renova.ronda()
    }
}
