/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.automotive

import android.content.ClipData
import android.content.ClipboardManager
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
import androidx.compose.material3.Slider
import androidx.datastore.preferences.core.edit
import com.metrolist.music.constants.DEFAULT_DUCK_BOOST_DB
import com.metrolist.music.constants.DEFAULT_NAV_PROMPT_MODE
import com.metrolist.music.constants.DuckBoostDbKey
import com.metrolist.music.constants.NAV_PROMPT_MODE_AVOID
import com.metrolist.music.constants.NAV_PROMPT_MODE_BOOST
import com.metrolist.music.constants.NAV_PROMPT_MODE_OFF
import com.metrolist.music.constants.NavPromptModeKey
import com.metrolist.music.utils.dataStore
import com.metrolist.music.utils.get
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 설정 화면의 "오디오 진단" 카드. 정차 중에 원인 기록을 확인하고, 자가 덕킹 테스트를 돌리고,
 * 리포트를 내보낸다. 주행 중 표시는 미디어센터의 "소리 줄어듦 표시" 버튼으로 한다.
 */
@Composable
internal fun AudioDiagCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val enabled by AudioDiag.enabledFlow.collectAsState()
    var surround by remember { mutableStateOf(AudioDiag.surroundTag) }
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
        surround = AudioDiag.surroundTag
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
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AudioDiag.SURROUND_TAGS.forEach { tag ->
                    val onClick = {
                        surround = tag
                        AudioDiag.setSurroundTag(tag)
                        refreshSoon()
                    }
                    if (tag == surround) {
                        Button(onClick = onClick, modifier = Modifier.weight(1f).height(48.dp)) { Text(tag, fontSize = 14.sp) }
                    } else {
                        OutlinedButton(onClick = onClick, modifier = Modifier.weight(1f).height(48.dp)) { Text(tag, fontSize = 14.sp) }
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = {
                        AudioDiag.mark("설정 화면")
                        status = "표시했습니다 — 직전 구간을 분석합니다"
                        refreshSoon()
                    },
                    enabled = enabled,
                    modifier = Modifier.weight(1f).height(56.dp),
                ) { Text("방금 소리 줄었음", fontSize = 15.sp) }
                Button(
                    onClick = {
                        status = "자가 테스트 중 (내비 안내 방식 톤 약 2초)…"
                        AudioDiag.runSelfDuckTest(navigation = true) { message ->
                            scope.launch {
                                status = message
                                delay(2_000)
                                refresh()
                            }
                        }
                    },
                    enabled = enabled,
                    modifier = Modifier.weight(1f).height(56.dp),
                ) { Text("자가 테스트: 내비", fontSize = 15.sp) }
                Button(
                    onClick = {
                        status = "자가 테스트 중 (알림음 방식 톤 약 2초)…"
                        AudioDiag.runSelfDuckTest(navigation = false) { message ->
                            scope.launch {
                                status = message
                                delay(2_000)
                                refresh()
                            }
                        }
                    },
                    enabled = enabled,
                    modifier = Modifier.weight(1f).height(56.dp),
                ) { Text("자가 테스트: 알림음", fontSize = 15.sp) }
            }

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
                    "C: 차가 덕킹 신호 보냄 · D: 일시정지 · E: 앱 쪽 원인 · T: 자가 테스트 · R: 덕킹 회피 동작",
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
        }
    }
}

/**
 * 다른 앱 안내음(티맵 과속·단속 경고, 내비 음성)이 나와 차량이 음악을 줄일 때의 대응 방식.
 * 모드는 NavPromptModeKey, 보상량은 DuckBoostDbKey 에 저장되고 MusicService 가 바로 반영한다.
 */
@Composable
internal fun NavPromptModeCard(onSelectDuckBoost: (Int) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var mode by remember { mutableStateOf(context.dataStore.get(NavPromptModeKey, DEFAULT_NAV_PROMPT_MODE)) }
    var boost by remember { mutableStateOf(context.dataStore.get(DuckBoostDbKey, DEFAULT_DUCK_BOOST_DB).toFloat()) }
    val options =
        listOf(
            NAV_PROMPT_MODE_OFF to "차량 기본",
            NAV_PROMPT_MODE_BOOST to "볼륨 보상",
            NAV_PROMPT_MODE_AVOID to "덕킹 회피(실험)",
        )

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        shape = RoundedCornerShape(16.dp),
    ) {
        Column(modifier = Modifier.padding(24.dp)) {
            Text(
                text = "안내음(티맵 경고 등) 나올 때 음악",
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(modifier = Modifier.height(12.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                options.forEach { (value, label) ->
                    val onClick = {
                        mode = value
                        scope.launch { context.dataStore.edit { it[NavPromptModeKey] = value } }
                        Unit
                    }
                    if (value == mode) {
                        Button(onClick = onClick, modifier = Modifier.weight(1f).height(52.dp)) { Text(label, fontSize = 14.sp) }
                    } else {
                        OutlinedButton(onClick = onClick, modifier = Modifier.weight(1f).height(52.dp)) { Text(label, fontSize = 14.sp) }
                    }
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text =
                    when (mode) {
                        NAV_PROMPT_MODE_BOOST ->
                            "티맵 경고·내비 음성이 재생되는 동안 아래 값만큼 음악을 키워서 차량이 줄인 만큼 상쇄합니다. " +
                                "약 0.5초 늦게 걸리고, 원래 음량이 크면 피크가 눌려 소리가 탁해질 수 있습니다."
                        NAV_PROMPT_MODE_AVOID ->
                            "안내음이 나오는 동안 음악 앱이 오디오 우선권을 잠시 양보해 차량이 음악을 아예 줄이지 않게 합니다. " +
                                "음질 손실이 없지만, 차량 앰프가 이 신호와 무관하게 줄이면 효과가 없습니다(오디오 진단 'R' 기록으로 확인). " +
                                "통화·음성비서가 감지되면 평소처럼 일시정지합니다."
                        else -> "차량이 하는 대로 둡니다(안내음 동안 음악이 작아짐)."
                    },
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (mode == NAV_PROMPT_MODE_BOOST) {
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = "보상량: +${boost.toInt()} dB",
                    fontSize = 14.sp,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Slider(
                    value = boost,
                    onValueChange = { boost = it },
                    onValueChangeFinished = { onSelectDuckBoost(boost.toInt()) },
                    valueRange = 0f..20f,
                    steps = 19,
                )
            }
        }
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
