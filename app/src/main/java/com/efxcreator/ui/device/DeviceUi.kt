package com.efxcreator.ui.device

import android.content.ContextWrapper
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.border
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.BluetoothConnected
import androidx.compose.material.icons.filled.BluetoothDisabled
import androidx.compose.material3.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import com.efxcreator.data.BleCommandSettings
import com.efxcreator.data.PreferencesManager
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.efxcreator.viewmodel.BleViewModel
import com.lightstick.device.CommandQueueStats
import com.lightstick.device.Device
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import com.lightstick.types.GroupPalette
import kotlin.math.roundToInt
import com.efxcreator.R
import com.efxcreator.core.OtaFileCheck
import com.efxcreator.core.Loc

/**
 * 디바이스(응원봉) 연결/관리 UI — 메인 화면 상단, 에디터 상단, 설정의 "디바이스 관리" 가 함께 쓴다.
 * 관리 메뉴(디바이스 정보 / 기기찾기 / 그룹 배정 / 펌웨어 업데이트)는 Light-Stick-Music 의 디바이스 상세 화면을 가져왔다.
 */

/** 화면이 바뀌어도 연결 상태가 같도록 Activity 범위의 [BleViewModel] 을 쓴다 */
@Composable
fun activityBleViewModel(): BleViewModel {
    var ctx = LocalContext.current
    while (ctx is ContextWrapper && ctx !is ComponentActivity) ctx = ctx.baseContext
    return viewModel(viewModelStoreOwner = ctx as ComponentActivity)
}

/** 상단 바의 디바이스 버튼이 여는 팝업 */
enum class DevicePopup { NONE, CONNECT, MANAGE }

/** 연결돼 있으면 관리 팝업, 아니면 연결 팝업 */
fun devicePopupFor(connected: Device?): DevicePopup =
    if (connected != null) DevicePopup.MANAGE else DevicePopup.CONNECT

/** 상단 바용 디바이스 연결 정보 버튼: 연결 시 기기 이름과 배터리, 미연결 시 "디바이스 연결" */
@Composable
fun DeviceStatusButton(bleVm: BleViewModel, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val connected by bleVm.connected.collectAsState()
    val battery by bleVm.battery.collectAsState()
    AssistChip(
        onClick = onClick,
        modifier = modifier,
        leadingIcon = {
            Icon(
                if (connected != null) Icons.Default.BluetoothConnected else Icons.Default.BluetoothDisabled,
                contentDescription = null,
                tint = if (connected != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
        },
        label = {
            Text(
                connected?.let { d ->
                    (d.name ?: d.mac) + (battery?.let { " · $it%" } ?: "")
                } ?: Loc.str(R.string.device_ui_1)
            )
        }
    )
}

/** [popup] 에 맞는 팝업을 띄우고, 기기 관련 안내 메시지를 토스트로 보여 준다 */
@Composable
fun DevicePopups(bleVm: BleViewModel, popup: DevicePopup, onDismiss: () -> Unit) {
    DeviceMessageToasts(bleVm)
    when (popup) {
        DevicePopup.CONNECT -> DeviceConnectDialog(bleVm, onDismiss)
        DevicePopup.MANAGE -> DeviceManageDialog(bleVm, onDismiss)
        DevicePopup.NONE -> Unit
    }
}

@Composable
fun DeviceMessageToasts(bleVm: BleViewModel) {
    val context = LocalContext.current
    val message by bleVm.message.collectAsState()
    LaunchedEffect(message) {
        message?.let {
            Toast.makeText(context, it, Toast.LENGTH_SHORT).show()
            bleVm.consumeMessage()
        }
    }
}

// ─────────────────────────────────────────────────────────────
// 연결 팝업 (검색 + 연결)
// ─────────────────────────────────────────────────────────────

/** 응원봉을 검색해 목록에서 골라 연결한다. 연결되면 자동으로 닫힌다. */
@Composable
fun DeviceConnectDialog(bleVm: BleViewModel, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scanning by bleVm.scanning.collectAsState()
    val found by bleVm.found.collectAsState()
    val connected by bleVm.connected.collectAsState()
    val connectingMac by bleVm.connectingMac.collectAsState()
    val hasScanned by bleVm.hasScanned.collectAsState()
    val autoConnectDevices by bleVm.autoConnectDevices.collectAsState()
    var scanAfterPermission by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result.values.all { it }) {
            if (scanAfterPermission) bleVm.startScan()
        } else {
            Toast.makeText(context, Loc.str(R.string.device_ui_2), Toast.LENGTH_SHORT).show()
        }
        scanAfterPermission = false
    }

    fun requestScan() {
        if (bleVm.hasPermissions()) {
            bleVm.startScan()
        } else {
            scanAfterPermission = true
            permissionLauncher.launch(BleViewModel.requiredPermissions())
        }
    }

    // 연결이 끝나면 팝업을 닫는다
    LaunchedEffect(connected) { if (connected != null) onDismiss() }
    // 처음 열 때 바로 검색을 시작한다
    LaunchedEffect(Unit) { requestScan() }
    DisposableEffect(Unit) { onDispose { bleVm.stopScan() } }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(Loc.str(R.string.device_ui_1)) },
        text = {
            Column(modifier = Modifier.width(380.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Button(onClick = { requestScan() }, enabled = !scanning) {
                        Text(if (scanning) Loc.str(R.string.device_ui_3) else Loc.str(R.string.device_ui_4))
                    }
                    if (scanning) {
                        Spacer(Modifier.width(12.dp))
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    }
                }
                Spacer(Modifier.height(8.dp))
                if (hasScanned && !scanning && found.isEmpty()) {
                    Text(
                        Loc.str(R.string.device_ui_5),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(8.dp))
                }
                if (autoConnectDevices.isNotEmpty()) {
                    Text(Loc.str(R.string.auto_connect_devices_title), style = MaterialTheme.typography.labelMedium)
                    autoConnectDevices.forEach { (mac, name) ->
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                            Text(
                                (name ?: mac) + if (name != null) "  $mac" else "",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = { bleVm.setAutoConnect(mac, name, false) }) {
                                Text(Loc.str(R.string.auto_connect_remove))
                            }
                        }
                    }
                    HorizontalDivider()
                    Spacer(Modifier.height(4.dp))
                }
                LazyColumn(modifier = Modifier.height(220.dp)) {
                    items(found, key = { it.mac }) { device ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = connectingMac == null) { bleVm.connect(device) }
                                .padding(vertical = 10.dp)
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    (device.name ?: Loc.str(R.string.device_ui_6)) +
                                        if (autoConnectDevices.any { it.first == device.mac }) " · ${Loc.str(R.string.label_auto_connect)}" else "",
                                    style = MaterialTheme.typography.bodyMedium
                                )
                                Text(
                                    device.mac,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (connectingMac == device.mac) {
                                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                            } else {
                                device.rssi?.let { Text("$it dBm", style = MaterialTheme.typography.labelSmall) }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(Loc.str(R.string.efx_edit_screen_6)) } }
    )
}

// ─────────────────────────────────────────────────────────────
// 관리 팝업 / 관리 메뉴
// ─────────────────────────────────────────────────────────────

/** 연결된 기기의 관리 팝업: 기기 정보 + 해제 + 관리 메뉴 */
@Composable
fun DeviceManageDialog(bleVm: BleViewModel, onDismiss: () -> Unit) {
    val connected by bleVm.connected.collectAsState()
    // 연결이 끊어지면 팝업을 닫는다
    LaunchedEffect(connected) { if (connected == null) onDismiss() }
    val device = connected ?: return

    var confirmDisconnect by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(Loc.str(R.string.settings_screen_13)) },
        text = {
            Column(
                modifier = Modifier.width(420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                DeviceInfoHeader(bleVm, device)
                Button(
                    onClick = { confirmDisconnect = true },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) { Text(Loc.str(R.string.device_ui_7)) }
                HorizontalDivider()
                DeviceManageMenu(bleVm)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(Loc.str(R.string.efx_edit_screen_6)) } }
    )

    if (confirmDisconnect) {
        DisconnectConfirmDialog(
            deviceName = device.name ?: device.mac,
            onDismiss = { confirmDisconnect = false },
            onConfirm = {
                confirmDisconnect = false
                bleVm.disconnect()
            }
        )
    }
}

@Composable
fun DisconnectConfirmDialog(deviceName: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        text = { Text(Loc.str(R.string.device_ui_8, deviceName)) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(Loc.str(R.string.efx_edit_screen_19)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(Loc.str(R.string.efx_edit_screen_16)) } }
    )
}

/** 기기 이름 · 배터리 · MAC · RSSI */
@Composable
fun DeviceInfoHeader(bleVm: BleViewModel, device: Device, modifier: Modifier = Modifier) {
    val battery by bleVm.battery.collectAsState()
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                (device.name ?: "").ifEmpty { "Unknown Device" },
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
            battery?.let {
                Text(
                    "$it%",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier
                        .clip(MaterialTheme.shapes.small)
                        .background(MaterialTheme.colorScheme.secondaryContainer)
                        .padding(horizontal = 8.dp, vertical = 2.dp)
                )
            }
        }
        InfoLine("MAC", device.mac)
        device.rssi?.let { InfoLine("RSSI", "$it dBm") }
    }
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(34.dp))
        Text("|", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** 관리 메뉴: 디바이스 정보 / 기기찾기 / 그룹 배정 / 펌웨어 업데이트 (Light-Stick-Music 의 연결된 기기 화면과 같은 구성) */
@Composable
fun DeviceManageMenu(bleVm: BleViewModel, modifier: Modifier = Modifier) {
    val info by bleVm.info.collectAsState()
    val connected by bleVm.connected.collectAsState()
    val groupAllowed by bleVm.groupAllowed.collectAsState()
    val groupCount by bleVm.groupCount.collectAsState()
    val broadcasting by bleVm.broadcasting.collectAsState()
    val broadcastingSupported by bleVm.broadcastingSupported.collectAsState()
    val otaProgress by bleVm.otaProgress.collectAsState()
    val otaCheck by bleVm.otaCheck.collectAsState()
    val autoConnectDevices by bleVm.autoConnectDevices.collectAsState()

    var showInfo by remember { mutableStateOf(false) }
    var showFind by remember { mutableStateOf(false) }
    var showGroup by remember { mutableStateOf(false) }
    var showSystemOff by remember { mutableStateOf(false) }
    var showControlUnsupported by remember { mutableStateOf(false) }
    var showRfChannel by remember { mutableStateOf(false) }
    var showRfBroadcast by remember { mutableStateOf(false) }
    val rfBroadcast by bleVm.rfBroadcast.collectAsState()

    val firmwarePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) bleVm.checkFirmware(uri)
    }
    val device = connected ?: return
    val otaRunning = otaProgress != null

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        MenuRow(
            label = Loc.str(R.string.device_ui_9),
            description = Loc.str(R.string.device_ui_10),
            onClick = { bleVm.refreshInfo(); showInfo = true }
        )
        // Broadcasting: BLE 모드이고 펌웨어(FF09)가 지원할 때만 메뉴를 보여 준다 (미지원/UUID 없음이면 숨김)
        if (broadcastingSupported) {
            HorizontalDivider()
            ListItem(
                headlineContent = { Text(Loc.str(R.string.label_broadcasting), style = MaterialTheme.typography.titleSmall) },
                supportingContent = {
                    Text(Loc.str(R.string.device_ui_11), style = MaterialTheme.typography.bodySmall)
                },
                trailingContent = {
                    Switch(
                        checked = broadcasting,
                        onCheckedChange = { bleVm.setBroadcasting(it) }
                    )
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent)
            )
        }
        HorizontalDivider()
        ListItem(
            headlineContent = { Text(Loc.str(R.string.label_auto_connect), style = MaterialTheme.typography.titleSmall) },
            supportingContent = {
                Text(Loc.str(R.string.auto_connect_desc), style = MaterialTheme.typography.bodySmall)
            },
            trailingContent = {
                Switch(
                    checked = autoConnectDevices.any { it.first == device.mac },
                    onCheckedChange = { bleVm.setAutoConnect(device, it) }
                )
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent)
        )
        HorizontalDivider()
        MenuRow(
            label = Loc.str(R.string.device_ui_12),
            description = Loc.str(R.string.device_ui_13),
            onClick = { showFind = true }
        )
        HorizontalDivider()
        MenuRow(
            label = Loc.str(R.string.device_ui_14),
            description = if (groupAllowed) Loc.str(R.string.device_ui_15)
            else Loc.str(R.string.device_ui_16),
            enabled = groupAllowed,
            onClick = { showGroup = true }
        )
        // RF 채널(FF05 직접 변경, v2.3 §2.9): FF05 가 있는 기기(중계기·리피터·v2.3 응원봉)만
        if (bleVm.isRfConfigSupported()) {
            HorizontalDivider()
            MenuRow(
                label = Loc.str(R.string.rf_channel_title),
                description = Loc.str(R.string.rf_channel_desc),
                enabled = !otaRunning,
                onClick = { showRfChannel = true }
            )
        }
        // 응원봉 채널 변경 발송(FF0A cmdIndex 6/7, v2.3 §2.7): 중계기 설정에만
        if (bleVm.connectedTarget() == OtaFileCheck.Target.RL && bleVm.isControlSupported()) {
            HorizontalDivider()
            MenuRow(
                label = Loc.str(R.string.rf_broadcast_title),
                description = Loc.str(R.string.rf_broadcast_desc),
                enabled = !otaRunning,
                onClick = { showRfBroadcast = true }
            )
        }
        // 어플리케이션 제어 해제(FF0A SHOW_EXIT, 펌웨어 2.200+): 항상 보이지만 미지원 기기는 경고 후 막는다
        HorizontalDivider()
        MenuRow(
            label = Loc.str(R.string.label_release_app_control),
            description = Loc.str(R.string.release_app_control_desc),
            enabled = !otaRunning,
            onClick = { if (bleVm.isControlSupported()) bleVm.releaseAppControl() else showControlUnsupported = true }
        )
        HorizontalDivider()
        // 복구 불가 동작이라 확인 다이얼로그를 거친다. 미지원 기기는 그 전에 경고 후 막는다
        MenuRow(
            label = Loc.str(R.string.label_system_off),
            description = Loc.str(R.string.system_off_desc),
            enabled = !otaRunning,
            onClick = { if (bleVm.isControlSupported()) showSystemOff = true else showControlUnsupported = true }
        )
        HorizontalDivider()
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(Loc.str(R.string.device_ui_17), style = MaterialTheme.typography.titleSmall)
                    Text(
                        if (otaRunning) Loc.str(R.string.device_ui_18, otaProgress) else Loc.str(R.string.device_ui_19),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (otaRunning) {
                    FilledTonalButton(
                        onClick = { bleVm.abortOta() },
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError
                        )
                    ) { Text(Loc.str(R.string.device_ui_20)) }
                } else {
                    FilledTonalButton(onClick = { firmwarePicker.launch("*/*") }) { Text(Loc.str(R.string.device_ui_21)) }
                }
            }
            otaProgress?.let { LinearProgressIndicator(progress = { it / 100f }, modifier = Modifier.fillMaxWidth()) }
        }
    }

    if (showRfChannel) {
        RfChannelDialog(
            bleVm = bleVm,
            onDismiss = { showRfChannel = false },
            onGoBroadcast = { showRfChannel = false; showRfBroadcast = true }
        )
    }
    // 발송 중이면 메뉴를 다시 열어도 발송 화면을 띄운다(발송 중에는 다른 조작을 막는다)
    if (showRfBroadcast || rfBroadcast?.state == com.lightstick.device.RfBroadcastStatus.State.RUNNING) {
        RfBroadcastDialog(bleVm = bleVm, onDismiss = { showRfBroadcast = false })
    }
    if (showInfo) {
        DeviceInfoDialog(
            name = info?.deviceName ?: device.name ?: "-",
            model = info?.modelNumber ?: "-",
            firmware = info?.firmwareRevision ?: "-",
            manufacturer = info?.manufacturer ?: "-",
            onDismiss = { showInfo = false }
        )
    }
    if (showFind) {
        AlertDialog(
            onDismissRequest = { showFind = false },
            text = { Text(Loc.str(R.string.device_ui_22)) },
            confirmButton = { TextButton(onClick = { showFind = false; bleVm.sendFind() }) { Text(Loc.str(R.string.efx_edit_screen_19)) } },
            dismissButton = { TextButton(onClick = { showFind = false }) { Text(Loc.str(R.string.efx_edit_screen_16)) } }
        )
    }
    if (showControlUnsupported) {
        AlertDialog(
            onDismissRequest = { showControlUnsupported = false },
            title = { Text(Loc.str(R.string.control_unsupported_title)) },
            text = { Text(Loc.str(R.string.control_unsupported_text)) },
            confirmButton = { TextButton(onClick = { showControlUnsupported = false }) { Text(Loc.str(R.string.efx_edit_screen_19)) } }
        )
    }
    if (showSystemOff) {
        AlertDialog(
            onDismissRequest = { showSystemOff = false },
            title = { Text(Loc.str(R.string.system_off_confirm_title)) },
            text = { Text(Loc.str(R.string.system_off_confirm_text)) },
            confirmButton = {
                TextButton(onClick = { showSystemOff = false; bleVm.systemOff() }) {
                    Text(Loc.str(R.string.system_off_confirm_ok), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { showSystemOff = false }) { Text(Loc.str(R.string.efx_edit_screen_16)) } }
        )
    }
    if (showGroup) {
        GroupAssignDialog(
            groupCount = groupCount,
            onGroupCountChange = { bleVm.setGroupCount(it) },
            onDismiss = { showGroup = false },
            onConfirm = { bleVm.sendGroupSetting(it) }
        )
    }
    otaCheck?.let { check ->
        val name = device.name ?: device.mac
        val issue = check.issue
        if (issue != null) {
            // 이 기기에 맞지 않는 파일 (규격 v2.3 §4.9.7: 중계기·리피터 파일 혼동은 기기가 막지 않는다)
            AlertDialog(
                onDismissRequest = { bleVm.clearOtaCheck() },
                text = { Text(otaIssueText(issue)) },
                confirmButton = { TextButton(onClick = { bleVm.clearOtaCheck() }) { Text(Loc.str(R.string.efx_edit_screen_19)) } }
            )
        } else if (check.fileVersion != null && !check.updateAvailable) {
            AlertDialog(
                onDismissRequest = { bleVm.clearOtaCheck() },
                text = { Text(Loc.str(R.string.device_ui_23, name, check.deviceVersion)) },
                confirmButton = { TextButton(onClick = { bleVm.clearOtaCheck() }) { Text(Loc.str(R.string.efx_edit_screen_19)) } }
            )
        } else {
            AlertDialog(
                onDismissRequest = { bleVm.clearOtaCheck() },
                text = {
                    val text = Loc.str(R.string.device_ui_25, name, check.deviceVersion.ifEmpty { "-" }, check.fileVersion ?: Loc.str(R.string.device_ui_24))
                    Text(if (check.targetUnverified) Loc.str(R.string.ota_target_unverified) + "\n\n" + text else text)
                },
                confirmButton = { TextButton(onClick = { bleVm.startOta() }) { Text(Loc.str(R.string.efx_edit_screen_19)) } },
                dismissButton = { TextButton(onClick = { bleVm.clearOtaCheck() }) { Text(Loc.str(R.string.efx_edit_screen_16)) } }
            )
        }
    }
}

@Composable
private fun MenuRow(label: String, description: String, onClick: () -> Unit, enabled: Boolean = true) {
    ListItem(
        headlineContent = { Text(label, style = MaterialTheme.typography.titleSmall) },
        supportingContent = { Text(description, style = MaterialTheme.typography.bodySmall) },
        trailingContent = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier
            .clip(MaterialTheme.shapes.small)
            .clickable(enabled = enabled, onClick = onClick)
            .then(if (enabled) Modifier else Modifier.background(Color.Transparent))
    )
}

@Composable
fun DeviceInfoDialog(name: String, model: String, firmware: String, manufacturer: String, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(Loc.str(R.string.device_ui_9)) },
        text = {
            Column(modifier = Modifier.width(320.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                listOf(Loc.str(R.string.device_ui_26) to name, Loc.str(R.string.device_ui_27) to model, Loc.str(R.string.device_ui_28) to firmware, Loc.str(R.string.device_ui_29) to manufacturer)
                    .forEach { (k, v) ->
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(k, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(v, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(Loc.str(R.string.efx_edit_screen_19)) } }
    )
}

/**
 * 그룹 배정 방송 다이얼로그 (Light-Stick-Music 에서 가져옴).
 * 전체 그룹 수(1~20)를 정하고 그룹을 탭하면 그 그룹 색으로 BLINK 방송을 보낸다.
 * 방송을 받는 동안 응원봉에서 지정 버튼을 누르면 그 응원봉이 선택한 그룹으로 저장된다.
 */
@Composable
fun GroupAssignDialog(
    groupCount: Int,
    onGroupCountChange: (Int) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: (groupId: Int) -> Unit
) {
    var lastSent by remember { mutableStateOf<Int?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(Loc.str(R.string.device_ui_14)) },
        text = {
            Column(
                modifier = Modifier.width(380.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Text(
                    Loc.str(R.string.device_ui_30),
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
                Column {
                    Text(Loc.str(R.string.device_ui_31, groupCount), style = MaterialTheme.typography.titleSmall)
                    Slider(
                        value = groupCount.toFloat(),
                        onValueChange = { onGroupCountChange(it.roundToInt()) },
                        valueRange = GroupPalette.MIN_GROUP_ID.toFloat()..GroupPalette.MAX_GROUP_ID.toFloat(),
                        steps = GroupPalette.MAX_GROUP_ID - GroupPalette.MIN_GROUP_ID - 1
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    (1..groupCount).chunked(5).forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            row.forEach { id ->
                                GroupSwatch(
                                    groupId = id,
                                    selected = id == lastSent,
                                    onClick = { lastSent = id; onConfirm(id) },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            repeat(5 - row.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(Loc.str(R.string.efx_edit_screen_6)) } }
    )
}

@Composable
private fun GroupSwatch(groupId: Int, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val c = GroupPalette.colorFor(groupId)
    val color = Color(c.r, c.g, c.b)
    Box(
        modifier = modifier
            .height(44.dp)
            .clip(MaterialTheme.shapes.small)
            .background(color)
            .then(
                if (selected) Modifier.border(3.dp, MaterialTheme.colorScheme.onSurface, MaterialTheme.shapes.small)
                else Modifier
            )
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            groupId.toString(),
            style = MaterialTheme.typography.labelLarge,
            color = if (color.luminance() > 0.5f) Color.Black else Color.White
        )
    }
}

// ─────────────────────────────────────────────────────────────
// 설정 > 디바이스 관리
// ─────────────────────────────────────────────────────────────

/**
 * 설정의 "디바이스 관리" 내용.
 * 위: 연결 상태 + 검색 및 연결 / 연결 해제 버튼 (미연결이면 연결 팝업으로 검색·연결).
 * 아래: 연결돼 있을 때만 관리 메뉴 일체.
 */
@Composable
fun DeviceSettingsContent(bleVm: BleViewModel, modifier: Modifier = Modifier) {
    val connected by bleVm.connected.collectAsState()
    var popup by remember { mutableStateOf(DevicePopup.NONE) }
    var confirmDisconnect by remember { mutableStateOf(false) }
    var confirmReconnect by remember { mutableStateOf(false) }

    DevicePopups(bleVm, if (popup == DevicePopup.MANAGE) DevicePopup.NONE else popup) { popup = DevicePopup.NONE }

    Column(modifier = modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                val device = connected
                if (device != null) {
                    DeviceInfoHeader(bleVm, device)
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Icon(Icons.Default.BluetoothDisabled, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Column {
                            Text(Loc.str(R.string.device_ui_32), style = MaterialTheme.typography.titleSmall)
                            Text(
                                Loc.str(R.string.device_ui_33),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = { if (connected != null) confirmReconnect = true else popup = DevicePopup.CONNECT },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.Bluetooth, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (connected != null) Loc.str(R.string.device_ui_34) else Loc.str(R.string.device_ui_35))
                    }
                    OutlinedButton(
                        onClick = { confirmDisconnect = true },
                        enabled = connected != null,
                        modifier = Modifier.weight(1f)
                    ) { Text(Loc.str(R.string.device_ui_7)) }
                }
            }
        }

        if (connected != null) {
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp)) {
                    DeviceManageMenu(bleVm)
                }
            }
        }

        // 연결 여부와 무관한 전역 설정이지만 개발/진단용이라 debug 빌드에서만 보인다
        if (com.efxcreator.BuildConfig.DEBUG) BleCommandSettingsCard(connected)
    }

    if (confirmDisconnect) {
        DisconnectConfirmDialog(
            deviceName = connected?.let { it.name ?: it.mac } ?: "",
            onDismiss = { confirmDisconnect = false },
            onConfirm = {
                confirmDisconnect = false
                bleVm.disconnect()
            }
        )
    }
    if (confirmReconnect) {
        AlertDialog(
            onDismissRequest = { confirmReconnect = false },
            title = { Text(Loc.str(R.string.device_ui_36)) },
            text = {
                Text(
                    Loc.str(R.string.device_ui_37, connected?.let { it.name ?: it.mac } ?: "")
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmReconnect = false
                    bleVm.disconnect()
                    popup = DevicePopup.CONNECT
                }) { Text(Loc.str(R.string.efx_edit_screen_19)) }
            },
            dismissButton = { TextButton(onClick = { confirmReconnect = false }) { Text(Loc.str(R.string.efx_edit_screen_16)) } }
        )
    }
}


/**
 * BLE 명령 큐 설정 카드 (debug 빌드 전용): 전송 간격(ms)과 큐 크기를 정하고, 연결된 기기의 큐 상태를 본다.
 *
 * 두 값은 **연결된 모든 기기에 공통**이며, 유효한 값이면 바로 저장하고 SDK 에 적용한다(연결 중인 기기 포함).
 * 큐는 기기마다 따로 있고 이펙트뿐 아니라 그 기기의 모든 GATT 작업이 공유한다.
 * 상태의 `드롭`이 0이 아니면 큐가 넘쳐 명령이 버려진 것이다(실행도 콜백도 없음).
 */
@Composable
private fun BleCommandSettingsCard(device: Device?) {
    val context = LocalContext.current
    val iMin = PreferencesManager.BLE_INTERVAL_MIN_MS
    val iMax = PreferencesManager.BLE_INTERVAL_MAX_MS
    val qMin = PreferencesManager.BLE_QUEUE_MIN
    val qMax = PreferencesManager.BLE_QUEUE_MAX

    var intervalText by remember { mutableStateOf(BleCommandSettings.currentIntervalMs().toString()) }
    var queueText by remember { mutableStateOf(BleCommandSettings.currentQueueSize().toString()) }
    val interval = intervalText.toLongOrNull()
    val queue = queueText.toIntOrNull()
    val intervalOk = interval != null && interval in iMin..iMax
    val queueOk = queue != null && queue in qMin..qMax

    // 연결된 기기의 큐 상태를 주기적으로 갱신한다
    var stats by remember { mutableStateOf<CommandQueueStats?>(null) }
    LaunchedEffect(device) {
        while (isActive) {
            stats = device?.getCommandQueueStats()
            delay(500)
        }
    }

    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(Loc.str(R.string.ble_interval_title), style = MaterialTheme.typography.titleSmall)
            Text(
                Loc.str(R.string.ble_interval_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = intervalText,
                    onValueChange = { v ->
                        intervalText = v.filter { it.isDigit() }.take(4)
                        val n = intervalText.toLongOrNull()
                        // 유효한 값이면 바로 저장하고 적용한다
                        if (n != null && n in iMin..iMax) BleCommandSettings.setIntervalMs(context, n)
                    },
                    singleLine = true,
                    isError = !intervalOk,
                    label = { Text(Loc.str(R.string.ble_interval_label)) },
                    supportingText = { if (!intervalOk) Text(Loc.str(R.string.ble_interval_range, iMin, iMax)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.width(180.dp)
                )
                OutlinedTextField(
                    value = queueText,
                    onValueChange = { v ->
                        queueText = v.filter { it.isDigit() }.take(3)
                        val n = queueText.toIntOrNull()
                        if (n != null && n in qMin..qMax) BleCommandSettings.setQueueSize(context, n)
                    },
                    singleLine = true,
                    isError = !queueOk,
                    label = { Text(Loc.str(R.string.ble_queue_label)) },
                    supportingText = { if (!queueOk) Text(Loc.str(R.string.ble_interval_range, qMin, qMax)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.width(180.dp)
                )
            }
            if (intervalOk && queueOk && interval != null && queue != null) {
                Text(
                    Loc.str(R.string.ble_delay_estimate, queue * interval),
                    style = MaterialTheme.typography.bodySmall
                )
            }
            TextButton(onClick = {
                BleCommandSettings.resetToDefaults(context)
                intervalText = BleCommandSettings.currentIntervalMs().toString()
                queueText = BleCommandSettings.currentQueueSize().toString()
            }) {
                Text(Loc.str(R.string.ble_interval_reset, PreferencesManager.BLE_INTERVAL_DEFAULT_MS, PreferencesManager.BLE_QUEUE_DEFAULT))
            }

            // 연결된 기기의 큐 상태
            if (device != null) {
                Text(Loc.str(R.string.ble_stats_title), style = MaterialTheme.typography.titleSmall)
                val st = stats
                if (st != null) {
                    Text(
                        Loc.str(R.string.ble_stats_line, st.pending, st.peakPending, st.executed, st.replaced),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        Loc.str(R.string.ble_stats_dropped, st.dropped),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (st.dropped > 0) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TextButton(onClick = {
                    device.resetCommandQueueStats()
                    stats = device.getCommandQueueStats()
                }) { Text(Loc.str(R.string.ble_stats_reset)) }
            }
        }
    }
}

/** OTA 파일 검사에서 막힌 이유를 사용자 문구로 */
private fun otaIssueText(issue: OtaFileCheck.Issue): String = when (issue) {
    OtaFileCheck.Issue.NotRelayImage -> Loc.str(R.string.ota_issue_not_relay_image)
    OtaFileCheck.Issue.RelayImageForWand -> Loc.str(R.string.ota_issue_relay_image_for_wand)
    is OtaFileCheck.Issue.TargetMismatch ->
        Loc.str(R.string.ota_issue_target_mismatch, otaTargetText(issue.file), otaTargetText(issue.device))
    is OtaFileCheck.Issue.NameVersionMismatch ->
        Loc.str(R.string.ota_issue_name_version_mismatch, issue.name, issue.image)
}

private fun otaTargetText(target: OtaFileCheck.Target): String = when (target) {
    OtaFileCheck.Target.RL -> Loc.str(R.string.ota_target_rl)
    OtaFileCheck.Target.RP -> Loc.str(R.string.ota_target_rp)
    OtaFileCheck.Target.WAND -> Loc.str(R.string.ota_target_wand)
}
