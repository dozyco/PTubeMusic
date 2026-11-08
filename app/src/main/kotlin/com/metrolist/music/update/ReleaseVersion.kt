/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.update

import java.math.BigDecimal

/**
 * PTubeMusic 공개 릴리즈 번호. 태그가 v0.17 → v0.171 → v0.172 → v0.18 처럼 소수처럼 늘어나므로 소수로 비교한다
 * (점으로 나눠 정수로 비교하면 v0.18 이 v0.171 보다 작다고 나온다). versionCode·versionName 은 릴리즈마다 그대로라
 * 쓸 수 없다.
 */
internal object ReleaseVersion {
    private val NUMBER = Regex("""\d+(\.\d+)?""")

    fun parse(tagOrNumber: String?): BigDecimal? =
        tagOrNumber
            ?.trim()
            ?.removePrefix("v")
            ?.removePrefix("V")
            ?.takeIf { NUMBER.matches(it) }
            ?.toBigDecimalOrNull()

    /** [latestTag] 가 [currentRelease] 보다 새 릴리즈인가. 현재 번호가 없으면(개발 빌드) 공개 릴리즈는 모두 새것으로 본다. */
    fun isNewer(
        latestTag: String?,
        currentRelease: String?,
    ): Boolean {
        val latest = parse(latestTag) ?: return false
        val current = parse(currentRelease) ?: return true
        return latest > current
    }

    /** 번호를 모르는 쪽은 0 으로 본다. */
    fun compare(
        a: String?,
        b: String?,
    ): Int = (parse(a) ?: BigDecimal.ZERO).compareTo(parse(b) ?: BigDecimal.ZERO)

    /** 화면에 보일 이름. 개발 빌드는 번호가 없다. */
    fun label(release: String?): String = parse(release)?.let { "v${it.toPlainString()}" } ?: "개발 빌드"
}
