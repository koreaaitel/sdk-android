package com.koreaaitel.verifysample

import android.app.Application
import android.content.ActivityNotFoundException
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.koreaaitel.verify.*
import kotlinx.coroutines.*

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { VerifyScreen() } }
    }
}

class VerifyModel(app: Application) : AndroidViewModel(app) {
    // Replace these placeholders with your trusted backend and signed-in session.
    val client = KoreaAITelVerify(app, "https://example.invalid", "sample-user") {
        throw VerifyException(Reason.UNAUTHORIZED)
    }
    val supported = KoreaAITelVerify.isSupported(app)
    var status by mutableStateOf("")
    var pending by mutableStateOf<String?>(null)
    var binding by mutableStateOf<String?>(null)
    var working by mutableStateOf(false)
    var polling by mutableStateOf(false)
    var canComplete by mutableStateOf(false)
    private var job: Job? = null

    fun run(poll: Boolean = false, action: suspend () -> Unit) {
        if (working) return
        working = true
        polling = poll
        status = if (poll) "인증 문자 수신을 확인하고 있습니다." else "확인 중입니다."
        job = viewModelScope.launch {
            try {
                action()
            } catch (e: VerifyException) {
                status = when (e.reason) {
                    Reason.UNAUTHORIZED -> "고객사 서버와 로그인 연결을 확인해 주세요."
                    Reason.UNSUPPORTED -> "기본 문자 앱과 회선을 확인해 주세요."
                    Reason.INVALID_PHONE -> "010으로 시작하는 숫자 11자리를 입력해 주세요."
                    Reason.KEY -> "설치 키를 사용할 수 없습니다. 잠금을 해제하고 다시 시도해 주세요."
                    Reason.RATE_LIMITED -> e.retryAfterSeconds?.let { "${it}초 후 다시 시도해 주세요." }
                        ?: "잠시 후 다시 시도해 주세요."
                    Reason.STOPPED -> "현재 인증 서비스를 이용할 수 없습니다."
                    Reason.EXPIRED -> "인증 시간이 지났습니다. 상태를 조회해 주세요."
                    Reason.NETWORK, Reason.DUPLICATE -> "고객사 서버에서 인증 상태를 다시 확인해 주세요."
                    else -> "인증 결과를 확인할 수 없습니다."
                }
            } catch (_: ActivityNotFoundException) {
                status = "기본 문자 앱을 확인해 주세요."
            } catch (_: SecurityException) {
                status = "문자 앱을 열 수 없습니다."
            } finally {
                pending = client.pendingSessionId
                working = false
                polling = false
            }
        }
    }

    fun cancel(id: String) {
        val previous = job
        viewModelScope.launch {
            previous?.cancelAndJoin()
            if (client.pendingSessionId == id) run { show(client.cancelVerification(id)) }
        }
    }

    fun show(result: VerificationResult) {
        if (result.status != "pending") canComplete = false
        status = when (result.status) {
            "verified" -> {
                binding = result.deviceBindingId
                "번호 인증과 기기 등록을 마쳤습니다."
            }
            "canceled" -> "인증을 취소했습니다."
            "expired" -> "인증 시간이 지났습니다."
            "pending" -> "인증 대기 중입니다."
            else -> "인증에 실패했습니다. 발신 회선을 확인해 주세요."
        }
    }
}

@Composable
private fun VerifyScreen(model: VerifyModel = viewModel()) {
    val context = LocalContext.current
    var phone by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf(false) }
    val client = model.client
    val id = model.pending
    val binding = model.binding
    val ready = !model.working
    Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text("번호 및 기기 인증", style = MaterialTheme.typography.headlineMedium)
            Text("Verify 개발 샘플 · 실제 인증에는 고객사 서버와 로그인이 필요합니다.")
            if (!model.supported) {
                Text("문자 작성이 지원되지 않습니다. 기본 문자 앱과 기기를 확인해 주세요.")
            } else if (id == null) {
                OutlinedTextField(phone, { phone = it.filter(Char::isDigit).take(11) },
                    label = { Text("휴대폰 번호") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone))
                Text("듀얼 SIM이라면 문자 앱에서 입력한 번호의 회선을 선택하세요. 직접 전송해야 하며 문자 요금이 발생할 수 있습니다.")
                Text("인증이 완료되면 이 번호의 기존 기기 연결이 해제됩니다.")
                Button(enabled = ready, onClick = {
                    model.run {
                        client.verifyPhoneNumber(phone)
                        phone = ""
                        context.startActivity(client.composeIntent(context))
                        model.canComplete = true
                        model.status = "문자를 보냈다면 전송 확인을 눌러 주세요."
                    }
                }) { Text("인증 문자 작성") }
                OutlinedButton(enabled = ready, onClick = {
                    model.run {
                        val first = client.prepareInstallation()
                        model.status = if (first == client.prepareInstallation()) "설치 키 저장 및 복원 확인"
                            else "설치 키가 변경되었습니다."
                    }
                }) { Text("설치 키 확인") }
            } else {
                if (model.canComplete) Button(enabled = ready, onClick = {
                    model.run(true) { model.show(client.completeVerification()) }
                }) { Text("문자 전송 확인") }
                OutlinedButton(enabled = ready, onClick = {
                    model.run { model.show(client.getVerification(id)) }
                }) { Text("인증 상태 조회") }
                TextButton(enabled = ready || model.polling, onClick = { model.cancel(id) }) { Text("인증 취소") }
            }
            if (binding != null && id == null) {
                OutlinedButton(enabled = ready, onClick = {
                    model.run { model.status = "연결 상태 · " + client.getBinding(binding).status }
                }) { Text("연결 조회") }
                OutlinedButton(enabled = ready, onClick = {
                    model.run { if (client.verifyBinding(binding)) model.status = "기기 재검증 완료" }
                }) { Text("기기 재검증") }
                TextButton(enabled = ready, onClick = { confirm = true }) { Text("기기 연결 해제") }
                if (confirm) AlertDialog(onDismissRequest = { confirm = false },
                    title = { Text("기기 연결을 해제할까요?") },
                    confirmButton = { TextButton(onClick = {
                        confirm = false
                        model.run {
                            client.unbindDevice(binding)
                            model.binding = null
                            model.status = "연결을 해제했습니다."
                        }
                    }) { Text("해제") } })
            }
            Text(model.status, color = MaterialTheme.colorScheme.primary)
        }
    }
}
