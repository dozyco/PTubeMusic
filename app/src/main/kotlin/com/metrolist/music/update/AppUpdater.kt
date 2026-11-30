/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.update

import android.Manifest
import android.app.PendingIntent
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.content.pm.PackageInfoCompat
import com.metrolist.music.R
import com.metrolist.music.automotive.AutomotiveSettingsActivity
import com.metrolist.music.boot.PatchBoot
import com.metrolist.music.constants.CheckForUpdatesKey
import com.metrolist.music.constants.UpdateNotificationsEnabledKey
import com.metrolist.music.utils.ReleaseAsset
import com.metrolist.music.utils.ReleaseInfo
import com.metrolist.music.utils.Updater
import com.metrolist.music.utils.dataStore
import com.metrolist.music.utils.get
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * 앱 안 업데이트. GitHub 공개 릴리즈에서 새 판을 받는다. 길은 셋이다.
 * 1. **앱 안 패치**(설치 없음, boot/PatchBoot · [PatchStager]): 릴리즈에 이 설치본에 맞는 PTube.patch.<태그>.<부트>.bin 이
 *    있으면 받아서 검사하고 풀어 두었다가 다음 시작 때 올린다. 폴스타 P4.3.0(Android 15)은 사이드로드 설치를 막으므로 그 뒤엔 이것뿐이다.
 * 2. 설치를 허용받은 기기: 전체 APK 를 바로 설치한다(PackageInstaller).
 * 3. 그 밖(Android 14 이하): 전체 APK 를 파일 관리자가 보는 Download/PTubeMusic 에 저장한다 — 차의 파일 관리자에서 누르면
 *    그 앱이 설치 주체라 USB 설치와 똑같이 설치된다.
 *
 * 이후 릴리즈는 아래 약속을 지켜야 받을 수 있다: 저장소 dozyco/PTubeMusic, 태그 v<소수>(예: v0.173), 첨부 이름
 * PTubeMusic.test.<태그>.apk(전체) · PTube.patch.<태그>.<부트 해시 8자리>.bin(패치, gradlew ptubePatchGmsDebug), versionCode 150 이상, 같은 서명 키.
 */
object AppUpdater {
    enum class Phase { IDLE, CHECKING, UP_TO_DATE, AVAILABLE, DOWNLOADING, VERIFYING, INSTALLING, SAVED, STAGED, FAILED }

    /** 새 판을 어떻게 받나 */
    enum class Mode { NONE, PATCH, INSTALL, SAVE, UNSUPPORTED }

    data class State(
        val phase: Phase = Phase.IDLE,
        val release: ReleaseInfo? = null,
        val asset: ReleaseAsset? = null,
        val downloadedBytes: Long = 0L,
        val totalBytes: Long = 0L,
        val message: String? = null,
        val savedLocation: String? = null,
        // 시스템 설치 확인 창. 앱 화면이 안 보일 때는 백그라운드에서 띄울 수 없어 화면의 버튼으로 다시 연다.
        val pendingConfirm: Intent? = null,
        val mode: Mode = Mode.NONE,
        // 이 판의 패치가 예전에 시작하다 실패해 되돌린 적이 있다
        val patchRejected: Boolean = false,
    )

    private class PatchMissingException : IOException("patch asset not found")

    const val ACTION_INSTALL_STATUS = "com.metrolist.music.update.INSTALL_STATUS"
    private const val APK_MIME = "application/vnd.android.package-archive"
    private const val SAVE_FOLDER = "PTubeMusic"
    private const val USER_AGENT = "PTubeMusic-Updater"
    private const val PREFS = "app_update"
    private const val KEY_LAST_BACKGROUND_CHECK = "last_background_check"
    private const val KEY_NOTIFIED_TAG = "notified_tag"
    private const val BACKGROUND_CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000L
    private const val BACKGROUND_RETRY_AFTER_FAILURE_MS = 30 * 60 * 1000L
    private const val NOTIFICATION_ID = 1002
    private const val KEY_PATCH_NOTES = "patch_notes"
    private const val PATCH_NOTE_KEEP_MS = 7 * 24 * 60 * 60 * 1000L

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    @Volatile
    private var activeCall: Call? = null

    private val backgroundCheckRunning = java.util.concurrent.atomic.AtomicBoolean(false)

    // 받을 주소는 매번 302 로 새 서명 주소(약 40분 만료)를 주므로 리다이렉트는 직접 따라간다(Range 헤더 유지).
    private val http =
        OkHttpClient
            .Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(false)
            .build()

    fun canInstallDirectly(context: Context): Boolean =
        runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)

    fun isWorking(): Boolean = job?.isActive == true

    fun check(
        context: Context,
        force: Boolean = true,
    ) {
        if (job?.isActive == true) return
        val appContext = context.applicationContext
        job =
            scope.launch {
                _state.value = State(Phase.CHECKING)
                Updater
                    .checkForUpdate(forceRefresh = force)
                    .onSuccess { (release, hasUpdate) -> _state.value = stateFor(appContext, release, hasUpdate) }
                    .onFailure { _state.value = State(Phase.FAILED, message = "업데이트를 확인하지 못했어요 (${it.message})") }
            }
    }

    /**
     * 새 릴리즈를 어떻게 받을지. 이 설치본에 맞는 패치가 있으면 패치(이미 받아 뒀으면 적용 대기), 없으면 전체 APK —
     * 바로 설치 / 다운로드 폴더 저장(시동을 껐다 켜 이미 저장해 둔 것이 있으면 설치 안내) / Android 15 이상은 받을 길이 없다.
     */
    private fun stateFor(
        context: Context,
        release: ReleaseInfo?,
        hasUpdate: Boolean,
        skipPatch: Boolean = false,
    ): State {
        if (release == null || !hasUpdate) return State(Phase.UP_TO_DATE, release)
        val tag = release.tagName
        if (ReleaseVersion.compare(PatchBoot.pendingRelease(context), tag) == 0) return State(Phase.STAGED, release, mode = Mode.PATCH)
        val patch = if (skipPatch || !PatchStager.isSupported()) null else Updater.findPatchAsset(release)
        val rejected = patch != null && PatchBoot.isRejected(context, ReleaseVersion.parse(tag)?.toPlainString().orEmpty())
        if (patch != null && !rejected) return State(Phase.AVAILABLE, release, patch, totalBytes = patch.size, mode = Mode.PATCH)
        // 여기부터는 패치가 없거나, 있지만 시작하다 실패해 되돌린 판이다 — 설치할 수 있으면 설치, 아니면 패치를 다시 시도하게 둔다
        val retryPatch = patch?.let { State(Phase.AVAILABLE, release, it, totalBytes = it.size, mode = Mode.PATCH, patchRejected = true) }
        val apk = Updater.findApkAsset(release) ?: return retryPatch ?: State(Phase.UP_TO_DATE, release)
        return when {
            canInstallDirectly(context) -> State(Phase.AVAILABLE, release, apk, totalBytes = apk.size, mode = Mode.INSTALL, patchRejected = rejected)
            Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM -> {
                val savedName = savedDownloadName(context, apk)
                if (savedName != null) {
                    val location = "${Environment.DIRECTORY_DOWNLOADS}/$SAVE_FOLDER/$savedName"
                    State(Phase.SAVED, release, apk, totalBytes = apk.size, savedLocation = location, mode = Mode.SAVE)
                } else {
                    State(Phase.AVAILABLE, release, apk, totalBytes = apk.size, mode = Mode.SAVE, patchRejected = rejected)
                }
            }
            // Android 15 는 사이드로드 설치를 막는다
            else -> retryPatch ?: State(Phase.AVAILABLE, release, apk, totalBytes = apk.size, mode = Mode.UNSUPPORTED)
        }
    }

    /** 내려받기 → 검사 → 패치는 풀어 두기 / 전체 APK 는 (허용이 있으면) 바로 설치, (없으면) 다운로드 폴더에 저장. */
    fun startUpdate(context: Context) {
        val current = _state.value
        val release = current.release ?: return
        val asset = current.asset ?: return
        if (job?.isActive == true || current.mode == Mode.UNSUPPORTED) return
        val mode = current.mode
        val appContext = context.applicationContext
        if (mode == Mode.PATCH && current.patchRejected) PatchBoot.clearRejected(appContext) // 사용자가 다시 시도한다
        val paused = State(Phase.AVAILABLE, release, asset, totalBytes = asset.size, message = "받기를 멈췄어요. 다시 누르면 이어서 받아요.", mode = mode)
        _state.value = State(Phase.DOWNLOADING, release, asset, totalBytes = asset.size, mode = mode)
        job =
            scope.launch {
                try {
                    val file = download(appContext, release, asset)
                    _state.value = State(Phase.VERIFYING, release, asset, mode = mode)
                    val problem =
                        checkDownload(file, asset)
                            ?: if (mode == Mode.PATCH) PatchStager.stage(appContext, file, release.tagName) else verify(appContext, file)
                    if (problem != null) {
                        file.delete()
                        fail(release, asset, problem, mode)
                        return@launch
                    }
                    when (mode) {
                        Mode.PATCH -> {
                            file.delete()
                            _state.value = State(Phase.STAGED, release, asset, mode = mode)
                        }
                        Mode.INSTALL -> installDirect(appContext, file, release, asset)
                        else -> saveForFileManager(appContext, file, release, asset)
                    }
                } catch (e: CancellationException) {
                    _state.value = paused
                    throw e
                } catch (e: PatchMissingException) {
                    // 예비 경로로 짐작한 패치가 이 릴리즈엔 없다 — 전체 APK 로 받을 수 있는지 다시 본다
                    _state.value = stateFor(appContext, release, hasUpdate = true, skipPatch = true)
                } catch (e: Exception) {
                    if (!currentCoroutineContext().isActiveSafe()) {
                        _state.value = paused
                        return@launch
                    }
                    Timber.tag(TAG).w(e, "update failed")
                    fail(release, asset, "업데이트 중 문제가 생겼어요 (${e.message})", mode)
                }
            }
    }

    /** 받아 둔 패치를 적용하려고 앱을 다시 시작한다 (음악이 잠시 멈춘다). */
    fun restartToApply(context: Context) = AppRestart.restart(context)

    /** 다음 시작부터 설치본 그대로 쓴다 (앱 안 업데이트로 받은 판을 내려놓는다). */
    fun revertToBase(context: Context) {
        PatchBoot.deactivate(context.applicationContext)
        Timber.tag(TAG).i("patch deactivated by the user (running %s)", PatchBoot.runningRelease())
        // 받아 둔 판 없이 '적용 대기' — 다시 시작하면 설치본으로 뜬다
        _state.value = State(Phase.STAGED, message = "다음에 앱이 시작될 때 기본 설치본(${ReleaseVersion.label(PatchBoot.baseRelease())})으로 돌아가요.")
    }

    /** 앱 안 업데이트로 받은 판이 돌고 있나 */
    fun runningPatch(): String = PatchBoot.runningRelease()

    private fun kotlin.coroutines.CoroutineContext.isActiveSafe(): Boolean = this[Job]?.isActive != false

    /** 받기를 멈춘다. 연결이 멈춰 읽기에서 기다리는 중이어도 바로 끊는다. */
    fun cancel() {
        job?.cancel()
        activeCall?.cancel()
    }

    /** 설치 확인 창을 화면에서 다시 연다(앱 화면이 떠 있을 때는 막히지 않는다). */
    fun openPendingConfirm(context: Context) {
        val confirm = _state.value.pendingConfirm ?: return
        runCatching { context.startActivity(Intent(confirm).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { fail(_state.value.release, _state.value.asset, "설치 확인 창을 열지 못했어요 (${it.message})") }
    }

    private fun fail(
        release: ReleaseInfo?,
        asset: ReleaseAsset?,
        message: String,
        mode: Mode = _state.value.mode,
    ) {
        _state.value = State(Phase.FAILED, release, asset, totalBytes = asset?.size ?: 0L, message = message, mode = mode)
        Timber.tag(TAG).w("update failed: %s — %s", release?.tagName, message)
    }

    private fun updateDir(context: Context): File = File(context.noBackupFilesDir, "update").apply { mkdirs() }

    private suspend fun download(
        context: Context,
        release: ReleaseInfo,
        asset: ReleaseAsset,
    ): File {
        val dir = updateDir(context)
        val target = File(dir, asset.name)
        val part = File(dir, asset.name + ".part")
        dir.listFiles()?.filter { it != target && it != part }?.forEach { it.delete() }
        if (target.exists() && (asset.size <= 0 || target.length() == asset.size)) return target
        target.delete()
        // 차 LTE 는 받는 중에 끊길 수 있다 — 받은 만큼은 두고 이어받는다. 조금이라도 더 받았으면 다시 시도하고,
        // 연속 3번 한 바이트도 못 받으면 포기한다.
        var failuresWithoutProgress = 0
        while (true) {
            val before = part.length()
            try {
                downloadOnce(asset, part, release)
                break
            } catch (e: IOException) {
                if (e is PatchMissingException) throw e
                currentCoroutineContext().ensureActive()
                failuresWithoutProgress = if (part.length() > before) 1 else failuresWithoutProgress + 1
                if (failuresWithoutProgress >= 3) throw e
                Timber.tag(TAG).w(e, "download interrupted at ${part.length()} bytes, retrying")
                delay(2_000L * failuresWithoutProgress)
            }
        }
        if (!part.renameTo(target)) {
            part.copyTo(target, overwrite = true)
            part.delete()
        }
        return target
    }

    private suspend fun downloadOnce(
        asset: ReleaseAsset,
        part: File,
        release: ReleaseInfo,
    ) {
        if (asset.size > 0 && part.length() == asset.size) return
        val offset = if (part.exists()) part.length() else 0L
        openDownload(asset.downloadUrl, offset, guessed = asset.guessed && PatchStager.isPatchAssetName(asset.name)).use { response ->
            val append =
                when (response.code) {
                    206 -> true
                    200 -> false
                    416 -> {
                        if (asset.size > 0 && part.length() == asset.size) return
                        part.delete()
                        throw IOException("HTTP 416")
                    }
                    else -> throw IOException("HTTP ${response.code}")
                }
            val body = response.body ?: throw IOException("빈 응답")
            val start = if (append) offset else 0L
            val total =
                when {
                    asset.size > 0 -> asset.size
                    body.contentLength() >= 0 -> start + body.contentLength()
                    else -> -1L
                }
            var done = start
            var lastEmit = 0L
            FileOutputStream(part, append).use { out ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        done += n
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (now - lastEmit >= 250L) {
                            lastEmit = now
                            _state.value = State(Phase.DOWNLOADING, release, asset, done, total)
                        }
                    }
                }
            }
            _state.value = State(Phase.DOWNLOADING, release, asset, done, total)
            if (total > 0 && done != total) throw IOException("받다가 끊겼어요 ($done/$total)")
        }
    }

    /** 리다이렉트를 직접 따라가며 매번 Range 를 다시 붙인다(GitHub 는 302 로 만료되는 서명 주소를 준다). */
    private fun openDownload(
        url: String,
        offset: Long,
        guessed: Boolean,
    ): Response {
        var current = url
        repeat(5) {
            val request =
                Request
                    .Builder()
                    .url(current)
                    .header("User-Agent", USER_AGENT)
                    .apply { if (offset > 0) header("Range", "bytes=$offset-") }
                    .build()
            val call = http.newCall(request).also { activeCall = it }
            val response = call.execute()
            if (response.code == 404 && guessed) {
                response.close()
                throw PatchMissingException()
            }
            if (!response.isRedirect) return response
            val next = response.header("Location")?.let { response.request.url.resolve(it)?.toString() }
            response.close()
            current = next ?: throw IOException("받을 주소를 찾지 못했어요")
        }
        throw IOException("리다이렉트가 너무 많아요")
    }

    /** 받은 파일이 릴리즈에 올라간 그 파일인가(크기·SHA-256). 문제가 없으면 null, 있으면 사용자에게 보일 이유. */
    private fun checkDownload(
        file: File,
        asset: ReleaseAsset,
    ): String? {
        if (asset.size > 0 && file.length() != asset.size) return "받은 파일 크기가 맞지 않아요. 다시 받아 주세요."
        asset.sha256?.let { expected ->
            if (!sha256(file).equals(expected, ignoreCase = true)) return "받은 파일이 손상됐어요(지문 불일치). 다시 받아 주세요."
        }
        return null
    }

    /** 설치할 전체 APK 검사. 문제가 없으면 null, 있으면 사용자에게 보일 이유. */
    @Suppress("DEPRECATION") // 31/32 에서는 int 플래그 판을 쓴다
    private fun verify(
        context: Context,
        apk: File,
    ): String? {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val archive = pm.getPackageArchiveInfo(apk.absolutePath, flags) ?: return "설치 파일을 읽지 못했어요."
        if (archive.packageName != context.packageName) return "다른 앱의 설치 파일이에요 (${archive.packageName})."
        val installed = pm.getPackageInfo(context.packageName, flags)
        if (PackageInfoCompat.getLongVersionCode(archive) < PackageInfoCompat.getLongVersionCode(installed)) {
            return "지금보다 낮은 버전이라 설치할 수 없어요."
        }
        if (!sameSigner(pm, context.packageName, archive, installed)) return "서명이 달라서 이 앱 위에 설치할 수 없어요."
        return null
    }

    /**
     * 설치본과 같은 서명인가. 나중에 v3 서명으로 키를 바꾼 릴리즈도 받을 수 있게, 새 APK 의 서명 이력에 지금 설치본의
     * 인증서가 들어 있으면 통과시킨다(안드로이드도 같은 규칙으로 업데이트를 허용한다).
     */
    @Suppress("DEPRECATION")
    internal fun sameSigner(
        pm: PackageManager,
        packageName: String,
        archive: PackageInfo,
        installed: PackageInfo,
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            val archiveSigners = archive.signatures?.map { it.toCharsString() }?.toSet()
            return !archiveSigners.isNullOrEmpty() && archiveSigners == installed.signatures?.map { it.toCharsString() }?.toSet()
        }
        val info = archive.signingInfo ?: return false
        val candidates = if (info.hasMultipleSigners()) info.apkContentsSigners else info.signingCertificateHistory
        if (candidates.isNullOrEmpty()) return false
        val matches = { signature: android.content.pm.Signature ->
            pm.hasSigningCertificate(packageName, signature.toByteArray(), PackageManager.CERT_INPUT_RAW_X509)
        }
        return if (info.hasMultipleSigners()) candidates.all(matches) else candidates.any(matches)
    }

    private fun sha256(file: File): String =
        file.inputStream().use { input ->
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }

    private fun installDirect(
        context: Context,
        apk: File,
        release: ReleaseInfo,
        asset: ReleaseAsset,
    ) {
        _state.value = State(Phase.INSTALLING, release, asset, message = "설치하고 있어요. 확인 창이 뜨면 '업데이트'를 눌러 주세요. 설치되면 앱이 다시 시작돼요.")
        Timber.tag(TAG).i("installing %s directly", release.tagName)
        val installer = context.packageManager.packageInstaller
        installer.mySessions.forEach { runCatching { installer.abandonSession(it.sessionId) } }
        val params =
            PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(context.packageName)
                setSize(apk.length())
                setInstallReason(PackageManager.INSTALL_REASON_USER)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                }
            }
        val sessionId = installer.createSession(params)
        try {
            installer.openSession(sessionId).use { session ->
                session.openWrite("base.apk", 0, apk.length()).use { out ->
                    apk.inputStream().use { it.copyTo(out, 64 * 1024) }
                    session.fsync(out)
                }
                val intent = Intent(context, UpdateInstallReceiver::class.java).setAction(ACTION_INSTALL_STATUS)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
                session.commit(PendingIntent.getBroadcast(context, sessionId, intent, flags).intentSender)
            }
        } catch (e: Exception) {
            runCatching { installer.abandonSession(sessionId) }
            throw e
        }
    }

    /** [UpdateInstallReceiver] 가 받은 설치 결과. 자기 자신 업데이트가 성공하면 보통 이 결과가 오기 전에 프로세스가 끝난다. */
    internal fun onInstallStatus(
        context: Context,
        intent: Intent,
    ) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val detail = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        val current = _state.value
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java) ?: return
                _state.value =
                    current.copy(
                        phase = Phase.INSTALLING,
                        pendingConfirm = confirm,
                        message = "설치 확인 창에서 '업데이트'를 눌러 주세요. 창이 안 보이면 아래 버튼을 눌러요.",
                    )
                // 앱 화면이 안 보이면 안드로이드가 조용히 막는다 — 그때는 화면의 버튼으로 다시 연다
                runCatching { context.startActivity(Intent(confirm).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                _state.value = current.copy(phase = Phase.UP_TO_DATE, pendingConfirm = null, message = "설치했어요.")
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                _state.value = current.copy(phase = Phase.AVAILABLE, pendingConfirm = null, message = "설치를 취소했어요. 다시 누르면 설치해요.")
            }
            PackageInstaller.STATUS_FAILURE_BLOCKED, PackageInstaller.STATUS_FAILURE -> {
                // 정책이나 알 수 없는 이유로 막힘 — 파일 관리자 설치는 될 수 있으니 다운로드 폴더 저장으로 바꾼다
                Timber.tag(TAG).w("direct install blocked (status=%d %s), saving for the file manager", status, detail)
                val release = current.release
                val asset = current.asset
                val apk = asset?.let { File(updateDir(context), it.name) }
                if (release != null && asset != null && apk?.exists() == true) {
                    scope.launch {
                        runCatching { saveForFileManager(context.applicationContext, apk, release, asset) }
                            .onFailure { fail(release, asset, "설치하지 못했어요 ($detail)") }
                    }
                } else {
                    fail(release, asset, "설치하지 못했어요 ($detail)")
                }
            }
            else -> {
                // 서명 충돌·호환 안 됨·공간 부족 등은 파일 관리자로 설치해도 똑같이 실패한다
                val reason =
                    when (status) {
                        PackageInstaller.STATUS_FAILURE_CONFLICT -> "지금 설치된 앱과 맞지 않아 설치할 수 없어요"
                        PackageInstaller.STATUS_FAILURE_STORAGE -> "저장 공간이 부족해요. 공간을 비운 뒤 다시 시도해 주세요"
                        PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "이 차와 맞지 않는 설치 파일이에요"
                        PackageInstaller.STATUS_FAILURE_INVALID -> "설치 파일이 올바르지 않아요"
                        else -> "설치하지 못했어요"
                    }
                fail(current.release, current.asset, "$reason (status=$status ${detail.orEmpty()})")
            }
        }
    }

    private fun saveForFileManager(
        context: Context,
        apk: File,
        release: ReleaseInfo,
        asset: ReleaseAsset,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            fail(release, asset, "이 기기에서는 다운로드 폴더에 저장할 수 없어요.")
            return
        }
        val resolver = context.contentResolver
        deleteSavedApks(context, keepNewerThanCurrent = false)
        val values =
            ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, asset.name)
                put(MediaStore.Downloads.MIME_TYPE, APK_MIME)
                // 다운로드 폴더 맨 위에 두고 시스템 '다운로드' 목록에서 열면 이 앱이 설치 주체로 잡혀 막힌다 — 하위 폴더에 둔다
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$SAVE_FOLDER/")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IOException("다운로드 폴더에 저장하지 못했어요")
        try {
            resolver.openOutputStream(uri)?.use { out -> apk.inputStream().use { it.copyTo(out, 64 * 1024) } }
                ?: throw IOException("다운로드 폴더에 쓰지 못했어요")
            resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        apk.delete()
        // 같은 이름이 이미 있으면 'xxx (1).apk' 로 저장될 수 있어 실제 이름을 다시 읽는다
        val savedName =
            resolver.query(uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            } ?: asset.name
        val location = "${Environment.DIRECTORY_DOWNLOADS}/$SAVE_FOLDER/$savedName"
        _state.value = State(Phase.SAVED, release, asset, totalBytes = asset.size, savedLocation = location)
        Timber.tag(TAG).i("saved %s to %s", release.tagName, location)
    }

    /** Download/PTubeMusic 안에서 이 앱이 저장한 PTubeMusic APK 목록. 쓰다 만(임시 저장 중인) 항목도 지울 수 있게 함께 준다. */
    private fun querySavedApks(
        resolver: ContentResolver,
        block: (id: Long, name: String, size: Long, pending: Boolean) -> Unit,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val projection =
            arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME, MediaStore.Downloads.SIZE, MediaStore.Downloads.IS_PENDING)
        val selection = "${MediaStore.Downloads.RELATIVE_PATH}=? AND ${MediaStore.Downloads.DISPLAY_NAME} LIKE ?"
        val args = arrayOf("${Environment.DIRECTORY_DOWNLOADS}/$SAVE_FOLDER/", "PTubeMusic%.apk")
        val cursor: Cursor? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val query =
                    Bundle().apply {
                        putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                        putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args)
                        putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                    }
                resolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, projection, query, null)
            } else {
                resolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, projection, selection, args, null)
            }
        cursor?.use { while (it.moveToNext()) block(it.getLong(0), it.getString(1).orEmpty(), it.getLong(2), it.getInt(3) != 0) }
    }

    /** 저장본 이름(예: PTubeMusic.test.v0.173.apk, 'PTubeMusic.test.v0.173 (1).apk')에서 태그를 읽는다. */
    private fun tagOfSavedName(name: String): String = name.substringAfter("PTubeMusic.test.", "").substringBefore(".apk").substringBefore(" ")

    /**
     * 이 앱이 예전에 저장한 PTubeMusic APK 를 지운다(다른 앱이 만든 파일은 건드리지 않는다).
     * [keepNewerThanCurrent] 면 아직 설치하지 않은 더 새 릴리즈는 남긴다(시동을 껐다 켜도 다시 받지 않게).
     */
    private fun deleteSavedApks(
        context: Context,
        keepNewerThanCurrent: Boolean,
    ) {
        runCatching {
            val resolver = context.contentResolver
            querySavedApks(resolver) { id, name, _, _ ->
                if (keepNewerThanCurrent && ReleaseVersion.isNewer(tagOfSavedName(name), Updater.currentRelease)) return@querySavedApks
                val uri = Uri.withAppendedPath(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id.toString())
                runCatching { resolver.delete(uri, null, null) }
            }
        }
    }

    /** [asset] 를 이미 다운로드 폴더에 다 저장해 두었으면 그 이름(쓰다 만 것·크기가 다른 것은 아니다). */
    private fun savedDownloadName(
        context: Context,
        asset: ReleaseAsset,
    ): String? {
        var found: String? = null
        runCatching {
            querySavedApks(context.contentResolver) { _, name, size, pending ->
                val complete = !pending && (asset.size <= 0 || size == asset.size)
                if (found == null && complete && tagOfSavedName(name) == tagOfSavedName(asset.name)) found = name
            }
        }
        return found
    }

    /** 차의 파일 관리자(파일 앱)를 여는 인텐트. 선언한 앱이 없으면 null. */
    fun fileManagerIntent(context: Context): Intent? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_APP_FILES)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .takeIf { it.resolveActivity(context.packageManager) != null }
    }

    /**
     * 앱 안 업데이트 안전장치가 내린 결정(시작하다 실패해 되돌림 등). 화면에 보이고 7일 뒤 사라진다.
     * 한 줄 = "<시각ms> <내용>" (boot/PatchBoot.note). 오류 하나하나의 내용은 로그에만 남긴다.
     */
    fun patchNotes(context: Context): List<String> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val cutoff = System.currentTimeMillis() - PATCH_NOTE_KEEP_MS
        return prefs
            .getString(KEY_PATCH_NOTES, null)
            .orEmpty()
            .lines()
            .filter { line -> (line.substringBefore(' ').toLongOrNull() ?: 0L) >= cutoff && !line.contains(" 오류 종료: ") }
            .map { it.substringAfter(' ') }
    }

    private fun collectPatchNotes(context: Context) {
        val fresh = PatchBoot.takeNotes(context).lines().filter { it.isNotBlank() }
        if (fresh.isEmpty()) return
        fresh.forEach { Timber.tag(TAG).i("patch note: %s", it) }
        val decisions = fresh.filterNot { it.contains(" 오류 종료: ") }
        if (decisions.isEmpty()) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val kept = prefs.getString(KEY_PATCH_NOTES, null).orEmpty().lines().filter { it.isNotBlank() }
        prefs.edit().putString(KEY_PATCH_NOTES, (kept + decisions).takeLast(3).joinToString("\n")).apply()
    }

    /** 앱 시작 때: 이미 설치된 릴리즈의 받은 파일·저장 파일과 안 쓰는 패치 폴더를 지운다(더 새 릴리즈 저장본은 남긴다). */
    fun cleanup(context: Context) {
        val appContext = context.applicationContext
        scope.launch {
            runCatching {
                collectPatchNotes(appContext)
                PatchBoot.prune(appContext)
            }.onFailure { Timber.tag(TAG).w(it, "patch cleanup failed") }
            val dir = File(appContext.noBackupFilesDir, "update")
            dir.listFiles()?.forEach { file ->
                if (!ReleaseVersion.isNewer(tagOfSavedName(file.name.removeSuffix(".part")), Updater.currentRelease)) file.delete()
            }
            // 개발 빌드는 릴리즈 번호가 없어 무엇이 설치됐는지 모르므로 저장본을 건드리지 않는다
            if (ReleaseVersion.parse(Updater.currentRelease) != null) deleteSavedApks(appContext, keepNewerThanCurrent = true)
        }
    }

    /** 재생 서비스·앱 화면이 뜰 때: 6시간에 한 번만 확인하고, 새 릴리즈는 태그마다 한 번 알림을 띄운다. */
    fun maybeCheckInBackground(context: Context) {
        val appContext = context.applicationContext
        // 앱 화면과 재생 서비스가 거의 동시에 부를 수 있다 — 한 번만 확인하고 알림도 한 번만
        if (!backgroundCheckRunning.compareAndSet(false, true)) return
        scope.launch {
            try {
                checkInBackground(appContext)
            } finally {
                backgroundCheckRunning.set(false)
            }
        }
    }

    private suspend fun checkInBackground(appContext: Context) {
        if (!appContext.dataStore.get(CheckForUpdatesKey, true)) return
        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong(KEY_LAST_BACKGROUND_CHECK, 0L) in 0 until BACKGROUND_CHECK_INTERVAL_MS) return
        Updater
            .checkForUpdate(forceRefresh = false)
            .onSuccess { (release, hasUpdate) ->
                prefs.edit().putLong(KEY_LAST_BACKGROUND_CHECK, now).apply()
                if (release == null || !hasUpdate) return@onSuccess
                val fresh = stateFor(appContext, release, true)
                if (_state.value.phase in setOf(Phase.IDLE, Phase.UP_TO_DATE, Phase.FAILED)) _state.value = fresh
                if (!appContext.dataStore.get(UpdateNotificationsEnabledKey, true)) return@onSuccess
                // 받을 파일이 아직 안 붙은 릴리즈·이 차에서 받을 수 없는 릴리즈·이미 받아 둔 릴리즈는 알리지 않는다
                if (fresh.phase != Phase.AVAILABLE || fresh.mode == Mode.UNSUPPORTED) return@onSuccess
                if (prefs.getString(KEY_NOTIFIED_TAG, null) != release.tagName && notifyAvailable(appContext, release)) {
                    prefs.edit().putString(KEY_NOTIFIED_TAG, release.tagName).apply()
                }
            }.onFailure {
                // 시동 직후 통신이 아직 안 붙어 실패했으면 6시간이 아니라 30분 뒤에 다시 본다
                prefs.edit().putLong(KEY_LAST_BACKGROUND_CHECK, now - BACKGROUND_CHECK_INTERVAL_MS + BACKGROUND_RETRY_AFTER_FAILURE_MS).apply()
            }
    }

    /** 알림을 실제로 띄웠으면 true. */
    private fun notifyAvailable(
        context: Context,
        release: ReleaseInfo,
    ): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val open = Intent(context, AutomotiveSettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pending = PendingIntent.getActivity(context, NOTIFICATION_ID, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification =
            NotificationCompat
                .Builder(context, "updates")
                .setSmallIcon(R.drawable.update)
                .setContentTitle("PTubeMusic 새 버전 ${release.tagName}")
                .setContentText("PTubeMusic 설정에서 업데이트를 받을 수 있어요")
                .setContentIntent(pending)
                .setAutoCancel(true)
                .build()
        return runCatching { NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification) }.isSuccess
    }

    private const val TAG = "AppUpdater"
}
