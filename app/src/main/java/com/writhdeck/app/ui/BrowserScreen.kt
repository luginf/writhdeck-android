package com.writhdeck.app.ui

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.writhdeck.app.DocEntry
import com.writhdeck.app.R
import com.writhdeck.app.WrithdeckViewModel
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun BrowserScreen(
    vm: WrithdeckViewModel,
    onOpenFile: (DocEntry) -> Unit,
    onOpenScratchpad: () -> Unit = {},
    onOpenExternalFile: () -> Unit = {},
    onNavigateSchemes: () -> Unit = {},
    onNavigateSettings: () -> Unit = {},
    onRequestPermission: () -> Unit
) {
    val docs by vm.docs.collectAsStateWithLifecycle()
    val subdirs by vm.subdirs.collectAsStateWithLifecycle()
    val browserDir by vm.browserDir.collectAsStateWithLifecycle()
    val inSubdir = browserDir != null
    val recentDocs by vm.recentDocs.collectAsStateWithLifecycle()
    val favoriteDocs by vm.favoriteDocs.collectAsStateWithLifecycle()
    val storageGranted by vm.storagePermissionGranted.collectAsStateWithLifecycle()
    val engineReady by vm.engineReady.collectAsStateWithLifecycle()
    val snackbarMessage by vm.snackbarMessage.collectAsStateWithLifecycle()
    val themeColors by vm.themeColors.collectAsStateWithLifecycle()

    val searchBgColor = remember(themeColors.bg, themeColors.highContrast) {
        val c = parseHexColor(themeColors.bg)
        // E-ink (high contrast): no tinted fill, the field is outlined instead (see below).
        if (themeColors.highContrast) return@remember c
        val lum = 0.299f * c.red + 0.587f * c.green + 0.114f * c.blue
        if (lum < 0.5f)
            androidx.compose.ui.graphics.Color(
                red = (c.red + (1f - c.red) * 0.1f).coerceIn(0f, 1f),
                green = (c.green + (1f - c.green) * 0.1f).coerceIn(0f, 1f),
                blue = (c.blue + (1f - c.blue) * 0.1f).coerceIn(0f, 1f),
                alpha = 1f
            )
        else
            androidx.compose.ui.graphics.Color(
                red = (c.red * 0.9f).coerceIn(0f, 1f),
                green = (c.green * 0.9f).coerceIn(0f, 1f),
                blue = (c.blue * 0.9f).coerceIn(0f, 1f),
                alpha = 1f
            )
    }
    val searchFgColor = remember(themeColors.fg) { parseHexColor(themeColors.fg) }
    val searchCmtColor = remember(themeColors.commentColor) { parseHexColor(themeColors.commentColor) }

    var searchQuery by remember { mutableStateOf("") }
    val isSearching = searchQuery.isNotBlank()

    var showNewDialog by remember { mutableStateOf(false) }
    var newFileName by remember { mutableStateOf("") }
    var showFolderPicker by remember { mutableStateOf(false) }
    var permissionBannerDismissed by remember { mutableStateOf(false) }

    var contextEntry by remember { mutableStateOf<DocEntry?>(null) }
    var showContextMenu by remember { mutableStateOf(false) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var renameValue by remember { mutableStateOf("") }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showInfoDialog by remember { mutableStateOf(false) }

    // Entry highlighted by the last tap — used for keyboard shortcuts
    var selectedEntry by remember { mutableStateOf<DocEntry?>(null) }

    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(snackbarMessage) {
        val msg = snackbarMessage
        if (msg != null) {
            snackbarHostState.showSnackbar(msg)
            vm.dismissSnackbar()
        }
    }

    val favPaths by remember { derivedStateOf { favoriteDocs.map { it.path }.toSet() } }
    val recentOnly by remember {
        derivedStateOf { recentDocs.filter { r -> r.path !in favPaths } }
    }

    val searchResults = remember(searchQuery, favoriteDocs, docs, recentOnly) {
        if (searchQuery.isBlank()) emptyList()
        else {
            val seen = mutableSetOf<String>()
            (favoriteDocs + docs + recentOnly).filter { entry ->
                seen.add(entry.path) && entry.name.contains(searchQuery, ignoreCase = true)
            }
        }
    }

    // Keyboard shortcut support (hardware keyboard + virtual keyboard via icon)
    val focusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    val density = LocalDensity.current
    val imeVisible = WindowInsets.ime.getBottom(density) > 0
    var imeAllowed by remember { mutableStateOf(false) }
    var shortcutBuffer by remember { mutableStateOf(TextFieldValue("")) }

    // Select file: open an individual file from anywhere on disk — mirrors the
    // web version's `o` shortcut / openFromDisk() (File System Access API).
    val context = LocalContext.current
    val openFileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (_: SecurityException) {}
            imeAllowed = false
            vm.openExternalContent(uri, context.contentResolver, true)
            onOpenExternalFile()
        }
    }

    // Arrow-key navigation over the visible file list — mirrors the web version's
    // ArrowUp/ArrowDown handling of `.br-nav-item` rows (ordered Favorites -> Documents -> Recent).
    val listState = rememberLazyListState()
    val navScope = rememberCoroutineScope()
    // Folders are tap-only; arrow keys navigate files (Favorites -> Documents -> Recent,
    // or just the current folder's files when inside a subfolder, or search results).
    val navEntries = when {
        isSearching -> searchResults
        inSubdir -> docs
        else -> favoriteDocs + docs + recentOnly
    }

    // Absolute LazyColumn item index for `entry` — must mirror the `item`/`items` emission
    // order in the LazyColumn below (scratchpad, permission banner, then either the
    // single-folder view or Favorites/Folders/Documents/Recent at the root).
    fun navItemIndex(entry: DocEntry): Int {
        var idx = 2 // search field + scratchpad row
        if (!storageGranted && !permissionBannerDismissed) idx++
        if (isSearching) {
            val i = searchResults.indexOfFirst { it.path == entry.path }
            return if (i >= 0) idx + i else idx
        }
        if (inSubdir) {
            idx++           // breadcrumb header
            idx++           // ".." row
            idx += subdirs.size
            val i = docs.indexOfFirst { it.path == entry.path }
            return if (i >= 0) idx + i else idx
        }
        if (favoriteDocs.isNotEmpty()) {
            idx++
            val i = favoriteDocs.indexOfFirst { it.path == entry.path }
            if (i >= 0) return idx + i
            idx += favoriteDocs.size
        }
        if (subdirs.isNotEmpty()) {
            idx++ // "Folders" header
            idx += subdirs.size
        }
        idx++ // "Documents" header
        if (docs.isEmpty()) {
            idx++ // empty placeholder row
        } else {
            val i = docs.indexOfFirst { it.path == entry.path }
            if (i >= 0) return idx + i
            idx += docs.size
        }
        if (recentOnly.isNotEmpty()) {
            idx++ // "Recent" header
            val i = recentOnly.indexOfFirst { it.path == entry.path }
            if (i >= 0) return idx + i
        }
        return idx
    }

    // System back goes up one folder while navigating subfolders.
    BackHandler(enabled = inSubdir) { selectedEntry = null; vm.browserUp() }

    fun navMove(delta: Int) {
        if (navEntries.isEmpty()) return
        val cur = selectedEntry?.let { e -> navEntries.indexOfFirst { it.path == e.path } } ?: -1
        val next = if (cur < 0) (if (delta > 0) 0 else navEntries.lastIndex)
                   else ((cur + delta) % navEntries.size + navEntries.size) % navEntries.size
        val entry = navEntries[next]
        selectedEntry = entry
        navScope.launch { listState.animateScrollToItem(navItemIndex(entry)) }
    }

    val backDispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher

    fun handleShortcut(ch: Char) {
        shortcutBuffer = TextFieldValue("")
        // r/d/b/f/i act on the highlighted entry, defaulting to the first
        // visible entry if none has been highlighted yet via arrow keys
        // (mirrors Tcl, where the browser always has a row selected).
        val entry = selectedEntry ?: navEntries.firstOrNull()?.also { selectedEntry = it }
        when (ch.lowercaseChar()) {
            'n' -> showNewDialog = true
            't' -> { imeAllowed = false; onOpenScratchpad() }
            'c' -> onNavigateSettings()
            'f' -> entry?.let { vm.toggleFavorite(it) }
            'r' -> entry?.let {
                contextEntry = it
                renameValue = it.name.substringBeforeLast('.')
                showRenameDialog = true
            }
            'd' -> entry?.let { contextEntry = it; showDeleteConfirm = true }
            'b' -> entry?.let { vm.backupFile(it) }
            'i' -> entry?.let { contextEntry = it; showInfoDialog = true }
            'z' -> vm.refreshDocs()
            'q' -> backDispatcher?.onBackPressed()
            else -> {}
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("WrithDeck", fontFamily = FontFamily.Monospace) },
                actions = {
                    // Select folder: change the documents folder — mirrors the web
                    // version's `w` shortcut / openFolder() (watch a local folder).
                    IconButton(
                        onClick = { showFolderPicker = true },
                        enabled = storageGranted
                    ) {
                        Icon(Icons.Filled.FolderOpen, contentDescription = stringResource(R.string.browser_action_select_folder))
                    }
                    // Select file: open an individual file — mirrors the web
                    // version's `o` shortcut / openFromDisk().
                    IconButton(onClick = { openFileLauncher.launch(arrayOf("*/*")) }) {
                        Icon(Icons.Filled.FileOpen, contentDescription = stringResource(R.string.browser_action_select_file))
                    }
                    // Virtual keyboard toggle
                    IconButton(onClick = {
                        if (imeVisible) {
                            imeAllowed = false
                            keyboardController?.hide()
                        } else {
                            imeAllowed = true
                            try { focusRequester.requestFocus() } catch (_: Exception) {}
                            keyboardController?.show()
                        }
                    }) {
                        Icon(Icons.Default.Keyboard, contentDescription = stringResource(R.string.browser_action_keyboard_shortcuts))
                    }
                    IconButton(onClick = onNavigateSettings) {
                        Icon(Icons.Default.Settings, contentDescription = stringResource(R.string.browser_action_settings))
                    }
                }
            )
        },
        floatingActionButton = {
            // E-ink (high contrast): solid foreground-colour button, no grey fill and no shadow.
            val hc = themeColors.highContrast
            FloatingActionButton(
                onClick = { showNewDialog = true },
                containerColor = if (hc) MaterialTheme.colorScheme.primary else FloatingActionButtonDefaults.containerColor,
                contentColor = if (hc) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.contentColorFor(FloatingActionButtonDefaults.containerColor),
                elevation = if (hc) FloatingActionButtonDefaults.elevation(0.dp, 0.dp, 0.dp, 0.dp)
                            else FloatingActionButtonDefaults.elevation()
            ) {
                Icon(Icons.Default.Add, contentDescription = stringResource(R.string.browser_action_new))
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        if (!engineReady) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        } else {
            Box(Modifier.fillMaxSize().padding(padding)) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize()
                ) {
                    // Search field
                    item(key = "search") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp)
                                .background(searchBgColor, RoundedCornerShape(8.dp))
                                .then(if (themeColors.highContrast)
                                    Modifier.border(1.5.dp, searchFgColor, RoundedCornerShape(8.dp))
                                else Modifier),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Default.Search,
                                contentDescription = null,
                                tint = searchCmtColor,
                                modifier = Modifier.padding(start = 12.dp, end = 8.dp).size(18.dp)
                            )
                            BasicTextField(
                                value = searchQuery,
                                onValueChange = { searchQuery = it; selectedEntry = null },
                                textStyle = LocalTextStyle.current.copy(
                                    fontFamily = FontFamily.Monospace,
                                    color = searchFgColor
                                ),
                                singleLine = true,
                                modifier = Modifier.weight(1f).padding(vertical = 10.dp),
                                decorationBox = { innerTextField ->
                                    Box {
                                        if (searchQuery.isEmpty()) {
                                            Text(
                                                stringResource(R.string.browser_search_placeholder),
                                                fontFamily = FontFamily.Monospace,
                                                style = MaterialTheme.typography.bodyMedium.copy(color = searchCmtColor)
                                            )
                                        }
                                        innerTextField()
                                    }
                                }
                            )
                            if (searchQuery.isNotEmpty()) {
                                IconButton(
                                    onClick = { searchQuery = ""; selectedEntry = null },
                                    modifier = Modifier.size(36.dp)
                                ) {
                                    Icon(
                                        Icons.Default.Clear,
                                        contentDescription = stringResource(R.string.browser_search_clear),
                                        tint = searchCmtColor,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }

                    // Scratchpad — always-visible quick note
                    item(key = "scratchpad") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { imeAllowed = false; onOpenScratchpad() }
                                .padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.browser_scratchpad_label),
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f).padding(vertical = 8.dp)
                            )
                            Text(
                                text = "t",
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                modifier = Modifier.padding(end = 12.dp)
                            )
                        }
                        HorizontalDivider()
                    }

                    // Storage permission banner
                    if (!storageGranted && !permissionBannerDismissed) {
                        item {
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.secondaryContainer
                                )
                            ) {
                                Column(
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
                                ) {
                                    Text(
                                        stringResource(R.string.browser_permission_title),
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer
                                    )
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        stringResource(R.string.browser_permission_private_message),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer
                                    )
                                    Spacer(Modifier.height(8.dp))
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.End
                                    ) {
                                        TextButton(onClick = { permissionBannerDismissed = true }) {
                                            Text(stringResource(R.string.browser_permission_keep_private))
                                        }
                                        Spacer(Modifier.width(8.dp))
                                        Button(onClick = onRequestPermission) {
                                            Text(stringResource(R.string.browser_permission_grant_access))
                                        }
                                    }
                                    Text(
                                        stringResource(R.string.browser_permission_grant_message),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.7f)
                                    )
                                }
                            }
                        }
                    }

                    if (isSearching) {
                        if (searchResults.isEmpty()) {
                            item {
                                Box(
                                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                                    contentAlignment = Alignment.CenterStart
                                ) {
                                    Text(
                                        stringResource(R.string.browser_search_no_results, searchQuery),
                                        fontFamily = FontFamily.Monospace,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        } else {
                            items(searchResults, key = { "search_${it.path}" }) { entry ->
                                DocListItem(
                                    entry = entry,
                                    isFavorite = entry.path in favPaths,
                                    isSelected = selectedEntry?.path == entry.path,
                                    onClick = { selectedEntry = entry; imeAllowed = false; onOpenFile(entry) },
                                    onLongClick = { selectedEntry = entry; contextEntry = entry; showContextMenu = true },
                                    onToggleFavorite = { selectedEntry = entry; vm.toggleFavorite(entry) }
                                )
                            }
                        }
                    } else if (inSubdir) {
                        // Single-folder navigation view (breadcrumb, "..", folders, files)
                        item { SectionHeader(browserDir?.let { File(it).name } ?: "") }
                        item { FolderNavItem(label = "..", onClick = { selectedEntry = null; vm.browserUp() }) }
                        items(subdirs, key = { "dir_${it.path}" }) { d ->
                            FolderNavItem(label = "${d.name}/", onClick = { selectedEntry = null; vm.enterDir(d.path) })
                        }
                        if (docs.isEmpty()) {
                            item { EmptyDocsRow() }
                        } else {
                            items(docs, key = { it.path }) { entry ->
                                DocListItem(
                                    entry = entry,
                                    isFavorite = entry.path in favPaths,
                                    isSelected = selectedEntry?.path == entry.path,
                                    onClick = { selectedEntry = entry; imeAllowed = false; onOpenFile(entry) },
                                    onLongClick = { selectedEntry = entry; contextEntry = entry; showContextMenu = true },
                                    onToggleFavorite = { selectedEntry = entry; vm.toggleFavorite(entry) }
                                )
                            }
                        }
                    } else {
                        // Favorites section
                        if (favoriteDocs.isNotEmpty()) {
                            item { SectionHeader(stringResource(R.string.browser_section_favorites)) }
                            items(favoriteDocs, key = { "fav_${it.path}" }) { entry ->
                                DocListItem(
                                    entry = entry,
                                    isFavorite = true,
                                    isSelected = selectedEntry?.path == entry.path,
                                    onClick = { selectedEntry = entry; imeAllowed = false; onOpenFile(entry) },
                                    onLongClick = { selectedEntry = entry; contextEntry = entry; showContextMenu = true },
                                    onToggleFavorite = { selectedEntry = entry; vm.toggleFavorite(entry) }
                                )
                            }
                        }

                        // Folders section (subfolders of the documents folder)
                        if (subdirs.isNotEmpty()) {
                            item { SectionHeader(stringResource(R.string.browser_section_folders)) }
                            items(subdirs, key = { "dir_${it.path}" }) { d ->
                                FolderNavItem(label = "${d.name}/", onClick = { selectedEntry = null; vm.enterDir(d.path) })
                            }
                        }

                        // Documents section
                        item { SectionHeader(stringResource(R.string.browser_section_documents)) }
                        if (docs.isEmpty()) {
                            item { EmptyDocsRow() }
                        } else {
                            items(docs, key = { it.path }) { entry ->
                                DocListItem(
                                    entry = entry,
                                    isFavorite = entry.path in favPaths,
                                    isSelected = selectedEntry?.path == entry.path,
                                    onClick = { selectedEntry = entry; imeAllowed = false; onOpenFile(entry) },
                                    onLongClick = { selectedEntry = entry; contextEntry = entry; showContextMenu = true },
                                    onToggleFavorite = { selectedEntry = entry; vm.toggleFavorite(entry) }
                                )
                            }
                        }

                        // Recent section
                        if (recentOnly.isNotEmpty()) {
                            item { SectionHeader(stringResource(R.string.browser_section_recent)) }
                            items(recentOnly, key = { "recent_${it.path}" }) { entry ->
                                DocListItem(
                                    entry = entry,
                                    isFavorite = entry.path in favPaths,
                                    isSelected = selectedEntry?.path == entry.path,
                                    onClick = { selectedEntry = entry; imeAllowed = false; onOpenFile(entry) },
                                    onLongClick = { selectedEntry = entry; contextEntry = entry; showContextMenu = true },
                                    onToggleFavorite = { selectedEntry = entry; vm.toggleFavorite(entry) }
                                )
                            }
                        }
                    }

                    item { Spacer(Modifier.height(80.dp)) }
                }

                // Invisible 1dp field that captures keyboard input for shortcuts.
                // Focus is requested by the keyboard icon button (not auto on open).
                BasicTextField(
                    value = shortcutBuffer,
                    onValueChange = { new ->
                        val ch = new.text.lastOrNull()
                        shortcutBuffer = TextFieldValue("")
                        if (ch != null && ch.isLetter()) handleShortcut(ch)
                    },
                    modifier = Modifier
                        .size(1.dp)
                        .alpha(0f)
                        .focusRequester(focusRequester)
                        .onFocusChanged { fs ->
                            if (fs.isFocused && !imeAllowed) keyboardController?.hide()
                        }
                        .onKeyEvent { event ->
                            if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                            when (event.key) {
                                Key.DirectionDown -> { navMove(1); return@onKeyEvent true }
                                Key.DirectionUp   -> { navMove(-1); return@onKeyEvent true }
                                Key.Enter, Key.NumPadEnter -> {
                                    selectedEntry?.let { entry ->
                                        imeAllowed = false; onOpenFile(entry)
                                    }
                                    return@onKeyEvent true
                                }
                                else -> {}
                            }
                            val ch = event.nativeKeyEvent.unicodeChar.toChar()
                            if (ch.isLetter()) { handleShortcut(ch); true } else false
                        }
                )
            }
        }
    }

    // Context menu
    if (showContextMenu && contextEntry != null) {
        val entry = contextEntry!!
        val isFav = entry.path in favPaths
        AlertDialog(
            onDismissRequest = { showContextMenu = false },
            title = {
                Text(
                    entry.name,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            text = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    TextButton(
                        onClick = {
                            renameValue = entry.name.substringBeforeLast('.')
                            showContextMenu = false
                            showRenameDialog = true
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(stringResource(R.string.browser_ctx_rename), modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Start)
                    }
                    TextButton(
                        onClick = { showContextMenu = false; showDeleteConfirm = true },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            stringResource(R.string.browser_ctx_delete),
                            modifier = Modifier.fillMaxWidth(),
                            textAlign = TextAlign.Start,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    TextButton(
                        onClick = { vm.backupFile(entry); showContextMenu = false },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(stringResource(R.string.browser_ctx_backup), modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Start)
                    }
                    TextButton(
                        onClick = { vm.toggleFavorite(entry); showContextMenu = false },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            if (isFav) stringResource(R.string.browser_ctx_remove_favorite) else stringResource(R.string.browser_ctx_add_favorite),
                            modifier = Modifier.fillMaxWidth(),
                            textAlign = TextAlign.Start
                        )
                    }
                    TextButton(
                        onClick = { showContextMenu = false; showInfoDialog = true },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(stringResource(R.string.browser_ctx_info), modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Start)
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showContextMenu = false }) { Text(stringResource(R.string.browser_dialog_cancel)) }
            }
        )
    }

    // Info dialog
    if (showInfoDialog && contextEntry != null) {
        val entry = contextEntry!!
        val f = File(entry.path)
        val sizeStr = when {
            f.length() < 1024L -> "${f.length()} B"
            f.length() < 1024L * 1024 -> "${"%.1f".format(f.length() / 1024.0)} KB"
            else -> "${"%.1f".format(f.length() / (1024.0 * 1024))} MB"
        }
        val dateStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
            .format(Date(f.lastModified()))
        AlertDialog(
            onDismissRequest = { showInfoDialog = false },
            title = {
                Text(
                    entry.name,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(R.string.browser_info_path), style = MaterialTheme.typography.labelSmall,
                         color = MaterialTheme.colorScheme.primary)
                    Text(entry.path, fontFamily = FontFamily.Monospace,
                         style = MaterialTheme.typography.bodySmall)
                    HorizontalDivider()
                    Text(stringResource(R.string.browser_info_size, sizeStr), style = MaterialTheme.typography.bodyMedium)
                    Text(stringResource(R.string.browser_info_modified, dateStr), style = MaterialTheme.typography.bodyMedium)
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showInfoDialog = false }) { Text(stringResource(R.string.browser_dialog_close)) }
            }
        )
    }

    // Rename dialog
    if (showRenameDialog && contextEntry != null) {
        AlertDialog(
            onDismissRequest = { showRenameDialog = false },
            title = { Text(stringResource(R.string.browser_dialog_rename_title)) },
            text = {
                OutlinedTextField(
                    value = renameValue,
                    onValueChange = { renameValue = it },
                    label = { Text(stringResource(R.string.browser_dialog_rename_label)) },
                    singleLine = true,
                    textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace)
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    if (renameValue.isNotBlank()) vm.renameFile(contextEntry!!, renameValue)
                    showRenameDialog = false; contextEntry = null
                }) { Text(stringResource(R.string.browser_ctx_rename)) }
            },
            dismissButton = {
                TextButton(onClick = { showRenameDialog = false }) { Text(stringResource(R.string.browser_dialog_cancel)) }
            }
        )
    }

    // Delete confirmation
    if (showDeleteConfirm && contextEntry != null) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text(stringResource(R.string.browser_ctx_delete)) },
            text = { Text(stringResource(R.string.browser_dialog_delete_message, contextEntry!!.name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        vm.deleteFile(contextEntry!!)
                        showDeleteConfirm = false
                        contextEntry = null
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) { Text(stringResource(R.string.browser_ctx_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) { Text(stringResource(R.string.browser_dialog_cancel)) }
            }
        )
    }

    // New file dialog
    if (showNewDialog) {
        AlertDialog(
            onDismissRequest = { showNewDialog = false; newFileName = "" },
            title = { Text(stringResource(R.string.browser_dialog_new_file_title)) },
            text = {
                OutlinedTextField(
                    value = newFileName,
                    onValueChange = { newFileName = it },
                    label = { Text(stringResource(R.string.browser_dialog_new_file_label)) },
                    singleLine = true,
                    textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace)
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    if (newFileName.isNotBlank()) vm.createFile(newFileName)
                    showNewDialog = false; newFileName = ""
                }) { Text(stringResource(R.string.browser_dialog_create)) }
            },
            dismissButton = {
                TextButton(onClick = { showNewDialog = false; newFileName = "" }) {
                    Text(stringResource(R.string.browser_dialog_cancel))
                }
            }
        )
    }

    // Select folder dialog
    if (showFolderPicker) {
        val s = vm.getSettingsData()
        FolderPickerDialog(
            initialPath = s.docsCustomDir,
            onDismiss = { showFolderPicker = false },
            onSelect = {
                vm.applySettings(s.copy(docsCustomDir = it))
                showFolderPicker = false
            }
        )
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        text = title.uppercase(),
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp)
    )
}

@Composable
private fun EmptyDocsRow() {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        Text(
            stringResource(R.string.browser_empty_docs),
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun FolderNavItem(label: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            Icons.Filled.FolderOpen,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp)
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = label,
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f).padding(vertical = 8.dp)
        )
    }
    HorizontalDivider()
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DocListItem(
    entry: DocEntry,
    isFavorite: Boolean,
    isSelected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onToggleFavorite: () -> Unit
) {
    val bg = if (isSelected) MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.4f)
             else Color.Transparent
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(bg)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = entry.name,
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f).padding(vertical = 8.dp)
        )
        IconButton(
            onClick = onToggleFavorite,
            modifier = Modifier.size(44.dp)
        ) {
            Icon(
                Icons.Default.Star,
                contentDescription = if (isFavorite) stringResource(R.string.browser_ctx_remove_favorite) else stringResource(R.string.browser_ctx_add_favorite),
                tint = if (isFavorite) MaterialTheme.colorScheme.primary
                       else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.3f),
                modifier = Modifier.size(20.dp)
            )
        }
    }
    HorizontalDivider()
}
