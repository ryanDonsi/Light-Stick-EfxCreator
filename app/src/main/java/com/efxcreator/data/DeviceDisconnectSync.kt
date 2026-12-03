package com.efxcreator.data

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.app.BroadcastOptions
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.lightstick.LSBluetooth
import com.lightstick.device.ConnectionState
import com.lightstick.device.Device

/**
 * 같은 태블릿의 다른 앱(Light-Stick-Music)과 응원봉 "연결 해제"를 맞춘다.
 *
 * 안드로이드는 한 앱이 연결을 끊어도 다른 앱이 연결을 쥐고 있으면 물리 연결을 유지하므로, 사용자가 직접 해제했을 때
 * 상대 앱에 알려서(명시적 브로드캐스트) 상대도 같은 기기의 연결을 끊게 한다. 받은 쪽은 다시 알리지 않는다(반복 방지).
 *
 * - 동작 이름과 값은 Music 과 같아야 한다: action [ACTION_DISCONNECT_DEVICE], extra [EXTRA_MAC] (String)
 * - 받는 쪽은 매니페스트에 선언한 [PeerDisconnectReceiver] 다. 예전에는 앱 실행 중에만 동적 등록했는데,
 *   Android 14+ 는 백그라운드(캐시) 상태 앱에 동적 등록 리시버 알림을 앱이 다시 화면에 나올 때까지 미뤄서
 *   그동안 이 앱이 연결을 계속 쥐고 있었다(Music 에서 해제해도 응원봉이 연결된 채 남음, 2026-12-03 로그로 확인).
 * - 누구나 보낼 수 있는 동작이지만 하는 일이 "연결 해제"뿐이라 위험은 낮다. 그래도 Android 14 이상에서는
 *   보낸 앱이 자기 정체를 밝힌 경우([BroadcastReceiver.getSentFromPackage]) 상대 앱이 아니면 무시하고,
 *   이 앱이 보낼 때도 정체를 밝힌다. 정체를 밝히지 않은 알림(옛 Music 버전)은 호환을 위해 지금처럼 받는다.
 *   완전히 막으려면 두 앱에 같은 signature 권한을 선언해 보내고 받을 때 요구해야 한다 (두 앱 서명이 같아야 함).
 */
object DeviceDisconnectSync {

    internal const val TAG = "DeviceDisconnectSync"
    const val ACTION_DISCONNECT_DEVICE = "com.lightstick.action.DISCONNECT_DEVICE"
    const val EXTRA_MAC = "mac"
    /** 보낸 시각(System.currentTimeMillis, Long). 앱이 백그라운드에 있으면 알림이 늦게 도착할 수 있어서 오래된 알림을 걸러낸다 */
    const val EXTRA_SENT_AT = "sentAt"
    internal const val STALE_AFTER_MS = 10_000L

    /** 연동 대상 앱 */
    internal const val PEER_PACKAGE = "com.lightstick.music"

    /**
     * 이번 실행에서 사용자가 직접(이 앱 또는 상대 앱에서) 해제한 응원봉. 자동 연결·스캔 중 자동 연결·이어받기에서 뺀다.
     * 사용자가 이 앱에서 그 기기를 직접 다시 연결하면 지운다. 저장하지 않으므로 앱을 새로 켜면 비어 있다.
     */
    val userDisconnectedMacs: MutableSet<String> = java.util.Collections.synchronizedSet(mutableSetOf())

    /** 상대 앱 해제 알림으로 이 앱이 끊은 MAC. BleViewModel 이 받아 화면 연결 상태를 바로 정리한다 */
    val peerDisconnects = kotlinx.coroutines.flow.MutableSharedFlow<String>(
        extraBufferCapacity = 8,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST
    )

    /** 사용자가 직접 연결을 해제했을 때 상대 앱에 알린다 */
    fun notifyDisconnected(context: Context, mac: String) {
        runCatching {
            val intent = Intent(ACTION_DISCONNECT_DEVICE).setPackage(PEER_PACKAGE).putExtra(EXTRA_MAC, mac)
                .putExtra(EXTRA_SENT_AT, System.currentTimeMillis())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // 받는 쪽이 보낸 앱을 확인할 수 있게 정체를 밝힌다
                val options = BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle()
                context.sendBroadcast(intent, null, options)
            } else {
                context.sendBroadcast(intent)
            }
        }.onSuccess { Log.d(TAG, "sent disconnect notice to $PEER_PACKAGE: mac=$mac (상대 앱이 받는지는 상대 쪽 로그로 확인)") }
            .onFailure { Log.w(TAG, "notify failed: ${it.message}") }
    }
}

/**
 * 상대 앱(Music)이 보낸 "사용자가 직접 해제함" 알림을 받는다. AndroidManifest 에 선언되어 있어 앱이 백그라운드에 있어도
 * 바로 받는다. 프로세스가 없으면 시작되는데, 이때 Application 이 시스템 연결 복원을 시작할 수 있으므로 연결 중인 것도 취소한다.
 * 사용자가 직접 해제한 것과 달리 상대 앱에 다시 알리지 않는다 (BleViewModel.disconnect 를 거치지 않는다).
 */
class PeerDisconnectReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val tag = DeviceDisconnectSync.TAG
        if (intent.action != DeviceDisconnectSync.ACTION_DISCONNECT_DEVICE) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val sender = sentFromPackage
            if (sender != null && sender != DeviceDisconnectSync.PEER_PACKAGE) {
                Log.w(tag, "ignored: disconnect notice from unexpected app $sender")
                return
            }
        }
        val mac = intent.getStringExtra(DeviceDisconnectSync.EXTRA_MAC)
        val sentAt = intent.getLongExtra(DeviceDisconnectSync.EXTRA_SENT_AT, 0L)
        val ageMs = if (sentAt > 0L) System.currentTimeMillis() - sentAt else -1L
        Log.d(tag, "received disconnect notice: mac=$mac ageMs=$ageMs")
        if (mac == null) return
        if (ageMs > DeviceDisconnectSync.STALE_AFTER_MS) {
            // 그 사이 다시 연결했을 수 있어서, 오래된 알림으로 새 연결을 끊지 않는다
            Log.d(tag, "ignored: stale notice (${ageMs}ms old)")
            return
        }
        // 사용자가 상대 앱에서 직접 끊었으니 이 앱도 이번 실행 동안 자동으로 다시 붙이지 않는다
        DeviceDisconnectSync.userDisconnectedMacs += mac
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_CONNECT)
            != PackageManager.PERMISSION_GRANTED) {
            Log.d(tag, "ignored: BLUETOOTH_CONNECT not granted")
            return
        }
        runCatching {
            val device = LSBluetooth.connectedDevices().firstOrNull { it.mac.equals(mac, ignoreCase = true) }
            if (device != null) {
                Log.d(tag, "disconnecting $mac by peer request")
                device.stopTimeline()
                device.disconnect()
                // 화면 연결 상태는 BleViewModel 이 이 알림을 받아 바로 정리한다
                DeviceDisconnectSync.peerDisconnects.tryEmit(device.mac)
            } else {
                val key = LSBluetooth.observeConnectionStates().value.keys.firstOrNull { it.equals(mac, ignoreCase = true) }
                if (key != null && LSBluetooth.observeConnectionStates().value[key] is ConnectionState.Connecting) {
                    Log.d(tag, "cancelling in-progress connection to $mac by peer request")
                    Device(key).disconnect()
                } else {
                    Log.d(tag, "ignored: no connected device with mac=$mac in this app")
                }
            }
        }.onFailure { Log.w(tag, "disconnect failed: ${it.message}") }
    }
}
