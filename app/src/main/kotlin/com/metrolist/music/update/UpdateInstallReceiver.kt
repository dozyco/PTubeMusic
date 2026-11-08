/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** PackageInstaller 세션 결과(확인 필요 / 성공 / 실패)를 [AppUpdater] 로 넘긴다. */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (intent.action == AppUpdater.ACTION_INSTALL_STATUS) AppUpdater.onInstallStatus(context, intent)
    }
}
