package com.efxcreator.viewmodel

import com.lightstick.device.RfBroadcastStatus
import com.lightstick.device.RfConfig
import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.lightstick.LSBluetooth
import android.net.Uri
import com.efxcreator.core.FirmwareVersionParser
import com.efxcreator.data.PreferencesManager
import com.lightstick.device.Device
import com.lightstick.ota.OtaManager
import com.lightstick.ota.OtaType
import com.efxcreator.core.OtaFileCheck
import android.provider.OpenableColumns
import com.lightstick.device.DeviceInfo
import com.lightstick.device.DeviceMode
import com.lightstick.types.Color as LsColor
import com.lightstick.types.Colors
import com.lightstick.types.EffectType
import com.lightstick.types.LSEffectPayload
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.map
import com.lightstick.device.ConnectionState
import kotlinx.coroutines.launch
import com.efxcreator.EfxCreatorApplication
import com.efxcreator.R
import com.efxcreator.core.Loc

/**
 * 응원봉 실기기 연동 — 스캔/연결과 편집 중인 타임라인의 재생 동기화(SDK Timeline API).
 *
 * 동기화 방식: [loadTimeline] 으로 프레임을 올린 뒤, 음악 재생 위치를 [updatePosition] 으로
 * 주기적(권장 100ms)으로 전달하면 SDK 가 해당 시각에 맞춰 전송한다.
 */
@SuppressLint("MissingPermission") // 모든 호출 전에 hasPermissions() 로 확인한다
class BleViewModel(application: Application) : AndroidViewModel(application) {

    private val context = application

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    /** 한 번이라도 스캔을 시작했는가 (결과 0개 안내를 "검색 전"과 구분하기 위함) */
    private val _hasScanned = MutableStateFlow(false)
    val hasScanned: StateFlow<Boolean> = _hasScanned.asStateFlow()

    private val _found = MutableStateFlow<List<Device>>(emptyList())
    val found: StateFlow<List<Device>> = _found.asStateFlow()

    /** 현재 연결된 기기 (없으면 null) */
    private val _connected = MutableStateFlow<Device?>(null)
    val connected: StateFlow<Device?> = _connected.asStateFlow()

    private val _connectingMac = MutableStateFlow<String?>(null)
    val connectingMac: StateFlow<String?> = _connectingMac.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    // ── 기기 관리 상태 (디바이스 관리 화면/팝업에서 사용) ──────────────

    private val prefs = PreferencesManager(application)

    private val _info = MutableStateFlow<DeviceInfo?>(null)
    /** 연결된 기기의 DIS 정보 (모델/펌웨어/제조사) */
    val info: StateFlow<DeviceInfo?> = _info.asStateFlow()

    private val _battery = MutableStateFlow<Int?>(null)
    val battery: StateFlow<Int?> = _battery.asStateFlow()

    private val _broadcasting = MutableStateFlow(true)
    /** Broadcasting Mode: 연결된 기기가 보내는 이펙트 신호를 주변 응원봉에도 전파할지 (기기 설정 + 기기별 저장) */
    val broadcasting: StateFlow<Boolean> = _broadcasting.asStateFlow()

    private val _broadcastingSupported = MutableStateFlow(false)
    /** Broadcasting(FF09) 설정 가능 여부: BLE 모드 응원봉(펌웨어 지원)만 가능하다. 중계기/구형 펌웨어는 항상 전파 */
    val broadcastingSupported: StateFlow<Boolean> = _broadcastingSupported.asStateFlow()

    private val _groupAllowed = MutableStateFlow(true)
    /** BLE Only 모드 기기는 그룹 배정을 지원하지 않는다 */
    val groupAllowed: StateFlow<Boolean> = _groupAllowed.asStateFlow()

    private val _groupCount = MutableStateFlow(prefs.groupCount)
    val groupCount: StateFlow<Int> = _groupCount.asStateFlow()

    private val _autoConnectDevices = MutableStateFlow(prefs.getAutoConnectDevices())
    /** 자동 연결로 등록된 기기 (mac, 이름) */
    val autoConnectDevices: StateFlow<List<Pair<String, String?>>> = _autoConnectDevices.asStateFlow()

    private val _otaProgress = MutableStateFlow<Int?>(null)
    /** OTA 진행률(0~100). 진행 중이 아니면 null */
    val otaProgress: StateFlow<Int?> = _otaProgress.asStateFlow()

    /**
     * 펌웨어 파일 확인 결과: [fileVersion] 이 null 이면 파일에서 버전을 읽지 못한 것.
     * [issue] 가 있으면 이 기기에 맞지 않는 파일이라 진행하지 않는다. [targetUnverified] 는 중계기·리피터인데
     * 파일 이름에 RL/RP 가 없어 대상을 확인하지 못한 경우(경고만).
     */
    data class OtaCheck(
        val fileVersion: String?,
        val deviceVersion: String,
        val updateAvailable: Boolean,
        val issue: OtaFileCheck.Issue? = null,
        val targetUnverified: Boolean = false
    )

    private val _otaCheck = MutableStateFlow<OtaCheck?>(null)
    val otaCheck: StateFlow<OtaCheck?> = _otaCheck.asStateFlow()
    private var pendingFirmware: ByteArray? = null

    /** 중계기·리피터 SMP 업데이트 중인 기기. SDK 가 그 동안 연결을 끊으므로 끊김을 '연결 끊김'으로 처리하지 않는다 */
    @Volatile private var smpOtaMac: String? = null

    private var scanJob: Job? = null
    private var monitorJob: Job? = null
    private var connectJob: Job? = null
    private var autoConnectJob: Job? = null

    /** 이번 실행에서 사용자가 직접(이 앱 또는 Music 에서) 해제한 기기 — [com.efxcreator.data.DeviceDisconnectSync.userDisconnectedMacs] */
    private val userDisconnectedMacs get() = com.efxcreator.data.DeviceDisconnectSync.userDisconnectedMacs

    companion object {
        private const val TAG = "BleViewModel"
        private const val BROADCASTING_RETRIES = 2
        private const val BROADCASTING_RETRY_DELAY_MS = 1_500L
        private const val SCAN_SECONDS = 10
        /** SDK 가 프레임 위치를 다시 계산하는 기준(앞으로 10초 초과)을 넘기는 값 */
        private const val FORCE_RESYNC_OFFSET_MS = 11_000L
        private const val AUTO_CONNECT_TIMEOUT_MS = 15_000L
        /** 사용자가 고른 기기에 연결을 기다리는 최대 시간. 넘으면 시도를 접고 알린다 */
        private const val CONNECT_TIMEOUT_MS = 15_000L
        /** 연결 상태 이벤트를 놓쳤을 때를 대비한 보조 확인 주기 (배터리 읽기와 같이 한다) */
        private const val MONITOR_FALLBACK_MS = 30_000L
        /** 연결을 끊기 전에 SHOW_EXIT 가 나갈 시간 */
        private const val SHOW_EXIT_DISCONNECT_DELAY_MS = 300L
        /** 연결 직후 전체 blink 시간 (Music 의 연결 효과와 같다) */
        private const val CONNECTION_BLINK_MS = 1_200L

        /** 현재 OS 버전에서 요청해야 하는 BLE 런타임 권한 */
        fun requiredPermissions(): Array<String> =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
            }
    }

    init {
        Log.i(TAG, "BleViewModel created (seek-resync v2)")
        if (hasPermissions()) {
            runCatching { LSBluetooth.connectedDevices().firstOrNull() }
                .getOrNull()?.let {
                    _connected.value = it
                    startMonitoring(it)
                }
        }
        tryAutoConnect()
    }

    // ── 다른 앱이 이미 연결한 기기 이어받기 ─────────────────────────────

    private var adoptJob: Job? = null

    /**
     * 앱이 화면에 돌아올 때 호출한다: 연결된 기기가 없는데 다른 앱(Light-Stick-Music 등)이 연결해 둔 응원봉이 있으면 이어받는다.
     * SDK 의 시스템 연결 복원을 다시 돌리고, 연결이 끝날 때까지 잠시(최대 약 6초) 확인한다.
     * 이어받을 기기가 없으면 자동 연결을 다시 시도한다 (앱보다 응원봉을 늦게 켠 경우).
     * 이번 실행에서 사용자가 직접 해제한 기기는 이어받지 않고, SDK 복원이 다시 붙여 놓았으면 끊는다.
     */
    fun refreshSystemConnection() {
        // 백그라운드에 있는 동안 끊겼으면(예: Music 에서 해제) 연결 표시를 바로 정리한다. 감시 코루틴은 백그라운드에서
        // 늦게 돌 수 있어서, 화면에 돌아오는 순간 SDK 의 실제 연결 상태로 한 번 더 맞춘다.
        _connected.value?.let { device ->
            val alive = hasPermissions() && runCatching { device.isConnected() }.getOrDefault(false)
            if (!alive) {
                Log.d(TAG, "onStart: ${device.mac} no longer connected, clearing")
                onConnectionLost(device, "onStart check")
            }
        }
        if (_connected.value != null || adoptJob?.isActive == true || !hasPermissions()) return
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        if (btManager?.adapter?.isEnabled != true) return
        EfxCreatorApplication.restoreSystemConnections(context)
        adoptJob = viewModelScope.launch {
            repeat(12) {
                delay(500L)
                if (_connected.value != null) return@launch
                val devices = runCatching { LSBluetooth.connectedDevices() }.getOrDefault(emptyList())
                devices.filter { it.mac in userDisconnectedMacs }.forEach {
                    Log.d(TAG, "restore re-attached user-disconnected device, releasing: ${it.mac}")
                    runCatching { it.disconnect() }
                }
                val found = devices.firstOrNull { it.mac !in userDisconnectedMacs }
                if (found != null) {
                    Log.d(TAG, "adopted system-connected device: ${found.mac}")
                    _connected.value = found
                    startMonitoring(found)
                    return@launch
                }
            }
            if (_connected.value == null) tryAutoConnect()
        }
    }

    // ── 자동 연결 ────────────────────────────────────────────────

    fun isAutoConnect(mac: String): Boolean = _autoConnectDevices.value.any { it.first == mac }

    fun setAutoConnect(device: Device, enabled: Boolean) = setAutoConnect(device.mac, device.name, enabled)

    fun setAutoConnect(mac: String, name: String?, enabled: Boolean) {
        prefs.setAutoConnect(mac, name, enabled)
        _autoConnectDevices.value = prefs.getAutoConnectDevices()
    }

    /**
     * 자동 연결로 등록된 기기에 스캔 없이 MAC 으로 바로 연결한다 (등록 순서대로, 하나가 연결되면 끝).
     * 앱 시작 시 호출되며, 권한이 나중에 허용된 경우에도 다시 호출할 수 있다.
     */
    fun tryAutoConnect() {
        if (_connected.value != null || autoConnectJob?.isActive == true) return
        val targets = _autoConnectDevices.value.filter { it.first !in userDisconnectedMacs }
        if (targets.isEmpty() || !hasPermissions() || _connectingMac.value != null) return
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        if (btManager?.adapter?.isEnabled != true) return

        autoConnectJob = viewModelScope.launch {
            for ((mac, name) in targets) {
                if (_connected.value != null) break
                // 이름은 SDK 이름 필터(…LS/GL/RL)에 쓰이므로, 본딩 정보에 이름이 없으면 저장해 둔 이름을 넣는다
                val bonded = runCatching { LSBluetooth.bondedDevices().firstOrNull { it.mac == mac } }.getOrNull()
                val device = when {
                    bonded == null -> Device(mac, name, null)
                    bonded.name.isNullOrBlank() -> bonded.copy(name = name)
                    else -> bonded
                }
                val result = CompletableDeferred<Boolean>()
                _connectingMac.value = mac
                Log.d(TAG, "autoConnect: $mac")
                device.connect(
                    onConnected = { result.complete(true) },
                    onFailed = { e -> Log.w(TAG, "autoConnect failed: $mac ${e.message}"); result.complete(false) }
                )
                val ok = try {
                    withTimeoutOrNull(AUTO_CONNECT_TIMEOUT_MS) { result.await() }
                        ?: false.also { Log.w(TAG, "autoConnect timeout: $mac") }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    // 사용자가 해제를 눌러 자동 연결을 멈췄다: 진행 중인 연결도 취소해서 연결이 남지 않게 한다
                    if (_connectingMac.value == mac) _connectingMac.value = null
                    runCatching { device.disconnect() }
                    throw e
                }
                _connectingMac.value = null
                if (!ok) {
                    runCatching { device.disconnect() }
                    continue
                }
                if (_connected.value != null) { // 그 사이 사용자가 직접 다른 기기에 연결했다
                    runCatching { device.disconnect() }
                    break
                }
                _connected.value = device
                startMonitoring(device)
                sendConnectionBlink(device)
                _message.value = Loc.str(R.string.ble_view_model_4, device.name ?: name ?: device.mac)
                break
            }
        }
    }

    fun hasPermissions(): Boolean = requiredPermissions().all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }

    fun consumeMessage() {
        _message.value = null
    }

    /** 사용자가 '디바이스 연결'에서 스캔을 시작한다 */
    fun startScan() {
        // 사용자가 직접 연결하려고 스캔하는 것이므로, 앞서 (이 앱이나 Music 에서) 직접 해제한 기기도 다시 자동 연결 대상으로 돌린다.
        // 이 표시는 화면 복귀·앱 시작 때 저절로 다시 붙는 것만 막기 위한 것이다.
        if (userDisconnectedMacs.isNotEmpty()) {
            Log.d(TAG, "startScan: clear user-disconnected marks ${userDisconnectedMacs.toList()}")
            userDisconnectedMacs.clear()
        }
        if (!hasPermissions()) {
            _message.value = Loc.str(R.string.device_ui_2)
            return
        }
        // 시스템 설정 때문에 스캔이 조용히 실패하는 경우를 먼저 알려 준다
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        if (btManager?.adapter?.isEnabled != true) {
            _message.value = Loc.str(R.string.ble_view_model_1)
            return
        }
        // Android 11 이하는 위치 서비스가 꺼져 있으면 BLE 스캔 결과가 오지 않는다
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            val locationOn = lm != null && (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || lm.isLocationEnabled)
            if (!locationOn) {
                _message.value = Loc.str(R.string.ble_view_model_2)
                return
            }
        }

        _found.value = emptyList()
        _hasScanned.value = true
        _scanning.value = true
        Log.d(TAG, "startScan: ${SCAN_SECONDS}s (name filter LS/GL/RL)")
        try {
            LSBluetooth.startScan(SCAN_SECONDS) { device ->
                // 콜백이 어느 스레드에서 오든 확인과 추가를 한 번에 해서 같은 기기가 두 번 들어가거나 빠지지 않게 한다
                _found.update { list -> if (list.any { it.mac == device.mac }) list else list + device }
                // 자동 연결로 등록된 기기가 스캔에 잡히면 바로 연결한다 (이번 실행에서 사용자가 직접 끊은 기기는 제외)
                if (isAutoConnect(device.mac) && device.mac !in userDisconnectedMacs) {
                    viewModelScope.launch {
                        if (_connected.value == null && _connectingMac.value == null && autoConnectJob?.isActive != true) {
                            Log.d(TAG, "autoConnect on scan: ${device.mac}")
                            connectInternal(device, userInitiated = false)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "startScan failed", e)
            _scanning.value = false
            _message.value = Loc.str(R.string.ble_view_model_3, e.message)
            return
        }
        scanJob?.cancel()
        scanJob = viewModelScope.launch {
            delay(SCAN_SECONDS * 1000L)
            _scanning.value = false
        }
    }

    fun stopScan() {
        scanJob?.cancel()
        if (_scanning.value && hasPermissions()) runCatching { LSBluetooth.stopScan() }
        _scanning.value = false
    }

    /** 사용자가 목록에서 기기를 골라 연결한다 */
    fun connect(device: Device) = connectInternal(device, userInitiated = true)

    private fun connectInternal(device: Device, userInitiated: Boolean) {
        // 사용자가 직접 다시 연결하면 '직접 해제한 기기' 표시를 지운다
        if (userInitiated) userDisconnectedMacs.remove(device.mac)
        if (!hasPermissions()) {
            _message.value = Loc.str(R.string.device_ui_2)
            return
        }
        stopScan()
        connectJob?.cancel()
        _connectingMac.value = device.mac
        connectJob = viewModelScope.launch {
            val result = CompletableDeferred<Result<Unit>>()
            device.connect(
                onConnected = { result.complete(Result.success(Unit)) },
                onFailed = { e -> result.complete(Result.failure(e)) }
            )
            // SDK 가 연결도 실패도 알리지 않으면(기기가 꺼짐 등) "연결 중" 이 끝나지 않았다: 시간 제한을 둔다.
            // 성공을 null 로 나타내면 withTimeoutOrNull 의 "시간 초과(null)" 와 구분되지 않으므로 Result 로 감싼다.
            val r = withTimeoutOrNull(CONNECT_TIMEOUT_MS) { result.await() }
            val outcome: Throwable? =
                if (r == null) java.util.concurrent.TimeoutException("${CONNECT_TIMEOUT_MS / 1000}s") else r.exceptionOrNull()
            if (_connectingMac.value == device.mac) _connectingMac.value = null
            if (outcome != null) {
                if (outcome is java.util.concurrent.TimeoutException) runCatching { device.disconnect() }
                _message.value = if (outcome is com.lightstick.device.BondMismatchException) Loc.str(R.string.ble_bond_mismatch)
                    else Loc.str(R.string.ble_view_model_5, outcome.message)
                return@launch
            }
            _connected.value = device
            startMonitoring(device)
            sendConnectionBlink(device)
            _message.value = Loc.str(R.string.ble_view_model_4, device.name ?: device.mac)
        }
    }

    fun disconnect() {
        val device = _connected.value ?: return
        // 직접 해제한 기기는 이번 실행 동안 자동으로 다시 붙이지 않는다. 진행 중인 자동 연결·이어받기도 멈춘다
        userDisconnectedMacs += device.mac
        autoConnectJob?.cancel()
        adoptJob?.cancel()
        // 잠금 해제(SHOW_EXIT)를 먼저 보낸다. v2.3 응원봉은 payload 를 받으면 버튼이 잠기고(연결 직후 blink 포함),
        // 연결이 끊긴 뒤에는 FF0A 를 쓸 수 없다. v2.3 중계기는 끊기고 10초 뒤 스스로도 보내지만 구 중계기는 보내지 않는다.
        val exitSent = sendShowExitBeforeDisconnect(device)
        // 끊은 뒤에 알린다: 사용자가 직접 해제한 것이므로 같은 기기를 쥐고 있는 다른 앱(Music)에도 알린다
        val gattDisconnect = {
            if (hasPermissions()) runCatching { device.stopTimeline(); device.disconnect() }
            com.efxcreator.data.DeviceDisconnectSync.notifyDisconnected(context, device.mac)
        }
        if (exitSent) {
            // SHOW_EXIT 가 나갈 시간을 준 뒤 끊고 알린다 (화면 상태는 바로 해제 상태로 바꾼다)
            viewModelScope.launch { delay(SHOW_EXIT_DISCONNECT_DELAY_MS); gattDisconnect() }
        } else {
            gattDisconnect()
        }
        clearConnectionState()
    }

    // ── 공연 제어 (FF0A, 펌웨어 2.200+) ──────────────────────────

    /** 연결된 기기가 FF0A(Control)를 지원하는가. 서비스 디스커버리 완료 여부에 따라 달라질 수 있어 조작 시점에 확인한다 */
    fun isControlSupported(): Boolean =
        runCatching { _connected.value?.supportsControl() == true }.getOrDefault(false)

    /**
     * 어플리케이션 제어 해제 = SHOW_EXIT (v2.3: 잠금 해제, LOCKED → IDLE). 규격 v2.3 에서 공연 모드(SHOW_ENTER)는
     * 폐지되어 앱은 보내지 않는다 — 응원봉은 payload 를 받으면 스스로 버튼을 잠근다.
     * 신호가 닿는 모든 응원봉이 대상(groupMask=0)이고 멱등이라 여러 번 눌러도 안전하다.
     */
    fun releaseAppControl(): Boolean {
        val device = connectedOrNull()
        val ok = when {
            device == null -> false
            _otaProgress.value != null -> { Log.w(TAG, "releaseAppControl 무시: OTA 진행 중"); false }
            !isControlSupported() -> { Log.w(TAG, "releaseAppControl 무시: FF0A 미지원(펌웨어 < 2.200)"); false }
            else -> runCatching { device.showExit() }.getOrDefault(false)
        }
        Log.i(TAG, "SHOW_EXIT ${device?.mac} → $ok")
        _message.value = Loc.str(if (ok) R.string.release_app_control_done else R.string.release_app_control_failed)
        return ok
    }

    /** 사용자가 연결을 끊기 전에 SHOW_EXIT(잠금 해제)를 보낸다. 전송을 제출했으면 true */
    private fun sendShowExitBeforeDisconnect(device: Device): Boolean {
        if (_otaProgress.value != null) return false
        return runCatching { hasPermissions() && device.supportsControl() && device.showExit() }
            .onFailure { Log.e(TAG, "연결 해제 전 SHOW_EXIT 실패: ${it.message}") }
            .getOrDefault(false)
            .also { Log.i(TAG, "연결 해제 전 SHOW_EXIT ${device.mac} → $it") }
    }

    /**
     * SYSTEM_OFF — 복구 불가(꺼진 응원봉은 버튼으로만 켤 수 있다). 호출 전에 UI 에서 사용자 확인을 반드시 거쳐야 한다
     * (SDK 는 확인 절차를 제공하지 않는다). groupMask=0 → 신호가 닿는 모든 응원봉이 대상이다.
     * 중계기 자신은 대상이 아니며, BLE 모드 Master 는 꺼지면서 연결이 끊어진다.
     */
    fun systemOff(): Boolean {
        val device = connectedOrNull() ?: return false
        if (_otaProgress.value != null) { Log.w(TAG, "systemOff 무시: OTA 진행 중"); return false }
        if (!isControlSupported()) { Log.w(TAG, "systemOff 무시: FF0A 미지원(펌웨어 < 2.200)"); return false }
        val ok = runCatching { device.systemOff() }.getOrDefault(false)
        Log.i(TAG, "systemOff 전송 ${device.mac} → $ok")
        return ok
    }

    // ── RF 채널 (FF05 직접 변경, FF0A 6/7 채널 변경 발송 — 규격 v2.3 §2.7, §2.9) ──────────

    private val _rfBroadcast = MutableStateFlow<RfBroadcastStatus?>(null)
    /** 진행 중이거나 막 끝난 채널 변경 발송. null 이면 발송 화면이 없다 */
    val rfBroadcast: StateFlow<RfBroadcastStatus?> = _rfBroadcast.asStateFlow()
    /** 진행 중인 발송의 새 채널 (발송 화면을 다시 열 때 쓴다) */
    var rfBroadcastChannel: Int? = null
        private set

    /** 연결된 기기의 종류(이름 접미사 RL/RP/GL·LS). 모르면 null */
    fun connectedTarget(): OtaFileCheck.Target? = OtaFileCheck.deviceTarget(connectedOrNull()?.name)

    /** 연결된 기기에 FF05(RF 설정)가 있는가 — 중계기·리피터, v2.3 응원봉(BLE 모드) */
    fun isRfConfigSupported(): Boolean =
        runCatching { connectedOrNull()?.isRfConfigSupported() == true }.getOrDefault(false)

    /** FF05 를 쓸 수 있는가: FF05 가 있고, 응원봉이면 펌웨어 2.3.0 이상 (2.2 응원봉은 읽기 전용) */
    fun canWriteRfConfig(): Boolean =
        runCatching { connectedOrNull()?.canWriteRfConfig() == true }.getOrDefault(false)

    /** 채널 변경 뒤 도달 확인 신호: 흰색 blink 1초 (운영자에게 물어본 뒤 보낸다) */
    fun sendRfConfirmEffect(): Boolean {
        val device = connectedOrNull() ?: return false
        if (!hasPermissions()) return false
        return runCatching { device.sendRfConfigConfirmEffect() }.getOrDefault(false)
    }

    /** FF05 읽기. 암호화가 필요하면 SDK 가 페어링(시스템 창) 후 한 번 다시 시도한다 */
    fun readRfConfig(onResult: (Result<RfConfig>) -> Unit) {
        val device = connectedOrNull() ?: return onResult(Result.failure(IllegalStateException("not connected")))
        if (!hasPermissions()) return onResult(Result.failure(SecurityException("BLUETOOTH_CONNECT")))
        runCatching { device.readRfConfig(onResult) }.onFailure { onResult(Result.failure(it)) }
    }

    /** FF05 쓰기 → 다시 읽어 확인. PAN 은 기본값(0x0011) 고정 */
    fun writeRfConfig(channel: Int, onResult: (Result<RfConfig>) -> Unit) {
        val device = connectedOrNull() ?: return onResult(Result.failure(IllegalStateException("not connected")))
        if (!hasPermissions()) return onResult(Result.failure(SecurityException("BLUETOOTH_CONNECT")))
        val config = runCatching { RfConfig(channel) }.getOrElse { return onResult(Result.failure(it)) }
        Log.i(TAG, "FF05 write ${device.mac} → $config")
        runCatching { device.writeRfConfig(config, onResult) }.onFailure { onResult(Result.failure(it)) }
    }

    /**
     * 채널 변경 발송 시작(중계기 전용). SDK 가 500ms 마다 ANNOUNCE 를 보내고, 발송 중에는 다른 전송을 막는다.
     * 시작했으면 true
     */
    fun startRfBroadcast(channel: Int): Boolean {
        val device = connectedOrNull() ?: return false
        if (!hasPermissions() || _otaProgress.value != null) return false
        val config = runCatching { RfConfig(channel) }.getOrNull() ?: return false
        stopPatternTest()
        val ok = runCatching {
            device.startRfConfigBroadcast(config) { status ->
                if (_connected.value?.mac == device.mac) _rfBroadcast.value = status
            }
        }.getOrDefault(false)
        Log.i(TAG, "RF broadcast start ${device.mac} $config → $ok")
        if (ok) rfBroadcastChannel = channel
        return ok
    }

    /** 정상 완료: ANNOUNCE 중지(응원봉은 5초 뒤 스스로 대기 해제). 중계기 채널은 그대로 — 이어서 할지는 화면이 묻는다 */
    fun finishRfBroadcast() {
        connectedOrNull()?.let { runCatching { it.finishRfConfigBroadcast() } }
    }

    /** 중단: CANCEL 3회 → 대기 중인 응원봉이 바로 원래대로 */
    fun cancelRfBroadcast() {
        connectedOrNull()?.let { runCatching { it.cancelRfConfigBroadcast() } }
    }

    /** 발송 화면을 닫는다(끝난 발송 상태를 지운다) */
    fun clearRfBroadcast() {
        if (_rfBroadcast.value?.state?.isEnded != false) _rfBroadcast.value = null
    }

    private fun clearConnectionState() {
        monitorJob?.cancel()
        findJob?.cancel()
        patternJob?.cancel()
        _patternTesting.value = false
        _connected.value = null
        _rfBroadcast.value = null
        _info.value = null
        _battery.value = null
        _groupAllowed.value = true
        _broadcasting.value = true
        _broadcastingSupported.value = false
        _otaProgress.value = null
        _otaCheck.value = null
        pendingFirmware = null
    }

    // ── 기기 정보 / 배터리 / 연결 상태 감시 ───────────────────────

    /**
     * 연결 직후 정보를 읽고, SDK 의 연결 상태 이벤트로 끊김을 바로 알아챈다.
     * 이벤트를 놓친 경우를 대비해 30초마다 연결을 한 번 더 확인하고 배터리도 다시 읽는다.
     */
    /** 연결이 끊긴 것을 알아챘을 때 (어느 경로로 알았는지 로그로 남긴다) */
    private fun onConnectionLost(device: Device, via: String, bondMismatch: Boolean = false) {
        if (_connected.value?.mac != device.mac) return
        if (smpOtaMac == device.mac) {
            Log.d(TAG, "connection closed for SMP update: ${device.mac} (via $via) — reconnect after it ends")
            return
        }
        Log.d(TAG, "connection lost: ${device.mac} (via $via)")
        _message.value = if (bondMismatch) Loc.str(R.string.ble_bond_mismatch)
            else Loc.str(R.string.ble_view_model_6, device.name ?: device.mac)
        clearConnectionState()
    }

    private fun startMonitoring(device: Device) {
        monitorJob?.cancel()
        _broadcasting.value = true
        _broadcastingSupported.value = false
        monitorJob = viewModelScope.launch {
            refreshInfo()
            readMode(device)
            readBattery(device)
            launch {
                LSBluetooth.observeConnectionStates()
                    .map { it[device.mac] }
                    // 지난 연결의 '끊김' 상태가 남아 있을 수 있으니 연결(중) 상태를 본 뒤의 끊김만 센다.
                    // 목록에서 사라진 것(null)도 끊김으로 본다: 앱이 직접 끊으면 SDK 가 기기 정보를 지워 목록에서 빠질 수 있다.
                    .dropWhile { it == null || it is ConnectionState.Disconnected }
                    .first { it == null || it is ConnectionState.Disconnected }
                    .let { last ->
                        val mismatch = (last as? ConnectionState.Disconnected)?.reason ==
                            ConnectionState.DisconnectReason.BOND_MISMATCH
                        onConnectionLost(device, "state flow", mismatch)
                    }
            }
            launch {
                // 상대 앱(Music) 해제 알림으로 이 앱이 연결을 끊었으면 바로 정리한다
                com.efxcreator.data.DeviceDisconnectSync.peerDisconnects.first { it.equals(device.mac, ignoreCase = true) }
                onConnectionLost(device, "peer disconnect")
            }
            while (true) {
                delay(MONITOR_FALLBACK_MS)
                if (!hasPermissions() || !device.isConnected()) {
                    onConnectionLost(device, "fallback poll")
                    break
                }
                readBattery(device)
            }
        }
    }

    fun refreshInfo() {
        val device = _connected.value ?: return
        if (!hasPermissions()) return
        runCatching { device.fetchDeviceInfo { _info.value = it } }
    }

    private fun readBattery(device: Device) {
        if (!runCatching { device.supportsBattery() }.getOrDefault(false)) return
        runCatching { device.readBattery { r -> r.onSuccess { _battery.value = it } } }
    }

    /**
     * 기기 모드를 읽고 Broadcasting 지원 여부를 판정한다.
     * SDK 의 supports*() / readDeviceMode 실패는 "미지원" 뿐 아니라 "아직 확정 전"(서비스 탐색 직후, GATT 캐시)일 때도
     * 같은 값이라서, 미지원으로 보이면 잠시 뒤 두 번까지 다시 확인하고 그래도 아니면 메뉴를 숨긴 채로 둔다.
     */
    private fun readMode(device: Device, attempt: Int = 0) {
        fun retryOrGiveUp(reason: String) {
            if (_connected.value?.mac != device.mac) return
            if (attempt < BROADCASTING_RETRIES) {
                Log.d(TAG, "Broadcasting check: $reason → retry ${attempt + 1}/$BROADCASTING_RETRIES")
                viewModelScope.launch {
                    delay(BROADCASTING_RETRY_DELAY_MS)
                    if (_connected.value?.mac == device.mac) readMode(device, attempt + 1)
                }
            } else {
                Log.d(TAG, "Broadcasting check: $reason → unsupported (menu hidden)")
                applyBroadcasting(device, isBleMode = false)
            }
        }
        if (!runCatching { device.supportsDeviceMode() }.getOrDefault(false)) {
            _groupAllowed.value = true   // 구형 펌웨어는 중계기로 간주
            retryOrGiveUp("supportsDeviceMode=false")
            return
        }
        runCatching {
            device.readDeviceMode { r ->
                r.onSuccess {
                    _groupAllowed.value = it != DeviceMode.BLE
                    if (it == DeviceMode.BLE) {
                        if (runCatching { device.supportsBroadcasting() }.getOrDefault(false)) {
                            applyBroadcasting(device, isBleMode = true)
                        } else {
                            retryOrGiveUp("BLE mode but supportsBroadcasting=false")
                        }
                    } else {
                        // 중계기: FF09 가 원래 없다 (확정)
                        Log.d(TAG, "Broadcasting check: device mode=$it → unsupported")
                        applyBroadcasting(device, isBleMode = false)
                    }
                }.onFailure { retryOrGiveUp("readDeviceMode failed: ${it.message}") }
            }
        }.onFailure { retryOrGiveUp("readDeviceMode threw: ${it.message}") }
    }

    /**
     * Broadcasting(FF09): BLE 모드이고 펌웨어가 지원할 때만 설정할 수 있다.
     * 응원봉은 연결할 때마다 true 로 초기화되므로, 저장된 값이 false 면 연결 직후 다시 기기에 적용한다.
     */
    private fun applyBroadcasting(device: Device, isBleMode: Boolean) {
        if (_connected.value?.mac != device.mac) return
        val supported = isBleMode && runCatching { device.supportsBroadcasting() }.getOrDefault(false)
        _broadcastingSupported.value = supported
        if (!supported) {
            _broadcasting.value = true
            return
        }
        val saved = prefs.getBroadcasting(device.mac)
        _broadcasting.value = saved
        if (!saved) writeBroadcasting(device, false, retry = true)
    }

    /** setBroadcasting 의 반환값은 "쓰기 요청 제출 여부"다. 실패(false)면 한 번 더 시도하고 결과를 로그로 남긴다 */
    private fun writeBroadcasting(device: Device, enabled: Boolean, retry: Boolean) {
        val ok = runCatching { device.setBroadcasting(enabled) }.getOrDefault(false)
        Log.d(TAG, "setBroadcasting($enabled) submitted=$ok")
        if (!ok && retry) {
            viewModelScope.launch {
                delay(BROADCASTING_RETRY_DELAY_MS)
                if (_connected.value?.mac == device.mac) writeBroadcasting(device, enabled, retry = false)
            }
        }
    }

    // ── 단발 이펙트 effectIndex ──────────────────────────────

    /**
     * 응원봉은 직전과 20바이트가 같은 프레임을 무시한다. SDK 는 단발 전송(FIND, 색 미리보기, 패턴 테스트, Seek/재개 재전송)과
     * 타임라인 프레임 모두 effectIndex 를 그대로 보내므로(bypass), 앱이 보낼 때마다 1..255 로 바꿔 같은 이펙트도 다시 시작되게 한다.
     * 타임라인 프레임도 [loadTimeline] 에서 같은 순번을 쓴다.
     */
    private val effectIndexCounter = AtomicInteger(0)

    private fun nextEffectIndex(): Int = effectIndexCounter.updateAndGet { (it % 255) + 1 }

    private fun LSEffectPayload.withNextEffectIndex(): LSEffectPayload = copy(effectIndex = nextEffectIndex())

    // ── 기기 관리: FIND / 그룹 배정 ──────────────────────────────

    /**
     * 연결 직후 전체 blink (규격 v2.3 §2.6.5 운영 규칙): 신호가 닿는 모든 응원봉(groupMask=0)을 흰색으로 1.2초
     * 깜빡인 뒤 켜 둔다 — Music 의 연결 효과와 같다. 이 payload 로 v2.3 응원봉은 버튼이 잠기고(LOCKED),
     * 앱 연결이 끊기면 v2.3 중계기가 10초 뒤 SHOW_EXIT 로 풀어 준다. 다른 앱에서 이어받은 연결에는 보내지 않는다.
     */
    private fun sendConnectionBlink(device: Device) {
        findJob?.cancel()
        findJob = viewModelScope.launch {
            val white = Colors.WHITE
            val blink = LSEffectPayload(
                effectType = EffectType.BLINK, color = white, backgroundColor = LsColor(0, 0, 0),
                period = 3, spf = 100, fade = 100, randomColor = 0, randomDelay = 0,
                duration = 0, effectIndex = 0
            )
            if (!hasPermissions()) return@launch
            runCatching { device.sendEffect(blink.withNextEffectIndex()) }
            delay(CONNECTION_BLINK_MS)
            if (_connected.value?.mac == device.mac && hasPermissions()) {
                runCatching { device.sendEffect(blink.copy(effectType = EffectType.ON, period = 0).withNextEffectIndex()) }
            }
        }
    }

    /** 연결한 기기를 찾을 수 있게 3초간 흰색을 빠르게 깜빡인 뒤 켜 둔다 */
    private var findJob: Job? = null

    fun sendFind() {
        val device = connectedOrNull() ?: return
        // 여러 번 누르면 앞의 3초 타이머가 남아 나중 깜빡임을 중간에 ON 으로 덮어썼다: 앞의 것을 취소한다
        findJob?.cancel()
        findJob = viewModelScope.launch {
            val white = Colors.WHITE
            val blink = LSEffectPayload(
                effectType = EffectType.BLINK, color = white, backgroundColor = LsColor(0, 0, 0),
                period = 3, spf = 100, fade = 100, randomColor = 1, randomDelay = 0,
                duration = 0, effectIndex = 0
            )
            device.sendEffect(blink.withNextEffectIndex())
            delay(3_000L)
            if (_connected.value?.mac == device.mac && hasPermissions()) {
                device.sendEffect(blink.copy(effectType = EffectType.ON, period = 0, randomColor = 0).withNextEffectIndex())
            }
        }
    }

    // ── 색상 실시간 미리보기 (팔레트 편집 등) ─────────────────────

    private var previewPending: Triple<Int, Int, Int>? = null
    private var previewJob: Job? = null

    private fun solidPayload(type: EffectType, r: Int, g: Int, b: Int) = LSEffectPayload(
        effectType = type, color = LsColor(r, g, b), backgroundColor = LsColor(0, 0, 0),
        period = 0, spf = 100, fade = 100, randomColor = 0, randomDelay = 0,
        duration = 0, effectIndex = 0
    )

    /**
     * 연결된 기기에 색을 바로 켠다. 슬라이더를 끌 때처럼 값이 빠르게 바뀌어도 기기가 밀리지 않도록
     * 약 80ms 간격으로 가장 최근 값만 보낸다. 연결돼 있지 않으면 아무것도 하지 않는다.
     */
    fun previewColor(r: Int, g: Int, b: Int) {
        if (connectedOrNull() == null) return
        previewPending = Triple(r, g, b)
        if (previewJob?.isActive == true) return
        previewJob = viewModelScope.launch {
            while (true) {
                val c = previewPending ?: break
                previewPending = null
                val device = connectedOrNull() ?: break
                device.sendEffect(solidPayload(EffectType.ON, c.first, c.second, c.third).withNextEffectIndex())
                delay(80L)
            }
        }
    }

    /** 미리보기를 끝내고 기기를 끈다 */
    fun stopPreview() {
        previewPending = null
        previewJob?.cancel()
        val device = connectedOrNull() ?: return
        device.sendEffect(solidPayload(EffectType.OFF, 0, 0, 0).withNextEffectIndex())
    }

    // ── 패턴(이펙트 라이브러리) 디바이스 테스트 ────────────────────

    private val _patternTesting = MutableStateFlow(false)
    val patternTesting: StateFlow<Boolean> = _patternTesting.asStateFlow()
    private var patternJob: Job? = null

    /**
     * 패턴의 단계를 순서대로 기기에 보낸다. [steps] = (보낼 이펙트, 그 이펙트를 유지할 시간 ms).
     * [loop] 면 [stopPatternTest] 를 부를 때까지 반복하고, 아니면 한 번 재생한 뒤 기기를 끈다.
     */
    fun startPatternTest(steps: List<Pair<LSEffectPayload, Long>>, loop: Boolean) {
        val device = connectedOrNull()
        if (device == null) {
            _message.value = Loc.str(R.string.ble_view_model_7)
            return
        }
        if (steps.isEmpty()) return
        patternJob?.cancel()
        previewJob?.cancel()
        patternJob = viewModelScope.launch {
            _patternTesting.value = true
            try {
                do {
                    for ((payload, ms) in steps) {
                        if (connectedOrNull() == null) return@launch
                        device.sendEffect(payload.withNextEffectIndex())
                        delay(ms.coerceAtLeast(10L))
                    }
                } while (loop)
                device.sendEffect(solidPayload(EffectType.OFF, 0, 0, 0).withNextEffectIndex())
            } finally {
                _patternTesting.value = false
            }
        }
    }

    fun stopPatternTest() {
        patternJob?.cancel()
        patternJob = null
        _patternTesting.value = false
        connectedOrNull()?.sendEffect(solidPayload(EffectType.OFF, 0, 0, 0).withNextEffectIndex())
    }

    fun setBroadcasting(enabled: Boolean) {
        val device = _connected.value ?: return
        if (!_broadcastingSupported.value) return
        prefs.setBroadcasting(device.mac, enabled)
        _broadcasting.value = enabled
        writeBroadcasting(device, enabled, retry = true)
    }

    fun setGroupCount(count: Int) {
        prefs.groupCount = count
        _groupCount.value = prefs.groupCount
    }

    /** 그룹 배정 방송: 연결 기기가 해당 그룹 색으로 BLINK 방송을 시작한다 */
    fun sendGroupSetting(groupId: Int) {
        val device = connectedOrNull() ?: return
        if (!_groupAllowed.value) {
            _message.value = Loc.str(R.string.ble_view_model_8)
            return
        }
        if (!device.sendGroupSetting(groupId)) _message.value = Loc.str(R.string.ble_view_model_9)
    }

    // ── 기기 관리: OTA ───────────────────────────────────────────

    /**
     * 펌웨어 파일을 읽어 이 기기에 맞는 파일인지(응원봉 Telink / 중계기·리피터 MCUboot, 파일 이름의 RL·RP와 버전)
     * 확인하고 현재 버전과 비교한 결과를 [otaCheck] 에 올린다 (규격 v2.3 §4.9.5-1, §4.9.7).
     */
    fun checkFirmware(uri: Uri) {
        val device = connectedOrNull() ?: return
        viewModelScope.launch {
            val (bytes, fileName) = withContext(Dispatchers.IO) {
                val b = runCatching { context.contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
                val n = runCatching {
                    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
                }.getOrNull() ?: uri.lastPathSegment
                b to n
            }
            if (bytes == null) {
                _message.value = Loc.str(R.string.ble_view_model_10)
                return@launch
            }
            val deviceVersion = _info.value?.firmwareRevision.orEmpty().trim()
            val isSmp = isSmpDevice(device)
            val result = OtaFileCheck.check(
                fileName = fileName,
                deviceName = device.name ?: _info.value?.deviceName,
                isSmpDevice = isSmp,
                imageVersion = OtaManager.readImageVersion(bytes),
                fallbackVersion = if (isSmp) null else FirmwareVersionParser.parseFromBytes(bytes)
            )
            Log.i(TAG, "OTA file check: name=$fileName smp=$isSmp -> $result")
            val fileVersion = result.fileVersion
            pendingFirmware = if (result.blocking == null) bytes else null
            _otaCheck.value = OtaCheck(
                fileVersion = fileVersion,
                deviceVersion = deviceVersion,
                updateAvailable = fileVersion == null || FirmwareVersionParser.isNewerVersion(fileVersion, deviceVersion),
                issue = result.blocking,
                targetUnverified = result.targetUnverified
            )
        }
    }

    /** 중계기·리피터(SMP 업데이트 대상)인가: GATT 서비스로 판단하고, 모르면 이름 접미사(RL/RP)로 본다 */
    private fun isSmpDevice(device: Device): Boolean =
        when (runCatching { OtaManager.detectOtaType(device) }.getOrNull()) {
            OtaType.NORDIC_SMP -> true
            OtaType.TELINK -> false
            else -> OtaFileCheck.deviceTarget(device.name).let { it == OtaFileCheck.Target.RL || it == OtaFileCheck.Target.RP }
        }

    fun clearOtaCheck() {
        _otaCheck.value = null
    }

    fun startOta() {
        val device = connectedOrNull() ?: return
        val firmware = pendingFirmware ?: return
        pendingFirmware = null
        _otaCheck.value = null
        _otaProgress.value = 0
        // 중계기·리피터(SMP): SDK 가 연결을 끊고 Nordic 라이브러리가 따로 연결해 올린 뒤, 새 이미지 확정까지 확인한다.
        // 그 동안의 끊김은 무시하고, 끝나면(성공·실패 모두) 다시 연결한다.
        val smp = isSmpDevice(device)
        if (smp) smpOtaMac = device.mac
        val ok = device.startOta(
            firmware = firmware,
            onProgress = { _otaProgress.value = it },
            onResult = { r ->
                _otaProgress.value = null
                _message.value = if (r.isSuccess) Loc.str(R.string.ble_view_model_11)
                else Loc.str(R.string.ble_view_model_12, r.exceptionOrNull()?.message)
                if (smp) reconnectAfterSmpOta(device) else refreshInfo()
            }
        )
        if (!ok) {
            if (smp) smpOtaMac = null
            _otaProgress.value = null
            _message.value = Loc.str(R.string.ble_view_model_13)
        }
    }

    /** SMP 업데이트가 끝나면 SDK 연결이 끊겨 있으므로 같은 기기에 다시 연결한다 */
    private fun reconnectAfterSmpOta(device: Device) {
        smpOtaMac = null
        if (_connected.value?.mac == device.mac) {
            monitorJob?.cancel()
            _connected.value = null
        }
        connectInternal(device, userInitiated = false)
    }

    fun abortOta() {
        val device = _connected.value
        device?.let { runCatching { it.abortOta() } }
        // SMP 는 중지 결과(onResult 실패)가 와서 다시 연결한다. 진행률은 그때 지운다
        if (device == null || smpOtaMac != device.mac) _otaProgress.value = null
    }

    // ── 타임라인 동기화 ──────────────────────────────────────────

    /** 마지막으로 기기에 올린 프레임 — 재개 시 기기에 타임라인이 없으면 다시 올리는 데 쓴다 */
    private var loadedFrames: List<Pair<Long, ByteArray>>? = null

    fun loadTimeline(frames: List<Pair<Long, ByteArray>>) {
        val device = connectedOrNull() ?: return
        val stamped = com.efxcreator.model.EfxDurations.stampEffectIndex(frames) { nextEffectIndex() }
        loadedFrames = stamped
        val ok = device.playTimeline(stamped)
        timelinePaused = false
        Log.d(TAG, "loadTimeline: frames=${frames.size} ok=$ok")
    }

    /** 일시정지 중이거나 타임라인이 멈춘 상태인지 */
    private var timelinePaused = true

    /** 재생 위치를 SDK 에 알린다 (재생 중 100ms 마다) */
    fun updatePosition(positionMs: Long) {
        connectedOrNull()?.updatePlaybackPosition(positionMs)
    }

    /**
     * 사용자가 재생 위치를 확정했다 (진행 바/타임라인을 탭하거나 드래그를 놓음).
     * 재생 중이면 그 위치의 이펙트를 바로 보내고, 일시정지 중이면 위치만 알린다 (재개 때 복원).
     */
    fun seekTimeline(positionMs: Long) {
        val device = connectedOrNull() ?: return
        Log.d(TAG, "seekTimeline: pos=${positionMs}ms paused=$timelinePaused")
        if (timelinePaused) {
            device.updatePlaybackPosition(positionMs)
        } else {
            resendFrameAt(device, positionMs)
        }
    }

    /**
     * 재생 중 Seek 직후, 이동한 위치의 이펙트를 바로 보낸다.
     * SDK 는 Seek 하면 그 위치의 프레임은 이미 보낸 것으로 보고 다음 프레임 시각이 올 때까지 아무것도 보내지 않아
     * 기기가 이전 상태(꺼짐 등)로 남는다. 그 위치의 프레임을 직접 보내고(sendEffect 가 타임라인 전송을 잠시 멈춤),
     * 프레임 위치를 다시 계산한 뒤 resumeTimeline 으로 재개한다.
     */
    private fun resendFrameAt(device: Device, positionMs: Long) {
        val frame = loadedFrames?.lastOrNull { it.first <= positionMs }?.second
        val payload = frame?.let { runCatching { LSEffectPayload.fromByteArray(it) }.getOrNull() }
            ?: LSEffectPayload.Effects.off()
        val sent = device.sendEffect(payload.withNextEffectIndex())
        // 1초 이내 후진 / 10초 이내 전진은 SDK 가 프레임 위치를 다시 계산하지 않으므로 먼 위치 → 실제 위치로 강제 재계산
        device.updatePlaybackPosition(positionMs + FORCE_RESYNC_OFFSET_MS)
        device.updatePlaybackPosition(positionMs)
        val resumed = device.resumeTimeline()
        Log.d(TAG, "seek resend: pos=${positionMs}ms type=${payload.effectType} sent=$sent resumed=$resumed")
    }

    /**
     * 일시정지: 타임라인 전송을 멈춘다 (Light-Stick-Music 과 동일).
     * SDK 2.200.0 의 pauseTimeline() 은 Control PAUSE 를 방송해 신호가 닿는 모든 응원봉이 지금 색에서 얼어붙는다.
     * OFF 를 보내지 않는다 — 일시정지 직후의 새 이펙트(OFF 포함)는 응원봉의 일시정지를 풀고 소등시킨다.
     */
    fun pauseTimeline() {
        val device = connectedOrNull() ?: return
        timelinePaused = true
        val paused = device.pauseTimeline()
        Log.d(
            TAG, "pauseTimeline: pause=$paused loaded=${device.isTimelineLoaded()} " +
                "playing=${device.isTimelinePlaying()}"
        )
    }

    /**
     * 재개 (Light-Stick-Music 의 resyncEffectsOnResume 과 같은 순서):
     * 기기에 타임라인이 없으면 다시 올리고 → 현재 위치의 이펙트를 다시 보내고 → resumeTimeline → 현재 재생 위치로 갱신(Seek, 즉시 위치 업데이트).
     */
    fun resumeTimeline(positionMs: Long) {
        val device = connectedOrNull() ?: return
        val needsReload = runCatching { !device.isTimelineLoaded() }.getOrDefault(true)
        if (needsReload) loadedFrames?.let { device.playTimeline(it) }
        // 일시정지 중에 위치가 바뀌었을 수 있고, 얼어 있는 효과는 옛 위치의 것이다. 재개 직전에 현재 위치의 이펙트를
        // 보내 응원봉이 올바른 효과를 보이게 한다 (Music 의 resendActiveEffectBeforeResume 와 같다).
        // 반드시 resumeTimeline() 보다 먼저 — sendEffect() 가 SDK 의 타임라인 전송을 멈추고 resumeTimeline() 이 푼다.
        val resent = resendActiveEffectBeforeResume(device, positionMs)
        val resumed = device.resumeTimeline()
        timelinePaused = false
        device.updatePlaybackPosition(positionMs) // Seek
        device.updatePlaybackPosition(positionMs) // 즉시 위치 업데이트
        Log.d(
            TAG, "resumeTimeline: pos=${positionMs}ms reload=$needsReload resent=$resent resumed=$resumed " +
                "loaded=${device.isTimelineLoaded()} playing=${device.isTimelinePlaying()}"
        )
    }

    /** 재개 직전에 [positionMs] 위치의 이펙트를 duration=0 으로 다시 보낸다. 그 위치에 해당하는 이펙트가 없으면 보내지 않는다 */
    private fun resendActiveEffectBeforeResume(device: Device, positionMs: Long): Boolean {
        val frame = loadedFrames?.lastOrNull { it.first <= positionMs }?.second ?: return false
        val payload = runCatching { LSEffectPayload.fromByteArray(frame) }.getOrNull() ?: return false
        // SDK 타임라인 프레임과 같은 규칙: 프레임 사이에 LED 가 꺼지지 않도록 duration=0
        return device.sendEffect(payload.copy(duration = 0).withNextEffectIndex())
    }

    private fun ByteArray.hex(): String = joinToString(" ") { "%02X".format(it) }

    fun stopTimeline() {
        loadedFrames = null
        timelinePaused = true
        connectedOrNull()?.stopTimeline()
    }

    private fun connectedOrNull(): Device? {
        val device = _connected.value ?: return null
        if (!hasPermissions()) return null
        if (!device.isConnected()) {
            // 연결이 끊겼다
            clearConnectionState()
            _message.value = Loc.str(R.string.ble_view_model_6, device.name ?: device.mac)
            return null
        }
        return device
    }

    /** 앱 종료 시: 스캔을 멈추고, 자동 연결 기기의 연결을 해제한다 (다음 실행 때 다시 자동 연결된다) */
    override fun onCleared() {
        stopScan()
        autoConnectJob?.cancel()
        val device = _connected.value
        if (device != null && isAutoConnect(device.mac) && hasPermissions()) {
            runCatching { device.stopTimeline(); device.disconnect() }
        }
        super.onCleared()
    }
}
