// Do Mihon v0.21.3 (Apache-2.0), alterado para o Kumo: a lista de imagens está escrita aqui.
package eu.kanade.tachiyomi

import app.kumo.leitor.BuildConfig

@Suppress("UNUSED")
object AppInfo {
    fun getVersionCode(): Int = BuildConfig.VERSION_CODE
    fun getVersionName(): String = BuildConfig.VERSION_NAME
    fun getSupportedImageMimeTypes(): List<String> = listOf("image/avif", "image/gif", "image/jpeg", "image/png", "image/webp")
}
