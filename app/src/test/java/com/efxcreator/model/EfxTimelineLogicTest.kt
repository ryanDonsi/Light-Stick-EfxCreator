package com.efxcreator.model

import com.efxcreator.ui.editor.TimelineMath
import com.lightstick.efx.EfxEntry
import com.lightstick.types.Color
import com.lightstick.types.EffectType
import com.lightstick.types.LSEffectPayload
import org.junit.Assert.assertEquals
import org.junit.Test

class EfxTimelineLogicTest {

    private fun entry(ts: Long, r: Int, duration: Int = 0) = EfxEntry(
        timestampMs = ts,
        payload = LSEffectPayload(
            effectType = EffectType.ON, color = Color(r, 0, 0), backgroundColor = Color(0, 0, 0),
            period = 0, spf = 100, fade = 100, randomColor = 0, randomDelay = 0,
            duration = duration, effectIndex = 0
        )
    )

    @Test
    fun effectIndexWrapsAfter255() {
        assertEquals(1, EfxDurations.indexFor(0))
        assertEquals(255, EfxDurations.indexFor(254))
        assertEquals(0, EfxDurations.indexFor(255))
    }

    @Test
    fun blocksEndAtNextEffectOrSongEnd() {
        val list = listOf(entry(0, 1), entry(1_000, 2), entry(2_500, 3))
        val blocks = TimelineMath.blocks(list, 4_000)
        assertEquals(listOf(0L to 1_000L, 1_000L to 2_500L, 2_500L to 4_000L), blocks.map { it.startMs to it.endMs })
    }

    @Test
    fun shortenedDurationEndsBlockEarly() {
        // 30 tick = 300ms 로 일부러 짧게 지정한 이펙트는 다음 이펙트 전에 끝난다
        val list = listOf(entry(0, 1, duration = 30), entry(1_000, 2))
        assertEquals(300L, TimelineMath.blocks(list, 2_000)[0].endMs)
    }

    @Test
    fun timelineFramesSendZeroDurationWhenEffectReachesNext() {
        val list = listOf(entry(0, 1, duration = 200), entry(1_000, 2, duration = 30), entry(2_000, 3))
        val sent = EfxDurations.timelineFrames(list).map { LSEffectPayload.fromByteArray(it.second).duration }
        // 첫 이펙트는 다음 이펙트까지 이어지므로 0, 두 번째는 일부러 짧게 둔 값을 그대로 보낸다
        assertEquals(listOf(0, 30, 0), sent)
    }

    @Test
    fun clampStoresZeroWhenEffectReachesNext() {
        // 다음 이펙트에 닿거나 넘는 값은 0(다음까지 유지)으로, 일찍 끝나는 값은 그대로 저장한다
        val list = listOf(entry(0, 1, duration = 100), entry(1_000, 2, duration = 30), entry(2_000, 3, duration = 500))
        assertEquals(listOf(0, 30, 500), EfxDurations.clamp(list).map { it.payload.duration })
    }

    @Test
    fun fillFullStoresZero() {
        val list = listOf(entry(1_000, 2), entry(0, 1))
        assertEquals(listOf(0, 0), EfxDurations.fillFull(list).map { it.payload.duration })
    }

    @Test
    fun stampEffectIndexGivesIdenticalFramesDifferentIndices() {
        // 같은 이펙트가 연속돼도 20바이트가 달라야 응원봉이 버리지 않는다
        val list = listOf(entry(0, 1), entry(1_000, 1), entry(2_000, 1))
        var n = 253
        val stamped = EfxDurations.stampEffectIndex(EfxDurations.timelineFrames(list)) { n = (n % 255) + 1; n }
        assertEquals(listOf(254, 255, 1), stamped.map { LSEffectPayload.fromByteArray(it.second).effectIndex })
        assertEquals(list.map { it.timestampMs }, stamped.map { it.first })
    }

    @Test
    fun movingThirdToFrontReordersWithoutGaps() {
        // 1/2/3/4 에서 3 을 맨 앞으로 옮기면 3/1/2/4 로 빈틈 없이 이어진다 (EfxMoves 설명의 예)
        val list = listOf(entry(0, 1), entry(1_000, 2), entry(2_000, 3), entry(3_000, 4))
        val r = EfxMoves.move(list, listOf(2), -2_000, 4_000)!!
        val order = r.entries.sortedBy { it.timestampMs }.map { it.timestampMs to it.payload.color.r }
        assertEquals(listOf(0L to 3, 1_000L to 1, 2_000L to 2, 3_000L to 4), order)
    }
}
