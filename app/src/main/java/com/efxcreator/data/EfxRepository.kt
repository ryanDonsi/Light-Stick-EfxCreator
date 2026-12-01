package com.efxcreator.data

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import com.efxcreator.model.EfxProjectMetadata
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.lightstick.efx.Efx
import com.lightstick.efx.EfxBody
import com.lightstick.efx.EfxEntry
import com.lightstick.efx.EfxHeader
import com.lightstick.efx.MusicId
import com.lightstick.types.Color
import com.lightstick.types.EffectType
import com.lightstick.types.LSEffectPayload
import java.io.File
import com.efxcreator.R
import com.efxcreator.core.Loc

class EfxRepository(private val context: Context) {

    private val gson = Gson()
    private val prefs = PreferencesManager(context)

    companion object {
        private const val TAG = "EfxRepository"

        /**
         * 메타데이터 파일 읽기-수정-쓰기를 한 번에 하나씩만 하게 한다. EfxRepository 는 곳곳에서 새로 만들어지므로
         * (자동 생성은 3곡을 병렬로 저장) 인스턴스가 아니라 프로세스 전체에서 공유하는 잠금이어야 한다.
         */
        private val metadataLock = Any()
    }

    // 메타데이터 파일 (항상 내부 저장소)
    private val metadataFile = File(context.filesDir, "efx_projects_metadata.json")

    /**
     * EFX 저장 디렉토리 반환
     */
    private fun getEfxDirectory(): File {
        val path = prefs.efxStoragePath

        return when {
            path == PreferencesManager.EFX_PATH_INTERNAL -> {
                // 앱 내부 저장소
                context.filesDir
            }
            path.startsWith("content://") -> {
                // DocumentFile URI: 내부 저장소를 임시 사용
                // TODO: DocumentFile API를 통한 파일 작업 구현 필요
                context.filesDir
            }
            else -> {
                // 일반 폴더 경로(예: /storage/emulated/0/Effects): 작업 파일은 내부 저장소에 두고
                // 그 폴더에는 EfxFolderMirror 가 `공연명/곡명.efx` 사본만 만든다 (폴더 선택기와 같은 방식)
                context.filesDir
            }
        }
    }

    /**
     * 음악 불러오기 디렉토리 반환
     */
    fun getMusicDirectory(): File {
        val path = prefs.musicLoadPath

        return when {
            path == "default_music" || path.isEmpty() -> {
                // 기본: Music 폴더
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
            }
            path.startsWith("content://") -> {
                // DocumentFile URI: 기본 Music 폴더
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
            }
            else -> {
                // 일반 경로
                File(path).also {
                    if (!it.exists()) {
                        it.mkdirs()
                        Log.d(TAG, "Created Music directory: ${it.absolutePath}")
                    }
                }
            }
        }
    }

    /**
     * EFX 파일 경로 반환
     */
    fun getEfxFile(projectId: String): File {
        val directory = getEfxDirectory()
        return File(directory, "$projectId.efx")
    }

    // 직전에 저장했던 메타데이터. 본 파일을 읽지 못하면 이것으로 되살린다.
    private val metadataBackupFile = File(context.filesDir, "efx_projects_metadata.json.bak")

    private fun parseProjectsMetadata(file: File): List<EfxProjectMetadata> {
        val type = object : TypeToken<List<EfxProjectMetadata>>() {}.type
        return gson.fromJson<List<EfxProjectMetadata>>(file.readText(), type) ?: emptyList()
    }

    /**
     * 프로젝트 메타데이터 목록 로드.
     * 파일이 깨져 읽을 수 없으면 직전 저장본(.bak)으로 되살리고, 그것도 안 되면 깨진 파일을 따로 보관한 뒤 빈 목록을 준다.
     * (예전처럼 빈 목록만 주면 다음 저장이 깨진 파일을 덮어써 곡 목록 전체를 잃는다.)
     */
    fun loadProjectsMetadata(): List<EfxProjectMetadata> {
        if (!metadataFile.exists()) {
            Log.d(TAG, "Metadata file does not exist, returning empty list")
            return emptyList()
        }

        return try {
            parseProjectsMetadata(metadataFile).also { Log.d(TAG, "Loaded ${it.size} projects") }
        } catch (e: Exception) {
            Log.e(TAG, "Error loading metadata", e)
            val backup = runCatching { parseProjectsMetadata(metadataBackupFile) }.getOrNull()
            // 깨진 파일은 지우지 않고 따로 남겨 둔다
            runCatching {
                metadataFile.copyTo(File(context.filesDir, "efx_projects_metadata.corrupt-${System.currentTimeMillis()}.json"))
            }
            if (backup != null) {
                Log.w(TAG, "Restored ${backup.size} projects from metadata backup")
                runCatching { metadataFile.writeTextAtomically(gson.toJson(backup)) }
                backup
            } else {
                emptyList()
            }
        }
    }

    /**
     * 프로젝트 메타데이터 저장. 실패하면 예외를 그대로 던진다(호출한 쪽이 사용자에게 알린다).
     */
    private fun saveProjectsMetadata(metadata: List<EfxProjectMetadata>) {
        try {
            val json = gson.toJson(metadata)
            // 지금 파일이 정상이면 직전 저장본으로 남겨 둔다
            if (metadataFile.exists() && runCatching { parseProjectsMetadata(metadataFile) }.isSuccess) {
                metadataFile.copyTo(metadataBackupFile, overwrite = true)
            }
            metadataFile.writeTextAtomically(json)
            Log.d(TAG, "Saved ${metadata.size} projects to ${metadataFile.absolutePath}")
        } catch (e: Exception) {
            Log.e(TAG, "Error saving metadata", e)
            throw e
        }
    }

    /**
     * 단일 프로젝트 메타데이터 추가/업데이트
     */
    fun saveProjectMetadata(metadata: EfxProjectMetadata) {
        updateProjectsMetadata { projects ->
            val index = projects.indexOfFirst { it.id == metadata.id }
            if (index >= 0) {
                projects[index] = metadata
                Log.d(TAG, "Updated project: ${metadata.id}")
            } else {
                projects.add(metadata)
                Log.d(TAG, "Added new project: ${metadata.id}")
            }
        }

        // 이름이 바뀌었거나 새로 만든 곡이면 폴더 사본의 이름/위치도 맞춘다
        EfxFolderMirror(context).sync(metadata.id)
    }

    /** 메타데이터 목록을 잠금 안에서 읽고 [change] 로 고친 뒤 저장한다 (동시 저장이 서로의 변경을 덮어쓰지 않게) */
    private fun updateProjectsMetadata(change: (MutableList<EfxProjectMetadata>) -> Unit) = synchronized(metadataLock) {
        val projects = loadProjectsMetadata().toMutableList()
        change(projects)
        saveProjectsMetadata(projects)
    }

    /**
     * 프로젝트 삭제 (메타데이터와 EFX 파일 모두)
     */
    fun deleteProject(projectId: String) {
        val project = loadProjectsMetadata().find { it.id == projectId }

        // 저장소 폴더의 사본도 지운다
        EfxFolderMirror(context).remove(projectId)

        // EFX 파일 삭제
        project?.let {
            val efxFile = getEfxFile(it.id)
            if (efxFile.exists()) {
                val deleted = efxFile.delete()
                Log.d(TAG, "Deleted EFX file for $projectId: $deleted")
            }
        }

        // 보관된 음악/분석 결과 삭제
        deleteMusicFiles(projectId)
        getAnalysisFile(projectId).delete()

        // 메타데이터에서 제거
        updateProjectsMetadata { list ->
            val removed = list.removeAll { it.id == projectId }
            Log.d(TAG, "Removed project from metadata: $removed")
        }
    }

    /**
     * EFX 파일 로드 (SDK 사용)
     */
    fun loadEfx(projectId: String): Efx? {
        return try {
            val efxFile = getEfxFile(projectId)
            Log.d(TAG, "Loading EFX file: ${efxFile.absolutePath}")
            Log.d(TAG, "EFX file exists: ${efxFile.exists()}, size: ${efxFile.length()} bytes")

            if (efxFile.exists()) {
                val efx = Efx.read(efxFile)
                val major = (efx.header.version shr 8) and 0xFF
                val minor = efx.header.version and 0xFF
                Log.d(TAG, "Loaded EFX with version: v$major.$minor (0x${efx.header.version.toString(16).padStart(4, '0').uppercase()})")
                Log.d(TAG, "Loaded EFX with ${efx.body.entries.size} entries")
                // SDK 2.0 으로 저장한 옛 파일은 offset 18 의 effectIndex(순번)를 2.1 이 duration 으로 읽는다 → 정리
                val cleaned = com.efxcreator.model.EfxDurations.sanitizeLegacy(efx.body.entries)
                if (cleaned !== efx.body.entries) {
                    Log.w(TAG, "Legacy EFX (SDK 2.0 layout) detected → duration/effectIndex reset")
                    Efx(efx.header, efx.body.copy(entries = cleaned))
                } else efx
            } else {
                Log.w(TAG, "EFX file does not exist for project: $projectId")
                null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error loading EFX file for $projectId", e)
            null
        }
    }

    /**
     * EFX 파일 저장 (SDK 사용)
     */
    /**
     * EFX 파일 저장 (SDK 사용) - 디버깅 강화
     */
    /** 실패하면 예외를 던진다 */
    fun saveEfx(projectId: String, efx: Efx) {
        try {
            val efxFile = getEfxFile(projectId)

            // ✅ 디버깅: 저장 전 상태 확인
            Log.d(TAG, "═══════════════════════════════════════")
            Log.d(TAG, "🔍 Saving EFX file...")
            Log.d(TAG, "   ├─ Project ID: $projectId")
            Log.d(TAG, "   ├─ File path: ${efxFile.absolutePath}")
            Log.d(TAG, "   ├─ Directory exists: ${efxFile.parentFile?.exists()}")
            Log.d(TAG, "   ├─ Directory writable: ${efxFile.parentFile?.canWrite()}")
            Log.d(TAG, "   └─ File exists (before): ${efxFile.exists()}")

            // ✅ 디버깅: Efx 객체 상태 확인
            Log.d(TAG, "🔍 EFX Object State:")
            Log.d(TAG, "   ├─ Header:")
            Log.d(TAG, "   │   ├─ magic: ${efx.header.magic}")
            Log.d(TAG, "   │   ├─ version: 0x${efx.header.version.toString(16).uppercase()}")
            Log.d(TAG, "   │   ├─ musicId: 0x${efx.header.musicId.toUInt().toString(16).uppercase().padStart(8, '0')}")
            Log.d(TAG, "   │   └─ entryCount: ${efx.header.entryCount}")
            Log.d(TAG, "   └─ Body:")
            Log.d(TAG, "       └─ entries.size: ${efx.body.entries.size}")

            // ✅ 디버깅: 각 엔트리 확인
            efx.body.entries.take(3).forEachIndexed { index, entry ->
                Log.d(TAG, "       [$index] ts=${entry.timestampMs}ms, effectType=${entry.payload.effectType}")
            }
            if (efx.body.entries.size > 3) {
                Log.d(TAG, "       ... and ${efx.body.entries.size - 3} more entries")
            }

            // ✅ entryCount와 실제 entries 개수 불일치 체크
            if (efx.header.entryCount != efx.body.entries.size) {
                Log.e(TAG, "❌ WARNING: entryCount mismatch!")
                Log.e(TAG, "   header.entryCount = ${efx.header.entryCount}")
                Log.e(TAG, "   body.entries.size = ${efx.body.entries.size}")

                // 수정: header를 실제 entries 개수로 업데이트
                val correctedHeader = efx.header.copy(entryCount = efx.body.entries.size)
                val correctedEfx = Efx(correctedHeader, efx.body)

                Log.d(TAG, "✅ Corrected header.entryCount to ${correctedHeader.entryCount}")

                // 수정된 Efx 사용
                efxFile.writeBytesAtomically(correctedEfx.toByteArray())
            } else {
                // 정상적으로 저장
                efxFile.writeBytesAtomically(efx.toByteArray())
            }

            // ✅ 디버깅: 저장 후 파일 확인
            Log.d(TAG, "🔍 After write():")
            Log.d(TAG, "   ├─ File exists: ${efxFile.exists()}")
            Log.d(TAG, "   ├─ File size: ${efxFile.length()} bytes")
            Log.d(TAG, "   └─ File readable: ${efxFile.canRead()}")

            // ✅ 0바이트 파일 에러 체크
            if (efxFile.exists() && efxFile.length() == 0L) {
                Log.e(TAG, "❌ ERROR: EFX file is 0 bytes!")
                Log.e(TAG, "   Attempting to read back the file...")

                try {
                    val readBack = Efx.read(efxFile)
                    Log.e(TAG, "   Read back succeeded (unexpected)")
                } catch (e: Exception) {
                    Log.e(TAG, "   Read back failed: ${e.message}")
                }
            } else if (efxFile.exists()) {
                Log.d(TAG, "✅ EFX file saved successfully: ${efxFile.length()} bytes")

                // ✅ 검증: 파일을 다시 읽어서 확인
                try {
                    val verification = Efx.read(efxFile)
                    Log.d(TAG, "✅ Verification: Read back ${verification.body.entries.size} entries")
                } catch (e: Exception) {
                    Log.e(TAG, "❌ Verification failed: ${e.message}")
                }
            } else {
                Log.e(TAG, "❌ ERROR: EFX file was not created!")
            }

            Log.d(TAG, "═══════════════════════════════════════")

            // 저장소 폴더 아래 공연명/곡명.efx 사본도 맞춰 둔다
            EfxFolderMirror(context).sync(projectId)

        } catch (e: Exception) {
            // 예전에는 여기서 삼켜서 저장에 실패해도 화면에 "저장했습니다"가 떴다
            Log.e(TAG, "❌ Error saving EFX file for $projectId", e)
            throw e
        }
    }

    /**
     * 새 빈 EFX 생성 (SDK 사용)
     */
    fun createNewEfx(): Efx {
        Log.d(TAG, "Creating new EFX")

        val defaultPayload = LSEffectPayload(
            effectIndex = 1,  // 첫 번째 Entry는 Index 1 (255 를 넘으면 0 부터 다시)
            effectType = EffectType.ON,
            color = Color(255, 255, 255),
            backgroundColor = Color(0, 0, 0),
            period = 0,
            spf = 100,
            fade = 100,
            randomColor = 0,
            randomDelay = 0,
            duration = 0
        )

        val defaultEntry = EfxEntry(
            timestampMs = 0,
            payload = defaultPayload
        )

        val header = EfxHeader(entryCount = 1)

        val body = EfxBody(
            entries = listOf(defaultEntry)
        )

        return Efx(header, body)
    }

    /**
     * Music ID 계산 (SDK 사용)
     */
    fun calculateMusicId(uri: Uri): Int {
        return try {
            val musicId = MusicId.fromUri(context, uri)
            Log.d(TAG, "Calculated Music ID: 0x${musicId.toUInt().toString(16).uppercase()} for URI: $uri")
            musicId
        } catch (e: Exception) {
            Log.e(TAG, "Error calculating Music ID for $uri", e)
            0
        }
    }

    // ──────────────────────────────────────────────────────────────
    // 음악 보관 / 분석 결과 저장
    // ──────────────────────────────────────────────────────────────

    private val musicDir get() = File(context.filesDir, "music").apply { mkdirs() }
    private val analysisDir get() = File(context.filesDir, "analysis").apply { mkdirs() }

    private fun getAnalysisFile(projectId: String) = File(analysisDir, "$projectId.json")

    /** 프로젝트에 보관된 음악 파일(없으면 null) */
    fun getStoredMusicFile(projectId: String): File? =
        musicDir.listFiles { f -> f.nameWithoutExtension == projectId }?.firstOrNull()

    /**
     * 선택한 음악을 앱 내부 저장소로 복사한다. SAF Uri 는 권한이 만료될 수 있어,
     * 재생/분석은 항상 이 사본을 사용한다. 기존 사본은 교체된다.
     */
    fun importMusic(projectId: String, uri: Uri): File {
        val mime = context.contentResolver.getType(uri)
        val ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
            ?: getDisplayFileName(uri)?.substringAfterLast('.', "")?.takeIf { it.isNotEmpty() }
            ?: "audio"
        // 임시 파일로 먼저 복사해, 실패하거나 원본이 기존 사본인 경우에도 기존 음악을 잃지 않는다
        val temp = File(musicDir, "$projectId.$ext.tmp")
        val input = context.contentResolver.openInputStream(uri)
            ?: throw java.io.IOException(Loc.str(R.string.efx_repository_1))
        try {
            input.use { src -> temp.outputStream().use { dst -> src.copyTo(dst) } }
        } catch (e: Exception) {
            temp.delete()
            throw e
        }
        deleteMusicFiles(projectId)
        val dest = File(musicDir, "$projectId.$ext")
        if (!temp.renameTo(dest)) {
            temp.copyTo(dest, overwrite = true)
            temp.delete()
        }
        Log.d(TAG, "Imported music: ${dest.absolutePath} (${dest.length()} bytes)")
        return dest
    }

    fun deleteMusicFiles(projectId: String) {
        musicDir.listFiles { f -> f.nameWithoutExtension == projectId }?.forEach { it.delete() }
    }

    fun saveAnalysis(projectId: String, analysis: com.efxcreator.music.MusicAnalysis) {
        try {
            getAnalysisFile(projectId).writeTextAtomically(gson.toJson(analysis))
        } catch (e: Exception) {
            Log.e(TAG, "Error saving analysis for $projectId", e)
        }
    }

    fun loadAnalysis(projectId: String): com.efxcreator.music.MusicAnalysis? {
        val file = getAnalysisFile(projectId)
        if (!file.exists()) return null
        return try {
            gson.fromJson(file.readText(), com.efxcreator.music.MusicAnalysis::class.java)
        } catch (e: Exception) {
            Log.e(TAG, "Error loading analysis for $projectId", e)
            null
        }
    }

    fun deleteAnalysis(projectId: String) {
        getAnalysisFile(projectId).delete()
    }

    /** Uri 의 표시 이름(확장자 포함). 조회 실패 시 null. */
    private fun getDisplayFileName(uri: Uri): String? = try {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val index = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (index < 0) null else cursor.getString(index)
        }
    } catch (e: Exception) {
        null
    }

    /**
     * Uri 의 표시 이름(확장자 제외) 반환. 조회 실패 시 null.
     */
    fun getDisplayName(uri: Uri): String? {
        return try {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val index = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (index < 0) null else cursor.getString(index)?.substringBeforeLast(".")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error getting display name for $uri", e)
            null
        }
    }

    /**
     * .efx 파일을 외부로 익스포트
     */
    fun exportEfx(projectId: String, exportName: String): File =
        exportEfxBatch(listOf(projectId to exportName)).first()

    /**
     * 여러 곡을 공유용 파일로 내보낸다. 파일 이름은 안전한 문자만 남기고, 같은 이름이 겹치면 (2), (3) 을 붙인다.
     * (받는 앱은 파일 이름이 아니라 헤더의 Music ID 로 곡과 연결하므로, 이름이 달라도 동작에는 영향이 없다)
     */
    fun exportEfxBatch(items: List<Pair<String, String>>): List<File> {
        val outputDir = File(context.getExternalFilesDir(null), "EfxExports")
        if (!outputDir.exists()) {
            outputDir.mkdirs()
            Log.d(TAG, "Created export directory: ${outputDir.absolutePath}")
        }
        val used = HashSet<String>()
        return items.map { (projectId, name) ->
            val base = EfxShare.safeFileName(name)
            var candidate = base
            var n = 2
            while (!used.add(candidate.lowercase())) candidate = "$base ($n)".also { n++ }
            val outputFile = File(outputDir, "$candidate.${EfxShare.EXTENSION}")
            getEfxFile(projectId).copyTo(outputFile, overwrite = true)
            Log.d(TAG, "Exported EFX to: ${outputFile.absolutePath}")
            outputFile
        }
    }

    /**
     * EFX 저장 경로 변경
     */
    fun changeEfxStoragePath(newPath: String) {
        val oldPath = prefs.efxStoragePath

        if (oldPath == newPath) {
            // 같은 위치라도 (예: 권한을 방금 허용함) 사본을 다시 맞춘다
            EfxFolderMirror(context).syncAllAsync()
            return
        }

        Log.d(TAG, "Changing EFX storage from $oldPath to $newPath")

        // 기존 디렉토리
        val oldDir = getEfxDirectory()

        // 경로 변경
        prefs.efxStoragePath = newPath

        // 새 디렉토리
        val newDir = getEfxDirectory()

        // URI 경로인 경우 파일 이동 스킵 (DocumentFile API 필요)
        if (newPath.startsWith("content://")) {
            Log.d(TAG, "New path is URI, skipping file migration")
            // 새 폴더에 공연명/곡명.efx 사본을 만들어 둔다
            EfxFolderMirror(context).syncAllAsync()
            return
        }

        // 모든 EFX 파일 이동
        val projects = loadProjectsMetadata()

        projects.forEach { project ->
            try {
                val oldFile = File(oldDir, "${project.id}.efx")
                val newFile = File(newDir, "${project.id}.efx")

                if (oldFile.exists() && oldFile != newFile) {
                    oldFile.copyTo(newFile, overwrite = true)
                    oldFile.delete()
                    Log.d(TAG, "Moved ${project.id}.efx from ${oldFile.path} to ${newFile.path}")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error moving EFX file for ${project.id}", e)
            }
        }

        EfxFolderMirror(context).syncAllAsync()
        Log.d(TAG, "EFX storage path changed successfully")
    }

    /**
     * 음악 불러오기 경로 변경
     */
    fun changeMusicLoadPath(newPath: String) {
        Log.d(TAG, "Changing Music load path to: $newPath")
        prefs.musicLoadPath = newPath
    }

    /**
     * 현재 EFX 저장 위치 정보
     */
    /** 설정 > 휴대폰 정보의 "기기 이름" (예: "상인의 Tab S9"). 없으면 모델명 */
    private fun deviceName(): String =
        runCatching { android.provider.Settings.Global.getString(context.contentResolver, android.provider.Settings.Global.DEVICE_NAME) }
            .getOrNull()?.takeIf { it.isNotBlank() } ?: android.os.Build.MODEL

    /** 저장소 루트 이름: 내장 저장소는 기기 이름, SD 카드 등은 시스템이 붙인 볼륨 이름 */
    private fun volumeLabel(volumeId: String): String {
        if (volumeId == "primary") return deviceName()
        return runCatching {
            val sm = context.getSystemService(Context.STORAGE_SERVICE) as android.os.storage.StorageManager
            sm.storageVolumes.firstOrNull { it.uuid.equals(volumeId, ignoreCase = true) }?.getDescription(context)
        }.getOrNull() ?: volumeId
    }

    /** "/storage/emulated/0/Music/Effects" → "상인의 Tab S9 > Music > Effects" (파일 선택기의 표시와 비슷하게) */
    private fun friendlyPath(absolutePath: String): String {
        val internalRoot = "/storage/emulated/0"
        if (absolutePath != internalRoot && !absolutePath.startsWith("$internalRoot/")) return absolutePath
        val parts = absolutePath.removePrefix(internalRoot).split('/').filter { it.isNotEmpty() }
        return (listOf(deviceName()) + parts).joinToString(" > ")
    }

    /**
     * 폴더 선택기가 돌려준 트리 URI 를 사람이 읽을 수 있는 경로로 바꾼다.
     * 내장 저장소는 `기기이름 > Music > Effects`, SD 카드는 `SD 카드 이름 > 폴더` 처럼 보여 주고,
     * 그 외 제공자(다운로드, 클라우드 등)는 경로를 알 수 없어 폴더 이름만 보여 준다.
     */
    private fun describeTreeUri(uriString: String): String = try {
        val uri = Uri.parse(uriString)
        val docId = android.provider.DocumentsContract.getTreeDocumentId(uri)   // 예: "primary:Music/Sub"
        val volume = docId.substringBefore(':')
        val relative = docId.substringAfter(':', "")
        if (uri.authority == "com.android.externalstorage.documents") {
            (listOf(volumeLabel(volume)) + relative.split('/').filter { it.isNotEmpty() }).joinToString(" > ")
        } else {
            DocumentFile.fromTreeUri(context, uri)?.name ?: uriString
        }
    } catch (e: Exception) {
        Log.e(TAG, "Error describing tree uri", e)
        DocumentFile.fromTreeUri(context, Uri.parse(uriString))?.name ?: Loc.str(R.string.efx_repository_2)
    }

    fun getEfxStorageInfo(): String {
        val path = prefs.efxStoragePath

        return when {
            path == PreferencesManager.EFX_PATH_INTERNAL -> {
                Loc.str(R.string.efx_repository_3, context.filesDir.absolutePath)
            }
            path == PreferencesManager.EFX_PATH_DEFAULT || path.isEmpty() -> Loc.str(R.string.efx_default_unset)
            path.startsWith("content://") -> {
                if (EfxFolderSetup.hasWriteAccess(context, path)) Loc.str(R.string.efx_repository_4, describeTreeUri(path))
                else Loc.str(R.string.efx_access_lost, describeTreeUri(path))
            }
            else -> {
                // 예전 방식의 절대 경로는 이제 권한 없이 쓸 수 없다
                Loc.str(R.string.efx_access_lost, friendlyPath(path))
            }
        }
    }

    /**
     * 현재 음악 불러오기 위치 정보
     */
    fun getMusicLoadInfo(): String {
        val path = prefs.musicLoadPath

        return when {
            path == "default_music" || path.isEmpty() -> {
                Loc.str(R.string.efx_repository_3, friendlyPath(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC).absolutePath))
            }
            path.startsWith("content://") -> {
                Loc.str(R.string.efx_repository_4, describeTreeUri(path))
            }
            else -> {
                Loc.str(R.string.efx_repository_4, friendlyPath(path))
            }
        }
    }

    /**
     * 단일 프로젝트 메타데이터 로드
     */
    fun loadProjectMetadata(projectId: String): EfxProjectMetadata? {
        val projects = loadProjectsMetadata()
        val project = projects.find { it.id == projectId }
        Log.d(TAG, "Loaded metadata for project $projectId: ${project?.name}")
        return project
    }

    /**
     * 경로 유효성 검사
     */
    fun isPathValid(path: String): Boolean {
        return try {
            if (path.startsWith("content://")) {
                // URI 형식인 경우 항상 유효하다고 가정
                true
            } else {
                // 일반 경로인 경우
                val file = File(path)
                file.mkdirs()
                file.canWrite()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Invalid path: $path", e)
            false
        }
    }

    /**
     * 디버그: 저장된 모든 파일 목록 출력
     */
    fun debugListFiles() {
        Log.d(TAG, "=== EFX Storage Path: ${prefs.efxStoragePath} ===")
        Log.d(TAG, "=== EFX Storage Info: ${getEfxStorageInfo()} ===")
        Log.d(TAG, "=== Music Load Path: ${prefs.musicLoadPath} ===")
        Log.d(TAG, "=== Music Load Info: ${getMusicLoadInfo()} ===")
        Log.d(TAG, "=== Files in EFX directory ===")

        val efxDir = getEfxDirectory()
        Log.d(TAG, "Directory: ${efxDir.absolutePath}")

        efxDir.listFiles()?.forEach { file ->
            Log.d(TAG, "File: ${file.name}, Size: ${file.length()} bytes")
        } ?: Log.d(TAG, "No files found or directory is empty")

        Log.d(TAG, "=============================")
    }
}