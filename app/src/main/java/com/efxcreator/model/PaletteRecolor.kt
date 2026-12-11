package com.efxcreator.model

import com.efxcreator.music.effect.EffectMatchingEngine
import com.lightstick.efx.EfxEntry
import com.lightstick.types.Color as LSColor

/**
 * 곡의 팔레트를 바꿀 때 이미 타임라인에 놓인 이펙트의 색을 새 팔레트로 바꾼다.
 *
 * 타임라인 엔트리는 RGB 값만 갖고 어떤 역할(대표색·보조색1~3)이었는지는 저장하지 않으므로,
 * 옛 팔레트가 만들어 내는 색과 새 팔레트의 같은 자리 색을 짝지어 바꾼다.
 * 역할 4색이 먼저고, 그다음 엔진이 파생해 쓰는 색(어두운 톤·배경색·순환색·색 표)이다.
 * 검정·흰색과 팔레트에 없는 색(사용자가 직접 고른 색)은 그대로 둔다.
 */
object PaletteRecolor {

    /** 옛 팔레트 색 → 새 팔레트의 같은 자리 색. 먼저 나온 짝이 이긴다(역할 4색 우선). */
    fun colorMap(old: EffectMatchingEngine.Palette, new: EffectMatchingEngine.Palette): Map<LSColor, LSColor> {
        val map = LinkedHashMap<LSColor, LSColor>()
        val fixed = setOf(LSColor(0, 0, 0), LSColor(255, 255, 255))
        fun put(a: LSColor?, b: LSColor?) {
            if (a == null || b == null || a == b || a in fixed) return
            map.putIfAbsent(a, b)
        }
        fun putAll(a: List<LSColor>?, b: List<LSColor>?) {
            if (a == null || b == null) return
            a.zip(b).forEach { (x, y) -> put(x, y) }
        }
        putAll(old.roleColors, new.roleColors)
        put(old.chorusBg, new.chorusBg)
        putAll(old.onPulseBg, new.onPulseBg)
        put(old.breathSet.fg, new.breathSet.fg)
        put(old.breathSet.bg, new.breathSet.bg)
        put(old.verseBlinkBg, new.verseBlinkBg)
        putAll(old.colorGroup, new.colorGroup)
        putAll(old.verseBlinkFgCycle, new.verseBlinkFgCycle)
        putAll(old.chorusColors, new.chorusColors)
        val oe = old.explicit
        val ne = new.explicit
        if (oe != null && ne != null) {
            listOf(
                oe.onPulse to ne.onPulse, oe.blink to ne.blink, oe.chorus to ne.chorus,
                oe.breathVerse to ne.breathVerse, oe.breathBridgeBallad to ne.breathBridgeBallad,
                oe.breathDefault to ne.breathDefault, oe.freeze to ne.freeze
            ).forEach { (a, b) ->
                putAll(a.fgCycle, b.fgCycle)
                put(a.bg, b.bg)
                putAll(a.bgCycle, b.bgCycle)
            }
        }
        return map
    }

    /** [map] 에 있는 전경색·배경색만 바꾼다. 바뀌지 않은 엔트리는 같은 객체를 그대로 돌려준다. */
    fun recolor(entries: List<EfxEntry>, map: Map<LSColor, LSColor>): List<EfxEntry> {
        if (map.isEmpty()) return entries
        return entries.map { e ->
            val fg = map[e.payload.color]
            val bg = map[e.payload.backgroundColor]
            if (fg == null && bg == null) e
            else e.copy(payload = e.payload.copy(color = fg ?: e.payload.color, backgroundColor = bg ?: e.payload.backgroundColor))
        }
    }
}
