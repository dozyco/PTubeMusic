/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.automotive

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.datastore.preferences.core.Preferences
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.metrolist.music.constants.AudioOffload
import com.metrolist.music.constants.CrossfadeEnabledKey
import com.metrolist.music.constants.DEFAULT_NAV_COMP_ENABLED
import com.metrolist.music.constants.NavCompEnabledKey
import com.metrolist.music.constants.NavExpMusicChannelKey
import com.metrolist.music.constants.NavExpSignalModeKey
import com.metrolist.music.playback.MusicOutputChannel
import com.metrolist.music.playback.NavExperimentConfig
import com.metrolist.music.playback.NavExperimentState
import com.metrolist.music.playback.NavSignalMode
import com.metrolist.music.playback.toNavExperimentConfig
import com.metrolist.music.utils.dataStore
import com.metrolist.music.utils.safeDataStoreEdit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

private const val MSG_NAV_COMP_FIRST = "먼저 위의 '티맵 소리 날 때 음악 크기 유지'를 끔으로 바꿔 주세요"
private const val MSG_OFFLOAD_FIRST = "먼저 플레이어 설정의 '오디오 오프로드'를 꺼 주세요"

/**
 * 오디오 오프로드가 실제로 켜지는 설정인지(크로스페이드가 켜져 있으면 서비스가 늘 끈다). 이때 재생 중에 음악 채널을
 * 바꾸면 오프로드 sink 가 재생 오류로 멈출 수 있어 카드에서 먼저 막는다(서비스도 오프로드가 풀린 뒤에 건다).
 */
private fun Preferences.offloadOn(): Boolean = (this[AudioOffload] ?: false) && !(this[CrossfadeEnabledKey] ?: false)

/**
 * 「묻힘 없애기 실험 (실험용)」 카드. 티맵 소리 때 음악을 줄이지 않고 경고음과 함께 들리게 할 수 있는지 차에서 시험한다.
 * ① 상시 내비 신호(NavSignalKeeper) ② 음악 출력 채널(MusicService 의 음악 usage), 「티맵식 경고음 시험」(NavProbe ②),
 * 질문 답(AudioDiag.onExperimentAnswer → 리포트). 값은 DataStore(NavExp*Key)에 저장되고 MusicService 가 바로 반영한다.
 * 티맵 보정과 함께 쓰지 않는다 — 보정이 켜져 있으면 기본값이 아닌 옵션은 받지 않는다(기본값으로 돌리기는 언제나 된다).
 */
@Composable
internal fun NavExperimentCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val initialPrefs = remember { runBlocking(Dispatchers.IO) { context.dataStore.data.first() } }
    val prefs by remember { context.dataStore.data }.collectAsState(initial = initialPrefs)
    val exp = prefs.toNavExperimentConfig()
    val navCompOn = prefs[NavCompEnabledKey] ?: DEFAULT_NAV_COMP_ENABLED
    val offloadOn = prefs.offloadOn()
    val probe by NavProbe.state.collectAsState()
    val keeperStatus by NavExperimentState.keeperStatus.collectAsState()
    val applied by NavExperimentState.applied.collectAsState()
    val surround by AudioDiag.surroundTagFlow.collectAsState()
    val lifecycleOwner = LocalLifecycleOwner.current
    val lifecycleState by lifecycleOwner.lifecycle.currentStateFlow.collectAsState()
    val visible = lifecycleState.isAtLeast(Lifecycle.State.STARTED)
    var notice by remember { mutableStateOf("") }
    var answerStatus by remember { mutableStateOf("") }
    var uploadStatus by remember { mutableStateOf("") }
    var musicOutput by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) { AudioDiag.init(context) }

    // 화면에 보이는 동안 2초마다 우리 음악이 실제로 나가는 장치를 읽는다(바뀌면 진단 이벤트로도 남김)
    LaunchedEffect(visible, exp.channel) {
        if (!visible) return@LaunchedEffect
        while (true) {
            val device = withContext(Dispatchers.IO) { AudioDiag.musicOutputDevices(exp.channel) }
            musicOutput = device
            if (device != null && AudioDiag.isMusicPlaying) AudioDiag.onMusicOutput(device, exp.channel.label)
            delay(2_000)
        }
    }

    // 티맵 보정을 켜면 시험 경고음을 멈춘다(보정이 경고음에 반응해 실험 결과가 섞인다)
    LaunchedEffect(navCompOn) {
        if (navCompOn && NavProbe.state.value.experiment) NavProbe.stop(NavProbe.MSG_STOPPED)
        if (!navCompOn) notice = ""
    }

    // 화면을 벗어나면 시험 경고음을 멈춘다. 실험 설정은 그대로 남는다(기본값으로 돌리기 전까지).
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) NavProbe.stop(NavProbe.MSG_LEFT_SCREEN) }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    /**
     * 저장된 값을 트랜잭션 안에서 읽어 바꾼다. 그 사이 티맵 보정이 켜졌으면 기본값이 아닌 쪽으로는, 오디오 오프로드가
     * 켜졌으면 미디어가 아닌 채널로는 바꾸지 않는다.
     */
    fun save(change: (NavExperimentConfig) -> NavExperimentConfig) {
        scope.launch {
            var refusal: String? = null
            context.safeDataStoreEdit { p ->
                val old = p.toNavExperimentConfig()
                val new = change(old)
                val leavesMedia = new.channel != old.channel && new.channel != MusicOutputChannel.MEDIA
                val turnsOn = (new.signal != old.signal && new.signal != NavSignalMode.OFF) || leavesMedia
                refusal =
                    when {
                        turnsOn && (p[NavCompEnabledKey] ?: DEFAULT_NAV_COMP_ENABLED) -> MSG_NAV_COMP_FIRST
                        leavesMedia && p.offloadOn() -> MSG_OFFLOAD_FIRST
                        else -> null
                    }
                if (refusal != null) return@safeDataStoreEdit
                if (new.signal == NavSignalMode.OFF) p.remove(NavExpSignalModeKey) else p[NavExpSignalModeKey] = new.signal.name
                if (new.channel == MusicOutputChannel.MEDIA) p.remove(NavExpMusicChannelKey) else p[NavExpMusicChannelKey] = new.channel.name
            }
            refusal?.let { notice = it }
        }
    }

    fun select(
        turnsOn: Boolean,
        leavesMedia: Boolean = false,
        change: (NavExperimentConfig) -> NavExperimentConfig,
    ) {
        val refusal =
            when {
                turnsOn && navCompOn -> MSG_NAV_COMP_FIRST
                leavesMedia && offloadOn -> MSG_OFFLOAD_FIRST
                else -> null
            }
        if (refusal != null) {
            notice = refusal
            return
        }
        notice = ""
        answerStatus = ""
        save(change)
    }

    fun answer(question: String, label: String) {
        val state =
            buildString {
                append(applied.label)
                // 누른 순간 상시 신호가 실제로 하던 일(설정과 다르게 동작 중이면 표시) — StateFlow 를 바로 읽는다
                if (applied.signal != NavSignalMode.OFF) {
                    append(", 신호 상태=${NavExperimentState.keeperStatus.value}")
                    if (NavExperimentState.keeperDegraded.value) append(" [주의: 설정과 다르게 동작 중]")
                }
                if (applied != exp) append(" (화면 설정 ${exp.label} 반영 전)")
                append(", 서라운드=$surround")
                if (navCompOn) append(", 티맵 보정 켬")
                if (!AudioDiag.isMusicPlaying) append(", 음악 재생 안 함")
                if (probe.running && probe.experiment) append(", 경고음 시험 중")
            }
        AudioDiag.onExperimentAnswer(question, label, state)
        answerStatus = "기록했습니다: $question → $label"
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        shape = RoundedCornerShape(16.dp),
    ) {
        Column(modifier = Modifier.padding(24.dp)) {
            Text(
                text = "묻힘 없애기 실험 (실험용)",
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(modifier = Modifier.height(4.dp))
            HintText(
                "티맵 소리 때 음악이 작아지지 않고 경고음과 함께 들리게 할 수 있는지 차에서 시험합니다. 차량 경고음은 그대로입니다. " +
                    "순서: 정차 중 음악 재생 → 옵션 하나 선택 → 질문 답 → 「티맵식 경고음 시험」 → 질문 답 → " +
                    "다른 옵션으로 반복 → 「서버로 올리기」.",
            )
            Spacer(modifier = Modifier.height(8.dp))
            Surface(color = MaterialTheme.colorScheme.errorContainer, shape = RoundedCornerShape(8.dp)) {
                Text(
                    text =
                        "상시 신호/채널 변경 중에는 차량 볼륨 휠이 음악이 아닌 내비게이션(티맵 안내) 볼륨을 바꿀 수 있습니다. " +
                            "「모두 기본값으로」는 볼륨을 되돌리지 않습니다. 실험이 끝나면 둘 다 기본값으로 돌리고, " +
                            "티맵이 안내할 때 휠로 안내 볼륨을 원래 크기로 맞춰 주세요.",
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(12.dp),
                )
            }
            if (navCompOn) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(text = MSG_NAV_COMP_FIRST, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
            } else if (notice.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(text = notice, fontSize = 14.sp, color = MaterialTheme.colorScheme.primary)
            }

            Spacer(modifier = Modifier.height(16.dp))
            SectionTitle("① 상시 내비 신호")
            HintText(
                "음악이 재생되는 동안 내비 채널을 계속 켜 둡니다. '무음 재생'은 소리 없는 내비 소리를 계속 틀고, " +
                    "'우선권'은 내비 오디오 우선권을 계속 쥡니다(티맵이 가져가도 다투지 않고, 음악은 멈추지 않습니다).",
            )
            Spacer(modifier = Modifier.height(8.dp))
            ChoiceRow(
                options = NavSignalMode.entries.map { it to it.label },
                selected = exp.signal,
                height = 52,
                onSelect = { mode ->
                    if (mode != exp.signal) select(turnsOn = mode != NavSignalMode.OFF) { it.copy(signal = mode) }
                },
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(text = "지금: $keeperStatus", fontSize = 14.sp, color = MaterialTheme.colorScheme.primary)

            Spacer(modifier = Modifier.height(16.dp))
            SectionTitle("② 음악 출력 채널")
            HintText("음악을 다른 차량 채널로 내보냅니다(앱의 오디오 우선권은 미디어 그대로). 바꿀 때 소리가 잠깐 끊길 수 있습니다.")
            Spacer(modifier = Modifier.height(8.dp))
            ChoiceRow(
                options = MusicOutputChannel.entries.map { it to it.optionLabel },
                selected = exp.channel,
                height = 52,
                onSelect = { channel ->
                    if (channel != exp.channel) {
                        val leavesMedia = channel != MusicOutputChannel.MEDIA
                        select(turnsOn = leavesMedia, leavesMedia = leavesMedia) { it.copy(channel = channel) }
                    }
                },
            )
            if (offloadOn && exp.channel == MusicOutputChannel.MEDIA) {
                Spacer(modifier = Modifier.height(6.dp))
                HintText("오디오 오프로드가 켜져 있어 다른 채널은 고를 수 없습니다. $MSG_OFFLOAD_FIRST.")
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "지금 음악 출력: ${musicOutput ?: "확인 안 됨 (음악이 재생 중일 때 보입니다)"}",
                fontSize = 14.sp,
                color = MaterialTheme.colorScheme.primary,
            )

            Spacer(modifier = Modifier.height(16.dp))
            SectionTitle("티맵식 경고음 시험")
            HintText("티맵 단속 경고와 같은 간격의 경고음을 되풀이합니다(멈춤을 누르거나 3분이 지나면 멈춤). 티맵 경로 안내를 끈 상태에서 하세요.")
            Spacer(modifier = Modifier.height(8.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        if (navCompOn) {
                            notice = MSG_NAV_COMP_FIRST
                        } else {
                            answerStatus = ""
                            NavProbe.start(context, NavProbe.Kind.BEEPS, experiment = true)
                        }
                    },
                    enabled = !probe.running,
                    modifier = Modifier.weight(1f).height(56.dp),
                ) { Text("티맵식 경고음 시험", fontSize = 15.sp) }
                OutlinedButton(
                    onClick = { NavProbe.stop(NavProbe.MSG_STOPPED) },
                    enabled = probe.running && probe.experiment,
                    modifier = Modifier.weight(0.6f).height(56.dp),
                ) { Text("멈춤", fontSize = 15.sp) }
            }
            if (probe.experiment) {
                val live =
                    when {
                        probe.running && probe.inSignal -> "● 경고음 중 (${probe.cycle}회째)"
                        probe.running -> "쉬는 중 (${probe.cycle}회째)"
                        else -> probe.message
                    }
                if (live.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(text = live, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
            SectionTitle("질문 — 들은 대로 답해 주세요(답은 리포트에 지금 설정과 함께 남습니다)")
            val qa = "QA 신호/채널을 바꾼 직후, 평소 음악 크기가"
            Question(qa)
            AnswerRow("작아짐" to { answer(qa, "작아짐") }, "그대로" to { answer(qa, "그대로") }, "커짐" to { answer(qa, "커짐") })
            val qb = "QB 티맵식 경고음(또는 실제 티맵 소리) 동안 음악이"
            Question(qb)
            AnswerRow("작아짐" to { answer(qb, "작아짐") }, "그대로" to { answer(qb, "그대로") }, "커짐" to { answer(qb, "커짐") })
            val qc = "QC 핸들 휠로 볼륨을 한 칸 바꿨을 때 화면에 뜬 볼륨 이름"
            Question(qc)
            HintText("답한 뒤 휠을 반대로 한 칸 돌려 원래 볼륨으로 되돌려 주세요.")
            AnswerRow("미디어" to { answer(qc, "미디어") }, "내비게이션" to { answer(qc, "내비게이션") }, "기타" to { answer(qc, "기타") })
            val qd = "QD 음질·서라운드 느낌"
            Question(qd)
            AnswerRow("그대로" to { answer(qd, "그대로") }, "나빠짐" to { answer(qd, "나빠짐") })
            if (answerStatus.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(text = answerStatus, fontSize = 14.sp, color = MaterialTheme.colorScheme.primary)
            }

            Spacer(modifier = Modifier.height(16.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        if (probe.experiment) NavProbe.stop(NavProbe.MSG_STOPPED)
                        notice = ""
                        answerStatus =
                            "모두 기본값으로 돌렸습니다. 실험 중 핸들 휠로 바꾼 것은 내비게이션 볼륨입니다 — " +
                            "티맵 안내 볼륨이 작아졌으면 티맵이 말할 때 휠로 다시 올려 주세요."
                        save { NavExperimentConfig() }
                    },
                    modifier = Modifier.weight(1f).height(56.dp),
                ) { Text("모두 기본값으로", fontSize = 15.sp) }
                if (AudioDiag.canUpload) {
                    Button(
                        onClick = {
                            uploadStatus = "서버로 올리는 중…"
                            scope.launch { uploadStatus = withContext(Dispatchers.IO) { AudioDiag.uploadReport() } }
                        },
                        modifier = Modifier.weight(1f).height(56.dp),
                    ) { Text("서버로 올리기", fontSize = 15.sp) }
                }
            }
            if (uploadStatus.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(text = uploadStatus, fontSize = 13.sp, color = MaterialTheme.colorScheme.primary)
            }
        }
    }
}
