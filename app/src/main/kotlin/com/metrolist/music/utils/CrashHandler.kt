/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.utils

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import com.metrolist.music.BuildConfig
import com.metrolist.music.boot.PatchBoot
import com.metrolist.music.ui.screens.CrashActivity
import timber.log.Timber
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import kotlin.system.exitProcess

class CrashHandler private constructor(
    private val applicationContext: Context
) : Thread.UncaughtExceptionHandler {

    private val defaultHandler: Thread.UncaughtExceptionHandler? =
        Thread.getDefaultUncaughtExceptionHandler()

    override fun uncaughtException(thread: Thread, throwable: Throwable) {
        // 앞 처리기를 부르지 않고 프로세스를 끝내므로, 패치 안전장치(오류 종료 횟수)에 직접 알린다
        PatchBoot.onUncaughtException(throwable)
        val patched = PatchBoot.runningRelease().isNotEmpty()
        if (isCrashScreenProcess()) {
            // 오류 화면 프로세스마저 죽었다. 여기서 오류 화면을 또 띄우면 1초마다 끝없이 되풀이된다(안드로이드 12 에뮬에서 확인).
            // 패치가 돌고 있으면 그 패치를 바로 거부한다 — 다음 시작은 직전 정상 판, 없으면 기본 설치본
            if (patched) runCatching { PatchBoot.rejectRunning(applicationContext, "오류 화면도 열리지 않음") }
            defaultHandler?.uncaughtException(thread, throwable) ?: run {
                android.os.Process.killProcess(android.os.Process.myPid())
                exitProcess(1)
            }
            return
        }
        if (patched && !appStarted) {
            // 앱 시작(Application.onCreate)조차 마치지 못했다 — 패치가 시작을 망가뜨렸으니 오류 3회를 기다리지 않고 바로 거부한다.
            // 안드로이드 15 는 시작 중 오류에 오류 화면을 띄우지 않아, 기다리면 사용자가 앱을 서너 번 눌러야 돌아온다.
            // 거부가 먼저라 곧 뜰 오류 화면(:crash)은 직전 정상 판이나 기본 설치본으로 열린다
            runCatching { PatchBoot.rejectRunning(applicationContext, "앱이 시작하자마자 꺼짐") }
        }
        try {
            val crashLog = buildCrashLog(throwable)
            Timber.e(throwable, "App crashed")
            
            // Launch crash activity
            val intent = Intent(applicationContext, CrashActivity::class.java).apply {
                putExtra(EXTRA_CRASH_LOG, crashLog)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }
            applicationContext.startActivity(intent)
            
            // Kill the current process
            android.os.Process.killProcess(android.os.Process.myPid())
            exitProcess(1)
        } catch (e: Exception) {
            // If we fail to handle the crash, fall back to default handler
            Timber.e(e, "Error handling crash")
            defaultHandler?.uncaughtException(thread, throwable)
        }
    }

    private fun buildCrashLog(throwable: Throwable): String {
        val stackTrace = StringWriter().apply {
            throwable.printStackTrace(PrintWriter(this))
        }.toString()

        return buildString {
            appendLine("Metrolist Crash Report")
            appendLine("=".repeat(50))
            appendLine()
            appendLine("Manufacturer: ${Build.MANUFACTURER}")
            appendLine("Device: ${Build.MODEL}")
            appendLine("Android version: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("App version: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine()
            appendLine("=".repeat(50))
            appendLine("Stacktrace:")
            appendLine("=".repeat(50))
            appendLine()
            append(stackTrace)
        }
    }

    /** CrashActivity 가 도는 프로세스(AndroidManifest 의 android:process=":crash")인가 */
    private fun isCrashScreenProcess(): Boolean {
        val name =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                Application.getProcessName()
            } else {
                runCatching { File("/proc/self/cmdline").readText().substringBefore('\u0000') }.getOrNull()
            }
        return name?.endsWith(":crash") == true
    }

    companion object {
        const val EXTRA_CRASH_LOG = "crash_log"

        @Volatile
        private var appStarted = false

        /** Application.onCreate 를 끝까지 마쳤다 — 그 전의 오류는 '시작 실패'로 본다 */
        fun markAppStarted() {
            appStarted = true
        }

        fun install(context: Context) {
            val handler = CrashHandler(context.applicationContext)
            Thread.setDefaultUncaughtExceptionHandler(handler)
            Timber.d("CrashHandler installed")
        }
    }
}
