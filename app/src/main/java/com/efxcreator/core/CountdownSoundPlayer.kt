package com.efxcreator.core

import android.media.AudioFormat
import android.media.AudioAttributes
import android.media.AudioTrack
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.sin

/**
 * 카운트다운 비프음 플레이어.
 * 단일 영구 스레드와 미리 만든 AudioTrack 을 유지해 스레드 시작/AudioTrack 초기화 지연 없이
 * 즉시 재생한다. 이전 구현에서 첫 비프음이 잘려 들리던 문제를 해결한다.
 * 비프음 요청이 [IDLE_PAUSE_MS] 동안 없으면 트랙을 멈춰 빈 오디오를 계속 재생하지 않는다.
 */
class CountdownSoundPlayer {

    private companion object {
        const val IDLE_PAUSE_MS = 3_000L
    }

    private val sampleRate = 44100

    // 미리 생성해 두어 호출 시 즉시 큐에 삽입
    private val shortBeepSamples = buildSamples(hz = 1000f, durationMs = 100)
    private val longBeepSamples  = buildSamples(hz = 1000f, durationMs = 600)

    private val queue  = LinkedBlockingQueue<ShortArray>(8)
    private val worker: Thread

    init {
        worker = Thread {
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setBufferSizeInBytes(minBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            try {
                while (!Thread.currentThread().isInterrupted) {
                    // 비프음이 이어지는 동안(카운트다운)은 재생 상태를 유지해 바로 소리가 나게 하고,
                    // 한동안 요청이 없으면 멈춰 둔다 (예전에는 앱이 떠 있는 내내 빈 오디오를 재생했다)
                    val samples = queue.poll(IDLE_PAUSE_MS, TimeUnit.MILLISECONDS)
                    if (samples == null) {
                        if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                            track.pause()
                            track.flush()
                        }
                        // 다음 요청까지 기다린다
                        val next = queue.take()
                        track.play()
                        track.write(next, 0, next.size)
                        continue
                    }
                    if (track.playState != AudioTrack.PLAYSTATE_PLAYING) track.play()
                    track.write(samples, 0, samples.size)
                }
            } catch (_: InterruptedException) {
            } finally {
                runCatching { track.stop() }
                track.release()
            }
        }
        worker.isDaemon = true
        worker.start()
    }

    // Non-blocking: just enqueues the pre-generated samples
    fun playShortBeep() { queue.offer(shortBeepSamples) }
    fun playLongBeep()  { queue.offer(longBeepSamples)  }

    fun release() {
        worker.interrupt()
        try { worker.join(300) } catch (_: InterruptedException) {}
    }

    private fun buildSamples(hz: Float, durationMs: Int): ShortArray {
        val n       = sampleRate * durationMs / 1000
        val fadeIn  = (sampleRate * 0.005).toInt()  // 5ms
        val fadeOut = (sampleRate * 0.020).toInt()  // 20ms
        return ShortArray(n) { i ->
            val env = when {
                i < fadeIn      -> i.toDouble() / fadeIn
                i > n - fadeOut -> (n - i).toDouble() / fadeOut
                else            -> 1.0
            }
            (sin(2.0 * PI * hz * i / sampleRate) * Short.MAX_VALUE * 0.75 * env)
                .toInt().toShort()
        }
    }
}
