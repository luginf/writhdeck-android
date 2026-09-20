package com.writhdeck.app

import com.writhdeck.app.R
import android.Manifest
import android.app.Application
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.DocumentsContract
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class DocEntry(val name: String, val path: String)
data class StatEntry(val date: String, val words: Int)
data class StatusBar(val left: String = "", val center: String = "", val right: String = "")
data class TocEntry(val level: Int, val title: String, val charOffset: Int)
data class RepetitionEntry(
    val word: String, val line1: Int, val offset1: Int, val line2: Int, val offset2: Int, val dist: Int
)
data class ChapterOccurrence(
    val title: String, val level: Int, val charOffset: Int, val words: List<Pair<String, Int>>
)

// Word distance checked in each direction - mirrors ::cfg_repetition_scope (Tcl) / the
// hardcoded `scope` default in findRepetitions (web); no settings UI on either platform.
private const val REPETITION_SCOPE = 100
private val REPETITION_STOPWORDS = setOf(
    "the", "and", "for", "are", "but", "not", "you", "all", "can", "had", "her", "was", "one", "our", "out",
    "get", "has", "him", "his", "how", "its", "may", "new", "now", "old", "see", "two", "way", "who", "did",
    "that", "this", "with", "from", "have", "were", "they", "their", "been", "when", "then", "than", "also",
    "pour", "dans", "avec", "cette", "comme", "plus", "tout", "mais", "dont", "leur", "bien", "meme", "sans",
    "sous", "tres", "aussi", "entre", "donc", "etre", "avoir", "faire", "dire", "voir", "vouloir"
)

data class WsSnapshot(
    val file: DocEntry?,
    val content: String,
    val dirty: Boolean,
    val wordCount: Int,
    val writable: Boolean,
    val extUri: Uri?,
    val extWritable: Boolean,
    val cursorOffset: Int,
    val scratchpad: Boolean = false
) {
    companion object { fun empty() = WsSnapshot(null, "", false, 0, true, null, false, 0) }
}

data class SettingsData(
    val scheme: String = "default",
    val fontSize: Int = 16,
    val fontFamily: String = "monospace",
    val fontBold: Boolean = false,
    val blockCursor: Boolean = false,
    val cursorBlink: Boolean = false,
    val pageNavButtons: Boolean = false,
    val marginWidth: Int = 16,
    val marginHeight: Int = 16,
    val wordGoal: Int = 0,
    val headingMarker: String = "=",
    val markdownSupport: Boolean = true,
    val commentMarker: String = "%",
    val boldMarker: String = "**",
    val italicMarker: String = "//",
    val underlineMarker: String = "__",
    val strikethroughMarker: String = "--",
    val autosaveEnabled: Boolean = true,
    val autosaveInterval: Int = 1,
    val timerType: String = "countdown",
    val timerDuration: Int = 25,
    val timerSound: Boolean = false,
    val timerAlert: Boolean = false,
    val chronoShow: Boolean = false,
    val statusLeft: String = "ws filename dirty",
    val statusCenter: String = "words",
    val statusRight: String = "timer",
    val hemingwayMode: Boolean = false,
    val lineSpacing: Float = 1.5f,
    val browserFilter: String = "*.txt *.t2t *.md *.ini",
    val browserShowAll: Boolean = false,
    val browserSubdirs: Boolean = true,
    val docsCustomDir: String = "",
    val spellCheckEnabled: Boolean = true,
    val spellCheckLanguage: String = "system",
    val androidDarkMode: String = "auto",
    val appLanguage: String = "system",
    val headingSizes: Boolean = false,
    val cursorKeyMode: String = "path"
)

class WrithdeckViewModel(app: Application) : AndroidViewModel(app) {

    companion object {
        const val PREFS_NAME = "writhdeck_prefs"
        const val PREF_LANGUAGE = "app_language"
    }

    private val _languageChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val languageChanged: SharedFlow<Unit> = _languageChanged.asSharedFlow()


    private val externalDocsDir = File(
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "writhdeck"
    )
    private val internalDocsDir = File(app.filesDir, "documents")

    private val _storagePermissionGranted = MutableStateFlow(checkStoragePermission())
    val storagePermissionGranted = _storagePermissionGranted.asStateFlow()

    // Fixed location for writhdeck.ini, .writhdeck.json and autosave files —
    // independent of docsCustomDir to avoid a bootstrapping problem (the INI
    // can't be loaded from a directory whose path is itself stored in that INI).
    private val configDir: File get() =
        if (_storagePermissionGranted.value) externalDocsDir else internalDocsDir

    // Configurable documents folder (Settings > Misc > Documents folder). Falls back to
    // configDir when unset or when storage permission isn't granted. Mirrors the Tcl
    // desktop's DOCS_DIR vs DOCS_DIR_DEFAULT split.
    private val docsDir: File get() {
        val custom = config.docsCustomDir.trim()
        return if (custom.isNotEmpty() && _storagePermissionGranted.value) File(custom) else configDir
    }

    // User fonts folder — drop .ttf/.otf files here and they appear in the Fonts tab.
    // Primary location lives next to writhdeck.ini (configDir), auto-created on first run.
    val fontsDir: File get() = File(configDir, "fonts")

    // All folders scanned for user fonts: the primary configDir/fonts plus, when a custom
    // documents folder is set, docsDir/fonts — so fonts can also be kept alongside documents.
    // configDir wins on a filename collision (listed first). De-duplicated by absolute path.
    val fontDirs: List<File> get() =
        listOf(fontsDir, File(docsDir, "fonts")).distinctBy { it.absolutePath }

    private var config = AppConfig()
    private var appState = AppState()
    private lateinit var stateFile: File

    private val _engineReady = MutableStateFlow(false)
    val engineReady = _engineReady.asStateFlow()

    private val _docs = MutableStateFlow<List<DocEntry>>(emptyList())
    val docs = _docs.asStateFlow()

    // Subfolder navigation (optional, gated by config.browserSubdirs). _browserDir
    // is null at the root (dual docsDir/configDir view) or a subfolder path for a
    // single-folder view; _subdirs holds the immediate subfolders of that folder.
    private val _subdirs = MutableStateFlow<List<DocEntry>>(emptyList())
    val subdirs = _subdirs.asStateFlow()
    private val _browserDir = MutableStateFlow<String?>(null)
    val browserDir = _browserDir.asStateFlow()

    private val _recentDocs = MutableStateFlow<List<DocEntry>>(emptyList())
    val recentDocs = _recentDocs.asStateFlow()

    private val _favoriteDocs = MutableStateFlow<List<DocEntry>>(emptyList())
    val favoriteDocs = _favoriteDocs.asStateFlow()

    private val _content = MutableStateFlow("")
    val content = _content.asStateFlow()

    private val _wordCount = MutableStateFlow(0)
    val wordCount = _wordCount.asStateFlow()

    private val _currentFile = MutableStateFlow<DocEntry?>(null)
    val currentFile = _currentFile.asStateFlow()

    // One-shot signal: an external file (Intent VIEW/EDIT) was just loaded and
    // the UI should navigate to the editor. Consumed by AppNavigation so that
    // a later recomposition (e.g. on rotation, with currentFile still set from
    // a since-closed document) doesn't re-trigger navigation to the editor.
    private val _pendingExternalOpen = MutableStateFlow(false)
    val pendingExternalOpen = _pendingExternalOpen.asStateFlow()
    fun consumeExternalOpen() { _pendingExternalOpen.value = false }

    private val _dirty = MutableStateFlow(false)
    val dirty = _dirty.asStateFlow()

    private val _headingMarker = MutableStateFlow("=")
    val headingMarker = _headingMarker.asStateFlow()
    private val _markdownSupport = MutableStateFlow(true)
    val markdownSupport = _markdownSupport.asStateFlow()
    private val _keySave = MutableStateFlow("Control-s")
    val keySave = _keySave.asStateFlow()
    private val _keyFind = MutableStateFlow("Control-f")
    val keyFind = _keyFind.asStateFlow()
    private val _keyReplace = MutableStateFlow("Control-h")
    val keyReplace = _keyReplace.asStateFlow()
    private val _keyGoto = MutableStateFlow("Control-g")
    val keyGoto = _keyGoto.asStateFlow()
    private val _keyClose = MutableStateFlow("Control-q")
    val keyClose = _keyClose.asStateFlow()
    private val _keyToc = MutableStateFlow("F11")
    val keyToc = _keyToc.asStateFlow()
    private val _keyTypewriter = MutableStateFlow("Control-t")
    val keyTypewriter = _keyTypewriter.asStateFlow()
    private val _keyLineNumbers = MutableStateFlow("Control-l")
    val keyLineNumbers = _keyLineNumbers.asStateFlow()
    private val _keyCmdMode = MutableStateFlow("Escape")
    val keyCmdMode = _keyCmdMode.asStateFlow()
    private val _commentMarker = MutableStateFlow("%")
    val commentMarker = _commentMarker.asStateFlow()
    private val _boldMarker = MutableStateFlow("**")
    val boldMarker = _boldMarker.asStateFlow()
    private val _italicMarker = MutableStateFlow("//")
    val italicMarker = _italicMarker.asStateFlow()
    private val _underlineMarker = MutableStateFlow("__")
    val underlineMarker = _underlineMarker.asStateFlow()
    private val _strikethroughMarker = MutableStateFlow("--")
    val strikethroughMarker = _strikethroughMarker.asStateFlow()
    private val _marginWidth = MutableStateFlow(16)
    val marginWidth = _marginWidth.asStateFlow()
    private val _marginHeight = MutableStateFlow(16)
    val marginHeight = _marginHeight.asStateFlow()
    private val _fontSize = MutableStateFlow(16)
    val fontSize = _fontSize.asStateFlow()
    private val _fontFamily = MutableStateFlow("monospace")
    val fontFamily = _fontFamily.asStateFlow()
    private val _userFonts = MutableStateFlow<List<EditorFont>>(emptyList())
    val userFonts = _userFonts.asStateFlow()
    private val _fontBold = MutableStateFlow(false)
    val fontBold = _fontBold.asStateFlow()

    private val _blockCursor = MutableStateFlow(false)
    val blockCursor = _blockCursor.asStateFlow()

    private val _cursorBlink = MutableStateFlow(false)
    val cursorBlink = _cursorBlink.asStateFlow()

    private val _pageNavButtons = MutableStateFlow(false)
    val pageNavButtons = _pageNavButtons.asStateFlow()

    private val _spellCheckEnabled = MutableStateFlow(true)
    val spellCheckEnabled = _spellCheckEnabled.asStateFlow()

    private val _spellCheckLanguage = MutableStateFlow("system")
    val spellCheckLanguage = _spellCheckLanguage.asStateFlow()

    private val _appLanguage = MutableStateFlow("system")
    val appLanguage = _appLanguage.asStateFlow()

    private val _headingSizes = MutableStateFlow(false)
    val headingSizes = _headingSizes.asStateFlow()

    private val _timerType = MutableStateFlow("countdown")
    val timerType = _timerType.asStateFlow()

    private val _themeColors = MutableStateFlow(ThemeColors())
    val themeColors = _themeColors.asStateFlow()

    private val _darkModePreference = MutableStateFlow("auto")
    val darkModePreference = _darkModePreference.asStateFlow()

    private val _statusBar = MutableStateFlow(StatusBar())
    val statusBar = _statusBar.asStateFlow()
    private val _timerActive = MutableStateFlow(false)
    val timerActive = _timerActive.asStateFlow()
    private val _timerRemaining = MutableStateFlow(0)
    val timerRemaining = _timerRemaining.asStateFlow()
    private val _timerLastTick = MutableStateFlow(0L)
    val timerLastTick = _timerLastTick.asStateFlow()
    private val _timerAlertPending = MutableStateFlow(false)
    val timerAlertPending = _timerAlertPending.asStateFlow()

    private val _fileWritable = MutableStateFlow(true)
    val fileWritable = _fileWritable.asStateFlow()

    private val _showReadOnlySaveAs = MutableStateFlow(false)
    val showReadOnlySaveAs = _showReadOnlySaveAs.asStateFlow()
    fun dismissReadOnlySaveAs() { _showReadOnlySaveAs.value = false }

    private val _isScratchpad = MutableStateFlow(false)
    val isScratchpad = _isScratchpad.asStateFlow()

    private val _customSchemes = MutableStateFlow<Map<String, SchemeColors>>(emptyMap())
    val customSchemes = _customSchemes.asStateFlow()

    private val _activeScheme = MutableStateFlow("default")
    val activeScheme = _activeScheme.asStateFlow()

    private val _activeProfile = MutableStateFlow("default")
    val activeProfile = _activeProfile.asStateFlow()

    private val _profileNames = MutableStateFlow(listOf("default", "novel"))
    val profileNames = _profileNames.asStateFlow()

    // Cursor restore: set before currentFile changes so remember(path, wsActive) picks it up.
    private val _initialCursorOffset = MutableStateFlow(0)
    val initialCursorOffset = _initialCursorOffset.asStateFlow()

    // Live cursor — plain var updated on every selection change; survives rotation without StateFlow overhead.
    var liveCursor: Int = 0
        private set
    fun updateLiveCursor(offset: Int) { liveCursor = offset; refreshStatus() }

    /** Hardware page-turn keys (page_nav_buttons) reaching the Activity while the editor has
     *  no keyboard focus (the usual case on a touch-only e-ink reader: nothing was tapped
     *  yet). Installed by EditorScreen while the option is active, null otherwise. Args:
     *  keyCode, isRepeat (key repeat / key-up: consume without turning the page).
     *  Returns true when the key is a page key that was consumed. */
    var pageKeyHandler: ((Int, Boolean) -> Boolean)? = null

    // Workspace
    private val _wsActive = MutableStateFlow(1)
    val wsActive = _wsActive.asStateFlow()
    private val _wsDualMode = MutableStateFlow(false)
    val wsDualMode = _wsDualMode.asStateFlow()

    private var ws1Snap = WsSnapshot.empty()
    private var ws2Snap = WsSnapshot.empty()

    private val _snackbarMessage = MutableStateFlow<String?>(null)
    val snackbarMessage = _snackbarMessage.asStateFlow()

    private val _hemingwayMode = MutableStateFlow(false)
    val hemingwayMode = _hemingwayMode.asStateFlow()

    private val _lineNumbersEnabled = MutableStateFlow(false)
    val lineNumbersEnabled = _lineNumbersEnabled.asStateFlow()

    private val _lineSpacing = MutableStateFlow(1.5f)
    val lineSpacing = _lineSpacing.asStateFlow()

    private val _toc = MutableStateFlow<List<TocEntry>>(emptyList())
    val toc = _toc.asStateFlow()

    private var timerJob: Job? = null
    private var autosaveJob: Job? = null
    private var wordCountJob: Job? = null
    private var clockJob: Job? = null
    private var tocJob: Job? = null
    private var externalUri: Uri? = null
    private var externalWritable = false

    init {
        viewModelScope.launch { initApp() }
    }

    private suspend fun initApp() {
        val dd = configDir.also { it.mkdirs() }
        stateFile = File(dd, ".writhdeck.json")

        config = withContext(Dispatchers.IO) {
            val iniFile = File(dd, "writhdeck.ini")
            if (iniFile.exists()) {
                val raw = iniFile.readText()
                val migrated = IniParser.migrateProfileScopedKeys(IniParser.migrateLegacyFormat(raw))
                if (migrated != raw) iniFile.writeText(migrated)
                IniParser.parse(migrated)
            } else {
                val defaultConfig = AppConfig()
                iniFile.writeText(IniParser.write(defaultConfig))
                defaultConfig
            }
        }
        appState = withContext(Dispatchers.IO) { StateStore.load(stateFile) }

        applyConfig()
        _timerRemaining.value = if (config.timerType == "stopwatch") 0 else config.timerDurationSecs()
        _timerLastTick.value = 0L
        _timerActive.value = false

        _engineReady.value = true
        refreshDocs()
        refreshFavorites()
        refreshRecents()
        refreshStatus()
        refreshUserFonts()
    }

    /** Re-scans [fontsDir] for user-supplied `.ttf`/`.otf` files (creating the folder on
     *  first run so the user has somewhere to drop them) and publishes the result to
     *  [userFonts]. Called at startup and whenever the Settings screen opens. */
    fun refreshUserFonts() {
        viewModelScope.launch {
            _userFonts.value = withContext(Dispatchers.IO) {
                // Auto-create only the primary folder; docsDir/fonts is scanned if the user
                // made it, but we don't clutter their documents folder by creating it.
                fontsDir.also { runCatching { it.mkdirs() } }
                FontManager.listUserFonts(fontDirs)
            }
        }
    }

    private fun applyConfig() {
        _headingMarker.value = config.headingMarker
        _markdownSupport.value = config.markdownSupport
        _commentMarker.value = config.commentMarker
        _boldMarker.value = config.boldMarker
        _italicMarker.value = config.italicMarker
        _underlineMarker.value = config.underlineMarker
        _strikethroughMarker.value = config.strikethroughMarker
        _keySave.value = config.keySave
        _keyFind.value = config.keyFind
        _keyReplace.value = config.keyReplace
        _keyGoto.value = config.keyGoto
        _keyClose.value = config.keyClose
        _keyToc.value = config.keyToc
        _keyTypewriter.value = config.keyTypewriter
        _keyLineNumbers.value = config.keyLineNumbers
        _keyCmdMode.value = config.keyCmdMode
        _timerType.value = config.timerType
        _marginWidth.value = config.marginWidth
        _marginHeight.value = config.marginHeight
        _fontSize.value = config.fontSize
        _fontFamily.value = config.fontFamily
        _fontBold.value = config.fontBold
        _blockCursor.value = config.blockCursor
        _cursorBlink.value = config.cursorBlink
        _pageNavButtons.value = config.pageNavButtons
        _spellCheckEnabled.value = config.spellCheckEnabled
        _spellCheckLanguage.value = config.spellCheckLanguage
        _appLanguage.value = config.appLanguage
        _headingSizes.value = config.headingSizes
        getApplication<Application>().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(PREF_LANGUAGE, config.appLanguage).apply()
        _darkModePreference.value = config.androidDarkMode
        _customSchemes.value = config.customSchemes
        _activeScheme.value = config.scheme
        _activeProfile.value = config.activeProfile
        _profileNames.value = config.profileNames
        _themeColors.value = config.themeColors(resolveUseDark())
        _hemingwayMode.value = config.hemingwayMode
        _lineNumbersEnabled.value = config.lineNumbers
        _lineSpacing.value = config.lineSpacing
        restartAutosave()
        startClockJob()
        scheduleRebuildToc()
    }

    private fun startClockJob() {
        clockJob?.cancel()
        val usesClock = listOf(config.statusLeft, config.statusCenter, config.statusRight)
            .any { it.contains("clock") }
        if (!usesClock) { clockJob = null; return }
        clockJob = viewModelScope.launch {
            while (true) {
                delay(10_000L)
                refreshStatus()
            }
        }
    }

    private fun scheduleRebuildToc() {
        tocJob?.cancel()
        tocJob = viewModelScope.launch {
            delay(300)
            val text = _content.value
            val marker = config.headingMarker
            val md = config.markdownSupport
            _toc.value = withContext(Dispatchers.Default) { buildTocInternal(text, marker, md) }
        }
    }

    private fun buildTocInternal(text: String, headingMarker: String, markdownSupport: Boolean): List<TocEntry> {
        val entries = mutableListOf<TocEntry>()
        val mLen = headingMarker.length
        val mdRe = if (markdownSupport) Regex("^(#{1,6})\\s+(.+)$") else null
        var offset = 0
        for (line in text.lines()) {
            val trimmed = line.trim()
            var added = false
            if (mLen > 0 && trimmed.startsWith(headingMarker) && trimmed.endsWith(headingMarker)) {
                var level = 0; var pos = 0
                while (pos + mLen <= trimmed.length &&
                       trimmed.substring(pos, pos + mLen) == headingMarker) { level++; pos += mLen }
                var end = trimmed.length
                while (end >= mLen && trimmed.substring(end - mLen, end) == headingMarker) { end -= mLen }
                val title = if (end > pos) trimmed.substring(pos, end).trim() else ""
                if (level > 0 && title.isNotEmpty()) { entries.add(TocEntry(level, title, offset)); added = true }
            }
            if (!added && mdRe != null) {
                val m = mdRe.find(trimmed)
                if (m != null) entries.add(TocEntry(m.groupValues[1].length, m.groupValues[2].trim(), offset))
            }
            offset += line.length + 1
        }
        return entries
    }

    private fun resolveUseDark(): Boolean = when (config.androidDarkMode) {
        "yes" -> true
        "no"  -> false
        else  -> isSystemDarkMode()
    }

    // --- Autosave ---

    private fun restartAutosave() {
        autosaveJob?.cancel()
        autosaveJob = null
        if (!config.autosaveEnabled) return
        val intervalMs = config.autosaveInterval.coerceAtLeast(1).toLong() * 60_000L
        autosaveJob = viewModelScope.launch {
            while (true) {
                delay(intervalMs)
                doAutosave()
            }
        }
    }

    private suspend fun doAutosave() {
        if (!_dirty.value) return
        val content = _content.value
        val name = _currentFile.value?.name ?: return
        val ws = _wsActive.value
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val text = "$name\n$ts\n\n-------------------------\n$content"
        withContext(Dispatchers.IO) {
            try { File(configDir, "autosave_ws0$ws.txt").writeText(text) } catch (_: Exception) {}
        }
    }

    // --- Storage permission ---

    fun onStoragePermissionGranted() {
        if (_storagePermissionGranted.value) return
        _storagePermissionGranted.value = true
        viewModelScope.launch {
            _snackbarMessage.value = "Migrating documents..."
            withContext(Dispatchers.IO) {
                externalDocsDir.mkdirs()
                internalDocsDir.listFiles()?.filter { it.isFile }?.forEach { f ->
                    val dst = File(externalDocsDir, f.name)
                    if (!dst.exists()) f.copyTo(dst)
                    f.delete()
                }
            }
            _engineReady.value = false
            timerJob?.cancel(); timerJob = null
            autosaveJob?.cancel(); autosaveJob = null
            initApp()
            _snackbarMessage.value = "Documents stored in Documents/writhdeck/"
        }
    }

    fun dismissSnackbar() { _snackbarMessage.value = null }

    // --- Docs ---

    fun refreshDocs() {
        viewModelScope.launch(Dispatchers.IO) {
            docsDir.mkdirs()
            // Reset to root if subfolder navigation was turned off while inside one.
            if (!config.browserSubdirs && _browserDir.value != null) _browserDir.value = null
            val cwd = _browserDir.value
            fun subdirsOf(dir: File): List<DocEntry> =
                if (!config.browserSubdirs) emptyList()
                else dir.listFiles { f -> f.isDirectory && f.name != "backups" && !f.name.startsWith(".") }
                    ?.toList().orEmpty()
                    .sortedBy { it.name.lowercase() }
                    .map { DocEntry(it.name, it.absolutePath) }

            if (config.browserSubdirs && cwd != null) {
                // Single-folder navigation view.
                val dir = File(cwd)
                _docs.value = (dir.listFiles { f -> f.isFile && config.matchesBrowserFilter(f.name) }?.toList() ?: emptyList())
                    .sortedByDescending { it.lastModified() }
                    .map { DocEntry(it.name, it.absolutePath) }
                _subdirs.value = subdirsOf(dir)
            } else {
                // Root view. If a custom docs folder is set, also list configDir (where
                // writhdeck.ini and .writhdeck.json live) so those files don't disappear
                // from the browser — mirrors the Tcl desktop's DOCS_DIR/DOCS_DIR_DEFAULT dual-listing.
                val dirs = if (docsDir.absolutePath != configDir.absolutePath) listOf(docsDir, configDir) else listOf(docsDir)
                _docs.value = dirs
                    .flatMap { dir -> dir.listFiles { f -> f.isFile && config.matchesBrowserFilter(f.name) }?.toList() ?: emptyList() }
                    .sortedByDescending { it.lastModified() }
                    .map { DocEntry(it.name, it.absolutePath) }
                _subdirs.value = subdirsOf(docsDir)
            }
        }
    }

    /** Enter a subfolder (subfolder navigation). */
    fun enterDir(path: String) {
        _browserDir.value = path
        refreshDocs()
    }

    /** Go up one folder; back to the root view when leaving the top docs folder. */
    fun browserUp() {
        val cwd = _browserDir.value ?: return
        val parent = File(cwd).parentFile?.absolutePath
        _browserDir.value = if (parent == null || parent == docsDir.absolutePath || parent == configDir.absolutePath) null else parent
        refreshDocs()
    }

    fun refreshFavorites() {
        _favoriteDocs.value = appState.favorites.mapNotNull { path ->
            val f = File(path)
            if (f.exists()) DocEntry(f.name, f.absolutePath) else null
        }
    }

    fun setDarkModePreference(pref: String) {
        config = config.copy(androidDarkMode = pref)
        _darkModePreference.value = pref
        _themeColors.value = config.themeColors(resolveUseDark())
        viewModelScope.launch(Dispatchers.IO) {
            val iniFile = File(configDir, "writhdeck.ini")
            if (iniFile.exists()) {
                iniFile.writeText(IniParser.patchProfileKey(iniFile.readText(), config.activeProfile, "android_dark_mode", pref))
            } else {
                iniFile.writeText(IniParser.write(config))
            }
        }
    }

    fun setLineNumbersEnabled(enabled: Boolean) {
        config = config.copy(lineNumbers = enabled)
        _lineNumbersEnabled.value = enabled
        viewModelScope.launch(Dispatchers.IO) {
            val iniFile = File(configDir, "writhdeck.ini")
            if (iniFile.exists()) {
                iniFile.writeText(IniParser.patchProfileKey(iniFile.readText(), config.activeProfile, "line_numbers", if (enabled) "yes" else "no"))
            } else {
                iniFile.writeText(IniParser.write(config))
            }
        }
    }

    fun setBlockCursor(enabled: Boolean) {
        config = config.copy(blockCursor = enabled)
        _blockCursor.value = enabled
        viewModelScope.launch(Dispatchers.IO) {
            val iniFile = File(configDir, "writhdeck.ini")
            if (iniFile.exists()) {
                iniFile.writeText(IniParser.patchProfileKey(iniFile.readText(), config.activeProfile, "block_cursor", if (enabled) "yes" else "no"))
            } else {
                iniFile.writeText(IniParser.write(config))
            }
        }
    }

    fun setSpellCheckEnabled(enabled: Boolean) {
        config = config.copy(spellCheckEnabled = enabled)
        _spellCheckEnabled.value = enabled
        viewModelScope.launch(Dispatchers.IO) {
            val iniFile = File(configDir, "writhdeck.ini")
            if (iniFile.exists()) {
                iniFile.writeText(IniParser.patchKeys(iniFile.readText(), "spell_check" to if (enabled) "yes" else "no"))
            } else {
                iniFile.writeText(IniParser.write(config))
            }
        }
    }

    /** Switch the active profile (`profile` in `[editor]`). Unlike the other setters, this
     *  re-derives the whole config from disk afterwards, since profile sub-sections
     *  (`[profiles] -> [<name>]`) override scheme/margins/word goal/etc. — the new values
     *  can't be computed from the in-memory config alone. */
    fun switchProfile(name: String) {
        if (name == config.activeProfile) return
        viewModelScope.launch(Dispatchers.IO) {
            val iniFile = File(configDir, "writhdeck.ini")
            val text = if (iniFile.exists()) iniFile.readText() else IniParser.write(config)
            val patched = IniParser.patchKeys(text, "profile" to name)
            iniFile.writeText(patched)
            config = IniParser.parse(patched)
            applyConfig()
            refreshDocs()
            refreshStatus()
        }
    }

    fun newProfile(name: String, s: SettingsData) {
        viewModelScope.launch(Dispatchers.IO) {
            val iniFile = File(configDir, "writhdeck.ini")
            fun b(v: Boolean) = if (v) "yes" else "no"
            var text = if (iniFile.exists()) iniFile.readText() else IniParser.write(config)
            text = IniParser.patchProfileKey(text, name, "scheme",            s.scheme)
            text = IniParser.patchProfileKey(text, name, "heading_marker",    s.headingMarker)
            text = IniParser.patchProfileKey(text, name, "markdown_headings", b(s.markdownSupport))
            text = IniParser.patchProfileKey(text, name, "markdown_support",  b(s.markdownSupport))
            text = IniParser.patchProfileKey(text, name, "margin_width",      s.marginWidth.toString())
            text = IniParser.patchProfileKey(text, name, "margin_height",     s.marginHeight.toString())
            text = IniParser.patchProfileKey(text, name, "word_goal",         s.wordGoal.toString())
            text = IniParser.patchProfileKey(text, name, "font_size",         s.fontSize.toString())
            text = IniParser.patchProfileKey(text, name, "font_family",       s.fontFamily)
            text = IniParser.patchProfileKey(text, name, "font_bold",         b(s.fontBold))
            text = IniParser.patchProfileKey(text, name, "line_spacing",      IniParser.lineSpacingToIni(s.lineSpacing).toString())
            text = IniParser.patchProfileKey(text, name, "block_cursor",      b(s.blockCursor))
            text = IniParser.patchProfileKey(text, name, "android_dark_mode", s.androidDarkMode)
            text = IniParser.patchProfileKey(text, name, "status_left",       s.statusLeft)
            text = IniParser.patchProfileKey(text, name, "status_center",     s.statusCenter)
            text = IniParser.patchProfileKey(text, name, "status_right",      s.statusRight)
            text = IniParser.patchKeys(text, "profile" to name)
            iniFile.writeText(text)
            config = IniParser.parse(text)
            applyConfig()
            refreshDocs()
            refreshStatus()
        }
    }

    fun deleteProfile() {
        val name = config.activeProfile
        if (_profileNames.value.size <= 1) return
        viewModelScope.launch(Dispatchers.IO) {
            val iniFile = File(configDir, "writhdeck.ini")
            var text = if (iniFile.exists()) iniFile.readText() else IniParser.write(config)
            text = IniParser.removeProfileSection(text, name)
            val switchTo = IniParser.parse(text).profileNames.firstOrNull() ?: "default"
            text = IniParser.patchKeys(text, "profile" to switchTo)
            iniFile.writeText(text)
            config = IniParser.parse(text)
            applyConfig()
            refreshDocs()
            refreshStatus()
        }
    }

    fun updateThemeColors(systemDark: Boolean) {
        _themeColors.value = config.themeColors(
            when (config.androidDarkMode) {
                "yes" -> true
                "no"  -> false
                else  -> systemDark
            }
        )
    }

    fun openFile(entry: DocEntry) {
        viewModelScope.launch {
            val text = withContext(Dispatchers.IO) { File(entry.path).readText() }
            _isScratchpad.value = false
            externalUri = null
            externalWritable = false
            _fileWritable.value = withContext(Dispatchers.IO) { File(entry.path).canWrite() }
            _content.value = text
            // Restore cursor — set before currentFile so remember(path, wsActive) sees it
            val cursor = appState.cursors[statKey(entry.path)]
            _initialCursorOffset.value = if (cursor != null)
                linecolToOffset(text, cursor.first, cursor.second) else 0
            liveCursor = _initialCursorOffset.value
            _currentFile.value = entry
            _dirty.value = false
            val wc = countWords(text)
            _wordCount.value = wc
            appState = StateStore.pushRecent(appState, entry.path)
            appState = StateStore.updateDaily(appState, statKey(entry.path), wc, today())
            withContext(Dispatchers.IO) { StateStore.save(stateFile, appState) }
            refreshRecents()
            refreshStatus()
            scheduleRebuildToc()
        }
    }

    fun openIniFile() {
        viewModelScope.launch {
            _isScratchpad.value = false
            val iniFile = File(configDir, "writhdeck.ini")
            configDir.mkdirs()
            val text = withContext(Dispatchers.IO) {
                if (!iniFile.exists()) {
                    val written = IniParser.write(config)
                    iniFile.writeText(written)
                    written
                } else {
                    iniFile.readText()
                }
            }
            externalUri = null
            externalWritable = false
            _fileWritable.value = withContext(Dispatchers.IO) { iniFile.canWrite() }
            _content.value = text
            _initialCursorOffset.value = 0
            _currentFile.value = DocEntry("writhdeck.ini", iniFile.absolutePath)
            _dirty.value = false
            _wordCount.value = countWords(text)
            refreshStatus()
        }
    }

    fun openScratchpad() {
        externalUri = null
        externalWritable = false
        _isScratchpad.value = true
        _fileWritable.value = false
        _content.value = ""
        _initialCursorOffset.value = 0
        liveCursor = 0
        _currentFile.value = DocEntry("scratchpad", "")
        _dirty.value = false
        _wordCount.value = 0
        _toc.value = emptyList()
        refreshStatus()
    }

    private fun refreshRecents() {
        _recentDocs.value = appState.recent
            .mapNotNull { path ->
                val f = File(path)
                if (f.exists() && f.canRead()) DocEntry(f.name, f.absolutePath) else null
            }
            .take(10)
    }

    fun updateContent(text: String) {
        if (text == _content.value) return
        _content.value = text
        _dirty.value = true
        refreshStatus()
        scheduleRebuildToc()
        wordCountJob?.cancel()
        wordCountJob = viewModelScope.launch {
            delay(1000)
            val wc = withContext(Dispatchers.Default) { countWords(text) }
            if (_content.value == text) {
                _wordCount.value = wc
                val path = _currentFile.value?.path
                if (path != null) appState = StateStore.updateDaily(appState, statKey(path), wc, today())
                refreshStatus()
            }
        }
    }

    fun createFile(name: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val dir = _browserDir.value?.let { File(it) } ?: docsDir
            dir.mkdirs()
            val safeName = if (File(name).extension.isNotEmpty()) name else "$name.txt"
            File(dir, safeName).createNewFile()
            refreshDocs()
        }
    }

    fun renameFile(entry: DocEntry, newName: String) {
        viewModelScope.launch {
            val ext = File(entry.path).extension
            val safeName = if (File(newName).extension.isNotEmpty()) newName
                           else if (ext.isNotEmpty()) "$newName.$ext" else "$newName.txt"
            val parent = File(entry.path).parentFile ?: docsDir
            val dst = File(parent, safeName)
            val src = File(entry.path)
            val renamed = withContext(Dispatchers.IO) { !dst.exists() && src.renameTo(dst) }
            if (!renamed) { _snackbarMessage.value = "Could not rename"; return@launch }
            appState = StateStore.renamePath(appState, entry.path, dst.absolutePath)
            appState = StateStore.renameStatKey(appState, statKey(entry.path), statKey(dst.absolutePath))
            withContext(Dispatchers.IO) { StateStore.save(stateFile, appState) }
            if (_currentFile.value?.path == entry.path) {
                _currentFile.value = DocEntry(dst.name, dst.absolutePath)
            }
            refreshDocs()
            refreshFavorites()
            refreshRecents()
        }
    }

    fun deleteFile(entry: DocEntry) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { File(entry.path).delete() }
            appState = StateStore.removePath(appState, entry.path)
            appState = StateStore.removeStatKey(appState, statKey(entry.path))
            withContext(Dispatchers.IO) { StateStore.save(stateFile, appState) }
            if (_currentFile.value?.path == entry.path) {
                _currentFile.value = null
                _content.value = ""
                _dirty.value = false
            }
            refreshDocs()
            refreshFavorites()
            refreshRecents()
        }
    }

    fun backupFile(entry: DocEntry) {
        viewModelScope.launch {
            try {
                val dstName = withContext(Dispatchers.IO) {
                    val src = File(entry.path)
                    val backupsDir = File(docsDir, "backups").also { it.mkdirs() }
                    val ts = SimpleDateFormat("yyyy-MM-dd'T'HH'h'mm'm'ss", Locale.US).format(Date())
                    val ext = src.extension.let { if (it.isEmpty()) "" else ".$it" }
                    val dst = File(backupsDir, "${src.nameWithoutExtension}_$ts$ext")
                    src.copyTo(dst)
                    dst.name
                }
                _snackbarMessage.value = "Backed up: $dstName"
            } catch (_: Exception) {
                _snackbarMessage.value = "Backup failed"
            }
        }
    }

    fun toggleFavorite(entry: DocEntry) {
        appState = StateStore.toggleFavorite(appState, entry.path)
        viewModelScope.launch(Dispatchers.IO) { StateStore.save(stateFile, appState) }
        refreshFavorites()
    }

    fun clearExternalFile() {
        externalUri = null
        externalWritable = false
    }

    fun openExternalContent(uri: Uri, contentResolver: ContentResolver, canWrite: Boolean) {
        viewModelScope.launch {
            _isScratchpad.value = false
            val text = withContext(Dispatchers.IO) {
                contentResolver.openInputStream(uri)?.use { it.bufferedReader().readText() } ?: ""
            }
            val resolvedPath = withContext(Dispatchers.IO) { resolveContentUri(uri, contentResolver) }
            val name = uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':') ?: "untitled.txt"
            val pathWritable = resolvedPath != null && withContext(Dispatchers.IO) { File(resolvedPath).canWrite() }
            if (pathWritable) {
                externalUri = null
                externalWritable = false
                _fileWritable.value = true
                _currentFile.value = DocEntry(name, resolvedPath!!)
                appState = StateStore.pushRecent(appState, resolvedPath)
                withContext(Dispatchers.IO) { StateStore.save(stateFile, appState) }
                refreshRecents()
            } else {
                externalUri = uri
                externalWritable = canWrite
                _fileWritable.value = canWrite
                _currentFile.value = DocEntry(name, uri.toString())
            }
            _content.value = text
            // Restore cursor when the content:// URI resolved to a real local path (same
            // mechanism/key as openFile()) — previously always reset to 0 here, so reopening
            // the same document through "Open with"/a file manager (rather than the in-app
            // browser) never remembered its position even though it's tracked in `recent`.
            val cursor = if (pathWritable) appState.cursors[statKey(resolvedPath!!)] else null
            _initialCursorOffset.value = if (cursor != null) linecolToOffset(text, cursor.first, cursor.second) else 0
            liveCursor = _initialCursorOffset.value
            _dirty.value = false
            _wordCount.value = countWords(text)
            _pendingExternalOpen.value = true
        }
    }

    private fun resolveContentUri(uri: Uri, cr: ContentResolver): String? {
        if (uri.scheme == "file") return uri.path
        if (uri.authority == "com.android.externalstorage.documents") {
            return try {
                val docId = DocumentsContract.getDocumentId(uri)
                val colon = docId.indexOf(':')
                if (colon < 0) return null
                val storageType = docId.substring(0, colon)
                val path = docId.substring(colon + 1)
                if (storageType.equals("primary", ignoreCase = true))
                    "${Environment.getExternalStorageDirectory().absolutePath}/$path"
                else "/storage/$storageType/$path"
            } catch (_: Exception) { null }
        }
        try {
            val decoded = Uri.decode(uri.toString())
            val fileIdx = decoded.indexOf("file:///")
            if (fileIdx >= 0) {
                val path = decoded.substring(fileIdx + 7)
                val f = File(path)
                if (f.exists()) return f.absolutePath
            }
        } catch (_: Exception) {}
        return try {
            cr.query(uri, arrayOf("_data"), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (_: Exception) { null }
    }

    fun saveFile() {
        if (_isScratchpad.value) return
        val entry = _currentFile.value ?: return
        val uri = externalUri
        if (uri != null && externalWritable) {
            val cr = getApplication<Application>().contentResolver
            viewModelScope.launch {
                withContext(Dispatchers.IO) {
                    cr.openOutputStream(uri, "wt")?.use {
                        it.writer().use { w -> w.write(_content.value) }
                    }
                }
                _dirty.value = false
            }
        } else if (uri != null) {
            _showReadOnlySaveAs.value = true
        } else {
            viewModelScope.launch {
                val ok = withContext(Dispatchers.IO) {
                    runCatching { File(entry.path).writeText(_content.value) }.isSuccess
                }
                if (ok) {
                    _dirty.value = false
                    appState = StateStore.updateDaily(appState, statKey(entry.path), _wordCount.value, today())
                    withContext(Dispatchers.IO) { StateStore.save(stateFile, appState) }
                    if (entry.name == "writhdeck.ini") reloadConfig()
                } else {
                    _fileWritable.value = false
                    _showReadOnlySaveAs.value = true
                }
                refreshStatus()
            }
        }
    }

    fun saveAsUri(uri: Uri, cr: ContentResolver) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                cr.openOutputStream(uri, "wt")?.use { it.writer().use { w -> w.write(_content.value) } }
            }
            val name = uri.lastPathSegment
                ?.substringAfterLast('/')
                ?.substringAfterLast(':')
                ?: "untitled.txt"
            _isScratchpad.value = false
            externalUri = uri
            externalWritable = true
            _fileWritable.value = true
            _currentFile.value = DocEntry(name, uri.toString())
            _dirty.value = false
        }
    }

    private suspend fun reloadConfig() {
        val iniFile = File(configDir, "writhdeck.ini")
        val text = withContext(Dispatchers.IO) {
            if (iniFile.exists()) iniFile.readText() else return@withContext null
        } ?: return
        config = IniParser.parse(text)
        applyConfig()
        refreshStatus()
    }

    // --- Cursor ---

    // AppConfig.cursorKeyMode: "path" (default) keys a saved cursor position/daily word-count
    // entry by the note's absolute file path, exactly as before — a moved/renamed note loses
    // both. "name" keys by the bare filename only, so a note keeps its cursor position AND
    // its word-count history across a move/rename as long as the filename itself doesn't
    // change; the trade-off (explicitly requested, Settings > Misc) is that two different
    // notes sharing a filename in different folders then share one saved position/history.
    private fun statKey(path: String): String =
        if (config.cursorKeyMode == "name") File(path).name else path

    fun saveCursor(offset: Int) {
        val path = _currentFile.value?.path ?: return
        val text = _content.value
        val (cy, cx) = textOffsetToLinecol(text, offset)
        appState = StateStore.saveCursor(appState, statKey(path), cy, cx)
        viewModelScope.launch(Dispatchers.IO) { StateStore.save(stateFile, appState) }
    }

    private fun textOffsetToLinecol(text: String, offset: Int): Pair<Int, Int> {
        val safe = offset.coerceIn(0, text.length)
        val before = text.substring(0, safe)
        val lines = before.split('\n')
        return lines.size to lines.last().length
    }

    private fun linecolToOffset(text: String, cy: Int, cx: Int): Int {
        if (text.isEmpty()) return 0
        val lines = text.split('\n')
        val lineIdx = (cy - 1).coerceIn(0, lines.size - 1)
        val lineStart = lines.take(lineIdx).sumOf { it.length + 1 }
        return lineStart + cx.coerceIn(0, lines[lineIdx].length)
    }

    // --- Workspace ---

    fun toggleWorkspace(cursorOffset: Int) {
        _wsDualMode.value = true
        val current = WsSnapshot(
            file = _currentFile.value, content = _content.value,
            dirty = _dirty.value, wordCount = _wordCount.value,
            writable = _fileWritable.value, extUri = externalUri,
            extWritable = externalWritable, cursorOffset = cursorOffset,
            scratchpad = _isScratchpad.value
        )
        val next: WsSnapshot
        if (_wsActive.value == 1) {
            ws1Snap = current
            next = ws2Snap
            _wsActive.value = 2
        } else {
            ws2Snap = current
            next = ws1Snap
            _wsActive.value = 1
        }
        // Set initialCursorOffset before currentFile so remember(path, wsActive) picks it up.
        _initialCursorOffset.value = next.cursorOffset
        liveCursor = next.cursorOffset
        _content.value = next.content
        _currentFile.value = next.file
        _dirty.value = next.dirty
        _wordCount.value = next.wordCount
        _fileWritable.value = next.writable
        _isScratchpad.value = next.scratchpad
        externalUri = next.extUri
        externalWritable = next.extWritable
        refreshStatus()
    }

    // --- Schemes ---

    fun setActiveScheme(name: String) {
        config = config.copy(scheme = name)
        applyConfig()
        viewModelScope.launch(Dispatchers.IO) {
            val iniFile = File(configDir, "writhdeck.ini")
            if (iniFile.exists()) {
                iniFile.writeText(IniParser.patchProfileKey(iniFile.readText(), config.activeProfile, "scheme", name))
            }
        }
    }

    fun saveCustomScheme(name: String, colors: SchemeColors) {
        val updated = config.customSchemes.toMutableMap().also { it[name] = colors }
        config = config.copy(customSchemes = updated)
        applyConfig()
        viewModelScope.launch(Dispatchers.IO) {
            val iniFile = File(configDir, "writhdeck.ini")
            val text = if (iniFile.exists()) iniFile.readText() else IniParser.write(config)
            iniFile.writeText(IniParser.writeCustomScheme(text, name, colors))
        }
    }

    fun deleteCustomScheme(name: String) {
        val wasActive = config.scheme == name
        val updated = config.customSchemes.toMutableMap().also { it.remove(name) }
        val newScheme = if (wasActive) "default" else config.scheme
        config = config.copy(customSchemes = updated, scheme = newScheme)
        applyConfig()
        viewModelScope.launch(Dispatchers.IO) {
            val iniFile = File(configDir, "writhdeck.ini")
            if (iniFile.exists()) {
                var text = IniParser.removeSchemeSection(iniFile.readText(), name)
                if (wasActive) {
                    text = IniParser.patchProfileKey(text, config.activeProfile, "scheme", "default")
                }
                iniFile.writeText(text)
            }
        }
    }

    // --- Timer ---

    fun timerStart() {
        timerJob?.cancel()
        _timerRemaining.value = if (_timerType.value == "stopwatch") 0 else config.timerDurationSecs()
        _timerActive.value = true
        _timerLastTick.value = System.currentTimeMillis()
        startTick()
        refreshStatus()
    }

    fun timerPause() {
        timerJob?.cancel(); timerJob = null
        _timerActive.value = false
        refreshStatus()
    }

    fun timerResume() {
        if (_timerLastTick.value == 0L) { timerStart(); return }
        _timerActive.value = true
        _timerLastTick.value = System.currentTimeMillis()
        startTick()
        refreshStatus()
    }

    fun timerReset() {
        timerJob?.cancel(); timerJob = null
        _timerActive.value = false
        _timerLastTick.value = 0L
        _timerRemaining.value = if (_timerType.value == "stopwatch") 0 else config.timerDurationSecs()
        refreshStatus()
    }

    fun dismissTimerAlert() { _timerAlertPending.value = false }

    private fun startTick() {
        timerJob = viewModelScope.launch {
            while (true) {
                delay(1000)
                if (_timerType.value == "stopwatch") {
                    _timerRemaining.value++
                } else {
                    val next = _timerRemaining.value - 1
                    if (next <= 0) {
                        _timerRemaining.value = 0
                        _timerActive.value = false
                        _timerLastTick.value = System.currentTimeMillis()
                        if (config.timerSound) playTimerSound()
                        if (config.timerAlert) _timerAlertPending.value = true
                        refreshStatus()
                        break
                    }
                    _timerRemaining.value = next
                }
                _timerLastTick.value = System.currentTimeMillis()
                refreshStatus()
            }
        }
    }

    private fun playTimerSound() {
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            RingtoneManager.getRingtone(getApplication(), uri)?.play()
        } catch (_: Exception) {}
    }

    // --- Settings ---

    fun getAllSchemeNames(): List<String> =
        (BUILTIN_SCHEMES.keys + config.customSchemes.keys.filter { it !in BUILTIN_SCHEMES }).toList()

    fun getSettingsData() = SettingsData(
        scheme           = config.scheme,
        fontSize         = config.fontSize,
        fontFamily       = config.fontFamily,
        fontBold         = config.fontBold,
        blockCursor      = config.blockCursor,
        cursorBlink      = config.cursorBlink,
        pageNavButtons   = config.pageNavButtons,
        marginWidth      = config.marginWidth,
        marginHeight     = config.marginHeight,
        wordGoal         = config.wordGoal,
        headingMarker    = config.headingMarker,
        markdownSupport = config.markdownSupport,
        commentMarker    = config.commentMarker,
        boldMarker       = config.boldMarker,
        italicMarker     = config.italicMarker,
        underlineMarker  = config.underlineMarker,
        strikethroughMarker = config.strikethroughMarker,
        autosaveEnabled  = config.autosaveEnabled,
        autosaveInterval = config.autosaveInterval,
        timerType        = config.timerType,
        timerDuration    = config.timerDuration,
        timerSound       = config.timerSound,
        timerAlert       = config.timerAlert,
        chronoShow       = config.chronoShow,
        statusLeft       = config.statusLeft,
        statusCenter     = config.statusCenter,
        statusRight      = config.statusRight,
        hemingwayMode    = config.hemingwayMode,
        lineSpacing      = config.lineSpacing,
        browserFilter    = config.browserFilter,
        browserShowAll   = config.browserShowAll,
        browserSubdirs   = config.browserSubdirs,
        docsCustomDir    = config.docsCustomDir,
        spellCheckEnabled = config.spellCheckEnabled,
        spellCheckLanguage = config.spellCheckLanguage,
        androidDarkMode   = config.androidDarkMode,
        appLanguage       = config.appLanguage,
        headingSizes      = config.headingSizes,
        cursorKeyMode     = config.cursorKeyMode
    )

    fun applySettings(s: SettingsData) {
        val prevLanguage = config.appLanguage
        config = config.copy(
            scheme           = s.scheme,
            fontSize         = s.fontSize,
            fontFamily       = s.fontFamily,
            fontBold         = s.fontBold,
            blockCursor      = s.blockCursor,
            cursorBlink      = s.cursorBlink,
            pageNavButtons   = s.pageNavButtons,
            marginWidth      = s.marginWidth,
            marginHeight     = s.marginHeight,
            wordGoal         = s.wordGoal,
            headingMarker    = s.headingMarker,
            markdownSupport = s.markdownSupport,
            commentMarker    = s.commentMarker,
            boldMarker       = s.boldMarker,
            italicMarker     = s.italicMarker,
            underlineMarker  = s.underlineMarker,
            strikethroughMarker = s.strikethroughMarker,
            autosaveEnabled  = s.autosaveEnabled,
            autosaveInterval = s.autosaveInterval,
            timerType        = s.timerType,
            timerDuration    = s.timerDuration,
            timerSound       = s.timerSound,
            timerAlert       = s.timerAlert,
            chronoShow       = s.chronoShow,
            statusLeft       = s.statusLeft,
            statusCenter     = s.statusCenter,
            statusRight      = s.statusRight,
            hemingwayMode    = s.hemingwayMode,
            lineSpacing      = s.lineSpacing,
            browserFilter    = s.browserFilter,
            browserShowAll   = s.browserShowAll,
            browserSubdirs   = s.browserSubdirs,
            docsCustomDir    = s.docsCustomDir,
            spellCheckEnabled  = s.spellCheckEnabled,
            spellCheckLanguage = s.spellCheckLanguage,
            androidDarkMode    = s.androidDarkMode,
            appLanguage        = s.appLanguage,
            headingSizes       = s.headingSizes,
            cursorKeyMode      = s.cursorKeyMode
        )
        applyConfig()
        if (prevLanguage != s.appLanguage) _languageChanged.tryEmit(Unit)
        _browserDir.value = null   // docs folder / subdir setting may have changed
        refreshDocs()
        val activeProfile = config.activeProfile
        viewModelScope.launch(Dispatchers.IO) {
            val iniFile = File(configDir, "writhdeck.ini")
            fun b(v: Boolean) = if (v) "yes" else "no"
            var text = if (iniFile.exists()) iniFile.readText() else IniParser.write(config)
            text = IniParser.patchKeys(text,
                "comment_marker"    to s.commentMarker,
                "bold_marker"       to s.boldMarker,
                "italic_marker"     to s.italicMarker,
                "underline_marker"  to s.underlineMarker,
                "strikethrough_marker" to s.strikethroughMarker,
                "autosave_enabled"  to b(s.autosaveEnabled),
                "autosave_interval" to s.autosaveInterval.toString(),
                "timer_type"        to s.timerType,
                "timer_duration"    to s.timerDuration.toString(),
                "timer_sound"       to b(s.timerSound),
                "timer_alert"       to b(s.timerAlert),
                "chrono_show"       to b(s.chronoShow),
                "hemingway_mode"    to b(s.hemingwayMode),
                "browser_filter"    to s.browserFilter,
                "browser_show_all"  to b(s.browserShowAll),
                "browser_subdirs"   to b(s.browserSubdirs),
                "docs_dir"          to s.docsCustomDir,
                "spell_check"       to b(s.spellCheckEnabled),
                "spell_check_language" to s.spellCheckLanguage,
                "app_language"      to s.appLanguage,
                "cursor_blink"      to b(s.cursorBlink),
                "page_nav_buttons"  to b(s.pageNavButtons),
                "heading_sizes"     to b(s.headingSizes),
                "cursor_key_mode"   to s.cursorKeyMode
            )
            // Profile-scoped keys (defined per `[profiles] -> [<name>]` sub-section, see
            // IniParser.write()'s default/novel template) — patched only within the
            // currently active profile's section, unlike the global keys above.
            // patchKeys() doesn't track sections, so using it here would overwrite
            // every profile's value with the same one.
            text = IniParser.patchProfileKey(text, activeProfile, "scheme", s.scheme)
            text = IniParser.patchProfileKey(text, activeProfile, "heading_marker", s.headingMarker)
            text = IniParser.patchProfileKey(text, activeProfile, "markdown_headings", b(s.markdownSupport))
            text = IniParser.patchProfileKey(text, activeProfile, "markdown_support", b(s.markdownSupport))
            text = IniParser.patchProfileKey(text, activeProfile, "margin_width", s.marginWidth.toString())
            text = IniParser.patchProfileKey(text, activeProfile, "margin_height", s.marginHeight.toString())
            text = IniParser.patchProfileKey(text, activeProfile, "word_goal", s.wordGoal.toString())
            text = IniParser.patchProfileKey(text, activeProfile, "font_size", s.fontSize.toString())
            text = IniParser.patchProfileKey(text, activeProfile, "font_family", s.fontFamily)
            text = IniParser.patchProfileKey(text, activeProfile, "font_bold", b(s.fontBold))
            text = IniParser.patchProfileKey(text, activeProfile, "line_spacing", IniParser.lineSpacingToIni(s.lineSpacing).toString())
            text = IniParser.patchProfileKey(text, activeProfile, "block_cursor", b(s.blockCursor))
            text = IniParser.patchProfileKey(text, activeProfile, "android_dark_mode", s.androidDarkMode)
            text = IniParser.patchProfileKey(text, activeProfile, "status_left", s.statusLeft)
            text = IniParser.patchProfileKey(text, activeProfile, "status_center", s.statusCenter)
            text = IniParser.patchProfileKey(text, activeProfile, "status_right", s.statusRight)
            // Ensure all built-in scheme sections are present (add missing ones)
            for ((name, colors) in BUILTIN_SCHEMES) {
                if (!IniParser.hasSchemeSection(text, name)) {
                    text = IniParser.writeCustomScheme(text, name, colors)
                }
            }
            iniFile.writeText(text)
        }
    }

    // --- Stats ---

    suspend fun getDailyStats(): List<StatEntry> {
        val entry = _currentFile.value ?: return emptyList()
        appState = StateStore.updateDaily(appState, statKey(entry.path), _wordCount.value, today())
        withContext(Dispatchers.IO) { StateStore.save(stateFile, appState) }
        return (appState.daily[statKey(entry.path)] ?: return emptyList())
            .entries.sortedByDescending { it.key }
            .map { (date, cnt) -> StatEntry(date, cnt) }
    }

    suspend fun getWordOccurrences(): List<Pair<String, Int>> =
        withContext(Dispatchers.Default) { countWordOccurrences(_content.value) }

    // Word occurrences scoped to each TOC chapter (same char-offset slicing as
    // computeSectionAnalysis in EditorScreen.kt), one word-frequency list per
    // chapter. New in this port - no sort/search UI here, kept simple like the
    // Tcl/web equivalent (chapter-occurrences-dialog / showChapterOcc).
    suspend fun getChapterOccurrences(): List<ChapterOccurrence> =
        withContext(Dispatchers.Default) {
            val toc = _toc.value
            val content = _content.value
            if (toc.isEmpty()) return@withContext emptyList()
            toc.mapIndexed { i, entry ->
                val start = entry.charOffset.coerceIn(0, content.length)
                val end = (if (i + 1 < toc.size) toc[i + 1].charOffset else content.length)
                    .coerceIn(0, content.length)
                ChapterOccurrence(entry.title, entry.level, entry.charOffset,
                    countWordOccurrences(content.substring(start, end)))
            }
        }

    private fun countWordOccurrences(text: String): List<Pair<String, Int>> {
        val counts = mutableMapOf<String, Int>()
        for (m in Regex("[\\p{L}]+").findAll(text)) {
            val word = m.value.lowercase()
            if (word.length >= 3) counts[word] = (counts[word] ?: 0) + 1
        }
        return counts.entries.sortedByDescending { it.value }.map { it.key to it.value }
    }

    // Same word repeated within REPETITION_SCOPE words of each other - mirrors
    // find-repetitions (Tcl) / findRepetitions (web), level-1 tier only (no
    // optional hidden-substring tier, matching the web port which doesn't
    // expose it via settings either).
    suspend fun getRepetitions(): List<RepetitionEntry> =
        withContext(Dispatchers.Default) {
            data class Occurrence(val word: String, val line: Int, val offset: Int)
            val words = mutableListOf<Occurrence>()
            var lineStart = 0
            var lineNo = 1
            for (line in _content.value.lineSequence()) {
                for (m in Regex("[\\p{L}\\p{N}_]+").findAll(line)) {
                    words.add(Occurrence(m.value.lowercase(), lineNo, lineStart + m.range.first))
                }
                lineStart += line.length + 1
                lineNo++
            }
            val reps = mutableListOf<RepetitionEntry>()
            for (i in words.indices) {
                val wi = words[i]
                if (wi.word.length < 3 || wi.word in REPETITION_STOPWORDS) continue
                val start = (i - REPETITION_SCOPE).coerceAtLeast(0)
                for (j in start until i) {
                    val wj = words[j]
                    if (wj.word == wi.word) {
                        reps.add(RepetitionEntry(wi.word, wj.line, wj.offset, wi.line, wi.offset, i - j))
                        break
                    }
                }
            }
            reps
        }

    // --- Helpers ---

    private var cursorStatsCc = 0
    private var cursorStatsWc = 0
    private var cursorStatsAt = 0L          // SystemClock.elapsedRealtime() of the last scan
    private var cursorStatsCostMs = 0L
    private var cursorStatsDocKey = ""
    private var cursorStatsJob: Job? = null

    private fun refreshStatus() {
        // cursor_percent/chars/words need a scan of the document up to the cursor - on a large
        // document (see the keyboard-perf notes elsewhere in this file) that's not something to
        // redo on every refresh unconditionally, so it's only computed at all when at least one
        // zone actually uses one of these tokens, and only once here rather than once per zone.
        //
        // Even so, recomputing on every keystroke/caret move is too much on a slow device with a
        // long document, and a percentage doesn't need to be real time: the scan runs at most once
        // per `cursor_stats_interval` seconds (stretched to 10x the measured scan cost, so a slow
        // device self-limits to ~10% CPU), the values in between are the cached ones, and one
        // delayed refresh makes sure a stale value never stays on screen once the caret stops.
        // A different document is recomputed immediately (never show another note's position).
        val needsCursorStats = listOf(config.statusLeft, config.statusCenter, config.statusRight)
            .any { it.contains("cursor_percent") || it.contains("cursor_chars") || it.contains("cursor_words") }
        if (needsCursorStats) {
            val now = SystemClock.elapsedRealtime()
            val docKey = "${_currentFile.value?.path}:${_wsActive.value}"
            val wait = maxOf(config.cursorStatsInterval * 1000L, cursorStatsCostMs * 10)
            val age = now - cursorStatsAt
            if (docKey != cursorStatsDocKey || cursorStatsAt == 0L || age >= wait) {
                val text = _content.value
                val end = liveCursor.coerceIn(0, text.length)
                cursorStatsCc = end
                cursorStatsWc = countWords(text, end)
                cursorStatsDocKey = docKey
                cursorStatsAt = now
                cursorStatsCostMs = SystemClock.elapsedRealtime() - now
            } else if (cursorStatsJob?.isActive != true) {
                cursorStatsJob = viewModelScope.launch {
                    delay(wait - age)
                    cursorStatsJob = null
                    refreshStatus()
                }
            }
        }
        val cursorCc = if (needsCursorStats) cursorStatsCc else 0
        val cursorWc = if (needsCursorStats) cursorStatsWc else 0
        _statusBar.value = StatusBar(
            buildStatusSegment(config.statusLeft, cursorCc, cursorWc),
            buildStatusSegment(config.statusCenter, cursorCc, cursorWc),
            buildStatusSegment(config.statusRight, cursorCc, cursorWc)
        )
    }

    // Tokens: ws filename dirty words goal timer clock readtime pages chars
    // cursor_percent cursor_chars cursor_words — unknown tokens are literal text.
    // cursor_percent/chars/words mirror the desktop/TUI builds' ctrl+h "Cursor position" stat:
    // words-before-cursor/total-words as a rounded percentage (0% on an empty document or at the
    // very start, 100% at the very end), and the raw char/word counts from the start up to the
    // cursor (cursorCc/cursorWc, precomputed once in refreshStatus - see the comment there).
    private fun buildStatusSegment(tokens: String, cursorCc: Int, cursorWc: Int): String =
        tokens.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString("") { tok ->
            when (tok) {
                "ws"       -> if (_wsDualMode.value) "[${_wsActive.value}] " else ""
                "filename" -> {
                    val name = _currentFile.value?.name ?: ""
                    if (!_fileWritable.value && !_isScratchpad.value && name.isNotEmpty())
                        "$name [${getApplication<Application>().getString(R.string.editor_status_readonly)}]"
                    else name
                }
                "dirty"    -> if (_dirty.value) " *" else ""
                "words"    -> "${_wordCount.value} w"
                "chars"    -> "${_content.value.length} c"
                "goal"     -> { val wc = _wordCount.value; val g = config.wordGoal
                                if (g > 0) "$wc/$g" else "$wc w" }
                "timer"    -> if (_timerLastTick.value != 0L || _timerActive.value) buildTimerDisplay() else ""
                "clock"    -> SimpleDateFormat("HH:mm", Locale.US).format(Date())
                "readtime" -> {
                    val mins = (_wordCount.value / 200).coerceAtLeast(if (_wordCount.value > 0) 1 else 0)
                    if (mins == 0) "" else if (mins >= 60) "${mins/60}h${(mins%60).toString().padStart(2,'0')}'" else "$mins'"
                }
                "pages"    -> {
                    val p = _wordCount.value / 250
                    if (p > 0) "${p}p" else ""
                }
                "cursor_percent" -> {
                    val pct = if (_wordCount.value > 0) Math.round(cursorWc * 100.0 / _wordCount.value) else 0L
                    "$pct%"
                }
                "cursor_chars" -> "$cursorCc c"
                "cursor_words" -> "$cursorWc w"
                else       -> tok
            }
        }

    private fun buildTimerDisplay(): String {
        val secs = _timerRemaining.value
        val m = secs / 60
        val s = secs % 60
        val display = "$m'${s.toString().padStart(2, '0')}\""
        return if (_timerActive.value) "[$display]" else " $display"
    }

    private fun countWords(text: String, end: Int = text.length): Int {
        var count = 0; var inWord = false
        for (i in 0 until end) {
            if (!text[i].isWhitespace()) { if (!inWord) count++; inWord = true } else inWord = false
        }
        return count
    }

    private fun today(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    private fun isSystemDarkMode(): Boolean {
        val flags = getApplication<Application>().resources.configuration.uiMode and
                    Configuration.UI_MODE_NIGHT_MASK
        return flags == Configuration.UI_MODE_NIGHT_YES
    }

    override fun onCleared() {
        timerJob?.cancel()
        autosaveJob?.cancel()
        wordCountJob?.cancel()
        clockJob?.cancel()
        tocJob?.cancel()
    }

    private fun checkStoragePermission(): Boolean {
        val app = getApplication<Application>()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(
                app, Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }
    }
}
