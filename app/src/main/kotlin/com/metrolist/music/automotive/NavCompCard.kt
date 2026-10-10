/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.automotive

import android.os.Build
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.metrolist.music.constants.DEFAULT_NAV_COMP_ATTACK_DELAY_MS
import com.metrolist.music.constants.DEFAULT_NAV_COMP_ATTACK_MS
import com.metrolist.music.constants.DEFAULT_NAV_COMP_DEPTH_DB
import com.metrolist.music.constants.DEFAULT_NAV_COMP_HOLD_MS
import com.metrolist.music.constants.DEFAULT_NAV_COMP_RELEASE_MS
import com.metrolist.music.constants.NavCompAttackDelayMsKey
import com.metrolist.music.constants.NavCompAttackMsKey
import com.metrolist.music.constants.NavCompCalibFingerprintKey
import com.metrolist.music.constants.NavCompDepthDbKey
import com.metrolist.music.constants.NavCompEnabledKey
import com.metrolist.music.constants.NavCompHoldMsKey
import com.metrolist.music.constants.NavCompReleaseMsKey
import com.metrolist.music.playback.NavCompConfig
import com.metrolist.music.playback.NavCompState
import com.metrolist.music.playback.toNavCompConfig
import com.metrolist.music.playback.toNavExperimentConfig
import com.metrolist.music.utils.dataStore
import com.metrolist.music.utils.safeDataStoreEdit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt

/**
 * 「티맵 소리 날 때 음악 크기 유지」 카드. 티맵 보정 켜기/끄기, 맞추기 신호와 질문, 세부 값, 서라운드 표시.
 * 값은 DataStore(NavComp*Key)에 저장되고 MusicService 가 바로 반영한다.
 */
@Composable
internal fun NavCompCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val initialPrefs = remember { runBlocking(Dispatchers.IO) { context.dataStore.data.first() } }
    val prefs by remember { context.dataStore.data }.collectAsState(initial = initialPrefs)
    val cfg = prefs.toNavCompConfig()
    // 묻힘 없애기 실험 중이면 보정은 올리지 않으므로 켜기·맞추기를 막는다
    val experimentActive = prefs.toNavExperimentConfig().active
    val calibFingerprint = prefs[NavCompCalibFingerprintKey]
    val probe by NavProbe.state.collectAsState()
    val bypass by NavCompState.bypass.collectAsState()
    val surround by AudioDiag.surroundTagFlow.collectAsState()
    var confirmEnable by remember { mutableStateOf<Boolean?>(null) }
    var answerStatus by remember { mutableStateOf("") }
    // ① 무음 신호에 차가 음악을 줄이는지(Q0 답). null 이면 아직 답하지 않음.
    var silentDucks by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var showDetails by remember { mutableStateOf(false) }
    var enableBlocked by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { AudioDiag.init(context) }

    // '끔'이면 올리지 않으므로 맞추기 답이 적용되지 않은 곡선을 기준으로 값을 바꾸게 된다 — 맞추기를 막는다
    // (실험 카드의 「티맵식 경고음 시험」은 서라운드 표시와 무관하므로 그대로 둔다)
    LaunchedEffect(surround) {
        if (surround == AudioDiag.SURROUND_OFF) {
            if (!NavProbe.state.value.experiment) NavProbe.stop(NavProbe.MSG_SURROUND_OFF)
            NavCompState.bypass.value = false
        }
    }
    LaunchedEffect(experimentActive) { if (!experimentActive) enableBlocked = false }

    // 화면을 벗어나면(차량 설정으로 가는 것 포함) 신호를 멈추고 「비교」를 푼다
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val leave = {
            NavProbe.stop(NavProbe.MSG_LEFT_SCREEN)
            NavCompState.bypass.value = false
        }
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) leave() }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            leave()
        }
    }

    /**
     * 저장된 값을 DataStore 트랜잭션 안에서 읽어 [change] 를 적용하고, 바뀐 키만 쓴다. 화면에 잡힌 cfg 는
     * 이전 그림의 값일 수 있어(빠른 연속 답) 그것으로 덮어쓰면 앞의 변경이 사라진다.
     */
    fun save(
        calibrated: Boolean = false,
        onCommitted: (old: NavCompConfig, new: NavCompConfig) -> Unit = { _, _ -> },
        change: (NavCompConfig) -> NavCompConfig,
    ) {
        scope.launch {
            var result: Pair<NavCompConfig, NavCompConfig>? = null
            val ok =
                context.safeDataStoreEdit { p ->
                    val old = p.toNavCompConfig()
                    val new = change(old).coerced()
                    if (new.enabled != old.enabled) p[NavCompEnabledKey] = new.enabled
                    if (new.depthDb != old.depthDb) p[NavCompDepthDbKey] = new.depthDb
                    if (new.attackDelayMs != old.attackDelayMs) p[NavCompAttackDelayMsKey] = new.attackDelayMs
                    if (new.attackMs != old.attackMs) p[NavCompAttackMsKey] = new.attackMs
                    if (new.holdMs != old.holdMs) p[NavCompHoldMsKey] = new.holdMs
                    if (new.releaseMs != old.releaseMs) p[NavCompReleaseMsKey] = new.releaseMs
                    if (calibrated) p[NavCompCalibFingerprintKey] = Build.FINGERPRINT
                    result = old to new
                }
            if (ok) result?.let { (old, new) -> onCommitted(old, new) }
        }
    }

    fun answer(
        question: String,
        label: String,
        change: (NavCompConfig) -> NavCompConfig,
        status: (old: NavCompConfig, new: NavCompConfig) -> String,
    ) {
        // 그리는 사이에 '끔'으로 바뀌었으면 답을 버린다(올리지 않는 상태에서 나온 답)
        if (AudioDiag.surroundTag == AudioDiag.SURROUND_OFF) return
        save(
            calibrated = true,
            onCommitted = { old, new ->
                AudioDiag.onCalibrationAnswer(question, label, new.label)
                answerStatus = status(old, new)
            },
            change = change,
        )
    }

    when (confirmEnable) {
        true ->
            ConfirmDialog(
                title = "티맵 보정 켜기",
                body = "켜면 음악이 0.5초에 걸쳐 ${cfg.depthDb}dB 작아집니다. 차량 볼륨을 올려 평소 크기로 맞춰 주세요. " +
                    "20초쯤 들어 보고 음악이 저절로 다시 커지거나 작아지면 끄고 리포트를 보내 주세요.",
                confirmLabel = "켜기",
                onConfirm = {
                    scope.launch {
                        // 실험 카드의 「티맵식 경고음 시험」이 돌고 있으면 트랙을 놓을 때까지 기다린 뒤 켠다. 켜는 순간 만들어지는
                        // 감시기는 (실험 기본값일 때) 우리 표식 트랙도 내비 안내로 세므로 보정이 올라간다.
                        if (NavProbe.state.value.let { it.running && it.experiment }) {
                            NavProbe.stop(NavProbe.MSG_STOPPED)
                            withTimeoutOrNull(1_000) { NavProbe.state.first { !it.running } }
                        }
                        save { it.copy(enabled = true) }
                    }
                },
                onDismiss = { confirmEnable = null },
            )

        false ->
            ConfirmDialog(
                title = "티맵 보정 끄기",
                body = "끄면 음악이 2초에 걸쳐 ${cfg.depthDb}dB 커집니다. 차량 볼륨을 먼저 그만큼 낮춰 주세요.",
                confirmLabel = "끄기",
                onConfirm = {
                    NavProbe.stop(NavProbe.MSG_STOPPED)
                    NavCompState.bypass.value = false
                    save { it.copy(enabled = false) }
                },
                onDismiss = { confirmEnable = null },
            )

        null -> Unit
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        shape = RoundedCornerShape(16.dp),
    ) {
        Column(modifier = Modifier.padding(24.dp)) {
            Text(
                text = "티맵 소리 날 때 음악 크기 유지",
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(modifier = Modifier.height(4.dp))
            HintText(
                "차는 티맵 소리(안내 음성·경고음·알림)가 나는 동안 음악을 줄입니다. 이 기능은 줄어든 만큼을 앱이 되돌립니다. " +
                    "차량 경고음(안전벨트·주차 센서 등)과 다른 앱 알림에는 반응하지 않습니다.",
            )

            Spacer(modifier = Modifier.height(12.dp))
            ChoiceRow(
                options = listOf(false to "끔 (차량 기본)", true to "켬 (티맵 보정)"),
                selected = cfg.enabled,
                height = 52,
                onSelect = { enable ->
                    when {
                        enable == cfg.enabled -> Unit
                        enable && experimentActive -> enableBlocked = true
                        else -> confirmEnable = enable
                    }
                },
            )
            if (experimentActive) {
                Spacer(modifier = Modifier.height(8.dp))
                Surface(color = MaterialTheme.colorScheme.errorContainer, shape = RoundedCornerShape(8.dp)) {
                    Text(
                        text =
                            (if (enableBlocked) "켤 수 없습니다. " else "") +
                                "아래 '묻힘 없애기 실험'이 켜져 있어 티맵 보정은 올리지 않습니다(평소 크기는 그대로). " +
                                "실험을 '모두 기본값으로' 돌린 뒤 쓰세요.",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            HintText(
                if (cfg.enabled) {
                    "평소 음악을 ${cfg.depthDb}dB 낮춰 두었다가, 티맵 소리가 나는 순간 바로 ${cfg.depthDb}dB 올립니다. " +
                        "차량 볼륨을 한 번 올려 평소 크기로 맞춰 두세요(앱의 '기본 음량 부스트'로 올리지 마세요). " +
                        "라디오·블루투스 등 다른 음원은 올린 만큼 커집니다."
                } else {
                    "차가 하는 대로 둡니다. 티맵 소리 동안 음악이 작아집니다."
                },
            )

            if (calibFingerprint != null && calibFingerprint != Build.FINGERPRINT) {
                Spacer(modifier = Modifier.height(12.dp))
                Surface(color = MaterialTheme.colorScheme.errorContainer, shape = RoundedCornerShape(8.dp)) {
                    Text(
                        text = "차량 소프트웨어가 바뀌었습니다. 아래 '맞추기'를 다시 해 주세요(지금 값은 그대로 씁니다).",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
            SectionTitle("차량 서라운드 설정")
            HintText(
                "서라운드를 끄면 차가 음악을 줄이지 않으므로 '끔'으로 바꿔 주세요. " +
                    "'끔'이면 티맵 소리 때 음악을 올리지 않습니다(평소 크기는 그대로).",
            )
            Spacer(modifier = Modifier.height(8.dp))
            SurroundTagSelector()
            if (cfg.enabled && surround == AudioDiag.SURROUND_OFF) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "지금 '끔'으로 표시돼 있어 티맵 소리 때 음악을 올리지 않습니다.",
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            Spacer(modifier = Modifier.height(16.dp))
            when {
                !cfg.enabled -> HintText("'맞추기'는 켬 상태에서 할 수 있습니다.")

                experimentActive -> HintText("묻힘 없애기 실험 중에는 맞출 수 없습니다. 실험을 모두 기본값으로 돌려 주세요.")

                surround == AudioDiag.SURROUND_OFF ->
                    HintText("서라운드가 '끔'으로 표시돼 있어 맞출 수 없습니다. 차량 서라운드가 켜져 있으면 위에서 표시를 바꿔 주세요.")

                else ->
                    CalibrationSection(
                        cfg = cfg,
                        probe = probe,
                        bypass = bypass,
                        answerStatus = answerStatus,
                        silentDucks = silentDucks,
                        onSilentResult = { silentDucks = it },
                        onStart = { kind ->
                            answerStatus = ""
                            NavProbe.start(context, kind)
                        },
                        onAnswer = ::answer,
                    )
            }

            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = if (showDetails) "세부 조정 ▾" else "세부 조정 ▸",
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.fillMaxWidth().clickable { showDetails = !showDetails }.padding(vertical = 8.dp),
            )
            if (showDetails) {
                StepSlider(
                    label = { "보정 깊이: $it dB" },
                    value = cfg.depthDb,
                    range = NavCompConfig.DEPTH_RANGE,
                    step = 1,
                    onDone = { value -> save { it.copy(depthDb = value) } },
                )
                StepSlider(
                    label = { "끝난 뒤 유지: $it ms" },
                    value = cfg.holdMs,
                    range = NavCompConfig.HOLD_RANGE,
                    step = 50,
                    onDone = { value -> save { it.copy(holdMs = value) } },
                )
                StepSlider(
                    label = { "되돌리는 시간: $it ms" },
                    value = cfg.releaseMs,
                    range = NavCompConfig.RELEASE_RANGE,
                    step = 50,
                    onDone = { value -> save { it.copy(releaseMs = value) } },
                )
                StepSlider(
                    label = { "시작 지연: $it ms" },
                    value = cfg.attackDelayMs,
                    range = NavCompConfig.ATTACK_DELAY_RANGE,
                    step = 10,
                    onDone = { value -> save { it.copy(attackDelayMs = value) } },
                )
                StepSlider(
                    label = { "올리는 시간: $it ms" },
                    value = cfg.attackMs,
                    range = NavCompConfig.ATTACK_RANGE,
                    step = 10,
                    onDone = { value -> save { it.copy(attackMs = value) } },
                )
                OutlinedButton(
                    onClick = {
                        save {
                            it.copy(
                                depthDb = DEFAULT_NAV_COMP_DEPTH_DB,
                                attackDelayMs = DEFAULT_NAV_COMP_ATTACK_DELAY_MS,
                                attackMs = DEFAULT_NAV_COMP_ATTACK_MS,
                                holdMs = DEFAULT_NAV_COMP_HOLD_MS,
                                releaseMs = DEFAULT_NAV_COMP_RELEASE_MS,
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                ) { Text("기본값으로", fontSize = 14.sp) }
            }

            Spacer(modifier = Modifier.height(12.dp))
            HintText(
                "티맵 소리 자체의 크기는 앱이 바꿀 수 없습니다. 티맵 안내가 나오는 동안 볼륨 노브를 돌리면 안내 소리 크기가 바뀝니다" +
                    "(또는 차량 설정 › 사운드 설정 › 볼륨 › 내비게이션). 차량 경고음 크기는 그대로입니다.",
            )
        }
    }
}

@Composable
private fun CalibrationSection(
    cfg: NavCompConfig,
    probe: NavProbe.State,
    bypass: Boolean,
    answerStatus: String,
    silentDucks: Boolean?,
    onSilentResult: (Boolean) -> Unit,
    onStart: (NavProbe.Kind) -> Unit,
    onAnswer: (
        question: String,
        label: String,
        change: (NavCompConfig) -> NavCompConfig,
        status: (old: NavCompConfig, new: NavCompConfig) -> String,
    ) -> Unit,
) {
    SectionTitle("맞추기 — 정차 중, 음악 재생 중, 티맵 경로 안내를 끈 상태에서")
    Spacer(modifier = Modifier.height(8.dp))
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            onClick = { onStart(NavProbe.Kind.SILENT) },
            enabled = !probe.running,
            modifier = Modifier.weight(1f).height(56.dp),
        ) { Text("① 무음 신호 반복", fontSize = 15.sp) }
        Button(
            onClick = { onStart(NavProbe.Kind.BEEPS) },
            enabled = !probe.running,
            modifier = Modifier.weight(1f).height(56.dp),
        ) { Text("② 티맵식 경고음 반복", fontSize = 15.sp) }
        OutlinedButton(
            onClick = { NavProbe.stop(NavProbe.MSG_STOPPED) },
            enabled = probe.running,
            modifier = Modifier.weight(0.6f).height(56.dp),
        ) { Text("멈춤", fontSize = 15.sp) }
    }
    Spacer(modifier = Modifier.height(8.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = "비교: 보정 잠시 끄기",
            fontSize = 15.sp,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        Switch(checked = bypass, onCheckedChange = { NavCompState.bypass.value = it })
    }
    val live =
        when {
            probe.running && probe.inSignal -> "● 신호 중 (${probe.cycle}회째)"
            probe.running -> "쉬는 중 (${probe.cycle}회째)"
            else -> probe.message
        }
    if (live.isNotEmpty()) {
        Text(text = live, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
    }
    Spacer(modifier = Modifier.height(4.dp))
    HintText("신호가 나오는 동안에는 볼륨 노브를 돌리지 마세요(내비 음량이 바뀔 수 있음). 쉬는 동안에만 돌리세요.")
    HintText("지금 값: 깊이 ${cfg.depthDb}dB · 유지 ${cfg.holdMs}ms · 되돌림 ${cfg.releaseMs}ms")

    // 답은 모두 저장된 값에 대한 상대 변경이다(연속으로 눌러도 앞의 답이 사라지지 않는다)
    val keep: (NavCompConfig) -> NavCompConfig = { it }
    val silentNoDuck = "이 차는 소리 없는 신호에는 음악을 줄이지 않습니다. ② 티맵식 경고음으로 맞추세요."
    if (probe.running) {
        val beeps = probe.kind == NavProbe.Kind.BEEPS
        if (bypass) {
            if (probe.kind == NavProbe.Kind.SILENT) {
                val question = "Q0 보정 끈 채 ① 신호 동안 음악"
                Question("보정을 끈 상태에서, ① 신호 동안 음악이")
                AnswerRow(
                    "작아짐" to {
                        onSilentResult(true)
                        onAnswer(question, "작아짐", keep) { _, _ -> "좋습니다. '비교'를 끄고 아래 질문으로 맞추세요." }
                    },
                    "그대로" to {
                        onSilentResult(false)
                        onAnswer(question, "그대로", keep) { _, _ -> silentNoDuck }
                    },
                )
            }
        } else if (probe.kind == NavProbe.Kind.SILENT && silentDucks != true) {
            // 차가 ① 에 음악을 줄이지 않는데 답하면 깊이가 0 쪽으로 밀린다 — Q0 '작아짐' 뒤에만 묻는다
            Spacer(modifier = Modifier.height(8.dp))
            HintText(if (silentDucks == false) silentNoDuck else "먼저 '비교'를 켜고, ① 신호 동안 음악이 작아지는지 답해 주세요.")
        } else {
            val q1 = "Q1 신호 동안 음악(쉬는 때 대비)"
            Question("신호 동안 음악이, 쉬는 동안보다" + if (beeps) " (경고음에 가려 작게 들리기 쉬우니 노래 목소리·베이스로 비교하세요)" else "")
            AnswerRow(
                "작음 (+2dB)" to {
                    onAnswer(q1, "작음", { it.copy(depthDb = it.depthDb + 2) }) { old, new ->
                        if (new.depthDb == old.depthDb) {
                            "차가 20dB보다 많이 줄여 완전히 되돌릴 수 없습니다. 차량 설정 › 사운드 설정 › 볼륨 › 내비게이션을 낮추면 덜 묻힙니다."
                        } else {
                            "깊이를 ${new.depthDb}dB로 올렸습니다(평소 음악이 조금 작아짐). 다음 신호에서 다시 비교하세요."
                        }
                    }
                },
                "같음" to { onAnswer(q1, "같음", keep) { old, _ -> "좋습니다. 깊이 ${old.depthDb}dB가 맞습니다." } },
                "큼 (−2dB)" to {
                    onAnswer(q1, "큼", { it.copy(depthDb = it.depthDb - 2) }) { old, new ->
                        if (new.depthDb == old.depthDb) {
                            "이 차는 음악을 거의 줄이지 않습니다. 묻히는 건 티맵 소리가 커서이니 내비게이션 볼륨을 낮추세요."
                        } else {
                            "깊이를 ${new.depthDb}dB로 낮췄습니다(평소 음악이 조금 커짐). 다음 신호에서 다시 비교하세요."
                        }
                    }
                },
            )

            val q2 = "Q2 신호 끝난 직후 음악"
            Question("신호가 끝난 직후 1~2초 동안 음악이")
            AnswerRow(
                "잠깐 작다가 돌아옴 (유지 +150ms)" to {
                    onAnswer(q2, "잠깐 작다가 돌아옴", { it.copy(holdMs = it.holdMs + 150) }) { old, new ->
                        if (new.holdMs == old.holdMs) {
                            "유지가 이미 최대(${new.holdMs}ms)입니다."
                        } else {
                            "유지를 ${new.holdMs}ms로 늘렸습니다. 다음 신호에서 다시 들어 보세요."
                        }
                    }
                },
                "자연스러움" to { onAnswer(q2, "자연스러움", keep) { old, _ -> "좋습니다. 유지 ${old.holdMs}ms가 맞습니다." } },
                "툭 커짐 (유지 −100ms)" to {
                    val shorten: (NavCompConfig) -> NavCompConfig = {
                        if (it.holdMs <= NavCompConfig.HOLD_RANGE.first) it.copy(releaseMs = it.releaseMs - 200) else it.copy(holdMs = it.holdMs - 100)
                    }
                    onAnswer(q2, "툭 커짐", shorten) { old, new ->
                        if (new.holdMs != old.holdMs) {
                            "유지를 ${new.holdMs}ms로 줄였습니다. 다음 신호에서 다시 들어 보세요."
                        } else {
                            "유지가 이미 최소라 되돌리는 시간을 ${new.releaseMs}ms로 줄였습니다."
                        }
                    }
                },
            )

            if (beeps) {
                val q3 = "Q3 경고음 사이 틈"
                Question("경고음 사이 짧은 틈마다 음악이")
                AnswerRow(
                    "툭툭 튐" to {
                        onAnswer(
                            q3,
                            "툭툭 튐",
                            { it.copy(holdMs = NavCompConfig.HOLD_RANGE.first, releaseMs = minOf(it.releaseMs, 200)) },
                        ) { _, _ -> "차가 틈마다 음악을 잠깐 되돌립니다. 짧게 따라가도록 바꿨습니다. 다시 들어 보세요." }
                    },
                    "고름" to { onAnswer(q3, "고름", keep) { _, _ -> "좋습니다." } },
                )
            }
        }
    }
    if (answerStatus.isNotEmpty()) {
        Spacer(modifier = Modifier.height(8.dp))
        Text(text = answerStatus, fontSize = 14.sp, color = MaterialTheme.colorScheme.primary)
    }
}

/** 차량 서라운드 설정 표시. 오디오 진단 카드와 티맵 보정 카드가 같은 값(AudioDiag.surroundTagFlow)을 쓴다. */
@Composable
internal fun SurroundTagSelector(onChanged: () -> Unit = {}) {
    val surround by AudioDiag.surroundTagFlow.collectAsState()
    ChoiceRow(
        options = AudioDiag.SURROUND_TAGS.map { it to it },
        selected = surround,
        height = 48,
        onSelect = { tag ->
            AudioDiag.setSurroundTag(tag)
            onChanged()
        },
    )
}

@Composable
internal fun <T> ChoiceRow(
    options: List<Pair<T, String>>,
    selected: T,
    height: Int,
    onSelect: (T) -> Unit,
) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { (value, label) ->
            if (value == selected) {
                Button(onClick = { onSelect(value) }, modifier = Modifier.weight(1f).height(height.dp)) { Text(label, fontSize = 14.sp) }
            } else {
                OutlinedButton(onClick = { onSelect(value) }, modifier = Modifier.weight(1f).height(height.dp)) { Text(label, fontSize = 14.sp) }
            }
        }
    }
}

@Composable
internal fun Question(text: String) {
    Spacer(modifier = Modifier.height(12.dp))
    Text(text = text, fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurface)
    Spacer(modifier = Modifier.height(6.dp))
}

@Composable
internal fun AnswerRow(vararg answers: Pair<String, () -> Unit>) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        answers.forEach { (label, onClick) ->
            OutlinedButton(onClick = onClick, modifier = Modifier.weight(1f).height(56.dp)) { Text(label, fontSize = 14.sp) }
        }
    }
}

@Composable
private fun StepSlider(
    label: (Int) -> String,
    value: Int,
    range: IntRange,
    step: Int,
    onDone: (Int) -> Unit,
) {
    var dragged by remember(value) { mutableFloatStateOf(value.toFloat()) }

    fun snapped(raw: Float): Int = (((raw - range.first) / step).roundToInt() * step + range.first).coerceIn(range)

    Spacer(modifier = Modifier.height(8.dp))
    Text(text = label(snapped(dragged)), fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurface)
    Slider(
        value = dragged,
        onValueChange = { dragged = it },
        onValueChangeFinished = { onDone(snapped(dragged)) },
        valueRange = range.first.toFloat()..range.last.toFloat(),
        steps = (range.last - range.first) / step - 1,
    )
}

@Composable
private fun ConfirmDialog(
    title: String,
    body: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = title, fontSize = 22.sp, fontWeight = FontWeight.Bold) },
        text = { Text(text = body, fontSize = 16.sp) },
        confirmButton = {
            Button(
                onClick = {
                    onConfirm()
                    onDismiss()
                },
            ) { Text(confirmLabel, fontSize = 16.sp) }
        },
        dismissButton = { OutlinedButton(onClick = onDismiss) { Text("취소", fontSize = 16.sp) } },
    )
}

@Composable
internal fun SectionTitle(text: String) {
    Text(text = text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
}

@Composable
internal fun HintText(text: String) {
    Text(text = text, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
