/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.utils.ejs

import android.content.Context
import java.io.File

/**
 * EJS 가 전처리한 player(해법 판·player 해시별) 디스크 캐시. 전처리는 렌더러를 수 초 붙잡지만, 저장해 둔 전처리본을
 * 올리는 것은 가볍다 — 앱을 다시 켤 때(차는 주행마다 콜드 시작)마다 전처리하지 않으려고 둔다. 최근 것 2개만 남긴다.
 */
internal object EjsPlayerCache {
    private const val DIR = "ejs_cache"
    private const val KEEP = 2
    private val SAFE_NAME = Regex("^[A-Za-z0-9_.-]{1,64}$")

    fun has(
        context: Context,
        version: String,
        playerHash: String,
    ): Boolean = file(context, version, playerHash)?.isFile == true

    fun read(
        context: Context,
        version: String,
        playerHash: String,
    ): String? = file(context, version, playerHash)?.takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }

    fun write(
        context: Context,
        version: String,
        playerHash: String,
        preprocessed: String,
    ) {
        val target = file(context, version, playerHash) ?: return
        val dir = target.parentFile!!.apply { mkdirs() }
        val tmp = File(dir, target.name + ".tmp")
        tmp.writeText(preprocessed)
        if (!tmp.renameTo(target)) {
            target.delete()
            check(tmp.renameTo(target)) { "rename failed: $target" }
        }
        dir
            .listFiles { f -> f.name.startsWith("pre_") && f.name.endsWith(".js") }
            ?.sortedByDescending { it.lastModified() }
            ?.drop(KEEP)
            ?.forEach { it.delete() }
    }

    fun delete(
        context: Context,
        version: String,
        playerHash: String,
    ) {
        file(context, version, playerHash)?.delete()
    }

    private fun file(
        context: Context,
        version: String,
        playerHash: String,
    ): File? {
        if (!SAFE_NAME.matches(version) || !SAFE_NAME.matches(playerHash)) return null
        return File(File(context.filesDir, DIR), "pre_${version}_$playerHash.js")
    }
}
