package com.koreaaitel.voicesample

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val green = Color(0xff006956)
private val pale = Color(0xffe1f6ee)
private val muted = Color(0xff52645e)
private val ink = Color(0xff122922)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = green, onSurface = ink)) {
                Home(application as SampleApp)
            }
        }
    }
}

@Composable
private fun Block(color: Color = Color.White, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().background(color, RoundedCornerShape(20.dp)).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
}

@Composable
private fun Home(app: SampleApp) {
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri -> uri?.let(app::load) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { app.register() }
    val permissions = listOfNotNull(Manifest.permission.RECORD_AUDIO,
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.POST_NOTIFICATIONS else null).toTypedArray()
    val current = app.session
    val scroll = rememberScrollState()
    LaunchedEffect(current?.id) { if (current != null) scroll.scrollTo(0) }
    val title = when {
        current?.simulated == true -> "모의 수신"
        BuildConfig.FCM_CONFIGURED -> "FCM 수신"
        else -> "로컬 체험"
    }
    Column(Modifier.fillMaxSize().background(Color(0xfff3f6f5)).safeDrawingPadding()
        .verticalScroll(scroll).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("KOREA AI TEL   /   VOICE SDK", color = green, fontWeight = FontWeight.Bold, fontSize = 12.sp)
        Text("전화 수신", fontSize = 32.sp, fontWeight = FontWeight.Bold)
        Block(pale) {
            Text(title, color = green, fontWeight = FontWeight.Bold)
            Text(current?.phase?.label ?: app.status, fontWeight = FontWeight.Bold, fontSize = 22.sp)
            if (current != null) {
                if (current.simulated) Text("화면 체험 전용 · 실제 소리와 통신 없음", color = muted)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (current.phase == Phase.RING) {
                        Button({ app.answer(current.id) }, Modifier.weight(1f)) { Text("받기") }
                    } else if (!current.simulated) {
                        OutlinedButton({ app.route() }, Modifier.weight(1f)) { Text(if (app.speaker) "수화기" else "스피커") }
                    }
                    Button({ app.end(current.id) }, Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xffb22f39))) {
                        Text(if (current.phase == Phase.RING) "거절" else "종료")
                    }
                }
                if (current.simulated && current.phase == Phase.RING) {
                    TextButton({ app.end(current.id, "발신자 취소") }) { Text("발신자 취소 재현") }
                }
            } else if (BuildConfig.FCM_CONFIGURED) {
                Button({ ask.launch(permissions) }, enabled = !app.busy && app.imported) {
                    Text(if (app.enabled) "다시 등록" else "수신 등록")
                }
            } else {
                Text("Firebase 설정이 없습니다. 모의 수신은 인터넷과 마이크를 사용하지 않습니다.", color = muted)
            }
        }
        if (current == null) {
            if (!app.enabled) {
                Button({ app.simulate() }, Modifier.fillMaxWidth().height(52.dp), enabled = !app.busy) {
                    Text("모의 전화 받기", fontWeight = FontWeight.Bold)
                }
            }
            Block {
                Text("설치 UUID", fontWeight = FontWeight.Bold)
                SelectionContainer { Text(app.installation.toString(), fontSize = 13.sp, fontFamily = FontFamily.Monospace) }
                if (!app.enabled) {
                    Text("이 설치에 발급한 기기 자격 JSON을 선택하세요. 원본 파일은 가져온 뒤 안전하게 삭제하세요.", color = muted, fontSize = 14.sp)
                    OutlinedButton({ pick.launch("application/json") }, enabled = !app.busy) { Text("기기 자격 가져오기") }
                }
                if ((app.enabled || app.imported)) {
                    TextButton(app::forget, enabled = !app.busy) { Text("수신 해제 및 기기 자격 삭제") }
                }
            }
        }
        Block {
            Text("이벤트 기록", fontWeight = FontWeight.Bold)
            Text("UTC · 앱 시작 후 경과 시간", color = muted, fontSize = 13.sp)
            app.history.forEach { Text(it, fontSize = 13.sp, lineHeight = 20.sp) }
        }
    }
}
