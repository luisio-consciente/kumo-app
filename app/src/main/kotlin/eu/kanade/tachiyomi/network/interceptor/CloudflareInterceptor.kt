package eu.kanade.tachiyomi.network.interceptor

import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

/**
 * No Mihon esta peça resolve sozinha a verificação contra robô. No Kumo ela só reconhece a verificação, avisa a pessoa e para.
 * O nome é o mesmo porque algumas extensões conferem que a peça existe antes de buscar.
 */
class CloudflareInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val r = chain.proceed(chain.request())
        if (r.header("cf-mitigated").equals("challenge", true)) { r.close(); throw IOException("cloudflare challenge") }
        return r
    }
}
