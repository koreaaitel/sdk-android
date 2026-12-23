package com.koreaaitel.phonesample

import android.Manifest
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.koreaaitel.voice.VoiceCallPhase
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val phone = (application as PhoneApp).phone
        setContent {
            MaterialTheme(if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) { Box(Modifier.safeDrawingPadding()) { Root(phone) } }
            }
        }
    }
}

@Composable
private fun Root(phone: Phone) {
    val phase by phone.calls.phase.collectAsStateWithLifecycle()
    val binding by phone.bindingId.collectAsStateWithLifecycle()
    val message by phone.message.collectAsStateWithLifecycle()
    var registering by remember { mutableStateOf(false) }
    when {
        phase !is VoiceCallPhase.Idle -> CallScreen(phone, phase)
        binding != null -> Dialer(phone)
        registering -> {
            BackHandler { registering = false }
            RegisterNumber(phone.verify) {
                registering = false
                phone.registered(it)
            }
        }
        else -> Column(Modifier.fillMaxSize().padding(32.dp), Arrangement.Center, Alignment.CenterHorizontally) {
            Text("내 번호로 전화 걸기", style = MaterialTheme.typography.headlineSmall)
            Text("상대방에게 표시할 본인 명의 010 번호를 먼저 등록해 주세요.",
                Modifier.padding(vertical = 16.dp), textAlign = TextAlign.Center)
            Button({ registering = true }) { Text("010 번호 등록") }
        }
    }
    message?.let {
        AlertDialog({ phone.message.value = null }, { TextButton({ phone.message.value = null }) { Text("확인") } },
            text = { Text(it) })
    }
}

@Composable
private fun Dialer(phone: Phone) {
    val number by phone.destination.collectAsStateWithLifecycle()
    val preparing by phone.preparing.collectAsStateWithLifecycle()
    val caller by phone.maskedCaller.collectAsStateWithLifecycle()
    var removing by remember { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (it[Manifest.permission.RECORD_AUDIO] == true) phone.dial()
        else phone.message.value = "설정에서 마이크를 허용해 주세요."
    }
    Column(Modifier.fillMaxSize().padding(20.dp), Arrangement.Bottom, Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            Text(caller?.let { "상대방에게 $it 표시" } ?: "내 010 번호 등록됨", style = MaterialTheme.typography.bodyMedium)
            TextButton({ removing = true }) { Text("등록 해제") }
        }
        Spacer(Modifier.weight(1f))
        Text(formatted(number), Modifier.heightIn(min = 52.dp), fontSize = 36.sp, maxLines = 1)
        Spacer(Modifier.height(20.dp))
        Keypad { if (it[0].isDigit() && number.length < 11) phone.destination.value = number + it }
        Spacer(Modifier.height(20.dp))
        Row(Modifier.width(KEY * 3 + GAP * 2), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            Spacer(Modifier.size(KEY))
            Round("전화", Color(0xFF2E7D32), Color.White, "전화 걸기", enabled = !preparing && number.isNotEmpty()) {
                permission.launch(
                    if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
                    else arrayOf(Manifest.permission.RECORD_AUDIO))
            }
            TextButton({ phone.destination.value = number.dropLast(1) }, Modifier.size(KEY), enabled = number.isNotEmpty()) {
                Text("지우기")
            }
        }
    }
    if (removing) AlertDialog(
        { removing = false }, { TextButton({ removing = false; phone.forgetRegistration() }) { Text("등록 해제") } },
        dismissButton = { TextButton({ removing = false }) { Text("취소") } },
        title = { Text("번호 등록을 해제할까요?") }, text = { Text("다시 전화하려면 번호를 새로 등록해야 합니다.") })
}

@Composable
private fun CallScreen(phone: Phone, phase: VoiceCallPhase) {
    val number by phone.destination.collectAsStateWithLifecycle()
    val caller by phone.maskedCaller.collectAsStateWithLifecycle()
    val muted by phone.calls.isMuted.collectAsStateWithLifecycle()
    val speaker by phone.calls.isSpeakerOn.collectAsStateWithLifecycle()
    var showsKeypad by remember { mutableStateOf(false) }
    val since = (phase as? VoiceCallPhase.Active)?.since
    val status by produceState("거는 중", since) {
        while (since != null) {
            val s = Duration.between(since, Instant.now()).seconds.coerceAtLeast(0)
            value = "%d:%02d".format(s / 60, s % 60)
            delay(500)
        }
    }
    BackHandler {}
    Column(Modifier.fillMaxSize().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.height(48.dp))
        Text(formatted(number), fontSize = 32.sp, maxLines = 1)
        Text(status, Modifier.padding(top = 8.dp))
        caller?.let { Text("상대방에게 $it 표시", Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall) }
        Spacer(Modifier.weight(1f))
        if (showsKeypad) {
            Keypad(phone.calls::sendDigits)
            Spacer(Modifier.height(24.dp))
        }
        val active = since != null
        Row(horizontalArrangement = Arrangement.spacedBy(GAP)) {
            Toggle("소리 끔", muted, active) { phone.calls.setMuted(!muted) }
            Toggle("키패드", showsKeypad, active) { showsKeypad = !showsKeypad }
            Toggle("스피커", speaker, true) { phone.calls.setSpeaker(!speaker) }
        }
        Spacer(Modifier.height(28.dp))
        Round("종료", Color(0xFFC62828), Color.White, "통화 종료") { phone.calls.end() }
        Spacer(Modifier.height(24.dp))
    }
}

private val KEY = 76.dp
private val GAP = 24.dp

@Composable
private fun Keypad(press: (String) -> Unit) = Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
    listOf("123", "456", "789", "*0#").forEach { row ->
        Row(horizontalArrangement = Arrangement.spacedBy(GAP)) {
            row.forEach { key ->
                FilledTonalButton({ press(key.toString()) }, Modifier.size(KEY), shape = CircleShape, contentPadding = PaddingValues(0.dp)) {
                    Text(key.toString(), fontSize = 28.sp)
                }
            }
        }
    }
}

@Composable
private fun Toggle(title: String, on: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Round(title, if (on) colors.primary else colors.secondaryContainer,
        if (on) colors.onPrimary else colors.onSecondaryContainer, title, enabled, onClick)
}

@Composable
private fun Round(title: String, color: Color, content: Color, label: String, enabled: Boolean = true, onClick: () -> Unit) =
    Button(onClick, Modifier.size(KEY).semantics { contentDescription = label }, enabled = enabled, shape = CircleShape,
        colors = ButtonDefaults.buttonColors(color, content), contentPadding = PaddingValues(0.dp)) {
        Text(title, fontSize = 14.sp)
    }
