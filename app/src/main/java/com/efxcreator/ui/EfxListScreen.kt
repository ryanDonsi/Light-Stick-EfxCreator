package com.efxcreator.ui

import android.content.Intent
import android.widget.Toast
import android.app.Activity
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import android.content.ContextWrapper
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import com.efxcreator.model.EfxProjectMetadata
import com.efxcreator.model.Show
import com.efxcreator.ui.device.DevicePopup
import com.efxcreator.ui.device.DevicePopups
import com.efxcreator.ui.device.DeviceStatusButton
import com.efxcreator.ui.device.activityBleViewModel
import com.efxcreator.ui.device.devicePopupFor
import com.efxcreator.ui.editor.SlimVerticalScrollBar
import com.efxcreator.ui.sets.SetSelectionDialog
import com.efxcreator.viewmodel.BleViewModel
import com.efxcreator.viewmodel.EfxListViewModel
import com.efxcreator.viewmodel.SetsViewModel
import com.efxcreator.viewmodel.ShowViewModel
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.efxcreator.ui.editor.PlayerSeekBar
import com.efxcreator.R
import com.efxcreator.data.EfxFolderSetup
import com.efxcreator.core.Loc
import androidx.compose.foundation.Image
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.layout.ContentScale

/** 어느 공연에도 속하지 않은 곡을 모아 보여 주는 가상 공연의 id */
private const val UNASSIGNED_ID = "__unassigned__"

/** 왼쪽 공연 목록의 한 줄과 오른쪽 곡 카드가 같은 높이를 갖도록 하는 기준 높이 */
private val LIST_ITEM_HEIGHT = 96.dp

/** 좌우 패널 상단 제목 줄의 높이 (오른쪽의 공연 이미지 64dp 에 맞춤) */
private val PANEL_HEADER_HEIGHT = 64.dp

/**
 * 초기 화면: 왼쪽에 공연 목록, 오른쪽에 선택한 공연의 곡 목록.
 * 공연을 선택해야 곡을 추가할 수 있고, 새 곡은 선택한 공연에 들어간다.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EfxListScreen(
    onNavigateToEdit: (String) -> Unit,
    onNavigateToSettings: () -> Unit,
    onNavigateToSets: () -> Unit = {},
    viewModel: EfxListViewModel = viewModel(),
    setsViewModel: SetsViewModel = viewModel(),
    showViewModel: ShowViewModel = viewModel(),
    bleVm: BleViewModel = activityBleViewModel()
) {
    val projects by viewModel.projects.collectAsState()
    val shows by showViewModel.shows.collectAsState()
    val autoGenState by viewModel.autoGenState.collectAsState()
    val bleConnected by bleVm.connected.collectAsState()
    var devicePopup by remember { mutableStateOf(DevicePopup.NONE) }
    val context = LocalContext.current
    val preview = rememberSongPreview(bleVm)

    // 선택 삭제: 카드를 길게 누르면 선택 모드. 공연 목록과 곡 목록 중 한쪽만 선택 모드가 된다
    var selectionMode by remember { mutableStateOf(ListSelection.NONE) }
    var checkedShowIds by remember { mutableStateOf(emptySet<String>()) }
    var checkedSongIds by remember { mutableStateOf(emptySet<String>()) }
    var bulkDelete by remember { mutableStateOf<BulkDelete?>(null) }
    val haptic = LocalHapticFeedback.current
    fun exitSelection() {
        selectionMode = ListSelection.NONE
        checkedShowIds = emptySet()
        checkedSongIds = emptySet()
    }

    // 메인 화면에서 시스템 뒤로 가기: 처음엔 "한 번 더 누르면 종료됩니다" 안내만 띄우고, 2초 안에 한 번 더 누르면 앱 종료
    var lastBackAt by remember { mutableLongStateOf(0L) }
    val exitApp: () -> Unit = {
        var c = context
        while (c is ContextWrapper && c !is Activity) c = c.baseContext
        (c as? Activity)?.finish()
    }
    BackHandler(enabled = selectionMode == ListSelection.NONE) {
        val now = System.currentTimeMillis()
        if (now - lastBackAt <= 2_000L) {
            exitApp()
        } else {
            lastBackAt = now
            Toast.makeText(context, Loc.str(R.string.exit_app_toast), Toast.LENGTH_SHORT).show()
        }
    }
    // 선택 모드에서는 뒤로 가기가 먼저 선택 모드를 해제한다
    BackHandler(enabled = selectionMode != ListSelection.NONE) { exitSelection() }
    val previewScope = rememberCoroutineScope()

    var selectedShowId by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(selectedShowId) { if (selectionMode == ListSelection.SONGS) exitSelection() }
    var showCreateDialog by remember { mutableStateOf(false) }
    // 곡 추가를 시작하기 전에 EFX 저장 폴더가 지정되어 있는지 확인하는 안내
    var showFolderGuide by remember { mutableStateOf(false) }
    val efxFolderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            val ok = EfxFolderSetup.apply(context, uri)
            Toast.makeText(
                context,
                if (ok) Loc.str(R.string.settings_screen_1) else Loc.str(R.string.settings_screen_2),
                Toast.LENGTH_SHORT
            ).show()
            // 폴더를 지정했으면 이어서 곡 추가를 진행한다
            if (ok) showCreateDialog = true
        }
    }
    var showNameDialog by remember { mutableStateOf<Show?>(null) }       // 이름 변경 대상
    var newShowDialog by remember { mutableStateOf(false) }
    var deleteShowTarget by remember { mutableStateOf<Show?>(null) }
    var moveSongTarget by remember { mutableStateOf<EfxProjectMetadata?>(null) }
    // 곡을 추가하는 동안 새 곡이 들어갈 공연 (자동 생성은 시간이 걸려 화면이 바뀔 수 있으므로 따로 기억)
    var addTargetShowId by remember { mutableStateOf<String?>(null) }
    // 음악을 고른 뒤, 생성 전에 이펙트/팔레트 세트를 고르는 단계
    var pendingMusicUris by remember { mutableStateOf<List<android.net.Uri>>(emptyList()) }
    val effectSets by setsViewModel.effectSets.collectAsState()
    val paletteSets by setsViewModel.paletteSets.collectAsState()

    // 지워졌거나 아직 고르지 않은 공연 선택은 해제
    val selectedShow = shows.firstOrNull { it.id == selectedShowId }
    val unassigned = remember(projects, shows) {
        val assigned = shows.flatMap { it.songIds }.toSet()
        projects.filter { it.id !in assigned }
    }
    val inUnassigned = selectedShowId == UNASSIGNED_ID
    val songs: List<EfxProjectMetadata> = when {
        selectedShow != null -> selectedShow.songIds.mapNotNull { id -> projects.firstOrNull { it.id == id } }
        inUnassigned -> unassigned
        else -> emptyList()
    }

    // 설정의 "음악 불러오기 위치"(기본: 내장 저장공간의 Music 폴더)에서 시작하고, 여러 곡을 한 번에 고를 수 있는 음악 선택기
    val autoMusicPicker = rememberLauncherForActivityResult(OpenMusicDocuments()) { uris ->
        if (uris.isNotEmpty()) pendingMusicUris = uris
    }

    // 파일 선택기가 한 곡만 골라 돌려주는 경우(길게 눌러야 다중 선택되는 기기)를 위해, 고른 뒤에도 곡을 더 추가할 수 있다
    val addMoreMusicPicker = rememberLauncherForActivityResult(OpenMusicDocuments()) { uris ->
        if (uris.isNotEmpty()) pendingMusicUris = (pendingMusicUris + uris).distinct()
    }

    // 자동 생성 완료 → 공연에 곡 추가 + 편집 화면 이동 / 실패 → 안내
    LaunchedEffect(autoGenState) {
        when (val state = autoGenState) {
            is EfxListViewModel.AutoGenState.Done -> {
                viewModel.consumeAutoGenState()
                onNavigateToEdit(state.projectId)
            }
            is EfxListViewModel.AutoGenState.DoneBatch -> {
                viewModel.consumeAutoGenState()
                val msg = Loc.str(R.string.efx_list_screen_1, state.projectIds.size) +
                    if (state.failed > 0) Loc.str(R.string.efx_list_screen_2, state.failed) else ""
                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
            }
            is EfxListViewModel.AutoGenState.Error -> {
                Toast.makeText(context, state.message, Toast.LENGTH_LONG).show()
                viewModel.consumeAutoGenState()
            }
            else -> Unit
        }
    }

    if (showFolderGuide) {
        AlertDialog(
            onDismissRequest = { showFolderGuide = false },   // 바깥을 누르거나 뒤로 가면 곡 추가를 취소한다
            title = { Text(Loc.str(R.string.folder_guide_title)) },
            text = { Text(Loc.str(R.string.folder_guide_message)) },
            confirmButton = {
                TextButton(onClick = {
                    showFolderGuide = false
                    efxFolderPicker.launch(EfxFolderSetup.pickerStartUri())
                }) { Text(Loc.str(R.string.folder_guide_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = {
                    showFolderGuide = false
                    folderGuideSkipped = true   // 이번 앱 실행 동안은 다시 묻지 않는다
                    showCreateDialog = true
                }) { Text(Loc.str(R.string.folder_guide_later)) }
            }
        )
    }

    if (showCreateDialog) {
        AlertDialog(
            onDismissRequest = { showCreateDialog = false },
            title = { Text(Loc.str(R.string.efx_list_screen_3)) },
            text = {
                Text(Loc.str(R.string.efx_list_screen_4, selectedShow?.name ?: ""))
            },
            confirmButton = {
                TextButton(onClick = {
                    showCreateDialog = false
                    addTargetShowId = selectedShow?.id
                    autoMusicPicker.launch(MusicFolder.initialUri(context))
                }) {
                    Text(Loc.str(R.string.efx_list_screen_5))
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    showCreateDialog = false
                    val targetShowId = selectedShow?.id
                    viewModel.createNewProject { newProjectId ->
                        targetShowId?.let { showViewModel.addSong(it, newProjectId) }
                        onNavigateToEdit(newProjectId)
                    }
                }) {
                    Text(Loc.str(R.string.efx_list_screen_6))
                }
            }
        )
    }

    if (newShowDialog) {
        ShowEditDialog(
            title = Loc.str(R.string.efx_list_screen_7),
            initial = null,
            confirmLabel = Loc.str(R.string.efx_list_screen_8),
            onConfirm = { name, at, image, _ ->
                selectedShowId = showViewModel.createShow(name, at, image)
                newShowDialog = false
            },
            onDismiss = { newShowDialog = false }
        )
    }

    showNameDialog?.let { target ->
        ShowEditDialog(
            title = Loc.str(R.string.efx_list_screen_9),
            initial = target,
            confirmLabel = Loc.str(R.string.efx_edit_screen_21),
            onConfirm = { name, at, image, remove ->
                showViewModel.updateShow(target.id, name, at, image, remove)
                showNameDialog = null
            },
            onDismiss = { showNameDialog = null }
        )
    }

    deleteShowTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteShowTarget = null },
            title = { Text(Loc.str(R.string.efx_list_screen_10)) },
            text = { Text(Loc.str(R.string.efx_list_screen_11, target.name, target.songIds.size)) },
            confirmButton = {
                TextButton(onClick = {
                    showViewModel.deleteShow(target.id)
                    if (selectedShowId == target.id) selectedShowId = null
                    deleteShowTarget = null
                }) { Text(Loc.str(R.string.efx_edit_screen_15), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deleteShowTarget = null }) { Text(Loc.str(R.string.efx_edit_screen_16)) } }
        )
    }

    bulkDelete?.let { req ->
        val isShows = req.target == ListSelection.SHOWS
        AlertDialog(
            onDismissRequest = { bulkDelete = null },
            title = { Text(Loc.str(if (isShows) R.string.bulk_delete_shows_title else R.string.bulk_delete_songs_title)) },
            text = {
                Text(Loc.str(if (isShows) R.string.bulk_delete_shows_message else R.string.bulk_delete_songs_message, req.ids.size))
            },
            confirmButton = {
                TextButton(onClick = {
                    if (isShows) {
                        showViewModel.deleteShows(req.ids)
                        if (selectedShowId in req.ids) selectedShowId = null
                    } else {
                        if (preview.activeId?.let { it in req.ids } == true) preview.stop()
                        viewModel.deleteProjects(req.ids)
                        showViewModel.removeSongsEverywhere(req.ids)
                    }
                    bulkDelete = null
                    exitSelection()
                }) { Text(Loc.str(R.string.efx_edit_screen_15), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { bulkDelete = null }) { Text(Loc.str(R.string.efx_edit_screen_16)) } }
        )
    }

    moveSongTarget?.let { song ->
        AlertDialog(
            onDismissRequest = { moveSongTarget = null },
            title = { Text(Loc.str(R.string.efx_list_screen_12, song.name)) },
            text = {
                if (shows.isEmpty()) {
                    Text(Loc.str(R.string.efx_list_screen_13))
                } else {
                    Column {
                        shows.forEach { show ->
                            ListItem(
                                headlineContent = { Text(show.name) },
                                supportingContent = { Text(Loc.str(R.string.efx_list_screen_14, show.songIds.size)) },
                                colors = ListItemDefaults.colors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
                                modifier = Modifier.clickable {
                                    showViewModel.moveSong(song.id, show.id)
                                    moveSongTarget = null
                                }
                            )
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { moveSongTarget = null }) { Text(Loc.str(R.string.efx_edit_screen_16)) } }
        )
    }

    if (pendingMusicUris.isNotEmpty()) {
        val uris = pendingMusicUris
        SetSelectionDialog(
            title = Loc.str(R.string.efx_list_screen_15),
            confirmLabel = Loc.str(R.string.efx_list_screen_16),
            effectSets = effectSets,
            paletteSets = paletteSets,
            initialEffectId = setsViewModel.lastEffectSetId,
            initialPaletteId = setsViewModel.lastPaletteSetId,
            onConfirm = { effectId, paletteId ->
                val options = setsViewModel.rememberSelection(effectId, paletteId)
                pendingMusicUris = emptyList()
                // 곡이 하나 만들어질 때마다 선택해 둔 공연에 바로 추가한다
                val targetShow = addTargetShowId
                viewModel.createProjectsFromMusic(uris, options) { projectId ->
                    setsViewModel.rememberSongPalette(projectId, paletteId)
                    setsViewModel.rememberSongEffectSet(projectId, effectId)
                    targetShow?.let { showViewModel.addSong(it, projectId) }
                }
            },
            onManageSets = {
                pendingMusicUris = emptyList()
                onNavigateToSets()
            },
            onDismiss = { pendingMusicUris = emptyList() },
            extraContent = {
                val names = remember(uris) {
                    uris.map { uri ->
                        runCatching {
                            context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                                if (it.moveToFirst()) it.getString(0) else null
                            }
                        }.getOrNull() ?: (uri.lastPathSegment ?: "")
                    }
                }
                Text(
                    Loc.str(R.string.add_songs_selected, uris.size),
                    style = MaterialTheme.typography.labelLarge
                )
                names.take(4).forEach {
                    Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (names.size > 4) {
                    Text(Loc.str(R.string.add_songs_more, names.size - 4), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                OutlinedButton(onClick = { addMoreMusicPicker.launch(MusicFolder.initialUri(context)) }) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(Loc.str(R.string.add_songs_add_more))
                }
            }
        )
    }

    (autoGenState as? EfxListViewModel.AutoGenState.Generating)?.let { generating ->
        AlertDialog(
            onDismissRequest = {},
            title = { Text(Loc.str(R.string.efx_list_screen_17)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    if (generating.total > 1) {
                        Text("${generating.index} / ${generating.total}", style = MaterialTheme.typography.labelLarge)
                    }
                    Text(generating.musicName, style = MaterialTheme.typography.bodyMedium)
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text(
                        Loc.str(R.string.efx_list_screen_18),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { viewModel.cancelAutoGeneration() }) {
                    Text(Loc.str(R.string.efx_edit_screen_16))
                }
            }
        )
    }

    DevicePopups(bleVm, devicePopup) { devicePopup = DevicePopup.NONE }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    // GLOWSYNC PRO 로고(네온 G + LOWSYNC + 글자 높이 안의 PRO 배지·레벨미터), 앱 아이콘 + 글자 대신
                    Image(
                        painter = painterResource(id = R.drawable.logo_glowsync_pro),
                        contentDescription = "GLOWSYNC Pro",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.height(40.dp)
                    )
                },
                actions = {
                    // 디바이스 연결 정보: 미연결이면 연결 팝업, 연결 중이면 관리 팝업
                    DeviceStatusButton(bleVm, onClick = { devicePopup = devicePopupFor(bleConnected) })
                    Spacer(Modifier.width(4.dp))
                    IconButton(onClick = onNavigateToSettings) {
                        Icon(Icons.Default.Settings, contentDescription = Loc.str(R.string.efx_list_screen_19))
                    }
                }
            )
        }
    ) { padding ->
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // ── 좌측: 공연 목록 ─────────────────────────────
            Surface(
                modifier = Modifier.weight(0.36f).fillMaxHeight(),
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainer
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().height(PANEL_HEADER_HEIGHT),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(Loc.str(R.string.efx_list_screen_20), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                        if (selectionMode == ListSelection.SHOWS) {
                            BulkDeleteButtons(
                                allCount = shows.size,
                                checkedCount = checkedShowIds.size,
                                onCancel = { exitSelection() },
                                onDeleteAll = { bulkDelete = BulkDelete(ListSelection.SHOWS, shows.map { it.id }) },
                                onDeleteSelected = { bulkDelete = BulkDelete(ListSelection.SHOWS, checkedShowIds.toList()) }
                            )
                        } else {
                            FilledTonalButton(onClick = { newShowDialog = true }) {
                                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(Loc.str(R.string.efx_list_screen_21))
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    if (shows.isEmpty() && unassigned.isEmpty()) {
                        EmptyHint(Loc.str(R.string.efx_list_screen_22))
                    } else {
                        val showListState = rememberLazyListState()
                        Box(modifier = Modifier.fillMaxSize()) {
                        LazyColumn(
                            state = showListState,
                            contentPadding = PaddingValues(end = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            items(shows, key = { it.id }) { show ->
                                ShowRow(
                                    name = show.name,
                                    image = { ShowImage(show.imagePath, size = 64.dp) },
                                    subtitle = listOfNotNull(
                                        show.performanceAt?.let { formatShowDate(it) },
                                        Loc.str(R.string.efx_list_screen_14, show.songIds.count { id -> projects.any { it.id == id } })
                                    ).joinToString(" · "),
                                    selected = show.id == selectedShowId,
                                    onClick = {
                                        if (selectionMode == ListSelection.SHOWS) {
                                            checkedShowIds = if (show.id in checkedShowIds) checkedShowIds - show.id else checkedShowIds + show.id
                                        } else selectedShowId = show.id
                                    },
                                    onRename = { showNameDialog = show },
                                    onDelete = { deleteShowTarget = show },
                                    checkMode = selectionMode == ListSelection.SHOWS,
                                    checked = show.id in checkedShowIds,
                                    onLongClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        selectionMode = ListSelection.SHOWS
                                        checkedSongIds = emptySet()
                                        checkedShowIds = checkedShowIds + show.id
                                    },
                                    modifier = Modifier.animateItem()
                                )
                            }
                            if (unassigned.isNotEmpty()) {
                                item(key = UNASSIGNED_ID) {
                                    ShowRow(
                                        name = Loc.str(R.string.efx_list_screen_23),
                                        image = null,
                                        subtitle = Loc.str(R.string.efx_list_screen_14, unassigned.size),
                                        selected = inUnassigned,
                                        onClick = { if (selectionMode != ListSelection.SHOWS) selectedShowId = UNASSIGNED_ID },
                                        onRename = null,
                                        onDelete = null,
                                        modifier = Modifier.animateItem()
                                    )
                                }
                            }
                        }
                        SlimVerticalScrollBar(showListState, Modifier.align(Alignment.CenterEnd))
                        }
                    }
                }
            }

            // ── 우측: 선택한 공연의 곡 ───────────────────────
            Surface(
                modifier = Modifier.weight(0.64f).fillMaxHeight(),
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainer
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().height(PANEL_HEADER_HEIGHT),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (selectedShow != null) {
                            ShowImage(selectedShow.imagePath, size = 64.dp)
                            Spacer(Modifier.width(12.dp))
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = when {
                                    selectedShow != null -> selectedShow.name
                                    inUnassigned -> Loc.str(R.string.efx_list_screen_23)
                                    else -> Loc.str(R.string.efx_list_screen_24)
                                },
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (selectedShow != null) {
                                Text(
                                    selectedShow.performanceAt?.let { formatShowDate(it) } ?: Loc.str(R.string.efx_list_screen_25),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        // 공연을 선택해야 곡을 추가할 수 있다
                        if (selectionMode == ListSelection.SONGS) {
                            BulkDeleteButtons(
                                allCount = songs.size,
                                checkedCount = checkedSongIds.size,
                                onCancel = { exitSelection() },
                                onDeleteAll = { bulkDelete = BulkDelete(ListSelection.SONGS, songs.map { it.id }) },
                                onDeleteSelected = { bulkDelete = BulkDelete(ListSelection.SONGS, checkedSongIds.toList()) },
                                onShareSelected = {
                                    // 목록 순서대로 선택한 곡들의 EFX 를 한 번에 공유한다
                                    val ids = songs.map { it.id }.filter { it in checkedSongIds }
                                    shareEfxFiles(context, viewModel.prepareExportFiles(ids))
                                }
                            )
                        } else {
                            Button(
                                onClick = {
                                    if (EfxFolderSetup.isUnset(context) && !folderGuideSkipped) showFolderGuide = true
                                    else showCreateDialog = true
                                },
                                enabled = selectedShow != null
                            ) {
                                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(Loc.str(R.string.efx_list_screen_3))
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    when {
                        selectedShowId == null || (selectedShow == null && !inUnassigned) ->
                            EmptyHint(Loc.str(R.string.efx_list_screen_26))
                        songs.isEmpty() ->
                            EmptyHint(Loc.str(R.string.efx_list_screen_27))
                        else -> {
                        val songListState = rememberLazyListState()
                        Box(modifier = Modifier.fillMaxSize()) {
                        LazyColumn(
                            state = songListState,
                            contentPadding = PaddingValues(end = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            items(songs, key = { it.id }) { project ->
                                // 이펙트 개수/음악 ID: 캐시가 있으면 바로 쓰고, 없으면 백그라운드에서 읽어 채운다 (메인 스레드에서 파일을 파싱하지 않는다)
                                val stamp = viewModel.efxStamp(project.id)
                                val songInfo by produceState(viewModel.cachedSongInfo(project.id), project.id, stamp) {
                                    value = withContext(Dispatchers.IO) { viewModel.loadSongInfo(project.id) }
                                }
                                EfxProjectCard(
                                    modifier = Modifier.animateItem(),
                                    project = project,
                                    preview = preview,
                                    onTogglePlay = { previewScope.launch { preview.toggle(project.id) } },
                                    entryCount = songInfo?.entryCount ?: 0,
                                    musicId = songInfo?.musicId ?: 0,
                                    knownDurationMs = songInfo?.durationMs,
                                    onEdit = {
                                        preview.handOffTo(project.id)
                                        onNavigateToEdit(project.id)
                                    },
                                    onSave = { projectId, projectName ->
                                        viewModel.prepareExportFile(projectId, projectName)
                                    },
                                    onShare = { projectId, projectName ->
                                        viewModel.prepareExportFile(projectId, projectName)
                                    },
                                    onFileSaved = { sourceFile, destinationUri, onResult ->
                                        viewModel.saveExportedFile(sourceFile, destinationUri, onResult)
                                    },
                                    onDelete = {
                                        viewModel.deleteProject(project.id)
                                        showViewModel.removeSongEverywhere(project.id)
                                    },
                                    onMove = { moveSongTarget = project },
                                    selectionMode = selectionMode == ListSelection.SONGS,
                                    checked = project.id in checkedSongIds,
                                    onToggleCheck = {
                                        checkedSongIds = if (project.id in checkedSongIds) checkedSongIds - project.id else checkedSongIds + project.id
                                    },
                                    onLongClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        selectionMode = ListSelection.SONGS
                                        checkedShowIds = emptySet()
                                        checkedSongIds = checkedSongIds + project.id
                                    }
                                )
                            }
                        }
                        SlimVerticalScrollBar(songListState, Modifier.align(Alignment.CenterEnd))
                        }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyHint(text: String) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center
        )
    }
}

/** 공연 목록의 한 줄. 선택되면 secondaryContainer 색으로 강조된다. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
private fun ShowRow(
    name: String,
    image: (@Composable () -> Unit)?,
    subtitle: String,
    selected: Boolean,
    onClick: () -> Unit,
    onRename: (() -> Unit)?,
    onDelete: (() -> Unit)?,
    modifier: Modifier = Modifier,
    checkMode: Boolean = false,
    checked: Boolean = false,
    onLongClick: (() -> Unit)? = null
) {
    var menu by remember { mutableStateOf(false) }
    Surface(
        modifier = modifier.fillMaxWidth().combinedClickable(onClick = onClick, onLongClick = onLongClick),
        shape = MaterialTheme.shapes.medium,
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer
        else MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Row(
            modifier = Modifier.height(LIST_ITEM_HEIGHT).padding(start = 16.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (checkMode) {
                Checkbox(checked = checked, onCheckedChange = null)
                Spacer(Modifier.width(12.dp))
            }
            if (image != null) {
                image()
                Spacer(Modifier.width(12.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    name,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer
                    else MaterialTheme.colorScheme.onSurface
                )
                Text(
                    subtitle,
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer
                    else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (onRename != null && onDelete != null) {
                Box {
                    IconButton(onClick = { menu = true }) {
                        Icon(Icons.Default.MoreVert, contentDescription = Loc.str(R.string.efx_list_screen_28))
                    }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(
                            text = { Text(Loc.str(R.string.efx_list_screen_29)) },
                            leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null) },
                            onClick = { menu = false; onRename() }
                        )
                        DropdownMenuItem(
                            text = { Text(Loc.str(R.string.efx_edit_screen_15), color = MaterialTheme.colorScheme.error) },
                            leadingIcon = {
                                Icon(Icons.Default.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                            },
                            onClick = { menu = false; onDelete() }
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun EfxProjectCard(
    modifier: Modifier = Modifier,
    project: EfxProjectMetadata,
    preview: SongPreviewState? = null,
    onTogglePlay: () -> Unit = {},
    entryCount: Int,
    musicId: Int,
    /** 전체 재생 시간 (분석 결과에 저장된 길이). 곡 정보 캐시에서 온다 */
    knownDurationMs: Long? = null,
    onEdit: () -> Unit,
    onSave: (String, String) -> File,
    onShare: (String, String) -> File,
    /** 내보낼 파일을 고른 위치에 복사한다. 끝나면 오류 메시지(성공이면 null)로 콜백을 부른다 */
    onFileSaved: (File, android.net.Uri, (String?) -> Unit) -> Unit,
    onDelete: () -> Unit,
    onMove: (() -> Unit)? = null,
    selectionMode: Boolean = false,
    checked: Boolean = false,
    onToggleCheck: () -> Unit = {},
    onLongClick: () -> Unit = {}
) {
    val context = LocalContext.current
    var showMenu by remember { mutableStateOf(false) }
    var showDeleteDialog by remember { mutableStateOf(false) }
    var tempFileToSave by remember { mutableStateOf<File?>(null) }

    // 파일 저장 위치 선택 런처
    val saveFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        uri?.let {
            tempFileToSave?.let { sourceFile ->
                onFileSaved(sourceFile, it) { error ->
                    Toast.makeText(
                        context,
                        if (error == null) Loc.str(R.string.efx_list_screen_30) else Loc.str(R.string.efx_edit_view_model_10, error),
                        Toast.LENGTH_SHORT
                    ).show()
                }
                tempFileToSave = null
            }
        }
    }

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        ),
        elevation = CardDefaults.cardElevation(
            defaultElevation = 2.dp
        )
    ) {
        Box(modifier = Modifier.fillMaxWidth()) {
            // 메인 콘텐츠
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = LIST_ITEM_HEIGHT)
                    .combinedClickable(onClick = { if (selectionMode) onToggleCheck() else onEdit() }, onLongClick = onLongClick)
                    .padding(start = 16.dp, end = if (preview != null) 316.dp else 56.dp, top = 12.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (selectionMode) {
                    Checkbox(checked = checked, onCheckedChange = null)
                    Spacer(Modifier.width(12.dp))
                }
                // 음악 파일의 메타데이터(앨범 아트)
                SongArt(musicUriString = project.musicUriString, size = 64.dp) {
                    // 재생 중이면 현재 이펙트 이름과 LED 색을 앨범 아트 위에 실시간으로 보여 준다 (Light-Stick-Music 과 같은 배지)
                    if (preview != null && preview.activeId == project.id && preview.player.isPlaying) {
                        LiveEffectBadge(preview, Modifier.align(Alignment.BottomEnd).padding(2.dp))
                    }
                }
                Spacer(Modifier.width(16.dp))
                Column(
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        text = project.name,
                        style = MaterialTheme.typography.titleMedium,
                        // 제목이 길어도 카드 높이가 커지지 않도록 1줄로 두고 옆으로 흘러가게 한다
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.basicMarquee(iterations = Int.MAX_VALUE)
                    )

                    Spacer(modifier = Modifier.height(4.dp))

                    if (musicId != 0) {
                        Text(
                            text = "Music ID: 0x${musicId.toUInt().toString(16).uppercase()}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    } else {
                        Text(
                            text = Loc.str(R.string.efx_edit_screen_10),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    Spacer(modifier = Modifier.height(2.dp))

                    Text(
                        text = Loc.str(R.string.efx_list_screen_31, entryCount),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }

            // 재생 진행 바 + 현재 시간 / 총 길이 — 편집 화면 Preview 의 재생 바와 같은 컴포넌트
            if (preview != null) {
                val active = preview.activeId == project.id
                val total = if (active && preview.player.durationMs > 0) preview.player.durationMs else (knownDurationMs ?: 0L)
                CardSeekBar(
                    preview = preview,
                    active = active,
                    duration = total,
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = 108.dp)
                        .width(200.dp)
                )
            }

            // 재생 / 일시정지 (음악 + 이펙트 미리듣기, 기기가 연결돼 있으면 기기에도 표출)
            if (preview != null) {
                val playing = preview.activeId == project.id && preview.player.isPlaying
                FilledTonalIconButton(
                    onClick = onTogglePlay,
                    modifier = Modifier.align(Alignment.CenterEnd).padding(end = 52.dp)
                ) {
                    Icon(
                        if (playing) Icons.Default.Pause else Icons.Default.PlayArrow,
                        contentDescription = Loc.str(if (playing) R.string.song_preview_pause else R.string.song_preview_play)
                    )
                }
            }

            // 우측 3점 메뉴 (저장/공유/이동/삭제) — 공연 목록의 메뉴와 같은 크기, 세로 가운데
            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 4.dp)
            ) {
                IconButton(onClick = { showMenu = true }) {
                    Icon(Icons.Default.MoreVert, contentDescription = Loc.str(R.string.efx_list_screen_32))
                }

                DropdownMenu(
                    expanded = showMenu,
                    onDismissRequest = { showMenu = false }
                ) {
                    // 저장하기
                    DropdownMenuItem(
                        text = { Text(Loc.str(R.string.efx_list_screen_33)) },
                        onClick = {
                            val file = onSave(project.id, project.name)
                            tempFileToSave = file
                            saveFileLauncher.launch("${project.name}.efx")
                            showMenu = false
                        },
                        leadingIcon = {
                            Icon(
                                Icons.Default.Save,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                    )

                    // 다른 공연으로 이동
                    if (onMove != null) {
                        DropdownMenuItem(
                            text = { Text(Loc.str(R.string.efx_list_screen_34)) },
                            onClick = {
                                showMenu = false
                                onMove()
                            },
                            leadingIcon = {
                                Icon(Icons.Default.Folder, contentDescription = null)
                            }
                        )
                    }

                    // 공유
                    DropdownMenuItem(
                        text = { Text(Loc.str(R.string.efx_list_screen_35)) },
                        onClick = {
                            val file = onShare(project.id, project.name)
                            shareEfxFile(context, file)
                            showMenu = false
                        },
                        leadingIcon = {
                            Icon(
                                Icons.Default.Share,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.secondary
                            )
                        }
                    )

                    // 삭제
                    DropdownMenuItem(
                        text = { Text(Loc.str(R.string.efx_edit_screen_15), color = MaterialTheme.colorScheme.error) },
                        onClick = {
                            showMenu = false
                            showDeleteDialog = true
                        },
                        leadingIcon = {
                            Icon(
                                Icons.Default.Delete,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error
                            )
                        }
                    )
                }
            }
        }
    }

    // 삭제 확인 다이얼로그
    if (showDeleteDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = { Text(Loc.str(R.string.efx_list_screen_36)) },
            text = { Text(Loc.str(R.string.efx_list_screen_37, project.name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDelete()
                        showDeleteDialog = false
                    }
                ) {
                    Text(Loc.str(R.string.efx_edit_screen_15), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteDialog = false }) {
                    Text(Loc.str(R.string.efx_edit_screen_16))
                }
            }
        )
    }
}

/**
 * EFX 파일 공유. 한 곡이면 ACTION_SEND, 여러 곡이면 ACTION_SEND_MULTIPLE.
 * 받는 앱이 알아볼 수 있도록 전용 MIME([EfxShare.MIME_TYPE])을 붙인다.
 * Quick Share, 메신저, 드라이브 등 시스템 공유 창의 모든 대상으로 보낼 수 있다.
 */
private fun shareEfxFiles(context: android.content.Context, files: List<File>) {
    if (files.isEmpty()) return
    try {
        val uris = ArrayList(files.map { FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", it) })
        val base = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply { putExtra(Intent.EXTRA_STREAM, uris[0]) }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply { putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris) }
        }
        val shareIntent = base.apply {
            type = com.efxcreator.data.EfxShare.MIME_TYPE
            // 공유 창(선택기)이 받는 앱에 읽기 권한을 넘길 수 있도록 ClipData 에도 담는다
            clipData = android.content.ClipData.newRawUri(null, uris[0]).also { clip ->
                uris.drop(1).forEach { clip.addItem(android.content.ClipData.Item(it)) }
            }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(shareIntent, Loc.str(R.string.efx_list_screen_38)))
    } catch (e: Exception) {
        android.util.Log.e("EfxListScreen", "Error sharing file", e)
    }
}

private fun shareEfxFile(context: android.content.Context, file: File) = shareEfxFiles(context, listOf(file))

/** "폴더 없이 계속"을 고르면 이번 앱 실행 동안 폴더 안내를 다시 띄우지 않는다 (앱을 다시 켜면 초기화) */
private var folderGuideSkipped = false

/** 선택 삭제 모드가 켜진 목록 */
private enum class ListSelection { NONE, SHOWS, SONGS }

/** 확인 후 삭제할 대상 */
private data class BulkDelete(val target: ListSelection, val ids: List<String>)

/** 선택 모드 헤더 버튼: 취소 / 전체 삭제 / 선택 삭제(N) */
@Composable
private fun BulkDeleteButtons(
    allCount: Int,
    checkedCount: Int,
    onCancel: () -> Unit,
    onDeleteAll: () -> Unit,
    onDeleteSelected: () -> Unit,
    /** 지정하면 "공유 (N)" 버튼을 보여 준다 (곡 선택 모드) */
    onShareSelected: (() -> Unit)? = null
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        TextButton(onClick = onCancel) { Text(Loc.str(R.string.efx_edit_screen_16)) }
        if (onShareSelected != null) {
            OutlinedButton(onClick = onShareSelected, enabled = checkedCount > 0) {
                Text(Loc.str(R.string.bulk_share_selected, checkedCount))
            }
        }
        OutlinedButton(
            onClick = onDeleteAll,
            enabled = allCount > 0,
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
        ) { Text(Loc.str(R.string.bulk_delete_all)) }
        Button(
            onClick = onDeleteSelected,
            enabled = checkedCount > 0,
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.error,
                contentColor = MaterialTheme.colorScheme.onError
            )
        ) { Text(Loc.str(R.string.bulk_delete_selected, checkedCount)) }
    }
}

/** 재생 중인 곡 카드의 이펙트 배지. 재생 위치를 여기서 읽어 카드 전체가 아니라 배지만 다시 그려진다 */
@Composable
private fun LiveEffectBadge(preview: SongPreviewState, modifier: Modifier = Modifier) {
    EffectOverlayBadge(entries = preview.entries, positionMs = preview.player.positionMs, modifier = modifier)
}

/** 곡 카드의 재생 바. 재생 위치를 여기서 읽어 이 바만 다시 그려진다 */
@Composable
private fun CardSeekBar(preview: SongPreviewState, active: Boolean, duration: Long, modifier: Modifier = Modifier) {
    PlayerSeekBar(
        currentPosition = if (active) preview.player.positionMs else 0L,
        duration = duration,
        onSeekTo = { if (active) preview.seekTo(it) },
        modifier = modifier
    )
}
