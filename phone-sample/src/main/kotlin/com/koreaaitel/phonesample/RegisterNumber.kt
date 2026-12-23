package com.koreaaitel.phonesample

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.koreaaitel.verify.CallerApplicant
import com.koreaaitel.verify.CallerCodeDelivery
import com.koreaaitel.verify.CallerConsent
import com.koreaaitel.verify.CallerNumberRegistration
import com.koreaaitel.verify.CallerOperator
import com.koreaaitel.verify.KoreaAITelVerify
import com.koreaaitel.verify.Reason
import com.koreaaitel.verify.VerifyException
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * SDK 함수만으로 만든 번호 등록 화면. 앱 디자인에 맞게 고쳐 쓴다.
 * 여기에 입력한 값은 저장하거나 로그에 남기지 않는다. rememberSaveable 도 쓰지 않는다.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RegisterNumber(verify: KoreaAITelVerify, onDone: (CallerNumberRegistration) -> Unit) {
    var name by remember { mutableStateOf("") }
    var birthDate by remember { mutableStateOf("") }
    var genderDigit by remember { mutableStateOf("") }
    var carrier by remember { mutableStateOf<CallerOperator?>(null) }
    var phone by remember { mutableStateOf("") }
    var agreed by remember { mutableStateOf(false) }
    var showsConsent by remember { mutableStateOf(false) }
    var code by remember { mutableStateOf("") }
    var codeRequested by remember { mutableStateOf(false) }
    var resendAfter by remember { mutableStateOf(Instant.EPOCH) }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    // 등록을 끝내지 않고 화면을 닫으면 취소한다.
    DisposableEffect(Unit) {
        onDispose {
            if (verify.pendingSessionId != null)
                CoroutineScope(Dispatchers.Main).launch { runCatching { verify.cancelCallerNumber() } }
        }
    }

    fun run(work: suspend () -> Unit) {
        if (working) return
        working = true
        error = null
        scope.launch {
            try {
                work()
            } catch (e: VerifyException) {
                error = e.message
            } finally {
                working = false
            }
        }
    }
    suspend fun deliver(send: suspend () -> CallerCodeDelivery) {
        try {
            resendAfter = send().resendAfter
        } catch (e: VerifyException) {
            if (e.reason != Reason.SEND_UNCONFIRMED) throw e
            // 문자가 갔을 수 있다. 다시 보내지 않고 입력칸을 연다.
            resendAfter = Instant.now().plusSeconds(30)
            codeRequested = true
            throw e
        }
        code = ""
        codeRequested = true
    }

    Column(
        Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (!codeRequested) {
            Text("010 번호 등록", style = MaterialTheme.typography.headlineSmall)
            Text("본인 명의 휴대폰 정보를 입력해 주세요. 전화를 걸 때 상대방에게 이 번호가 표시됩니다.")
            Field("이름", name) { name = it.take(50) }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Digits("주민등록번호 앞 6자리", birthDate, 6, Modifier.weight(1.6f)) { birthDate = it }
                Text("-")
                Digits("뒤 첫 자리", genderDigit, 1, Modifier.weight(1f), hidden = true) { genderDigit = it }
            }
            var open by remember { mutableStateOf(false) }
            ExposedDropdownMenuBox(open, { open = it }) {
                OutlinedTextField(
                    carrier?.title ?: "선택", {}, Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
                    readOnly = true, label = { Text("통신사") }, trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(open) })
                ExposedDropdownMenu(open, { open = false }) {
                    CallerOperator.entries.forEach {
                        DropdownMenuItem({ Text(it.title) }, { carrier = it; open = false })
                    }
                }
            }
            Digits("휴대폰 번호", phone, 11, Modifier.fillMaxWidth()) { phone = it }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(agreed, { agreed = it })
                Text("정보 수집·이용에 동의합니다", Modifier.weight(1f))
                TextButton({ showsConsent = true }) { Text("내용 보기") }
            }
            val applicant = carrier?.let { CallerApplicant.of(name, birthDate, genderDigit, it) }
            Action("인증번호 받기", working, applicant != null && phone.length == 11 && agreed) {
                run {
                    if (verify.pendingSessionId != null) verify.cancelCallerNumber()
                    verify.beginCallerNumber(phone)
                    deliver { verify.sendCallerCode(applicant!!, CallerConsent.VERSION) }
                }
            }
        } else {
            Text("인증번호 입력", style = MaterialTheme.typography.headlineSmall)
            Text("010-****-${phone.takeLast(4)}에 보낸 인증번호를 입력해 주세요.")
            Digits("인증번호 6자리", code, 6, Modifier.fillMaxWidth()) { code = it }
            var wait by remember { mutableLongStateOf(0) }
            LaunchedEffect(resendAfter) {
                do {
                    wait = Duration.between(Instant.now(), resendAfter).seconds.coerceAtLeast(0)
                    delay(500)
                } while (wait > 0)
            }
            Action("등록하기", working, code.length == 6) {
                run {
                    try {
                        onDone(verify.completeCallerNumber(code))
                    } catch (e: VerifyException) {
                        // 끝난 등록에는 인증번호를 더 넣을 수 없다. 처음 화면으로 돌아간다.
                        if (verify.pendingSessionId == null) codeRequested = false
                        throw e
                    }
                }
            }
            TextButton({ run { deliver { verify.resendCallerCode() } } }, enabled = !working && wait == 0L) {
                Text(if (wait > 0) "${wait}초 뒤 다시 받기" else "인증번호 다시 받기")
            }
            TextButton({ run { verify.cancelCallerNumber(); codeRequested = false } }, enabled = !working) {
                Text("정보 다시 입력")
            }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
    if (showsConsent) AlertDialog(
        onDismissRequest = { showsConsent = false },
        confirmButton = { TextButton({ showsConsent = false }) { Text("닫기") } },
        title = { Text(CallerConsent.TITLE, style = MaterialTheme.typography.titleMedium) },
        text = {
            Text(CallerConsent.TEXT + "\n\n개인정보처리방침: " + CallerConsent.PRIVACY_POLICY,
                Modifier.verticalScroll(rememberScrollState()))
        })
}

@Composable
private fun Field(label: String, value: String, onChange: (String) -> Unit) =
    OutlinedTextField(value, onChange, Modifier.fillMaxWidth(), label = { Text(label) }, singleLine = true)

@Composable
private fun Digits(label: String, value: String, limit: Int, modifier: Modifier, hidden: Boolean = false, onChange: (String) -> Unit) =
    OutlinedTextField(
        value, { text -> onChange(text.filter { it in '0'..'9' }.take(limit)) }, modifier,
        label = { Text(label, maxLines = 1) }, singleLine = true,
        visualTransformation = if (hidden) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(keyboardType = if (hidden) KeyboardType.NumberPassword else KeyboardType.Number))

@Composable
private fun Action(title: String, working: Boolean, enabled: Boolean, onClick: () -> Unit) =
    Button(onClick, Modifier.fillMaxWidth(), enabled = enabled && !working) { Text(if (working) "처리 중" else title) }
