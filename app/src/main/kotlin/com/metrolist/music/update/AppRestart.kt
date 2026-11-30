/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.update

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Process
import timber.log.Timber

/**
 * 받아 둔 앱 안 업데이트를 바로 적용하려고 앱을 다시 시작한다. 코드는 프로세스가 뜰 때만 바뀌므로 이 앱의 프로세스를 모두 끝낸다.
 * 지금 화면을 새 작업으로 먼저 열어 두고 끝내면, 시스템이 그 화면을 띄우려고 새 프로세스(= 새 판)를 만든다.
 */
internal object AppRestart {
    fun restart(context: Context) {
        val activity = context.findActivity()
        val intent =
            (activity?.let { Intent(it, it.javaClass) } ?: context.packageManager.getLaunchIntentForPackage(context.packageName))
                ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        Timber.tag("AppRestart").i("restarting to apply the patch (%s)", intent?.component?.shortClassName)
        if (intent != null) runCatching { context.startActivity(intent) }
        context
            .getSystemService(ActivityManager::class.java)
            ?.runningAppProcesses
            ?.filter { it.pid != Process.myPid() && it.uid == Process.myUid() }
            ?.forEach { Process.killProcess(it.pid) }
        Process.killProcess(Process.myPid())
    }

    private tailrec fun Context.findActivity(): Activity? =
        when (this) {
            is Activity -> this
            is ContextWrapper -> baseContext.findActivity()
            else -> null
        }
}
