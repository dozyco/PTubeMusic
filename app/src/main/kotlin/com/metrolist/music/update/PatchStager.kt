/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.update

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.ComponentInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import com.metrolist.music.boot.PatchBoot
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import timber.log.Timber
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * 설치 없는 업데이트(boot/PatchBoot)의 받는 쪽: 받은 패치를 검사하고 풀어서, 다음에 앱이 시작될 때 올라가게 한다.
 *
 * 패치는 이 앱의 모든 권한과 데이터로 돌게 되므로 **서명이 핵심이다** — 설치본과 같은 키로 서명된 파일만 받는다.
 * 그다음은 "설치본 위에서 실제로 돌 수 있는가"다: 매니페스트(구성요소·권한·메타데이터·targetSdk)가 설치본과 같아야 하고,
 * 패치가 뺀 큰 파일(.so 등)은 설치본에 똑같이 있어야 하며, 같은 리소스 번호는 같은 리소스여야 한다(app/stable-ids).
 * 패치 파일은 app/build.gradle.kts 의 PtubePatchTask 가 만든다.
 */
internal object PatchStager {
    private const val ASSET_PREFIX = "PTube.patch."
    private const val ASSET_SUFFIX = ".bin"
    private const val INFO_ENTRY = "ptube-patch.json"
    private val DEX = Regex("""classes\d*\.dex""")
    private val SIGNATURE_FILE = Regex("""META-INF/([^/]+\.(SF|RSA|DSA|EC)|MANIFEST\.MF)""")

    /** 이 설치본(부트 코드)에 맞는 패치의 릴리즈 첨부 이름: PTube.patch.v0.174.<부트 해시 8자리>.bin */
    fun assetName(tag: String): String = "$ASSET_PREFIX$tag.${PatchBoot.bootHash().take(8)}$ASSET_SUFFIX"

    fun isPatchAssetName(name: String): Boolean = name.startsWith(ASSET_PREFIX) && name.endsWith(ASSET_SUFFIX)

    /** 패치를 올릴 수 있는 안드로이드인가 (패치 리소스를 붙이는 ResourcesLoader 가 11 부터) */
    fun isSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    /** 패치 안의 목록. 설치본과 같아서 뺀 파일([omitted])은 설치본에서 읽힌다. */
    data class PatchInfo(
        val release: String,
        val boot: String,
        val omitted: List<OmittedEntry>,
    )

    data class OmittedEntry(
        val name: String,
        val size: Long,
        val crc: Long,
    )

    /**
     * [file] 을 검사하고 풀어 둔다. 문제가 없으면 null(다음 시작부터 적용), 있으면 사용자에게 보일 이유.
     * 이미 받은 크기·지문 검사는 끝난 파일이어야 한다.
     */
    fun stage(
        context: Context,
        file: File,
        tag: String,
    ): String? {
        if (!isSupported()) return "이 차의 안드로이드에서는 앱 안 업데이트를 쓸 수 없어요."
        val pm = context.packageManager
        val archive = archiveInfo(pm, file) ?: return "패치 파일을 읽지 못했어요(서명이나 형식이 맞지 않아요)."
        if (archive.packageName != context.packageName) return "다른 앱의 패치예요 (${archive.packageName})."
        val installed = installedInfo(pm, context.packageName)
        if (!AppUpdater.sameSigner(pm, context.packageName, archive, installed)) return "서명이 달라서 받을 수 없어요."
        manifestDifference(archive, installed)?.let { return "이 업데이트는 앱을 새로 설치해야 적용돼요 ($it)." }

        val info =
            readInfo(file) ?: return "패치 정보가 없거나 이 앱이 모르는 형식이에요."
        if (ReleaseVersion.compare(info.release, tag) != 0 || ReleaseVersion.parse(info.release) == null) return "릴리즈 번호가 맞지 않는 패치예요."
        if (!ReleaseVersion.isNewer(info.release, PatchBoot.baseRelease())) return "설치된 앱보다 새 패치가 아니에요."
        if (info.boot != PatchBoot.bootHash()) return "이 설치본과 맞지 않는 패치예요(부트 코드)."

        val appInfo = context.applicationInfo
        val abi = PatchBoot.abiOf(appInfo.nativeLibraryDir) ?: Build.SUPPORTED_ABIS.first()
        val includedLibs = mutableListOf<String>()
        ZipFile(file).use { patch ->
            ZipFile(appInfo.sourceDir).use { base ->
                omittedProblem(info.omitted, abi) { name -> base.getEntry(name)?.let { it.size to it.crc } }?.let { return it }
                for (e in patch.entries()) {
                    if (!e.isDirectory && isLibFor(e.name, abi)) includedLibs += e.name
                }
                val baseLibs = base.entries().asSequence().filter { !it.isDirectory && isLibFor(it.name, abi) }.count()
                val patchLibs = info.omitted.count { isLibFor(it.name, abi) } + includedLibs.size
                if (baseLibs > 0 && patchLibs == 0) return "이 차($abi)용 라이브러리가 없는 패치예요."
            }
        }
        ResourceIds.mismatch(context, file)?.let { detail ->
            Timber.tag(TAG).w("patch %s rejected: resource ids differ — %s", info.release, detail)
            return "화면 자료(리소스) 번호가 설치본과 달라 적용할 수 없어요."
        }

        val needed = file.length() + unpackedSize(file, abi) + 16L * 1024 * 1024
        val dir = file.parentFile ?: context.noBackupFilesDir
        if (dir.usableSpace < needed) return "저장 공간이 부족해요 (${needed / 1_048_576}MB 필요)."

        val slot = PatchBoot.newSlotDir(context, info.release)
        try {
            unpack(file, slot, abi)
            PatchBoot.sealSlot(slot, info.release, info.boot)
            PatchBoot.activate(context, info.release)
        } catch (e: Exception) {
            slot.deleteRecursively()
            throw e
        }
        PatchBoot.prune(context)
        Timber.tag(TAG).i(
            "patch %s staged (%d MB, %d omitted, changed libs %s)",
            info.release,
            file.length() / 1_048_576,
            info.omitted.size,
            includedLibs.ifEmpty { listOf("none") },
        )
        return null
    }

    /** 설치본과 다른 매니페스트 항목(첫 번째), 같으면 null. 설치본의 매니페스트가 그대로 쓰이므로 하나라도 다르면 못 돈다. */
    @Suppress("DEPRECATION") // Bundle.get: 값의 종류를 가리지 않고 비교한다
    internal fun manifestDifference(
        patch: PackageInfo,
        installed: PackageInfo,
    ): String? {
        val a = patch.applicationInfo ?: return "앱 정보 없음"
        val b = installed.applicationInfo ?: return "앱 정보 없음"
        if (a.targetSdkVersion != b.targetSdkVersion) return "targetSdk ${a.targetSdkVersion}"
        if (a.className != b.className) return "앱 클래스"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && a.appComponentFactory != b.appComponentFactory) return "구성요소 공장"
        if (bundleText(a.metaData) != bundleText(b.metaData)) return "앱 메타데이터"
        if (patch.requestedPermissions.orEmpty().toSet() != installed.requestedPermissions.orEmpty().toSet()) return "권한"
        val kinds =
            listOf(
                "화면" to { p: PackageInfo -> p.activities },
                "서비스" to { p: PackageInfo -> p.services },
                "수신기" to { p: PackageInfo -> p.receivers },
                "제공자" to { p: PackageInfo -> p.providers },
            )
        for ((kind, get) in kinds) {
            val left = components(get(patch), a.processName ?: patch.packageName)
            val right = components(get(installed), b.processName ?: installed.packageName)
            if (left.keys != right.keys) {
                Timber.tag(TAG).w("manifest %s differ: patch-only %s, installed-only %s", kind, left.keys - right.keys, right.keys - left.keys)
                return "$kind 목록"
            }
            left.forEach { (name, text) ->
                if (right[name] != text) {
                    Timber.tag(TAG).w("manifest %s differs: patch=%s installed=%s", name, text, right[name])
                    return "$kind ${name.substringAfterLast('.')}"
                }
            }
        }
        val authorities = { p: PackageInfo -> p.providers.orEmpty().associate { it.name to it.authority } }
        if (authorities(patch) != authorities(installed)) return "제공자 주소"
        return null
    }

    /** 구성요소 이름 → 비교할 값. 프로세스를 따로 정하지 않은 구성요소는 판에 따라 null 또는 앱 프로세스로 읽혀 앱 프로세스로 맞춘다. */
    private fun components(
        list: Array<out ComponentInfo>?,
        appProcess: String,
    ): Map<String, String> = list.orEmpty().associate { it.name to (bundleText(it.metaData) + "|" + (it.processName ?: appProcess) + "|" + it.exported) }

    @Suppress("DEPRECATION")
    private fun bundleText(bundle: Bundle?): String =
        bundle
            ?.keySet()
            ?.sorted()
            ?.joinToString(";") { "$it=${bundle.get(it)}" }
            .orEmpty()

    /** 뺀 파일이 설치본에 크기·CRC 까지 같게 있는가. 다른 ABI 의 .so 는 이 차에서 안 쓰이니 건너뛴다. */
    internal fun omittedProblem(
        omitted: List<OmittedEntry>,
        abi: String,
        baseEntry: (String) -> Pair<Long, Long>?,
    ): String? {
        for (o in omitted) {
            if (o.name.startsWith("lib/") && !isLibFor(o.name, abi)) continue
            val have = baseEntry(o.name) ?: return "설치본에 없는 파일이 필요해요: ${o.name.substringAfterLast('/')}"
            if (have != (o.size to o.crc)) return "설치본과 다른 파일이 필요해요: ${o.name.substringAfterLast('/')}"
        }
        return null
    }

    internal fun isLibFor(
        name: String,
        abi: String,
    ): Boolean = name.startsWith("lib/$abi/") && name.endsWith(".so") && name.count { it == '/' } == 2

    internal fun parseInfo(json: String): PatchInfo? =
        runCatching {
            val o = Json.parseToJsonElement(json).jsonObject
            if (o["format"]?.jsonPrimitive?.int != 1) return null
            PatchInfo(
                release = o.getValue("release").jsonPrimitive.content,
                boot = o.getValue("boot").jsonPrimitive.content,
                omitted =
                    o.getValue("omitted").jsonArray.map { e ->
                        val m = e.jsonObject
                        OmittedEntry(m.getValue("name").jsonPrimitive.content, m.getValue("size").jsonPrimitive.long, m.getValue("crc").jsonPrimitive.long)
                    },
            )
        }.getOrNull()

    private fun readInfo(file: File): PatchInfo? =
        ZipFile(file).use { z ->
            val entry = z.getEntry(INFO_ENTRY) ?: return null
            if (entry.size > 4L * 1024 * 1024) return null
            parseInfo(z.getInputStream(entry).use { it.readBytes() }.toString(Charsets.UTF_8))
        }

    /** dex 와 이 차의 .so 는 따로 풀고(설치 없이 바로 읽히게), Java 리소스(META-INF/services 등)는 javares.jar 로 모은다 */
    private fun unpack(
        file: File,
        slot: File,
        abi: String,
    ) {
        file.copyTo(File(slot, "patch.apk"))
        val dexDir = File(slot, "dex").apply { mkdirs() }
        val libDir = File(slot, "lib")
        var jar: ZipOutputStream? = null
        try {
            ZipFile(file).use { zip ->
                for (e in zip.entries()) {
                    if (e.isDirectory) continue
                    val name = e.name
                    val target =
                        when {
                            DEX.matches(name) -> File(dexDir, name)
                            isLibFor(name, abi) -> File(libDir.apply { mkdirs() }, name.substringAfterLast('/'))
                            isJavaResource(name) -> null
                            else -> continue
                        }
                    if (target != null) {
                        zip.getInputStream(e).use { input -> target.outputStream().use { input.copyTo(it, 64 * 1024) } }
                    } else {
                        val out = jar ?: ZipOutputStream(File(slot, "javares.jar").outputStream().buffered()).also { jar = it }
                        out.putNextEntry(ZipEntry(name))
                        zip.getInputStream(e).use { it.copyTo(out, 64 * 1024) }
                        out.closeEntry()
                    }
                }
            }
        } finally {
            jar?.close()
        }
    }

    private fun unpackedSize(
        file: File,
        abi: String,
    ): Long =
        ZipFile(file).use { zip ->
            zip.entries().asSequence().filter { !it.isDirectory && (DEX.matches(it.name) || isLibFor(it.name, abi) || isJavaResource(it.name)) }.sumOf { it.size.coerceAtLeast(0) }
        }

    private fun isJavaResource(name: String): Boolean =
        !name.startsWith("res/") && !name.startsWith("assets/") && !name.startsWith("lib/") && !DEX.matches(name) &&
            name != "AndroidManifest.xml" && name != "resources.arsc" && name != INFO_ENTRY && name != "stamp-cert-sha256" &&
            !SIGNATURE_FILE.matches(name)

    @Suppress("DEPRECATION")
    private fun archiveInfo(
        pm: PackageManager,
        file: File,
    ): PackageInfo? {
        val flags = INFO_FLAGS
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(file.path, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            pm.getPackageArchiveInfo(file.path, flags)
        }
    }

    @Suppress("DEPRECATION")
    private fun installedInfo(
        pm: PackageManager,
        packageName: String,
    ): PackageInfo =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(INFO_FLAGS.toLong()))
        } else {
            pm.getPackageInfo(packageName, INFO_FLAGS)
        }

    @Suppress("DEPRECATION") // 28 미만은 패치를 쓰지 않지만 플래그 값은 같다
    private val INFO_FLAGS =
        (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES) or
            PackageManager.GET_ACTIVITIES or PackageManager.GET_SERVICES or PackageManager.GET_RECEIVERS or
            PackageManager.GET_PROVIDERS or PackageManager.GET_PERMISSIONS or PackageManager.GET_META_DATA

    /**
     * 같은 번호가 같은 리소스인가. 패치의 리소스는 설치본 위에 겹쳐 올라가서, 번호가 엇갈리면 엉뚱한 글자·그림이 뜨거나
     * 종류가 달라 죽는다. 빌드는 stable-ids 로 번호를 고정하지만, 그 파일을 잃은 빌드도 여기서 걸러진다.
     */
    internal object ResourceIds {
        fun mismatch(
            context: Context,
            patchFile: File,
        ): String? {
            val appInfo = context.applicationInfo
            val baseCounts = typeCounts(readArsc(File(appInfo.sourceDir)) ?: return "설치본 리소스를 읽지 못함")
            val patchCounts = typeCounts(readArsc(patchFile) ?: return "패치 리소스를 읽지 못함")
            if (baseCounts.isEmpty() || patchCounts.isEmpty()) return "리소스 표가 비어 있음"
            val pm = context.packageManager
            // 같은 경로·로더 없음 → 설치본만의 리소스 (앱이 쓰는 Resources 는 지금 도는 패치가 겹쳐 있을 수 있다)
            val base = pm.getResourcesForApplication(ApplicationInfo(appInfo))
            val patch =
                pm.getResourcesForApplication(
                    ApplicationInfo(appInfo).apply {
                        sourceDir = patchFile.path
                        publicSourceDir = patchFile.path
                        splitSourceDirs = null
                        splitPublicSourceDirs = null
                    },
                )
            for ((type, baseCount) in baseCounts) {
                val count = minOf(baseCount, patchCounts[type] ?: continue)
                for (entry in 0 until count) {
                    val id = (0x7f shl 24) or (type shl 16) or entry
                    val a = runCatching { base.getResourceName(id) }.getOrNull() ?: continue
                    val b = runCatching { patch.getResourceName(id) }.getOrNull() ?: continue
                    if (a.substringAfter(':') != b.substringAfter(':')) return "${"0x%08x".format(id)} $a ≠ $b"
                }
            }
            return null
        }

        private fun readArsc(apk: File): ByteArray? =
            runCatching {
                ZipFile(apk).use { z -> z.getEntry("resources.arsc")?.let { e -> z.getInputStream(e).use { it.readBytes() } } }
            }.getOrNull()

        /** resources.arsc 에서 앱 패키지(0x7f)의 리소스 종류 번호 → 그 종류의 항목 수 (ResTable_typeSpec) */
        internal fun typeCounts(arsc: ByteArray): Map<Int, Int> {
            val b = ByteBuffer.wrap(arsc).order(ByteOrder.LITTLE_ENDIAN)
            if (arsc.size < 12 || b.getShort(0).toInt() != 0x0002) return emptyMap()
            val out = HashMap<Int, Int>()
            var off = b.getShort(2).toInt() and 0xffff
            while (off + 8 <= arsc.size) {
                val type = b.getShort(off).toInt() and 0xffff
                val size = b.getInt(off + 4)
                if (size < 8 || off + size > arsc.size) break
                if (type == 0x0200 && b.getInt(off + 8) == 0x7f) {
                    val end = off + size
                    var c = off + (b.getShort(off + 2).toInt() and 0xffff)
                    while (c + 8 <= end) {
                        val childType = b.getShort(c).toInt() and 0xffff
                        val childSize = b.getInt(c + 4)
                        if (childSize < 8 || c + childSize > end) break
                        if (childType == 0x0202) out[arsc[c + 8].toInt() and 0xff] = b.getInt(c + 12)
                        c += childSize
                    }
                }
                off += size
            }
            return out
        }
    }

    private const val TAG = "PatchStager"
}
