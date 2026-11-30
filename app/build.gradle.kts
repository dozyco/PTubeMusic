import com.android.apksig.ApkSigner
import com.android.apksig.ApkVerifier
import com.android.apksig.KeyConfig
import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.variant.BuiltArtifactsLoader
import java.net.URL
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.Properties
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

val localProperties = Properties()
val localPropertiesFile = rootProject.file("local.properties")
if (localPropertiesFile.exists()) {
    localProperties.load(localPropertiesFile.inputStream())
}

val baseApplicationId = "com.metrolist.music"
val applicationIdOverride = System.getenv("METROLIST_APPLICATION_ID")?.takeIf { it.isNotBlank() }
val appNameOverride = System.getenv("METROLIST_APP_NAME")?.takeIf { it.isNotBlank() }
val debugKeystorePathOverride = System.getenv("METROLIST_DEBUG_KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
val debugKeystorePassword = System.getenv("METROLIST_DEBUG_KEYSTORE_PASSWORD")?.takeIf { it.isNotBlank() } ?: "android"
val debugKeyAlias = System.getenv("METROLIST_DEBUG_KEY_ALIAS")?.takeIf { it.isNotBlank() } ?: "androiddebugkey"
val debugKeyPassword = System.getenv("METROLIST_DEBUG_KEY_PASSWORD")?.takeIf { it.isNotBlank() } ?: "android"
val persistentDebugKeystoreFile = file("persistent-debug.keystore")
val workflowDebugKeystoreFile = debugKeystorePathOverride?.let(::file)

// 배포용 arm64 전용 빌드 스위치. 개발 빌드는 유니버설 유지.
// 사용법: gradlew :app:assembleGmsDebug -Parm64Only=true
val arm64Only = (findProperty("arm64Only") as? String) == "true"

// 공개 릴리즈 번호. 릴리즈 빌드에 -PptubeRelease=0.172 처럼 넣으면 앱 안 업데이트가 GitHub 릴리즈 태그(v0.172)와
// 비교한다(update/ReleaseVersion 과 같은 형식만 허용). 개발 빌드는 빈 값이라 공개 릴리즈가 있으면 업데이트 대상으로 본다.
// 차량 배포용(-Parm64Only=true) 빌드는 번호를 빠뜨리면 자기 자신을 계속 새 버전으로 안내하므로 반드시 넣는다
// (시험판은 -PptubeRelease=dev).
val ptubeRelease =
    (findProperty("ptubeRelease") as? String)?.trim().orEmpty().let { value ->
        if (value == "dev") return@let ""
        // 윈도우 콘솔에서 한글이 깨져 보여 오류 문구는 영어로 둔다
        require(value.isEmpty() || Regex("""\d+(\.\d+)?""").matches(value)) { "ptubeRelease must look like 0.172, got: $value" }
        require(value.isNotEmpty() || !arm64Only) {
            "Car builds (-Parm64Only=true) need a release number: \"-PptubeRelease=0.172\" (test builds: \"-PptubeRelease=dev\")"
        }
        value
    }

// 설치 없는 업데이트(boot/PatchBoot): 차는 자기 설치본과 같은 boot 소스로 빌드된 패치만 받는다. 그 소스의 해시
// (파일 이름 순, 줄바꿈은 LF 로 맞춤). 설치본 앱에 BuildConfig.PTUBE_BOOT_HASH 로, 패치 파일 이름·목록에 앞 8자리로 들어간다.
val ptubeBootHash: String =
    run {
        val digest = MessageDigest.getInstance("SHA-256")
        file("src/main/java/com/metrolist/music/boot")
            .listFiles { f -> f.isFile && f.name.endsWith(".java") }
            .orEmpty()
            .sortedBy { it.name }
            .forEach { f ->
                digest.update(f.name.toByteArray(Charsets.UTF_8))
                digest.update(f.readText(Charsets.UTF_8).replace("\r\n", "\n").toByteArray(Charsets.UTF_8))
            }
        digest.digest().joinToString("") { "%02x".format(it) }
    }

plugins {
    id("com.android.application")
    alias(libs.plugins.hilt)
    alias(libs.plugins.kotlin.ksp)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
}

abstract class GenerateProtoTask : DefaultTask() {
    @get:Input
    abstract val protocUrl: Property<String>

    @get:InputFile
    abstract val protoSourceFile: RegularFileProperty

    @get:Internal
    abstract val generatedSourcesDir: DirectoryProperty

    @get:Internal
    abstract val protocExecutable: RegularFileProperty

    @get:Inject
    abstract val execOperations: ExecOperations

    @TaskAction
    fun generate() {
        val protoFile = protoSourceFile.get().asFile
        val outputDir = generatedSourcesDir.get().asFile
        val protocFile = protocExecutable.get().asFile

        outputDir.mkdirs()

        if (!protocFile.exists() || protocFile.length() == 0L) {
            val url = protocUrl.get()
            logger.lifecycle("Downloading protoc ${url.substringAfterLast('/')} from $url")
            protocFile.parentFile.mkdirs()
            val connection = URL(url).openConnection() as java.net.HttpURLConnection
            connection.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
            val responseCode = connection.responseCode
            if (responseCode !in 200..299) {
                throw GradleException("Failed to download protoc: Server returned HTTP response code $responseCode for URL: $url")
            }
            connection.inputStream.use { input ->
                protocFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            protocFile.setExecutable(true)
        }

        logger.lifecycle("Generating protobuf files in $outputDir")
        execOperations.exec {
            executable = protocFile.absolutePath
            args(
                "--java_out=lite:$outputDir",
                "--kotlin_out=$outputDir",
                "-I=${protoFile.parentFile}",
                protoFile.absolutePath,
            )
        }
        logger.lifecycle("Protobuf files generated successfully")
    }
}

/**
 * 리소스 번호 고정 (설치 없는 업데이트). 패치의 리소스는 설치본 위에 겹쳐 올라가므로 같은 이름은 같은 번호여야 한다.
 * stable-ids/<변형>.txt 를 aapt2 --stable-ids 로 읽고, 이 작업이 AGP 가 --emit-ids 로 쓴 결과에서 새 이름만 덧붙인다
 * (지운 리소스의 번호도 남아 재사용되지 않는다). 이미 있는 이름의 번호가 바뀌면 빌드를 멈춘다.
 * **stable-ids/ 는 지우지 말 것** — 새로 만들면 차에 깔린 앱 위에 패치를 올릴 수 없다(앱이 받을 때 번호 검사로 거부한다).
 * 리소스 링크는 Worker 로 비동기로 돌아서 doLast 가 아니라 따로 둔 작업이다(processXxxResources 의 finalizedBy).
 */
abstract class MergeStableIdsTask : DefaultTask() {
    @get:Internal
    abstract val emitted: RegularFileProperty

    @get:Internal
    abstract val stableIds: RegularFileProperty

    @TaskAction
    fun merge() {
        val out = emitted.get().asFile
        if (!out.isFile) throw GradleException("AGP did not write resource ids to $out — update MergeStableIdsTask if AGP moved it")
        val target = stableIds.get().asFile
        val have = HashMap<String, String>()
        if (target.isFile) {
            target.readLines(Charsets.UTF_8).forEach { line ->
                val i = line.indexOf(" = ")
                if (i > 0) have[line.substring(0, i)] = line.substring(i + 3)
            }
        }
        val added = mutableListOf<String>()
        out.readLines(Charsets.UTF_8).forEach { line ->
            val i = line.indexOf(" = ")
            if (i <= 0) return@forEach
            val name = line.substring(0, i)
            val id = line.substring(i + 3)
            val old = have[name]
            if (old == null) {
                added += line
            } else if (old != id) {
                throw GradleException("Resource id changed: $name $old -> $id (patches could no longer go on top of installed apps)")
            }
        }
        if (added.isNotEmpty()) {
            target.parentFile.mkdirs()
            target.appendText(added.joinToString("\n", postfix = "\n"), Charsets.UTF_8)
            logger.lifecycle("stable-ids: ${added.size} new resource ids added to ${target.name}")
        }
    }
}

/**
 * 패치 파일 만들기 (설치 없는 업데이트, boot/PatchBoot · update/PatchStager). 빌드한 APK 에서 설치본과 같은 큰 파일
 * (네이티브 라이브러리, 64KB 이상 Java 리소스)을 빼고 목록(ptube-patch.json)을 넣어 같은 키로 다시 서명한다.
 * 뺀 파일은 차가 받을 때 자기 설치본에 크기·CRC 까지 같은 것이 있는지 확인한다. -PptubePatchBase=<설치본 APK;…> 를 주면
 * 그 설치본들과 다른 파일은 빼지 않고 넣는다(바뀐 .so 는 패치 쪽이 먼저 읽힌다). 실행 파일처럼 쓰는 .so(yt-dlp 의 파이썬·ffmpeg)는
 * 설치본 것만 쓰이므로 다르면 멈춘다.
 * 결과: build/outputs/ptube-patch/PTube.patch.v<릴리즈>.<부트 해시 8자리>.bin — GitHub 릴리즈에 전체 APK 와 함께 올린다.
 */
abstract class PtubePatchTask : DefaultTask() {
    @get:InputFiles
    abstract val apkDirectory: DirectoryProperty

    @get:Internal
    abstract val builtArtifactsLoader: Property<BuiltArtifactsLoader>

    @get:InputFiles
    abstract val referenceBases: ConfigurableFileCollection

    @get:Input
    abstract val release: Property<String>

    @get:Input
    abstract val bootHash: Property<String>

    /** 차에 깔린 설치본들의 부트 해시 (app/boot-hashes.txt). 지금 boot 소스가 여기 없으면 어느 차도 이 패치를 받지 못한다 */
    @get:InputFile
    abstract val bootHashes: RegularFileProperty

    @get:Input
    abstract val variantName: Property<String>

    @get:InputFile
    abstract val keystore: RegularFileProperty

    @get:Input
    abstract val storePassword: Property<String>

    @get:Input
    abstract val keyAlias: Property<String>

    @get:Input
    abstract val keyPassword: Property<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    private class Entry(val name: String, val size: Long, val crc: Long)

    @TaskAction
    fun build() {
        val rel = release.get()
        if (rel.isEmpty()) throw GradleException("A patch needs a release number: \"-PptubeRelease=0.174\"")
        val known = bootHashes.get().asFile.readLines().map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }
        if (bootHash.get() !in known) {
            throw GradleException(
                "boot/*.java differ from every installed base listed in app/boot-hashes.txt — no car could take this patch. " +
                    "Restore boot/ (git), or add ${bootHash.get()} only after that base build is really installed in cars",
            )
        }
        val apk =
            builtArtifactsLoader.get().load(apkDirectory.get())?.elements?.singleOrNull()?.outputFile?.let(::File)
                ?: throw GradleException("Could not find the built APK in ${apkDirectory.get()}")
        val bases =
            referenceBases.files.map { f ->
                ZipFile(f).use { z -> z.entries().asSequence().filter { !it.isDirectory }.associate { it.name to (it.size to it.crc) } }
            }
        val execLib = Regex("""lib/[^/]+/(lib(python|ffmpeg|ffprobe|aria2c)[^/]*\.so|[^/]+\.zip\.so)""")
        val unsigned = File(temporaryDir, "unsigned.apk")
        val omitted = mutableListOf<Entry>()
        val includedLibs = mutableListOf<String>()
        ZipFile(apk).use { zip ->
            ZipOutputStream(unsigned.outputStream().buffered()).use { out ->
                out.setLevel(Deflater.BEST_COMPRESSION)
                for (e in zip.entries().asSequence().filter { !it.isDirectory }) {
                    val n = e.name
                    if (n.startsWith("META-INF/") && Regex("""META-INF/([^/]+\.(SF|RSA|DSA|EC)|MANIFEST\.MF)""").matches(n)) continue
                    if (n == "stamp-cert-sha256" || n == "ptube-patch.json") continue
                    val essential = n == "AndroidManifest.xml" || n == "resources.arsc" || Regex("""classes\d*\.dex""").matches(n) ||
                        n.startsWith("res/") || n.startsWith("assets/")
                    val candidate = !essential && (n.startsWith("lib/") || e.size >= 64 * 1024)
                    if (candidate) {
                        val sameInAllBases = bases.all { it[n] == (e.size to e.crc) }
                        if (sameInAllBases) {
                            omitted += Entry(n, e.size, e.crc)
                            continue
                        }
                        if (execLib.matches(n)) throw GradleException("$n differs from the installed base — it runs from the installed app only, so a patch cannot change it")
                        if (n.startsWith("lib/")) includedLibs += n
                    }
                    val copy = ZipEntry(n)
                    if (e.method == ZipEntry.STORED) {
                        copy.method = ZipEntry.STORED
                        copy.size = e.size
                        copy.compressedSize = e.size
                        copy.crc = e.crc
                    }
                    copy.time = 315532800000L // 1980-01-01: 빌드마다 같은 바이트
                    out.putNextEntry(copy)
                    zip.getInputStream(e).use { it.copyTo(out) }
                    out.closeEntry()
                }
                val json =
                    buildString {
                        append("{\"format\":1,\"release\":\"").append(rel)
                        append("\",\"boot\":\"").append(bootHash.get())
                        append("\",\"variant\":\"").append(variantName.get()).append("\",\"omitted\":[")
                        omitted.forEachIndexed { i, o ->
                            if (i > 0) append(',')
                            append("{\"name\":\"").append(o.name.replace("\\", "\\\\").replace("\"", "\\\""))
                            append("\",\"size\":").append(o.size).append(",\"crc\":").append(o.crc).append('}')
                        }
                        append("]}")
                    }
                out.putNextEntry(ZipEntry("ptube-patch.json").apply { time = 315532800000L })
                out.write(json.toByteArray(Charsets.UTF_8))
                out.closeEntry()
            }
        }
        val store = KeyStore.getInstance(keystore.get().asFile, storePassword.get().toCharArray())
        val key = store.getKey(keyAlias.get(), keyPassword.get().toCharArray()) as PrivateKey
        val certs = store.getCertificateChain(keyAlias.get()).map { it as X509Certificate }
        val dir = outputDir.get().asFile
        dir.mkdirs()
        dir.listFiles()?.forEach { it.delete() }
        val result = File(dir, "PTube.patch.v$rel.${bootHash.get().take(8)}.bin")
        ApkSigner
            .Builder(listOf(ApkSigner.SignerConfig.Builder("CERT", KeyConfig.Jca(key), certs).build()))
            .setInputApk(unsigned)
            .setOutputApk(result)
            .setV1SigningEnabled(false)
            .setV2SigningEnabled(true)
            .setV3SigningEnabled(true)
            .build()
            .sign()
        val check = ApkVerifier.Builder(result).build().verify()
        if (!check.isVerified) throw GradleException("Signed patch does not verify: ${check.errors}")
        logger.lifecycle(
            "Patch: ${result.name} (${result.length() / 1_048_576} MB, omitted ${omitted.size} files" +
                (if (bases.isEmpty()) ", no reference base" else ", against ${bases.size} base(s)") +
                (if (includedLibs.isEmpty()) "" else ", changed libs: ${includedLibs.joinToString()}") + ")",
        )
    }
}

android {
    namespace = "com.metrolist.music"
    compileSdk = 37

    defaultConfig {
        applicationId = applicationIdOverride ?: baseApplicationId
        minSdk = 26
        targetSdk = 36
        versionCode = 150
        versionName = "13.6.1"
        resValue("string", "app_name", appNameOverride ?: "Metrolist")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables.useSupportLibrary = true

        ndk {
            // -Parm64Only=true 일 때만 arm64 전용으로 패키징 (폴스타4 배포용, 용량 절감)
            if (arm64Only) {
                abiFilters += "arm64-v8a"
            }
        }

        // LastFM API keys from GitHub Secrets
        val lastFmKey = localProperties.getProperty("LASTFM_API_KEY") ?: System.getenv("LASTFM_API_KEY") ?: ""
        val lastFmSecret = localProperties.getProperty("LASTFM_SECRET") ?: System.getenv("LASTFM_SECRET") ?: ""

        buildConfigField("String", "LASTFM_API_KEY", "\"$lastFmKey\"")
        buildConfigField("String", "LASTFM_SECRET", "\"$lastFmSecret\"")
        buildConfigField("String", "ARCHITECTURE", if (arm64Only) "\"arm64-v8a\"" else "\"universal\"")
        buildConfigField("Long", "DISCORD_APP_ID", "1447278780795064401L")
        buildConfigField("String", "PTUBE_RELEASE", "\"$ptubeRelease\"")
        buildConfigField("String", "PTUBE_BOOT_HASH", "\"$ptubeBootHash\"")
    }

    flavorDimensions += listOf("variant")
    productFlavors {
        // FOSS - Updater, but no gcast
        create("foss") {
            dimension = "variant"
            isDefault = true
            buildConfigField("Boolean", "CAST_AVAILABLE", "false")
            buildConfigField("Boolean", "UPDATER_AVAILABLE", "true")
        }

        // GMS - Updater and gcast
        create("gms") {
            dimension = "variant"
            buildConfigField("Boolean", "CAST_AVAILABLE", "true")
            buildConfigField("Boolean", "UPDATER_AVAILABLE", "true")
        }

        // IzzyOnDroid - no gcast, no updater - the ONLY F-droid compliant build
        create("izzy") {
            dimension = "variant"
            buildConfigField("Boolean", "CAST_AVAILABLE", "false")
            buildConfigField("Boolean", "UPDATER_AVAILABLE", "false")
        }
    }

    signingConfigs {
        create("persistentDebug") {
            storeFile = persistentDebugKeystoreFile
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        create("workflowDebug") {
            storeFile = workflowDebugKeystoreFile ?: persistentDebugKeystoreFile
            storePassword = debugKeystorePassword
            keyAlias = debugKeyAlias
            keyPassword = debugKeyPassword
        }
        create("release") {
            storeFile = file("keystore/release.keystore")
            storePassword = System.getenv("STORE_PASSWORD")
            keyAlias = System.getenv("KEY_ALIAS")
            keyPassword = System.getenv("KEY_PASSWORD")
        }
        getByName("debug") {
            keyAlias = "androiddebugkey"
            keyPassword = "android"
            storePassword = "android"
            storeFile = file("${System.getProperty("user.home")}/.android/debug.keystore")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            isCrunchPngs = false
            isDebuggable = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
        debug {
            if (applicationIdOverride == null) {
                applicationIdSuffix = ".debug"
            }
            isDebuggable = true
            if (appNameOverride == null) {
                resValue("string", "app_name", "PTubeMusic")
            }
            signingConfig =
                if (workflowDebugKeystoreFile != null) {
                    signingConfigs.getByName("workflowDebug")
                } else if (persistentDebugKeystoreFile.exists()) {
                    signingConfigs.getByName("persistentDebug")
                } else {
                    signingConfigs.getByName("debug")
                }
        }
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    kotlin {
        jvmToolchain(21)
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_21)
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
        resValues = true
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    lint {
        lintConfig = file("lint.xml")
        warningsAsErrors = false
        abortOnError = false
        checkDependencies = false
    }

    androidResources {
        generateLocaleConfig = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
            keepDebugSymbols +=
                listOf(
                    "**/libandroidx.graphics.path.so",
                    "**/libdatastore_shared_counter.so",
                )
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "META-INF/NOTICE.md"
            excludes += "META-INF/CONTRIBUTORS.md"
            excludes += "META-INF/LICENSE.md"
            excludes += "META-INF/INDEX.LIST"
            excludes += "META-INF/io.netty.versions.properties"
        }
    }
}

// 설치 없는 업데이트: 디버그 변형(차 = gmsDebug, 에뮬 = fossDebug)마다 리소스 번호 고정과 패치 만들기.
// 패치는 설치본과 같은 키로 서명해야 차가 받는다 — 디버그 서명 설정과 같은 순서로 키를 고른다.
val patchKeystore: Triple<File, String, Pair<String, String>> =
    when {
        workflowDebugKeystoreFile != null -> Triple(workflowDebugKeystoreFile, debugKeystorePassword, debugKeyAlias to debugKeyPassword)
        persistentDebugKeystoreFile.exists() -> Triple(persistentDebugKeystoreFile, "android", "androiddebugkey" to "android")
        else -> Triple(file("${System.getProperty("user.home")}/.android/debug.keystore"), "android", "androiddebugkey" to "android")
    }
val patchReferenceBases =
    (findProperty("ptubePatchBase") as? String)
        ?.split(';')
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        .orEmpty()

androidComponents {
    onVariants(selector().withBuildType("debug")) { variant ->
        val variantName = variant.name
        val cap = variantName.replaceFirstChar { it.uppercase() }
        val ids = file("stable-ids/$variantName.txt")
        if (ids.isFile) variant.androidResources.aaptAdditionalParameters.addAll("--stable-ids", ids.absolutePath)
        val merge =
            tasks.register<MergeStableIdsTask>("mergeStableIds$cap") {
                emitted.set(layout.buildDirectory.file("intermediates/stable_resource_ids_file/$variantName/process${cap}Resources/stableIds.txt"))
                stableIds.set(ids)
            }
        tasks.matching { it.name == "process${cap}Resources" }.configureEach { finalizedBy(merge) }
        tasks.register<PtubePatchTask>("ptubePatch$cap") {
            group = "ptube"
            description = "Builds the in-app patch for $variantName (see PtubePatchTask)"
            apkDirectory.set(variant.artifacts.get(SingleArtifact.APK))
            builtArtifactsLoader.set(variant.artifacts.getBuiltArtifactsLoader())
            referenceBases.from(patchReferenceBases)
            release.set(ptubeRelease)
            bootHash.set(ptubeBootHash)
            bootHashes.set(file("boot-hashes.txt"))
            this.variantName.set(variantName)
            keystore.set(patchKeystore.first)
            storePassword.set(patchKeystore.second)
            keyAlias.set(patchKeystore.third.first)
            keyPassword.set(patchKeystore.third.second)
            outputDir.set(layout.buildDirectory.dir("outputs/ptube-patch/$variantName"))
        }
    }
}

val protocVersion = libs.versions.protobuf.get()

fun getProtocUrl(): String {
    val os = System.getProperty("os.name").lowercase()
    val arch = System.getProperty("os.arch").lowercase()

    val osName = when {
        os.contains("linux") -> "linux"
        os.contains("mac") || os.contains("darwin") -> "osx"
        os.contains("windows") -> "windows"
        else -> "linux"
    }

    val archName = when {
        arch.contains("x86_64") || arch.contains("amd64") -> "x86_64"
        arch.contains("aarch64") || arch.contains("arm64") -> "aarch_64"
        arch.contains("x86") -> "x86_32"
        else -> "x86_64"
    }

    return "https://repo1.maven.org/maven2/com/google/protobuf/protoc/$protocVersion/protoc-$protocVersion-$osName-$archName.exe"
}

val protoDir = rootProject.file("metroproto")
val protoFile = protoDir.resolve("listentogether.proto")

val generateProto = if (protoFile.exists()) {
    val protocUrl = getProtocUrl()
    val protocFileName = URL(protocUrl).path.substringAfterLast('/')

    tasks.register<GenerateProtoTask>("generateProto") {
        group = "build"
        description = "Generate Kotlin protobuf files"

        protoSourceFile.set(protoFile)
        generatedSourcesDir.set(file("src/main/java"))
        this.protocUrl.set(protocUrl)
        protocExecutable.set(layout.buildDirectory.file("protoc/$protocFileName"))
    }
} else {
    logger.warn("Proto file not found at $protoFile. Skipping protobuf generation.")
    null
}

tasks.configureEach {
    if (name.startsWith("compile") || name.startsWith("assemble")) {
        generateProto?.let { dependsOn(it) }
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        freeCompilerArgs.addAll(
            "-opt-in=kotlin.RequiresOptIn",
        )
        suppressWarnings.set(false)
    }
}

// Android provides org.json as a platform API (/apex/com.android.art/javalib/core-libart.jar).
// The standalone org.json:json artefact bundles an older Apache Harmony copy of JSONArray that
// contains an internal `myArrayList` field absent from the platform class.  Without obfuscation
// R8 inlines against this internal field; at runtime the platform class is resolved instead,
// producing a NoSuchFieldError.  Excluding the artefact globally ensures only the platform
// class is ever referenced.
configurations.configureEach {
    exclude(group = "org.json", module = "json")
}

dependencies {
    implementation(libs.guava)
    implementation(libs.coroutines.guava)
    implementation(libs.concurrent.futures)

    implementation(libs.activity)
    implementation(libs.hilt.navigation)
    implementation(libs.datastore)

    implementation(libs.compose.runtime)
    implementation(libs.compose.foundation)
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.util)
    implementation(libs.compose.ui.tooling)
    implementation(libs.compose.animation)
    implementation(libs.compose.reorderable)

    implementation(libs.viewmodel)
    implementation(libs.viewmodel.compose)
    implementation(libs.lifecycle.process)

    implementation(libs.material3)
    implementation(libs.palette)
    implementation(libs.materialKolor)

    implementation(libs.appcompat)

    implementation(libs.coil)
    implementation(libs.coil.network.okhttp)
    implementation(libs.browser)

    implementation(libs.ucrop)

    implementation(libs.shimmer)

    implementation("androidx.compose.material:material-icons-extended:1.7.8")

    implementation(libs.media3)
    implementation(libs.media3.session)
    implementation(libs.media3.okhttp)

    // Google Cast - only included in GMS flavor (not available in F-Droid/FOSS builds)
    "gmsImplementation"(libs.media3.cast)
    "gmsImplementation"(libs.mediarouter)
    "gmsImplementation"(libs.cast.framework)

    implementation(libs.room.runtime)
    implementation(libs.kuromoji.ipadic)
    implementation(libs.tinypinyin)
    ksp(libs.room.compiler)
    implementation(libs.room.ktx)

    implementation(libs.apache.lang3)

    implementation(libs.hilt)
    implementation(libs.jsoup)
    ksp(libs.hilt.compiler)

    implementation(project(":innertube"))
    implementation(project(":kugou"))
    implementation(project(":lrclib"))
    implementation(project(":lastfm"))
    implementation(project(":betterlyrics"))
    implementation(project(":shazamkit"))
    implementation(project(":paxsenix"))

    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.client.encoding)
    implementation(libs.ktor.serialization.json)

    // Protobuf for message serialization (lite version for Android)
    implementation(libs.protobuf.javalite)
    implementation(libs.protobuf.kotlin.lite)

    coreLibraryDesugaring(libs.desugaring)

    implementation(libs.timber)

    // yt-dlp 고음질 추출 (HIGH/VERY_HIGH itag 774)
    implementation(libs.youtubedl.android)
    implementation(libs.youtubedl.ffmpeg)

    // HLahwani yt-dlp-android (QuickJS 기반 고속 추출기 - Python 불필요)
    implementation(files("libs/yt-dlp-android-1.0.0.aar"))

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.ktor.client.mock)
}
