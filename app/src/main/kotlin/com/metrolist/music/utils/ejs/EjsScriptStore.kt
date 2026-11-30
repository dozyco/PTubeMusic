/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.utils.ejs

import android.content.Context
import timber.log.Timber
import java.io.File

/** 한 벌의 EJS 해법 스크립트(lib + core). [installed] 면 앱 안에서 받아 설치한 판, 아니면 APK 내장판. */
internal class EjsScriptSet(
    val version: String,
    val lib: String,
    val core: String,
    val installed: Boolean,
)

/**
 * 해법 스크립트 보관소. APK 에 내장한 0.8.0 과, [EjsUpdater] 가 yt-dlp 의 고정 해시로 검증해 받은 판을 둔다.
 * 설치본은 불러올 때마다 SHA3-512 를 다시 계산해 손상·변조를 거른다(실패하면 내장판으로).
 */
internal object EjsScriptStore {
    private const val TAG = "PTubeEjs"

    const val BUNDLED_VERSION = "0.8.0"
    const val LIB_FILE = "yt.solver.lib.min.js"
    const val CORE_FILE = "yt.solver.core.min.js"

    // yt-dlp 2026.10.26 의 _info.py 와 같은 값
    const val BUNDLED_LIB_SHA3 =
        "8420c259ad16e99ce004e4651ac1bcabb53b4457bf5668a97a9359be9a998a789fee8ab124ee17f91a2ea8fd84e0f2b2fc8eabcaf0b16a186ba734cf422ad053"
    const val BUNDLED_CORE_SHA3 =
        "ee5b307d07f55e91e4723edf5ac205cc877a474187849d757dc1322e38427b157a9d706d510c1723d3670f98e5a3f8cbcde77874a80406bd7204bc9fea30f283"

    private const val GLUE_ASSET = "ejs/ptube-ejs-glue.js"
    private const val PREFS = "ejs"
    private const val KEY_VERSION = "active_version"
    private const val KEY_LIB_SHA3 = "active_lib_sha3"
    private const val KEY_CORE_SHA3 = "active_core_sha3"
    private const val KEY_BLOCKED_PREFIX = "blocked_"
    private const val BLOCK_MS = 7 * 24 * 60 * 60 * 1000L

    val VERSION_REGEX = Regex("""\d+\.\d+\.\d+""")

    fun glue(context: Context): String = context.assets.open(GLUE_ASSET).use { it.readBytes().decodeToString() }

    /** 쓸 판: 검증된 설치본이 있으면 그것, 없으면 내장판. */
    fun load(context: Context): EjsScriptSet = installed(context) ?: bundled(context)

    fun bundled(context: Context): EjsScriptSet {
        val lib = context.assets.open("ejs/$BUNDLED_VERSION/$LIB_FILE").use { it.readBytes() }
        val core = context.assets.open("ejs/$BUNDLED_VERSION/$CORE_FILE").use { it.readBytes() }
        check(Sha3.sha3_512Hex(lib) == BUNDLED_LIB_SHA3 && Sha3.sha3_512Hex(core) == BUNDLED_CORE_SHA3) {
            "bundled EJS $BUNDLED_VERSION hash mismatch"
        }
        return EjsScriptSet(BUNDLED_VERSION, lib.decodeToString(), core.decodeToString(), installed = false)
    }

    fun activeVersion(context: Context): String =
        prefs(context).getString(KEY_VERSION, null) ?: BUNDLED_VERSION

    private fun installed(context: Context): EjsScriptSet? {
        val prefs = prefs(context)
        val version = prefs.getString(KEY_VERSION, null) ?: return null
        val libSha3 = prefs.getString(KEY_LIB_SHA3, null)
        val coreSha3 = prefs.getString(KEY_CORE_SHA3, null)
        return runCatching {
            val dir = versionDir(context, version)
            val lib = File(dir, LIB_FILE).readBytes()
            val core = File(dir, CORE_FILE).readBytes()
            check(Sha3.sha3_512Hex(lib) == libSha3 && Sha3.sha3_512Hex(core) == coreSha3) { "hash mismatch" }
            EjsScriptSet(version, lib.decodeToString(), core.decodeToString(), installed = true)
        }.onFailure {
            Timber.tag(TAG).w(it, "installed EJS $version unusable, falling back to bundled")
            uninstall(context, block = false)
        }.getOrNull()
    }

    /** 검증을 마친 새 판을 설치한다. 내장판과 같은 판이면 설치본을 지워 내장판으로 돌아간다. */
    fun install(
        context: Context,
        version: String,
        lib: ByteArray,
        core: ByteArray,
    ) {
        require(VERSION_REGEX.matches(version)) { "bad version $version" }
        if (version == BUNDLED_VERSION) {
            uninstall(context, block = false)
            return
        }
        val dir = versionDir(context, version).apply { mkdirs() }
        writeAtomically(File(dir, LIB_FILE), lib)
        writeAtomically(File(dir, CORE_FILE), core)
        val previous = prefs(context).getString(KEY_VERSION, null)
        prefs(context)
            .edit()
            .putString(KEY_VERSION, version)
            .putString(KEY_LIB_SHA3, Sha3.sha3_512Hex(lib))
            .putString(KEY_CORE_SHA3, Sha3.sha3_512Hex(core))
            .commit()
        if (previous != null && previous != version) versionDir(context, previous).deleteRecursively()
        Timber.tag(TAG).i("installed EJS $version")
    }

    /** 설치본을 지우고 내장판으로 돌아간다. [block] 이면 그 판을 7일 동안 다시 받지 않는다. */
    fun uninstall(
        context: Context,
        block: Boolean,
    ) {
        val prefs = prefs(context)
        val version = prefs.getString(KEY_VERSION, null) ?: return
        prefs
            .edit()
            .remove(KEY_VERSION)
            .remove(KEY_LIB_SHA3)
            .remove(KEY_CORE_SHA3)
            .apply { if (block) putLong(KEY_BLOCKED_PREFIX + version, System.currentTimeMillis() + BLOCK_MS) }
            .commit()
        versionDir(context, version).deleteRecursively()
        Timber.tag(TAG).w("uninstalled EJS $version (blocked=$block)")
    }

    fun isBlocked(
        context: Context,
        version: String,
    ): Boolean = prefs(context).getLong(KEY_BLOCKED_PREFIX + version, 0L) > System.currentTimeMillis()

    /** 자체 시험에 떨어진 판을 7일 동안 다시 받지 않는다. */
    fun block(
        context: Context,
        version: String,
    ) {
        prefs(context).edit().putLong(KEY_BLOCKED_PREFIX + version, System.currentTimeMillis() + BLOCK_MS).apply()
    }

    private fun versionDir(
        context: Context,
        version: String,
    ): File = File(File(context.filesDir, "ejs"), version)

    private fun writeAtomically(
        target: File,
        bytes: ByteArray,
    ) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) {
            target.delete()
            check(tmp.renameTo(target)) { "rename failed: $target" }
        }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
