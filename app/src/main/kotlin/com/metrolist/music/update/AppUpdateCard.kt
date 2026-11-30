/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.update

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.metrolist.music.R
import com.metrolist.music.boot.PatchBoot
import com.metrolist.music.utils.Updater
import kotlinx.coroutines.delay
import java.util.Locale

/** 앱 업데이트 카드. 차량 설정 화면(AutomotiveSettingsActivity)과 앱 설정의 업데이트 화면에서 함께 쓴다. */
@Composable
fun AppUpdateCard(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val state by AppUpdater.state.collectAsState()
    val canInstallDirectly = remember { AppUpdater.canInstallDirectly(context) }
    var showNotes by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        if (state.phase == AppUpdater.Phase.IDLE) AppUpdater.check(context, force = false)
    }

    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        shape = RoundedCornerShape(16.dp),
    ) {
        Column(modifier = Modifier.padding(24.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    painter = painterResource(R.drawable.update),
                    contentDescription = null,
                    modifier = Modifier.size(40.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Spacer(modifier = Modifier.width(16.dp))
                Column {
                    Text("앱 업데이트", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
                    Spacer(modifier = Modifier.height(4.dp))
                    val patched = AppUpdater.runningPatch().isNotEmpty()
                    Text(
                        "지금 버전: ${ReleaseVersion.label(Updater.currentRelease)}" +
                            if (patched) " (앱 안 업데이트 · 설치본 ${ReleaseVersion.label(PatchBoot.baseRelease())})" else "",
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            val notes = remember(state.phase) { AppUpdater.patchNotes(context) }
            if (notes.isNotEmpty()) {
                Spacer(modifier = Modifier.height(12.dp))
                notes.forEach { Text("· $it", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }

            Spacer(modifier = Modifier.height(16.dp))

            val release = state.release
            val tag = release?.tagName.orEmpty()
            when (state.phase) {
                AppUpdater.Phase.IDLE, AppUpdater.Phase.CHECKING -> BusyRow("새 버전을 확인하고 있어요…")

                AppUpdater.Phase.UP_TO_DATE -> {
                    Text(
                        state.message ?: "✓ 최신 버전이에요${if (tag.isNotEmpty()) " (공개 최신 $tag)" else ""}",
                        fontSize = 16.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    OutlinedButton(onClick = { AppUpdater.check(context) }) { Text("다시 확인", fontSize = 15.sp) }
                }

                AppUpdater.Phase.AVAILABLE -> {
                    Text("새 버전 $tag${sizeLabel(state.totalBytes)}", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                    state.message?.let {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(it, fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    if (state.patchRejected) {
                        Text(
                            "이 버전은 전에 앱 안에서 적용했다가 시작이 잘 안 돼 이전 버전으로 되돌렸어요.",
                            fontSize = 14.sp,
                            color = Color(0xFFC62828),
                        )
                    }
                    Text(
                        when (state.mode) {
                            AppUpdater.Mode.PATCH -> "받아서 앱 안에서 적용해요(설치 필요 없음). 다음에 앱이 시작될 때 바뀌어요."
                            AppUpdater.Mode.UNSUPPORTED -> "이 버전은 앱을 새로 설치해야 해서 이 차에서는 받을 수 없어요."
                            else ->
                                if (canInstallDirectly) {
                                    "받은 뒤 바로 설치해요."
                                } else {
                                    "받은 뒤 차의 다운로드 폴더에 저장해요. 파일 관리자에서 눌러 설치하면 돼요(USB 필요 없음)."
                                }
                        },
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (state.mode != AppUpdater.Mode.PATCH && state.mode != AppUpdater.Mode.UNSUPPORTED) {
                        Text(
                            "정차 중에 진행해 주세요. 설치하면 음악이 잠시 멈추고 앱이 다시 시작돼요.",
                            fontSize = 14.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (state.mode != AppUpdater.Mode.UNSUPPORTED) {
                            Button(onClick = { AppUpdater.startUpdate(context) }) {
                                Text(if (state.patchRejected) "다시 시도" else "내려받기", fontSize = 15.sp)
                            }
                        }
                        if (release?.description?.isNotBlank() == true) {
                            TextButton(onClick = { showNotes = !showNotes }) { Text(if (showNotes) "변경 내용 닫기" else "변경 내용 보기", fontSize = 15.sp) }
                        }
                    }
                    if (showNotes && release != null) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(release.description.take(3000), fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }

                AppUpdater.Phase.DOWNLOADING -> {
                    val total = state.totalBytes
                    val fraction = if (total > 0) (state.downloadedBytes.toFloat() / total).coerceIn(0f, 1f) else 0f
                    if (total > 0) {
                        LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        if (total > 0) {
                            "$tag 받는 중 ${(fraction * 100).toInt()}% (${megabytes(state.downloadedBytes)} / ${megabytes(total)}MB)"
                        } else {
                            "$tag 받는 중 ${megabytes(state.downloadedBytes)}MB"
                        },
                        fontSize = 15.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    OutlinedButton(onClick = { AppUpdater.cancel() }) { Text("멈추기", fontSize = 15.sp) }
                }

                AppUpdater.Phase.VERIFYING -> BusyRow("받은 파일을 검사하고 있어요…")

                AppUpdater.Phase.INSTALLING -> {
                    // 설치는 보통 몇 초면 끝나 앱이 다시 시작된다 — 한참 결과가 없을 때만 다시 시도를 보인다
                    var stalled by remember { mutableStateOf(false) }
                    LaunchedEffect(Unit) {
                        delay(45_000L)
                        stalled = true
                    }
                    BusyRow(state.message ?: "설치하고 있어요…")
                    if (state.pendingConfirm != null || (stalled && !AppUpdater.isWorking())) {
                        Spacer(modifier = Modifier.height(12.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            if (state.pendingConfirm != null) {
                                Button(onClick = { AppUpdater.openPendingConfirm(context) }) { Text("설치 확인 창 열기", fontSize = 15.sp) }
                            }
                            OutlinedButton(onClick = { AppUpdater.startUpdate(context) }) { Text("다시 시도", fontSize = 15.sp) }
                        }
                    }
                }

                AppUpdater.Phase.SAVED -> {
                    Text("✓ $tag 를 다운로드 폴더에 저장했어요", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF2E7D32))
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        "1. 차 화면의 파일 관리자를 열어요\n" +
                            "2. ${state.savedLocation?.substringBeforeLast('/') ?: "Download/PTubeMusic"} 폴더로 가요\n" +
                            "3. ${state.savedLocation?.substringAfterLast('/') ?: state.asset?.name.orEmpty()} 를 누르고 '업데이트'를 눌러요",
                        fontSize = 15.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    val fileManager = remember { AppUpdater.fileManagerIntent(context) }
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (fileManager != null) {
                            Button(onClick = { runCatching { context.startActivity(fileManager) } }) { Text("파일 관리자 열기", fontSize = 15.sp) }
                        }
                        // 파일을 지웠거나 다른 곳에 옮겼으면 다시 확인해 새로 받게 한다
                        OutlinedButton(onClick = { AppUpdater.check(context) }) { Text("다시 확인", fontSize = 15.sp) }
                    }
                }

                AppUpdater.Phase.STAGED -> {
                    // release 가 없으면 [기본 설치본으로 되돌리기] 뒤의 적용 대기다
                    Text(
                        if (release != null) "✓ $tag 를 받아 뒀어요" else "기본 설치본으로 돌아가요",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFF2E7D32),
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        (state.message ?: "다음에 앱이 시작될 때(시동을 다시 켤 때) 적용돼요.") +
                            " 지금 바꾸려면 다시 시작을 눌러요 — 음악이 잠시 멈춰요.",
                        fontSize = 15.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Button(onClick = { AppUpdater.restartToApply(context) }) { Text("지금 다시 시작", fontSize = 15.sp) }
                }

                AppUpdater.Phase.FAILED -> {
                    Text(state.message ?: "업데이트하지 못했어요.", fontSize = 15.sp, color = Color(0xFFC62828))
                    Spacer(modifier = Modifier.height(12.dp))
                    Button(
                        onClick = {
                            if (state.release != null && state.asset != null) AppUpdater.startUpdate(context) else AppUpdater.check(context)
                        },
                    ) { Text("다시 시도", fontSize = 15.sp) }
                }
            }

            // 앱 안 업데이트로 받은 판이 다음 시작에도 올라갈 예정이면 설치본으로 돌아갈 길을 둔다 (돌고 있는 패치는 대기 판과 같다)
            val hasPatch = remember(state) { PatchBoot.pendingRelease(context).isNotEmpty() }
            if (hasPatch && state.phase != AppUpdater.Phase.DOWNLOADING && state.phase != AppUpdater.Phase.VERIFYING) {
                var confirm by remember { mutableStateOf(false) }
                Spacer(modifier = Modifier.height(12.dp))
                if (!confirm) {
                    TextButton(onClick = { confirm = true }) { Text("기본 설치본으로 되돌리기", fontSize = 14.sp) }
                } else {
                    Text(
                        "다음에 앱이 시작될 때 설치본 ${ReleaseVersion.label(PatchBoot.baseRelease())} 로 돌아가요. 되돌릴까요?",
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        TextButton(onClick = {
                            AppUpdater.revertToBase(context)
                            confirm = false
                        }) { Text("되돌리기", fontSize = 14.sp) }
                        TextButton(onClick = { confirm = false }) { Text("취소", fontSize = 14.sp) }
                    }
                }
            }
        }
    }
}

@Composable
private fun BusyRow(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.primary)
        Spacer(modifier = Modifier.width(12.dp))
        Text(text, fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun megabytes(bytes: Long): String = String.format(Locale.US, "%.0f", bytes / 1_048_576.0)

private fun sizeLabel(bytes: Long): String = if (bytes > 0) " (${megabytes(bytes)}MB)" else ""
