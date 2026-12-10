package com.efxcreator.ui.device

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.efxcreator.R
import com.efxcreator.core.Loc
import com.efxcreator.core.OtaFileCheck
import com.efxcreator.viewmodel.BleViewModel
import com.lightstick.device.RfBroadcastStatus
import com.lightstick.device.RfConfig
import com.lightstick.device.RfConfigError
import com.lightstick.device.RfConfigException

/** FF05 실패를 사용자 문구로 */
internal fun rfErrorText(t: Throwable): String = when ((t as? RfConfigException)?.error) {
    RfConfigError.PAIRING_REQUIRED -> Loc.str(R.string.rf_err_pairing)
    RfConfigError.NOT_SUPPORTED -> Loc.str(R.string.rf_err_unsupported)
    RfConfigError.VERIFY_MISMATCH -> Loc.str(R.string.rf_err_mismatch)
    else -> Loc.str(R.string.rf_err_other, t.message ?: "-")
}

/** 11~26 이면 그 값, 아니면 null */
private fun parseChannel(text: String): Int? = text.trim().toIntOrNull()?.takeIf { RfConfig.isValidChannel(it) }

/** 현재 채널 읽기 + 채널 입력 칸 (권장 15/20/25/26 칩) */
@Composable
private fun RfChannelInput(current: RfConfig?, readError: String?, text: String, onText: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            when {
                current != null -> Loc.str(R.string.rf_current, current.channel.toString())
                readError != null -> readError
                else -> Loc.str(R.string.rf_reading)
            },
            style = MaterialTheme.typography.bodyMedium
        )
        OutlinedTextField(
            value = text,
            onValueChange = { v -> onText(v.filter { it.isDigit() }.take(2)) },
            label = { Text(Loc.str(R.string.rf_input_label)) },
            singleLine = true,
            isError = text.isNotEmpty() && parseChannel(text) == null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth()
        )
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            RfConfig.RECOMMENDED_CHANNELS.forEach { ch ->
                FilterChip(selected = text == ch.toString(), onClick = { onText(ch.toString()) }, label = { Text("$ch") })
            }
        }
    }
}

/**
 * 기기 상세 → RF 채널 (FF05 직접 변경, 규격 v2.3 §2.9). 중계기는 바꾸기 전에 "먼저 응원봉을 옮기라"는 확인을 받고,
 * 그 화면에서 채널 변경 발송으로 바로 갈 수 있다.
 */
@Composable
fun RfChannelDialog(bleVm: BleViewModel, onDismiss: () -> Unit, onGoBroadcast: () -> Unit) {
    val target = remember { bleVm.connectedTarget() }
    var current by remember { mutableStateOf<RfConfig?>(null) }
    var readError by remember { mutableStateOf<String?>(null) }
    var text by remember { mutableStateOf("") }
    var confirmChannel by remember { mutableStateOf<Int?>(null) }
    var writing by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    var inputError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        bleVm.readRfConfig { r ->
            r.onSuccess { current = it; if (text.isEmpty()) text = it.channel.toString() }
                .onFailure { readError = rfErrorText(it) }
        }
    }

    val resultText = result
    when {
        resultText != null -> AlertDialog(
            onDismissRequest = onDismiss,
            text = { Text(resultText) },
            confirmButton = { TextButton(onClick = onDismiss) { Text(Loc.str(R.string.rf_close)) } }
        )
        confirmChannel != null -> {
            val ch = confirmChannel!!
            AlertDialog(
                onDismissRequest = { if (!writing) confirmChannel = null },
                properties = DialogProperties(dismissOnClickOutside = !writing, dismissOnBackPress = !writing),
                text = {
                    if (writing) Text(Loc.str(R.string.rf_writing))
                    else Text(
                        when (target) {
                            OtaFileCheck.Target.RL -> Loc.str(R.string.rf_confirm_relay, ch)
                            OtaFileCheck.Target.RP -> Loc.str(R.string.rf_confirm_repeater, ch)
                            else -> Loc.str(R.string.rf_confirm_wand, ch)
                        }
                    )
                },
                confirmButton = {
                    TextButton(enabled = !writing, onClick = {
                        writing = true
                        bleVm.writeRfConfig(ch) { r ->
                            writing = false
                            result = r.fold(
                                onSuccess = { cfg ->
                                    val note = when (target) {
                                        OtaFileCheck.Target.RL -> "\n\n" + Loc.str(R.string.rf_done_relay_note)
                                        OtaFileCheck.Target.WAND, null -> "\n\n" + Loc.str(R.string.rf_done_wand_note)
                                        else -> ""
                                    }
                                    Loc.str(R.string.rf_done, cfg.channel) + note
                                },
                                onFailure = { rfErrorText(it) }
                            )
                        }
                    }) { Text(Loc.str(R.string.rf_continue)) }
                },
                dismissButton = {
                    Row {
                        if (target == OtaFileCheck.Target.RL) {
                            TextButton(enabled = !writing, onClick = onGoBroadcast) { Text(Loc.str(R.string.rf_go_broadcast)) }
                        }
                        TextButton(enabled = !writing, onClick = { confirmChannel = null }) { Text(Loc.str(R.string.rf_cancel)) }
                    }
                }
            )
        }
        else -> AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(Loc.str(R.string.rf_channel_title)) },
            text = {
                Column {
                    RfChannelInput(current, readError, text) { text = it; inputError = null }
                    inputError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val ch = parseChannel(text)
                    inputError = when {
                        ch == null -> Loc.str(R.string.rf_input_invalid)
                        ch == current?.channel -> Loc.str(R.string.rf_same_channel, ch)
                        else -> null
                    }
                    if (inputError == null) confirmChannel = ch
                }) { Text(Loc.str(R.string.rf_apply)) }
            },
            dismissButton = { TextButton(onClick = onDismiss) { Text(Loc.str(R.string.rf_cancel)) } }
        )
    }
}

/**
 * 중계기 상세 → 응원봉 채널 변경 발송 (FF0A cmdIndex 6/7, 규격 v2.3 §2.7).
 * 발송 중에는 닫을 수 없고, SDK 가 다른 전송을 모두 막는다. 끝나면 중계기 FF05 도 바꿀지 묻는다.
 */
@Composable
fun RfBroadcastDialog(bleVm: BleViewModel, onDismiss: () -> Unit) {
    val status by bleVm.rfBroadcast.collectAsState()
    var current by remember { mutableStateOf<RfConfig?>(null) }
    var readError by remember { mutableStateOf<String?>(null) }
    var text by remember { mutableStateOf("") }
    var channel by remember {
        mutableStateOf(if (bleVm.rfBroadcast.value?.state == RfBroadcastStatus.State.RUNNING) bleVm.rfBroadcastChannel else null)
    }
    var inputError by remember { mutableStateOf<String?>(null) }
    var relayWriting by remember { mutableStateOf(false) }
    var relayResult by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        bleVm.readRfConfig { r ->
            r.onSuccess { current = it }.onFailure { readError = rfErrorText(it) }
        }
    }
    val close = { bleVm.clearRfBroadcast(); onDismiss() }
    val st = status
    val running = st?.state == RfBroadcastStatus.State.RUNNING

    AlertDialog(
        onDismissRequest = { if (!running && !relayWriting) close() },
        properties = DialogProperties(dismissOnClickOutside = false, dismissOnBackPress = !running && !relayWriting),
        title = { Text(Loc.str(R.string.rf_broadcast_title)) },
        text = {
            val ch = channel
            when {
                relayResult != null -> Text(relayResult!!)
                relayWriting -> Text(Loc.str(R.string.rf_writing))
                st == null || ch == null -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(Loc.str(R.string.rf_bc_intro, parseChannel(text) ?: RfConfig.DEFAULT_CHANNEL), style = MaterialTheme.typography.bodySmall)
                    RfChannelInput(current, readError, text) { text = it; inputError = null }
                    inputError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                }
                running -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(Loc.str(R.string.rf_bc_running, ch, ((st!!.remainingMs + 999) / 1000).toInt()))
                    LinearProgressIndicator(
                        progress = { (st!!.remainingMs.toFloat() / com.lightstick.device.RF_BROADCAST_WINDOW_MS).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                st!!.state == RfBroadcastStatus.State.CANCELLED -> Text(Loc.str(R.string.rf_bc_cancelled))
                st!!.state == RfBroadcastStatus.State.FAILED -> Text(Loc.str(R.string.rf_bc_failed))
                else -> Text(Loc.str(R.string.rf_bc_ended_relay, ch)) // FINISHED / TIMED_OUT
            }
        },
        confirmButton = {
            val ch = channel
            when {
                relayResult != null -> TextButton(onClick = close) { Text(Loc.str(R.string.rf_close)) }
                relayWriting -> {}
                st == null || ch == null -> TextButton(onClick = {
                    val c = parseChannel(text)
                    inputError = when {
                        c == null -> Loc.str(R.string.rf_input_invalid)
                        c == current?.channel -> Loc.str(R.string.rf_same_channel, c)
                        else -> null
                    }
                    if (c != null && inputError == null) {
                        if (bleVm.startRfBroadcast(c)) channel = c else inputError = Loc.str(R.string.rf_bc_start_failed)
                    }
                }) { Text(Loc.str(R.string.rf_bc_start)) }
                running -> TextButton(onClick = { bleVm.finishRfBroadcast() }) { Text(Loc.str(R.string.rf_bc_finish)) }
                st!!.state == RfBroadcastStatus.State.FINISHED || st!!.state == RfBroadcastStatus.State.TIMED_OUT ->
                    TextButton(onClick = {
                        relayWriting = true
                        bleVm.writeRfConfig(ch!!) { r ->
                            relayWriting = false
                            relayResult = r.fold(
                                onSuccess = { Loc.str(R.string.rf_done, it.channel) + "\n\n" + Loc.str(R.string.rf_done_relay_note) },
                                onFailure = { rfErrorText(it) }
                            )
                        }
                    }) { Text(Loc.str(R.string.rf_bc_change_relay)) }
                else -> TextButton(onClick = close) { Text(Loc.str(R.string.rf_close)) }
            }
        },
        dismissButton = {
            when {
                relayResult != null || relayWriting -> {}
                st == null || channel == null -> TextButton(onClick = close) { Text(Loc.str(R.string.rf_cancel)) }
                running -> TextButton(onClick = { bleVm.cancelRfBroadcast() }) {
                    Text(Loc.str(R.string.rf_bc_abort), color = MaterialTheme.colorScheme.error)
                }
                st!!.state == RfBroadcastStatus.State.FINISHED || st!!.state == RfBroadcastStatus.State.TIMED_OUT ->
                    TextButton(onClick = close) { Text(Loc.str(R.string.rf_bc_later)) }
                else -> {}
            }
        }
    )
}
