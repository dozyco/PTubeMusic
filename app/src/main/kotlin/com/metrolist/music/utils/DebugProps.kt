/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.utils

/**
 * 에뮬 시험용 시스템 속성(adb shell setprop debug.ptube.…). 차에서는 adb 가 막혀 있어 설정할 수 없으므로
 * 디버그 빌드인 차량 빌드에서도 비어 있다. 빈 값이면 null.
 */
internal object DebugProps {
    fun get(key: String): String? =
        runCatching {
            Class
                .forName("android.os.SystemProperties")
                .getMethod("get", String::class.java)
                .invoke(null, key) as String
        }.getOrNull()?.takeIf { it.isNotBlank() && it != "none" && it != "off" }
}
