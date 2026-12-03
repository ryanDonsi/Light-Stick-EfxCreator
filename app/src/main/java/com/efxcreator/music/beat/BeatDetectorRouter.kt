package com.efxcreator.music.beat

import android.media.AudioFormat
import android.media.MediaCodec
import java.nio.ByteOrder
import android.media.MediaExtractor
import android.media.MediaFormat
import com.efxcreator.core.Log
import com.efxcreator.music.AutoTimelineConfig
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * BeatDetector 버전 라우터.
 *
 * [detect] (filePath 오버로드)를 통해 버전에 관계없이 단일 진입점으로 호출.
 * 내부에서 오디오 디코딩 + BeatDetector 실행 + Envelope 추출을 단일 pass로 처리하며
 * [BeatInfo.envelopes]에 SectionDetector용 4밴드 Envelope을 포함해 반환한다.
 *
 *  V1 : BeatDetectorV1 (IIR 3밴드 ODF + Autocorrelation + log-normal prior, PCM, hopMs=10ms)
 *  V3 : BeatDetectorV3 (Tempogram 기반 BPM 탐지, PCM, hopMs=10ms) — 기본값
 *  (V0/V2는 EfxCreator 포팅 범위에서 제외)
 */
object BeatDetectorRouter {

    private const val TAG = "AutoTimeline_BeatDetectorRouter"

    // IIR 필터 계수 (SectionDetector/MusicStyleClassifier 공통)
    private const val LOW_ALPHA     = 0.12f
    private const val MID_LP1_ALPHA = 0.35f
    private const val MID_LP2_ALPHA = 0.08f
    private const val HIGH_ALPHA    = 0.40f

    private const val MAX_PCM_SECS = 600L  // 10분 OOM 방지

    // =========================================================================
    // 공개 데이터 클래스
    // =========================================================================

    /** SectionDetector 입력용 4밴드 Envelope */
    data class AudioEnvelopes(
        val low:  List<Float>,
        val mid:  List<Float>,
        val full: List<Float>,
        val high: List<Float>,
        val hopMs:      Long,
        val sampleRate: Int
    )

    /** 생성기에서 공통으로 사용하는 정규화 결과 */
    data class BeatInfo(
        val beats:       List<Beat>,
        val beatMs:      Long,
        val beatsPerBar: Int,
        val downbeatMs:  Long,
        /** SectionDetector / MusicStyleClassifier 용 4밴드 Envelope (항상 포함) */
        val envelopes:   AudioEnvelopes? = null
    ) {
        data class Beat(val timeMs: Long, val confidence: Float)
        val beatTimesMs: List<Long> get() = beats.map { it.timeMs }
    }

    // =========================================================================
    // 통합 진입점 — 파일 경로 기반, 버전 자동 분기
    // =========================================================================

    /**
     * 파일 경로를 받아 버전에 맞는 BeatDetector를 실행하고 [BeatInfo]를 반환한다.
     * [BeatInfo.envelopes]에 SectionDetector용 4밴드 Envelope이 포함된다.
     *
     * @param version [AutoTimelineConfig.BEAT_DETECTOR_VERSION] 기본값 사용
     * @param hopMs   Envelope hop 간격 ms ([AutoTimelineConfig.beatDetectorHopMs] 기본값)
     * @param context Android context for saving analysis data (V3만 사용)
     */
    fun detect(
        filePath:  String,
        version:   Int  = AutoTimelineConfig.BEAT_DETECTOR_VERSION,
        hopMs:     Long = AutoTimelineConfig.beatDetectorHopMs(AutoTimelineConfig.BEAT_DETECTOR_VERSION),
        minBeatMs: Long,
        maxBeatMs: Long,
        context: android.content.Context? = null,
        /** V3 만: 지정하면 이 비트 간격(ms)으로 비트를 다시 추적한다 */
        forcedBpm: Double? = null,
        gridFit: Boolean = true
    ): BeatInfo = when (version) {
        1    -> detectV1(filePath, hopMs, minBeatMs, maxBeatMs)
        else -> detectV3(filePath, hopMs, minBeatMs, maxBeatMs, context, forcedBpm, gridFit)
    }

    // =========================================================================
    // 버전별 내부 구현
    // =========================================================================

    /** V1: PCM + 4밴드 Envelope 단일 pass → BeatDetectorV1.detectPcm */
    private fun detectV1(filePath: String, hopMs: Long, minBeatMs: Long, maxBeatMs: Long): BeatInfo {
        val decoded = decodeWithEnvelopes(filePath, hopMs, collectPcm = true)
        if (decoded.full.isEmpty()) return emptyBeatInfo()
        val songTitle = java.io.File(filePath).nameWithoutExtension
        val r = BeatDetectorV1.detectPcm(
            decoded.pcm, decoded.sampleRate,
            BeatDetectorV1.Params(
                hopMs     = hopMs,
                minBeatMs = minBeatMs.coerceAtLeast(375L),
                maxBeatMs = maxBeatMs.coerceAtMost(1000L)
            ),
            songTitle
        )
        return BeatInfo(
            beats       = r.beats.map { BeatInfo.Beat(it.timeMs, it.confidence) },
            beatMs      = r.beatMs,
            beatsPerBar = r.timeSignature.beatsPerBar,
            downbeatMs  = (r.beats.firstOrNull()?.timeMs ?: 0L) + r.downbeatOffsetMs,
            envelopes   = decoded.toAudioEnvelopes(hopMs)
        )
    }

    /** V3: Tempogram 기반 BPM 탐지 → BeatDetectorV3.detectPcm (V1처럼 PCM 직접 처리) */
    private fun detectV3(filePath: String, hopMs: Long, minBeatMs: Long, maxBeatMs: Long, context: android.content.Context? = null, forcedBpm: Double? = null, gridFit: Boolean = true): BeatInfo {
        val decoded = decodeWithEnvelopes(filePath, hopMs, collectPcm = true)
        if (decoded.pcm.isEmpty()) return emptyBeatInfo()
        val songTitle = java.io.File(filePath).nameWithoutExtension
        val r = BeatDetectorV3.detectPcm(
            decoded.pcm, decoded.sampleRate,
            BeatDetectorV3.Params(
                hopMs     = hopMs,
                minBeatMs = minBeatMs.coerceAtLeast(375L),
                maxBeatMs = maxBeatMs.coerceAtMost(1000L),
                useTempogram = true,
                forcedBpm = forcedBpm,
                gridFit = gridFit
            ),
            songTitle,
            context
        )
        return BeatInfo(
            beats       = r.beats.map { BeatInfo.Beat(it.timeMs, it.confidence) },
            beatMs      = r.beatMs,
            beatsPerBar = r.timeSignature.beatsPerBar,
            downbeatMs  = (r.beats.firstOrNull()?.timeMs ?: 0L) + r.downbeatOffsetMs,
            envelopes   = decoded.toAudioEnvelopes(hopMs)
        )
    }

    // =========================================================================
    // 오디오 디코딩 — 단일 pass로 4밴드 Envelope + PCM 동시 추출
    // =========================================================================

    private data class DecodeResult(
        val low:  List<Float>,
        val mid:  List<Float>,
        val full: List<Float>,
        val high: List<Float>,
        val pcm:        FloatArray,
        val sampleRate: Int
    ) {
        fun toAudioEnvelopes(hopMs: Long) =
            AudioEnvelopes(low, mid, full, high, hopMs, sampleRate)
    }

    private fun decodeWithEnvelopes(
        filePath:   String,
        hopMs:      Long,
        collectPcm: Boolean
    ): DecodeResult {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        return try {
            extractor.setDataSource(filePath)
            var trackIndex = -1; var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    trackIndex = i; format = f; break
                }
            }
            if (trackIndex < 0 || format == null) {
                extractor.release()
                return DecodeResult(emptyList(), emptyList(), emptyList(), emptyList(), FloatArray(0), 44100)
            }
            extractor.selectTrack(trackIndex)
            val mime         = format.getString(MediaFormat.KEY_MIME)!!
            // 디코더 출력 형식은 INFO_OUTPUT_FORMAT_CHANGED 로 확정된다(채널 수·샘플레이트가 컨테이너 값과 다를 수 있고,
            // 기기/코덱에 따라 16bit 가 아니라 float PCM 으로 나올 수도 있다). 처음에는 컨테이너 값으로 시작한다.
            var sampleRate   = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channelCount = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var floatPcm     = false
            var hopSamples   = (sampleRate.toLong() * hopMs / 1000L).toInt().coerceAtLeast(1)
            val maxPcmSamp   = if (collectPcm) (sampleRate * MAX_PCM_SECS).toInt() else 0
            var stepBytes    = channelCount * 2

            // Pre-allocate PCM as primitive FloatArray to avoid boxing overhead (4 bytes vs 16 bytes per sample)
            val durationUs   = if (collectPcm && format.containsKey(MediaFormat.KEY_DURATION))
                format.getLong(MediaFormat.KEY_DURATION) else -1L
            val estPcmSamp   = if (collectPcm) {
                if (durationUs > 0) (sampleRate * durationUs / 1_000_000L).toInt().coerceAtMost(maxPcmSamp)
                else maxPcmSamp
            } else 0
            val pcmArray     = if (collectPcm) FloatArray(estPcmSamp) else null
            var pcmPos       = 0

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0); codec.start()

            val est     = (sampleRate.toLong() * 300L / hopSamples).toInt()
            // Float 를 박싱하지 않도록 기본형 배열에 모은다
            val outLow  = FloatBuf(est); val outMid  = FloatBuf(est)
            val outFull = FloatBuf(est); val outHigh = FloatBuf(est)

            var lowZ = 0f; var midLP1 = 0f; var midLP2 = 0f; var highLP = 0f
            var lowSumSq = 0f; var midSumSq = 0f; var fullSumSq = 0f; var highSumSq = 0f
            var winPos = 0

            val bufferInfo = MediaCodec.BufferInfo()
            var sawInputEOS = false; var sawOutputEOS = false

            while (!sawOutputEOS) {
                if (!sawInputEOS) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!; buf.clear()
                        val sz = extractor.readSampleData(buf, 0)
                        if (sz < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            sawInputEOS = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sz, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(bufferInfo, 10_000)
                when {
                    outIdx >= 0 -> {
                        val buf = codec.getOutputBuffer(outIdx)
                        if (buf != null && bufferInfo.size > 0) {
                            // 버퍼를 바이트 배열로 복사하지 않고 그 자리에서 읽는다
                            buf.order(ByteOrder.LITTLE_ENDIAN)
                            val end = bufferInfo.offset + bufferInfo.size
                            var i = bufferInfo.offset
                            while (i + stepBytes <= end) {
                                var monoSum = 0f
                                if (floatPcm) {
                                    for (c in 0 until channelCount) monoSum += buf.getFloat(i + c * 4)
                                } else {
                                    for (c in 0 until channelCount) monoSum += buf.getShort(i + c * 2) / 32768f
                                }
                                val mono = monoSum / channelCount
                                if (pcmArray != null && pcmPos < pcmArray.size) pcmArray[pcmPos++] = mono
                                lowZ   += LOW_ALPHA     * (mono - lowZ)
                                midLP1 += MID_LP1_ALPHA * (mono - midLP1)
                                midLP2 += MID_LP2_ALPHA * (mono - midLP2)
                                highLP += HIGH_ALPHA    * (mono - highLP)
                                val lv = abs(lowZ); val mv = abs(midLP1 - midLP2)
                                val fv = abs(mono); val hv = abs(mono - highLP)
                                lowSumSq += lv*lv; midSumSq += mv*mv
                                fullSumSq += fv*fv; highSumSq += hv*hv
                                winPos++
                                if (winPos >= hopSamples) {
                                    val n = hopSamples.toFloat()
                                    outLow  += sqrt(lowSumSq  / n); outMid  += sqrt(midSumSq  / n)
                                    outFull += sqrt(fullSumSq / n); outHigh += sqrt(highSumSq / n)
                                    lowSumSq = 0f; midSumSq = 0f; fullSumSq = 0f; highSumSq = 0f; winPos = 0
                                }
                                i += stepBytes
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) sawOutputEOS = true
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val out = codec.outputFormat
                        if (out.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channelCount = out.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        if (out.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sampleRate = out.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        floatPcm = out.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                            out.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                        stepBytes = channelCount * (if (floatPcm) 4 else 2)
                        hopSamples = (sampleRate.toLong() * hopMs / 1000L).toInt().coerceAtLeast(1)
                        Log.d(TAG, "decoder output: ${sampleRate}Hz ch=$channelCount float=$floatPcm")
                    }
                }
            }
            codec.stop(); codec.release(); extractor.release()

            if (winPos > 0) {
                val n = winPos.toFloat()
                outLow += sqrt(lowSumSq / n); outMid += sqrt(midSumSq / n)
                outFull += sqrt(fullSumSq / n); outHigh += sqrt(highSumSq / n)
            }
            DecodeResult(
                low  = normalize(outLow),  mid  = normalize(outMid),
                full = normalize(outFull), high = normalize(outHigh),
                pcm        = if (pcmArray != null) { if (pcmPos < pcmArray.size) pcmArray.copyOf(pcmPos) else pcmArray } else FloatArray(0),
                sampleRate = sampleRate
            )
        } catch (t: Throwable) {
            Log.e(TAG, "decodeWithEnvelopes fail: ${t.message}")
            try { codec?.stop()    } catch (_: Throwable) {}
            try { codec?.release() } catch (_: Throwable) {}
            try { extractor.release() } catch (_: Throwable) {}
            DecodeResult(emptyList(), emptyList(), emptyList(), emptyList(), FloatArray(0), 44100)
        }
    }

    // =========================================================================
    // 유틸리티
    // =========================================================================

    /** 늘어나는 FloatArray (ArrayList<Float> 의 박싱 없이 엔벨로프를 모은다) */
    private class FloatBuf(capacity: Int) {
        var data = FloatArray(capacity.coerceAtLeast(16)); private set
        var size = 0; private set
        operator fun plusAssign(v: Float) {
            if (size == data.size) data = data.copyOf(data.size * 2)
            data[size++] = v
        }
    }

    /** 5칸 이동 평균 후 최댓값으로 0..1 정규화. 결과는 FloatArray 를 감싼 목록이다. */
    private fun normalize(src: FloatBuf): List<Float> {
        val n = src.size
        if (n == 0) return emptyList()
        val a = src.data
        val out = FloatArray(n)
        val half = 2
        var mx = 0f
        for (i in 0 until n) {
            val s = max(0, i - half); val e = minOf(n - 1, i + half)
            var sum = 0f
            for (j in s..e) sum += a[j]
            out[i] = sum / (e - s + 1)
            if (out[i] > mx) mx = out[i]
        }
        if (mx <= 1e-6f) return FloatArray(n).asList()
        for (i in 0 until n) out[i] = (out[i] / mx).coerceIn(0f, 1f)
        return out.asList()
    }

    private fun emptyBeatInfo() = BeatInfo(emptyList(), 500L, 4, 0L, null)
}
