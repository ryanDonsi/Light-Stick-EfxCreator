package com.efxcreator.viewmodel

import com.efxcreator.music.EngineInput
import com.efxcreator.music.EngineBeat
import android.app.Application
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.efxcreator.data.EfxRepository
import com.efxcreator.model.EfxProjectMetadata
import com.efxcreator.music.AutoEfxGenerator
import com.efxcreator.music.MusicAnalysis
import com.efxcreator.music.sets.GenerationOptions
import com.efxcreator.model.EfxDurations
import com.efxcreator.model.EfxMoves
import com.efxcreator.model.EfxResize
import com.efxcreator.model.EfxOverwrite
import com.efxcreator.model.PaletteRecolor
import com.lightstick.efx.Efx
import com.lightstick.efx.EfxBody
import com.lightstick.efx.EfxEntry
import com.lightstick.efx.EfxHeader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import com.efxcreator.R
import com.efxcreator.core.Loc

/** 음악 정보 수정에서 고르는 비트 분석 방식 */
enum class BeatMethod {
    /** 분석기가 BPM 과 비트를 스스로 정한다 (곡을 처음 분석할 때와 같은 방식, 기본) */
    AUTO,
    /** 다른 엔진(BeatDetectorV1)으로 BPM 과 비트를 스스로 정한다 (BPM 은 입력하지 않는다) */
    AUTO_V1,
    /** 지정한 BPM 으로 소리의 onset 에 맞춰 다시 추적한다 */
    FORCED,
    /** 지정한 BPM 으로 추적한 뒤 일정한 격자로 맞춘다 (템포가 일정한 곡) */
    FORCED_GRID
}

class EfxEditViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = EfxRepository(application)
    private val context = application

    private val _metadata = MutableStateFlow<EfxProjectMetadata?>(null)
    val metadata: StateFlow<EfxProjectMetadata?> = _metadata.asStateFlow()

    private val _efx = MutableStateFlow<Efx?>(null)
    val efx: StateFlow<Efx?> = _efx.asStateFlow()

    private val _editingEntry = MutableStateFlow<Pair<Int, EfxEntry>?>(null)
    val editingEntry: StateFlow<Pair<Int, EfxEntry>?> = _editingEntry.asStateFlow()

    private val _suggestedName = MutableStateFlow<String?>(null)
    val suggestedName: StateFlow<String?> = _suggestedName.asStateFlow()

    /** 에디터 타임라인용 파형/섹션/비트 분석 결과 (음악이 없거나 분석 전이면 null) */
    private val _analysis = MutableStateFlow<MusicAnalysis?>(null)
    val analysis: StateFlow<MusicAnalysis?> = _analysis.asStateFlow()

    private val _analyzing = MutableStateFlow(false)
    val analyzing: StateFlow<Boolean> = _analyzing.asStateFlow()

    /** 재생/분석에 사용하는 앱 내부 음악 사본 */
    private val _musicFile = MutableStateFlow<File?>(null)
    val musicFile: StateFlow<File?> = _musicFile.asStateFlow()

    /** 이펙트/팔레트 세트 적용(재생성) 진행 중 */
    private val _applying = MutableStateFlow(false)
    val applying: StateFlow<Boolean> = _applying.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private val autoEfxGenerator = AutoEfxGenerator()

    // ── 임시 작업본(draft) + Undo/Redo ─────────────────────────────
    // [efx] 는 화면에 보이는 "작업본"이다. 타임라인 편집은 작업본만 바꾸고, [save] 를 눌러야 파일에 기록된다.
    // 저장된 내용은 [savedEfx] 에 따로 들고 있어 변경 여부(dirty)를 비교한다.

    /** 마지막으로 저장된(디스크와 같은) 내용 */
    private var savedEfx: Efx? = null

    private val undoStack = ArrayDeque<List<EfxEntry>>()
    private val redoStack = ArrayDeque<List<EfxEntry>>()

    private val _canUndo = MutableStateFlow(false)
    val canUndo: StateFlow<Boolean> = _canUndo.asStateFlow()

    private val _canRedo = MutableStateFlow(false)
    val canRedo: StateFlow<Boolean> = _canRedo.asStateFlow()

    /** 저장되지 않은 변경이 있는가 */
    private val _dirty = MutableStateFlow(false)
    val dirty: StateFlow<Boolean> = _dirty.asStateFlow()

    private val _saving = MutableStateFlow(false)
    val saving: StateFlow<Boolean> = _saving.asStateFlow()

    companion object {
        private const val MIN_EDIT_BEAT_MS = 375L   // 160 BPM (분석기 탐색 범위)
        private const val MAX_EDIT_BEAT_MS = 1200L  // 50 BPM
        private const val TAG = "EfxEditViewModel"
        /** Undo 로 되돌릴 수 있는 최대 편집 횟수 */
        private const val MAX_HISTORY = 100
    }

    fun consumeMessage() {
        _message.value = null
    }

    /** 파일 저장을 IO 스레드에서 하고, 실패하면 화면에 알린다. 성공하면 true */
    private suspend fun persist(what: String, block: () -> Unit): Boolean = try {
        withContext(Dispatchers.IO) { block() }
        true
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e(TAG, "$what failed", e)
        _message.value = Loc.str(R.string.efx_edit_view_model_10, e.message)
        false
    }

    fun loadProject(projectId: String) {
        viewModelScope.launch {
            Log.d(TAG, "Loading project: $projectId")

            val (loadedMetadata, loadedEfx) = withContext(Dispatchers.IO) {
                repository.loadProjectMetadata(projectId) to repository.loadEfx(projectId)
            }
            _metadata.value = loadedMetadata

            savedEfx = loadedEfx
            _efx.value = loadedEfx
            undoStack.clear()
            redoStack.clear()
            refreshHistoryFlags()
            if (loadedEfx == null && loadedMetadata != null) {
                _message.value = Loc.str(R.string.efx_edit_view_model_1)
            }

            Log.d(TAG, "Loaded project: ${loadedMetadata?.name}")

            loadMusicAndAnalysis(loadedMetadata)
        }
    }

    /**
     * 앱 내부에 보관된 음악 사본과 분석 결과를 불러온다.
     * 이전 버전 프로젝트(SAF Uri 만 저장)는 가능하면 내부 사본으로 이관하고,
     * 분석 결과가 없으면 백그라운드에서 분석한다.
     */
    private suspend fun loadMusicAndAnalysis(metadata: EfxProjectMetadata?) {
        metadata ?: return
        var file = withContext(Dispatchers.IO) { repository.getStoredMusicFile(metadata.id) }

        val legacyUri = metadata.musicUri
        if (file == null && legacyUri != null) {
            file = withContext(Dispatchers.IO) {
                runCatching { repository.importMusic(metadata.id, legacyUri) }.getOrNull()
            }
            if (file != null) {
                val migrated = metadata.copy(musicUriString = Uri.fromFile(file).toString())
                if (persist("Music migration") { repository.saveProjectMetadata(migrated) }) _metadata.value = migrated
            } else {
                _message.value = Loc.str(R.string.efx_edit_view_model_2)
            }
        }
        _musicFile.value = file
        _analysis.value = withContext(Dispatchers.IO) { repository.loadAnalysis(metadata.id) }

        // 분석 결과가 없거나, 세트 적용에 필요한 엔진 입력이 없는 예전 결과면 다시 분석한다
        if (file != null && _analysis.value?.engineInput == null) runAnalysis(metadata.id, file)
    }

    private suspend fun runAnalysis(projectId: String, file: File) {
        _analyzing.value = true
        try {
            val result = autoEfxGenerator.analyze(file)
            withContext(Dispatchers.IO) { repository.saveAnalysis(projectId, result) }
            _analysis.value = result
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Analysis failed", e)
            _message.value = e.message ?: Loc.str(R.string.auto_efx_generator_2)
        } finally {
            _analyzing.value = false
        }
    }

    fun updateProjectName(newName: String) {
        viewModelScope.launch {
            val currentMetadata = _metadata.value ?: return@launch

            val updatedMetadata = currentMetadata.copy(
                name = newName,
                updatedAt = System.currentTimeMillis()  // ✅ modifiedAt → updatedAt
            )

            if (!persist("Rename") { repository.saveProjectMetadata(updatedMetadata) }) return@launch
            _metadata.value = updatedMetadata

            // 제안 이름 초기화
            _suggestedName.value = null

            Log.d(TAG, "Updated project name to: $newName")
        }
    }

    fun setMusicFile(uri: Uri?) {
        viewModelScope.launch {
            val currentMetadata = _metadata.value ?: return@launch
            val currentEfx = _efx.value ?: return@launch

            if (uri == null) {
                // 음악 제거
                if (!persistMusicId(currentMetadata.id, 0)) return@launch

                // 메타데이터에서 음악 URI 제거
                val updatedMetadata = currentMetadata.copy(
                    musicUriString = null,
                    updatedAt = System.currentTimeMillis()
                )
                if (!persist("Music removal") { repository.saveProjectMetadata(updatedMetadata) }) return@launch
                _metadata.value = updatedMetadata

                // 보관된 음악/분석 결과 삭제
                withContext(Dispatchers.IO) {
                    repository.deleteMusicFiles(currentMetadata.id)
                    repository.deleteAnalysis(currentMetadata.id)
                }
                _musicFile.value = null
                _analysis.value = null

                // 제안 이름 초기화
                _suggestedName.value = null

                Log.d(TAG, "Music removed")
            } else {
                // 앱 내부로 복사 후 그 사본으로 음악 ID 계산 (SDK 사용)
                val file = try {
                    withContext(Dispatchers.IO) { repository.importMusic(currentMetadata.id, uri) }
                } catch (e: Exception) {
                    Log.e(TAG, "Music import failed", e)
                    _message.value = Loc.str(R.string.efx_edit_view_model_3, e.message)
                    return@launch
                }
                val musicId = try {
                    withContext(Dispatchers.IO) { autoEfxGenerator.computeMusicId(file) }
                } catch (e: Exception) {
                    _message.value = e.message ?: Loc.str(R.string.efx_edit_view_model_4)
                    return@launch
                }
                withContext(Dispatchers.IO) { repository.deleteAnalysis(currentMetadata.id) }
                _analysis.value = null
                _musicFile.value = file

                if (!persistMusicId(currentMetadata.id, musicId)) return@launch

                // 메타데이터에 음악 URI 저장
                val updatedMetadata = currentMetadata.copy(
                    musicUriString = Uri.fromFile(file).toString(),
                    updatedAt = System.currentTimeMillis()
                )
                if (!persist("Music change") { repository.saveProjectMetadata(updatedMetadata) }) return@launch
                _metadata.value = updatedMetadata

                // 음악 파일명 추출 및 제안
                val fileName = getMusicFileName(uri)
                if (fileName != null) {
                    _suggestedName.value = fileName
                }

                Log.d(TAG, "Music set with ID: 0x${musicId.toUInt().toString(16).uppercase()}")

                runAnalysis(currentMetadata.id, file)
            }
        }
    }

    private fun getMusicFileName(uri: Uri): String? {
        return try {
            val cursor = context.contentResolver.query(uri, null, null, null, null)
            cursor?.use {
                if (it.moveToFirst()) {
                    val nameIndex = it.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (nameIndex >= 0) {
                        val fileName = it.getString(nameIndex)
                        // 확장자 제거
                        fileName.substringBeforeLast(".")
                    } else null
                } else null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error getting music file name", e)
            null
        }
    }

    /**
     * 이펙트 세트/팔레트 세트를 적용해 타임라인을 다시 생성한다.
     * 저장된 분석 결과를 쓰므로 느린 분석 없이 빠르게 끝난다.
     *
     * @param sectionIndex null 이면 곡 전체, 아니면 [MusicAnalysis.sections] 의 해당 섹션 구간만.
     *   적용 범위 안의 기존 엔트리는 새로 만든 것으로 교체되고, 범위 밖은 그대로 둔다.
     */
    fun applySets(options: GenerationOptions, sectionIndex: Int?) {
        if (_applying.value) return
        viewModelScope.launch {
            val meta = _metadata.value ?: return@launch
            val currentEfx = _efx.value ?: run {
                _message.value = Loc.str(R.string.efx_edit_view_model_5)
                return@launch
            }
            val analysis = _analysis.value
            if (analysis == null || analysis.engineInput == null) {
                _message.value = if (_analyzing.value) Loc.str(R.string.efx_edit_view_model_6)
                else Loc.str(R.string.efx_tablet_editor_screen_15)
                return@launch
            }
            val range: LongRange = if (sectionIndex == null) {
                0L..Long.MAX_VALUE
            } else {
                val sec = analysis.sections.getOrNull(sectionIndex) ?: run {
                    _message.value = Loc.str(R.string.efx_edit_view_model_7)
                    return@launch
                }
                sec.startMs until sec.endMs
            }

            _applying.value = true
            try {
                val generated = autoEfxGenerator.render(analysis, currentEfx.header.musicId, options)
                val inRange = generated.filter { it.timestampMs in range }
                replaceRange(currentEfx, range, inRange)
                Log.d(TAG, "Applied sets: range=$range new=${inRange.size}")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Apply sets failed", e)
                _message.value = e.message ?: Loc.str(R.string.efx_edit_view_model_8)
            } finally {
                _applying.value = false
            }
        }
    }

    /**
     * 곡 정보(장르, BPM)를 고치고 그 값으로 이펙트를 전체 다시 만든다.
     * - [style] 은 MusicStyle 이름. 바꾸면 장르 기반 팔레트와 규칙이 달라진다. 장르를 직접 바꾸지 않고 BPM 만
     *   바꾸면 재분석 결과의 장르가 새로 적용된다.
     * - [method] 로 비트 분석 방식을 고른다. 항상 비트를 다시 분석한 뒤 이펙트를 만든다.
     *   AUTO(기본): 분석기가 BPM 을 스스로 정한다. FORCED: [bpm] 으로 다시 추적. FORCED_GRID: 추적 후 일정한 격자로 맞춘다.
     *   음악 파일이 없거나 재분석이 실패하면 BPM 지정 방식은 마디 첫 박(downbeat) 기준 균일 격자로, 자동 분석은 현재 비트 유지로 대신한다.
     * 고친 값은 저장된 분석 결과에 반영되어 다음에 열어도 유지된다. 이펙트 교체는 작업본에 반영되므로 되돌리기가 된다.
     */
    fun updateMusicInfo(
        style: String?, bpm: Double?, options: GenerationOptions, method: BeatMethod = BeatMethod.AUTO,
        onDone: () -> Unit = {}
    ) {
        val projectId = _metadata.value?.id ?: return onDone()
        val analysis = _analysis.value ?: return onDone()
        val input = analysis.engineInput ?: return onDone()
        val forced = method == BeatMethod.FORCED || method == BeatMethod.FORCED_GRID
        val beatMs = if (bpm != null && bpm > 0.0) Math.round(60000.0 / bpm) else 0L
        if (forced && (bpm == null || beatMs !in MIN_EDIT_BEAT_MS..MAX_EDIT_BEAT_MS)) return onDone()
        if (input.beats.isEmpty()) return onDone()
        viewModelScope.launch {
            try {
            var base = analysis
            var reanalyzed = false
            val file = _musicFile.value
            if (file != null) {
                // 선택한 방식으로 비트 분석을 다시 돌린다 (몇 초 걸린다)
                _analyzing.value = true
                var result: MusicAnalysis? = null
                try {
                    result = when (method) {
                        BeatMethod.AUTO -> autoEfxGenerator.analyze(file)
                        BeatMethod.AUTO_V1 -> autoEfxGenerator.analyze(file, detectorVersion = 1)
                        BeatMethod.FORCED -> autoEfxGenerator.analyze(file, bpm, gridFit = false)
                        BeatMethod.FORCED_GRID -> autoEfxGenerator.analyze(file, bpm, gridFit = true)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Beat re-analysis failed ($method)", e)
                } finally {
                    _analyzing.value = false
                }
                val good = result?.takeIf { it.engineInput != null && it.beatTimesMs.isNotEmpty() }
                if (good != null) { base = good; reanalyzed = true }
            }
            // 재분석을 못 했을 때: BPM 지정 방식이면 균일한 격자로 대신하고, 자동 분석이면 현재 비트를 그대로 둔다
            if (!reanalyzed && forced) {
                base = withContext(Dispatchers.Default) { rebuildBeatGrid(analysis, input, beatMs) }
            }
            // 장르: 사용자가 직접 바꿨으면 그 값을, 그대로 두고 재분석한 경우엔 재분석이 새로 분류한 값을 쓴다
            // style 이 null 이면 "자동 분석" 선택: 재분석한 분류를 쓰고, 재분석을 못 했으면 현재 장르를 그대로 둔다
            val styleEdited = style != null && style != analysis.musicStyle
            val finalStyle: String? = when {
                styleEdited -> style
                reanalyzed -> base.musicStyle ?: analysis.musicStyle
                else -> analysis.musicStyle
            }
            // 재분석을 못 했고 자동 분석이었다면 방식 기록도 이전 그대로 둔다
            val keepMethod = !reanalyzed && !forced
            var updated = base.copy(
                musicStyle = finalStyle,
                beatMethod = if (keepMethod) analysis.beatMethod else method.name,
                forcedBpm = if (keepMethod) analysis.forcedBpm else if (forced) bpm else null
            )
            if (finalStyle != null) updated = updated.copy(engineInput = updated.engineInput?.copy(musicStyle = finalStyle))
            withContext(Dispatchers.IO) { repository.saveAnalysis(projectId, updated) }
            _analysis.value = updated
            applySets(options, null)
            } finally {
                onDone()
            }
        }
    }

    /**
     * 비트 목록에서 구한 BPM (소수 첫째 자리까지, 비트가 부족하면 null).
     * 비트 8개 간격(8박)의 중앙값을 써서, 비트 시각이 정수 ms 라서 생기는 반올림 오차를 줄인다.
     */
    fun currentBpmOf(analysis: MusicAnalysis?): Double? {
        val t = analysis?.beatTimesMs.orEmpty()
        val span = 8
        if (t.size <= span) return null
        val gaps = (0 until t.size - span).map { (t[it + span] - t[it]) / span.toDouble() }
            .filter { it in 100.0..3000.0 }.sorted()
        return gaps.getOrNull(gaps.size / 2)?.let { Math.round(60000.0 / it * 10.0) / 10.0 }
    }

    private fun rebuildBeatGrid(analysis: MusicAnalysis, input: EngineInput, beatMs: Long): MusicAnalysis {
        val anchor = input.downbeatMs
        val perBar = input.beatsPerBar.coerceAtLeast(1)
        val first = -Math.floorDiv(anchor, beatMs)               // 0 이상이 되는 가장 앞 비트의 번호
        val last = Math.floorDiv(input.durationMs - anchor, beatMs)
        val old = input.beats
        val times = ArrayList<Long>()
        val newBeats = ArrayList<EngineBeat>()
        var j = 0
        for (k in first..last) {
            val t = anchor + k * beatMs
            while (j + 1 < old.size && kotlin.math.abs(old[j + 1].timeMs - t) <= kotlin.math.abs(old[j].timeMs - t)) j++
            times += t
            newBeats += old[j].copy(timeMs = t, beatInBar = Math.floorMod(k, perBar.toLong()).toInt())
        }
        val newInput = input.copy(beatTimesMs = times, globalBeatMs = beatMs, beats = newBeats)
        return analysis.copy(beatTimesMs = times, engineInput = newInput)
    }

    /** [range] 안의 기존 엔트리를 [newEntries] 로 교체한다 (작업본에만 반영 — 저장은 [save]). */
    private fun replaceRange(currentEfx: Efx, range: LongRange, newEntries: List<EfxEntry>) {
        val kept = currentEfx.body.entries.filter { it.timestampMs !in range }
        commitDraft(kept + newEntries)
    }

    fun applySuggestedName() {
        _suggestedName.value?.let { suggested ->
            updateProjectName(suggested)
        }
    }

    fun dismissSuggestion() {
        _suggestedName.value = null
    }

    fun addTimelineEntry(entry: EfxEntry) {
        val current = _efx.value ?: return
        commitDraft(current.body.entries + entry)
    }

    /**
     * 여러 엔트리를 한 번에 넣는다. 같은 시각의 기존 엔트리는 교체하고,
     * [replaceFromMs] 이상 [replaceToMs] 미만 구간의 기존 엔트리도 함께 지운다 (이펙트 길이만큼 교체).
     * 실행 취소 한 번으로 모두 되돌린다.
     */
    fun addTimelineEntries(new: List<EfxEntry>, replaceFromMs: Long? = null, replaceToMs: Long? = null) {
        val current = _efx.value ?: return
        val times = new.map { it.timestampMs }.toSet()
        val kept = current.body.entries.filterNot { e ->
            e.timestampMs in times ||
                (replaceFromMs != null && replaceToMs != null && e.timestampMs >= replaceFromMs && e.timestampMs < replaceToMs)
        }
        commitDraft(kept + new)
    }

    /**
     * 편집한 이펙트를 반영한다. 시작 시각/지속시간이 다른 이펙트와 겹치면
     * [overwrite] 가 true 면 겹치는 이펙트를 덮어쓰고(삭제/시작 조정), false 면 뒤의 이펙트를 뒤로 민다 ([EfxOverwrite]).
     */
    fun updateTimelineEntry(index: Int, updatedEntry: EfxEntry, overwrite: Boolean = false) {
        val current = _efx.value ?: return
        val list = current.body.entries
        if (index !in list.indices) return
        val others = list.filterIndexed { i, _ -> i != index }
        _editingEntry.value = null
        commitDraft(EfxOverwrite.apply(others, updatedEntry, overwrite).entries)
    }

    /**
     * 곡의 팔레트를 바꿀 때 이미 놓인 이펙트의 색도 바로 새 팔레트로 바꾼다 ([PaletteRecolor]).
     * 실행 취소 한 번으로 되돌린다. 색이 바뀐 이펙트 수를 돌려준다.
     */
    fun recolorTimeline(map: Map<com.lightstick.types.Color, com.lightstick.types.Color>): Int {
        val current = _efx.value ?: return 0
        val before = current.body.entries
        val updated = PaletteRecolor.recolor(before, map)
        val changed = updated.indices.count { updated[it] !== before[it] }
        if (changed > 0) {
            _editingEntry.value = null
            commitDraft(updated, keepDurations = true)
        }
        return changed
    }

    /** 선택한 여러 이펙트를 한 번에 지운다 (실행 취소 한 번으로 되돌린다) */
    fun deleteTimelineEntries(indices: Collection<Int>) {
        val current = _efx.value ?: return
        val drop = indices.toSet()
        if (drop.isEmpty()) return
        _editingEntry.value = null
        commitDraft(current.body.entries.filterIndexed { i, _ -> i !in drop })
    }

    /**
     * 선택한 이펙트들을 [deltaMs] 만큼 옮긴다 ("순서 바꾸기"): 빠진 자리는 뒤의 이펙트가 당겨져 메워지고,
     * 놓은 경계에 끼워 넣어지며 그 뒤의 기존 이펙트는 옮긴 이펙트 길이만큼 밀려 이어진다.
     * 옮긴 이펙트는 자기 duration 을 유지하고 다른 이펙트는 쪼개지 않는다. 계산은 드래그 미리보기와 같은 [EfxMoves] 를 쓴다.
     * 0ms 아래로는 내려가지 않으며, 실행 취소 한 번으로 되돌린다.
     * [songEndMs] 는 타임라인 미리보기가 쓴 곡 길이와 같아야 미리보기와 결과가 일치한다 (화면이 넘긴다).
     * @return 옮겨진 이펙트들의 새 시각 (선택 표시를 유지하는 데 쓴다)
     */
    fun moveTimelineEntries(indices: Collection<Int>, deltaMs: Long, songEndMs: Long? = _analysis.value?.durationMs): Set<Long> {
        val current = _efx.value ?: return emptySet()
        val result = EfxMoves.move(current.body.entries, indices, deltaMs, songEndMs)
            ?: return emptySet()
        _editingEntry.value = null
        // 이동은 저장된 duration 을 그대로 둔다 (다음 이펙트를 넘지 않게 줄이는 것만 한다)
        commitDraft(result.entries, keepDurations = true)
        return result.movedTimes
    }

    /**
     * 선택한 이펙트의 왼쪽([left]) 또는 오른쪽 끝을 [edgeMs] 로 옮겨 길이를 바꾼다 (겹친 이펙트는 덮어씀).
     * 바뀐 이펙트의 새 시작 시각을 돌려준다 (선택을 이어 가는 데 쓴다). 바뀐 것이 없으면 null.
     */
    fun resizeTimelineEntry(index: Int, left: Boolean, edgeMs: Long, songEndMs: Long? = _analysis.value?.durationMs): Long? {
        val current = _efx.value ?: return null
        val r = EfxResize.resize(current.body.entries, index, left, edgeMs, songEndMs) ?: return null
        _editingEntry.value = null
        commitDraft(r.entries, keepDurations = true)
        return r.startMs
    }

    fun deleteTimelineEntry(index: Int) {
        val current = _efx.value ?: return
        val list = current.body.entries.toMutableList()
        if (index !in list.indices) return
        list.removeAt(index)
        _editingEntry.value = null
        commitDraft(list)
    }

    // ── Undo / Redo / 저장 ──────────────────────────────────────

    /**
     * 시각순으로 정렬하고 Effect Index 를 다시 매긴다. 1부터 증가하다가 255 를 넘으면 0 부터 다시 시작한다
     * (SDK 는 effectIndex 가 0~255 밖이면 예외를 낸다).
     */
    private fun sortedIndexZero(entries: List<EfxEntry>): List<EfxEntry> =
        entries.sortedBy { it.timestampMs }.mapIndexed { i, e ->
            val idx = EfxDurations.indexFor(i)
            if (e.payload.effectIndex == idx) e else e.copy(payload = e.payload.copy(effectIndex = idx))
        }

    /** 정렬 + Effect Index 재부여 + duration 이 다음 이펙트 시각을 넘지 않게 정리 */
    private fun normalize(entries: List<EfxEntry>): List<EfxEntry> = EfxDurations.clamp(sortedIndexZero(entries))

    private fun setDraftEntries(entries: List<EfxEntry>) {
        val current = _efx.value ?: return
        val normalized = normalize(entries)
        _efx.value = Efx(current.header.copy(entryCount = normalized.size), current.body.copy(entries = normalized))
    }

    /** 편집 한 번 = 히스토리 한 칸. 새 편집은 Redo 기록을 지운다. */
    private fun commitDraft(newEntries: List<EfxEntry>, keepDurations: Boolean = false) {
        val current = _efx.value ?: return
        // 편집 전에 "다음 이펙트까지 꽉 차 있던" 이펙트는 새 간격에 맞춰 길이를 유지한다 (이웃을 지웠을 때 LED 가 일찍 꺼지지 않게)
        val sorted = sortedIndexZero(newEntries)
        val normalized = normalize(if (keepDurations) sorted else EfxDurations.reconcile(current.body.entries, sorted))
        if (normalized == current.body.entries) return
        undoStack.addLast(current.body.entries)
        if (undoStack.size > MAX_HISTORY) undoStack.removeFirst()
        redoStack.clear()
        setDraftEntries(normalized)
        refreshHistoryFlags()
    }

    private fun refreshHistoryFlags() {
        _canUndo.value = undoStack.isNotEmpty()
        _canRedo.value = redoStack.isNotEmpty()
        _dirty.value = _efx.value?.body?.entries != savedEfx?.body?.entries
    }

    fun undo() {
        val current = _efx.value ?: return
        val previous = undoStack.removeLastOrNull() ?: return
        redoStack.addLast(current.body.entries)
        setDraftEntries(previous)
        _editingEntry.value = null
        refreshHistoryFlags()
    }

    fun redo() {
        val current = _efx.value ?: return
        val next = redoStack.removeLastOrNull() ?: return
        undoStack.addLast(current.body.entries)
        setDraftEntries(next)
        _editingEntry.value = null
        refreshHistoryFlags()
    }

    /** 작업본을 실제 파일에 저장한다. 완료되면 [onSaved] 호출. */
    fun save(onSaved: () -> Unit = {}) {
        if (_saving.value) return
        val meta = _metadata.value ?: return
        val draft = _efx.value ?: return
        viewModelScope.launch {
            _saving.value = true
            try {
                val updatedMeta = meta.copy(updatedAt = System.currentTimeMillis())
                withContext(Dispatchers.IO) {
                    repository.saveEfx(meta.id, draft)
                    repository.saveProjectMetadata(updatedMeta)
                }
                savedEfx = draft
                _metadata.value = updatedMeta
                refreshHistoryFlags()
                _message.value = Loc.str(R.string.efx_edit_view_model_9)
                onSaved()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Save failed", e)
                _message.value = Loc.str(R.string.efx_edit_view_model_10, e.message)
            } finally {
                _saving.value = false
            }
        }
    }

    /**
     * 음악 ID 는 프로젝트 설정이라 즉시 저장한다. 디스크(저장본)와 작업본의 헤더만 바꾸고
     * 작업본의 엔트리(미저장 편집)는 건드리지 않는다.
     */
    private suspend fun persistMusicId(projectId: String, musicId: Int): Boolean {
        val saved = savedEfx ?: return true
        val newSaved = Efx(saved.header.copy(musicId = musicId), saved.body)
        if (!persist("Music ID") { repository.saveEfx(projectId, newSaved) }) return false
        savedEfx = newSaved
        _efx.value?.let { d -> _efx.value = Efx(d.header.copy(musicId = musicId), d.body) }
        return true
    }

    fun startEditingEntry(index: Int, entry: EfxEntry) {
        _editingEntry.value = Pair(index, entry)
    }

    fun cancelEditingEntry() {
        _editingEntry.value = null
    }
}