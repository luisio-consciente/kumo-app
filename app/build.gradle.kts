plugins { id("com.android.application"); id("org.jetbrains.kotlin.plugin.serialization") }

val versao = (findProperty("kumo") as String? ?: rootProject.file("versao.txt").readText()).trim().split(' ') // número que só cresce e o nome da versão

android {
    namespace = "app.kumo.leitor"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig { applicationId = "app.kumo.leitor"; minSdk = 26; targetSdk = 36; versionCode = versao[0].toInt(); versionName = versao[1] }
    buildTypes { release { isMinifyEnabled = false; signingConfig = null } }
    buildFeatures { buildConfig = true }
    compileOptions { isCoreLibraryDesugaringEnabled = true; sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    androidResources { noCompress += listOf("ogg") }
    packaging { resources { excludes += listOf("META-INF/*.kotlin_module", "META-INF/AL2.0", "META-INF/LGPL2.1", "META-INF/DEPENDENCIES", "kotlin-tooling-metadata.json", "DebugProbesKt.bin") } }
    dependenciesInfo { includeInApk = false; includeInBundle = false }
    lint { checkReleaseBuilds = false; abortOnError = false }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17); optIn.addAll("kotlinx.coroutines.ExperimentalCoroutinesApi", "kotlinx.serialization.ExperimentalSerializationApi") } }

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    implementation("androidx.core:core-ktx:1.19.1"); implementation("androidx.activity:activity-ktx:1.13.0"); implementation("androidx.webkit:webkit:1.18.0"); implementation("androidx.preference:preference-ktx:1.2.1")
    // o que as extensões do Tachiyomi e do Mihon esperam encontrar no app
    implementation(platform("com.squareup.okhttp3:okhttp-bom:5.5.1"))
    for (x in listOf("okhttp", "logging-interceptor", "okhttp-brotli", "okhttp-dnsoverhttps", "okhttp-zstd")) implementation("com.squareup.okhttp3:$x")
    implementation("com.squareup.okio:okio:3.18.2"); implementation("org.jsoup:jsoup:1.23.2"); implementation("io.reactivex:rxjava:1.3.8"); implementation("uy.kohesive.injekt:injekt-core:1.16.1"); implementation("com.github.zhanghai.quickjs-java:quickjs-android:547f5b1597")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    for (x in listOf("json", "json-okio", "protobuf")) implementation("org.jetbrains.kotlinx:kotlinx-serialization-$x:1.12.0")
}
