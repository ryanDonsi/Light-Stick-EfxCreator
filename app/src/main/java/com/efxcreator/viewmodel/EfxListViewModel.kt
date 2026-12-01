package com.efxcreator.viewmodel

import android.app.Application
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.efxcreator.data.EfxRepository
import com.efxcreator.model.EfxProjectMetadata
import com.efxcreator.music.AutoEfxGenerator
import com.efxcreator.music.sets.GenerationOptions
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import com.efxcreator.R
import com.efxcreator.core.Loc

class EfxListViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = EfxRepository(application)
    private val context = application

    private val _projects = MutableStateFlow<List<EfxProjectMetadata>>(emptyList())
    val projects: StateFlow<List<EfxProjectMetadata>> = _projects.asStateFlow()

    /** 음악 기반 자동 생성 진행 상태 */
    sealed class AutoGenState {
        object Idle : AutoGenState()
        /** [index]/[total]: 여러 곡을 한 번에 만들 때 현재 몇 번째인지 */
        data class Generating(val musicName: String, val index: Int = 1, val total: Int = 1) : AutoGenState()
        /** 한 곡만 만든 경우 (편집 화면으로 이동) */
        data class Done(val projectId: String) : AutoGenState()
        /** 여러 곡을 만든 경우: 성공한 프로젝트 id 와 실패 개수 */
        data class DoneBatch(val projectIds: List<String>, val failed: Int) : AutoGenState()
        data class Error(val message: String) : AutoGenState()
    }

    private val _autoGenState = MutableStateFlow<AutoGenState>(AutoGenState.Idle)
    val autoGenState: StateFlow<AutoGenState> = _autoGenState.asStateFlow()

    private val autoEfxGenerator = AutoEfxGenerator()
    private var autoGenJob: Job? = null

    companion object {
        /**
         * 동시에 만들 곡 수 (Light-Stick-Music 과 같게 최대 3개).
         * 곡마다 분석용 PCM 을 통째로 메모리에 올리므로(4분 곡 약 40MB, 최대 10분 약 100MB) 힙이 작은 기기에서는 줄인다.
         */
        private val PARALLEL_COUNT: Int =
            (Runtime.getRuntime().maxMemory() / (160L * 1024 * 1024)).toInt().coerceIn(1, 3)

        private const val TAG = "EfxListViewModel"
    }

    init {
        Log.d(TAG, "EfxListViewModel initialized")
        loadProjects()
    }

    fun loadProjects() {
        viewModelScope.launch {
            Log.d(TAG, "Loading projects...")
            val loadedProjects = withContext(Dispatchers.IO) { repository.loadProjectsMetadata() }
            _projects.value = loadedProjects
            Log.d(TAG, "Loaded ${loadedProjects.size} projects")

            // 곡 카드에 필요한 정보를 미리 백그라운드에서 읽어 둔다 (카드를 그릴 때는 캐시만 본다)
            launch(Dispatchers.IO) {
                loadedProjects.forEach { runCatching { loadSongInfo(it.id) } }
            }
        }
    }

    /** 빈 곡을 만들어 IO 스레드에서 저장한 뒤, 저장이 끝나면 메인 스레드에서 [onCreated] 를 부른다 */
    fun createNewProject(onCreated: (projectId: String) -> Unit) {
        val newMetadata = EfxProjectMetadata(
            name = "New EFX ${_projects.value.size + 1}"
        )

        Log.d(TAG, "Creating new project: ${newMetadata.name} (${newMetadata.id})")

        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    // 빈 EFX 생성 및 저장
                    repository.saveEfx(newMetadata.id, repository.createNewEfx())
                    // 메타데이터 저장
                    repository.saveProjectMetadata(newMetadata)
                }
                Log.d(TAG, "Project created successfully")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 편집 화면이 "파일을 찾을 수 없음" 을 알린다
                Log.e(TAG, "Failed to create project ${newMetadata.id}", e)
            }
            loadProjects()
            onCreated(newMetadata.id)
        }
    }

    /**
     * 음악 파일을 분석해 이펙트 타임라인을 자동 생성하고 새 프로젝트로 저장한다.
     * 완료되면 [autoGenState] 가 [AutoGenState.Done] 으로 바뀌며, 이후 편집 화면에서
     * 기존 수동 편집 기능으로 추가 수정할 수 있다.
     */
    fun createProjectFromMusic(uri: Uri, options: GenerationOptions = GenerationOptions()) =
        createProjectsFromMusic(listOf(uri), options)

    /**
     * 여러 음악 파일을 차례로 분석해 곡마다 프로젝트를 만든다.
     * 곡 하나가 끝날 때마다 [onEach] 가 호출되므로, 도중에 취소해도 이미 만든 곡은 유지된다.
     * 한 곡만 고른 경우 [AutoGenState.Done], 여러 곡이면 [AutoGenState.DoneBatch] 로 끝난다.
     */
    fun createProjectsFromMusic(
        uris: List<Uri>,
        options: GenerationOptions = GenerationOptions(),
        onEach: (projectId: String) -> Unit = {}
    ) {
        if (autoGenJob?.isActive == true || uris.isEmpty()) return

        autoGenJob = viewModelScope.launch {
            // 결과는 선택한 순서대로 보관하고, 앞에서부터 연속으로 끝난 곡만 차례로 공연에 넣는다
            val results = arrayOfNulls<String>(uris.size)       // 성공한 projectId
            val done = BooleanArray(uris.size)
            var nextEmit = 0
            var failed = 0
            var lastError: String? = null
            var started = 0
            val semaphore = Semaphore(PARALLEL_COUNT)

            fun flush() {
                while (nextEmit < uris.size && done[nextEmit]) {
                    results[nextEmit]?.let(onEach)
                    nextEmit++
                }
            }

            try {
                coroutineScope {
                    uris.mapIndexed { i, uri ->
                        async {
                            semaphore.withPermit {
                                val displayName = repository.getDisplayName(uri)
                                    ?: "New EFX ${_projects.value.size + i + 1}"
                                started++
                                _autoGenState.value = AutoGenState.Generating(displayName, started, uris.size)

                                val metadata = EfxProjectMetadata(name = displayName)
                                try {
                                    // 재생/분석은 앱 내부 사본을 사용한다 (SAF 권한 만료 방지)
                                    val musicFile = withContext(Dispatchers.IO) { repository.importMusic(metadata.id, uri) }
                                    val result = autoEfxGenerator.generate(musicFile, options)

                                    withContext(Dispatchers.IO) {
                                        repository.saveEfx(metadata.id, result.efx)
                                        result.analysis?.let { repository.saveAnalysis(metadata.id, it) }
                                        repository.saveProjectMetadata(
                                            metadata.copy(musicUriString = Uri.fromFile(musicFile).toString())
                                        )
                                    }
                                    loadProjects()
                                    results[i] = metadata.id
                                    Log.d(TAG, "Auto-generated project: ${metadata.name} (${result.efx.body.entries.size} entries)")
                                } catch (e: CancellationException) {
                                    // cancelAutoGeneration() 이 이미 상태를 Idle 로 되돌렸다
                                    withContext(NonCancellable + Dispatchers.IO) { repository.deleteMusicFiles(metadata.id) }
                                    throw e
                                } catch (e: Exception) {
                                    withContext(Dispatchers.IO) { repository.deleteMusicFiles(metadata.id) }
                                    Log.e(TAG, "Auto generation failed: $displayName", e)
                                    failed++
                                    lastError = e.message
                                }
                                done[i] = true
                                flush()
                            }
                        }
                    }.awaitAll()
                }
            } finally {
                // 취소돼도 이미 만들어진 곡은 공연에 들어가게, 순서와 상관없이 남은 것을 모두 넘긴다
                for (i in nextEmit until uris.size) results[i]?.let(onEach)
            }

            val created = results.filterNotNull()
            _autoGenState.value = when {
                created.isEmpty() -> AutoGenState.Error(lastError ?: Loc.str(R.string.efx_list_view_model_1))
                uris.size == 1 -> AutoGenState.Done(created[0])
                else -> AutoGenState.DoneBatch(created, failed)
            }
        }
    }

    fun cancelAutoGeneration() {
        autoGenJob?.cancel()
        _autoGenState.value = AutoGenState.Idle
    }

    /** Done/Error 상태를 UI 가 처리한 뒤 호출 */
    fun consumeAutoGenState() {
        if (_autoGenState.value !is AutoGenState.Generating) {
            _autoGenState.value = AutoGenState.Idle
        }
    }

    fun deleteProject(projectId: String) {
        viewModelScope.launch {
            Log.d(TAG, "Deleting project: $projectId")
            withContext(Dispatchers.IO) {
                runCatching { repository.deleteProject(projectId) }
                    .onFailure { Log.e(TAG, "Delete failed: $projectId", it) }
            }
            loadProjects()
        }
    }

    /** 곡 여러 개를 한 번에 지운다 (목록은 마지막에 한 번만 다시 읽는다) */
    fun deleteProjects(projectIds: Collection<String>) {
        if (projectIds.isEmpty()) return
        viewModelScope.launch {
            Log.d(TAG, "Deleting ${projectIds.size} projects")
            withContext(Dispatchers.IO) {
                projectIds.forEach { id ->
                    runCatching { repository.deleteProject(id) }.onFailure { Log.e(TAG, "Delete failed: $id", it) }
                }
            }
            loadProjects()
        }
    }

    /**
     * 프로젝트를 내보내기 (임시 파일 생성)
     * @param projectId 프로젝트 ID
     * @param projectName 프로젝트 이름
     * @return 내보낼 준비가 된 File 객체
     */
    fun prepareExportFile(projectId: String, projectName: String): File {
        Log.d(TAG, "Preparing export file for: $projectId as $projectName")
        return repository.exportEfx(projectId, projectName)
    }

    /** 여러 곡을 한 번에 공유하기 위한 파일들 (곡 이름으로 파일 이름을 정한다) */
    fun prepareExportFiles(projectIds: List<String>): List<File> {
        val names = repository.loadProjectsMetadata().associate { it.id to it.name }
        return repository.exportEfxBatch(projectIds.mapNotNull { id -> names[id]?.let { id to it } })
    }

    /**
     * 임시 파일을 사용자가 선택한 위치에 복사
     * @param sourceFile 소스 파일
     * @param destinationUri 목적지 URI
     */
    fun saveExportedFile(sourceFile: File, destinationUri: Uri, onResult: (error: String?) -> Unit = {}) {
        viewModelScope.launch {
            // 복사가 끝난 뒤에 결과를 알린다 (예전에는 복사 전에 "저장했습니다"가 뜨고 실패는 로그로만 남았다)
            val error = withContext(Dispatchers.IO) {
                try {
                    val out = context.contentResolver.openOutputStream(destinationUri)
                        ?: throw java.io.IOException("cannot open $destinationUri")
                    out.use { outputStream ->
                        sourceFile.inputStream().use { inputStream -> inputStream.copyTo(outputStream) }
                    }
                    Log.d(TAG, "File saved successfully to: $destinationUri")
                    null
                } catch (e: Exception) {
                    Log.e(TAG, "Error saving file", e)
                    e.message ?: e.javaClass.simpleName
                }
            }
            onResult(error)
        }
    }

    /** 곡 카드에 보이는 정보 (이펙트 개수, 음악 ID) */
    /** [durationMs]: 분석 결과에 저장된 곡 길이 (분석 전이면 null) */
    data class SongInfo(val entryCount: Int, val musicId: Int, val durationMs: Long? = null)

    // .efx 를 매번 파싱하지 않도록 파일이 바뀔 때까지 결과를 보관한다 (파일 수정 시각+크기가 같으면 그대로 쓴다)
    private val infoCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, SongInfo>>()

    /** 파일이 바뀌었는지 알아보는 값. 파일 상태만 조회하므로 메인 스레드에서 불러도 가볍다 */
    fun efxStamp(projectId: String): Long {
        val f = repository.getEfxFile(projectId)
        return (f.lastModified() * 31 + f.length()) * 31 + repository.analysisStamp(projectId)
    }

    /** 캐시된 값 (없거나 파일이 바뀌었으면 null). 메인 스레드에서 불러도 가볍다 */
    fun cachedSongInfo(projectId: String): SongInfo? =
        infoCache[projectId]?.takeIf { it.first == efxStamp(projectId) }?.second

    /** 곡 정보를 읽는다. 캐시가 유효하면 파일을 열지 않는다. 파일을 파싱할 수 있으니 백그라운드에서 부른다 */
    fun loadSongInfo(projectId: String): SongInfo {
        cachedSongInfo(projectId)?.let { return it }
        val stamp = efxStamp(projectId)
        val efx = repository.loadEfx(projectId)
        val info = SongInfo(
            efx?.body?.entries?.size ?: 0, efx?.header?.musicId ?: 0,
            repository.loadAnalysisDurationMs(projectId)
        )
        infoCache[projectId] = stamp to info
        return info
    }
}