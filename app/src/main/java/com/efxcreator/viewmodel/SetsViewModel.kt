package com.efxcreator.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.efxcreator.data.PatternRepository
import com.efxcreator.data.PreferencesManager
import com.efxcreator.model.BuiltInPatterns
import com.efxcreator.data.SetRepository
import com.efxcreator.music.sets.EffectRuleSet
import com.efxcreator.music.sets.GenerationOptions
import com.efxcreator.music.sets.PaletteSet
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/** 이펙트 세트 / 팔레트 세트 관리 (내장 + 사용자) 와 마지막 선택 기억 */
class SetsViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = SetRepository(application)
    private val prefs = PreferencesManager(application)

    private val _effectSets = MutableStateFlow(repository.allEffectSets())
    val effectSets: StateFlow<List<EffectRuleSet>> = _effectSets.asStateFlow()

    private val _paletteSets = MutableStateFlow(repository.allPaletteSets())
    val paletteSets: StateFlow<List<PaletteSet>> = _paletteSets.asStateFlow()

    val lastEffectSetId: String get() = prefs.lastEffectSetId
    val lastPaletteSetId: String get() = prefs.lastPaletteSetId

    /** 곡에 마지막으로 적용한 팔레트 세트 id. 기록이 없으면 마지막으로 고른 팔레트 세트. */
    fun songPaletteSetId(projectId: String): String =
        prefs.getSongPaletteSetId(projectId) ?: prefs.lastPaletteSetId

    fun songEffectSetId(projectId: String): String =
        prefs.getSongEffectSetId(projectId) ?: prefs.lastEffectSetId

    fun rememberSongEffectSet(projectId: String, effectSetId: String?) =
        prefs.setSongEffectSetId(projectId, effectSetId.orEmpty())

    fun rememberSongPalette(projectId: String, paletteSetId: String?) =
        prefs.setSongPaletteSetId(projectId, paletteSetId.orEmpty())

    // 세트 파일 읽기/쓰기는 IO 스레드에서 한 번에 하나씩 한다
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val ioSerial = Dispatchers.IO.limitedParallelism(1)

    /** [change] 를 IO 스레드에서 저장하고 목록을 다시 읽는다 */
    private fun mutate(change: () -> Unit) {
        viewModelScope.launch {
            val (effects, palettes) = withContext(ioSerial) {
                change()
                repository.allEffectSets() to repository.allPaletteSets()
            }
            _effectSets.value = effects
            _paletteSets.value = palettes
        }
    }

    // ── 이펙트 세트 ─────────────────────────────────────────

    fun newEffectSetId(): String = UUID.randomUUID().toString()

    fun saveEffectSet(set: EffectRuleSet) {
        mutate { repository.upsertEffectSet(set.copy(builtIn = false)) }
    }

    fun deleteEffectSet(id: String) {
        if (prefs.lastEffectSetId == id) prefs.lastEffectSetId = ""
        mutate { repository.deleteEffectSet(id) }
    }

    // ── 팔레트 세트 ─────────────────────────────────────────

    fun newPaletteSetId(): String = UUID.randomUUID().toString()

    fun savePaletteSet(set: PaletteSet) {
        mutate { repository.upsertPaletteSet(set.copy(builtIn = false)) }
    }

    fun deletePaletteSet(id: String) {
        if (prefs.lastPaletteSetId == id) prefs.lastPaletteSetId = ""
        mutate { repository.deletePaletteSet(id) }
    }

    // ── 선택 ────────────────────────────────────────────────

    /** 선택을 기억하고 생성 옵션으로 변환한다. id 가 null/빈 문자열이면 자동. */
    fun rememberSelection(effectSetId: String?, paletteSetId: String?): GenerationOptions {
        prefs.lastEffectSetId = effectSetId.orEmpty()
        prefs.lastPaletteSetId = paletteSetId.orEmpty()
        // 조건부 규칙이 이펙트 라이브러리의 이펙트를 가리킬 수 있으므로 함께 넘긴다
        val patterns = BuiltInPatterns.ALL + PatternRepository(getApplication()).load().filterNot { it.builtIn }
        return repository.resolveOptions(effectSetId, paletteSetId).copy(patterns = patterns)
    }
}
