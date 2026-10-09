/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.automotive

import android.content.ClipData
import android.content.ClipboardManager
import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 설정 화면의 "오디오 진단" 카드. 정차 중에 원인 기록을 확인하고, 서라운드 인식 실험을 하고,
 * 리포트를 내보낸다. 주행 중 표시는 미디어센터의 "소리 줄어듦 표시" 버튼으로 한다.
 * 맞추기 신호(티맵 보정)는 NavCompCard 에 있다.
 */
@Composable
internal fun AudioDiagCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val enabled by AudioDiag.enabledFlow.collectAsState()
    var status by remember { mutableStateOf("") }
    val episodes = remember { mutableStateListOf<String>() }
    val events = remember { mutableStateListOf<String>() }
    var summary by remember { mutableStateOf("") }

    fun refresh() {
        summary = AudioDiag.summaryText()
        episodes.clear()
        episodes.addAll(AudioDiag.episodeTexts())
        events.clear()
        events.addAll(AudioDiag.recentEvents(200).asReversed())
    }

    fun refreshSoon() {
        scope.launch {
            delay(400)
            refresh()
        }
    }

    LaunchedEffect(Unit) {
        AudioDiag.init(context)
        delay(400)
        refresh()
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        shape = RoundedCornerShape(16.dp),
    ) {
        Column(modifier = Modifier.padding(24.dp)) {
            Text(
                text = "오디오 진단 — 경고음 때 소리 줄어듦",
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "켜 두면 경고음·안내음이 나올 때마다 원인 단서를 자동으로 기록합니다. " +
                    "주행 중에는 미디어 화면의 '소리 줄어듦 표시' 버튼(동승자) 또는 정차 후 아래 버튼으로 표시하세요. " +
                    "기록은 앱을 다시 켜도 남습니다.",
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(modifier = Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "진단 기록",
                    fontSize = 16.sp,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Switch(checked = enabled, onCheckedChange = { AudioDiag.setEnabled(it) })
            }

            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = "지금 차량의 서라운드 설정 (바꿀 때마다 여기도 맞춰 주세요)",
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(8.dp))
            SurroundTagSelector(onChanged = ::refreshSoon)

            Spacer(modifier = Modifier.height(12.dp))
            Button(
                onClick = {
                    AudioDiag.mark("설정 화면")
                    status = "표시했습니다 — 직전 구간을 분석합니다"
                    refreshSoon()
                },
                enabled = enabled,
                modifier = Modifier.fillMaxWidth().height(56.dp),
            ) { Text("방금 소리 줄었음", fontSize = 15.sp) }

            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = {
                        AudioDiag.requestSnapshot()
                        refreshSoon()
                    },
                    modifier = Modifier.weight(1f).height(48.dp),
                ) { Text("새로고침", fontSize = 14.sp) }
                OutlinedButton(
                    onClick = {
                        status =
                            runCatching {
                                val clipboard = context.getSystemService(ClipboardManager::class.java)
                                clipboard.setPrimaryClip(ClipData.newPlainText("PTube 오디오 진단", AudioDiag.buildReport()))
                                "리포트를 클립보드에 복사했습니다"
                            }.getOrElse { "복사 실패: ${it.message}" }
                    },
                    modifier = Modifier.weight(1f).height(48.dp),
                ) { Text("복사", fontSize = 14.sp) }
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            val result =
                                withContext(Dispatchers.IO) {
                                    runCatching { AudioDiag.exportToDownloads(context) }.getOrElse { "저장 실패: ${it.message}" }
                                }
                            status = "저장: $result"
                        }
                    },
                    modifier = Modifier.weight(1f).height(48.dp),
                ) { Text("파일 저장", fontSize = 14.sp) }
                OutlinedButton(
                    onClick = {
                        AudioDiag.clear()
                        status = "기록을 비웠습니다"
                        refreshSoon()
                    },
                    modifier = Modifier.weight(1f).height(48.dp),
                ) { Text("비우기", fontSize = 14.sp) }
            }

            if (AudioDiag.canUpload) {
                Spacer(modifier = Modifier.height(8.dp))
                Button(
                    onClick = {
                        status = "서버로 올리는 중…"
                        scope.launch {
                            status = withContext(Dispatchers.IO) { AudioDiag.uploadReport() }
                            refreshSoon()
                        }
                    },
                    modifier = Modifier.fillMaxWidth().height(56.dp),
                ) { Text("서버로 올리기 (진단 리포트 + 디버그 로그)", fontSize = 15.sp) }
            }

            if (status.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(text = status, fontSize = 13.sp, color = MaterialTheme.colorScheme.primary)
            }

            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = "판정 — A: 차량 내부에서 줄임(앱 감지 불가) · B: Android 안내음 감지(앱 보상 후보) · " +
                    "C: 차가 덕킹 신호 보냄 · D: 일시정지 · E: 앱 쪽 원인 · T: 맞추기 신호 · R: 덕킹 회피 동작",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (summary.isNotEmpty()) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = summary,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            LogBox(
                lines = episodes,
                emptyText = "아직 기록된 에피소드가 없습니다.",
                height = 320,
            )

            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = "최근 이벤트 (최신순)",
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(8.dp))
            LogBox(lines = events, emptyText = "이벤트 없음", height = 240)

            Spacer(modifier = Modifier.height(20.dp))
            SurroundProbeSection(onFinished = ::refreshSoon)
        }
    }
}

/**
 * 서라운드 인식 실험(실험용, 읽기만 함). 차량 설정에서 서라운드를 바꾸러 이 화면을 떠나도 계속 돌고,
 * 5분이 지나면 저절로 끝난다.
 */
@Composable
private fun SurroundProbeSection(onFinished: () -> Unit) {
    val context = LocalContext.current
    val probe by SurroundProbe.state.collectAsState()
    val result by SurroundProbe.result.collectAsState()
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }

    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { SurroundProbe.loadResult(context) } }
    LaunchedEffect(probe.running) {
        while (probe.running) {
            now = SystemClock.elapsedRealtime()
            delay(1_000)
        }
        onFinished()
    }

    Text(
        text = "서라운드 인식 실험 (실험용 · 값을 읽기만 함)",
        fontSize = 16.sp,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurface,
    )
    Spacer(modifier = Modifier.height(4.dp))
    Text(
        text = "차량 서라운드를 켜고 끌 때 앱이 볼 수 있는 값이 같이 바뀌는지 찾습니다. " +
            "① [실험 시작] → ② 차량 설정에서 서라운드를 끄거나 켤 때마다 바로 이 화면으로 돌아와 아래 표시 버튼을 누르기 " +
            "(3~4번 반복) → ③ [실험 끝]. 5분이 지나면 저절로 끝나고, 결과는 서버로 올리는 리포트에 들어갑니다.",
        fontSize = 13.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(modifier = Modifier.height(8.dp))
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            onClick = { SurroundProbe.start(context) },
            enabled = !probe.running,
            modifier = Modifier.weight(1f).height(52.dp),
        ) { Text("실험 시작", fontSize = 15.sp) }
        OutlinedButton(
            onClick = { SurroundProbe.stop() },
            enabled = probe.running,
            modifier = Modifier.weight(1f).height(52.dp),
        ) { Text("실험 끝", fontSize = 15.sp) }
    }
    Spacer(modifier = Modifier.height(8.dp))
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            onClick = { SurroundProbe.mark(surroundOn = false) },
            enabled = probe.running,
            modifier = Modifier.weight(1f).height(56.dp),
        ) { Text("방금 서라운드 끔", fontSize = 15.sp) }
        Button(
            onClick = { SurroundProbe.mark(surroundOn = true) },
            enabled = probe.running,
            modifier = Modifier.weight(1f).height(56.dp),
        ) { Text("방금 서라운드 켬", fontSize = 15.sp) }
    }
    val line =
        if (probe.running) {
            val elapsed = ((now - probe.startedAtElapsed) / 1000).coerceAtLeast(0)
            "실험 중 ${elapsed / 60}분 ${elapsed % 60}초 · 표시 ${probe.markers}개 · 바뀐 값 ${probe.liveChanges}건"
        } else {
            probe.status
        }
    if (line.isNotEmpty()) {
        Spacer(modifier = Modifier.height(6.dp))
        Text(text = line, fontSize = 13.sp, color = MaterialTheme.colorScheme.primary)
    }
    if (result.isNotEmpty()) {
        Spacer(modifier = Modifier.height(8.dp))
        LogBox(lines = result.lines(), emptyText = "", height = 220)
    }
}

@Composable
private fun LogBox(
    lines: List<String>,
    emptyText: String,
    height: Int,
) {
    Surface(
        modifier = Modifier.fillMaxWidth().height(height.dp),
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(8.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (lines.isEmpty()) {
                Text(text = emptyText, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                lines.forEach { line ->
                    Text(
                        text = line,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
    }
}
