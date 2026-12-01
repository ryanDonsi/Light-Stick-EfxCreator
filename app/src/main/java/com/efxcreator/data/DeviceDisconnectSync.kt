package com.efxcreator.data

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.app.BroadcastOptions
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.lightstick.LSBluetooth

/**
 * 같은 태블릿의 다른 앱(Light-Stick-Music)과 응원봉 "연결 해제"를 맞춘다.
 *
 * 안드로이드는 한 앱이 연결을 끊어도 다른 앱이 연결을 쥐고 있으면 물리 연결을 유지하므로, 사용자가 직접 해제했을 때
 * 상대 앱에 알려서(명시적 브로드캐스트) 상대도 같은 기기의 연결을 끊게 한다. 받은 쪽은 다시 알리지 않는다(반복 방지).
 *
 * - 동작 이름과 값은 Music 과 같아야 한다: action [ACTION_DISCONNECT_DEVICE], extra [EXTRA_MAC] (String)
 * - 받는 쪽은 앱이 실행 중일 때만 등록되어 있다 (실행 중이 아니면 끊을 연결도 없다)
 * - 누구나 보낼 수 있는 동작이지만 하는 일이 "연결 해제"뿐이라 위험은 낮다. 그래도 Android 14 이상에서는
 *   보낸 앱이 자기 정체를 밝힌 경우([BroadcastReceiver.getSentFromPackage]) 상대 앱이 아니면 무시하고,
 *   이 앱이 보낼 때도 정체를 밝힌다. 정체를 밝히지 않은 알림(옛 Music 버전)은 호환을 위해 지금처럼 받는다.
 *   완전히 막으려면 두 앱에 같은 signature 권한을 선언해 보내고 받을 때 요구해야 한다 (두 앱 서명이 같아야 함).
 */
object DeviceDisconnectSync {

    private const val TAG = "DeviceDisconnectSync"
    const val ACTION_DISCONNECT_DEVICE = "com.lightstick.action.DISCONNECT_DEVICE"
    const val EXTRA_MAC = "mac"
    /** 보낸 시각(System.currentTimeMillis, Long). 앱이 백그라운드에 있으면 알림이 늦게 도착할 수 있어서 오래된 알림을 걸러낸다 */
    const val EXTRA_SENT_AT = "sentAt"
    private const val STALE_AFTER_MS = 10_000L

    /** 연동 대상 앱 */
    private const val PEER_PACKAGE = "com.lightstick.music"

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

    /** 상대 앱이 보낸 해제 알림을 받는다 (앱 시작 때 한 번 등록) */
    fun register(context: Context) {
        val app = context.applicationContext
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (intent.action != ACTION_DISCONNECT_DEVICE) return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    val sender = sentFromPackage
                    if (sender != null && sender != PEER_PACKAGE) {
                        Log.w(TAG, "ignored: disconnect notice from unexpected app $sender")
                        return
                    }
                }
                val mac = intent.getStringExtra(EXTRA_MAC)
                // 앱이 백그라운드(캐시) 상태이면 알림이 늦게 도착한다: 보낸 시각이 있으면 얼마나 늦었는지 남기고, 너무 오래된 것은 무시한다
                val sentAt = intent.getLongExtra(EXTRA_SENT_AT, 0L)
                val ageMs = if (sentAt > 0L) System.currentTimeMillis() - sentAt else -1L
                Log.d(TAG, "received disconnect notice: mac=$mac ageMs=$ageMs")
                if (mac == null) return
                if (ageMs > STALE_AFTER_MS) {
                    // 그 사이 다시 연결했을 수 있어서, 오래된 알림으로 새 연결을 끊지 않는다
                    Log.d(TAG, "ignored: stale notice (${ageMs}ms old)")
                    return
                }
                if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_CONNECT)
                    != PackageManager.PERMISSION_GRANTED) {
                    Log.d(TAG, "ignored: BLUETOOTH_CONNECT not granted")
                    return
                }
                // 사용자가 직접 해제한 경우와 달리 상대 앱에 다시 알리지 않는다 (BleViewModel.disconnect 를 거치지 않는다)
                val device = runCatching { LSBluetooth.connectedDevices().firstOrNull { it.mac == mac } }.getOrNull()
                if (device == null) {
                    Log.d(TAG, "ignored: no connected device with mac=$mac in this app")
                    return
                }
                Log.d(TAG, "disconnecting $mac by peer request")
                runCatching { device.stopTimeline(); device.disconnect() }
                // 화면 상태는 BleViewModel 의 연결 감시(5초 주기)가 끊긴 것을 알아채고 정리한다
            }
        }
        ContextCompat.registerReceiver(
            app, receiver, IntentFilter(ACTION_DISCONNECT_DEVICE), ContextCompat.RECEIVER_EXPORTED
        )
        Log.d(TAG, "receiver registered (action=$ACTION_DISCONNECT_DEVICE)")
    }
}
