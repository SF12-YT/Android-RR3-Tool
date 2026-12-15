package com.sf12.rr3tool
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.database.Cursor
import android.graphics.Color
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.text.InputType
import android.text.Editable
import android.text.TextWatcher
import android.util.AtomicFile
import android.util.Base64
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewConfiguration
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.Spinner
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.ProgressBar
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.FileOutputStream
import java.io.BufferedReader
import java.io.Closeable
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
class MainActivity : Activity() {
    private data class CareerTextPage(val label: String, val text: String)
    private data class SaveStagedEdit(val originalValue: String?, val proposedValue: String)
    private data class CareerTextSearchHit(
        val pageIndex: Int,
        val start: Int,
        val end: Int,
        val lineNumber: Long
    )
    private data class NewCarDraft(val donor: GameDataFile, val donorFolder: String, val folder: String, val make: String, val makeKey: String, val model: String, var exteriorModel: File? = null, var interiorModel: File? = null)
    private data class DetachedToolView(
        val view: View,
        val parent: ViewGroup,
        val index: Int,
        val layoutParams: ViewGroup.LayoutParams?
    )
    private data class Rr3IndexedCar(
        val id: Int,
        val dataFolder: String,
        val modelFolder: String,
        val displayName: String,
        val brand: String,
        val liveryEntry: GameDataFile
    )
    private data class LiveryCarChoice(
        val entry: GameDataFile,
        val carFolder: String,
        val displayName: String,
        val brand: String
    )
    private class GameDataTreeNode(
        val name: String,
        val relativePath: String,
        val file: GameDataFile? = null
    ) {
        val children = linkedMapOf<String, GameDataTreeNode>()
    }
    private data class PendingLiverySwatchEdit(
        val liveryEntry: GameDataFile,
        val carFolder: String,
        val liveryIndex: Int,
        val swatchPath: String
    )
    private data class PreparedBinaryDataEditorFile(
        val formatName: String,
        val original: ByteArray,
        val editableText: String,
        val reencodeNct: Boolean
    )
    private data class PaintLabelField(
        val key: String,
        val label: String,
        val value: String
    )
    private data class EditableRr3Hardpoint(
        val name: String,
        var x: Float,
        var y: Float,
        var z: Float,
        val hinge: Boolean,
        var basis: FloatArray
    )
    /**
     * Reads the editable career text file in small record groups. The original
     * text remains on disk; only sections requested by the scroll view are
     * turned into EditTexts. Any sections the user never scrolls to are copied
     * straight from the source file when building the output.
     */
    private class CareerTextPager(private val sourceFile: File, private val pageSize: Int = 70) : Closeable {
        private val reader: BufferedReader = sourceFile.bufferedReader(Charsets.UTF_8)
        private val header = StringBuilder()
        private var pendingLine: String? = null
        private var reachedEof = false
        private val counts = mutableMapOf<String, Int>()
        private var loadedRowCount = 0
        init {
            while (true) {
                val line = reader.readLine()
                if (line == null) {
                    reachedEof = true
                    break
                }
                if (line.isBlank() || line.startsWith("#")) {
                    header.append(line).append('\n')
                } else {
                    pendingLine = line
                    break
                }
            }
        }
        @Synchronized
        fun readNextPage(): CareerTextPage? {
            val first = takeNextRecord() ?: return null
            val type = first.substringBefore('\t')
            val rows = ArrayList<String>(pageSize)
            rows.add(first)
            while (rows.size < pageSize) {
                val next = takeNextRecord() ?: break
                if (next.substringBefore('\t') != type) {
                    pendingLine = next
                    break
                }
                rows.add(next)
            }
            loadedRowCount += rows.size
            val priorCount = counts[type] ?: 0
            counts[type] = priorCount + rows.size
            val firstIndex = if (type == "EVENT") priorCount + 1
                else first.split('\t').getOrNull(1)?.toIntOrNull()?.plus(1) ?: priorCount + 1
            val lastIndex = if (type == "EVENT") priorCount + rows.size
                else rows.last().split('\t').getOrNull(1)?.toIntOrNull()?.plus(1)
                    ?: priorCount + rows.size
            val sectionName = when (type) {
                "SERIES" -> "SERIES"
                "TIER" -> "TIERS"
                "EVENT" -> "EVENTS"
                else -> type
            }
            return CareerTextPage(
                "$sectionName  ·  $firstIndex–$lastIndex",
                rows.joinToString("\n")
            )
        }
        @Synchronized
        fun findMatch(
            query: String,
            startPage: Int,
            startOffset: Int,
            forward: Boolean,
            pageOverrides: List<String>
        ): CareerTextSearchHit? {
            if (query.isEmpty()) return null
            var pageIndex = 0
            var recordNumber = 0L
            var pageFirstRecord = 1L
            var currentType = ""
            val rows = ArrayList<String>(pageSize)
            var preferredHit: CareerTextSearchHit? = null
            var wrappedHit: CareerTextSearchHit? = null

            fun findInPage(content: String, from: Int, backwards: Boolean): Int {
                return if (backwards) {
                    if (from < 0) -1 else content.lastIndexOf(query, from.coerceAtMost(content.length), ignoreCase = true)
                } else {
                    content.indexOf(query, from.coerceIn(0, content.length), ignoreCase = true)
                }
            }

            fun inspectPage() {
                if (rows.isEmpty()) return
                val content = pageOverrides.getOrNull(pageIndex) ?: rows.joinToString("\n")
                val from = if (pageIndex == startPage) startOffset else if (forward) 0 else content.length
                val position = findInPage(content, from, backwards = !forward)
                if (position >= 0) {
                    val hit = CareerTextSearchHit(
                        pageIndex,
                        position,
                        position + query.length,
                        pageFirstRecord + content.substring(0, position).count { it == '\n' }
                    )
                    if (forward) {
                        if (pageIndex >= startPage) {
                            if (preferredHit == null) preferredHit = hit
                        } else if (wrappedHit == null) {
                            wrappedHit = hit
                        }
                    } else {
                        if (pageIndex <= startPage) preferredHit = hit
                        else wrappedHit = hit
                    }
                }
                if (pageIndex == startPage && position < 0) {
                    val wrappedPosition = findInPage(
                        content, if (forward) 0 else content.length, backwards = !forward
                    )
                    if (wrappedPosition >= 0 && wrappedHit == null) {
                        wrappedHit = CareerTextSearchHit(
                            pageIndex,
                            wrappedPosition,
                            wrappedPosition + query.length,
                            pageFirstRecord + content.substring(0, wrappedPosition).count { it == '\n' }
                        )
                    }
                }
                pageIndex++
                rows.clear()
            }

            sourceFile.bufferedReader(Charsets.UTF_8).use { source ->
                while (true) {
                    val line = source.readLine() ?: break
                    if (line.isBlank() || line.startsWith("#")) continue
                    val type = line.substringBefore('\t')
                    if (rows.isNotEmpty() && (type != currentType || rows.size >= pageSize)) {
                        inspectPage()
                    }
                    if (rows.isEmpty()) {
                        currentType = type
                        pageFirstRecord = recordNumber + 1L
                    }
                    rows.add(line)
                    recordNumber++
                }
            }
            inspectPage()
            return preferredHit ?: wrappedHit
        }

        private fun takeNextRecord(): String? {
            pendingLine?.let {
                pendingLine = null
                return it
            }
            if (reachedEof) return null
            while (true) {
                val line = reader.readLine()
                if (line == null) {
                    reachedEof = true
                    return null
                }
                if (line.isNotBlank() && !line.startsWith("#")) return line
            }
        }
        @Synchronized
        fun writeMerged(pageTexts: List<String>, output: File) {
            output.bufferedWriter(Charsets.UTF_8).use { writer ->
                writer.write(header.toString())
                if (header.isNotEmpty() && !header.endsWith("\n")) writer.newLine()
                for (page in pageTexts) {
                    val content = page.trimEnd('\r', '\n')
                    if (content.isNotEmpty()) {
                        writer.write(content)
                        writer.newLine()
                    }
                }
                // Use a fresh reader for the untouched tail. Keeping the
                // scrolling reader intact means a failed validation can be
                // corrected and rebuilt without reopening the source file.
                sourceFile.bufferedReader(Charsets.UTF_8).use { sourceReader ->
                    var skippedRows = 0
                    while (true) {
                        val line = sourceReader.readLine() ?: break
                        if (line.isBlank() || line.startsWith("#")) continue
                        if (skippedRows < loadedRowCount) {
                            skippedRows++
                        } else {
                            writer.write(line)
                            writer.newLine()
                        }
                    }
                }
            }
        }
        override fun close() {
            try {
                reader.close()
            } catch (_: Exception) {
            }
        }
    }
    private val requestSaveFolder = 1102
    private val requestRr3TransformInput = 1103
    private val requestRr3TransformOutput = 1104
    private val requestEditableDataInput = 1105
    private val requestCarEditorInput = 1106
    private val requestCareerInspectorInput = 1107
    private val requestTrackInspectorInput = 1108
    private val requestManualLiveryInput = 1109
    private val requestLiverySwatchInput = 1110
    private val requestCamTweaksInput = 1111
    private val requestNewCarExteriorModel = 1112
    private val requestNewCarInteriorModel = 1113
    private val requestGameDataTree = 1114
    private lateinit var gameDataValue: TextView
    private lateinit var gameFilesStatus: TextView
    private lateinit var setupStatus: TextView
    private lateinit var setupScreen: LinearLayout
    private lateinit var setupIndexButton: TextView
    private lateinit var gameFilesSearch: EditText
    private var gameFilesSearchRunnable: Runnable? = null
    private var gameFilesDisplayLimit = 300
    private lateinit var gameFilesContainer: LinearLayout
    private lateinit var indexGameFilesButton: TextView
    private lateinit var locateRootGameDataButton: TextView
    private var indexedGameFiles: List<GameDataFile> = emptyList()
    private var rr3CarCatalogStatus: String = "The RR3 car catalogue has not been indexed yet."
    private val expandedGameDataFolders = mutableSetOf<String>()
    private lateinit var saveFolderValue: TextView
    private lateinit var rootSaveValue: TextView
    private lateinit var engineValue: TextView
    private lateinit var saveStatus: TextView
    private lateinit var dataStatus: TextView
    private lateinit var dataEditorStatus: TextView
    private lateinit var dataEditorWorkspace: LinearLayout
    private lateinit var rootScrollView: ScrollView
    private lateinit var editorScreen: LinearLayout
    private lateinit var editorScreenTitle: TextView
    private var closeDataEditorAction: (() -> Unit)? = null
    private var fullScreenToolViews: List<DetachedToolView> = emptyList()
    private var fullScreenToolContent: LinearLayout? = null
    private var shizukuStorageService: IRr3StorageService? = null
    private var shizukuBindPending = false
    private var shizukuBound = false
    private var shizukuAutoReconnectAttempted = false
    private var pendingShizukuAction: (() -> Unit)? = null
    private val shizukuPermissionRequestCode = 4812
    private val shizukuPermissionListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == shizukuPermissionRequestCode) {
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    bindShizukuStorageService()
                } else {
                    runOnUiThread {
                        setGameDataStatus("Shizuku permission was denied. Choose Root access or start Shizuku and retry.")
                    }
                    pendingShizukuAction = null
                }
            }
        }
    private val shizukuServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(this, Rr3StorageUserService::class.java)
        ).daemon(false).processNameSuffix("rr3storage").debuggable(false).version(1)
    }
    private val shizukuServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            shizukuBindPending = false
            shizukuStorageService = service?.let { IRr3StorageService.Stub.asInterface(it) }
            shizukuBound = shizukuStorageService != null
            val ready = pendingShizukuAction
            pendingShizukuAction = null
            if (shizukuStorageService != null) ready?.invoke()
            else runOnUiThread {
                setGameDataStatus("Shizuku connected, but the RR3 storage service could not be created.")
            }
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            shizukuStorageService = null
            shizukuBound = false
            shizukuBindPending = false
        }
    }
    private lateinit var carEditorStatus: TextView
    private lateinit var careerInspectorStatus: TextView
    private lateinit var trackInspectorStatus: TextView
    private var currentCareerEntry: GameDataFile? = null
    @Volatile private var currentCareerPlainFile: File? = null
    private var loadingCareerIndexPath: String? = null
    private var loadedCareerAutoLoadKey: String? = null
    private var careerTrackNames: List<String> = emptyList()
    private val careerTrackDetailsCache = java.util.concurrent.ConcurrentHashMap<String, JSONObject>()
    private val careerTrackFileDetailsCache = java.util.concurrent.ConcurrentHashMap<String, JSONObject>()
    private var careerAvailableEventTypes: List<Int> = emptyList()
    private var careerPackageWriteInProgress = false
    private var careerPackageRefreshPending = false
    private var afterCareerPackageRefresh: (() -> Unit)? = null
    private var careerPackageProgressDialog: AlertDialog? = null
    private var sharedLoadingProgressDialog: AlertDialog? = null
    private var sharedLoadingProgressLabel: TextView? = null
    private val sharedLoadingProgressTasks = linkedMapOf<Long, String>()
    private var sharedLoadingProgressNextToken = 0L
    private var eventsLoadingStatusView: TextView? = null
    private val eventsLoadingStatusTasks = linkedMapOf<Long, String>()
    private var eventsLoadingStatusNextToken = 0L
    private lateinit var camTweaksStatus: TextView
    private lateinit var camTweaksFieldsContainer: LinearLayout
    private lateinit var camTweaksSaveButton: TextView
    private var camTweaksDialog: AlertDialog? = null
    private var indexingDialog: AlertDialog? = null
    private var indexingStatusText: TextView? = null
    private var indexingProgressBar: ProgressBar? = null
    private var indexingProgressPercent: TextView? = null
    private var indexingProgressDetails: TextView? = null
    private var indexingElapsedText: TextView? = null
    private var indexingExpectedFiles = 0
    private var indexingStartedAtMs = 0L
    private val indexingUiHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var indexingElapsedTicker: Runnable? = null
    private var currentCamTweaksOriginal: ByteArray? = null
    private var currentCamTweaksWorking: ByteArray? = null
    private var currentCamTweaksDecoded: CamTweaksV5? = null
    private var selectedCamTweaksRecordOffset: Int? = null
    private var selectedCamTweaksTransformOffset: Int? = null
    private lateinit var camTweaksTransformStatus: TextView
    private var currentCamTweaksName: String = "camTweaks.dat"
    private var currentCamTweaksEntry: GameDataFile? = null
    private val camTweaksInputs = linkedMapOf<Int, EditText>()
    private lateinit var carFieldsContainer: LinearLayout
    private lateinit var carEditorIndexedCarsContainer: LinearLayout
    private lateinit var careerDetailsContainer: LinearLayout
    private lateinit var careerPathSelectorContainer: LinearLayout
    private lateinit var trackDetailsContainer: LinearLayout
    private lateinit var careerIndexedFilesContainer: LinearLayout
    private lateinit var trackIndexedFilesContainer: LinearLayout
    private val indexedTrackNameCache = mutableMapOf<String, String>()
    private val indexedTrackInfoCache = mutableMapOf<String, JSONObject>()
    private val trackNameLoadsInProgress = mutableSetOf<String>()
    private var trackMetadataCacheHydrated = false
    private val rr3LogLock = Any()
    private val rr3LogBuffer = StringBuilder()
    private var rr3LogRelativePath: String? = null
    private val rr3LogExecutor by lazy {
        Executors.newSingleThreadExecutor { task ->
            Thread(task, "rr3-diagnostics-writer").apply { isDaemon = true }
        }
    }
    private var selectedCareerDestinationIds: Pair<Int, Int>? = null
    private var selectedCareerDestinationLabel: String = ""
    private var selectedCareerCategoryName: String = ""
    private var selectedCareerSuperGroupIndex: Int = -1
    private var selectedCareerClassPath: String = "0"
    private var selectedCareerVariantPath: String = ""
    private var selectedCareerSeriesId: Int = -1
    private var selectedCareerTierId: Int = -1
    private lateinit var carEditorVehicleSearch: EditText
    private lateinit var trackIndexedSearch: EditText
    private lateinit var saveFieldsContainer: LinearLayout
    private lateinit var advancedFieldsContainer: LinearLayout
    private lateinit var advancedSearch: EditText
    private lateinit var loadSaveButton: TextView
    private var currentSavePayload: JSONObject? = null
    private var saveWriteInProgress = false
    private val pendingSaveEdits = linkedMapOf<String, SaveStagedEdit>()
    private lateinit var savePendingContainer: LinearLayout
    private var pendingTransformedData: ByteArray? = null
    private var pendingTransformedFile: File? = null
    private var pendingTransformedSize: Long = 0L
    private var pendingTransformedName: String = "rr3-data.bin"
    private var pendingOutputForDataEditor: Boolean = false
    private var pendingOutputForBrowser: Boolean = false
    private var pendingOutputForCarEditor: Boolean = false
    private var pendingNewCarDraft: NewCarDraft? = null
    private var selectTabAction: ((String) -> Unit)? = null
    private var homeRefreshAction: (() -> Unit)? = null
    private lateinit var homeDepotStatus: TextView
    private lateinit var homeRecentContainer: LinearLayout
    private lateinit var homeFavoritesContainer: LinearLayout
    private lateinit var homeQuickAccessContainer: LinearLayout
    private var currentCarOriginal: ByteArray? = null
    private var currentCarEntry: GameDataFile? = null
    private var currentCarName: String = "car.bin.nct"
    private var currentCarOriginalFields: Map<String, String> = emptyMap()
    private val carFieldInputs = linkedMapOf<String, EditText>()
    private val carUndoHistory = mutableListOf<Map<String, String>>()
    private val carRedoHistory = mutableListOf<Map<String, String>>()
    private var applyingCarHistory = false
    private lateinit var carUndoButton: TextView
    private lateinit var carRedoButton: TextView
    private lateinit var liveryStatus: TextView
    private lateinit var liveryCarListContainer: LinearLayout
    private lateinit var liverySlotsContainer: LinearLayout
    private lateinit var liveryManualStatus: TextView
    private lateinit var liveryManualSlotsContainer: LinearLayout
    private lateinit var liveryPaintStatus: TextView
    private lateinit var liveryPaintContainer: LinearLayout
    private lateinit var liveryDecodedContainer: LinearLayout
    private val expandedLiveryBrands = mutableSetOf<String>()
    private val expandedCarEditorBrands = mutableSetOf<String>()
    private var rr3IndexedCars: List<Rr3IndexedCar> = emptyList()
    private var activeWorkshopPages: Rr3WorkshopPages? = null
    private var rr3CarCatalogLoading = false
    private lateinit var settingsIndexStatus: TextView
    private lateinit var scanNewFilesButton: TextView
    private lateinit var quickReindexButton: TextView
    private lateinit var fullReindexButton: TextView
    private var quickReindexInProgress = false
    private var sofachromeRegular: Typeface? = null
    private var sofachromeItalic: Typeface? = null
    private var selectedLiveryEntry: GameDataFile? = null
    private var selectedLiveryCarFolder: String = ""
    private var selectedLiveryBytes: ByteArray? = null
    private var selectedLiveryOriginalBytes: ByteArray? = null
    private val stagedLiveryDepotUpdates = linkedMapOf<String, Pair<GameDataFile, ByteArray>>()
    private var stagedLiveryDepotIdentity: String? = null
    private val stagedLiveryOriginalHashes = mutableMapOf<String, String>()
    private var restoredLiveryStage = false
    private var liveryStageRestoreIncomplete = false
    private lateinit var liverySaveButton: TextView
    private lateinit var liveryDiscardButton: TextView
    private var selectedLiveryArray: org.json.JSONArray? = null
    private var selectedLiveryPayload: JSONObject? = null
    private var selectedLiverySourceName: String = ""
    private var selectedLiverySourceSize: Long = 0L
    private var pendingLiverySwatchEdit: PendingLiverySwatchEdit? = null
    private var liveryAddPreflightRunning = false
    private val preferences by lazy {
        getSharedPreferences("rr3_tool", MODE_PRIVATE)
    }
    private val keysFile: File
        get() = File(filesDir, "rr3_keys.txt")
    private val rr3IndexCacheFile: File
        get() = File(filesDir, "rr3_depot_index.json")
    private val stageDir: File
        get() = File(filesDir, "rr3_save_work")
    private val stagedSave: File
        get() = File(stageDir, "character.2.dat")
    private val stagedTempSave: File
        get() = File(stageDir, "TempSaveGame.dat")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Rr3BackgroundExecutor.setProgressObserver(::updateBackgroundTaskProgress)
        logRr3("app", "RR3 Tool session started")
        sofachromeRegular = runCatching { Typeface.createFromAsset(assets, "fonts/sofachrome_regular.otf") }.getOrNull()
        sofachromeItalic = runCatching { Typeface.createFromAsset(assets, "fonts/sofachrome_italic.otf") }.getOrNull()
        UiPalette.setLightTheme(preferences.getBoolean("light_theme", false))
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        window.statusBarColor = UiPalette.background
        window.navigationBarColor = UiPalette.background
        window.decorView.systemUiVisibility = if (UiPalette.isLightTheme) {
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR else 0)
        } else {
            0
        }
        val appRoot = FrameLayout(this)
        val scroll = ScrollView(this).apply {
            setBackgroundColor(UiPalette.background)
            isFillViewport = true
        }
        rootScrollView = scroll
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(24), dp(22), dp(30))
        }
        scroll.addView(page)
        appRoot.addView(scroll, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))
        editorScreen = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiPalette.background)
            visibility = View.GONE
        }
        val editorToolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(18), dp(10))
            setBackgroundColor(UiPalette.surface)
        }
        editorToolbar.addView(actionButton("‹ Back") {
            closeDataEditorAction?.invoke() ?: closeDataEditorScreen()
        })
        editorScreenTitle = text("Editor", 18, UiPalette.text, bold = true)
        editorToolbar.addView(editorScreenTitle, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ).apply { marginStart = dp(14) })
        editorScreen.addView(editorToolbar, matchWrap())
        dataEditorWorkspace = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(14))
        }
        editorScreen.addView(dataEditorWorkspace, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        appRoot.addView(editorScreen, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))
        Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
        page.addView(
            text("ANDROID EDITION", 11, UiPalette.accent).apply {
                letterSpacing = 0.10f
            },
            matchWrap()
        )
        page.addView(
            text("REAL RACING 3", 27, UiPalette.text, bold = true).apply { sofachromeRegular?.let { typeface = it } },
            matchWrap(top = 7)
        )
        page.addView(
            text(
                "Toolkit",
                14,
                UiPalette.textMuted
            ),
            matchWrap(top = 5, bottom = 16)
        )
        val toolPageNames = listOf(
            "Index", "Save Editor", "Data Editor", "Car Editor",
            "Liveries", "Career", "Track Inspector", "About", "Settings",
            "Vehicle Lab", "UV Export", "Livery Studio", "Batch Tools", "Asset Graph",
            "Event Explorer", "Binary Lab", "Depot Diagnostics",
            "Modification History", "Projects"
        )
        val toolPages = linkedMapOf<String, LinearLayout>()
        for (name in toolPageNames) {
            toolPages[name] = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
            }
        }
        val categoryNames = listOf("Home", "Cars", "Tracks", "Events", "Data", "Workshop", "Settings")
        val categoryTools = linkedMapOf(
            "Cars" to listOf("Car Editor", "Liveries", "Vehicle Lab", "UV Export"),
            "Tracks" to listOf("Track Inspector"),
            "Events" to listOf("Career"),
            "Data" to listOf("Index", "Save Editor", "Data Editor"),
            "Workshop" to listOf(
                "Livery Studio", "Batch Tools", "Asset Graph",
                "Event Explorer", "Binary Lab", "Depot Diagnostics",
                "Modification History", "Projects"
            ),
            "Settings" to listOf("Settings", "About")
        )
        val categoryLabels = mapOf(
            "Index" to "Depot Files",
            "Save Editor" to "Save Editor",
            "Data Editor" to "Data Editor",
            "Car Editor" to "Car Editor",
            "Liveries" to "Liveries",
            "Career" to "Career Inspector",
            "Track Inspector" to "Track Inspector",
            "Settings" to "Preferences",
            "About" to "About & Diagnostics",
            "Vehicle Lab" to "Vehicle Lab",
            "UV Export" to "UV Export",
            "Livery Studio" to "Livery Studio",
            "Batch Tools" to "Batch Tools",
            "Asset Graph" to "Asset Graph",
            "Event Explorer" to "Event Explorer",
            "Binary Lab" to "Binary Inspector",
            "Depot Diagnostics" to "Depot Diagnostics",
            "Modification History" to "History & Recovery",
            "Projects" to "Projects"
        )
        val categoryDescriptions = mapOf(
            "Cars" to "Vehicle specifications, liveries and new-car packages.",
            "Tracks" to "Inspect RR3 circuit records and track metadata.",
            "Events" to "Inspect event, series and career database structures.",
            "Data" to "Browse the depot, edit supported files and manage save data.",
            "Workshop" to "Vehicle engineering, asset relationships, binary research, batch patches and project history.",
            "Settings" to "Storage access, app preferences and engine information."
        )
        val categoryPages = linkedMapOf<String, LinearLayout>()
        categoryNames.forEach { name ->
            categoryPages[name] = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
            }
        }
        val categoryNavButtons = linkedMapOf<String, LinearLayout>()
        val categoryNavIcons = mutableMapOf<String, ImageView>()
        val categoryNavLabels = mutableMapOf<String, TextView>()
        val subToolButtons = mutableMapOf<String, MutableMap<String, TextView>>()
        val activeToolByCategory = mutableMapOf<String, String>().apply {
            categoryTools.forEach { (category, tools) ->
                if (tools.isNotEmpty()) {
                    val remembered = preferences.getString("last_tool_$category", null)
                    put(category, remembered?.takeIf { it in tools } ?: tools.first())
                }
            }
        }
        val contentHost = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        page.addView(contentHost, matchWrap())
        categoryPages.values.forEach { contentHost.addView(it, matchWrap()) }

        val navIcons = mapOf(
            "Home" to R.drawable.ic_nav_home,
            "Cars" to R.drawable.ic_nav_car,
            "Tracks" to R.drawable.ic_nav_track,
            "Events" to R.drawable.ic_nav_events,
            "Data" to R.drawable.ic_nav_data,
            "Workshop" to R.drawable.ic_nav_workshop,
            "Settings" to R.drawable.ic_nav_settings
        )
        val bottomNavigation = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(5), dp(6), dp(5))
            background = rounded(UiPalette.surface, dp(16).toFloat()).apply {
                setStroke(dp(1), UiPalette.outline)
            }
            elevation = dp(12).toFloat()
        }
        categoryNames.forEach { category ->
            val icon = ImageView(this).apply {
                setImageResource(navIcons.getValue(category))
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setColorFilter(UiPalette.textMuted)
                contentDescription = category
            }
            val label = text(category.uppercase(Locale.ROOT), 7, UiPalette.textMuted, bold = true).apply {
                gravity = Gravity.CENTER
                textAlignment = View.TEXT_ALIGNMENT_CENTER
                letterSpacing = 0.005f
                includeFontPadding = false
                maxLines = 1
                isSingleLine = true
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            val button = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(2), dp(4), dp(2), dp(4))
                minimumHeight = dp(54)
                isClickable = true
                isFocusable = true
                contentDescription = category
                addView(icon, LinearLayout.LayoutParams(dp(21), dp(21)))
                addView(label, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(3) })
            }
            categoryNavButtons[category] = button
            categoryNavIcons[category] = icon
            categoryNavLabels[category] = label
            bottomNavigation.addView(button, LinearLayout.LayoutParams(0, dp(58), 1f))
        }
        appRoot.addView(
            bottomNavigation,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                dp(66),
                Gravity.BOTTOM
            )
        )
        rootScrollView.setPadding(0, 0, 0, dp(90))
        rootScrollView.clipToPadding = false
        appRoot.removeView(editorScreen)
        appRoot.addView(editorScreen, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))

        fun selectCategory(selected: String, requestedTool: String? = null, countUsage: Boolean = true) {
            val aliases = mapOf(
                "Index" to "Data", "Save Editor" to "Data", "Data Editor" to "Data",
                "Car Editor" to "Cars", "Liveries" to "Cars",
                "Track Inspector" to "Tracks", "Career" to "Events",
                "About" to "Settings",
                "Vehicle Lab" to "Cars", "UV Export" to "Cars", "Livery Studio" to "Workshop",
                "Batch Tools" to "Workshop", "Asset Graph" to "Workshop",
                "Event Explorer" to "Workshop", "Binary Lab" to "Workshop",
                "Depot Diagnostics" to "Workshop", "Modification History" to "Workshop",
                "Projects" to "Workshop"
            )
            val category = if (selected in categoryPages) selected else aliases[selected] ?: "Home"
            categoryPages.forEach { (name, content) ->
                content.visibility = if (name == category) View.VISIBLE else View.GONE
            }
            val tools = categoryTools[category].orEmpty()
            val activeTool = requestedTool?.takeIf { it in tools }
                ?: activeToolByCategory[category]
            if (activeTool != null) {
                activeToolByCategory[category] = activeTool
                preferences.edit().putString("last_tool_$category", activeTool).apply()
                if (countUsage) {
                    val usageKey = "tool_usage_$activeTool"
                    preferences.edit()
                        .putInt(usageKey, preferences.getInt(usageKey, 0) + 1)
                        .putLong("tool_last_used_$activeTool", System.currentTimeMillis())
                        .apply()
                    renderHomeQuickAccess()
                }
            }
            tools.forEach { tool ->
                toolPages[tool]?.visibility = if (tool == activeTool) View.VISIBLE else View.GONE
            }
            categoryNavButtons.forEach { (name, button) ->
                val active = name == category
                button.background = if (active) rounded(UiPalette.burgundy, dp(11).toFloat()) else null
                categoryNavIcons[name]?.setColorFilter(if (active) UiPalette.primary else UiPalette.textMuted)
                categoryNavLabels[name]?.setTextColor(if (active) UiPalette.primary else UiPalette.textMuted)
                button.alpha = if (active) 1f else 0.82f
            }
            subToolButtons[category]?.forEach { (tool, button) ->
                val active = tool == activeTool
                button.background = interactiveBackground(
                    if (active) UiPalette.primary else UiPalette.surface,
                    dp(10).toFloat()
                )
                button.setTextColor(if (active) UiPalette.text else UiPalette.textMuted)
            }
            preferences.edit().putString("last_category", category).apply()
            if (category != "Home") {
                val previous = preferences.getString("recent_categories", "")
                    .orEmpty().split("|").filter { it.isNotBlank() && it != category }
                preferences.edit().putString(
                    "recent_categories",
                    (listOf(category) + previous).take(5).joinToString("|")
                ).apply()
            }
            homeRefreshAction?.invoke()
        }
        categoryNavButtons.forEach { (category, button) ->
            button.setOnClickListener {
                if (preferences.getBoolean("haptics_enabled", true)) {
                    button.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                }
                selectCategory(category)
            }
        }
        selectTabAction = { requested ->
            val aliases = mapOf(
                "Index" to "Data", "Save Editor" to "Data", "Data Editor" to "Data",
                "Car Editor" to "Cars", "Liveries" to "Cars",
                "Track Inspector" to "Tracks", "Career" to "Events",
                "About" to "Settings",
                "Vehicle Lab" to "Cars", "UV Export" to "Cars", "Livery Studio" to "Workshop",
                "Batch Tools" to "Workshop", "Asset Graph" to "Workshop",
                "Event Explorer" to "Workshop", "Binary Lab" to "Workshop",
                "Depot Diagnostics" to "Workshop", "Modification History" to "Workshop",
                "Projects" to "Workshop"
            )
            val category = if (requested in categoryPages) requested else aliases[requested] ?: "Home"
            selectCategory(category, requested.takeIf { it in categoryTools[category].orEmpty() })
        }
        selectCategory(preferences.getString("last_category", "Home") ?: "Home", countUsage = false)

        val gameDataPage = toolPages.getValue("Index")
        val savePage = toolPages.getValue("Save Editor")
        val editorPage = toolPages.getValue("Data Editor")
        val carPage = toolPages.getValue("Car Editor")
        val liveryPage = toolPages.getValue("Liveries")
        val careerPage = toolPages.getValue("Career")
        val trackPage = toolPages.getValue("Track Inspector")
        val aboutPage = toolPages.getValue("About")
        addSection(gameDataPage, "DEPOT INDEX")
        val gameCard = card(gameDataPage)
        gameCard.addView(text("Depot index", 17, UiPalette.text, bold = true), matchWrap())
        gameCard.addView(
            text(
                "Browse the installed .depot listing. Use Settings → Scan for new files to discover additions without rebuilding the existing index.",
                13,
                UiPalette.textMuted
            ),
            matchWrap(top = 6)
        )
        gameFilesStatus = text("The game depot has not been indexed yet.", 12, UiPalette.textMuted)
        gameCard.addView(gameFilesStatus, matchWrap(top = 10))
        quickReindexButton = compactActionButton("↻  Quick Re-index") { scanNewGameDataFiles() }
        gameCard.addView(quickReindexButton, matchWrap(top = 8))
        gameFilesSearch = editBox("Search indexed file names and paths", "", numeric = false)
        gameCard.addView(gameFilesSearch, matchWrap(top = 10))
        gameFilesContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        gameCard.addView(gameFilesContainer, matchWrap(top = 10))
        gameFilesSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                gameFilesSearchRunnable?.let { gameFilesSearch.removeCallbacks(it) }
                gameFilesDisplayLimit = 300
                val pending = Runnable { renderGameFiles() }
                gameFilesSearchRunnable = pending
                gameFilesSearch.postDelayed(pending, 250L)
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        addSection(savePage, "SAVE EDITOR")
        val saveCard = card(savePage)
        savePage.addView(
            actionButton("Open full-screen Save Editor") { openToolFullScreen("Save Editor", saveCard) },
            1,
            matchWrap(bottom = 8)
        )
        saveCard.addView(text("Save location", 17, UiPalette.text, bold = true), matchWrap())
        saveCard.addView(
            text(
                "Choose the folder containing character.2.dat. A verified backup pair is created for each applied batch.",
                13,
                UiPalette.textMuted
            ),
            matchWrap(top = 6)
        )
        saveFolderValue = text("No folder selected", 12, UiPalette.text)
        saveCard.addView(saveFolderValue, matchWrap(top = 12))
        saveCard.addView(
            actionButton("Choose save folder") { chooseFolder(requestSaveFolder) },
            matchWrap(top = 12)
        )
        rootSaveValue = text("Root access not configured", 12, UiPalette.text)
        saveCard.addView(rootSaveValue, matchWrap(top = 12))
        saveCard.addView(
            actionButton("Locate private RR3 save folder with root") { locateRootSaveFolder() },
            matchWrap(top = 8)
        )
        saveCard.addView(
            text(
                "Root access is optional. It may be needed to reach the game's private doc folder on Android 11 and later.",
                11,
                UiPalette.textSubtle
            ),
            matchWrap(top = 6)
        )
        loadSaveButton = actionButton("Load save") { loadRr3Save() }
        saveCard.addView(loadSaveButton, matchWrap(top = 10))
        saveStatus = text(
            "Select a save folder, then load the save.",
            12,
            UiPalette.textMuted
        )
        saveCard.addView(saveStatus, matchWrap(top = 10))
        savePendingContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        saveCard.addView(savePendingContainer, matchWrap(top = 10))
        saveFieldsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        saveCard.addView(saveFieldsContainer, matchWrap(top = 12))
        saveCard.addView(
            text("ALL FIELDS (ADVANCED)", 11, UiPalette.accent, bold = true),
            matchWrap(top = 18, bottom = 8)
        )
        advancedSearch = editBox("Search save field names", "", numeric = false)
        saveCard.addView(advancedSearch, matchWrap(bottom = 10))
        advancedFieldsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        saveCard.addView(advancedFieldsContainer, matchWrap())
        advancedSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = renderAdvancedFields()
            override fun afterTextChanged(s: Editable?) = Unit
        })
        addSection(editorPage, "FILE CONVERSION")
        val dataCard = card(editorPage)
        dataCard.addView(
            text("Decode or re-encode game data and text", 17, UiPalette.text, bold = true),
            matchWrap()
        )
        dataCard.addView(
            text(
                "Conversion remains available here when an editor needs a readable working copy. The native conversion engine stays internal; there is no separate Transform screen.",
                13,
                UiPalette.textMuted
            ),
            matchWrap(top = 6)
        )
        dataCard.addView(
            manualImportAction("Import data file manually") { chooseRr3DataFile() },
            matchWrap(top = 12)
        )
        dataCard.addView(
            compactActionButton("Browse indexed depot files") { selectTabFromView("Index") },
            matchWrap(top = 8)
        )
        dataStatus = text("No data file selected.", 12, UiPalette.textMuted)
        dataCard.addView(dataStatus, matchWrap(top = 10))
        addSection(editorPage, "DATA EDITOR")
        val editorCard = card(editorPage)
        editorCard.addView(
            text("Edit supported data files as text", 17, UiPalette.text, bold = true),
            matchWrap()
        )
        editorCard.addView(
            text(
                "Open supported .sounddef, .evt, table and text files. events.dat gets a compact, disk-backed text view of its series, tiers and events; saving rebuilds the RR3 binary and restores NCT encryption when the source was .dat.nct.",
                13,
                UiPalette.textMuted
            ),
            matchWrap(top = 6)
        )
        editorCard.addView(
            manualImportAction("Import editable data file manually") { chooseEditableDataFile() },
            matchWrap(top = 12)
        )
        dataEditorStatus = text("No data file opened.", 12, UiPalette.textMuted)
        editorCard.addView(
            actionButton("Browse indexed depot files") { selectTabFromView("Index") },
            matchWrap(top = 8)
        )
        editorCard.addView(dataEditorStatus, matchWrap(top = 10))
        addSection(carPage, "CAR EDITOR")
        val carCard = card(carPage)

        carCard.addView(
            manualImportAction("Import car file manually") { chooseCarEditorFile() },
            matchWrap(top = 12)
        )
        carCard.addView(actionButton("Create a new car package") { showNewCarCreatorDialog() }, matchWrap(top = 8))
        carCard.addView(actionButton("Edit camTweaks.dat") { openCamTweaksForCarEditor() }, matchWrap(top = 8))
        camTweaksStatus = text("No camTweaks.dat opened.", 12, UiPalette.textMuted)
        carCard.addView(camTweaksStatus, matchWrap(top = 8))
        carEditorStatus = text("Choose an indexed car or open your own .bin.nct file.", 12, UiPalette.textMuted)
        carCard.addView(carEditorStatus, matchWrap(top = 10))
        carCard.addView(text("INDEXED CARS", 11, UiPalette.accent, bold = true), matchWrap(top = 14, bottom = 7))
        carEditorVehicleSearch = editBox("Search brand, year, model or folder", "", numeric = false)
        carCard.addView(carEditorVehicleSearch, matchWrap(bottom = 7))
        carEditorVehicleSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (!s.isNullOrBlank()) {
                    preferences.edit().putBoolean("car_editor_vehicle_list_expanded", true).apply()
                }
                renderCarEditorIndexedChoices()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        val carEditorIndexScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = true
            isNestedScrollingEnabled = true
            background = rounded(UiPalette.background, dp(10).toFloat())
        }
        carEditorIndexedCarsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        carEditorIndexScroll.addView(carEditorIndexedCarsContainer)
        carCard.addView(carEditorIndexScroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(230)
        ))
        carFieldsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        carCard.addView(carFieldsContainer, matchWrap(top = 12))
        addSection(liveryPage, "LIVERY MANAGER")
        val liveryCard = card(liveryPage)
        liveryPage.addView(
            actionButton("Open full-screen Livery Manager") { openToolFullScreen("Livery Manager", liveryCard) },
            1,
            matchWrap(bottom = 8)
        )

        liveryStatus = text(
            "Index the game depot to load the available cars.",
            12,
            UiPalette.textMuted
        )
        liveryCard.addView(liveryStatus, matchWrap(top = 10))
        val liverySaveActions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        liverySaveButton = actionButton("Save all livery changes") { saveStagedLiveryChanges() }.apply { isEnabled = false }
        liveryDiscardButton = compactActionButton("Discard staged edits") { discardStagedLiveryChanges() }.apply { isEnabled = false }
        liverySaveActions.addView(liverySaveButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(7) })
        liverySaveActions.addView(liveryDiscardButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.62f))
        liveryCard.addView(liverySaveActions, matchWrap(top = 8))
        val liveryCarsPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val liveryManualPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val liveryPaintPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val liveryDecodedPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val liveryModeTabs = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun selectLiveryMode(mode: String) {
            liveryCarsPanel.visibility = if (mode == "cars") View.VISIBLE else View.GONE
            liveryManualPanel.visibility = if (mode == "manual") View.VISIBLE else View.GONE
            liveryPaintPanel.visibility = if (mode == "paint") View.VISIBLE else View.GONE
            liveryDecodedPanel.visibility = if (mode == "decoded") View.VISIBLE else View.GONE
            if (mode == "paint") loadLiveryPaintLabels()
            if (mode == "decoded") renderSelectedLiveryDecodedData()
        }
        val indexedCarsTab = actionButton("Cars") { selectLiveryMode("cars") }
        val manualFileTab = actionButton("Manual") { selectLiveryMode("manual") }
        val paintLabelsTab = actionButton("Paints") { selectLiveryMode("paint") }
        val decodedDataTab = actionButton("NCT data") { selectLiveryMode("decoded") }
        for (tab in listOf(indexedCarsTab, manualFileTab, paintLabelsTab, decodedDataTab)) {
            liveryModeTabs.addView(
                tab,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(5)
                }
            )
        }
        liveryCard.addView(liveryModeTabs, matchWrap(top = 10))
        liveryCarListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        liveryCarsPanel.addView(liveryCarListContainer, matchWrap(top = 10))
        liverySlotsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        liveryCarsPanel.addView(
            text("SELECTED CAR · LIVERY SLOTS", 11, UiPalette.textSecondary, bold = true),
            matchWrap(top = 12, bottom = 6)
        )
        liveryCarsPanel.addView(liverySlotsContainer, matchWrap())
        liveryManualStatus = text(
            "Choose a .bin.nct file to inspect its livery entries. The indexed car list remains available in the other tab.",
            12,
            UiPalette.textMuted
        )
        liveryManualPanel.addView(liveryManualStatus, matchWrap(top = 10))
        liveryManualPanel.addView(
            manualImportAction("Import livery file manually") { chooseManualLiveryFile() },
            matchWrap(top = 10)
        )
        liveryManualSlotsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        liveryManualPanel.addView(liveryManualSlotsContainer, matchWrap(top = 10))
        liveryPaintStatus = text(
            "Edit the Motorsports label and Road Cars paint-material/colour names. Index Index first.",
            12,
            UiPalette.textMuted
        )
        liveryPaintPanel.addView(liveryPaintStatus, matchWrap(top = 10))
        liveryPaintPanel.addView(
            actionButton("Reload paint labels") { loadLiveryPaintLabels() },
            matchWrap(top = 8)
        )
        liveryPaintContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        liveryPaintPanel.addView(liveryPaintContainer, matchWrap(top = 10))
        liveryCard.addView(liveryCarsPanel, matchWrap())
        liveryCard.addView(liveryManualPanel, matchWrap())
        liveryCard.addView(liveryPaintPanel, matchWrap())
        liveryDecodedContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        liveryDecodedPanel.addView(liveryDecodedContainer, matchWrap(top = 10))
        liveryDecodedPanel.addView(
            text(
                "This view shows every field currently returned by the native livery parser. It is an experimental inspection view, not a complete dump of every unknown byte in the NCT format.",
                11, UiPalette.textSecondary
            ),
            matchWrap(top = 12)
        )
        liveryCard.addView(liveryDecodedPanel, matchWrap())
        addSection(careerPage, "CAREER PATH SELECTOR")
        val careerPathCard = card(careerPage)
        careerPathCard.addView(
            text("Choose a category, class, season or variant, series and tier. Each selection filters the next.", 13, UiPalette.textMuted),
            matchWrap()
        )
        careerPathSelectorContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        careerPathCard.addView(careerPathSelectorContainer, matchWrap(top = 8))
        careerPathSelectorContainer.addView(
            text("The selector will appear when the indexed events.dat career database has loaded.", 11, UiPalette.textSubtle),
            matchWrap()
        )
        addSection(careerPage, "CAREER EVENTS")
        val careerCard = card(careerPage)
        careerCard.addView(
            text("Career events and series", 17, UiPalette.text, bold = true),
            matchWrap()
        )
        careerCard.addView(
            text(
                "Browse the indexed events.dat. Review series, tiers and events, then add or remove individual events.",
                13,
                UiPalette.textMuted
            ),
            matchWrap(top = 6)
        )
        careerCard.addView(
            text("INDEXED CAREER FILES", 11, UiPalette.accent, bold = true),
            matchWrap(top = 12, bottom = 6)
        )
        careerIndexedFilesContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        careerCard.addView(careerIndexedFilesContainer, matchWrap(bottom = 8))
        careerCard.addView(
            manualImportAction("Import career file manually") { chooseCareerInspectorFile() },
            matchWrap(top = 8)
        )
        careerInspectorStatus = text("Career data will load automatically when the depot index is ready.", 12, UiPalette.textMuted)
        careerCard.addView(careerInspectorStatus, matchWrap(top = 10))
        careerDetailsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        careerCard.addView(careerDetailsContainer, matchWrap(top = 12))
        addSection(trackPage, "TRACK INSPECTOR")
        val trackCard = card(trackPage)
        trackCard.addView(
            text("Inspect a track's data record", 17, UiPalette.text, bold = true),
            matchWrap()
        )
        trackCard.addView(
            text(
                "Inspect track records, change their in-game display name, or add a new track from a donor. Name changes also update the game's localized text files.",
                13,
                UiPalette.textMuted
            ),
            matchWrap(top = 6)
        )
        trackCard.addView(
            text("INDEXED TRACK FILES", 11, UiPalette.accent, bold = true),
            matchWrap(top = 12, bottom = 6)
        )
        trackIndexedSearch = editBox("Search in-game track name, folder or file", "", numeric = false)
        trackCard.addView(trackIndexedSearch, matchWrap(bottom = 7))
        trackIndexedSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (!s.isNullOrBlank()) {
                    preferences.edit().putBoolean("track_indexed_files_expanded", true).apply()
                }
                renderTrackIndexedChoices()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        trackIndexedFilesContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        trackCard.addView(trackIndexedFilesContainer, matchWrap(bottom = 8))
        trackCard.addView(actionButton("Add a track") { showAddTrackDialog() }, matchWrap(top = 8))
        trackCard.addView(
            manualImportAction("Import track file manually") { chooseTrackInspectorFile() },
            matchWrap(top = 8)
        )
        trackInspectorStatus = text("No track data file opened.", 12, UiPalette.textMuted)
        trackCard.addView(trackInspectorStatus, matchWrap(top = 10))
        trackDetailsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        trackCard.addView(trackDetailsContainer, matchWrap(top = 12))
        addSection(aboutPage, "NATIVE ENGINE")
        val engineCard = card(aboutPage)
        engineValue = text("Checking native engine…", 13, UiPalette.text)
        engineCard.addView(engineValue, matchWrap())
        engineCard.addView(
            text(
                "The native Monkey Tool engine reads and edits supported RR3 asset formats. Car packages are exported separately and do not modify installed game files.",
                12,
                UiPalette.textSubtle
            ),
            matchWrap(top = 12)
        )
        addSection(aboutPage, "PORT STATUS")
        val statusCard = card(aboutPage)
        statusCard.addView(
            text("Android foundation", 16, UiPalette.text, bold = true),
            matchWrap()
        )
        statusCard.addView(
            text(
                "The app uses the upstream C++ save parser, car-data parser and career-file reader. Large NCT transforms run in the native engine; source game files remain untouched unless you explicitly export replacements.",
                13,
                UiPalette.textMuted
            ),
            matchWrap(top = 6)
        )
        addSection(aboutPage, "DISCLAIMER")
        val disclaimerCard = card(aboutPage)
        disclaimerCard.addView(text("Important information", 17, UiPalette.text, bold = true), matchWrap())
        disclaimerCard.addView(
            text(
                "RR3 Tool is an unofficial, independently developed fan utility. It is not sponsored, endorsed or supported by Electronic Arts or the developers of Real Racing 3.",
                13, UiPalette.textMuted
            ), matchWrap(top = 7)
        )
        disclaimerCard.addView(
            text(
                "Use the app at your own risk. Editing, replacing or importing game data can cause corrupted files, lost progress, unexpected behaviour or incompatibility with future game updates. Always keep a separate backup of original files and verify your changes before using them.",
                13, UiPalette.textMuted
            ), matchWrap(top = 10)
        )
        disclaimerCard.addView(
            text(
                "To the fullest extent permitted by applicable law, the developer is not responsible for loss, damage or disruption arising from use of this app, including indirect or consequential losses. Nothing in this notice excludes rights or remedies that cannot legally be excluded.",
                13, UiPalette.textMuted
            ), matchWrap(top = 10)
        )
        disclaimerCard.addView(
            text(
                "The developer is also not responsible for Acts of God, natural disasters, war, civil unrest, nuclear incidents, extraterrestrial intervention, pregnancy, spontaneous combustion, the collapse of civilisation, or other events beyond reasonable control. (The pregnancy clause is included for completeness, not because this app has anything to do with it.)",
                12, UiPalette.textSubtle
            ), matchWrap(top = 10)
        )
        disclaimerCard.addView(
            text(
                "Real Racing 3, its cars, tracks and related assets remain the property of their respective owners. This tool does not grant rights to redistribute copyrighted game content.",
                12, UiPalette.textSubtle
            ), matchWrap(top = 10)
        )
        aboutPage.addView(
            text(
                "Unofficial fan project  •  Not affiliated with EA",
                11,
                UiPalette.textSubtle
            ).apply { gravity = Gravity.CENTER },
            matchWrap(top = 24)
        )
        val settingsPage = toolPages.getValue("Settings")
        addSection(settingsPage, "APP PREFERENCES")
        val appPreferencesCard = card(settingsPage)
        appPreferencesCard.addView(text("Appearance and interaction", 17, UiPalette.text, bold = true), matchWrap())
        appPreferencesCard.addView(
            text("Choose a display theme and decide whether controls provide haptic feedback.", 13, UiPalette.textMuted),
            matchWrap(top = 6)
        )
        val themePreferenceButton = actionButton(
            if (preferences.getBoolean("light_theme", false)) "Switch to dark theme" else "Switch to light theme"
        ) {
            val next = !preferences.getBoolean("light_theme", false)
            preferences.edit().putBoolean("light_theme", next).apply()
            UiPalette.setLightTheme(next)
            recreate()
        }
        appPreferencesCard.addView(themePreferenceButton, matchWrap(top = 10))
        val hapticsButtonRef = arrayOfNulls<TextView>(1)
        val hapticsPreferenceButton = actionButton(
            if (preferences.getBoolean("haptics_enabled", true)) "Disable haptic feedback" else "Enable haptic feedback"
        ) {
            val next = !preferences.getBoolean("haptics_enabled", true)
            preferences.edit().putBoolean("haptics_enabled", next).apply()
            hapticsButtonRef[0]?.text = if (next) "Disable haptic feedback" else "Enable haptic feedback"
        }
        hapticsButtonRef[0] = hapticsPreferenceButton
        appPreferencesCard.addView(hapticsPreferenceButton, matchWrap(top = 8))
        addSection(settingsPage, "DEPOT INDEX SETTINGS")
        val settingsCard = card(settingsPage)
        settingsCard.addView(text("Quick Re-index", 17, UiPalette.text, bold = true), matchWrap())
        settingsCard.addView(
            text(
                "Scan the depot for added, changed and removed files. Existing index data is retained, and the car catalogue is refreshed only when vehicle files change.",
                13, UiPalette.textMuted
            ),
            matchWrap(top = 6)
        )
        settingsIndexStatus = text("No scan has been run in this session.", 12, UiPalette.textMuted)
        settingsCard.addView(settingsIndexStatus, matchWrap(top = 10))
        scanNewFilesButton = actionButton("Quick Re-index") { scanNewGameDataFiles() }
        settingsCard.addView(scanNewFilesButton, matchWrap(top = 10))
        settingsCard.addView(text("Full Re-index", 17, UiPalette.text, bold = true), matchWrap(top = 18))
        settingsCard.addView(
            text("Rebuild the complete depot file index and regenerate the entire Car Editor vehicle catalogue from scratch. This takes longer than Quick Re-index.", 13, UiPalette.textMuted),
            matchWrap(top = 6)
        )
        fullReindexButton = actionButton("Full Re-index") { indexGameDataFiles() }
        settingsCard.addView(fullReindexButton, matchWrap(top = 10))
 
        fun addCategoryHeader(category: String, description: String?, tools: List<String>) {
            val container = categoryPages.getValue(category)
            val titleRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            titleRow.addView(
                text(category, 25, UiPalette.text, bold = true),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            if (category != "Home") {
                val favoriteButton = text(
                    if (category in (preferences.getStringSet("favorite_categories", emptySet()) ?: emptySet())) "★" else "☆",
                    22,
                    UiPalette.primary,
                    bold = true
                ).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(12), dp(4), dp(4), dp(4))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        val favorites = (preferences.getStringSet("favorite_categories", emptySet()) ?: emptySet()).toMutableSet()
                        if (!favorites.add(category)) favorites.remove(category)
                        preferences.edit().putStringSet("favorite_categories", favorites).apply()
                        text = if (category in favorites) "★" else "☆"
                        homeRefreshAction?.invoke()
                        if (preferences.getBoolean("haptics_enabled", true)) {
                            performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                        }
                    }
                }
                titleRow.addView(favoriteButton, LinearLayout.LayoutParams(dp(42), dp(42)))
            }
            container.addView(titleRow, matchWrap(bottom = 4))
            if (!description.isNullOrBlank()) {
                container.addView(text(description, 13, UiPalette.textMuted), matchWrap(bottom = 10))
            }
            if (tools.size > 1) {
                val horizontal = HorizontalScrollView(this).apply {
                    isHorizontalScrollBarEnabled = false
                    clipToPadding = false
                }
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val buttons = mutableMapOf<String, TextView>()
                tools.forEach { tool ->
                    val button = text(categoryLabels[tool] ?: tool, 12, UiPalette.textMuted, bold = true).apply {
                        gravity = Gravity.CENTER
                        setPadding(dp(13), dp(10), dp(13), dp(10))
                        background = interactiveBackground(UiPalette.surface, dp(10).toFloat())
                        isClickable = true
                        isFocusable = true
                        setOnClickListener {
                            activeToolByCategory[category] = tool
                            tools.forEach { candidate ->
                                toolPages.getValue(candidate).visibility =
                                    if (candidate == tool) View.VISIBLE else View.GONE
                            }
                            buttons.forEach { (key, chip) ->
                                val active = key == tool
                                chip.background = interactiveBackground(
                                    if (active) UiPalette.primary else UiPalette.surface,
                                    dp(10).toFloat()
                                )
                                chip.setTextColor(if (active) UiPalette.text else UiPalette.textMuted)
                            }
                        }
                    }
                    button.setOnLongClickListener {
                        val favorites = (preferences.getStringSet("favorite_tools", emptySet()) ?: emptySet()).toMutableSet()
                        if (!favorites.add(tool)) favorites.remove(tool)
                        preferences.edit().putStringSet("favorite_tools", favorites).apply()
                        button.text = (categoryLabels[tool] ?: tool) + if (tool in favorites) " ★" else ""
                        homeRefreshAction?.invoke()
                        true
                    }
                    buttons[tool] = button
                    row.addView(button, LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dp(7) })
                }
                horizontal.addView(row)
                container.addView(horizontal, matchWrap(top = 8, bottom = 4))
                subToolButtons[category] = buttons
            }
            tools.forEach { tool ->
                val toolPage = toolPages.getValue(tool)
                toolPage.visibility = if (activeToolByCategory[category] == tool) View.VISIBLE else View.GONE
                container.addView(toolPage, matchWrap(top = 8))
            }
        }

        val homePage = categoryPages.getValue("Home")
        val heroCard = card(homePage)
        heroCard.addView(
            text("REAL RACING 3  /  ANDROID EDITION", 10, UiPalette.accent, bold = true).apply {
                letterSpacing = 0.13f
            },
            matchWrap()
        )
        heroCard.addView(
            text("REAL RACING 3", 27, UiPalette.text, bold = true).apply { sofachromeRegular?.let { typeface = it } },
            matchWrap(top = 7)
        )
        heroCard.addView(text("Toolkit", 14, UiPalette.textMuted), matchWrap(top = 2))
        heroCard.addView(
            text("A focused workspace for Real Racing 3 assets, vehicle data and depot files.", 13, UiPalette.textMuted),
            matchWrap(top = 5)
        )
        heroCard.addView(
            text("INSPECT  ·  EDIT  ·  EXPORT", 9, UiPalette.textSecondary, bold = true).apply {
                letterSpacing = 0.11f
            },
            matchWrap(top = 13)
        )
        val depotCard = card(homePage)
        depotCard.addView(text("DEPOT STATUS", 10, UiPalette.accent, bold = true).apply {
            letterSpacing = 0.12f
        }, matchWrap())
        homeDepotStatus = text("Checking indexed RR3 files…", 14, UiPalette.text, bold = true)
        depotCard.addView(homeDepotStatus, matchWrap(top = 7))
        depotCard.addView(
            text("Your original game files remain in place. Changes are exported separately unless a tool explicitly says otherwise.", 12, UiPalette.textMuted),
            matchWrap(top = 5)
        )
        val quickCard = card(homePage)
        quickCard.addView(text("QUICK ACCESS", 10, UiPalette.accent, bold = true).apply {
            letterSpacing = 0.12f
        }, matchWrap(bottom = 8))
        homeQuickAccessContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        quickCard.addView(homeQuickAccessContainer, matchWrap())
        renderHomeQuickAccess()
        val searchCard = card(homePage)
        searchCard.addView(text("GLOBAL SEARCH", 10, UiPalette.accent, bold = true).apply {
            letterSpacing = 0.12f
        }, matchWrap(bottom = 7))
        val globalSearch = editBox("Search tools, vehicles, tracks and depot files", "", numeric = false)
        searchCard.addView(globalSearch, matchWrap())
        val globalSearchResults = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        searchCard.addView(globalSearchResults, matchWrap(top = 8))
        homeFavoritesContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val favoritesCard = card(homePage)
        favoritesCard.addView(text("FAVOURITES", 10, UiPalette.accent, bold = true).apply {
            letterSpacing = 0.12f
        }, matchWrap(bottom = 7))
        favoritesCard.addView(homeFavoritesContainer, matchWrap())
        homeRecentContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val recentCard = card(homePage)
        recentCard.addView(text("RECENTLY OPENED", 10, UiPalette.accent, bold = true).apply {
            letterSpacing = 0.12f
        }, matchWrap(bottom = 7))
        recentCard.addView(homeRecentContainer, matchWrap())

        fun addHomeRow(parent: LinearLayout, title: String, subtitle: String, action: () -> Unit) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(11), dp(12), dp(11))
                background = interactiveBackground(UiPalette.background, dp(10).toFloat())
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    if (preferences.getBoolean("haptics_enabled", true)) {
                        performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                    }
                    action()
                }
            }
            row.addView(text(title, 13, UiPalette.text, bold = true), matchWrap())
            row.addView(text(subtitle, 11, UiPalette.textSecondary), matchWrap(top = 3))
            parent.addView(row, matchWrap(bottom = 6))
        }

        fun renderHomePanels() {
            homeDepotStatus.text = if (indexedGameFiles.isEmpty()) {
                "No depot index loaded"
            } else {
                "${indexedGameFiles.size} files indexed · ${rr3IndexedCars.size} cars catalogued"
            }
            homeFavoritesContainer.removeAllViews()
            val favorites = (preferences.getStringSet("favorite_categories", emptySet()) ?: emptySet())
                .filter { it in categoryNames && it != "Home" }.sorted()
            if (favorites.isEmpty()) {
                homeFavoritesContainer.addView(text("Pin a category with ☆ to keep it here.", 12, UiPalette.textSubtle), matchWrap())
            } else {
                favorites.forEach { category ->
                    addHomeRow(homeFavoritesContainer, category, "Favourite category · Tap to open") {
                        selectCategory(category)
                    }
                }
            }
            homeRecentContainer.removeAllViews()
            val favoriteTools = (preferences.getStringSet("favorite_tools", emptySet()) ?: emptySet()).toList().sorted()
            favoriteTools.forEach { tool ->
                val category = categoryTools.entries.firstOrNull { tool in it.value }?.key
                if (category != null) {
                    addHomeRow(
                        homeFavoritesContainer,
                        "★ ${categoryLabels[tool] ?: tool}",
                        "Favourite tool · $category · Long-press its category tab to unpin"
                    ) { selectCategory(category, tool) }
                }
            }
            val recentFiles = recentFiles()
            if (recentFiles.isNotEmpty()) {
                recentFiles.take(5).forEach { item ->
                    addHomeRow(
                        homeRecentContainer,
                        item.optString("name", "RR3 file"),
                        item.optString("kind", "file").replaceFirstChar { it.uppercase() } + " · Tap to reopen"
                    ) { openRecentFile(item) }
                }
            }
            val recentCategories = preferences.getString("recent_categories", "").orEmpty()
                .split("|").filter { it.isNotBlank() && it in categoryNames && it != "Home" }.take(4)
            recentCategories.forEach { category ->
                addHomeRow(homeRecentContainer, category, "Recently visited category · Tap to open") {
                    selectCategory(category)
                }
            }
            if (recentFiles.isEmpty() && recentCategories.isEmpty()) {
                homeRecentContainer.addView(text("Files and categories you open will appear here.", 12, UiPalette.textSubtle), matchWrap())
            }
        }
        homeRefreshAction = { renderHomePanels(); renderHomeQuickAccess() }

        val searchableTools = listOf(
            Triple("Cars", "Cars", "Car Editor"),
            Triple("Tracks", "Tracks", "Track Inspector"),
            Triple("Events", "Events", "Career"),
            Triple("Data", "Data", "Index"),
            Triple("Settings", "Settings", "Settings"),
            Triple("Car Editor", "Cars", "Car Editor"),
            Triple("Liveries", "Cars", "Liveries"),
            Triple("New Car Creator", "Cars", "Car Editor"),
            Triple("Track Inspector", "Tracks", "Track Inspector"),
            Triple("Career Inspector", "Events", "Career"),
            Triple("Save Editor", "Data", "Save Editor"),
            Triple("Data Editor", "Data", "Data Editor"),
            Triple("Depot Browser", "Data", "Index"),
            Triple("Vehicle Lab", "Workshop", "Vehicle Lab"),
            Triple("UV Export", "Cars", "UV Export"),
            Triple("Livery Studio", "Workshop", "Livery Studio"),
            Triple("Batch Tools", "Workshop", "Batch Tools"),
            Triple("Asset Graph", "Workshop", "Asset Graph"),
            Triple("Event Explorer", "Workshop", "Event Explorer"),
            Triple("Binary Inspector", "Workshop", "Binary Lab"),
            Triple("Format Research", "Workshop", "Binary Lab"),
            Triple("Depot Diagnostics", "Workshop", "Depot Diagnostics"),
            Triple("Modification History", "Workshop", "Modification History"),
            Triple("Projects", "Workshop", "Projects"),
            Triple("Preferences", "Settings", "Settings"),
            Triple("About & Diagnostics", "Settings", "About")
        )
        val globalSearchHandler = Handler(Looper.getMainLooper())
        var pendingGlobalSearch: Runnable? = null
        globalSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                pendingGlobalSearch?.let { globalSearchHandler.removeCallbacks(it) }
                val query = s?.toString()?.trim().orEmpty()
                val searchTask = Runnable {
                    globalSearchResults.removeAllViews()
                if (query.isBlank()) return@Runnable
                val folded = query.lowercase(Locale.ROOT)
                val matchedTools = searchableTools.filter { it.first.lowercase(Locale.ROOT).contains(folded) }
                matchedTools.forEach { (label, category, tool) ->
                    addHomeRow(globalSearchResults, label, "Tool · $category") { selectCategory(category, tool) }
                }
                val matches = indexedGameFiles.asSequence().filter {
                    it.name.lowercase(Locale.ROOT).contains(folded) ||
                        it.relativePath.lowercase(Locale.ROOT).contains(folded)
                }.take(15).toList()
                matches.forEach { entry ->
                    addHomeRow(globalSearchResults, entry.name, entry.relativePath) {
                        val path = entry.relativePath.replace('\\', '/').lowercase(Locale.ROOT)
                        when {
                            path.contains("vehicles/data/") && path.endsWith(".bin.nct") -> inspectCarGameFile(entry)
                            path.contains("tracks/data/") && path.endsWith(".bin.nct") -> inspectTrackGameFile(entry)
                            path.endsWith("events.dat.nct") -> inspectCareerGameFile(entry)
                            else -> {
                                selectCategory("Data", "Index")
                                gameFilesSearch.setText(entry.name)
                            }
                        }
                    }
                }
                if (matchedTools.isEmpty() && matches.isEmpty()) {
                    globalSearchResults.addView(text("No matching tools or indexed files.", 12, UiPalette.textSubtle), matchWrap())
                }
                }
                pendingGlobalSearch = searchTask
                globalSearchHandler.postDelayed(searchTask, 220L)
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        val workshopToolNames = listOf(
            "Vehicle Lab", "UV Export", "Livery Studio", "Batch Tools", "Asset Graph",
            "Event Explorer", "Binary Lab", "Depot Diagnostics",
            "Modification History", "Projects"
        )
        val workshopPages = Rr3WorkshopPages(
            activity = this,
            indexedFiles = { indexedGameFiles },
            cars = {
                rr3IndexedCars.mapNotNull { car ->
                    val expectedName = car.id.toString() + "_" +
                        car.dataFolder.substringAfterLast('/') + ".bin.nct"
                    val entry = indexedGameFiles.firstOrNull {
                        it.relativePath.replace('\\', '/').substringAfterLast('/')
                            .equals(expectedName, ignoreCase = true)
                    } ?: return@mapNotNull null
                    WorkshopCar(
                        id = car.id,
                        dataFolder = car.dataFolder,
                        modelFolder = car.modelFolder,
                        displayName = car.displayName,
                        brand = car.brand,
                        dataFile = entry
                    )
                }
            },
            readFile = { entry -> readGameFile(entry) },
            inspectCar = { entry ->
                JSONObject(NativeBridge.nativeInspectRr3Car(readGameFile(entry)))
            },
            openFile = { entry -> showGameFileActions(entry) },
            openCareer = { entry -> inspectCareerGameFile(entry) },
            openTool = { name -> selectTabFromView(name) },
            exportFile = { file, name ->
                pendingTransformedData = null
                pendingTransformedFile = file
                pendingTransformedName = name
                pendingOutputForDataEditor = false
                pendingOutputForCarEditor = false
                pendingOutputForBrowser = true
                launchRr3OutputPicker()
            }
        )
        activeWorkshopPages = workshopPages
        workshopToolNames.forEach { name ->
            toolPages.getValue(name).addView(workshopPages.create(name), matchWrap())
        }

        addCategoryHeader("Cars", categoryDescriptions["Cars"], categoryTools["Cars"].orEmpty())
        addCategoryHeader("Tracks", categoryDescriptions["Tracks"], categoryTools["Tracks"].orEmpty())
        addCategoryHeader("Events", categoryDescriptions["Events"], categoryTools["Events"].orEmpty())
        addCategoryHeader("Data", categoryDescriptions["Data"], categoryTools["Data"].orEmpty())
        addCategoryHeader("Workshop", categoryDescriptions["Workshop"], categoryTools["Workshop"].orEmpty())
        addCategoryHeader("Settings", categoryDescriptions["Settings"], categoryTools["Settings"].orEmpty())
        renderHomePanels()
        selectCategory(preferences.getString("last_category", "Home") ?: "Home", countUsage = false)

        val savedRootGameData = preferences.getString("game_data_root_dir", null)
        if (savedRootGameData.isNullOrBlank()) {
            // Clear stale depot preferences only when no backend has a saved location.
            preferences.edit()
                .remove("game_data_tree")
                .remove("game_data_backend")
                .remove("setup_complete")
                .apply()
        }
        restoreSelection(saveFolderValue, "save_tree")
        restoreRootSaveSelection()
        updateEngineStatus()

        setupScreen = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiPalette.background)
            setPadding(dp(22), dp(20), dp(22), dp(20))
        }
        val setupScroll = ScrollView(this).apply { isFillViewport = true }
        val setupPage = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(24))
        }
        setupScroll.addView(setupPage)
        setupScreen.addView(setupScroll, matchWrap())
        setupPage.addView(
            text("ANDROID EDITION", 11, UiPalette.accent).apply {
                letterSpacing = 0.10f
            },
            matchWrap()
        )
        setupPage.addView(
            text("REAL RACING 3", 27, UiPalette.text, bold = true).apply { sofachromeRegular?.let { typeface = it } },
            matchWrap(top = 7)
        )
        setupPage.addView(text("Toolkit", 14, UiPalette.textMuted), matchWrap(top = 2))
        setupPage.addView(
            text(
                "A quick setup. Connect Root or Shizuku to access the installed RR3 depot directly.",
                14, UiPalette.textMuted
            ),
            matchWrap(top = 5, bottom = 20)
        )
        val detectCard = card(setupPage)
        detectCard.addView(text("STEP 1  ·  DETECT RR3 FILES", 12, UiPalette.accent, bold = true), matchWrap())
        detectCard.addView(
            text(
                "Detect the installed RR3 depot using Root or Shizuku. Android Files folder selection is not supported.",
                13, UiPalette.textMuted
            ),
            matchWrap(top = 7)
        )
        locateRootGameDataButton = actionButton("Detect installed files with Root") {
            locateRootGameDataFolder()
        }
        detectCard.addView(locateRootGameDataButton, matchWrap(top = 12))
        detectCard.addView(
            actionButton("Detect installed files with Shizuku") { locateShizukuGameDataFolder() },
            matchWrap(top = 8)
        )
        val savedDepotDisplay = if (savedRootGameData.isNullOrBlank()) {
            "RR3 depot not detected yet."
        } else if ((preferences.getString("game_data_backend", "root") ?: "root") == "saf") {
            "Previously selected folder is no longer supported. Detect the depot with Root or Shizuku."
        } else {
            savedRootGameData
        }
        gameDataValue = text(
            savedDepotDisplay,
            11, UiPalette.text
        ).apply {
            setPadding(dp(10), dp(9), dp(10), dp(9))
            background = rounded(UiPalette.background, dp(9).toFloat())
        }
        detectCard.addView(gameDataValue, matchWrap(top = 12))
        setupStatus = text(
            if (savedRootGameData.isNullOrBlank()) "Detect your installed RR3 depot to continue."
            else "RR3 depot already detected. Continue to the full index.",
            12, UiPalette.textMuted
        )
        detectCard.addView(setupStatus, matchWrap(top = 9))

        val indexCard = card(setupPage)
        indexCard.addView(text("STEP 2  ·  INDEX EVERYTHING", 12, UiPalette.accent, bold = true), matchWrap())
        indexCard.addView(
            text(
                "Build one complete file index for the depot, including models, textures, animations, sidecars and RR3 car records. The car catalogue is parsed here and reused by the Car Editor and Livery Manager.",
                13, UiPalette.textMuted
            ),
            matchWrap(top = 7)
        )
        setupIndexButton = actionButton("Index EVERYTHING") { indexGameDataFiles() }.apply {
            isEnabled = !savedRootGameData.isNullOrBlank()
        }
        indexCard.addView(setupIndexButton, matchWrap(top = 12))
        appRoot.addView(setupScreen, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))
        val savedBackend = preferences.getString("game_data_backend", "root") ?: "root"
        val setupCompleted = !savedRootGameData.isNullOrBlank() &&
            restoreRr3IndexCache(savedRootGameData, savedBackend)
        if (setupCompleted) {
            preferences.edit().putBoolean("setup_complete", true).apply()
            setupScreen.visibility = View.GONE
            rootScrollView.visibility = View.VISIBLE
            gameFilesStatus.text =
                "Restored ${indexedGameFiles.size} indexed files. ${rr3CarCatalogStatus} Use Settings → Scan for new files after updating RR3."
            renderGameFiles()
            renderLiveryCarChoices()
                        renderCarEditorIndexedChoices()
        } else {
            setupScreen.visibility = View.VISIBLE
            rootScrollView.visibility = View.GONE
            setupIndexButton.isEnabled = !savedRootGameData.isNullOrBlank()
        }
        val eventsLoadingIndicator = text("Loading EVENTS…", 9, UiPalette.textSecondary).apply {
            setPadding(dp(8), dp(3), dp(8), dp(3))
            background = rounded(UiPalette.surface, dp(8).toFloat())
            elevation = dp(4).toFloat()
            visibility = View.GONE
        }
        eventsLoadingStatusView = eventsLoadingIndicator
        appRoot.addView(
            eventsLoadingIndicator,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply { topMargin = dp(5) }
        )
        refreshEventsLoadingStatusUi()
        setContentView(appRoot)
        // Keep the floating bottom navigation above Android's system navigation
        // area, and reserve enough scroll space so page controls are never hidden.
        fun updateBottomNavigationInset(bottomInset: Int) {
            val safeBottom = maxOf(dp(8), bottomInset)
            (bottomNavigation.layoutParams as? FrameLayout.LayoutParams)?.let { params ->
                params.bottomMargin = safeBottom
                bottomNavigation.layoutParams = params
            }
            rootScrollView.setPadding(0, 0, 0, dp(80) + safeBottom)
            rootScrollView.clipToPadding = false
        }
        updateBottomNavigationInset(0)
        appRoot.setOnApplyWindowInsetsListener { _, insets ->
            val bottomInset = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                insets.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom
            } else {
                @Suppress("DEPRECATION")
                insets.systemWindowInsetBottom
            }
            updateBottomNavigationInset(bottomInset)
            insets
        }
        appRoot.post { appRoot.requestApplyInsets() }
        // If a depot has already been detected but its index is absent or
        // incomplete, build the full file + Car Editor catalogue on startup.
        if (!setupCompleted && !savedRootGameData.isNullOrBlank()) {
            window.decorView.post { indexGameDataFiles() }
        }
    }
    private fun transformNctStream(input: InputStream, output: OutputStream): Long {
        val handle = NativeBridge.nativeCreateRr3TransformStream()
        if (handle == 0L) {
            throw IllegalStateException("Could not initialise the RR3 NCT decoder.")
        }
        val buffer = ByteArray(512 * 1024)
        var total = 0L
        try {
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count == 0) continue
                if (!NativeBridge.nativeTransformRr3Chunk(handle, buffer, count)) {
                    throw IllegalStateException("The streaming RR3 NCT decoder failed at byte $total.")
                }
                output.write(buffer, 0, count)
                total += count.toLong()
            }
            output.flush()
        } finally {
            NativeBridge.nativeFreeRr3TransformStream(handle)
        }
        if (total == 0L) throw IllegalStateException("The selected RR3 NCT file is empty.")
        return total
    }
    private fun newCacheFile(prefix: String, suffix: String = ".tmp"): File =
        File(cacheDir, prefix + "_" + System.nanoTime() + suffix)
    /**
     * Game text uses its own RC4 stream. Detection reads only the first 256
     * bytes, and decoding streams to a temporary file to avoid multi-copy
     * ByteArray allocations that can kill the app on the large gametext file.
     *
     * @return true when the source was encrypted and has been decoded in place.
     */
    private fun hasGameTextSignature(file: File): Boolean {
        if (!file.isFile || file.length() < 9L) return false
        val prefix = ByteArray(16)
        val count = FileInputStream(file).use { it.read(prefix) }
        if (count < 9) return false
        var offset = 0
        if (count >= 12 &&
            prefix[0] == 0xEF.toByte() &&
            prefix[1] == 0xBB.toByte() &&
            prefix[2] == 0xBF.toByte()
        ) {
            offset = 3
        }
        while (offset < count && (
                prefix[offset] == 0x20.toByte() ||
                prefix[offset] == 0x09.toByte() ||
                prefix[offset] == 0x0A.toByte() ||
                prefix[offset] == 0x0D.toByte()
            )
        ) offset++
        val signature = "GAMETEXT_".toByteArray(Charsets.US_ASCII)
        if (count - offset < signature.size) return false
        return signature.indices.all { prefix[offset + it] == signature[it] }
    }
    /**
     * RR3 game text is a separate RC4 stream. For gametext.txt, require its
     * actual key-table signature before accepting the file as plaintext;
     * the generic control-character heuristic alone is not sufficient.
     */
    private fun prepareRr3TextFileForEditing(
        sourceFile: File,
        isGameTextIndex: Boolean
    ): Boolean {
        if (!sourceFile.isFile || sourceFile.length() <= 0L) {
            throw IllegalStateException("The RR3 game-text file is empty or unreadable.")
        }
        val appearsPlain = NativeBridge.nativeRr3TextFileIsPlain(sourceFile.absolutePath)
        if (appearsPlain && (!isGameTextIndex || hasGameTextSignature(sourceFile))) return false
        val decodedFile = newCacheFile("rr3-game-text-decoded", ".txt")
        try {
            val decodedSize = NativeBridge.nativeTransformRr3TextFile(
                sourceFile.absolutePath,
                decodedFile.absolutePath
            )
            if (decodedSize < 0L || decodedSize != sourceFile.length()) {
                throw IllegalStateException("Could not decode this RR3 game-text file.")
            }
            if (!NativeBridge.nativeRr3TextFileIsPlain(decodedFile.absolutePath) ||
                (isGameTextIndex && !hasGameTextSignature(decodedFile))
            ) {
                throw IllegalStateException(
                    "The decoded file did not contain a valid RR3 game-text key table. The source was left unchanged."
                )
            }
            if (sourceFile.exists() && !sourceFile.delete()) {
                throw IllegalStateException("Could not replace the encrypted temporary text copy.")
            }
            if (!decodedFile.renameTo(sourceFile)) {
                FileInputStream(decodedFile).use { input ->
                    FileOutputStream(sourceFile).use { output ->
                        input.copyTo(output, 256 * 1024)
                    }
                }
                if (sourceFile.length() != decodedSize) {
                    throw IllegalStateException("Could not finish replacing the temporary game-text file.")
                }
            }
            return true
        } finally {
            decodedFile.delete()
        }
    }
    private fun filesAreEqual(first: File, second: File): Boolean {
        if (first.length() != second.length()) return false
        val leftBuffer = ByteArray(64 * 1024)
        val rightBuffer = ByteArray(64 * 1024)
        FileInputStream(first).buffered().use { left ->
            FileInputStream(second).buffered().use { right ->
                while (true) {
                    val leftCount = left.read(leftBuffer)
                    val rightCount = right.read(rightBuffer)
                    if (leftCount != rightCount) return false
                    if (leftCount < 0) return true
                    for (i in 0 until leftCount) {
                        if (leftBuffer[i] != rightBuffer[i]) return false
                    }
                }
            }
        }
    }
    private fun copyGameFileToFile(entry: GameDataFile, target: File) {
        target.parentFile?.mkdirs()
        val rootPath = entry.rootPath
        if (!rootPath.isNullOrBlank()) {
            if (entry.isShizuku) {
                val depotPath = entry.depotRootPath
                    ?: throw IllegalStateException("The Shizuku RR3 folder path was lost. Re-detect the game folder.")
                val service = shizukuStorageService
                    ?: throw IllegalStateException("Shizuku disconnected. Start it again and retry.")
                val pipe = service.openFile(depotPath, rootPath)
                    ?: throw IllegalStateException("Shizuku could not open ${entry.relativePath}.")
                ParcelFileDescriptor.AutoCloseInputStream(pipe).use { source ->
                    FileOutputStream(target).use { destination ->
                        source.copyTo(destination, 512 * 1024)
                    }
                }
                return
            }
            val process = ProcessBuilder("su", "-c", "cat -- ${shellQuote(rootPath)}").start()
            try {
                process.inputStream.use { source ->
                    FileOutputStream(target).use { destination ->
                        source.copyTo(destination, 512 * 1024)
                    }
                }
                val error = process.errorStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                if (exitCode != 0) {
                    target.delete()
                    throw IllegalStateException(error.trim().ifBlank {
                        "Could not read ${entry.relativePath} with root."
                    })
                }
            } catch (e: Exception) {
                process.destroy()
                target.delete()
                throw e
            }
            return
        }
        val uri = entry.uri
            ?: throw IllegalStateException("No readable location was stored for ${entry.relativePath}.")
        val source = contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Could not open ${entry.relativePath}.")
        source.use { input ->
            FileOutputStream(target).use { output ->
                input.copyTo(output, 512 * 1024)
            }
        }
    }
    private fun transformGameFileToCache(entry: GameDataFile, target: File): Long {
        val sourceFile = newCacheFile("rr3-encrypted")
        try {
            copyGameFileToFile(entry, sourceFile)
            FileInputStream(sourceFile).use { input ->
                FileOutputStream(target).use { output ->
                    return transformNctStream(input, output)
                }
            }
        } finally {
            sourceFile.delete()
        }
    }
    private fun transformUriToCache(uri: Uri, target: File): Long {
        val input = contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Could not open the selected RR3 file.")
        input.use { source ->
            FileOutputStream(target).use { output ->
                return transformNctStream(source, output)
            }
        }
    }
    private fun saveRr3IndexCache(
        rootPath: String,
        backend: String,
        files: List<GameDataFile>,
        cars: List<Rr3IndexedCar>,
        catalogStatus: String
    ) {
        val root = JSONObject()
            .put("schema", 1)
            .put("rootPath", rootPath)
            .put("backend", backend)
            .put("catalogStatus", catalogStatus)
            .put("indexedAt", System.currentTimeMillis())
        val fileArray = org.json.JSONArray()
        for (entry in files) {
            val item = JSONObject()
                .put("name", entry.name)
                .put("relativePath", entry.relativePath)
                .put("sizeBytes", entry.sizeBytes)
            entry.uri?.let { item.put("uri", it.toString()) }
            fileArray.put(item)
        }
        root.put("files", fileArray)
            .put("fileCount", files.size)
        val carArray = org.json.JSONArray()
        for (car in cars) {
            carArray.put(
                JSONObject()
                    .put("id", car.id)
                    .put("dataFolder", car.dataFolder)
                    .put("modelFolder", car.modelFolder)
                    .put("displayName", car.displayName)
                    .put("brand", car.brand)
            )
        }
        root.put("cars", carArray)
            .put("carCount", cars.size)
        val atomicFile = AtomicFile(rr3IndexCacheFile)
        val output = atomicFile.startWrite()
        try {
            output.write(root.toString().toByteArray(Charsets.UTF_8))
            output.fd.sync()
            atomicFile.finishWrite(output)
        } catch (error: Throwable) {
            runCatching { atomicFile.failWrite(output) }
            throw error
        }
    }

    private fun restoreRr3IndexCache(rootPath: String, backend: String): Boolean {
        return try {
            val backupFile = File(rr3IndexCacheFile.parentFile, rr3IndexCacheFile.name + ".bak")
            if (!rr3IndexCacheFile.isFile && !backupFile.isFile) return false
            // AtomicFile.openRead() recovers a valid backup left by an interrupted cache write.
            val cachedText = AtomicFile(rr3IndexCacheFile).openRead()
                .bufferedReader(Charsets.UTF_8).use { it.readText() }
            val cached = JSONObject(cachedText)
            if (cached.optInt("schema") != 1 ||
                cached.optString("rootPath") != rootPath ||
                cached.optString("backend", "root") != backend
            ) return false
            if (backend == "saf") {
                val selectedTree = Uri.parse(rootPath)
                val hasPersistedReadGrant = contentResolver.persistedUriPermissions.any {
                    it.uri == selectedTree && it.isReadPermission
                }
                if (!hasPersistedReadGrant) return false
            }

            val fileArray = cached.optJSONArray("files") ?: return false
            if (fileArray.length() == 0 ||
                cached.optInt("fileCount", fileArray.length()) != fileArray.length()
            ) return false
            val restoredFiles = ArrayList<GameDataFile>(fileArray.length())
            for (index in 0 until fileArray.length()) {
                val item = fileArray.optJSONObject(index) ?: continue
                val relativePath = item.optString("relativePath").trim('/')
                if (relativePath.isBlank()) continue
                val name = item.optString("name").ifBlank { relativePath.substringAfterLast('/') }
                val isSaf = backend == "saf"
                val documentUri = if (isSaf) {
                    runCatching { Uri.parse(item.optString("uri")) }
                        .getOrNull()
                        ?.takeIf { it.scheme == "content" }
                        ?: return false
                } else null
                val absolutePath = if (isSaf) null else rootPath.trimEnd('/') + "/" + relativePath
                restoredFiles.add(
                    GameDataFile(
                        name = name,
                        relativePath = relativePath,
                        uri = documentUri,
                        // File size is required by Quick Re-index for every backend.
                        // Dropping root/Shizuku sizes made every restored file look changed.
                        sizeBytes = item.optLong("sizeBytes", -1L),
                        rootPath = absolutePath,
                        depotRootPath = if (isSaf) null else rootPath,
                        isShizuku = backend == "shizuku"
                    )
                )
            }
            if (restoredFiles.isEmpty() || restoredFiles.size != fileArray.length()) return false
            val cardesc = restoredFiles.firstOrNull {
                it.relativePath.replace('\\', '/').equals(
                    "vehicles/data/cardesc.list.nct", ignoreCase = true
                )
            }
            val carArray = cached.optJSONArray("cars") ?: org.json.JSONArray()
            val carCountMatches = cached.optInt("carCount", carArray.length()) == carArray.length()
            val restoredCars = ArrayList<Rr3IndexedCar>(carArray.length())
            // The depot file listing is the persistent index. The optional vehicle
            // catalogue is a dependent cache and must not veto restoring the files.
            if (cardesc != null && carCountMatches) {
                for (index in 0 until carArray.length()) {
                    val item = carArray.optJSONObject(index) ?: continue
                    val dataFolder = item.optString("dataFolder").trim()
                    val modelFolder = item.optString("modelFolder").trim()
                    if (dataFolder.isBlank() || modelFolder.isBlank()) continue
                    restoredCars.add(
                        Rr3IndexedCar(
                            item.optInt("id"),
                            dataFolder,
                            modelFolder,
                            item.optString("displayName").ifBlank { formatLiveryCarName(modelFolder) },
                            item.optString("brand").trim().ifBlank {
                                inferLegacyCarBrand(item.optString("displayName"), modelFolder)
                            },
                            cardesc
                        )
                    )
                }
            }
            indexedGameFiles = restoredFiles
            rr3IndexedCars = restoredCars.sortedWith(
                compareBy<Rr3IndexedCar>({ it.displayName.lowercase(Locale.ROOT) }, { it.id })
            )
            rr3CarCatalogStatus = if (rr3IndexedCars.isNotEmpty()) {
                cached.optString("catalogStatus", "Restored the cached RR3 car catalogue.")
            } else {
                "Depot file index restored; the optional vehicle catalogue needs a refresh."
            }
            if (::carEditorStatus.isInitialized) {
                carEditorStatus.text = if (rr3IndexedCars.isNotEmpty()) {
                    "Loaded ${rr3IndexedCars.size} cached cars. ${rr3CarCatalogStatus}"
                } else {
                    rr3CarCatalogStatus
                }
            }
            true
        } catch (_: Exception) {
            false
        } catch (_: OutOfMemoryError) {
            false
        }
    }

    private fun setGameDataStatus(message: String) {
        if (::gameFilesStatus.isInitialized) gameFilesStatus.text = message
        if (::setupStatus.isInitialized) setupStatus.text = message
    }

    private fun showIndexingOverlay(message: String, expectedFiles: Int = 0) {
        runOnUiThread {
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                findViewById<View>(android.R.id.content)?.setRenderEffect(
                    RenderEffect.createBlurEffect(dp(9).toFloat(), dp(9).toFloat(), Shader.TileMode.CLAMP)
                )
            }
            indexingUiHandler.removeCallbacksAndMessages(null)
            indexingExpectedFiles = expectedFiles.coerceAtLeast(0)
            indexingStartedAtMs = android.os.SystemClock.elapsedRealtime()
            val panel = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(22), dp(22), dp(22), dp(20))
                background = rounded(UiPalette.surface, dp(18).toFloat())
            }
            panel.addView(text("INDEXING FILES", 14, UiPalette.text, bold = true), matchWrap(bottom = 12))

            val progressHeader = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val progressPercent = text(
                if (indexingExpectedFiles > 0) "0%" else "—",
                25, UiPalette.text, bold = true
            )
            indexingProgressPercent = progressPercent
            progressHeader.addView(progressPercent, LinearLayout.LayoutParams(0, dp(34), 1f))
            val progressDetails = text(
                if (indexingExpectedFiles > 0) "0 / ~${formatIndexCount(indexingExpectedFiles)} files"
                else "Counting files…",
                11, UiPalette.textMuted
            ).apply { gravity = Gravity.CENTER_VERTICAL or Gravity.END }
            indexingProgressDetails = progressDetails
            progressHeader.addView(progressDetails, LinearLayout.LayoutParams(0, dp(34), 2f))
            panel.addView(progressHeader, matchWrap())

            val progressBar = ProgressBar(
                this, null, android.R.attr.progressBarStyleHorizontal
            ).apply {
                max = 100
                progress = 0
                isIndeterminate = indexingExpectedFiles <= 0
                if (android.os.Build.VERSION.SDK_INT >= 21) {
                    progressTintList = android.content.res.ColorStateList.valueOf(UiPalette.accent)
                    indeterminateTintList = android.content.res.ColorStateList.valueOf(UiPalette.accent)
                }
            }
            indexingProgressBar = progressBar
            panel.addView(progressBar, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(8)
            ).apply { topMargin = dp(10) })

            val statusLabel = text(message, 12, UiPalette.textMuted).apply {
                gravity = Gravity.CENTER
                maxLines = 2
            }
            indexingStatusText = statusLabel
            panel.addView(statusLabel, matchWrap(top = 12))
            val elapsedText = text("Elapsed 00:00", 11, UiPalette.textMuted).apply {
                gravity = Gravity.CENTER
            }
            indexingElapsedText = elapsedText
            panel.addView(elapsedText, matchWrap(top = 8))

            indexingDialog?.dismiss()
            indexingDialog = AlertDialog.Builder(this).setView(panel).setCancelable(false).create()
            indexingDialog?.show()
            indexingDialog?.window?.setBackgroundDrawableResource(android.R.color.transparent)
            indexingDialog?.window?.setLayout((resources.displayMetrics.widthPixels * 0.82f).toInt(), -2)

            val ticker = object : Runnable {
                override fun run() {
                    val elapsedSeconds = ((android.os.SystemClock.elapsedRealtime() - indexingStartedAtMs) / 1000L)
                        .coerceAtLeast(0L)
                    val minutes = elapsedSeconds / 60L
                    val seconds = elapsedSeconds % 60L
                    indexingElapsedText?.text = "Elapsed " +
                        String.format(Locale.ROOT, "%02d:%02d", minutes, seconds)
                    if (indexingElapsedText != null) indexingUiHandler.postDelayed(this, 1000L)
                }
            }
            indexingElapsedTicker = ticker
            indexingUiHandler.post(ticker)
        }
    }

    private fun formatIndexCount(count: Int): String =
        String.format(Locale.ROOT, "%,d", count)

    private fun updateIndexingOverlay(message: String) {
        runOnUiThread { indexingStatusText?.text = message }
    }

    private fun updateIndexingScanProgress(processedFiles: Int) {
        runOnUiThread {
            val processed = processedFiles.coerceAtLeast(0)
            val expected = indexingExpectedFiles
            if (expected > 0) {
                val percent = ((processed.toLong() * 72L) / expected.toLong())
                    .coerceIn(0L, 71L).toInt()
                indexingProgressBar?.isIndeterminate = false
                indexingProgressBar?.progress = percent
                indexingProgressPercent?.text = "$percent%"
                indexingProgressDetails?.text =
                    "${formatIndexCount(processed)} / ~${formatIndexCount(expected)} files"
            } else {
                indexingProgressBar?.isIndeterminate = true
                indexingProgressPercent?.text = "—"
                indexingProgressDetails?.text = "${formatIndexCount(processed)} files discovered"
            }
            indexingStatusText?.text = "Scanning depot files…"
        }
    }

    private fun updateIndexingStage(message: String, percent: Int, details: String? = null) {
        runOnUiThread {
            val value = percent.coerceIn(0, 100)
            indexingProgressBar?.isIndeterminate = false
            indexingProgressBar?.progress = value
            indexingProgressPercent?.text = "$value%"
            if (details != null) indexingProgressDetails?.text = details
            indexingStatusText?.text = message
        }
    }

    private fun updateIndexingCatalogProgress(message: String) {
        val match = Regex("batch\\s+(\\d+)\\s*/\\s*(\\d+)", RegexOption.IGNORE_CASE).find(message)
        val progress = if (match != null) {
            val current = match.groupValues[1].toIntOrNull() ?: 0
            val total = match.groupValues[2].toIntOrNull()?.coerceAtLeast(1) ?: 1
            78 + ((current.toLong() * 16L) / total.toLong()).toInt().coerceIn(0, 16)
        } else {
            78
        }
        updateIndexingStage(message, progress, "Building the vehicle catalogue…")
    }

    private fun dismissIndexingOverlay() {
        runOnUiThread {
            indexingElapsedTicker?.let { indexingUiHandler.removeCallbacks(it) }
            indexingElapsedTicker = null
            indexingUiHandler.removeCallbacksAndMessages(null)
            indexingDialog?.dismiss()
            indexingDialog = null
            indexingStatusText = null
            indexingProgressBar = null
            indexingProgressPercent = null
            indexingProgressDetails = null
            indexingElapsedText = null
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                findViewById<View>(android.R.id.content)?.setRenderEffect(null)
            }
        }
    }

    private fun setIndexButtonsEnabled(enabled: Boolean) {
        if (::indexGameFilesButton.isInitialized) indexGameFilesButton.isEnabled = enabled
        if (::setupIndexButton.isInitialized) setupIndexButton.isEnabled = enabled
        if (::fullReindexButton.isInitialized) fullReindexButton.isEnabled = enabled
        if (::scanNewFilesButton.isInitialized) scanNewFilesButton.isEnabled = enabled
        if (::quickReindexButton.isInitialized) quickReindexButton.isEnabled = enabled
    }

    /** Parses RR3 registries and per-car records during the depot index operation. */
    private fun buildRr3IndexedCarCatalog(
        files: List<GameDataFile>,
        onlyDataPaths: Set<String>? = null,
        previousCars: List<Rr3IndexedCar> = emptyList(),
        onProgress: ((String) -> Unit)? = null
    ): Pair<List<Rr3IndexedCar>, String> {
        fun normalPath(entry: GameDataFile) =
            entry.relativePath.replace('\\', '/').trimStart('/').lowercase(Locale.ROOT)

        // cardesc and carappearances are useful registries, but the native
        // reader can enumerate per-car files without either one. Do not make
        // a missing or unreadable appearance table erase the Car Editor list.
        val cardesc = files.firstOrNull {
            normalPath(it) == "vehicles/data/cardesc.list.nct"
        }
        val appearances = files.firstOrNull {
            normalPath(it) == "vehicles/data/carappearances.appearances.nct"
        }
        val carDataFiles = files.filter { entry ->
            val path = normalPath(entry)
            path.substringBeforeLast('/', "") == "vehicles/data" &&
                Regex("^[0-9]{1,6}_.+\\.bin\\.nct$", RegexOption.IGNORE_CASE)
                    .matches(path.substringAfterLast('/'))
        }.filter { onlyDataPaths == null || normalPath(it) in onlyDataPaths }
            .sortedBy { normalPath(it) }

        if (carDataFiles.isEmpty()) {
            return if (onlyDataPaths != null) {
                previousCars to "No new per-car records were found; the cached car catalogue was retained."
            } else {
                emptyList<Rr3IndexedCar>() to
                    "No per-car .bin.nct files were found directly under vehicles/data."
            }
        }

        val registryEntries = listOfNotNull(cardesc, appearances)
        val registryPaths = registryEntries.map(::normalPath).toTypedArray()
        val registryData = registryEntries.map(::readGameFile)
        val carsByDataFolder = LinkedHashMap<String, Rr3IndexedCar>()
        for (car in previousCars) {
            carsByDataFolder[car.dataFolder.lowercase(Locale.ROOT)] = car
        }

        var missingAppearanceMappings = 0
        var readableRecords = 0
        val batches = carDataFiles.chunked(32)
        for ((batchIndex, batch) in batches.withIndex()) {
            onProgress?.invoke(
                "Car Editor · " + (batch.firstOrNull()?.relativePath ?: "vehicle data") +
                    " · batch " + (batchIndex + 1) + "/" + batches.size
            )
            val paths = ArrayList<String>(registryPaths.size + batch.size)
            val data = ArrayList<ByteArray>(registryData.size + batch.size)
            paths.addAll(registryPaths)
            data.addAll(registryData)
            for (entry in batch) {
                paths.add(normalPath(entry))
                data.add(readGameFile(entry))
            }

            val payload = JSONObject(
                NativeBridge.nativeInspectRr3CarCatalogue(paths.toTypedArray(), data.toTypedArray())
            )
            if (!payload.optBoolean("ok")) {
                throw IllegalStateException(
                    payload.optString(
                        "error",
                        "RR3 could not read car catalogue batch ${batchIndex + 1}."
                    )
                )
            }

            val array = payload.optJSONArray("cars") ?: org.json.JSONArray()
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                if (!item.optBoolean("readable")) continue
                val dataFolder = item.optString("folder").trim()
                if (dataFolder.isBlank() || dataFolder.contains('/') || dataFolder.contains("..")) continue

                val mappedModelFolder = item.optString("modelFolder").trim()
                if (mappedModelFolder.isNotBlank() &&
                    (mappedModelFolder.contains('/') || mappedModelFolder.contains(".."))
                ) continue

                // Car Editor needs the readable data file, not the appearance
                // registry. Keep the record visible when that optional mapping
                // is unavailable; use the data folder as a display/lookup fallback.
                val modelFolder = mappedModelFolder.ifBlank {
                    missingAppearanceMappings++
                    dataFolder
                }
                readableRecords++

                val label = listOf(
                    item.optString("year").trim(),
                    item.optString("make").trim(),
                    item.optString("model").trim()
                ).filter { it.isNotBlank() }.joinToString(" ")
                    .ifBlank { formatLiveryCarName(dataFolder) }

                carsByDataFolder.putIfAbsent(
                    dataFolder.lowercase(Locale.ROOT),
                    Rr3IndexedCar(
                        item.optInt("id"),
                        dataFolder,
                        modelFolder,
                        label,
                        item.optString("make").trim().ifBlank { "Other" },
                        cardesc ?: registryEntries.firstOrNull() ?: batch.first()
                    )
                )
            }
        }

        val sorted = carsByDataFolder.values.sortedWith(
            compareBy<Rr3IndexedCar>({ it.displayName.lowercase(Locale.ROOT) }, { it.id })
        )
        val baseStatus = if (onlyDataPaths == null) {
            "Indexed ${sorted.size} readable RR3 car records from ${carDataFiles.size} source files (${batches.size} batches)."
        } else {
            "Added ${(sorted.size - previousCars.size).coerceAtLeast(0)} new car record(s); catalogue now contains ${sorted.size} cars."
        }
        val mappingNote = if (missingAppearanceMappings > 0) {
            " ${missingAppearanceMappings} record(s) lacked an appearance-to-model mapping; they remain available in Car Editor using their data-folder name."
        } else {
            ""
        }
        val readNote = if (readableRecords == 0 && sorted.isEmpty()) {
            " The files were found, but none of the per-car records passed the native car-data parser."
        } else {
            ""
        }
        return sorted to (baseStatus + mappingNote + readNote)
    }

    private fun indexGameDataFiles() {
        val rootPath = preferences.getString("game_data_root_dir", null)
            ?.takeIf { it.isNotBlank() }
            ?: run {
                setGameDataStatus("Detect the RR3 depot with Root/Shizuku or choose it using Android Files.")
                setIndexButtonsEnabled(false)
                return
            }
        val backend = preferences.getString("game_data_backend", "root") ?: "root"
        if (backend != "root" && backend != "shizuku") {
            setGameDataStatus("This app requires Root or Shizuku. Android Files folder access is no longer supported.")
            setIndexButtonsEnabled(false)
            return
        }
        if (backend == "shizuku" && shizukuStorageService == null) {
            ensureShizukuStorageService { indexGameDataFiles() }
            return
        }
        setIndexButtonsEnabled(false)
        showIndexingOverlay("Scanning depot directory tree…", indexedGameFiles.size)
        setGameDataStatus("Indexing RR3 depot files and Car Editor records…")
        gameFilesContainer.removeAllViews()
        Rr3BackgroundExecutor.execute {
            try {
                val files = if (backend == "saf") {
                    GameDataBrowser.scan(contentResolver, Uri.parse(rootPath)) {
                        updateIndexingScanProgress(it)
                    }
                } else {
                    if (backend == "shizuku") {
                        val service = shizukuStorageService
                            ?: throw IllegalStateException("Shizuku disconnected. Start it again and retry.")
                        val pipe = service.listFiles(rootPath)
                            ?: throw IllegalStateException("Shizuku could not list the RR3 files.")
                        ParcelFileDescriptor.AutoCloseInputStream(pipe).bufferedReader(Charsets.UTF_8).use {
                            GameDataBrowser.fromRootListingLines(
                                rootPath, it.lineSequence(), useShizuku = true,
                                onFileProcessed = { updateIndexingScanProgress(it) }
                            )
                        }
                    } else {
                        rootDepotFiles(rootPath) { updateIndexingScanProgress(it) }
                    }
                }
                updateIndexingStage(
                    "File scan complete", 75,
                    "${formatIndexCount(files.size)} files discovered"
                )
                updateIndexingStage(
                    "Building Car Editor vehicle index…", 76,
                    "${formatIndexCount(files.size)} files scanned"
                )
                val catalogue = try {
                    buildRr3IndexedCarCatalog(files) { updateIndexingCatalogProgress(it) }
                } catch (error: OutOfMemoryError) {
                    emptyList<Rr3IndexedCar>() to
                        "The depot file index completed, but Android ran out of memory while caching the car catalogue. Re-index after closing other apps."
                } catch (error: Exception) {
                    emptyList<Rr3IndexedCar>() to
                        "The depot file index completed, but the car catalogue could not be cached: " +
                        (error.message ?: "Unknown catalogue error.")
                }
                updateIndexingStage(
                    "Saving index cache…", 97,
                    "${formatIndexCount(files.size)} files · ${formatIndexCount(catalogue.first.size)} cars"
                )
                val cacheError = try {
                    saveRr3IndexCache(rootPath, backend, files, catalogue.first, catalogue.second)
                    null
                } catch (error: Exception) {
                    error.message ?: "Could not save the index cache."
                } catch (error: OutOfMemoryError) {
                    "Android ran out of memory while saving the index cache."
                }
                runOnUiThread {
                    indexedGameFiles = files
                    indexedTrackNameCache.clear()
                    indexedTrackInfoCache.clear()
                    trackNameLoadsInProgress.clear()
                    trackMetadataCacheHydrated = false
                    rr3IndexedCars = catalogue.first
                    rr3CarCatalogStatus = catalogue.second
                    carEditorStatus.text = if (rr3IndexedCars.isEmpty()) {
                        "Car catalogue unavailable. ${rr3CarCatalogStatus}"
                    } else {
                        "Indexed ${rr3IndexedCars.size} cars. ${rr3CarCatalogStatus}"
                    }
                    gameFilesSearch.setText("")
                    setGameDataStatus(
                        "Indexed ${files.size} files across the full RR3 .depot. ${catalogue.second}" +
                            if (cacheError == null) "" else " Cache warning: $cacheError"
                    )
                    renderGameFiles()
                    renderLiveryCarChoices()
                                        renderCarEditorIndexedChoices()
                    updateIndexingStage(
                        "Index complete", 100,
                        "${formatIndexCount(files.size)} files indexed"
                    )
                    indexingUiHandler.postDelayed({ dismissIndexingOverlay() }, 400L)
                    setIndexButtonsEnabled(true)
                    preferences.edit().putBoolean("setup_complete", cacheError == null).apply()
                    setupScreen.visibility = if (cacheError == null) View.GONE else View.VISIBLE
                    rootScrollView.visibility = View.VISIBLE
                }
            } catch (e: Exception) {
                runOnUiThread {
                    dismissIndexingOverlay()
                    setGameDataStatus(e.message ?: "Could not index the RR3 .depot.")
                    setIndexButtonsEnabled(true)
                }
            } catch (e: OutOfMemoryError) {
                runOnUiThread {
                    dismissIndexingOverlay()
                    setGameDataStatus("Android ran out of memory while indexing the RR3 .depot. Close other apps and retry.")
                    setIndexButtonsEnabled(true)
                }
            }
        }
    }
    /**
     * Uses Toybox find's native -printf fields for size and path. This avoids
     * spawning a shell/stat process per file while preserving the complete
     * metadata listing used for change detection.
     */
    /**
     * Stream Toybox find output straight into the index parser. The previous
     * implementation first materialised the entire depot listing as one giant
     * String, then split it into another set of strings. On large depots this
     * doubled transient memory use and delayed parsing until find had finished.
     */
    private fun rootDepotFiles(
        rootPath: String,
        onFileProcessed: ((Int) -> Unit)? = null
    ): List<GameDataFile> {
        val command = "find ${shellQuote(rootPath)} -type f -printf '%s\\t%p\\n'"
        val process = ProcessBuilder("su", "-c", command)
            .redirectErrorStream(true)
            .start()
        return try {
            val files = process.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                GameDataBrowser.fromRootListingLines(
                    rootPath, reader.lineSequence(), onFileProcessed = onFileProcessed
                )
            }
            val exitCode = process.waitFor()
            if (exitCode != 0) {
                throw IllegalStateException("Root depot scan failed (exit $exitCode).")
            }
            files
        } catch (error: Exception) {
            process.destroy()
            throw error
        }
    }

    private fun scanNewGameDataFiles() {
        val rootPath = preferences.getString("game_data_root_dir", null)
            ?.takeIf { it.isNotBlank() }
            ?: run {
                settingsIndexStatus.text = "Detect the RR3 depot with Root/Shizuku or choose it using Android Files first."
                return
            }
        if (indexedGameFiles.isEmpty()) {
            settingsIndexStatus.text = "No existing index was found; performing the initial index."
            indexGameDataFiles()
            return
        }
        val backend = preferences.getString("game_data_backend", "root") ?: "root"
        if (backend == "shizuku" && shizukuStorageService == null) {
            ensureShizukuStorageService { scanNewGameDataFiles() }
            return
        }
        if (quickReindexInProgress) return
        quickReindexInProgress = true
        scanNewFilesButton.isEnabled = false
        if (::quickReindexButton.isInitialized) quickReindexButton.isEnabled = false
        if (::fullReindexButton.isInitialized) fullReindexButton.isEnabled = false
        showIndexingOverlay("Quick Re-index · scanning depot changes…", indexedGameFiles.size)
        settingsIndexStatus.text = "Checking depot paths for additions and removals…"
        Rr3BackgroundExecutor.execute {
            try {
                val discovered = if (backend == "saf") {
                    GameDataBrowser.scan(contentResolver, Uri.parse(rootPath)) {
                        updateIndexingScanProgress(it)
                    }
                } else {
                    if (backend == "shizuku") {
                        val service = shizukuStorageService
                            ?: throw IllegalStateException("Shizuku disconnected. Start it again and retry.")
                        val pipe = service.listFiles(rootPath)
                            ?: throw IllegalStateException("Shizuku could not list the RR3 files.")
                        ParcelFileDescriptor.AutoCloseInputStream(pipe).bufferedReader(Charsets.UTF_8).use {
                            GameDataBrowser.fromRootListingLines(
                                rootPath, it.lineSequence(), useShizuku = true,
                                onFileProcessed = { updateIndexingScanProgress(it) }
                            )
                        }
                    } else {
                        rootDepotFiles(rootPath) { updateIndexingScanProgress(it) }
                    }
                }
                if (discovered.isEmpty()) {
                    throw IllegalStateException(
                        "The depot scan returned no files. The existing index was kept; check storage permissions and the selected .depot folder."
                    )
                }
                updateIndexingStage(
                    "Comparing the scan with the existing index…", 76,
                    "${formatIndexCount(discovered.size)} files scanned"
                )
                fun normalizedPath(entry: GameDataFile): String =
                    entry.relativePath.replace('\\', '/').trimStart('/').lowercase(Locale.ROOT)

                // Pre-size the lookup table and avoid building two associateBy()
                // maps plus a separately sorted copy of the complete depot list.
                // Large RR3 depots can contain hundreds of thousands of entries.
                val previousByPath = HashMap<String, GameDataFile>(
                    (indexedGameFiles.size * 4 / 3) + 1
                )
                for (entry in indexedGameFiles) previousByPath[normalizedPath(entry)] = entry
                val discoveredByPath = HashMap<String, GameDataFile>(
                    (discovered.size * 4 / 3) + 1
                )
                val newFiles = ArrayList<GameDataFile>()
                var refreshedMetadataCount = 0
                for (entry in discovered) {
                    val key = normalizedPath(entry)
                    discoveredByPath[key] = entry
                    val previous = previousByPath[key]
                    if (previous == null) newFiles.add(entry)
                    else if (previous.sizeBytes != entry.sizeBytes) refreshedMetadataCount++
                }
                val removedFiles = ArrayList<GameDataFile>()
                for (entry in indexedGameFiles) {
                    if (!discoveredByPath.containsKey(normalizedPath(entry))) removedFiles.add(entry)
                }
                // Preserve the scanner's traversal order; the UI's search and
                // folder grouping do not require a global O(n log n) sort.
                val merged = discovered
                val modifiedVehicleFiles = indexedGameFiles.any { old ->
                    val key = normalizedPath(old)
                    val current = discoveredByPath[key]
                    key.startsWith("vehicles/") && current != null && current.sizeBytes != old.sizeBytes
                }
                val vehiclePathsChanged = modifiedVehicleFiles || (newFiles + removedFiles).any {
                    normalizedPath(it).startsWith("vehicles/")
                }
                updateIndexingStage(
                    "Depot comparison complete", 84,
                    "${formatIndexCount(discovered.size)} files · ${newFiles.size} added · ${removedFiles.size} removed"
                )
                updateIndexingStage("Updating Car Editor vehicle index…", 85)
                val catalogue = if (vehiclePathsChanged || rr3IndexedCars.isEmpty()) {
                    buildRr3IndexedCarCatalog(
                        merged,
                        onlyDataPaths = null,
                        previousCars = emptyList()
                    ) { updateIndexingCatalogProgress(it) }
                } else {
                    updateIndexingStage("Car catalogue unchanged", 94)
                    rr3IndexedCars to rr3CarCatalogStatus
                }
                updateIndexingStage(
                    "Saving index cache…", 97,
                    "${formatIndexCount(merged.size)} files · ${formatIndexCount(catalogue.first.size)} cars"
                )
                saveRr3IndexCache(rootPath, backend, merged, catalogue.first, catalogue.second)
                runOnUiThread {
                    indexedGameFiles = merged
                    indexedTrackNameCache.clear()
                    indexedTrackInfoCache.clear()
                    trackNameLoadsInProgress.clear()
                    trackMetadataCacheHydrated = false
                    rr3IndexedCars = catalogue.first
                    rr3CarCatalogStatus = catalogue.second
                    renderGameFiles()
                    renderLiveryCarChoices()
                                        renderCarEditorIndexedChoices()
                    expandedGameDataFolders.retainAll(
                        merged.asSequence().flatMap { entry ->
                            val parts = normalizedPath(entry).split('/').dropLast(1)
                            (1..parts.size).map { count -> parts.take(count).joinToString("/") }
                        }.toSet()
                    )
                    settingsIndexStatus.text =
                        "Quick re-index complete: " + newFiles.size + " added · " + removedFiles.size +
                            " removed · " + refreshedMetadataCount + " size record(s) refreshed. " + catalogue.second
                    updateIndexingStage(
                        "Quick Re-index complete", 100,
                        "${formatIndexCount(merged.size)} files indexed"
                    )
                    gameFilesStatus.text =
                        "Indexed " + indexedGameFiles.size + " files across the full RR3 .depot. " +
                            newFiles.size + " added, " + removedFiles.size + " removed. " + rr3CarCatalogStatus
                    indexingUiHandler.postDelayed({ dismissIndexingOverlay() }, 400L)
                    scanNewFilesButton.isEnabled = true
                    if (::quickReindexButton.isInitialized) quickReindexButton.isEnabled = true
                    if (::fullReindexButton.isInitialized) fullReindexButton.isEnabled = true
                    quickReindexInProgress = false
                }
            } catch (error: Exception) {
                runOnUiThread {
                    dismissIndexingOverlay()
                    settingsIndexStatus.text = error.message ?: "Could not scan for new files."
                    scanNewFilesButton.isEnabled = true
                    if (::quickReindexButton.isInitialized) quickReindexButton.isEnabled = true
                    if (::fullReindexButton.isInitialized) fullReindexButton.isEnabled = true
                    quickReindexInProgress = false
                }
            } catch (error: OutOfMemoryError) {
                runOnUiThread {
                    dismissIndexingOverlay()
                    settingsIndexStatus.text = "Android ran out of memory while scanning the depot."
                    scanNewFilesButton.isEnabled = true
                    if (::quickReindexButton.isInitialized) quickReindexButton.isEnabled = true
                    if (::fullReindexButton.isInitialized) fullReindexButton.isEnabled = true
                    quickReindexInProgress = false
                }
            }
        }
    }

    private fun ensureShizukuStorageService(onReady: () -> Unit) {
        if (shizukuStorageService != null) { onReady(); return }
        pendingShizukuAction = onReady
        if (!Shizuku.pingBinder()) {
            pendingShizukuAction = null
            AlertDialog.Builder(this)
                .setTitle("Shizuku is not running")
                .setMessage("Install Shizuku, then start it using Wireless Debugging in Developer Options. This works on Android 11+ without a computer or root. Shizuku must be restarted after a reboot.")
                .setPositiveButton("Shizuku setup") { _, _ ->
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/guide/setup/")))
                }.setNegativeButton("Cancel", null).show()
            setGameDataStatus("Shizuku is not running. Start it through Wireless Debugging, then retry.")
            return
        }
        if (Shizuku.isPreV11()) {
            pendingShizukuAction = null
            setGameDataStatus("This Shizuku version is too old. Update Shizuku and retry.")
            return
        }
        try {
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                Shizuku.requestPermission(shizukuPermissionRequestCode)
                setGameDataStatus("Waiting for Shizuku permission…")
                return
            }
            bindShizukuStorageService()
        } catch (e: Exception) {
            pendingShizukuAction = null
            setGameDataStatus(e.message ?: "Could not connect to Shizuku.")
        }
    }
    private fun bindShizukuStorageService() {
        if (shizukuStorageService != null) {
            val ready = pendingShizukuAction
            pendingShizukuAction = null
            ready?.invoke()
            return
        }
        if (shizukuBindPending) return
        try {
            shizukuBindPending = true
            Shizuku.bindUserService(shizukuServiceArgs, shizukuServiceConnection)
            setGameDataStatus("Connecting to Shizuku's storage service…")
        } catch (e: Exception) {
            shizukuBindPending = false
            pendingShizukuAction = null
            setGameDataStatus(e.message ?: "Could not bind the Shizuku storage service.")
        }
    }
    private fun locateShizukuGameDataFolder() {
        setGameDataStatus("Checking Shizuku and locating the installed RR3 folder…")
        ensureShizukuStorageService {
            val service = shizukuStorageService ?: return@ensureShizukuStorageService
            Rr3BackgroundExecutor.execute {
                try {
                    val uid = service.getUid()
                    if (uid != 0 && uid != 2000) {
                        throw IllegalStateException("Shizuku's service is running with an unexpected UID ($uid). Restart Shizuku using its Wireless Debugging method and retry.")
                    }
                    val found = service.findRr3Depot()?.trim()?.takeIf { it.isNotEmpty() }
                        ?: throw IllegalStateException("Shizuku can run, but no populated RR3 files/.depot folder was found under Android/data.")
                    runOnUiThread {
                        preferences.edit()
                            .putString("game_data_root_dir", found)
                            .putString("game_data_backend", "shizuku")
                            .remove("game_data_tree")
                            .putBoolean("setup_complete", false)
                            .apply()
                        rr3IndexCacheFile.delete()
                        gameDataValue.text = found
                        if (::setupIndexButton.isInitialized) setupIndexButton.isEnabled = true
                        preferences.edit().putBoolean("setup_complete", false).apply()
                        indexedGameFiles = emptyList()
                        gameFilesContainer.removeAllViews()
                        setGameDataStatus("Found RR3 .depot using Shizuku (UID $uid): $found. Step 2 is ready.")
                    }
                } catch (e: Exception) {
                    runOnUiThread { setGameDataStatus(e.message ?: "Shizuku could not access the RR3 game folder.") }
                }
            }
        }
    }
    private fun locateRootGameDataFolder() {
        locateRootGameDataButton.isEnabled = false
        setGameDataStatus("Requesting root and locating the RR3 .depot folder…")
        Rr3BackgroundExecutor.execute {
            try {
                val uid = runRootCommand("id -u").substringAfterLast('\n').trim()
                if (uid != "0") {
                    throw IllegalStateException(
                        "Root access was not granted. Grant this app Superuser access, then retry."
                    )
                }
                val userId = android.os.Process.myUid() / 100000
                val packageNames = listOf(
                    "com.ea.games.r3_row",
                    "com.ea.games.r3_na",
                    "com.ea.games.r3_cn"
                )
                // Restore the first detector's strongest clue: the RR3 save
                // folder and depot are siblings under the same files/ folder.
                val saveRoot = preferences.getString("save_root_dir", null)
                val inferredDepot = saveRoot
                    ?.trimEnd('/')
                    ?.substringBeforeLast('/', missingDelimiterValue = "")
                    ?.takeIf { it.isNotBlank() }
                    ?.let { "$it/.depot" }
                // RR3 has used both the private app-data location and the
                // external Android/data location. Root can inspect either.
                // Keep the private paths first because the earlier working
                // detector relied on these on devices with private depots.
                val candidates = buildList {
                    inferredDepot?.let { add(it) }
                    for (packageName in packageNames) {
                        add("/data/user/$userId/$packageName/files/.depot")
                        add("/data/user/0/$packageName/files/.depot")
                        add("/data/data/$packageName/files/.depot")
                        add("/data/user_de/$userId/$packageName/files/.depot")
                        add("/storage/emulated/$userId/Android/data/$packageName/files/.depot")
                        add("/data/media/$userId/Android/data/$packageName/files/.depot")
                        add("/storage/emulated/0/Android/data/$packageName/files/.depot")
                        add("/data/media/0/Android/data/$packageName/files/.depot")
                    }
                }.distinct()
                // Match the first working version's behaviour for known
                // RR3 paths: the directory check itself is enough. Some game
                // versions have a delayed/partially populated depot at startup.
                var found = candidates.firstOrNull { candidate ->
                    runRootCommand(
                        "if [ -d ${shellQuote(candidate)} ]; then printf yes; fi"
                    ).substringAfterLast('\n').trim() == "yes"
                }
                // Final fallback for non-standard RR3 package IDs and storage
                // layouts. Search the usual external roots without assuming
                // the application ID.
                if (found == null) {
                    val storageRoots = linkedSetOf<String>().apply {
                        add("/storage/emulated/0")
                        add("/data/media/0")
                        add("/storage/emulated/$userId")
                        add("/data/media/$userId")
                        add("/mnt/user/$userId/primary")
                        val ownExternalSuffix = "/Android/data/" + packageName + "/files"
                        getExternalFilesDirs(null).filterNotNull().forEach { directory ->
                            val absolutePath = directory.absolutePath
                            if (absolutePath.endsWith(ownExternalSuffix)) {
                                add(absolutePath.removeSuffix(ownExternalSuffix))
                            }
                        }
                    }
                    val checks = storageRoots.joinToString("\n") { root ->
                        val dataRoot = shellQuote(root.trimEnd('/') + "/Android/data")
                        "data_root=$dataRoot; " +
                            "if [ -d \"\$data_root\" ]; then " +
                            "for package_dir in \"\$data_root\"/*; do " +
                            "[ -d \"\$package_dir\" ] || continue; " +
                            "depot=\"\$package_dir/files/.depot\"; " +
                            "if [ -d \"\$depot\" ]; then " +
                            "first_file=\$(find \"\$depot\" -type f -print -quit 2>/dev/null); " +
                            "if [ -n \"\$first_file\" ]; then " +
                            "printf 'FOUND|%s\\n' \"\$depot\"; exit 0; fi; fi; done; fi"
                    }
                    val scanOutput = runRootCommand("$checks\nexit 0")
                    found = scanOutput.lineSequence()
                        .firstOrNull { it.startsWith("FOUND|") }
                        ?.substringAfter("FOUND|")
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                }
                if (found.isNullOrBlank()) {
                    throw IllegalStateException(
                        "Root access works, but no populated RR3 .depot folder was found. " +
                            "Checked the saved RR3 location, private /data/user and /data/data paths, " +
                            "and external Android/data package folders."
                    )
                }
                preferences.edit()
                    .putString("game_data_root_dir", found)
                    .putString("game_data_backend", "root")
                    .remove("game_data_tree")
                    .putBoolean("setup_complete", false)
                    .apply()
                rr3IndexCacheFile.delete()
                runOnUiThread {
                    gameDataValue.text = found
                    if (::setupIndexButton.isInitialized) setupIndexButton.isEnabled = true
                    preferences.edit().putBoolean("setup_complete", false).apply()
                    indexedGameFiles = emptyList()
                    gameFilesContainer.removeAllViews()
                    setGameDataStatus("Found populated RR3 .depot: " + found + ". Step 2 is ready.")
                }
            } catch (e: Exception) {
                runOnUiThread {
                    setGameDataStatus(e.message ?: "Could not detect RR3 .depot with root.")
                }
            } finally {
                runOnUiThread { locateRootGameDataButton.isEnabled = true }
            }
        }
    }
    private fun renderGameFiles() {
        if (!::gameFilesContainer.isInitialized) return
        restoreStagedLiveryChangesIfNeeded()
        if (::careerIndexedFilesContainer.isInitialized) {
            renderCareerIndexedChoices()
            ensureCareerDetailsLoaded()
        }
        if (::trackIndexedFilesContainer.isInitialized) renderTrackIndexedChoices()
        gameFilesContainer.removeAllViews()
        if (indexedGameFiles.isEmpty()) {
            gameFilesContainer.addView(text("No indexed files yet.", 12, UiPalette.textSubtle), matchWrap())
            return
        }
        val query = gameFilesSearch.text.toString().trim().lowercase(Locale.ROOT)
        val matches = indexedGameFiles.filter {
            query.isEmpty() || it.relativePath.lowercase(Locale.ROOT).contains(query)
        }
        val displayedMatches = matches.take(gameFilesDisplayLimit.coerceAtLeast(1))
        if (matches.isEmpty()) {
            gameFilesContainer.addView(text("No matching RR3 files.", 12, UiPalette.textSubtle), matchWrap())
            gameFilesStatus.text = "No files match the current search."
            return
        }
        // The full depot remains searchable, but only one bounded page of files
        // is materialised into a directory tree and Android Views at a time.
        val root = GameDataTreeNode("", "")
        for (entry in displayedMatches) {
            val parts = entry.relativePath.replace('\\', '/').split('/').filter { it.isNotBlank() }
            var node = root
            var pathSoFar = ""
            for ((index, part) in parts.withIndex()) {
                pathSoFar = if (pathSoFar.isEmpty()) part else "$pathSoFar/$part"
                val isFile = index == parts.lastIndex
                val child = node.children.getOrPut(part) {
                    GameDataTreeNode(part, pathSoFar, if (isFile) entry else null)
                }
                node = child
            }
        }
        fun addNode(parent: LinearLayout, node: GameDataTreeNode, depth: Int) {
            val entry = node.file
            if (entry == null) {
                val expanded = query.isNotEmpty() || node.relativePath in expandedGameDataFolders
                val folderRow = text(
                    (if (expanded) "▾  " else "▸  ") + node.name + "  ·  " + node.children.size,
                    13, UiPalette.text, bold = true
                ).apply {
                    setPadding(dp(11 + depth * 16), dp(10), dp(10), dp(10))
                    background = rounded(UiPalette.surface, dp(9).toFloat())
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        if (expandedGameDataFolders.contains(node.relativePath)) {
                            expandedGameDataFolders.remove(node.relativePath)
                        } else {
                            expandedGameDataFolders.add(node.relativePath)
                        }
                        renderGameFiles()
                    }
                }
                parent.addView(folderRow, matchWrap(bottom = 5))
                if (expanded) {
                    val children = node.children.values.sortedWith(
                        compareBy<GameDataTreeNode>({ it.file != null }, { it.name.lowercase(Locale.ROOT) })
                    )
                    for (child in children) addNode(parent, child, depth + 1)
                }
            } else {
                val fileRow = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(11 + depth * 16), dp(8), dp(10), dp(8))
                    background = rounded(UiPalette.background, dp(9).toFloat())
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { showGameFileActions(entry) }
                }
                parent.addView(fileRow, matchWrap(bottom = 4))
                fileRow.addView(text("📄  " + entry.name, 12, UiPalette.text, bold = true), matchWrap())
                val size = if (entry.sizeBytes >= 0) "  ·  " + entry.sizeBytes + " bytes" else ""
                fileRow.addView(text(entry.relativePath + size, 10, UiPalette.textSecondary), matchWrap(top = 2))
            }
        }
        for (child in root.children.values.sortedWith(
            compareBy<GameDataTreeNode>({ it.file != null }, { it.name.lowercase(Locale.ROOT) })
        )) {
            addNode(gameFilesContainer, child, 0)
        }

        val remaining = (matches.size - displayedMatches.size).coerceAtLeast(0)
        if (remaining > 0) {
            gameFilesContainer.addView(
                actionButton(
                    "Load next " + minOf(300, remaining) + " files · " + remaining + " remaining"
                ) {
                    gameFilesDisplayLimit += 300
                    renderGameFiles()
                },
                matchWrap(top = 8, bottom = 6)
            )
        }
        gameFilesStatus.text = buildString {
            append("Showing ")
            append(displayedMatches.size)
            append(" of ")
            append(matches.size)
            append(" indexed file(s)")
            if (query.isNotEmpty()) append(" matching “").append(gameFilesSearch.text).append("”")
            if (remaining > 0) append(". Load more to browse the rest.")
            if (query.isNotEmpty()) append(". Matching folders are expanded.")
            else append(". Folders open on demand.")
        }
        homeRefreshAction?.invoke()
    }
    /** Returns assets from the app-wide depot index; tabs must not rescan the game folder. */
    private fun scanLiveryCarAssets(liveryEntry: GameDataFile, carFolder: String): List<GameDataFile> {
        val prefix = "vehicles/" + carFolder.trim('/', '\\') + "/"
        val assets = indexedGameFiles.filter { entry ->
            entry.relativePath.replace('\\', '/').trimStart('/')
                .startsWith(prefix, ignoreCase = true)
        }.sortedBy { it.relativePath.lowercase(Locale.ROOT) }
        if (assets.isEmpty()) {
            throw IllegalStateException(
                "No indexed assets were found under vehicles/$carFolder. " +
                    "Return to Index and run Index all RR3 game assets."
            )
        }
        return assets
    }
    private fun inferLegacyCarBrand(displayName: String, modelFolder: String): String {
        val cleaned = displayName.trim().replace(Regex("^[0-9]{4}\\s+"), "")
        val folderLabel = formatLiveryCarName(
            modelFolder.trim().replace(Regex("^[0-9]{4}_"), "")
        )
        val candidates = listOf(cleaned, folderLabel).filter { it.isNotBlank() }
        val knownMultiWordMakes = listOf(
            "Aston Martin", "Alfa Romeo", "Mercedes-AMG", "Mercedes Benz",
            "Land Rover", "Rolls-Royce", "Lamborghini Squadra Corse"
        )
        for (candidate in candidates) {
            knownMultiWordMakes.firstOrNull { candidate.startsWith(it, ignoreCase = true) }?.let {
                return it
            }
        }
        val first = candidates.firstOrNull()?.substringBefore(' ')?.trim()
        return first?.takeIf { it.isNotBlank() } ?: "Other"
    }
    private fun formatLiveryCarName(carName: String): String =
        carName.split('_').filter { it.isNotBlank() }.joinToString(" ") { part ->
            when (part.lowercase(Locale.ROOT)) {
                "f1" -> "F1"
                "f2" -> "F2"
                "f3" -> "F3"
                "gt3" -> "GT3"
                "gt4" -> "GT4"
                "gt500" -> "GT500"
                "gtr" -> "GTR"
                else -> if (part.matches(Regex("[a-zA-Z]{1,4}[0-9]+"))) {
                    part.uppercase(Locale.ROOT)
                } else {
                    part.replaceFirstChar { it.uppercase(Locale.ROOT) }
                }
            }
        }
    /** The catalogue is populated only by indexGameDataFiles(); this method never reads depot files. */
    private fun renderSelectedLiveryDecodedData() {
        if (!::liveryDecodedContainer.isInitialized) return
        liveryDecodedContainer.removeAllViews()
        val payload = selectedLiveryPayload
        if (payload == null) {
            liveryDecodedContainer.addView(
                text(
                    "Select a car in Cars, or load a .bin.nct file in Manual, then return here to inspect its decoded data.",
                    12, UiPalette.textMuted
                ),
                matchWrap()
            )
            return
        }
        fun addDetail(parent: LinearLayout, label: String, value: String) {
            parent.addView(
                text(label, 10, UiPalette.accent, bold = true),
                matchWrap(top = 9)
            )
            parent.addView(
                text(value.ifBlank { "—" }, 12, UiPalette.text).apply {
                    setTextIsSelectable(true)
                },
                matchWrap(top = 2)
            )
        }
        fun stringValue(item: JSONObject, key: String): String {
            return if (item.has(key) && !item.isNull(key)) item.optString(key).trim() else ""
        }
        val title = selectedLiverySourceName.ifBlank { "Livery NCT" }
        liveryDecodedContainer.addView(
            text(title, 15, UiPalette.text, bold = true),
            matchWrap(bottom = 4)
        )
        addDetail(liveryDecodedContainer, "INTERNAL CAR IDENTIFIER", payload.optString("car"))
        addDetail(liveryDecodedContainer, "SOURCE FILE", title)
        addDetail(liveryDecodedContainer, "ENCRYPTED FILE SIZE", "$selectedLiverySourceSize bytes")
        val liveries = payload.optJSONArray("liveries")
        val count = liveries?.length() ?: 0
        addDetail(
            liveryDecodedContainer,
            "PARSED LIVERY RECORDS",
            payload.optInt("count", count).toString()
        )
        if (count == 0) {
            liveryDecodedContainer.addView(
                text("The parser decoded the container but found no livery records.", 12, UiPalette.accent),
                matchWrap(top = 12)
            )
        }
        for (index in 0 until count) {
            val item = liveries?.optJSONObject(index) ?: continue
            val red = item.optInt("red").coerceIn(0, 255)
            val green = item.optInt("green").coerceIn(0, 255)
            val blue = item.optInt("blue").coerceIn(0, 255)
            val hex = String.format(Locale.ROOT, "#%02X%02X%02X", red, green, blue)
            val record = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(12))
                background = rounded(UiPalette.background, dp(10).toFloat())
            }
            liveryDecodedContainer.addView(record, matchWrap(top = 12))
            record.addView(
                text(
                    "RECORD ${index + 1} · " +
                        stringValue(item, "display").ifBlank { stringValue(item, "file").ifBlank { "Unnamed" } },
                    13, UiPalette.text, bold = true
                ),
                matchWrap(bottom = 3)
            )
            for ((key, label) in listOf(
                "file" to "INTERNAL FILE",
                "display" to "DISPLAY NAME",
                "texture" to "TEXTURE OVERRIDE",
                "swatch" to "SWATCH PATH",
                "logo" to "LOGO PATH",
                "flag" to "FLAG VALUE",
                "arms" to "ARMS TEXTURE",
                "driver" to "DRIVER TEXTURE"
            )) {
                val value = if (key == "flag") item.optInt(key).toString() else stringValue(item, key)
                addDetail(record, label, value)
            }
            addDetail(record, "BUTTON COLOUR · RGB", "$red, $green, $blue")
            addDetail(record, "BUTTON COLOUR · HEX", hex)
            val overrides = item.optJSONArray("overrides")
            record.addView(
                text(
                    "TEXTURE OVERRIDES · ${overrides?.length() ?: 0}",
                    10, UiPalette.accent, bold = true
                ),
                matchWrap(top = 12, bottom = 4)
            )
            if (overrides == null || overrides.length() == 0) {
                record.addView(text("None parsed", 11, UiPalette.textSecondary), matchWrap())
            } else {
                for (overrideIndex in 0 until overrides.length()) {
                    val override = overrides.optJSONObject(overrideIndex) ?: continue
                    record.addView(
                        text(
                            "Slot ${override.optInt("slot")}  →  " + stringValue(override, "path"),
                            11, UiPalette.text
                        ).apply { setTextIsSelectable(true) },
                        matchWrap(top = 3)
                    )
                }
            }
            val materials = item.optJSONArray("materials")
            record.addView(
                text(
                    "MESH / MATERIAL ASSIGNMENTS · ${materials?.length() ?: 0}",
                    10, UiPalette.accent, bold = true
                ),
                matchWrap(top = 12, bottom = 4)
            )
            if (materials == null || materials.length() == 0) {
                record.addView(text("None parsed", 11, UiPalette.textSecondary), matchWrap())
            } else {
                for (materialIndex in 0 until materials.length()) {
                    val material = materials.optJSONObject(materialIndex) ?: continue
                    record.addView(
                        text(
                            "Mesh ${material.optInt("mesh")}  →  material ${material.optInt("material")}",
                            11, UiPalette.text
                        ).apply { setTextIsSelectable(true) },
                        matchWrap(top = 3)
                    )
                }
            }
        }
        liveryDecodedContainer.addView(
            text("RAW PARSER OUTPUT · JSON", 11, UiPalette.accent, bold = true),
            matchWrap(top = 18, bottom = 6)
        )
        liveryDecodedContainer.addView(
            text(payload.toString(2), 10, UiPalette.text).apply {
                typeface = Typeface.MONOSPACE
                setTextIsSelectable(true)
            },
            matchWrap()
        )
    }
    private fun renderLiveryCarChoices() {
        if (!::liveryCarListContainer.isInitialized) return
        liveryCarListContainer.removeAllViews()
        val marker = "vehicles/data/liveries/"
        val entries = indexedGameFiles.mapNotNull { entry ->
            val path = entry.relativePath.replace('\\', '/')
            if (!path.startsWith(marker, ignoreCase = true) ||
                !path.endsWith(".liveries.bin.nct", ignoreCase = true)) return@mapNotNull null
            val carFolder = path.substringAfter(marker)
                .removeSuffixIgnoreCaseLocal(".liveries.bin.nct")
            if (carFolder.isBlank() || carFolder.equals("default", ignoreCase = true) ||
                carFolder.contains('/')) return@mapNotNull null
            val yearPart = carFolder.substringBefore('_', "")
            val year = if (yearPart.matches(Regex("[0-9]{4}"))) yearPart else "Other"
            val carName = if (year == "Other") carFolder else carFolder.substringAfter('_')
            Triple(entry, year, carName)
        }.sortedWith(compareBy({ it.second }, { it.third.lowercase(Locale.ROOT) }))
        if (entries.isEmpty()) {
            liveryStatus.text = if (indexedGameFiles.isEmpty()) {
                "Index the RR3 .depot in Index first."
            } else {
                "No car livery lists were found in the indexed depot (the generic default list is hidden)."
            }
            liveryCarListContainer.addView(
                text("No selectable cars yet.", 12, UiPalette.textSubtle),
                matchWrap()
            )
            return
        }
        liveryStatus.text = "Found ${entries.size} car livery list(s). Expand a brand, then select a car."
        val choices = entries.map { (entry, _, carName) ->
            val carFolder = entry.relativePath.replace('\\', '/')
                .substringAfter(marker)
                .removeSuffixIgnoreCaseLocal(".liveries.bin.nct")
            val catalogueCar = rr3IndexedCars.firstOrNull {
                it.dataFolder.equals(carFolder, ignoreCase = true)
            }
            LiveryCarChoice(
                entry = entry,
                carFolder = carFolder,
                displayName = catalogueCar?.displayName?.ifBlank { formatLiveryCarName(carName) }
                    ?: formatLiveryCarName(carName),
                brand = catalogueCar?.brand?.takeIf { it.isNotBlank() && it != "Other" }
                    ?: inferLegacyCarBrand(catalogueCar?.displayName.orEmpty(), carFolder)
            )
        }
        for ((brand, cars) in choices.groupBy { it.brand }
            .toSortedMap(compareBy<String> { it.lowercase(Locale.ROOT) })) {
            val expanded = brand in expandedLiveryBrands
            val brandRow = text(
                (if (expanded) "▾  " else "▸  ") + brand + "  ·  " + cars.size + " car(s)",
                14, UiPalette.text, bold = true
            ).apply {
                setPadding(dp(12), dp(12), dp(10), dp(12))
                background = rounded(UiPalette.surface, dp(9).toFloat())
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    if (brand in expandedLiveryBrands) expandedLiveryBrands.remove(brand)
                    else expandedLiveryBrands.add(brand)
                    renderLiveryCarChoices()
                }
            }
            liveryCarListContainer.addView(brandRow, matchWrap(bottom = 5))
            if (!expanded) continue
            for (choice in cars.sortedBy { it.displayName.lowercase(Locale.ROOT) }) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    background = rounded(UiPalette.background, dp(9).toFloat())
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { loadLiverySlots(choice.entry) }
                }
                liveryCarListContainer.addView(row, matchWrap(bottom = 5))
                row.addView(text(choice.displayName, 13, UiPalette.text, bold = true), matchWrap())
                row.addView(text(choice.carFolder, 10, UiPalette.textSecondary), matchWrap(top = 2))
            }
        }
    }
    private fun loadLiverySlots(
        entry: GameDataFile,
        target: LinearLayout = liverySlotsContainer
    ) {
        if (stagedLiveryDepotUpdates.isNotEmpty() &&
            !selectedLiveryEntry?.relativePath.equals(entry.relativePath, ignoreCase = true)
        ) {
            liveryStatus.text = "Save or discard the staged livery changes before switching to another car."
            return
        }
        val marker = "vehicles/data/liveries/"
        val path = entry.relativePath.replace('\\', '/')
        if (!path.startsWith(marker, ignoreCase = true) ||
            !path.endsWith(".liveries.bin.nct", ignoreCase = true)) {
            liveryStatus.text = "Choose an existing car's .liveries.bin.nct file."
            return
        }
        val carFolder = path.substring(marker.length)
            .removeSuffixIgnoreCaseLocal(".liveries.bin.nct")
            .trim()
        if (carFolder.isBlank() || carFolder.contains('/') || carFolder.contains("..")) {
            liveryStatus.text = "Could not identify the car folder from this livery list."
            return
        }
        selectedLiveryEntry = null
        selectedLiveryCarFolder = ""
        selectedLiveryBytes = null
        selectedLiveryOriginalBytes = null
        selectedLiveryArray = null
        selectedLiveryPayload = null
        selectedLiverySourceName = ""
        selectedLiverySourceSize = 0L
        target.removeAllViews()
        liveryStatus.text = "Reading existing livery slots for $carFolder…"
        Rr3BackgroundExecutor.execute {
            try {
                val liveryBytes = readGameFile(entry)
                val payload = JSONObject(NativeBridge.nativeInspectRr3Liveries(liveryBytes))
                if (!payload.optBoolean("ok")) {
                    throw IllegalStateException(payload.optString("error", "Could not read this car's livery list."))
                }
                val liveryArray = payload.optJSONArray("liveries")
                    ?: throw IllegalStateException("The livery list contains no readable entries.")
                runOnUiThread {
                    selectedLiveryEntry = entry
                    selectedLiveryCarFolder = carFolder
                    selectedLiveryBytes = liveryBytes
                    selectedLiveryOriginalBytes = liveryBytes.copyOf()
                    selectedLiveryArray = liveryArray
                    selectedLiveryPayload = payload
                    selectedLiverySourceName = entry.name
                    selectedLiverySourceSize = liveryBytes.size.toLong()
                    liveryStatus.text = "Loaded $carFolder. ${liveryArray.length()} existing slot(s)."
                    renderLiverySlots(carFolder, liveryArray, target, allowAdd = true)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    liveryStatus.text = e.message ?: "Could not inspect this car's livery slots."
                }
            } catch (e: OutOfMemoryError) {
                runOnUiThread {
                    liveryStatus.text = "Android ran out of memory while reading the livery list."
                }
            }
        }
    }
    private fun renderLiverySlots(
        carFolder: String,
        liveryArray: org.json.JSONArray,
        target: LinearLayout = liverySlotsContainer,
        allowAdd: Boolean = true
    ) {
        target.removeAllViews()
        target.addView(
            text("$carFolder · ${liveryArray.length()} existing slot(s)", 16, UiPalette.text, bold = true),
            matchWrap(bottom = 9)
        )
        val hasUnexportedChanges = selectedLiveryOriginalBytes?.let { original ->
            selectedLiveryBytes?.let { current -> !original.contentEquals(current) }
        } == true
        if (hasUnexportedChanges) {
            target.addView(
                text(
                    if (selectedLiveryEntry != null && indexedGameFiles.any {
                            it.relativePath.equals(selectedLiveryEntry?.relativePath, ignoreCase = true)
                        }) {
                        "Changes staged in this session · press Save all livery changes to apply them to the depot."
                    } else {
                        "Modified in this session · an updated export is ready. The original file has not been changed."
                    },
                    11,
                    UiPalette.primary
                ),
                matchWrap(bottom = 9)
            )
        }
        if (liveryArray.length() == 0) {
            target.addView(
                text("This car has no readable livery entries to use as a template.", 12, UiPalette.textMuted),
                matchWrap()
            )
            return
        }
        for (i in 0 until liveryArray.length()) {
            val item = liveryArray.optJSONObject(i) ?: continue
            val display = item.optString("display")
                .ifBlank { item.optString("file").ifBlank { "Livery ${i + 1}" } }
            val fileName = item.optString("file")
            val texture = item.optString("texture")
            val swatch = item.optString("swatch")
            val driver = item.optString("driver")
            val details = listOf(
                fileName,
                texture,
                if (driver.isNotBlank()) "Driver suit texture: $driver" else "",
                if (swatch.isNotBlank()) "Swatch: $swatch" else ""
            ).filter { it.isNotBlank() }.distinct()
            val slot = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = rounded(UiPalette.background, dp(10).toFloat())
            }
            target.addView(slot, matchWrap(bottom = 6))
            slot.addView(
                text("Slot ${i + 1}  ·  $display", 13, UiPalette.text, bold = true),
                matchWrap()
            )
            if (details.isNotEmpty()) {
                slot.addView(
                    text(details.joinToString("  ·  "), 11, UiPalette.textSecondary),
                    matchWrap(top = 3)
                )
            }
            if (allowAdd) {
                val actions = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                actions.addView(
                    actionButton("Edit entry") { showEditLiveryEntryDialog(i, target) },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(6)
                    }
                )
                val replaceButton = actionButton("Replace preview image") {
                    chooseLiverySwatchImage(i, target)
                }
                replaceButton.isEnabled = swatch.isNotBlank()
                actions.addView(
                    replaceButton,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                )
                target.addView(actions, matchWrap(top = 7))
            }
        }
        if (allowAdd) {
            val addStatus = text(
                "Ready to prepare a new livery slot.",
                11,
                UiPalette.textMuted
            )
            target.addView(addStatus, matchWrap(top = 8))
            target.addView(
                actionButton("Add a new livery slot") { prepareAddLiverySlot(addStatus) },
                matchWrap(top = 5)
            )
        }
    }
    private fun liveryReferenceProblem(reference: String): String? {
        val normalized = reference.trim().replace('\\', '/')
        if (normalized.isEmpty()) return null
        if (normalized.startsWith("/") || normalized.contains("..") ||
            normalized.split('/').any { it == "." }
        ) {
            return "invalid relative depot path"
        }
        if (indexedGameFiles.isEmpty()) return "the depot is not indexed"
        val present = indexedGameFiles.any {
            it.relativePath.replace('\\', '/').trimStart('/')
                .equals(normalized.trimStart('/'), ignoreCase = true)
        }
        return if (present) null else "not found in the current depot index"
    }

    private fun showEditLiveryEntryDialog(liveryIndex: Int, target: LinearLayout) {
        val entry = selectedLiveryEntry ?: run {
            liveryStatus.text = "Select a car livery list first."
            return
        }
        val carFolder = selectedLiveryCarFolder
        val source = selectedLiveryBytes ?: run {
            liveryStatus.text = "Reload the livery list before editing an entry."
            return
        }
        val entries = selectedLiveryArray ?: return
        val item = entries.optJSONObject(liveryIndex) ?: return
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        fun addField(label: String, value: String, hint: String = label): EditText {
            content.addView(text(label, 12, UiPalette.text, bold = true), matchWrap(bottom = 4))
            return editBox(hint, value, numeric = false).also {
                content.addView(it, matchWrap(bottom = 9))
            }
        }
        val driverInput = addField(
            "Driver suit texture path",
            item.optString("driver"),
            "RR3 driver suit texture asset path"
        )
        val swatchInput = addField(
            "Preview image reference",
            item.optString("swatch"),
            "Swatch asset path"
        )
        val logoInput = addField(
            "Logo asset reference",
            item.optString("logo"),
            "Logo asset path"
        )
        val armsInput = addField(
            "Arms texture reference",
            item.optString("arms"),
            "Arms asset path"
        )
        val dialog = AlertDialog.Builder(this)
            .setTitle("Edit livery ${liveryIndex + 1}")
            .setView(ScrollView(this).apply {
                isFillViewport = true
                addView(content)
            })
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save entry", null)
            .create()
        var unverifiedLiveryReferencesConfirmed = false
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val driver = driverInput.text.toString().trim()
                val swatch = swatchInput.text.toString().trim()
                val logo = logoInput.text.toString().trim()
                val arms = armsInput.text.toString().trim()
                val references = listOf(
                    "Driver suit" to driver,
                    "Preview image" to swatch,
                    "Logo" to logo,
                    "Arms texture" to arms
                )
                val tooLong = references.filter {
                    it.second.toByteArray(Charsets.UTF_8).size > 1024
                }
                if (tooLong.isNotEmpty()) {
                    liveryStatus.text =
                        "Each asset reference must be at most 1024 UTF-8 bytes: " +
                            tooLong.joinToString { it.first } + "."
                    return@setOnClickListener
                }
                val unsafe = references.filter { (_, reference) ->
                    liveryReferenceProblem(reference) == "invalid relative depot path"
                }
                if (unsafe.isNotEmpty()) {
                    liveryStatus.text =
                        "Asset references must be relative depot paths without absolute paths or traversal segments: " +
                            unsafe.joinToString { it.first } + "."
                    return@setOnClickListener
                }
                val unverified = references.mapNotNull { (label, reference) ->
                    if (reference.isNotBlank() && liveryReferenceProblem(reference) != null) {
                        "$label: $reference"
                    } else null
                }
                if (unverified.isNotEmpty() && !unverifiedLiveryReferencesConfirmed) {
                    AlertDialog.Builder(this)
                        .setTitle("Unverified livery asset references")
                        .setMessage(
                            "These references were not found in the current depot index:\n" +
                                unverified.joinToString("\n") +
                                "\n\nSaving them may leave this livery pointing at a missing asset."
                        )
                        .setNegativeButton("Review", null)
                        .setPositiveButton("Save anyway") { _, _ ->
                            unverifiedLiveryReferencesConfirmed = true
                            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                        }
                        .show()
                    return@setOnClickListener
                }
                val meshes = ArrayList<Int>()
                val materials = ArrayList<Int>()
                val materialArray = item.optJSONArray("materials") ?: org.json.JSONArray()
                for (i in 0 until materialArray.length()) {
                    val material = materialArray.optJSONObject(i) ?: continue
                    val mesh = material.optInt("mesh", -1)
                    val materialId = material.optInt("material", -1)
                    if (mesh >= 0 && materialId >= 0) {
                        meshes.add(mesh)
                        materials.add(materialId)
                    }
                }
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = false
                liveryStatus.text = "Updating livery entry ${liveryIndex + 1}…"
                Rr3BackgroundExecutor.execute {
                    try {
                        val updated = NativeBridge.nativeUpdateRr3Livery(
                            source,
                            liveryIndex,
                            item.optString("display"),
                            swatch,
                            logo,
                            arms,
                            driver,
                            item.optInt("flag", 1),
                            item.optInt("red", 0),
                            item.optInt("green", 0),
                            item.optInt("blue", 0),
                            meshes.toIntArray(),
                            materials.toIntArray()
                        ) ?: throw IllegalStateException("The RR3 livery writer rejected the edited entry.")
                        publishUpdatedLiveryList(entry, carFolder, updated, target)
                        runOnUiThread { dialog.dismiss() }
                    } catch (e: Exception) {
                        runOnUiThread {
                            dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
                            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = true
                            liveryStatus.text = e.message ?: "Could not update this livery entry."
                        }
                    } catch (e: OutOfMemoryError) {
                        runOnUiThread {
                            dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
                            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = true
                            liveryStatus.text = "Android ran out of memory while updating the livery entry."
                        }
                    }
                }
            }
        }
        dialog.show()
    }
    private fun currentLiveryDepotIdentity(): String {
        val backend = preferences.getString("game_data_backend", "root") ?: "root"
        val root = preferences.getString("game_data_root_dir", "") ?: ""
        return "$backend|$root"
    }

    private fun liveryStageDirectory(): File = File(filesDir, "rr3_livery_staging")

    private fun liveryStageSha256(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun persistStagedLiveryChanges() {
        val identity = stagedLiveryDepotIdentity ?: currentLiveryDepotIdentity()
        val directory = liveryStageDirectory()
        if (!directory.exists() && !directory.mkdirs()) {
            throw IllegalStateException("Could not create persistent staged-livery storage.")
        }
        val items = org.json.JSONArray()
        val retainedFiles = linkedSetOf<String>()
        stagedLiveryDepotUpdates.forEach { (key, pair) ->
            val (entry, bytes) = pair
            val originalHash = stagedLiveryOriginalHashes[key]
                ?: throw IllegalStateException("Missing original-file fingerprint for ${entry.relativePath}.")
            val token = liveryStageSha256(key.toByteArray(Charsets.UTF_8)).take(16) + "_" + System.nanoTime()
            val fileName = "stage_$token.bin"
            val target = File(directory, fileName)
            val temporary = File(directory, "$fileName.tmp")
            FileOutputStream(temporary).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            android.system.Os.rename(temporary.absolutePath, target.absolutePath)
            retainedFiles.add(fileName)
            items.put(
                JSONObject()
                    .put("path", entry.relativePath)
                    .put("file", fileName)
                    .put("bytes", bytes.size)
                    .put("sha256", liveryStageSha256(bytes))
                    .put("originalSha256", originalHash)
            )
        }
        val manifest = JSONObject()
            .put("schema", 2)
            .put("depotIdentity", identity)
            .put("updatedAt", System.currentTimeMillis())
            .put("files", items)
        val temporaryManifest = File(directory, "manifest.json.tmp")
        val manifestFile = File(directory, "manifest.json")
        FileOutputStream(temporaryManifest).use { output ->
            output.write(manifest.toString().toByteArray(Charsets.UTF_8))
            output.fd.sync()
        }
        android.system.Os.rename(temporaryManifest.absolutePath, manifestFile.absolutePath)
        directory.listFiles()?.filter {
            it.name.startsWith("stage_") && it.name.endsWith(".bin") && it.name !in retainedFiles
        }?.forEach { it.delete() }
    }

    private fun restoreStagedLiveryChangesIfNeeded() {
        if (restoredLiveryStage || indexedGameFiles.isEmpty() ||
            !::liverySaveButton.isInitialized || !::liveryDiscardButton.isInitialized ||
            !::liveryStatus.isInitialized
        ) return
        restoredLiveryStage = true
        val directory = liveryStageDirectory()
        val manifestFile = File(directory, "manifest.json")
        if (!manifestFile.isFile) return
        try {
            val manifest = JSONObject(manifestFile.readText(Charsets.UTF_8))
            if (manifest.optInt("schema") != 2) throw IllegalStateException("Unsupported or older staged-livery session format. Discard it and stage the edits again.")
            stagedLiveryDepotIdentity = manifest.optString("depotIdentity")
            val files = manifest.optJSONArray("files") ?: org.json.JSONArray()
            var restored = 0
            val missing = mutableListOf<String>()
            for (index in 0 until files.length()) {
                val item = files.optJSONObject(index) ?: continue
                val relativePath = item.optString("path")
                val entry = indexedGameFiles.firstOrNull { it.relativePath.equals(relativePath, ignoreCase = true) }
                val stageFile = File(directory, item.optString("file"))
                if (entry == null || !stageFile.isFile) {
                    missing += relativePath
                    continue
                }
                val bytes = stageFile.readBytes()
                if (bytes.size != item.optInt("bytes") || liveryStageSha256(bytes) != item.optString("sha256")) {
                    throw IllegalStateException("A saved staged file failed its integrity check: $relativePath")
                }
                val key = relativePath.replace('\\', '/').lowercase(Locale.ROOT)
                val originalHash = item.optString("originalSha256")
                if (originalHash.isBlank()) {
                    liveryStageRestoreIncomplete = true
                    missing += relativePath + " (no original fingerprint)"
                    continue
                }
                stagedLiveryOriginalHashes[key] = originalHash
                stagedLiveryDepotUpdates[key] = entry to bytes
                restored++
            }
            if (missing.isNotEmpty()) liveryStageRestoreIncomplete = true
            if (restored > 0 || liveryStageRestoreIncomplete) {
                liverySaveButton.isEnabled = restored > 0 && !liveryStageRestoreIncomplete
                liveryDiscardButton.isEnabled = true
                val depotChanged = stagedLiveryDepotIdentity != currentLiveryDepotIdentity()
                liveryStatus.text = buildString {
                    append("Restored ").append(restored).append(" staged livery file(s) from the previous app session.")
                    if (depotChanged) append(" The selected depot differs from the one these edits belong to; saving is blocked until you select the original depot.")
                    if (liveryStageRestoreIncomplete) append(" At least one saved entry is missing or incomplete; discard this session and restage rather than committing a partial set.")
                    if (missing.isNotEmpty()) append(" Missing indexed file(s): ").append(missing.joinToString())
                }
            }
        } catch (error: Exception) {
            liveryStageRestoreIncomplete = true
            liverySaveButton.isEnabled = false
            liveryDiscardButton.isEnabled = true
            liveryStatus.text = "Saved livery session needs attention: " + (error.message ?: "integrity check failed") +
                " You can discard the saved session."
        }
    }

    private fun clearPersistedLiveryChanges() {
        liveryStageDirectory().deleteRecursively()
        stagedLiveryDepotIdentity = null
        stagedLiveryOriginalHashes.clear()
        liveryStageRestoreIncomplete = false
        restoredLiveryStage = true
    }

    private fun stageLiveryDepotUpdate(entry: GameDataFile, bytes: ByteArray) {
        val identity = currentLiveryDepotIdentity()
        if (stagedLiveryDepotIdentity != null && stagedLiveryDepotIdentity != identity) {
            throw IllegalStateException("Staged livery edits belong to a different RR3 depot. Select that depot or discard the previous session first.")
        }
        stagedLiveryDepotIdentity = identity
        val key = entry.relativePath.replace('\\', '/').lowercase(Locale.ROOT)
        if (key !in stagedLiveryOriginalHashes) {
            stagedLiveryOriginalHashes[key] = liveryStageSha256(readGameFile(entry))
        }
        stagedLiveryDepotUpdates[key] = entry to bytes.copyOf()
        persistStagedLiveryChanges()
    }

    private fun stageLiveryAssetListUpdate(
        assetListEntry: GameDataFile,
        assetPath: String,
        updatedAsset: ByteArray
    ) {
        val key = assetListEntry.relativePath.replace('\\', '/').lowercase(Locale.ROOT)
        val currentAssetList = stagedLiveryDepotUpdates[key]?.second ?: readGameFile(assetListEntry)
        val updatedAssetList = NativeBridge.nativeUpdateRr3AssetList(
            currentAssetList, assetPath, updatedAsset
        ) ?: throw IllegalStateException("Could not update the staged depot asset-list cache.")
        stageLiveryDepotUpdate(assetListEntry, updatedAssetList)
    }

    private fun saveStagedLiveryChanges() {
        if (stagedLiveryDepotUpdates.isEmpty()) {
            liveryStatus.text = "There are no staged livery changes to save."
            return
        }
        if (stagedLiveryDepotIdentity != null && stagedLiveryDepotIdentity != currentLiveryDepotIdentity()) {
            liveryStatus.text = "These staged edits belong to a different RR3 depot. Re-select that depot or discard the saved session."
            return
        }
        if (liveryStageRestoreIncomplete) {
            liveryStatus.text = "This restored session is incomplete. Discard it and restage the livery edits before saving."
            return
        }
        val updates = stagedLiveryDepotUpdates.values.map { it.first to it.second.copyOf() }
        liverySaveButton.isEnabled = false
        liveryDiscardButton.isEnabled = false
        liveryStatus.text = "Saving " + updates.size + " staged depot file(s) and verifying each write…"
        Rr3BackgroundExecutor.execute {
            try {
                for ((entry, _) in updates) {
                    val key = entry.relativePath.replace('\\', '/').lowercase(Locale.ROOT)
                    val expected = stagedLiveryOriginalHashes[key]
                        ?: throw IllegalStateException("The original fingerprint is missing for ${entry.relativePath}.")
                    val current = liveryStageSha256(readGameFile(entry))
                    if (current != expected) {
                        throw IllegalStateException(
                            "${entry.relativePath} changed outside RR3 Tool after you started editing. Reload it and reapply your changes; the newer file was not overwritten."
                        )
                    }
                }
                writeIndexedDepotFilesAtomically(
                    updates, "Livery Editor",
                    listOf("livery entries", "preview textures", "asset cache")
                )
                runOnUiThread {
                    stagedLiveryDepotUpdates.clear()
                    clearPersistedLiveryChanges()
                    selectedLiveryOriginalBytes = selectedLiveryBytes?.copyOf()
                    liverySaveButton.isEnabled = false
                    liveryDiscardButton.isEnabled = false
                    liveryStatus.text =
                        "Saved and verified " + updates.size + " depot file(s). All staged livery changes are now installed."
                    selectedLiveryArray?.let { array ->
                        renderLiverySlots(
                            selectedLiveryCarFolder, array,
                            if (selectedLiveryEntry != null) liverySlotsContainer else liveryManualSlotsContainer,
                            allowAdd = array.length() > 0
                        )
                    }
                }
            } catch (error: Exception) {
                runOnUiThread {
                    liverySaveButton.isEnabled = true
                    liveryDiscardButton.isEnabled = true
                    liveryStatus.text = error.message ?: "Could not save the staged livery changes."
                }
            } catch (error: OutOfMemoryError) {
                runOnUiThread {
                    liverySaveButton.isEnabled = true
                    liveryDiscardButton.isEnabled = true
                    liveryStatus.text = "Android ran out of memory while saving. The staged changes are retained."
                }
            }
        }
    }

    private fun discardStagedLiveryChanges() {
        if (stagedLiveryDepotUpdates.isEmpty()) {
            clearPersistedLiveryChanges()
            liverySaveButton.isEnabled = false
            liveryDiscardButton.isEnabled = false
            liveryStatus.text = "Discarded the saved staged-livery session. The depot was not modified."
            return
        }
        stagedLiveryDepotUpdates.clear()
        clearPersistedLiveryChanges()
        val original = selectedLiveryOriginalBytes
        if (original != null) {
            selectedLiveryBytes = original.copyOf()
            runCatching {
                val payload = JSONObject(NativeBridge.nativeInspectRr3Liveries(original))
                val array = payload.optJSONArray("liveries")
                if (payload.optBoolean("ok") && array != null) {
                    selectedLiveryPayload = payload
                    selectedLiveryArray = array
                    renderLiverySlots(
                        selectedLiveryCarFolder, array,
                        if (selectedLiveryEntry != null) liverySlotsContainer else liveryManualSlotsContainer,
                        allowAdd = array.length() > 0
                    )
                }
            }
        }
        liverySaveButton.isEnabled = false
        liveryDiscardButton.isEnabled = false
        liveryStatus.text = "Discarded all staged livery changes. The depot files were not modified."
    }

    private fun publishUpdatedLiveryList(
        entry: GameDataFile,
        carFolder: String,
        updatedBytes: ByteArray,
        target: LinearLayout
    ) {
        val indexedEntry = indexedGameFiles.firstOrNull {
            it.relativePath.equals(entry.relativePath, ignoreCase = true)
        }
        val payload = JSONObject(NativeBridge.nativeInspectRr3Liveries(updatedBytes))
        if (!payload.optBoolean("ok")) {
            throw IllegalStateException(payload.optString("error", "The updated livery list could not be read back."))
        }
        val array = payload.optJSONArray("liveries")
            ?: throw IllegalStateException("The updated livery list has no entries.")
        var outputFile: File? = null
        if (indexedEntry != null) {
            val assetListEntry = indexedFileByLeaf("asset_list_base.txtCache.txt")
                ?: throw IllegalStateException(
                    "asset_list_base.txtCache.txt was not indexed. Re-index the depot before editing a livery."
                )
            stageLiveryDepotUpdate(indexedEntry, updatedBytes)
            stageLiveryAssetListUpdate(assetListEntry, entry.relativePath, updatedBytes)
        } else {
            val file = newCacheFile("rr3-manual-livery-update", ".bin.nct")
            FileOutputStream(file).use { it.write(updatedBytes); it.fd.sync() }
            outputFile = file
        }
        runOnUiThread {
            selectedLiveryBytes = updatedBytes
            selectedLiveryArray = array
            selectedLiveryPayload = payload
            selectedLiverySourceSize = updatedBytes.size.toLong()
            if (indexedEntry != null) {
                selectedLiveryEntry = indexedEntry
                liveryStatus.text =
                    "Livery entry changes staged. You can edit more slots or replace preview images before saving."
                liverySaveButton.isEnabled = true
                liveryDiscardButton.isEnabled = true
            } else {
                liveryStatus.text = "Updated " + entry.name + ". The edited file is ready to export; the original remains unchanged."
                pendingTransformedData = null
                pendingTransformedFile?.delete()
                pendingTransformedFile = outputFile
                pendingTransformedSize = outputFile?.length() ?: 0L
                pendingTransformedName = entry.name
                pendingOutputForDataEditor = false
                pendingOutputForBrowser = true
                pendingOutputForCarEditor = false
                launchRr3OutputPicker()
            }
            renderLiverySlots(carFolder, array, target, allowAdd = array.length() > 0)
        }
    }
    private fun chooseLiverySwatchImage(liveryIndex: Int, target: LinearLayout) {
        val entry = selectedLiveryEntry ?: run {
            liveryStatus.text = "Select a car livery list first."
            return
        }
        val carFolder = selectedLiveryCarFolder
        val item = selectedLiveryArray?.optJSONObject(liveryIndex) ?: run {
            liveryStatus.text = "Reload the livery list before replacing a preview image."
            return
        }
        val swatchPath = item.optString("swatch").trim()
        if (swatchPath.isBlank()) {
            liveryStatus.text = "This livery has no preview-image reference. Set one in Edit entry first."
            return
        }
        // Open the picker before touching the depot. A failed asset scan must
        // never make this button appear to do nothing.
        pendingLiverySwatchEdit = PendingLiverySwatchEdit(
            liveryEntry = entry,
            carFolder = carFolder,
            liveryIndex = liveryIndex,
            swatchPath = swatchPath
        )
        try {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "image/*"
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivityForResult(intent, requestLiverySwatchInput)
            liveryStatus.text = "Choose a PNG or JPEG for livery slot ${liveryIndex + 1}."
        } catch (e: Exception) {
            pendingLiverySwatchEdit = null
            liveryStatus.text = e.message ?: "Android could not open the image picker."
        }
    }
    private fun applyLiverySwatchImage(uri: Uri) {
        val pending = pendingLiverySwatchEdit ?: run {
            liveryStatus.text = "No preview image target is waiting."
            return
        }
        pendingLiverySwatchEdit = null
        liveryStatus.text = "Locating the preview texture and rebuilding the image…"
        Rr3BackgroundExecutor.execute {
            var zip: File? = null
            try {
                if (indexedGameFiles.none {
                        it.relativePath.equals(pending.liveryEntry.relativePath, ignoreCase = true)
                    }) {
                    throw IllegalStateException(
                        "Preview replacement needs the indexed RR3 depot. Re-index Index and try again."
                    )
                }
                val carAssets = scanLiveryCarAssets(pending.liveryEntry, pending.carFolder)
                val normalised = pending.swatchPath
                    .replace('\\', '/')
                    .trimStart('/')
                    .lowercase(Locale.ROOT)
                val exact = carAssets.filter {
                    val candidate = it.relativePath
                        .replace('\\', '/')
                        .trimStart('/')
                        .lowercase(Locale.ROOT)
                    candidate == normalised || candidate.endsWith("/$normalised") ||
                        normalised.endsWith("/$candidate")
                }
                val matches = if (exact.isNotEmpty()) exact else {
                    val leaf = normalised.substringAfterLast('/')
                    carAssets.filter {
                        it.relativePath.substringAfterLast('/').equals(leaf, ignoreCase = true)
                    }
                }
                val textureEntry = matches.singleOrNull()
                    ?: throw IllegalStateException(
                        if (matches.isEmpty()) {
                            "Could not find the preview texture '${pending.swatchPath}' under vehicles/${pending.carFolder}. Check the Preview image reference in Edit entry."
                        } else {
                            "More than one texture matches '${pending.swatchPath}'. Set a unique preview image reference in Edit entry."
                        }
                    )
                val textureKey = textureEntry.relativePath.replace('\\', '/').lowercase(Locale.ROOT)
                val original = stagedLiveryDepotUpdates[textureKey]?.second ?: readGameFile(textureEntry)
                val input = contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("Could not open the selected image.")
                val picture = input.use { it.readBytes() }
                val updatedTexture = NativeBridge.nativeReplaceRr3Texture(
                    textureEntry.relativePath,
                    original,
                    picture
                ) ?: throw IllegalStateException(
                    "The image could not be converted into this RR3 texture format. Try a PNG or JPEG."
                )
                val assetListEntry = indexedGameFiles.firstOrNull {
                    it.relativePath.substringAfterLast('/').equals(
                        "asset_list_base.txtCache.txt",
                        ignoreCase = true
                    )
                } ?: throw IllegalStateException(
                    "asset_list_base.txtCache.txt was not indexed. Re-index the depot before replacing a swatch."
                )
                stageLiveryDepotUpdate(textureEntry, updatedTexture)
                stageLiveryAssetListUpdate(
                    assetListEntry, textureEntry.relativePath, updatedTexture
                )
                runOnUiThread {
                    liverySaveButton.isEnabled = true
                    liveryDiscardButton.isEnabled = true
                    liveryStatus.text =
                        "Preview image staged for slot " + (pending.liveryIndex + 1) +
                            " (" + textureEntry.relativePath + "). You can make further changes before saving."
                }
            } catch (e: Exception) {
                zip?.delete()
                runOnUiThread {
                    liveryStatus.text = e.message ?: "Could not replace the preview image."
                }
            } catch (e: OutOfMemoryError) {
                zip?.delete()
                runOnUiThread {
                    liveryStatus.text = "Android ran out of memory while replacing the preview image."
                }
            }
        }
    }
    private fun indexedFileByLeaf(leafName: String): GameDataFile? =
        indexedGameFiles.firstOrNull {
            it.relativePath.substringAfterLast('/').equals(leafName, ignoreCase = true)
        }
    private fun loadLiveryPaintLabels() {
        if (indexedGameFiles.isEmpty()) {
            liveryPaintStatus.text = "Index the RR3 .depot in Index first."
            return
        }
        val paintEntry = indexedFileByLeaf("custom.paints.nct")
        val packEntry = indexedFileByLeaf("custom.paintpacks.nct")
        val gameTextEntry = indexedFileByLeaf("gametext.txt")
        val englishEntry = indexedFileByLeaf("text_en.txt")
        val missing = listOf(
            "custom.paints.nct" to paintEntry,
            "custom.paintpacks.nct" to packEntry,
            "gametext.txt" to gameTextEntry,
            "text_en.txt" to englishEntry
        ).filter { it.second == null }.map { it.first }
        if (missing.isNotEmpty()) {
            liveryPaintStatus.text =
                "Could not find ${missing.joinToString(", ")} in the indexed depot. Re-index Index and try again."
            return
        }
        liveryPaintStatus.text = "Reading paint categories and English label strings…"
        liveryPaintContainer.removeAllViews()
        Rr3BackgroundExecutor.execute {
            try {
                val result = JSONObject(
                    NativeBridge.nativeInspectRr3PaintLabels(
                        readGameFile(paintEntry!!),
                        readGameFile(packEntry!!),
                        readGameFile(gameTextEntry!!),
                        readGameFile(englishEntry!!)
                    )
                )
                if (!result.optBoolean("ok")) {
                    throw IllegalStateException(
                        result.optString("error", "Could not inspect the RR3 paint labels.")
                    )
                }
                runOnUiThread {
                    renderLiveryPaintLabels(result)
                    val categoryCount = result.optJSONArray("packLabels")?.length() ?: 0
                    val paintCount = result.optJSONArray("paintOptions")?.length() ?: 0
                    liveryPaintStatus.text =
                        "Loaded $categoryCount paint-pack label(s) and $paintCount Road Cars paint option(s). Edits change English display text, not the underlying paint material or colour."
                }
            } catch (e: Exception) {
                runOnUiThread {
                    liveryPaintStatus.text = e.message ?: "Could not load paint labels."
                }
            } catch (e: OutOfMemoryError) {
                runOnUiThread {
                    liveryPaintStatus.text = "Android ran out of memory while reading the paint label files."
                }
            }
        }
    }
    private fun renderLiveryPaintLabels(payload: JSONObject) {
        liveryPaintContainer.removeAllViews()
        val packLabels = payload.optJSONArray("packLabels") ?: org.json.JSONArray()
        val paintOptions = payload.optJSONArray("paintOptions") ?: org.json.JSONArray()
        fun fallbackKeyName(key: String): String =
            key.substringAfterLast('_')
                .removeSuffix("NAME")
                .replace('_', ' ')
                .lowercase(Locale.ROOT)
                .replaceFirstChar { it.uppercase() }
        val special = (0 until packLabels.length()).mapNotNull { i ->
            packLabels.optJSONObject(i)
        }.filter {
            it.optString("key").endsWith("_SPECIAL", ignoreCase = true)
        }
        if (special.isNotEmpty()) {
            liveryPaintContainer.addView(
                text("MOTORSPORTS · OFFICIAL / SPECIAL LABEL", 11, UiPalette.textSecondary, bold = true),
                matchWrap(bottom = 6)
            )
            for (item in special) {
                val key = item.optString("key")
                val current = item.optString("value")
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(10), dp(10), dp(10))
                    background = rounded(UiPalette.background, dp(9).toFloat())
                }
                val label = text(
                    current.ifBlank { fallbackKeyName(key) },
                    13,
                    UiPalette.text,
                    bold = true
                )
                row.addView(label, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(actionButton("Edit") {
                    if (item.optBoolean("editable")) {
                        showPaintLabelEditDialog(
                            "Edit Motorsports label",
                            listOf(PaintLabelField(key, "Official / Special label", current))
                        )
                    } else {
                        liveryPaintStatus.text = "This paint-pack entry is a category marker without an English localisation line, so it is display-only."
                    }
                })
                liveryPaintContainer.addView(row, matchWrap(bottom = 6))
            }
        }
        liveryPaintContainer.addView(
            text("ROAD CARS · PAINT MATERIAL AND COLOUR", 11, UiPalette.textSecondary, bold = true),
            matchWrap(top = 12, bottom = 6)
        )
        if (paintOptions.length() == 0) {
            liveryPaintContainer.addView(
                text("No Road Cars paint options were found in custom.paints.nct.", 12, UiPalette.textMuted),
                matchWrap()
            )
        }
        for (i in 0 until paintOptions.length()) {
            val item = paintOptions.optJSONObject(i) ?: continue
            val materialKey = item.optString("materialKey")
            val colourKey = item.optString("colourKey")
            if (materialKey.isBlank() && colourKey.isBlank()) continue
            val material = item.optString("material").ifBlank {
                if (materialKey.isBlank()) "" else fallbackKeyName(materialKey)
            }
            val colour = item.optString("colour").ifBlank {
                if (colourKey.isBlank()) "" else fallbackKeyName(colourKey)
            }
            val values = listOf(material, colour).filter { it.isNotBlank() }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(10), dp(10))
                background = rounded(UiPalette.background, dp(9).toFloat())
            }
            row.addView(
                text(values.joinToString("  ·  ").ifBlank { "Paint option ${i + 1}" }, 13, UiPalette.text, bold = true),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            row.addView(actionButton("Edit") {
                val fields = mutableListOf<PaintLabelField>()
                if (materialKey.isNotBlank() && item.optBoolean("materialEditable")) {
                    fields.add(PaintLabelField(materialKey, "Paint material", material))
                }
                if (colourKey.isNotBlank() && item.optBoolean("colourEditable")) {
                    fields.add(PaintLabelField(colourKey, "Colour name", colour))
                }
                if (fields.isEmpty()) {
                    liveryPaintStatus.text = "This paint option is present in the paint table, but it has no matching English localisation entry to edit."
                } else {
                    showPaintLabelEditDialog("Edit Road Cars paint label", fields)
                }
            })
            liveryPaintContainer.addView(row, matchWrap(bottom = 6))
        }
        val otherPackLabels = (0 until packLabels.length()).mapNotNull { i ->
            packLabels.optJSONObject(i)
        }.filterNot { it.optString("key").endsWith("_SPECIAL", ignoreCase = true) }
        if (otherPackLabels.isNotEmpty()) {
            liveryPaintContainer.addView(
                text("PAINT-PACK CATEGORY NAMES", 11, UiPalette.textSecondary, bold = true),
                matchWrap(top = 12, bottom = 6)
            )
            for (item in otherPackLabels) {
                val key = item.optString("key")
                val value = item.optString("value")
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(10), dp(10), dp(10))
                    background = rounded(UiPalette.background, dp(9).toFloat())
                }
                row.addView(
                    text(value.ifBlank { fallbackKeyName(key) }, 13, UiPalette.text, bold = true),
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                )
                row.addView(actionButton("Edit") {
                    if (item.optBoolean("editable")) {
                        showPaintLabelEditDialog(
                            "Edit paint-pack category",
                            listOf(PaintLabelField(key, "Category name", value))
                        )
                    } else {
                        liveryPaintStatus.text = "This paint-pack category has no matching English localisation line, so it is display-only."
                    }
                })
                liveryPaintContainer.addView(row, matchWrap(bottom = 6))
            }
        }
    }
    private fun showPaintLabelEditDialog(title: String, fields: List<PaintLabelField>) {
        if (fields.isEmpty()) {
            liveryPaintStatus.text = "This option has no editable label fields in the available files."
            return
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        val inputs = fields.map { field ->
            content.addView(
                text(field.label, 12, UiPalette.text, bold = true),
                matchWrap(bottom = 4)
            )
            val input = editBox(field.label, field.value, numeric = false)
            content.addView(input, matchWrap(bottom = 9))
            field to input
        }
        content.addView(
            text(
                "Fields are optional individually. Leave a field as-is to keep its current text; at least one field must contain text to save.",
                11,
                UiPalette.textSecondary
            ),
            matchWrap(top = 2)
        )
        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(content)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save labels", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val populated = inputs.mapNotNull { (field, input) ->
                    val value = input.text.toString().trim()
                    if (value.isBlank()) null else field.key to value
                }
                if (populated.isEmpty()) {
                    liveryPaintStatus.text =
                        "Keep at least one label populated (for example the Official label or the colour name)."
                    return@setOnClickListener
                }
                if (populated.any { it.second.length > 160 }) {
                    liveryPaintStatus.text = "Paint labels must be at most 160 characters."
                    return@setOnClickListener
                }
                saveLiveryPaintLabels(
                    populated.map { it.first }.toTypedArray(),
                    populated.map { it.second }.toTypedArray()
                ) {
                    dialog.dismiss()
                }
            }
        }
        dialog.show()
    }
    private fun saveLiveryPaintLabels(
        keys: Array<String>,
        values: Array<String>,
        onBuilt: () -> Unit
    ) {
        val gameTextEntry = indexedFileByLeaf("gametext.txt")
        val englishEntry = indexedFileByLeaf("text_en.txt")
        val assetListEntry = indexedFileByLeaf("asset_list_base.txtCache.txt")
        if (gameTextEntry == null || englishEntry == null || assetListEntry == null) {
            liveryPaintStatus.text =
                "gametext.txt, text_en.txt or asset_list_base.txtCache.txt is not indexed. Re-index the depot."
            return
        }
        liveryPaintStatus.text = "Updating the selected paint label text…"
        Rr3BackgroundExecutor.execute {
            var zip: File? = null
            try {
                val result = JSONObject(
                    NativeBridge.nativeUpdateRr3PaintLabels(
                        readGameFile(gameTextEntry),
                        readGameFile(englishEntry),
                        keys,
                        values
                    )
                )
                if (!result.optBoolean("ok")) {
                    throw IllegalStateException(
                        result.optString("error", "The paint label writer rejected the changes.")
                    )
                }
                val changed = result.optJSONArray("files")
                    ?: throw IllegalStateException("The paint label writer returned no updated files.")
                if (changed.length() == 0) {
                    throw IllegalStateException("No paint label changes were needed.")
                }
                var updatedAssetList = readGameFile(assetListEntry)
                val changedFiles = ArrayList<Pair<String, ByteArray>>()
                for (i in 0 until changed.length()) {
                    val file = changed.optJSONObject(i) ?: continue
                    val name = file.optString("name")
                    val entry = indexedFileByLeaf(name)
                        ?: throw IllegalStateException("$name is not present in the indexed depot.")
                    val encoded = file.optString("data")
                    val bytes = try {
                        Base64.decode(encoded, Base64.DEFAULT)
                    } catch (_: IllegalArgumentException) {
                        throw IllegalStateException("The updated $name file could not be decoded.")
                    }
                    updatedAssetList = NativeBridge.nativeUpdateRr3AssetList(
                        updatedAssetList,
                        entry.relativePath,
                        bytes
                    ) ?: throw IllegalStateException("Could not update the asset-list entry for $name.")
                    changedFiles.add(entry.relativePath to bytes)
                }
                if (changedFiles.isEmpty()) {
                    throw IllegalStateException("No paint label files were rebuilt.")
                }
                zip = newCacheFile("rr3-paint-label-update", ".zip")
                ZipOutputStream(FileOutputStream(zip!!).buffered()).use { output ->
                    for ((path, bytes) in changedFiles) {
                        output.putNextEntry(ZipEntry(path))
                        output.write(bytes)
                        output.closeEntry()
                    }
                    output.putNextEntry(ZipEntry(assetListEntry.relativePath))
                    output.write(updatedAssetList)
                    output.closeEntry()
                }
                val ready = zip ?: throw IllegalStateException("The paint label ZIP was not created.")
                runOnUiThread {
                    pendingTransformedData = null
                    pendingTransformedFile?.delete()
                    pendingTransformedFile = ready
                    pendingTransformedSize = ready.length()
                    pendingTransformedName = "RR3-paint-label-update.zip"
                    pendingOutputForDataEditor = false
                    pendingOutputForBrowser = true
                    pendingOutputForCarEditor = false
                    liveryPaintStatus.text =
                        "Built ${changedFiles.size} updated text file(s). Export the ZIP and apply it to a backup of the depot."
                    onBuilt()
                    launchRr3OutputPicker()
                }
            } catch (e: Exception) {
                zip?.delete()
                runOnUiThread {
                    liveryPaintStatus.text = e.message ?: "Could not update the paint labels."
                }
            } catch (e: OutOfMemoryError) {
                zip?.delete()
                runOnUiThread {
                    liveryPaintStatus.text = "Android ran out of memory while updating paint labels."
                }
            }
        }
    }
    private fun chooseManualLiveryFile() {
        if (stagedLiveryDepotUpdates.isNotEmpty()) {
            liveryStatus.text = "Save or discard the staged indexed livery changes before loading a custom file."
            return
        }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivityForResult(intent, requestManualLiveryInput)
    }
    private fun openManualLiveryFile(uri: Uri) {
        liveryManualStatus.text = "Reading selected .bin.nct file…"
        liveryManualSlotsContainer.removeAllViews()
        selectedLiveryPayload = null
        selectedLiverySourceName = ""
        selectedLiverySourceSize = 0L
        Rr3BackgroundExecutor.execute {
            try {
                val name = displayName(uri)
                if (!name.endsWith(".bin.nct", ignoreCase = true)) {
                    throw IllegalArgumentException("Choose a file ending in .bin.nct.")
                }
                val input = contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("Could not open the selected file.")
                val bytes = input.use { it.readBytes() }
                val payload = JSONObject(NativeBridge.nativeInspectRr3Liveries(bytes))
                if (!payload.optBoolean("ok")) {
                    throw IllegalStateException(payload.optString("error", "This .bin.nct file is not a recognised livery list."))
                }
                val liveryArray = payload.optJSONArray("liveries")
                    ?: throw IllegalStateException("The selected file contains no readable livery entries.")
                val isCarLiveryList = name.endsWith(".liveries.bin.nct", ignoreCase = true)
                val carFolder = if (isCarLiveryList) {
                    name.removeSuffixIgnoreCaseLocal(".liveries.bin.nct")
                } else {
                    name
                }
                val canAddSlot = isCarLiveryList &&
                    carFolder.isNotBlank() &&
                    !carFolder.equals("default", ignoreCase = true) &&
                    !carFolder.contains('/') &&
                    !carFolder.contains("..")
                runOnUiThread {
                    selectedLiveryPayload = payload
                    selectedLiverySourceName = name
                    selectedLiverySourceSize = bytes.size.toLong()
                    if (canAddSlot) {
                        val entry = GameDataFile(
                            name = name,
                            relativePath = "vehicles/data/liveries/$name",
                            uri = uri,
                            sizeBytes = bytes.size.toLong()
                        )
                        selectedLiveryEntry = entry
                        selectedLiveryCarFolder = carFolder
                        selectedLiveryBytes = bytes
                        selectedLiveryArray = liveryArray
                        liveryManualStatus.text =
                            "Loaded $name · ${liveryArray.length()} existing slot(s). A new slot can be added when the matching car assets are available."
                        renderLiverySlots(
                            carFolder,
                            liveryArray,
                            liveryManualSlotsContainer,
                            allowAdd = liveryArray.length() > 0
                        )
                    } else {
                        selectedLiveryEntry = null
                        selectedLiveryCarFolder = ""
                        selectedLiveryBytes = null
                        selectedLiveryArray = null
                        liveryManualStatus.text =
                            "Inspected $name · ${liveryArray.length()} livery entry/entries. This file can be inspected here, but it is not a named car livery list for slot creation."
                        renderLiverySlots(
                            name,
                            liveryArray,
                            liveryManualSlotsContainer,
                            allowAdd = false
                        )
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    liveryManualStatus.text = e.message ?: "Could not inspect this .bin.nct file."
                }
            } catch (e: OutOfMemoryError) {
                runOnUiThread {
                    liveryManualStatus.text = "Android ran out of memory while reading the selected file."
                }
            }
        }
    }
    private fun prepareAddLiverySlot(statusView: TextView) {
        fun report(message: String) {
            liveryStatus.text = message
            statusView.text = message
        }
        if (liveryAddPreflightRunning) {
            report("Already preparing the livery assets. Please wait…")
            return
        }
        val entry = selectedLiveryEntry ?: run {
            report("Select a car and load its livery list first.")
            return
        }
        val carFolder = selectedLiveryCarFolder
        val liveryBytes = selectedLiveryBytes ?: run {
            report("Reload the car's livery list before adding a slot.")
            return
        }
        val liveryArray = selectedLiveryArray ?: run {
            report("Reload the car's livery list before adding a slot.")
            return
        }
        if (liveryArray.length() == 0) {
            report("This car has no existing livery to copy as a template.")
            return
        }

        // Capture the selected inputs before leaving the UI thread. The user
        // can change cars while the asset scan is running.
        liveryAddPreflightRunning = true
        report("Preparing texture assets for $carFolder…")
        Rr3BackgroundExecutor.execute {
            try {
                val carAssets = scanLiveryCarAssets(entry, carFolder)
                val assetList = indexedGameFiles.firstOrNull {
                    it.relativePath.substringAfterLast('/').equals(
                        "asset_list_base.txtCache.txt",
                        ignoreCase = true
                    )
                } ?: throw IllegalStateException(
                    "asset_list_base.txtCache.txt is missing from the depot index. Re-index RR3 and try again."
                )
                runOnUiThread {
                    liveryAddPreflightRunning = false
                    report("Assets ready. Choose a template and enter the new livery details.")
                    showAddLiverySlotDialog(
                        entry, carFolder, liveryBytes, liveryArray, carAssets, assetList
                    )
                }
            } catch (e: Exception) {
                runOnUiThread {
                    liveryAddPreflightRunning = false
                    report(e.message ?: "Could not prepare the livery editor.")
                }
            } catch (e: OutOfMemoryError) {
                runOnUiThread {
                    liveryAddPreflightRunning = false
                    report("Android ran out of memory while preparing the livery assets.")
                }
            }
        }
    }
    private fun showAddLiverySlotDialog(
        liveryEntry: GameDataFile,
        carFolder: String,
        liveryBytes: ByteArray,
        liveryArray: org.json.JSONArray,
        carAssets: List<GameDataFile>,
        assetListEntry: GameDataFile
    ) {
        val labels = ArrayList<String>()
        val templateIndices = ArrayList<Int>()
        for (i in 0 until liveryArray.length()) {
            val item = liveryArray.optJSONObject(i) ?: continue
            val display = item.optString("display").ifBlank { item.optString("file", "Livery ${i + 1}") }
            labels.add("${i + 1}. $display")
            templateIndices.add(i)
        }
        if (labels.isEmpty()) {
            liveryStatus.text = "No usable template livery records were found."
            return
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        content.addView(text(
            "Append a new slot to $carFolder. The selected livery is copied as the template and its body texture is recoloured. Existing slots are preserved.",
            12, UiPalette.textMuted
        ), matchWrap(bottom = 10))
        content.addView(text("Template livery", 12, UiPalette.text, bold = true), matchWrap(bottom = 5))
        val templateSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_item, labels).also {
                it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            setSelection(0)
        }
        content.addView(templateSpinner, matchWrap(bottom = 10))
        val nameInput = editBox("Livery display name", "", numeric = false)
        content.addView(text("Display name", 12, UiPalette.text, bold = true), matchWrap(bottom = 5))
        content.addView(nameInput, matchWrap(bottom = 10))
        fun addReferenceField(label: String, hint: String): EditText {
            content.addView(text(label, 12, UiPalette.text, bold = true), matchWrap(bottom = 4))
            return editBox(hint, "", numeric = false).also {
                content.addView(it, matchWrap(bottom = 8))
            }
        }
        val swatchInput = addReferenceField("Preview image reference", "Leave blank to use the template path")
        val logoInput = addReferenceField("Logo asset reference", "Leave blank to use the template path")
        val armsInput = addReferenceField("Arms texture reference", "Leave blank to use the template path")
        val driverInput = addReferenceField("Driver suit texture path", "Leave blank to use the template path")
        content.addView(
            text("These references are applied together with the display name and colour before the livery package is built.", 11, UiPalette.textSecondary),
            matchWrap(bottom = 10)
        )
        content.addView(text("Button colour · RGB (0–255)", 12, UiPalette.text, bold = true), matchWrap(bottom = 5))
        val rgbRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val redInput = editBox("R", "200", numeric = true)
        val greenInput = editBox("G", "200", numeric = true)
        val blueInput = editBox("B", "200", numeric = true)
        for (input in listOf(redInput, greenInput, blueInput)) {
            rgbRow.addView(input, LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                marginEnd = dp(6)
            })
        }
        content.addView(rgbRow, matchWrap())
        content.addView(text(
            "The update is exported as a ZIP containing the new texture, updated livery list and refreshed asset-cache file. Apply it to a backup of the depot and test it in-game.",
            11, UiPalette.textSecondary
        ), matchWrap(top = 10))
        val dialog = AlertDialog.Builder(this)
            .setTitle("Add livery slot")
            .setView(ScrollView(this).apply {
                isFillViewport = true
                addView(content)
            })
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Build ZIP", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val liveryName = nameInput.text.toString().trim()
                if (liveryName.isBlank()) {
                    nameInput.error = "Enter a display name"
                    return@setOnClickListener
                }
                val red = redInput.text.toString().toIntOrNull()
                val green = greenInput.text.toString().toIntOrNull()
                val blue = blueInput.text.toString().toIntOrNull()
                if (red == null || green == null || blue == null ||
                    red !in 0..255 || green !in 0..255 || blue !in 0..255) {
                    liveryStatus.text = "Each RGB value must be a whole number from 0 to 255."
                    return@setOnClickListener
                }
                val templateIndex = templateIndices[templateSpinner.selectedItemPosition]
                val selected = liveryArray.optJSONObject(templateIndex)
                if (selected == null) {
                    liveryStatus.text = "The selected template livery is invalid."
                    return@setOnClickListener
                }
                val references = listOf(
                    "Preview image" to swatchInput.text.toString().trim().ifBlank { selected.optString("swatch") },
                    "Logo" to logoInput.text.toString().trim().ifBlank { selected.optString("logo") },
                    "Arms texture" to armsInput.text.toString().trim().ifBlank { selected.optString("arms") },
                    "Driver suit" to driverInput.text.toString().trim().ifBlank { selected.optString("driver") }
                )
                val tooLong = references.filter { it.second.toByteArray(Charsets.UTF_8).size > 1024 }
                if (tooLong.isNotEmpty()) {
                    liveryStatus.text = "Each asset reference must be at most 1024 UTF-8 bytes: " +
                        tooLong.joinToString { it.first } + "."
                    return@setOnClickListener
                }
                val unsafe = references.filter { (_, reference) ->
                    reference.startsWith("/") || reference.contains("..") ||
                        reference.replace('\\', '/').split('/').any { it == "." }
                }
                if (unsafe.isNotEmpty()) {
                    liveryStatus.text = "Asset references must be safe relative depot paths: " +
                        unsafe.joinToString { it.first } + "."
                    return@setOnClickListener
                }
                val swatchReference = references[0].second
                val logoReference = references[1].second
                val armsReference = references[2].second
                val driverReference = references[3].second
                val textureOverride = selected.optString("texture")
                val requestedStem = textureOverride.substringAfterLast('/').substringBefore('.')
                val donorAsset = carAssets.firstOrNull {
                    requestedStem.isNotBlank() &&
                        it.relativePath.substringAfterLast('/').lowercase(Locale.ROOT)
                            .startsWith(requestedStem.lowercase(Locale.ROOT) + ".")
                } ?: carAssets.firstOrNull {
                    it.relativePath.replace('\\', '/').contains("/livery/", ignoreCase = true)
                }
                if (donorAsset == null) {
                    liveryStatus.text = "Could not find the selected template's body texture. Re-index the car's depot files."
                    return@setOnClickListener
                }
                val sourcePairs = listOf(
                    liveryEntry.relativePath to liveryEntry,
                    donorAsset.relativePath to donorAsset,
                    assetListEntry.relativePath to assetListEntry
                )
                if (sourcePairs.map { it.first }.distinct().size != 3) {
                    liveryStatus.text = "The source asset paths are not unique; cannot safely stage this livery."
                    return@setOnClickListener
                }
                val assetPaths = (carAssets.map { it.relativePath } + sourcePairs.map { it.first })
                    .distinct()
                    .toTypedArray()
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = false
                liveryStatus.text = "Repainting the donor texture and building the new livery slot…"
                Rr3BackgroundExecutor.execute {
                    val workDir = File(cacheDir, "rr3-livery-${System.currentTimeMillis()}")
                    val sourceDir = File(workDir, "source")
                    val outputDir = File(workDir, "output")
                    var zipFile: File? = null
                    try {
                        if (!sourceDir.mkdirs() || !outputDir.mkdirs()) {
                            throw IllegalStateException("Could not create the temporary livery workspace.")
                        }
                        val cachedPathByAsset = HashMap<String, String>()
                        for ((index, sourcePair) in sourcePairs.withIndex()) {
                            val cached = File(sourceDir, "source_$index.bin")
                            if (sourcePair.first == liveryEntry.relativePath) {
                                cached.writeBytes(liveryBytes)
                            } else {
                                copyGameFileToFile(sourcePair.second, cached)
                            }
                            cachedPathByAsset[sourcePair.first] = cached.absolutePath
                        }
                        val sourcePaths = assetPaths.map { cachedPathByAsset[it].orEmpty() }.toTypedArray()
                        val result = JSONObject(
                            NativeBridge.nativeAddRr3Livery(
                                carFolder,
                                assetPaths,
                                sourcePaths,
                                outputDir.absolutePath,
                                liveryName,
                                templateIndex,
                                red,
                                green,
                                blue
                            )
                        )
                        if (!result.optBoolean("ok")) {
                            throw IllegalStateException(result.optString("error", "The RR3 livery writer failed."))
                        }
                        val outputFiles = result.optJSONArray("files")
                            ?: throw IllegalStateException("The livery writer returned no output files.")
                        if (outputFiles.length() < 2) {
                            throw IllegalStateException("The livery writer did not return the expected livery and texture files.")
                        }
                        val generatedLiveryFile = outputDir.walkTopDown().firstOrNull {
                            it.isFile && it.name.equals("$carFolder.liveries.bin.nct", ignoreCase = true)
                        } ?: throw IllegalStateException("The livery writer did not return the updated per-car livery list.")
                        val generatedAssetList = outputDir.walkTopDown().firstOrNull {
                            it.isFile && it.name.equals("asset_list_base.txtCache.txt", ignoreCase = true)
                        } ?: throw IllegalStateException("The livery writer did not return the refreshed asset-list cache.")
                        val generatedLiveryBytes = generatedLiveryFile.readBytes()
                        val generatedPayload = JSONObject(NativeBridge.nativeInspectRr3Liveries(generatedLiveryBytes))
                        if (!generatedPayload.optBoolean("ok")) {
                            throw IllegalStateException(generatedPayload.optString("error", "Could not inspect the generated livery list."))
                        }
                        val generatedEntries = generatedPayload.optJSONArray("liveries")
                            ?: throw IllegalStateException("The generated livery list contains no entries.")
                        val newLiveryIndex = generatedEntries.length() - 1
                        val newLiveryEntry = generatedEntries.optJSONObject(newLiveryIndex)
                            ?: throw IllegalStateException("The newly generated livery entry is missing.")
                        val meshes = ArrayList<Int>()
                        val materials = ArrayList<Int>()
                        val materialArray = newLiveryEntry.optJSONArray("materials") ?: org.json.JSONArray()
                        for (i in 0 until materialArray.length()) {
                            val material = materialArray.optJSONObject(i) ?: continue
                            val mesh = material.optInt("mesh", -1)
                            val materialId = material.optInt("material", -1)
                            if (mesh >= 0 && materialId >= 0) {
                                meshes.add(mesh)
                                materials.add(materialId)
                            }
                        }
                        val updatedLiveryBytes = NativeBridge.nativeUpdateRr3Livery(
                            generatedLiveryBytes,
                            newLiveryIndex,
                            liveryName,
                            swatchReference,
                            logoReference,
                            armsReference,
                            driverReference,
                            newLiveryEntry.optInt("flag", 1),
                            red,
                            green,
                            blue,
                            meshes.toIntArray(),
                            materials.toIntArray()
                        ) ?: throw IllegalStateException("Could not apply the additional livery metadata.")
                        FileOutputStream(generatedLiveryFile).use { it.write(updatedLiveryBytes); it.fd.sync() }
                        val liveryRelativePath = generatedLiveryFile.relativeTo(outputDir).invariantSeparatorsPath
                        val updatedAssetList = NativeBridge.nativeUpdateRr3AssetList(
                            generatedAssetList.readBytes(),
                            liveryRelativePath,
                            updatedLiveryBytes
                        ) ?: throw IllegalStateException("Could not refresh the asset-list cache after applying livery metadata.")
                        FileOutputStream(generatedAssetList).use { it.write(updatedAssetList); it.fd.sync() }
                        val preparedZip = newCacheFile("rr3-livery-update", ".zip")
                        zipFile = preparedZip
                        ZipOutputStream(FileOutputStream(preparedZip).buffered()).use { zip ->
                            outputDir.walkTopDown().filter { it.isFile }.forEach { file ->
                                val relative = file.relativeTo(outputDir).invariantSeparatorsPath
                                zip.putNextEntry(ZipEntry(relative))
                                FileInputStream(file).use { it.copyTo(zip, 64 * 1024) }
                                zip.closeEntry()
                            }
                        }
                        val readyZip = zipFile ?: throw IllegalStateException("The livery update ZIP was not created.")
                        if (readyZip.length() <= 0L) throw IllegalStateException("The livery update ZIP is empty.")
                        val report = result.optString("report")
                        pendingTransformedData = null
                        pendingTransformedFile?.delete()
                        pendingTransformedFile = readyZip
                        pendingTransformedName = "RR3-${carFolder}-livery-update.zip"
                        pendingOutputForDataEditor = false
                        pendingOutputForBrowser = true
                        pendingOutputForCarEditor = false
                        runOnUiThread {
                            dialog.dismiss()
                            liveryStatus.text =
                                "Built livery update ZIP (${readyZip.length()} bytes). " +
                                report.lines().firstOrNull { it.contains("now.") }.orEmpty() +
                                " Choose where to save it."
                            launchRr3OutputPicker()
                        }
                    } catch (e: Exception) {
                        zipFile?.delete()
                        runOnUiThread {
                            dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
                            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = true
                            liveryStatus.text = e.message ?: "Could not add the livery slot."
                        }
                    } catch (e: OutOfMemoryError) {
                        zipFile?.delete()
                        runOnUiThread {
                            dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
                            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = true
                            liveryStatus.text = "Android ran out of memory while building the livery update. Original assets remain unchanged."
                        }
                    } finally {
                        workDir.deleteRecursively()
                    }
                }
            }
        }
        dialog.show()
    }
    private fun showGameFileActions(entry: GameDataFile) {
        val actions = arrayListOf("Export original file")
        val lower = entry.name.lowercase()
        val effectiveName = lower.removeSuffix(".z")
        val isWrapped = lower.endsWith(".z") || lower.endsWith(".bin")
        if (isWrapped) actions.add("Unwrap RR3 container and export")
        if (lower == "camtweaks.dat") actions.add("Edit camera tweaks")
        if (entry.relativePath.replace('\\', '/').lowercase().startsWith("tracks/data/") && lower.endsWith(".bin.nct")) actions.add("Inspect RR3 track data")
        if (lower.matches(Regex("""\d+_.+\.bin\.nct"""))) actions.add("Open in Car Editor")
        if (lower == "events.dat" || lower.endsWith(".bin") || effectiveName.endsWith(".nct") ||
            effectiveName.endsWith(".gui") || effectiveName.endsWith(".xml")) {
            actions.add("Decode / encode RR3 data")
        }
        val extension = lower.removeSuffix(".z").removeSuffix(".bin")
            .substringAfterLast('.', "").lowercase()
        if (extension in setOf("sounddef", "evt", "tbl", "table", "txt")) {
            actions.add("Open in Text Editor")
        }
        if (extension == "wem" || extension == "gnsu") {
            actions.add("Convert audio to WAV")
        }
        if (extension == "bnk") {
            actions.add("Extract Wwise audio bank")
        }
        if (extension == "points") {
            actions.add("Edit car points")
        }
        AlertDialog.Builder(this)
            .setTitle(entry.name)
            .setItems(actions.toTypedArray()) { _, which ->
                when (actions[which]) {
                    "Export original file" -> exportGameFile(entry, unwrapOnly = false)
                    "Unwrap RR3 container and export" -> exportGameFile(entry, unwrapOnly = true)
                    "Decode / encode RR3 data" -> decodeGameDataFile(entry)
                    "Edit camera tweaks" -> openCamTweaksGameFile(entry)
                    "Inspect RR3 track data" -> inspectTrackGameFile(entry)
                    "Open in Car Editor" -> inspectCarGameFile(entry)
                    "Open in Text Editor" -> editGameDataFile(entry)
                    "Convert audio to WAV" -> convertGameAudio(entry)
                    "Extract Wwise audio bank" -> extractGameAudioBank(entry)
                    "Edit car points" -> editGamePoints(entry)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
    private fun readGameFile(entry: GameDataFile): ByteArray {
        val rootPath = entry.rootPath
        if (!rootPath.isNullOrBlank()) {
            if (entry.isShizuku) {
                val depotPath = entry.depotRootPath
                    ?: throw IllegalStateException("The Shizuku RR3 folder path was lost. Re-detect the game folder.")
                val service = shizukuStorageService
                    ?: throw IllegalStateException("Shizuku disconnected. Start it again and retry.")
                val pipe = service.openFile(depotPath, rootPath)
                    ?: throw IllegalStateException("Shizuku could not open ${entry.relativePath}.")
                return ParcelFileDescriptor.AutoCloseInputStream(pipe).use { it.readBytes() }
            }
            val process = ProcessBuilder("su", "-c", "cat -- ${shellQuote(rootPath)}").start()
            val bytes = process.inputStream.use { it.readBytes() }
            val error = process.errorStream.bufferedReader().use { it.readText() }
            val exitCode = process.waitFor()
            if (exitCode != 0) {
                throw IllegalStateException(error.trim().ifBlank { "Could not read ${entry.relativePath} with root." })
            }
            return bytes
        }
        val uri = entry.uri ?: throw IllegalStateException("No readable location was stored for ${entry.relativePath}.")
        val input = contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Could not open ${entry.relativePath}.")
        return input.use { it.readBytes() }
    }
    /**
     * Writes indexed depot files as one guarded edit. Earlier files are restored
     * in reverse order if a later write or verification fails.
     */
    @Synchronized
    private fun writeIndexedDepotFilesAtomically(
        updates: List<Pair<GameDataFile, ByteArray>>,
        editorName: String,
        changedFields: List<String> = emptyList(),
        expectedOriginalHashes: Map<String, String> = emptyMap()
    ): List<String> {
        require(updates.isNotEmpty()) { "There are no depot files to save." }
        val normalized = updates.map {
            it.first.relativePath.replace('\\', '/').trimStart('/').lowercase(Locale.ROOT)
        }
        require(normalized.toSet().size == normalized.size) { "The save contains duplicate depot paths." }
        val backend = preferences.getString("game_data_backend", "root") ?: "root"
        val depotPath = preferences.getString("game_data_root_dir", null)
            ?: throw IllegalStateException("The RR3 depot location is no longer configured. Re-index the depot.")
        val originals = updates.map { (entry, _) -> entry to readGameFile(entry) }
        for ((entry, original) in originals) {
            val key = entry.relativePath.replace('\\', '/').trimStart('/').lowercase(Locale.ROOT)
            val expected = expectedOriginalHashes[key] ?: continue
            if (!Rr3EditorLogic.fingerprintMatches(expected, original)) {
                throw IllegalStateException(
                    "${entry.relativePath} changed outside RR3 Tool after it was opened. " +
                        "The newer depot file was not overwritten. Re-open it and reapply your edits."
                )
            }
        }

        fun writeAndVerify(entry: GameDataFile, bytes: ByteArray) {
            when (backend) {
                "saf" -> GameDataBrowser.writeFile(
                    contentResolver, Uri.parse(depotPath), entry.relativePath, bytes
                )
                "shizuku" -> {
                    val service = shizukuStorageService
                        ?: throw IllegalStateException("Shizuku disconnected. Start it again and retry.")
                    val pipe = ParcelFileDescriptor.createPipe()
                    val failure = AtomicReference<Exception?>(null)
                    val writer = Thread {
                        try {
                            service.writeFile(depotPath, entry.relativePath, pipe[0], false)
                        } catch (error: Exception) {
                            failure.set(error)
                            runCatching { pipe[0].close() }
                        }
                    }
                    writer.start()
                    try {
                        ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { output ->
                            output.write(bytes)
                            output.flush()
                        }
                    } catch (error: Exception) {
                        runCatching { pipe[1].close() }
                        throw error
                    }
                    writer.join()
                    failure.get()?.let {
                        throw IllegalStateException(it.message ?: "Shizuku could not write the depot file.", it)
                    }
                }
                else -> {
                    val rootPath = entry.rootPath
                        ?: throw IllegalStateException("The indexed root path for ${entry.relativePath} is missing. Re-index the depot.")
                    val staged = newCacheFile("rr3-edit-write", ".bin")
                    try {
                        FileOutputStream(staged).use { output ->
                            output.write(bytes)
                            output.flush()
                            output.fd.sync()
                        }
                        copyToRootPath(staged, rootPath)
                    } finally {
                        staged.delete()
                    }
                }
            }
            if (!readGameFile(entry).contentEquals(bytes)) {
                throw IllegalStateException("Read-back verification failed for ${entry.relativePath}.")
            }
        }

        val written = ArrayList<Pair<GameDataFile, ByteArray>>()
        try {
            for ((entry, bytes) in updates) {
                val original = originals.first { it.first === entry }.second
                written.add(entry to original)
                writeAndVerify(entry, bytes)
            }
        } catch (writeError: Exception) {
            val rollbackErrors = ArrayList<String>()
            for ((entry, original) in written.asReversed()) {
                try {
                    writeAndVerify(entry, original)
                } catch (rollbackError: Exception) {
                    rollbackErrors.add(entry.relativePath + ": " + (rollbackError.message ?: "rollback failed"))
                }
            }
            if (rollbackErrors.isNotEmpty()) {
                throw IllegalStateException(
                    (writeError.message ?: "The depot write failed.") +
                        " WARNING: rollback was incomplete: " + rollbackErrors.joinToString("; ")
                )
            }
            throw IllegalStateException(
                (writeError.message ?: "The depot write failed.") + " All earlier writes were restored."
            )
        }

        for ((index, pair) in updates.withIndex()) {
            runCatching {
                Rr3WorkshopStore.recordRevision(
                    this, editorName, pair.first.relativePath,
                    originals[index].second, pair.second,
                    changedFields.ifEmpty { listOf("edited depot file") }
                )
            }
        }
        val replacements = updates.associate {
            it.first.relativePath.lowercase(Locale.ROOT) to it.second.size.toLong()
        }
        indexedGameFiles = indexedGameFiles.map { entry ->
            val nextSize = replacements[entry.relativePath.lowercase(Locale.ROOT)] ?: return@map entry
            entry.copy(sizeBytes = nextSize)
        }
        runCatching { saveRr3IndexCache(depotPath, backend, indexedGameFiles, rr3IndexedCars, rr3CarCatalogStatus) }
        return updates.map { it.first.relativePath }
    }

    @Synchronized
    private fun writeIndexedDepotFileFromCache(
        entry: GameDataFile,
        stagedFile: File,
        editorName: String,
        changedFields: List<String> = emptyList()
    ) {
        require(stagedFile.isFile) { "The staged output file is missing." }
        val backend = preferences.getString("game_data_backend", "root") ?: "root"
        val depotPath = preferences.getString("game_data_root_dir", null)
            ?: throw IllegalStateException("The RR3 depot location is no longer configured. Re-index the depot.")
        val originalFile = newCacheFile("rr3-edit-original")
        val verificationFile = newCacheFile("rr3-edit-verify")
        try {
            copyGameFileToFile(entry, originalFile)
            fun writeAndVerify(source: File) {
                when (backend) {
                    "saf" -> GameDataBrowser.writeFileFromFile(
                        contentResolver, Uri.parse(depotPath), entry.relativePath, source
                    )
                    "shizuku" -> {
                        val service = shizukuStorageService
                            ?: throw IllegalStateException("Shizuku disconnected. Start it again and retry.")
                        val pipe = ParcelFileDescriptor.createPipe()
                        val failure = AtomicReference<Exception?>(null)
                        val writer = Thread {
                            try {
                                service.writeFile(depotPath, entry.relativePath, pipe[0], false)
                            } catch (error: Exception) {
                                failure.set(error)
                                runCatching { pipe[0].close() }
                            }
                        }
                        writer.start()
                        try {
                            ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { destination ->
                                FileInputStream(source).use { input -> input.copyTo(destination, 512 * 1024) }
                                destination.flush()
                            }
                        } catch (error: Exception) {
                            runCatching { pipe[1].close() }
                            throw error
                        }
                        writer.join()
                        failure.get()?.let {
                            throw IllegalStateException(it.message ?: "Shizuku could not write the depot file.", it)
                        }
                    }
                    else -> {
                        val rootPath = entry.rootPath
                            ?: throw IllegalStateException("The indexed root path for ${entry.relativePath} is missing. Re-index the depot.")
                        copyToRootPath(source, rootPath)
                    }
                }
                copyGameFileToFile(entry, verificationFile)
                if (!filesAreEqual(source, verificationFile)) {
                    throw IllegalStateException("Read-back verification failed for ${entry.relativePath}.")
                }
            }
            try {
                writeAndVerify(stagedFile)
            } catch (writeError: Exception) {
                try {
                    writeAndVerify(originalFile)
                } catch (rollbackError: Exception) {
                    throw IllegalStateException(
                        (writeError.message ?: "The depot write failed.") +
                            " WARNING: the original file could not be restored: " +
                            (rollbackError.message ?: "rollback failed")
                    )
                }
                throw IllegalStateException(
                    (writeError.message ?: "The depot write failed.") + " The original file was restored."
                )
            }
            if (originalFile.length() <= 12L * 1024L * 1024L &&
                stagedFile.length() <= 12L * 1024L * 1024L
            ) {
                runCatching {
                    Rr3WorkshopStore.recordRevision(
                        this, editorName, entry.relativePath,
                        originalFile.readBytes(), stagedFile.readBytes(),
                        changedFields.ifEmpty { listOf("edited depot file") }
                    )
                }
            }
            indexedGameFiles = indexedGameFiles.map {
                if (it.relativePath.equals(entry.relativePath, ignoreCase = true)) {
                    it.copy(sizeBytes = stagedFile.length())
                } else it
            }
            saveRr3IndexCache(depotPath, backend, indexedGameFiles, rr3IndexedCars, rr3CarCatalogStatus)
        } finally {
            originalFile.delete()
            verificationFile.delete()
        }
    }

    private fun nativeWorkspaceFingerprints(
        workspaceDir: File,
        assetPaths: Array<String>
    ): Map<String, String> {
        return assetPaths.mapNotNull { rawPath ->
            val relativePath = rawPath.replace('\\', '/').trimStart('/')
            if (!Rr3EditorLogic.isSafeDepotRelativePath(relativePath)) return@mapNotNull null
            val stagedFile = File(workspaceDir, relativePath)
            if (!stagedFile.isFile) return@mapNotNull null
            relativePath.lowercase(Locale.ROOT) to sha256File(stagedFile)
        }.toMap()
    }

    @Synchronized
    private fun writeDepotPackageFromDirectory(
        outputDirectory: File,
        editorName: String,
        expectedOriginalHashes: Map<String, String> = emptyMap()
    ): List<String> {
        require(outputDirectory.isDirectory) { "The staged package directory is missing." }
        val backend = preferences.getString("game_data_backend", "root") ?: "root"
        val depotPath = preferences.getString("game_data_root_dir", null)
            ?: throw IllegalStateException("The RR3 depot location is no longer configured. Re-index the depot.")
        val files = outputDirectory.walkTopDown().filter { it.isFile }.toList()
            .sortedBy { it.relativeTo(outputDirectory).invariantSeparatorsPath.lowercase(Locale.ROOT) }
        require(files.isNotEmpty()) { "The staged package contains no files." }
        require(files.size <= 10_000) { "The staged package contains too many files." }

        data class PackageItem(
            val source: File,
            val relativePath: String,
            val existing: GameDataFile?,
            val backup: File?
        )

        val normalizedPaths = HashSet<String>()
        val items = ArrayList<PackageItem>(files.size)
        for (source in files) {
            val relativePath = source.relativeTo(outputDirectory).invariantSeparatorsPath
            val segments = relativePath.split('/')
            require(relativePath.isNotBlank() && !relativePath.startsWith("/") &&
                '\\' !in relativePath &&
                segments.all { it.isNotBlank() && it != "." && it != ".." }) {
                "The package contains an unsafe depot path: $relativePath"
            }
            val normalized = relativePath.lowercase(Locale.ROOT)
            require(normalizedPaths.add(normalized)) { "The package contains duplicate path: $relativePath" }
            val existing = indexedGameFiles.firstOrNull {
                it.relativePath.equals(relativePath, ignoreCase = true)
            }
            val expectedHash = expectedOriginalHashes[normalized]
            if (expectedHash != null && existing == null) {
                items.forEach { it.backup?.delete() }
                throw IllegalStateException(
                    "$relativePath existed when this package was prepared but is missing from the live depot index. " +
                        "Re-index the depot and rebuild the package rather than installing against a stale copy."
                )
            }
            val backup = if (existing != null) newCacheFile("rr3-package-backup") else null
            if (existing != null) {
                try {
                    copyGameFileToFile(existing, backup!!)
                    if (expectedHash != null && !expectedHash.equals(sha256File(backup), ignoreCase = true)) {
                        throw IllegalStateException(
                            "${existing.relativePath} changed while the package was being prepared. " +
                                "The newer depot file was not overwritten; rebuild the package and retry."
                        )
                    }
                } catch (error: Exception) {
                    backup?.delete()
                    items.forEach { it.backup?.delete() }
                    throw IllegalStateException(
                        error.message ?: "Could not create or verify a rollback copy of ${existing.relativePath}."
                    )
                }
            }
            items.add(PackageItem(source, relativePath, existing, backup))
        }

        val written = ArrayList<PackageItem>()
        val resolvedEntries = LinkedHashMap<String, GameDataFile>()

        fun entryFor(item: PackageItem, safUri: Uri? = null): GameDataFile {
            val existing = item.existing
            if (existing != null) {
                return existing.copy(
                    uri = safUri ?: existing.uri,
                    sizeBytes = item.source.length()
                )
            }
            val absolutePath = if (backend == "saf") null else {
                val root = File(depotPath).canonicalFile
                val target = File(root, item.relativePath).canonicalFile
                val prefix = root.path.trimEnd(File.separatorChar) + File.separator
                if (!target.path.startsWith(prefix)) {
                    throw SecurityException("The package path escaped the selected depot: ${item.relativePath}")
                }
                target.path
            }
            return GameDataFile(
                name = item.relativePath.substringAfterLast('/'),
                relativePath = item.relativePath,
                uri = safUri,
                sizeBytes = item.source.length(),
                rootPath = absolutePath,
                depotRootPath = if (backend == "saf") null else depotPath,
                isShizuku = backend == "shizuku"
            )
        }

        fun writeAndVerify(item: PackageItem): GameDataFile {
            var safUri: Uri? = null
            when (backend) {
                "saf" -> {
                    safUri = GameDataBrowser.writeFileFromFile(
                        contentResolver, Uri.parse(depotPath), item.relativePath, item.source,
                        createOnly = item.existing == null
                    )
                }
                "shizuku" -> {
                    val service = shizukuStorageService
                        ?: throw IllegalStateException("Shizuku disconnected. Start it again and retry.")
                    val pipe = ParcelFileDescriptor.createPipe()
                    val failure = AtomicReference<Exception?>(null)
                    val writer = Thread {
                        try {
                            service.writeFile(depotPath, item.relativePath, pipe[0], item.existing == null)
                        } catch (error: Exception) {
                            failure.set(error)
                            runCatching { pipe[0].close() }
                        }
                    }
                    writer.start()
                    try {
                        ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { destination ->
                            FileInputStream(item.source).use { input -> input.copyTo(destination, 512 * 1024) }
                            destination.flush()
                        }
                    } catch (error: Exception) {
                        runCatching { pipe[1].close() }
                        throw error
                    }
                    writer.join()
                    failure.get()?.let {
                        throw IllegalStateException(it.message ?: "Shizuku could not write ${item.relativePath}.", it)
                    }
                }
                else -> {
                    val root = File(depotPath).canonicalFile
                    val target = File(root, item.relativePath).canonicalFile
                    val prefix = root.path.trimEnd(File.separatorChar) + File.separator
                    if (!target.path.startsWith(prefix)) {
                        throw SecurityException("The package path escaped the selected depot: ${item.relativePath}")
                    }
                    if (item.existing == null && target.exists()) {
                        throw IllegalStateException("An unindexed file already exists at ${item.relativePath}. Re-index the depot before installing.")
                    }
                    val parent = target.parentFile
                        ?: throw IllegalStateException("The package path has no parent directory.")
                    runRootCommand("mkdir -p -- ${shellQuote(parent.path)}")
                    copyToRootPath(item.source, target.path)
                }
            }
            val targetEntry = entryFor(item, safUri)
            val verification = newCacheFile("rr3-package-verify")
            try {
                copyGameFileToFile(targetEntry, verification)
                if (!filesAreEqual(item.source, verification)) {
                    throw IllegalStateException("Read-back verification failed for ${item.relativePath}.")
                }
            } finally {
                verification.delete()
            }
            return targetEntry
        }

        try {
            for (item in items) {
                written.add(item)
                resolvedEntries[item.relativePath.lowercase(Locale.ROOT)] = writeAndVerify(item)
            }
        } catch (writeError: Exception) {
            val rollbackErrors = ArrayList<String>()
            for (item in written.asReversed()) {
                try {
                    if (item.existing != null && item.backup != null) {
                        writeAndVerify(item.copy(source = item.backup))
                    } else {
                        when (backend) {
                            "saf" -> {
                                if (!GameDataBrowser.deleteFile(
                                        contentResolver, Uri.parse(depotPath), item.relativePath
                                    )
                                ) throw IllegalStateException("Could not remove the newly created SAF document.")
                            }
                            "shizuku" -> {
                                val service = shizukuStorageService
                                    ?: throw IllegalStateException("Shizuku disconnected during rollback.")
                                service.deleteFile(depotPath, item.relativePath)
                            }
                            else -> {
                                val root = File(depotPath).canonicalFile
                                val target = File(root, item.relativePath).canonicalFile
                                val prefix = root.path.trimEnd(File.separatorChar) + File.separator
                                if (!target.path.startsWith(prefix)) throw SecurityException("Rollback path escaped depot.")
                                runRootCommand("rm -f -- ${shellQuote(target.path)}")
                            }
                        }
                    }
                } catch (rollbackError: Exception) {
                    rollbackErrors.add(item.relativePath + ": " + (rollbackError.message ?: "rollback failed"))
                }
            }
            items.forEach { it.backup?.delete() }
            if (rollbackErrors.isNotEmpty()) {
                throw IllegalStateException(
                    (writeError.message ?: "The package installation failed.") +
                        " WARNING: rollback was incomplete: " + rollbackErrors.joinToString("; ")
                )
            }
            throw IllegalStateException(
                (writeError.message ?: "The package installation failed.") +
                    " All earlier package changes were restored."
            )
        }

        val updated = indexedGameFiles.map { entry ->
            resolvedEntries[entry.relativePath.lowercase(Locale.ROOT)] ?: entry
        }
        val additions = resolvedEntries.filterKeys { key ->
            indexedGameFiles.none { it.relativePath.equals(key, ignoreCase = true) }
        }.values
        indexedGameFiles = updated + additions
        for (item in items) {
            val existing = item.existing ?: continue
            val backup = item.backup ?: continue
            if (backup.length() <= 12L * 1024L * 1024L &&
                item.source.length() <= 12L * 1024L * 1024L
            ) {
                runCatching {
                    Rr3WorkshopStore.recordRevision(
                        this, editorName, item.relativePath,
                        backup.readBytes(), item.source.readBytes(), listOf("package update")
                    )
                }
            }
        }
        runCatching { saveRr3IndexCache(depotPath, backend, indexedGameFiles, rr3IndexedCars, rr3CarCatalogStatus) }
        items.forEach { it.backup?.delete() }
        return items.map { it.relativePath }
    }

    private fun unwrappedGameFile(
        entry: GameDataFile,
        source: ByteArray,
        requireContainer: Boolean = false
    ): Pair<String, ByteArray> {
        val lower = entry.name.lowercase()
        if (!lower.endsWith(".z") && !lower.endsWith(".bin")) {
            if (requireContainer) throw IllegalStateException("This file is not an RR3 .z/.bin container.")
            return entry.name to source
        }
        val output = NativeBridge.nativeUnwrapRr3Asset(entry.name, source)
        if (output == null) {
            if (lower.endsWith(".z") || requireContainer) {
                throw IllegalStateException("The RR3 .z/.bin container could not be unpacked.")
            }
            // Some RR3 .bin files are data files rather than frame containers.
            return entry.name to source
        }
        val name = entry.name.removeSuffixIgnoreCaseLocal(".bin")
            .removeSuffixIgnoreCaseLocal(".z")
        return name to output
    }
    private fun exportGameFile(entry: GameDataFile, unwrapOnly: Boolean) {
        gameFilesStatus.text = "Reading ${entry.relativePath}…"
        Rr3BackgroundExecutor.execute {
            try {
                val source = readGameFile(entry)
                val (name, bytes) = if (unwrapOnly) {
                    unwrappedGameFile(entry, source, requireContainer = true)
                } else {
                    entry.name to source
                }
                pendingTransformedFile?.delete()
                pendingTransformedFile = null
                pendingTransformedData = bytes
                pendingTransformedName = name
                pendingOutputForDataEditor = false
                pendingOutputForBrowser = true
                pendingOutputForCarEditor = false
                runOnUiThread {
                    gameFilesStatus.text = "Ready to export ${bytes.size} bytes."
                    launchRr3OutputPicker()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    gameFilesStatus.text = e.message ?: "Could not read the selected RR3 file."
                }
            }
        }
    }
    private fun decodeGameDataFile(entry: GameDataFile) {
        gameFilesStatus.text = "Decoding ${entry.relativePath}…"
        val fileExtension = entry.name.substringAfterLast('.', "").lowercase()
        if (entry.name.equals("events.dat", ignoreCase = true) ||
            entry.name.equals("events.dat.nct", ignoreCase = true)
        ) {
            Rr3BackgroundExecutor.execute {
                val sourceFile = newCacheFile("rr3-events-source")
                val outputFile = newCacheFile("rr3-events-plain", ".dat")
                try {
                    copyGameFileToFile(entry, sourceFile)
                    val detail = decodeCareerFile(sourceFile, entry.name, outputFile)
                    pendingTransformedData = null
                    pendingTransformedFile?.delete()
                    pendingTransformedFile = outputFile
                    pendingTransformedSize = outputFile.length()
                    pendingTransformedName = "events.dat"
                    pendingOutputForDataEditor = false
                    pendingOutputForBrowser = true
                    pendingOutputForCarEditor = false
                    runOnUiThread {
                        gameFilesStatus.text = detail + " Choose an output file."
                        launchRr3OutputPicker()
                    }
                } catch (error: Exception) {
                    outputFile.delete()
                    runOnUiThread {
                        gameFilesStatus.text = error.message ?: "Could not decode the RR3 career file."
                    }
                } catch (error: OutOfMemoryError) {
                    outputFile.delete()
                    runOnUiThread {
                        gameFilesStatus.text = "Android ran out of memory while processing events.dat. The depot original was not changed."
                    }
                } finally {
                    sourceFile.delete()
                }
            }
            return
        }
        if (fileExtension == "nct") {
            Rr3BackgroundExecutor.execute {
                val outputFile = newCacheFile("rr3-decoded")
                try {
                    val size = transformGameFileToCache(entry, outputFile)
                    pendingTransformedData = null
                    pendingTransformedFile?.delete()
                    pendingTransformedFile = outputFile
                    pendingTransformedSize = size
                    pendingTransformedName = entry.name.substringBeforeLast('.', entry.name)
                    pendingOutputForDataEditor = false
                    pendingOutputForBrowser = true
                    pendingOutputForCarEditor = false
                    runOnUiThread {
                        gameFilesStatus.text = "Decoded $size bytes using streaming NCT. Choose an output file."
                        launchRr3OutputPicker()
                    }
                } catch (e: Exception) {
                    outputFile.delete()
                    runOnUiThread { gameFilesStatus.text = e.message ?: "RR3 data decoding failed." }
                } catch (e: OutOfMemoryError) {
                    outputFile.delete()
                    runOnUiThread { gameFilesStatus.text = "Android ran out of memory while decoding this file." }
                }
            }
            return
        }
        Rr3BackgroundExecutor.execute {
            try {
                val source = readGameFile(entry)
                val (name, unpacked) = unwrappedGameFile(entry, source)
                val extension = name.substringAfterLast('.', "").lowercase()
                val output = when (extension) {
                    "gui" -> {
                        val plain = unpacked.size >= 5 &&
                            unpacked.copyOfRange(0, 5).toString(Charsets.US_ASCII) == "<?xml"
                        if (plain) unpacked else NativeBridge.nativeTransformRr3Data(unpacked)
                            ?: throw IllegalStateException(NativeBridge.nativeGetRr3TransformError())
                    }
                    "xml" -> NativeBridge.nativeTransformRr3Data(unpacked)
                        ?: throw IllegalStateException(NativeBridge.nativeGetRr3TransformError())
                    "nct", "bin" -> NativeBridge.nativeTransformRr3Data(unpacked)
                        ?: throw IllegalStateException(NativeBridge.nativeGetRr3TransformError())
                    else -> unpacked
                }
                val outputName = when (extension) {
                    "gui" -> name.substringBeforeLast('.', name) + ".xml"
                    "xml" -> name.substringBeforeLast('.', name) + ".gui"
                    "nct" -> name.substringBeforeLast('.', name)
                    else -> name
                }
                pendingTransformedFile?.delete()
                pendingTransformedFile = null
                pendingTransformedData = output
                pendingTransformedName = outputName
                pendingOutputForDataEditor = false
                pendingOutputForBrowser = true
                pendingOutputForCarEditor = false
                runOnUiThread {
                    gameFilesStatus.text = "Decoded ${output.size} bytes. Choose an output file."
                    launchRr3OutputPicker()
                }
            } catch (e: Exception) {
                runOnUiThread { gameFilesStatus.text = e.message ?: "RR3 data decoding failed." }
            } catch (e: OutOfMemoryError) {
                runOnUiThread { gameFilesStatus.text = "Android ran out of memory while decoding this file. Close other apps and retry." }
            }
        }
    }
    private fun decodeGameTextFile(entry: GameDataFile) {
        gameFilesStatus.text = "Reading RR3 game text…"
        Rr3BackgroundExecutor.execute {
            try {
                val source = readGameFile(entry)
                val (name, unpacked) = unwrappedGameFile(entry, source)
                val alreadyPlain = NativeBridge.nativeRr3TextIsPlain(unpacked)
                val output = if (alreadyPlain) unpacked else
                    NativeBridge.nativeTransformRr3Text(unpacked)
                        ?: throw IllegalStateException("The RR3 game-text transform failed.")
                pendingTransformedFile?.delete()
                pendingTransformedFile = null
                pendingTransformedData = output
                pendingTransformedName = name
                pendingOutputForDataEditor = false
                pendingOutputForBrowser = true
                pendingOutputForCarEditor = false
                runOnUiThread {
                    gameFilesStatus.text = "Decoded ${output.size} bytes. Choose an output file."
                    launchRr3OutputPicker()
                }
            } catch (e: Exception) {
                runOnUiThread { gameFilesStatus.text = e.message ?: "RR3 game-text decoding failed." }
            }
        }
    }
    private fun convertGameAudio(entry: GameDataFile) {
        gameFilesStatus.text = "Converting RR3 audio to WAV…"
        Rr3BackgroundExecutor.execute {
            try {
                val source = readGameFile(entry)
                val (name, unpacked) = unwrappedGameFile(entry, source)
                val wav = NativeBridge.nativeConvertRr3Audio(name, unpacked)
                    ?: throw IllegalStateException(NativeBridge.nativeGetRr3AudioError())
                pendingTransformedFile?.delete()
                pendingTransformedFile = null
                pendingTransformedData = wav
                pendingTransformedName = name.substringBeforeLast('.', name) + ".wav"
                pendingOutputForDataEditor = false
                pendingOutputForBrowser = true
                pendingOutputForCarEditor = false
                runOnUiThread {
                    gameFilesStatus.text = "Converted ${wav.size} bytes of WAV audio. Choose an output file."
                    launchRr3OutputPicker()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    gameFilesStatus.text = e.message ?: "RR3 audio conversion failed."
                }
            }
        }
    }
    private fun extractGameAudioBank(entry: GameDataFile) {
        gameFilesStatus.text = "Extracting Wwise audio bank…"
        Rr3BackgroundExecutor.execute {
            var archiveFile: File? = null
            try {
                val source = readGameFile(entry)
                val (name, bankBytes) = unwrappedGameFile(entry, source)
                val inspection = JSONObject(NativeBridge.nativeInspectRr3AudioBank(bankBytes))
                if (!inspection.optBoolean("ok")) {
                    throw IllegalStateException(
                        inspection.optString("error").takeIf { it.isNotBlank() }
                            ?: NativeBridge.nativeGetRr3AudioError()
                    )
                }
                val entries = inspection.optJSONArray("entries")
                    ?: throw IllegalStateException("The Wwise bank did not return an embedded-sound list.")
                val externalSourceCount = inspection.optJSONArray("sources")?.length() ?: 0
                if (entries.length() == 0) {
                    val detail = if (externalSourceCount > 0) {
                        " It references $externalSourceCount external media ID(s), which are stored separately in the depot."
                    } else {
                        ""
                    }
                    throw IllegalStateException("This bank contains no embedded audio files.$detail")
                }
                val bankName = name.substringBeforeLast('.', name)
                    .substringAfterLast('/')
                    .replace(Regex("[^A-Za-z0-9._-]"), "_")
                    .ifBlank { "rr3_audio_bank" }
                val outputArchive = File(cacheDir, "rr3-bank-${System.currentTimeMillis()}.zip")
                archiveFile = outputArchive
                val usedIds = mutableSetOf<String>()
                var wavCount = 0
                ZipOutputStream(FileOutputStream(outputArchive)).use { archive ->
                    for (index in 0 until entries.length()) {
                        val sound = entries.getJSONObject(index)
                        val id = sound.optLong("id", -1L)
                        val offset = sound.optLong("offset", -1L)
                        val size = sound.optLong("size", -1L)
                        if (id < 0L || offset < 0L || size <= 0L ||
                            size > Int.MAX_VALUE.toLong() ||
                            offset > bankBytes.size.toLong() - size) {
                            throw IllegalStateException("SoundBank entry $index has an invalid data range.")
                        }
                        val kind = sound.optString("kind", "bin").lowercase(Locale.ROOT)
                        val extension = when (kind) {
                            "wem" -> "wem"
                            "gnsu" -> "gnsu"
                            else -> "bin"
                        }
                        val baseId = id.toString()
                        val fileStem = if (usedIds.add(baseId)) {
                            baseId
                        } else {
                            "$baseId-${index + 1}".also { usedIds.add(it) }
                        }
                        val start = offset.toInt()
                        val count = size.toInt()
                        val rawName = "$bankName/$fileStem.$extension"
                        // Preserve the exact original payload for every bank entry.
                        archive.putNextEntry(ZipEntry(rawName))
                        archive.write(bankBytes, start, count)
                        archive.closeEntry()
                        // Add a WAV sidecar when the Android-native decoder supports
                        // the embedded WEM/GNSU codec. Unsupported Wwise Vorbis stays
                        // available as its original .wem file.
                        if (kind == "wem" || kind == "gnsu") {
                            val soundBytes = bankBytes.copyOfRange(start, start + count)
                            val wav = NativeBridge.nativeConvertRr3Audio(
                                "$fileStem.$extension",
                                soundBytes
                            )
                            if (wav != null && wav.isNotEmpty()) {
                                archive.putNextEntry(ZipEntry("$bankName/$fileStem.wav"))
                                archive.write(wav)
                                archive.closeEntry()
                                wavCount++
                            }
                        }
                    }
                    inspection.put("sourceFile", entry.relativePath)
                    inspection.put("wavSidecars", wavCount)
                    inspection.put(
                        "extractionNote",
                        "Original embedded payloads are preserved. WAV sidecars are added only when this Android build can decode the sound codec; unsupported Wwise Vorbis remains as .wem."
                    )
                    archive.putNextEntry(ZipEntry("$bankName/bank-info.json"))
                    archive.write(inspection.toString(2).toByteArray(Charsets.UTF_8))
                    archive.closeEntry()
                }
                val readyFile = outputArchive
                if (!readyFile.isFile || readyFile.length() <= 0L) {
                    throw IllegalStateException("The extracted bank archive is empty.")
                }
                pendingTransformedFile?.delete()
                pendingTransformedData = null
                pendingTransformedFile = readyFile
                pendingTransformedName = "${bankName}_sounds.zip"
                pendingOutputForDataEditor = false
                pendingOutputForBrowser = true
                pendingOutputForCarEditor = false
                runOnUiThread {
                    gameFilesStatus.text =
                        "Extracted ${entries.length()} embedded sound(s); created $wavCount WAV sidecar(s). Save the ZIP to keep the original audio files."
                    launchRr3OutputPicker()
                }
            } catch (e: Exception) {
                archiveFile?.delete()
                runOnUiThread {
                    gameFilesStatus.text = e.message ?: "Wwise audio-bank extraction failed."
                }
            }
        }
    }
    private fun editGamePoints(entry: GameDataFile) {
        gameFilesStatus.text = "Reading car points…"
        Rr3BackgroundExecutor.execute {
            try {
                val source = readGameFile(entry)
                val (innerName, pointsBytes) = unwrappedGameFile(entry, source)
                val inspection = JSONObject(NativeBridge.nativeInspectRr3Points(pointsBytes))
                if (!inspection.optBoolean("ok")) {
                    throw IllegalStateException(
                        inspection.optString("error").takeIf { it.isNotBlank() }
                            ?: NativeBridge.nativeGetRr3PointsError()
                    )
                }
                val array = inspection.optJSONArray("points")
                    ?: throw IllegalStateException("The .points file did not return a point list.")
                val points = ArrayList<EditableRr3Hardpoint>(array.length())
                for (index in 0 until array.length()) {
                    val item = array.getJSONObject(index)
                    val basisJson = item.optJSONArray("basis")
                    val basis = FloatArray(9) { column ->
                        basisJson?.optDouble(column, if (column % 4 == 0) 1.0 else 0.0)?.toFloat()
                            ?: if (column % 4 == 0) 1f else 0f
                    }
                    points.add(
                        EditableRr3Hardpoint(
                            name = item.optString("name"),
                            x = item.optDouble("x").toFloat(),
                            y = item.optDouble("y").toFloat(),
                            z = item.optDouble("z").toFloat(),
                            hinge = item.optBoolean("hinge"),
                            basis = basis
                        )
                    )
                }
                if (points.isEmpty()) throw IllegalStateException("No editable points were found.")
                runOnUiThread {
                    gameFilesStatus.text = "Loaded ${points.size} car points."
                    showRr3PointsEditor(entry, innerName, pointsBytes, points)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    gameFilesStatus.text = e.message ?: "Could not open the car points file."
                }
            }
        }
    }
    private fun showRr3PointsEditor(
        entry: GameDataFile,
        innerName: String,
        original: ByteArray,
        points: ArrayList<EditableRr3Hardpoint>
    ) {
        val originalPoints = points.map { point ->
            EditableRr3Hardpoint(
                point.name, point.x, point.y, point.z, point.hinge, point.basis.copyOf()
            )
        }
        var selected = 0
        val rowViews = ArrayList<TextView>(points.size)
        val names = points.map { it.name }.toTypedArray()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        root.addView(
            text(
                "${entry.relativePath} · ${points.size} points",
                11, UiPalette.accent, bold = true
            ),
            matchWrap(bottom = 6)
        )
        root.addView(
            text(
                "These are named 3D hardpoints used by the car asset, not performance settings. Tap a point, then edit its X/Y/Z position or nudge it. HINGE_ points also store orientation. Export creates a separate edited file; the original stays untouched.",
                12, UiPalette.textMuted
            ),
            matchWrap(bottom = 10)
        )
        val listScroll = ScrollView(this).apply {
            isFillViewport = false
            isNestedScrollingEnabled = true
            isVerticalScrollBarEnabled = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            background = rounded(UiPalette.background, dp(10).toFloat())
            setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE ->
                        view.parent?.requestDisallowInterceptTouchEvent(true)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                        view.parent?.requestDisallowInterceptTouchEvent(false)
                }
                false
            }
        }
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        listScroll.addView(list)
        root.addView(listScroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(235)
        ).apply { bottomMargin = dp(10) })
        val selectedTitle = text("", 13, UiPalette.text, bold = true)
        root.addView(selectedTitle, matchWrap(bottom = 4))
        val coordRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val xField = editBox("X", "", true)
        val yField = editBox("Y", "", true)
        val zField = editBox("Z", "", true)
        for ((index, field) in listOf(xField, yField, zField).withIndex()) {
            coordRow.addView(field, LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                if (index > 0) marginStart = dp(6)
            })
        }
        root.addView(
            text("Selected point position · enter model coordinates", 11, UiPalette.textMuted),
            matchWrap(bottom = 4)
        )
        root.addView(coordRow, matchWrap(bottom = 8))
        val setRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val setButton = actionButton("Apply coordinates") { }
        val mirrorCheck = android.widget.CheckBox(this).apply {
            text = "Mirror twin"
            textSize = 12f
            setTextColor(UiPalette.text)
            buttonTintList = android.content.res.ColorStateList.valueOf(UiPalette.accent)
            isChecked = true
        }
        setRow.addView(setButton, LinearLayout.LayoutParams(0, -2, 1f).apply {
            marginEnd = dp(8)
        })
        setRow.addView(mirrorCheck, LinearLayout.LayoutParams(-2, -2))
        root.addView(setRow, matchWrap(bottom = 8))
        val nudgeHeader = text("Move point · choose a step, then tap an axis direction", 12, UiPalette.accent, bold = true)
        root.addView(nudgeHeader, matchWrap(bottom = 4))
        val stepRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        stepRow.addView(text("Step", 12, UiPalette.textMuted), LinearLayout.LayoutParams(dp(42), -2))
        val stepSpinner = Spinner(this)
        val stepLabels = listOf("1 mm", "5 mm", "1 cm", "5 cm", "10 cm")
        stepSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, stepLabels
        )
        stepSpinner.setSelection(2)
        stepRow.addView(stepSpinner, LinearLayout.LayoutParams(0, dp(44), 1f))
        root.addView(stepRow, matchWrap(bottom = 4))
        val nudgeRow1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val nudgeRow2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val nudgeButtons = arrayOf(
            actionButton("X −") { },
            actionButton("X +") { },
            actionButton("Y −") { },
            actionButton("Y +") { },
            actionButton("Z −") { },
            actionButton("Z +") { }
        )
        for (index in 0..2) {
            nudgeRow1.addView(nudgeButtons[index * 2], LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginEnd = dp(5)
            })
            nudgeRow2.addView(nudgeButtons[index * 2 + 1], LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginEnd = dp(5)
            })
        }
        // Arrange pairs as X-/X+, Y-/Y+, Z-/Z+ in two compact rows.
        nudgeRow1.removeAllViews()
        nudgeRow2.removeAllViews()
        for (index in listOf(0, 2, 4)) {
            nudgeRow1.addView(nudgeButtons[index], LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginEnd = dp(5)
            })
            nudgeRow2.addView(nudgeButtons[index + 1], LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginEnd = dp(5)
            })
        }
        root.addView(nudgeRow1, matchWrap(bottom = 4))
        root.addView(nudgeRow2, matchWrap(bottom = 10))
        val hingeTitle = text("Hinge orientation · HINGE_ points only", 12, UiPalette.accent, bold = true)
        root.addView(hingeTitle, matchWrap(bottom = 3))
        val hingeInfo = text("", 11, UiPalette.textMuted)
        root.addView(hingeInfo, matchWrap(bottom = 5))
        val angleSpinner = Spinner(this)
        val angleLabels = listOf("1°", "5°", "15°", "45°", "90°")
        angleSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, angleLabels
        )
        angleSpinner.setSelection(1)
        root.addView(angleSpinner, matchWrap(bottom = 5))
        val rotateRow1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val rotateRow2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val rotateButtons = arrayOf(
            actionButton("Rotate X −") { },
            actionButton("Rotate X +") { },
            actionButton("Rotate Y −") { },
            actionButton("Rotate Y +") { },
            actionButton("Rotate Z −") { },
            actionButton("Rotate Z +") { }
        )
        for (index in listOf(0, 2, 4)) {
            rotateRow1.addView(rotateButtons[index], LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginEnd = dp(5)
            })
            rotateRow2.addView(rotateButtons[index + 1], LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginEnd = dp(5)
            })
        }
        root.addView(rotateRow1, matchWrap(bottom = 4))
        root.addView(rotateRow2, matchWrap(bottom = 12))
        fun formatCoordinate(value: Float): String = String.format(Locale.US, "%.4f", value)
        fun updateRow(index: Int) {
            val point = points[index]
            rowViews[index].text = point.name + (if (point.hinge) "  · hinge" else "") +
                "     " + formatCoordinate(point.x) + ", " +
                formatCoordinate(point.y) + ", " + formatCoordinate(point.z)
            rowViews[index].setTextColor(if (index == selected) UiPalette.text else UiPalette.textSecondary)
            rowViews[index].background = rounded(
                if (index == selected) UiPalette.danger else Color.TRANSPARENT,
                dp(7).toFloat()
            )
        }
        fun updateAllRows() { for (i in points.indices) updateRow(i) }
        fun updateHingeInfo() {
            val point = points[selected]
            if (!point.hinge) {
                hingeInfo.text = "Position only. The game reads orientation only from HINGE_ records."
                hingeInfo.alpha = 0.65f
                for (button in rotateButtons) button.isEnabled = false
                angleSpinner.isEnabled = false
            } else {
                val b = point.basis
                val yaw = Math.toDegrees(kotlin.math.atan2((-b[0]).toDouble(), (-b[2]).toDouble()))
                val pitch = Math.toDegrees(kotlin.math.asin(b[1].toDouble().coerceIn(-1.0, 1.0)))
                val roll = Math.toDegrees(kotlin.math.atan2(b[4].toDouble(), b[7].toDouble()))
                hingeInfo.text = String.format(
                    Locale.US, "Turn: yaw %.1f°, pitch %.1f°, roll %.1f°", yaw, pitch, roll
                )
                hingeInfo.alpha = 1f
                for (button in rotateButtons) button.isEnabled = true
                angleSpinner.isEnabled = true
            }
        }
        fun selectPoint(index: Int) {
            selected = index.coerceIn(points.indices)
            val point = points[selected]
            selectedTitle.text = point.name
            xField.setText(formatCoordinate(point.x))
            yField.setText(formatCoordinate(point.y))
            zField.setText(formatCoordinate(point.z))
            updateAllRows()
            updateHingeInfo()
        }
        fun twinIndex(index: Int): Int {
            val name = points[index].name
            val alternatives = listOf(
                "LEFT" to "RIGHT", "RIGHT" to "LEFT",
                "_FL" to "_FR", "_FR" to "_FL",
                "_BL" to "_BR", "_BR" to "_BL",
                "_RL" to "_RR", "_RR" to "_RL"
            )
            for ((from, to) in alternatives) {
                val at = name.indexOf(from)
                if (at >= 0) {
                    val twinName = name.replaceRange(at, at + from.length, to)
                    val found = points.indexOfFirst { it.name == twinName }
                    if (found >= 0) return found
                }
            }
            return -1
        }
        fun updateTwinPosition(index: Int, before: FloatArray, after: FloatArray) {
            if (!mirrorCheck.isChecked) return
            val twin = twinIndex(index)
            if (twin < 0) return
            points[twin].x -= after[0] - before[0]
            points[twin].y += after[1] - before[1]
            points[twin].z += after[2] - before[2]
            updateRow(twin)
        }
        fun applyPosition(values: FloatArray) {
            val point = points[selected]
            val before = floatArrayOf(point.x, point.y, point.z)
            point.x = values[0]
            point.y = values[1]
            point.z = values[2]
            updateTwinPosition(selected, before, values)
            selectPoint(selected)
        }
        fun parseFields(): FloatArray? {
            val fields = listOf(xField, yField, zField)
            val result = FloatArray(3)
            for (i in fields.indices) {
                val value = fields[i].text.toString().trim().toFloatOrNull()
                if (value == null || !value.isFinite()) return null
                result[i] = value
            }
            return result
        }
        fun moveBy(axis: Int, direction: Int) {
            val step = listOf(0.001f, 0.005f, 0.01f, 0.05f, 0.1f)
                .getOrElse(stepSpinner.selectedItemPosition.coerceAtLeast(0)) { 0.01f }
            val point = points[selected]
            val values = floatArrayOf(point.x, point.y, point.z)
            values[axis] += step * direction
            applyPosition(values)
        }
        fun rotateBasis(point: EditableRr3Hardpoint, axis: Int, direction: Int) {
            val angle = Math.toRadians(
                listOf(1.0, 5.0, 15.0, 45.0, 90.0)
                    .getOrElse(angleSpinner.selectedItemPosition.coerceAtLeast(0)) { 5.0 }
            ) * direction
            val c = kotlin.math.cos(angle).toFloat()
            val s = kotlin.math.sin(angle).toFloat()
            val matrix = FloatArray(9) { if (it % 4 == 0) 1f else 0f }
            val i = (axis + 1) % 3
            val j = (axis + 2) % 3
            matrix[i * 3 + i] = c
            matrix[i * 3 + j] = -s
            matrix[j * 3 + i] = s
            matrix[j * 3 + j] = c
            val old = point.basis.copyOf()
            for (r in 0..2) for (k in 0..2) {
                point.basis[r * 3 + k] =
                    matrix[k * 3] * old[r * 3] +
                    matrix[k * 3 + 1] * old[r * 3 + 1] +
                    matrix[k * 3 + 2] * old[r * 3 + 2]
            }
        }
        fun rotateHinge(axis: Int, direction: Int) {
            val point = points[selected]
            if (!point.hinge) return
            rotateBasis(point, axis, direction)
            if (mirrorCheck.isChecked) {
                val twin = twinIndex(selected)
                if (twin >= 0 && points[twin].hinge) {
                    val angle = Math.toRadians(
                        listOf(1.0, 5.0, 15.0, 45.0, 90.0)
                            .getOrElse(angleSpinner.selectedItemPosition.coerceAtLeast(0)) { 5.0 }
                    ) * direction
                    val c = kotlin.math.cos(angle).toFloat()
                    val s = kotlin.math.sin(angle).toFloat()
                    val matrix = FloatArray(9) { if (it % 4 == 0) 1f else 0f }
                    val i = (axis + 1) % 3
                    val j = (axis + 2) % 3
                    matrix[i * 3 + i] = c
                    matrix[i * 3 + j] = -s
                    matrix[j * 3 + i] = s
                    matrix[j * 3 + j] = c
                    for (k in 0..2) {
                        matrix[k] = -matrix[k]
                        matrix[k * 3] = -matrix[k * 3]
                    }
                    val old = points[twin].basis.copyOf()
                    for (r in 0..2) for (k in 0..2) {
                        points[twin].basis[r * 3 + k] =
                            matrix[k * 3] * old[r * 3] +
                            matrix[k * 3 + 1] * old[r * 3 + 1] +
                            matrix[k * 3 + 2] * old[r * 3 + 2]
                    }
                }
            }
            updateHingeInfo()
            updateRow(selected)
            val twin = twinIndex(selected)
            if (twin >= 0) updateRow(twin)
        }
        nudgeButtons[0].setOnClickListener { moveBy(0, -1) }
        nudgeButtons[1].setOnClickListener { moveBy(0, 1) }
        nudgeButtons[2].setOnClickListener { moveBy(1, -1) }
        nudgeButtons[3].setOnClickListener { moveBy(1, 1) }
        nudgeButtons[4].setOnClickListener { moveBy(2, -1) }
        nudgeButtons[5].setOnClickListener { moveBy(2, 1) }
        rotateButtons[0].setOnClickListener { rotateHinge(0, -1) }
        rotateButtons[1].setOnClickListener { rotateHinge(0, 1) }
        rotateButtons[2].setOnClickListener { rotateHinge(1, -1) }
        rotateButtons[3].setOnClickListener { rotateHinge(1, 1) }
        rotateButtons[4].setOnClickListener { rotateHinge(2, -1) }
        rotateButtons[5].setOnClickListener { rotateHinge(2, 1) }
        for (index in points.indices) {
            val row = text("", 12, UiPalette.textSecondary).apply {
                setPadding(dp(9), dp(10), dp(9), dp(10))
                isClickable = true
                isFocusable = true
                setOnClickListener { selectPoint(index) }
            }
            rowViews.add(row)
            list.addView(row, matchWrap())
        }
        updateAllRows()
        setButton.setOnClickListener {
            val values = parseFields()
            if (values == null) {
                AlertDialog.Builder(this)
                    .setMessage("Enter valid finite X, Y and Z numbers.")
                    .setPositiveButton("OK", null)
                    .show()
            } else {
                applyPosition(values)
            }
        }
        selectPoint(0)
        val dialogScroll = ScrollView(this).apply {
            isFillViewport = true
            addView(root)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Car points editor")
            .setView(dialogScroll)
            .setNegativeButton("Close", null)
            .setPositiveButton("Build and export", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val pointNames = Array(points.size) { points[it].name }
                val positions = FloatArray(points.size * 3)
                val bases = FloatArray(points.size * 9)
                for (i in points.indices) {
                    val point = points[i]
                    positions[i * 3] = point.x
                    positions[i * 3 + 1] = point.y
                    positions[i * 3 + 2] = point.z
                    for (k in 0..8) bases[i * 9 + k] = point.basis[k]
                }
                val updated = NativeBridge.nativeUpdateRr3Points(
                    original, pointNames, positions, bases
                ) ?: run {
                    AlertDialog.Builder(this)
                        .setMessage(NativeBridge.nativeGetRr3PointsError())
                        .setPositiveButton("OK", null)
                        .show()
                    return@setOnClickListener
                }
                val needsZWrap = entry.name.endsWith(".z", ignoreCase = true)
                val finalBytes = if (needsZWrap) {
                    NativeBridge.nativeWrapRr3PointsZ(updated)
                        ?: run {
                            AlertDialog.Builder(this)
                                .setMessage("The edited points could not be rebuilt into the RR3 .z container.")
                                .setPositiveButton("OK", null)
                                .show()
                            return@setOnClickListener
                        }
                } else updated
                pendingTransformedFile?.delete()
                pendingTransformedFile = null
                pendingTransformedData = finalBytes
                pendingTransformedName = if (needsZWrap) entry.name else innerName
                pendingOutputForDataEditor = false
                pendingOutputForBrowser = true
                pendingOutputForCarEditor = false
                dialog.dismiss()
                gameFilesStatus.text =
                    "Prepared edited car points. The rebuilt file passed its native read-back check."
                launchRr3OutputPicker()
            }
        }
        dialog.show()
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.96f).toInt(),
            (resources.displayMetrics.heightPixels * 0.88f).toInt()
        )
    }
    private fun editGameDataFile(entry: GameDataFile) {
        closeDataEditorAction?.invoke()
        gameFilesStatus.text = "Opening " + entry.relativePath + "…"
        Rr3BackgroundExecutor.execute {
            var textFile: File? = null
            var textPager: DiskBackedTextDocument? = null
            var handedToEditor = false
            try {
                val indexedName = entry.name.lowercase(Locale.ROOT)
                if (indexedName == "events.dat" || indexedName == "events.dat.nct") {
                    val sourceFile = newCacheFile("rr3-career-index-source")
                    val plainCareerFile = newCacheFile("rr3-career-index-plain")
                    val careerTextFile = newCacheFile("rr3-career-index-edit", ".txt")
                    var pager: CareerTextPager? = null
                    var handedToEditor = false
                    try {
                        copyGameFileToFile(entry, sourceFile)
                        decodeCareerFile(sourceFile, entry.name, plainCareerFile)
                        val summary = JSONObject(
                            NativeBridge.nativeExportRr3CareerText(
                                plainCareerFile.absolutePath, careerTextFile.absolutePath
                            )
                        )
                        if (!summary.optBoolean("ok")) {
                            throw IllegalStateException(
                                summary.optString("error", "Could not create the editable career text.")
                            )
                        }
                        val careerPager = CareerTextPager(careerTextFile)
                        pager = careerPager
                        val firstPage = careerPager.readNextPage()
                            ?: throw IllegalStateException("The editable career text file contains no records.")
                        handedToEditor = true
                        runOnUiThread {
                            gameFilesStatus.text = "Opened ${entry.relativePath} in the career editor."
                            dataEditorStatus.text =
                                "Loaded ${entry.name} as editable career data · " +
                                    summary.optInt("series") + " series · " +
                                    summary.optInt("tiers") + " tiers · " +
                                    summary.optInt("events") + " events."
                            selectTabFromView("Data Editor")
                            showCareerEditableEditor(
                                entry.name, plainCareerFile, careerTextFile,
                                careerPager, firstPage, summary, sourceEntry = entry
                            )
                        }
                    } finally {
                        sourceFile.delete()
                        if (!handedToEditor) {
                            pager?.close()
                            plainCareerFile.delete()
                            careerTextFile.delete()
                        }
                    }
                    return@execute
                }
                // Plain UTF-8 .txt assets can be copied directly to disk. Avoid
                // readGameFile() + another full ByteArray just to create the
                // paging source. Wrapped .txt.z/.txt.bin assets still use the
                // normal RR3 unpacker below.
                val isDirectTextFile = entry.name.endsWith(".txt", ignoreCase = true)
                if (isDirectTextFile) {
                    val name = entry.name
                    val lowerName = name.lowercase(Locale.ROOT)
                    val isGameText = lowerName == "gametext.txt" ||
                        (lowerName.startsWith("text_") && lowerName.endsWith(".txt"))
                    textFile = newCacheFile("rr3-browser-text-source", ".txt")
                    copyGameFileToFile(entry, textFile!!)
                    var needsGameTextEncoding = false
                    if (isGameText) {
                        // The key index must begin with GAMETEXT_; do not let
                        // the generic binary heuristic misclassify this file.
                        needsGameTextEncoding = prepareRr3TextFileForEditing(
                            textFile!!,
                            isGameTextIndex = lowerName == "gametext.txt"
                        )
                    }
                    val pager = DiskBackedTextDocument(textFile!!)
                    textPager = pager
                    val firstPage = pager.readNextPage() ?: ""
                    handedToEditor = true
                    runOnUiThread {
                        gameFilesStatus.text = "Opened " + entry.relativePath + " in the text editor."
                        dataEditorStatus.text = "Opened " + name + " as a section-loaded text file."
                        selectTabFromView("Data Editor")
                        showSectionedTextFileEditor(
                            name, textFile!!, pager, firstPage,
                            encodeGameText = needsGameTextEncoding,
                            sourceEntry = entry
                        )
                    }
                    return@execute
                }
                val source = readGameFile(entry)
                val (name, bytes) = unwrappedGameFile(entry, source)
                val lowerName = name.lowercase(Locale.ROOT)
                val isGameText = lowerName == "gametext.txt" ||
                    (lowerName.startsWith("text_") && lowerName.endsWith(".txt"))
                if (name.substringAfterLast('.', "").equals("txt", ignoreCase = true)) {
                    textFile = newCacheFile("rr3-browser-text-source", ".txt")
                    FileOutputStream(textFile!!).use { it.write(bytes) }
                    val needsGameTextEncoding = if (isGameText) {
                        prepareRr3TextFileForEditing(
                            textFile!!,
                            isGameTextIndex = lowerName == "gametext.txt"
                        )
                    } else {
                        false
                    }
                    val pager = DiskBackedTextDocument(textFile!!)
                    textPager = pager
                    val firstPage = pager.readNextPage() ?: ""
                    handedToEditor = true
                    runOnUiThread {
                        gameFilesStatus.text = "Opened " + entry.relativePath + " in the text editor."
                        dataEditorStatus.text = "Opened " + name + " as a section-loaded text file."
                        selectTabFromView("Data Editor")
                        showSectionedTextFileEditor(
                            name, textFile!!, pager, firstPage,
                            encodeGameText = needsGameTextEncoding,
                            sourceEntry = entry
                        )
                    }
                    return@execute
                }
                val prepared = prepareBinaryDataEditorFile(name, bytes)
                runOnUiThread {
                    gameFilesStatus.text = "Opened " + entry.relativePath + "."
                    dataEditorStatus.text = "Opened " + name +
                        (if (prepared.reencodeNct) " (decoded RR3 NCT)." else ".")
                    selectTabFromView("Data Editor")
                    showEditableDataEditor(
                        name,
                        prepared.original,
                        prepared.editableText,
                        dataFormatName = prepared.formatName,
                        reencodeNct = prepared.reencodeNct,
                        sourceEntry = entry
                    )
                }
            } catch (e: Exception) {
                runOnUiThread {
                    gameFilesStatus.text = e.message ?: "Could not open this RR3 data file."
                }
            } catch (e: OutOfMemoryError) {
                runOnUiThread {
                    gameFilesStatus.text = "Android ran out of memory while preparing this file. The original remains unchanged."
                }
            } finally {
                if (!handedToEditor) {
                    textPager?.close()
                    textPager?.deleteEditedPages()
                    textFile?.delete()
                }
            }
        }
    }
    private fun String.removeSuffixIgnoreCaseLocal(suffix: String): String =
        if (endsWith(suffix, ignoreCase = true)) dropLast(suffix.length) else this
    private fun openCamTweaksForCarEditor() {
        val entry = indexedGameFiles.firstOrNull { it.name.equals("camTweaks.dat", true) || it.relativePath.substringAfterLast('/').equals("camTweaks.dat", true) }
        if (entry != null) openCamTweaksGameFile(entry) else AlertDialog.Builder(this)
            .setTitle("camTweaks.dat not indexed")
            .setMessage("The depot index does not contain camTweaks.dat. Select a copy manually?")
            .setPositiveButton("Choose file") { _, _ -> chooseCamTweaksFile() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun chooseCamTweaksFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivityForResult(intent, requestCamTweaksInput)
    }

    private fun openCamTweaksGameFile(entry: GameDataFile) {
        carEditorStatus.text = "Loading ${entry.relativePath}…"
        Rr3BackgroundExecutor.execute {
            try {
                val bytes = readGameFile(entry)
                runOnUiThread { renderCamTweaksEditor(entry.name, bytes, sourceEntry = entry) }
            } catch (error: Exception) {
                runOnUiThread { carEditorStatus.text = error.message ?: "Could not read camTweaks.dat." }
            }
        }
    }

    private fun openCamTweaksFile(uri: Uri) {
        carEditorStatus.text = "Reading camera tweak data…"
        Rr3BackgroundExecutor.execute {
            try {
                val name = displayName(uri)
                val input = contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("Could not open the selected camera tweak file.")
                val bytes = input.use { it.readBytes() }
                runOnUiThread { renderCamTweaksEditor(name, bytes, sourceEntry = null) }
            } catch (error: Exception) {
                runOnUiThread { carEditorStatus.text = error.message ?: "Could not open camTweaks.dat." }
            }
        }
    }

    private fun renderCamTweaksEditor(name: String, bytes: ByteArray, sourceEntry: GameDataFile? = null) {
        try {
            val decoded = CamTweaksV5.parse(bytes)
            carEditorStatus.text = "Loaded $name · ${decoded.modes.size} camera modes · ${decoded.transforms.size} car transforms"
            currentCamTweaksOriginal = bytes.copyOf()
            currentCamTweaksWorking = bytes.copyOf()
            currentCamTweaksDecoded = decoded
            currentCamTweaksName = name
            currentCamTweaksEntry = sourceEntry
            selectedCamTweaksTransformOffset = null
            camTweaksInputs.clear()
            camTweaksStatus = text("", 10, UiPalette.textMuted)
            camTweaksFieldsContainer = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            camTweaksSaveButton = compactActionButton(if (sourceEntry != null) "Save changes to depot" else "Export mode edits") {
                saveCamTweaksFile()
            }

            val panel = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(6), dp(12), dp(6))
                background = rounded(UiPalette.surface, dp(14).toFloat())
            }
            val header = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            header.addView(
                text("CAMERA DATA  ·  camTweaks.dat", 13, UiPalette.text, bold = true),
                LinearLayout.LayoutParams(0, dp(28), 1f)
            )
            header.addView(compactActionButton("Close") {
                camTweaksDialog?.dismiss()
                camTweaksDialog = null
            }, LinearLayout.LayoutParams(dp(62), dp(32)))
            panel.addView(header, matchWrap(bottom = 1))

            val summary = text(
                "v${decoded.version}  ·  ${decoded.modes.size} mode definitions  ·  " +
                    "${decoded.transforms.size} car transforms  ·  " +
                    "${decoded.trailingData.size} trailing bytes retained",
                9, UiPalette.textSecondary
            )
            panel.addView(summary, matchWrap(bottom = 3))

            val modeStrip = HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                clipToPadding = false
            }
            val modeButtons = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            modeStrip.addView(modeButtons)
            panel.addView(modeStrip, matchWrap(bottom = 3))

            val valuesScroll = HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                clipToPadding = false
            }
            valuesScroll.addView(camTweaksFieldsContainer)
            panel.addView(
                valuesScroll,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(36)
                )
            )

            val transformStrip = HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                clipToPadding = false
            }
            val transformButtons = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            transformStrip.addView(transformButtons)
            panel.addView(transformStrip, matchWrap(top = 3, bottom = 2))

            camTweaksTransformStatus = text(
                "Select a transform record to inspect its position and quaternion.",
                9, UiPalette.textSecondary
            ).apply {
                maxLines = 2
                isSingleLine = false
            }
            panel.addView(camTweaksTransformStatus, matchWrap(bottom = 1))

            camTweaksStatus.isSingleLine = true
            panel.addView(camTweaksStatus, matchWrap(top = 1, bottom = 2))
            panel.addView(camTweaksSaveButton, matchWrap())

            val activeCarId: Int? = null
            val visibleTransforms = decoded.transforms
            var selectedTransform: CamTweaksV5.CarTransform? = null
            var selectedPreviewMode: CamTweaksV5.ModeDefinition? = null
            var diagnosticVariant = 0
            var diagnosticButton: TextView? = null
            var selectMode: ((CamTweaksV5.ModeDefinition, CamTweaksV5.CarTransform?) -> Unit)? = null

            fun cameraModeName(id: Int): String = when (id) {
                0 -> "CAM_VIEW_BEHIND"
                1 -> "CAM_VIEW_IN_CAR"
                2 -> "CAM_VIEW_DEPRECATED"
                3 -> "CAM_VIEW_BONNET"
                4 -> "CAM_VIEW_BUMPER"
                5 -> "CAM_VIEW_BONNET_HIGH"
                6 -> "CAM_VIEW_BUMPER_HIGH"
                8 -> "CAM_VIEW_REAR"
                14 -> "CAM_VIEW_CAR_SELECT"
                else -> "CAM_VIEW_$id"
            }

            val modeParameterNames = listOf(
                "START SPEED", "END SPEED", "ZOOM START",
                "ZOOM END", "FOV-Y START", "FOV-Y END"
            )

            fun readModeParameters(mode: CamTweaksV5.ModeDefinition): FloatArray {
                val working = currentCamTweaksWorking ?: return FloatArray(6)
                val buffer = java.nio.ByteBuffer.wrap(working).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                return FloatArray(6) { field ->
                    buffer.getFloat(mode.recordOffset + 4 + field * 4)
                }
            }

            fun updateModeStatus(mode: CamTweaksV5.ModeDefinition) {
                val values = readModeParameters(mode)
                camTweaksStatus.text = String.format(
                    Locale.US,
                    "%s · speed %.0f–%.0f · zoom %.3f–%.3f · FOV-Y %.1f°–%.1f°",
                    cameraModeName(mode.cameraModeId),
                    values[0], values[1], values[2], values[3], values[4], values[5]
                )
            }

            fun rotateByQuaternion(
                x: Float, y: Float, z: Float,
                qx: Float, qy: Float, qz: Float, qw: Float
            ): FloatArray {
                val tx = 2f * (qy * z - qz * y)
                val ty = 2f * (qz * x - qx * z)
                val tz = 2f * (qx * y - qy * x)
                return floatArrayOf(
                    x + qw * tx + qy * tz - qz * ty,
                    y + qw * ty + qz * tx - qx * tz,
                    z + qw * tz + qx * ty - qy * tx
                )
            }

            fun applyModePreview(
                mode: CamTweaksV5.ModeDefinition,
                transform: CamTweaksV5.CarTransform?
            ) {
                val values = readModeParameters(mode)
                if (values.any { !it.isFinite() }) {
                    camTweaksStatus.text = "This camera mode contains a non-finite setting."
                    return
                }

                // The six mode values are speed, zoom and FOV ranges — not
                // position/target coordinates. The matching car transform
                // supplies the camera's position and orientation.

                if (transform == null) {
                        camTweaksTransformStatus.text =
                        "No transform matches this camera mode for the active car or global defaults."
                    camTweaksStatus.text =
                        "${cameraModeName(mode.cameraModeId)} · settings shown; no camera pose is available to preview."
                    return
                }

                val q = transform.rotation
                val qLength = transform.quaternionLength.toFloat()
                if (!qLength.isFinite() || qLength < 0.00001f) {
                    camTweaksStatus.text =
                        "${cameraModeName(mode.cameraModeId)} has a transform with an invalid quaternion."
                    camTweaksTransformStatus.text =
                        "Transform #${transform.recordIndex + 1} has a zero-length or invalid rotation."
                    return
                }

                val qx = q[0] / qLength
                val qy = q[1] / qLength
                val qz = q[2] / qLength
                val qw = q[3] / qLength
                val p = transform.position

                // Diagnostic candidates: raw, /32, /256 and /2048 scales;
                // model axes or RR3 file-to-model axes; local -Z/+Z forward;
                // direct and inverse quaternion rotation.
                // The (x, z, -y) conversion is proven for RR3 .points data,
                // but remains a hypothesis for camTweaks.dat.
                val scaleIndex = diagnosticVariant / 8
                val poseVariant = diagnosticVariant % 8
                val mappedCoordinates = poseVariant >= 4
                val orientationVariant = poseVariant % 4
                val inverseRotation = orientationVariant >= 2
                val scale = when (scaleIndex) {
                    0 -> 1f
                    1 -> 1f / 32f
                    2 -> 1f / 256f
                    else -> 1f / 2048f
                }
                val forwardAxis = if (orientationVariant % 2 == 0) -1f else 1f
                val rotationX = if (inverseRotation) -qx else qx
                val rotationY = if (inverseRotation) -qy else qy
                val rotationZ = if (inverseRotation) -qz else qz
                val rotatedForward = rotateByQuaternion(
                    0f, 0f, forwardAxis,
                    rotationX, rotationY, rotationZ, qw
                )
                val forward = if (mappedCoordinates) {
                    floatArrayOf(rotatedForward[0], rotatedForward[2], -rotatedForward[1])
                } else {
                    rotatedForward
                }
                // Apply scale and, when selected, the RR3 file-to-model basis
                // to the actual camera eye as well as to its forward vector.
                val eye = if (mappedCoordinates) {
                    floatArrayOf(p[0] * scale, p[2] * scale, -p[1] * scale)
                } else {
                    floatArrayOf(p[0] * scale, p[1] * scale, p[2] * scale)
                }
                val forwardLength = kotlin.math.sqrt(
                    forward[0] * forward[0] +
                        forward[1] * forward[1] +
                        forward[2] * forward[2]
                )
                if (!forwardLength.isFinite() || forwardLength < 0.00001f) {
                    camTweaksStatus.text =
                        "${cameraModeName(mode.cameraModeId)} has an invalid camera direction."
                    return
                }

                val lookDistance = 5f
                val target = floatArrayOf(
                    eye[0] + forward[0] / forwardLength * lookDistance,
                    eye[1] + forward[1] / forwardLength * lookDistance,
                    eye[2] + forward[2] / forwardLength * lookDistance
                )

                val owner = if (transform.carId == -1) {
                    "global/default transform"
                } else {
                    "car ${transform.carId} transform"
                }
                camTweaksStatus.text = String.format(
                    Locale.US,
                    "Camera pose decoded · %s · %s #%d · FOV-Y %.1f°",
                    cameraModeName(mode.cameraModeId),
                    owner,
                    transform.recordIndex + 1,
                    values[4]
                )
                val scaleLabel = when (scaleIndex) {
                    0 -> "raw"
                    1 -> "/32"
                    2 -> "/256"
                    else -> "/2048"
                }
                val axisLabel = if (orientationVariant % 2 == 0) "-Z" else "+Z"
                camTweaksTransformStatus.text = String.format(
                    Locale.US,
                    "TEST %d/32 · %s · %s axes · %s quaternion · forward %s · eye (%.3f, %.3f, %.3f) · target (%.3f, %.3f, %.3f) · Q (%.4f, %.4f, %.4f, %.4f)",
                    diagnosticVariant + 1, scaleLabel,
                    if (mappedCoordinates) "file→model" else "model",
                    if (inverseRotation) "inverse" else "direct", axisLabel,
                    eye[0], eye[1], eye[2], target[0], target[1], target[2],
                    q[0], q[1], q[2], q[3]
                )
            }

            diagnosticButton = compactActionButton("Test pose 1/32") {
                diagnosticVariant = (diagnosticVariant + 1) % 32
                diagnosticButton?.text = "Test pose " + (diagnosticVariant + 1) + "/32"
                selectedPreviewMode?.let { mode -> applyModePreview(mode, selectedTransform) }
            }
            panel.addView(diagnosticButton, matchWrap(top = 2, bottom = 2))

            selectMode = { mode, transformOverride ->
                selectedPreviewMode = mode
                selectedCamTweaksRecordOffset = mode.recordOffset
                camTweaksInputs.clear()
                camTweaksFieldsContainer.removeAllViews()
                val working = currentCamTweaksWorking
                    ?: throw IllegalStateException("Camera data is no longer available.")
                val buffer = java.nio.ByteBuffer.wrap(working).order(java.nio.ByteOrder.LITTLE_ENDIAN)

                for (field in 0 until 6) {
                    val valueOffset = mode.recordOffset + 4 + field * 4
                    val input = editBox(
                        modeParameterNames[field],
                        buffer.getFloat(valueOffset).toString(),
                        numeric = true
                    ).apply { textSize = 12f }
                    camTweaksFieldsContainer.addView(
                        input,
                        LinearLayout.LayoutParams(dp(104), dp(32)).apply {
                            marginEnd = dp(6)
                        }
                    )
                    camTweaksInputs[valueOffset] = input
                    input.addTextChangedListener(object : TextWatcher {
                        override fun beforeTextChanged(
                            s: CharSequence?, start: Int, count: Int, after: Int
                        ) = Unit

                        override fun onTextChanged(
                            s: CharSequence?, start: Int, before: Int, count: Int
                        ) = Unit

                        override fun afterTextChanged(s: Editable?) {
                            val parsed = s?.toString()?.trim()?.toFloatOrNull()
                            if (parsed != null && parsed.isFinite()) {
                                currentCamTweaksWorking?.let { data ->
                                    java.nio.ByteBuffer.wrap(data)
                                        .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                                        .putFloat(valueOffset, parsed)
                                }
                                if (selectedCamTweaksRecordOffset == mode.recordOffset) {
                                    updateModeStatus(mode)
                                    applyModePreview(mode, selectedTransform)
                                }
                            }
                        }
                    })
                }

                for (i in 0 until modeButtons.childCount) {
                    val child = modeButtons.getChildAt(i) as? TextView ?: continue
                    val selected = child.tag == mode.recordOffset
                    child.background = rounded(
                        if (selected) UiPalette.primary else UiPalette.background,
                        dp(9).toFloat()
                    )
                    child.setTextColor(if (selected) Color.WHITE else UiPalette.text)
                }

                val preferredTransform = transformOverride?.takeIf {
                    it.cameraModeId == mode.cameraModeId.toLong() &&
                        it.recordOffset in visibleTransforms.map { visible -> visible.recordOffset }
                } ?: decoded.transforms.firstOrNull {
                    activeCarId != null &&
                        it.carId == activeCarId &&
                        it.cameraModeId == mode.cameraModeId.toLong()
                } ?: decoded.transforms.firstOrNull {
                    it.carId == -1 && it.cameraModeId == mode.cameraModeId.toLong()
                }

                selectedTransform = preferredTransform
                selectedCamTweaksTransformOffset = preferredTransform?.recordOffset
                for (i in 0 until transformButtons.childCount) {
                    val child = transformButtons.getChildAt(i) as? TextView ?: continue
                    val selected = child.tag == selectedCamTweaksTransformOffset
                    child.background = rounded(
                        if (selected) UiPalette.primary else UiPalette.background,
                        dp(9).toFloat()
                    )
                    child.setTextColor(if (selected) Color.WHITE else UiPalette.text)
                }

                updateModeStatus(mode)
                applyModePreview(mode, preferredTransform)
            }

            for (transform in visibleTransforms) {
                val owner = if (transform.carId == -1) "DEFAULT" else "CAR ${transform.carId}"
                val chip = text(
                    "$owner · ${cameraModeName(transform.cameraModeId.toInt())} · #${transform.recordIndex + 1}",
                    9, UiPalette.text, bold = true
                ).apply {
                    tag = transform.recordOffset
                    gravity = Gravity.CENTER
                    setPadding(dp(8), dp(5), dp(8), dp(5))
                    background = rounded(UiPalette.background, dp(9).toFloat())
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        val matchingMode = decoded.modes.firstOrNull {
                            it.cameraModeId.toLong() == transform.cameraModeId
                        }
                        if (matchingMode != null) {
                            selectMode?.invoke(matchingMode, transform)
                        } else {
                            camTweaksStatus.text =
                                "Transform #${transform.recordIndex + 1} has no matching mode definition."
                        }
                    }
                }
                transformButtons.addView(
                    chip,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        dp(28)
                    ).apply { marginEnd = dp(5) }
                )
            }
            if (visibleTransforms.isEmpty()) {
                val empty = text(
                    if (activeCarId == null) {
                        "No global/default transforms were found."
                    } else {
                        "No transform records found for car $activeCarId or the global defaults."
                    },
                    9, UiPalette.textMuted
                )
                transformButtons.addView(empty, matchWrap())
            }

            for (mode in decoded.modes) {
                val chip = text(
                    "${cameraModeName(mode.cameraModeId)} · ${mode.cameraModeId}",
                    10, UiPalette.text, bold = true
                ).apply {
                    tag = mode.recordOffset
                    gravity = Gravity.CENTER
                    setPadding(dp(10), dp(5), dp(10), dp(5))
                    background = rounded(UiPalette.background, dp(9).toFloat())
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        selectMode?.invoke(mode, null)
                    }
                }
                modeButtons.addView(
                    chip,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        dp(30)
                    ).apply { marginEnd = dp(6) }
                )
            }

            camTweaksDialog?.dismiss()
            camTweaksDialog = null
                camTweaksDialog = AlertDialog.Builder(this)
                    .setTitle("camTweaks.dat · v5 decoder")
                    .setView(panel)
                    .setNegativeButton("Close", null)
                    .create()
                camTweaksDialog?.show()
                camTweaksDialog?.window?.setLayout(
                    (resources.displayMetrics.widthPixels * 0.96f).toInt(),
                    (resources.displayMetrics.heightPixels * 0.82f).toInt()
                )
            val firstMode = decoded.modes.firstOrNull()
            if (firstMode != null) {
                selectMode?.invoke(firstMode, null)
            }
            camTweaksStatus.contentDescription =
                "Selecting a mode or transform displays the decoded camera pose and diagnostic candidate."
        } catch (error: Exception) {
            currentCamTweaksOriginal = null
            currentCamTweaksWorking = null
            currentCamTweaksDecoded = null
            camTweaksInputs.clear()
            if (::camTweaksFieldsContainer.isInitialized) {
                camTweaksFieldsContainer.removeAllViews()
            }
            carEditorStatus.text =
                error.message ?: "Could not parse camTweaks.dat."
        }
    }

    private fun saveCamTweaksFile() {
        val original = currentCamTweaksOriginal ?: run {
            camTweaksStatus.text = "Open camTweaks.dat before saving."
            return
        }
        val edited = (currentCamTweaksWorking ?: original).copyOf()
        val buffer = java.nio.ByteBuffer.wrap(edited).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        for ((offset, input) in camTweaksInputs) {
            val value = input.text.toString().trim().toFloatOrNull()
            if (value == null || !value.isFinite() || kotlin.math.abs(value) > 100000000f) {
                camTweaksStatus.text = "Every parameter must be a finite number within ±100,000,000. No output was created."
                return
            }
            buffer.putFloat(offset, value)
        }
        val indexedSource = currentCamTweaksEntry
        if (indexedSource != null) {
            camTweaksSaveButton.isEnabled = false
            camTweaksStatus.text = "Saving camTweaks.dat to the indexed RR3 depot…"
            Rr3BackgroundExecutor.execute {
                try {
                    writeIndexedDepotFilesAtomically(
                        listOf(indexedSource to edited),
                        "Camera Tweaks",
                        camTweaksInputs.keys.map { "offset:$it" },
                        currentCamTweaksOriginal?.let {
                            mapOf(
                                indexedSource.relativePath.replace('\\', '/').trimStart('/').lowercase(Locale.ROOT) to
                                    Rr3EditorLogic.sha256(it)
                            )
                        } ?: emptyMap()
                    )
                    runOnUiThread {
                        currentCamTweaksOriginal = edited.copyOf()
                        currentCamTweaksWorking = edited.copyOf()
                        camTweaksSaveButton.isEnabled = true
                        camTweaksStatus.text =
                            "Saved and verified ${indexedSource.relativePath} directly in the RR3 depot. Car transforms and trailing bytes were retained."
                    }
                } catch (error: Exception) {
                    runOnUiThread {
                        camTweaksSaveButton.isEnabled = true
                        camTweaksStatus.text = error.message ?: "Could not save camTweaks.dat to the depot."
                    }
                }
            }
            return
        }
        runCatching {
            Rr3WorkshopStore.recordRevision(
                this, "Camera Tweaks", currentCamTweaksName,
                original, edited, camTweaksInputs.keys.map { "offset:$it" }
            )
        }
        pendingTransformedData = edited
        pendingTransformedFile?.delete()
        pendingTransformedFile = null
        pendingTransformedName = currentCamTweaksName.substringBeforeLast('.', currentCamTweaksName) + "-edited.dat"
        pendingOutputForDataEditor = false
        pendingOutputForBrowser = true
        pendingOutputForCarEditor = false
        camTweaksStatus.text = "Prepared edited global mode definitions. Car transforms and trailing bytes are unchanged."
        launchRr3OutputPicker()
    }

    private fun chooseTrackInspectorFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivityForResult(intent, requestTrackInspectorInput)
    }
    private fun renderCareerIndexedChoices() {
        if (!::careerIndexedFilesContainer.isInitialized) return
        careerIndexedFilesContainer.removeAllViews()
        val entries = indexedGameFiles.filter {
            it.name.equals("events.dat", ignoreCase = true) ||
                it.name.equals("events.dat.nct", ignoreCase = true)
        }.sortedBy { it.relativePath.lowercase(Locale.ROOT) }
        val listExpanded = preferences.getBoolean("career_indexed_files_expanded", true)
        careerIndexedFilesContainer.addView(
            sectionToggleRow("INDEXED CAREER FILES", "${entries.size}", listExpanded) {
                preferences.edit().putBoolean("career_indexed_files_expanded", !listExpanded).apply()
                renderCareerIndexedChoices()
            },
            matchWrap(bottom = 3)
        )
        if (!listExpanded) return
        if (entries.isEmpty()) {
            careerIndexedFilesContainer.addView(
                text("No indexed events.dat file was found. Load a custom career file or re-index the depot.", 11, UiPalette.textSubtle),
                matchWrap()
            )
            return
        }
        for (entry in entries) {
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(11), dp(9), dp(11), dp(9))
                background = rounded(UiPalette.surface, dp(10).toFloat())
            }
            careerIndexedFilesContainer.addView(item, matchWrap(bottom = 6))
            item.addView(text(entry.name, 12, UiPalette.text, bold = true), matchWrap())
            item.addView(text(entry.relativePath, 10, UiPalette.textSecondary), matchWrap(top = 2))
            val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            actions.addView(
                actionButton("Edit") {
                    preferences.edit().putBoolean("career_indexed_files_expanded", false).apply()
                    renderCareerIndexedChoices()
                    editGameDataFile(entry)
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            item.addView(actions, matchWrap(top = 7))
        }
    }


    private fun logRr3(component: String, message: String, error: Throwable? = null) {
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT).format(Date())
        val line = buildString {
            append(timestamp).append(" [").append(component).append("] ").append(message)
            if (error != null) append(" | ").append(error.javaClass.simpleName).append(": ")
                .append(error.message ?: "(no message)")
            append('\n')
        }
        val snapshot: ByteArray
        val relativePath: String
        synchronized(rr3LogLock) {
            rr3LogBuffer.append(line)
            if (rr3LogBuffer.length > 256 * 1024) {
                rr3LogBuffer.delete(0, rr3LogBuffer.length - 256 * 1024)
            }
            if (rr3LogRelativePath == null) {
                val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
                rr3LogRelativePath = ".rr3tool/logs/rr3tool-$stamp.log"
            }
            relativePath = rr3LogRelativePath!!
            snapshot = rr3LogBuffer.toString().toByteArray(Charsets.UTF_8)
        }
        val depotPath = preferences.getString("game_data_root_dir", null) ?: return
        val backend = preferences.getString("game_data_backend", "root") ?: "root"
        runCatching {
            rr3LogExecutor.execute {
                runCatching { persistRr3LogSnapshot(depotPath, backend, relativePath, snapshot) }
                    .onFailure { android.util.Log.w("RR3ToolDiagnostics", "Could not write diagnostics into the RR3 game folder", it) }
            }
        }.onFailure { android.util.Log.w("RR3ToolDiagnostics", "Diagnostics queue unavailable", it) }
    }

    private fun persistRr3LogSnapshot(
        depotPath: String,
        backend: String,
        relativePath: String,
        snapshot: ByteArray
    ) {
        val staged = newCacheFile("rr3-diagnostics", ".log")
        try {
            staged.writeBytes(snapshot)
            when (backend) {
                "saf" -> GameDataBrowser.writeFileFromFile(
                    contentResolver, Uri.parse(depotPath), relativePath, staged, createOnly = false
                )
                "shizuku" -> {
                    val service = shizukuStorageService
                        ?: throw IllegalStateException("Shizuku is not connected; the diagnostics log could not be written.")
                    val pipe = ParcelFileDescriptor.createPipe()
                    val failure = AtomicReference<Exception?>(null)
                    val writer = Thread {
                        try {
                            service.writeFile(depotPath, relativePath, pipe[0], false)
                        } catch (exception: Exception) {
                            failure.set(exception)
                            runCatching { pipe[0].close() }
                        }
                    }
                    writer.start()
                    try {
                        ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { destination ->
                            FileInputStream(staged).use { it.copyTo(destination, 64 * 1024) }
                            destination.flush()
                        }
                    } catch (exception: Exception) {
                        runCatching { pipe[1].close() }
                        throw exception
                    }
                    writer.join()
                    failure.get()?.let { throw it }
                }
                else -> {
                    val root = File(depotPath).canonicalFile
                    val target = File(root, relativePath).canonicalFile
                    val prefix = root.path.trimEnd(File.separatorChar) + File.separator
                    if (!target.path.startsWith(prefix)) {
                        throw SecurityException("Diagnostics path escaped the configured RR3 depot.")
                    }
                    val parent = target.parentFile ?: throw IllegalStateException("Diagnostics folder has no parent.")
                    runRootCommand("mkdir -p -- ${shellQuote(parent.path)}")
                    copyToRootPath(staged, target.path)
                }
            }
        } finally {
            staged.delete()
        }
    }

    private fun hydrateTrackMetadataCache(entries: List<GameDataFile>) {
        if (trackMetadataCacheHydrated) return
        trackMetadataCacheHydrated = true
        val stored = preferences.getString("rr3_track_metadata_cache_v1", null) ?: return
        val cache = runCatching { JSONObject(stored) }.getOrNull() ?: return
        if (cache.optString("_depot") != preferences.getString("game_data_root_dir", null).orEmpty()) return
        for (entry in entries) {
            if (entry.sizeBytes < 0L) continue
            val key = entry.relativePath.replace('\\', '/').lowercase(Locale.ROOT)
            val cached = cache.optJSONObject(key) ?: continue
            if (cached.optLong("sizeBytes", Long.MIN_VALUE) != entry.sizeBytes) continue
            val info = cached.optJSONObject("info") ?: continue
            indexedTrackInfoCache[key] = JSONObject(info.toString())
            if (info.optBoolean("ok")) {
                info.optString("name").takeIf { it.isNotBlank() }?.let { indexedTrackNameCache[key] = it }
            }
        }
    }

    private fun persistTrackMetadataCache(entries: List<GameDataFile>) {
        val sizes = entries.associate {
            it.relativePath.replace('\\', '/').lowercase(Locale.ROOT) to it.sizeBytes
        }
        val output = JSONObject().put("_depot", preferences.getString("game_data_root_dir", null).orEmpty())
        indexedTrackInfoCache.entries.toList().takeLast(700).forEach { (key, info) ->
            val size = sizes[key] ?: return@forEach
            if (size < 0L) return@forEach
            output.put(key, JSONObject().put("sizeBytes", size).put("info", info))
        }
        preferences.edit().putString("rr3_track_metadata_cache_v1", output.toString()).apply()
    }

    private fun renderTrackIndexedChoices() {
        if (!::trackIndexedFilesContainer.isInitialized) return
        trackIndexedFilesContainer.removeAllViews()
        val allEntries = indexedGameFiles.filter { entry ->
            val path = entry.relativePath.replace('\\', '/').lowercase(Locale.ROOT)
            (path.startsWith("tracks/data/") || path.startsWith("track/data/")) && path.endsWith(".bin.nct")
        }
        hydrateTrackMetadataCache(allEntries)
        val pending = allEntries.filter { entry ->
            val key = entry.relativePath.replace('\\', '/').lowercase(Locale.ROOT)
            key !in indexedTrackInfoCache && trackNameLoadsInProgress.add(key)
        }
        if (pending.isNotEmpty()) {
            logRr3("tracks", "Started resolving ${pending.size} uncached track records")
            Thread({
                val startedAt = System.nanoTime()
                val pool = Executors.newFixedThreadPool(minOf(4, pending.size))
                try {
                    val tasks = pending.map { entry ->
                        pool.submit(java.util.concurrent.Callable {
                            val key = entry.relativePath.replace('\\', '/').lowercase(Locale.ROOT)
                            val fileStarted = System.nanoTime()
                            val info = runCatching {
                                JSONObject(NativeBridge.nativeInspectRr3Track(readGameFile(entry)))
                            }.getOrElse { error ->
                                logRr3("tracks", "Failed to inspect ${entry.relativePath}", error)
                                JSONObject().put("ok", false)
                            }
                            Triple(key, info, (System.nanoTime() - fileStarted) / 1_000_000L)
                        })
                    }
                    val inspected = tasks.mapNotNull { task ->
                        runCatching { task.get() }.getOrNull()
                    }
                    runOnUiThread {
                        pending.forEach { entry ->
                            trackNameLoadsInProgress.remove(entry.relativePath.replace('\\', '/').lowercase(Locale.ROOT))
                        }
                        inspected.forEach { (key, info, _) ->
                            indexedTrackInfoCache[key] = info
                            if (info.optBoolean("ok")) {
                                info.optString("name").takeIf { it.isNotBlank() }?.let { indexedTrackNameCache[key] = it }
                            }
                        }
                        persistTrackMetadataCache(allEntries)
                        logRr3("tracks", "Resolved ${inspected.count { it.second.optBoolean("ok") }} of ${pending.size} records in ${(System.nanoTime() - startedAt) / 1_000_000L} ms using up to four workers")
                        renderTrackIndexedChoices()
                    }
                } finally {
                    pool.shutdown()
                }
            }, "rr3-track-metadata").start()
        }
        val query = if (::trackIndexedSearch.isInitialized) trackIndexedSearch.text?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty() else ""
        data class TrackRecord(
            val entry: GameDataFile, val baseName: String, val time: String,
            val layout: String, val displayName: String, val sortTime: Int
        )
        val records = allEntries.map { entry ->
            val key = entry.relativePath.replace('\\', '/').lowercase(Locale.ROOT)
            val info = indexedTrackInfoCache[key]?.takeIf { it.optBoolean("ok") }
            val rawName = info?.optString("name").orEmpty().ifBlank { indexedTrackNameCache[key].orEmpty() }
            val folder = info?.optString("folder").orEmpty()
            val time = info?.optString("time").orEmpty().trim()
            val layout = info?.optString("layout").orEmpty().trim()
            val base = Rr3EditorLogic.trackBaseName(rawName, folder, time)
                .ifBlank { entry.name.substringBeforeLast('.').replace('_', ' ') }
            TrackRecord(entry, base, time, layout, rawName.ifBlank { base }, Rr3EditorLogic.trackTimeSortOrder(time))
        }
        val filtered = records.filter { item ->
            Rr3EditorLogic.matchesTextQuery(
                listOf(item.baseName, item.displayName, item.time, item.layout, item.entry.name, item.entry.relativePath), query
            )
        }
        val listExpanded = preferences.getBoolean("track_indexed_files_expanded", true)
        trackIndexedFilesContainer.addView(
            sectionToggleRow(
                "INDEXED TRACKS",
                "${filtered.size}" + if (query.isNotEmpty()) " / ${allEntries.size}" else "",
                listExpanded
            ) {
                preferences.edit().putBoolean("track_indexed_files_expanded", !listExpanded).apply()
                renderTrackIndexedChoices()
            },
            matchWrap(bottom = 3)
        )
        if (!listExpanded) return
        if (allEntries.isEmpty()) {
            trackIndexedFilesContainer.addView(text("No indexed track data files were found. Load a custom track file or re-index the depot.", 11, UiPalette.textSubtle), matchWrap())
            return
        }
        if (pending.isNotEmpty()) {
            trackIndexedFilesContainer.addView(text("Resolving in-game track names and variants…", 11, UiPalette.textSubtle), matchWrap(bottom = 6))
        }
        if (filtered.isEmpty()) {
            trackIndexedFilesContainer.addView(text("No tracks match this search.", 11, UiPalette.textSubtle), matchWrap())
            return
        }
        fun renderTrackItem(item: TrackRecord, includeLayout: Boolean) {
            val title = Rr3EditorLogic.formatTrackVariantName(item.baseName, item.time, item.layout, includeLayout)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = rounded(UiPalette.surface, dp(9).toFloat())
            }
            trackIndexedFilesContainer.addView(row, matchWrap(bottom = 5))
            row.addView(text(title, 12, UiPalette.text, bold = true), matchWrap())
            row.addView(text(item.entry.relativePath, 10, UiPalette.textSecondary), matchWrap(top = 2))
            row.addView(compactActionButton("Inspect track") { inspectTrackGameFile(item.entry) }, matchWrap(top = 5))
        }
        filtered.groupBy { it.baseName.lowercase(Locale.ROOT) }.toSortedMap().values.forEach { group ->
            val sorted = group.sortedWith(
                compareBy<TrackRecord>({ it.sortTime }, { it.time.lowercase(Locale.ROOT) },
                    { it.layout.lowercase(Locale.ROOT) }, { it.entry.relativePath.lowercase(Locale.ROOT) })
            )
            if (sorted.size == 1) {
                renderTrackItem(sorted.first(), includeLayout = false)
            } else {
                val baseName = sorted.first().baseName
                val preferenceKey = "track_group_expanded_${baseName.lowercase(Locale.ROOT).hashCode()}"
                val expanded = preferences.getBoolean(preferenceKey, false)
                trackIndexedFilesContainer.addView(
                    sectionToggleRow(baseName, "${sorted.size} variants", expanded) {
                        preferences.edit().putBoolean(preferenceKey, !expanded).apply()
                        renderTrackIndexedChoices()
                    },
                    matchWrap(top = 4, bottom = 3)
                )
                if (expanded) sorted.forEach { item ->
                    val sameTimeCount = sorted.count { it.time.equals(item.time, true) }
                    renderTrackItem(item, includeLayout = sameTimeCount > 1)
                }
            }
        }
    }

    private fun stageNativeAssetWorkspace(
        prefix: String, includeCareer: Boolean, includeTrackData: Boolean,
        extraPaths: Set<String> = emptySet()
    ): Pair<File, Array<String>> {
        val entries = indexedGameFiles.toList()
        fun path(entry: GameDataFile) = entry.relativePath.replace('\\', '/').trimStart('/').lowercase(Locale.ROOT)
        val paths = entries.map { it.relativePath.replace('\\', '/').trimStart('/') }.distinct().toTypedArray()
        val selected = entries.filter { entry ->
            val p = path(entry)
            val root = !p.contains('/')
            (p == "gametext.txt") ||
                (root && p.startsWith("text_") && p.endsWith(".txt")) ||
                p == "asset_list_base.txtcache.txt" ||
                ((includeCareer || includeTrackData) && p.endsWith("data/events.dat.nct")) ||
                (includeTrackData && p.startsWith("tracks/data/") && p.endsWith(".bin.nct")) ||
                extraPaths.any { it.equals(entry.relativePath.replace('\\', '/'), true) }
        }
        val required = mutableListOf("gametext.txt", "text_en.txt", "asset_list_base.txtcache.txt")
        if (includeCareer || includeTrackData) required += "data/events.dat.nct"
        required.forEach { wanted ->
            if (selected.none { path(it) == wanted }) throw IllegalStateException("The indexed depot is missing $wanted. Re-index first.")
        }
        if (includeTrackData && selected.none { path(it).endsWith("data/ttk.dat.nct") })
            throw IllegalStateException("The indexed depot is missing tracks/data/ttk.dat.nct. Re-index before adding tracks.")
        if (extraPaths.any { wanted -> selected.none { it.relativePath.equals(wanted, true) } })
            throw IllegalStateException("The selected indexed track file is no longer available. Re-index.")
        val root = newCacheFile(prefix)
        root.deleteRecursively()
        if (!root.mkdirs()) throw IllegalStateException("Could not create a temporary RR3 native workspace.")
        try {
            selected.forEach { copyGameFileToFile(it, File(root, it.relativePath.replace('/', File.separatorChar))) }
        } catch (error: Exception) { root.deleteRecursively(); throw error }
        return root to paths
    }

    private fun showTrackRenameDialog(entry: GameDataFile, payload: JSONObject) {
        val oldName = payload.optString("name")
        val input = editBox("In-game track name", oldName, numeric = false)
        val dialog = AlertDialog.Builder(this).setTitle("Edit in-game track name")
            .setMessage("This updates the track record and its linked RR3 English game-text entry. The track ID and layout stay unchanged.")
            .setView(input).setNegativeButton("Cancel", null).setPositiveButton("Save", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = input.text.toString().trim()
                if (name.isBlank()) { trackInspectorStatus.text = "Enter the name that should appear in the game."; return@setOnClickListener }
                if (name == oldName) { dialog.dismiss(); return@setOnClickListener }
                dialog.dismiss(); renameIndexedTrack(entry, name)
            }
        }
        dialog.show()
    }

    private fun renameIndexedTrack(entry: GameDataFile, newName: String) {
        trackInspectorStatus.text = "Preparing track name and localized game-text files…"
        Rr3BackgroundExecutor.execute {
            var workspace: File? = null
            val output = newCacheFile("rr3-track-rename-output")
            try {
                val staged = stageNativeAssetWorkspace("rr3-track-rename-assets", false, false,
                    setOf(entry.relativePath.replace('\\', '/')))
                val workspaceDir = staged.first
                workspace = workspaceDir
                output.mkdirs()
                val result = JSONObject(NativeBridge.nativeRenameRr3TrackPackage(
                    workspaceDir.absolutePath, staged.second, entry.relativePath.replace('\\', '/'),
                    newName, output.absolutePath))
                if (!result.optBoolean("ok")) throw IllegalStateException(result.optString("error", "Could not rename the track."))
                val expected = nativeWorkspaceFingerprints(workspaceDir, staged.second)
                val written = writeDepotPackageFromDirectory(output, "Track Name Editor", expected)
                runOnUiThread {
                    indexedTrackNameCache[entry.relativePath.lowercase(Locale.ROOT)] = newName
                    trackInspectorStatus.text = result.optString("report") + "\nVerified ${written.size} depot file(s)."
                    indexedGameFiles.firstOrNull { it.relativePath.equals(entry.relativePath, true) }?.let { inspectTrackGameFile(it) }
                }
            } catch (e: Exception) { runOnUiThread { trackInspectorStatus.text = e.message ?: "Could not rename the track." } }
            finally { workspace?.deleteRecursively(); output.deleteRecursively() }
        }
    }

    private fun <T> showSearchableChoiceDialog(
        title: String,
        queryHint: String,
        choices: List<T>,
        displayLabel: (T) -> String,
        searchFields: (T) -> List<String>,
        onSelected: (T) -> Unit
    ) {
        if (choices.isEmpty()) return
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(4), dp(12), dp(4))
        }
        val search = editBox(queryHint, "", numeric = false)
        val list = ListView(this)
        body.addView(search, matchWrap(bottom = 7))
        body.addView(list, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(380)
        ))
        var filtered = choices
        val adapter = ArrayAdapter(
            this, android.R.layout.simple_list_item_1,
            filtered.map(displayLabel).toMutableList()
        )
        list.adapter = adapter
        val dialog = AlertDialog.Builder(this).setTitle(title)
            .setView(body).setNegativeButton("Cancel", null).create()
        list.setOnItemClickListener { _, _, position, _ ->
            val selected = filtered.getOrNull(position) ?: return@setOnItemClickListener
            dialog.dismiss()
            onSelected(selected)
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                filtered = choices.filter {
                    Rr3EditorLogic.matchesTextQuery(searchFields(it), s?.toString().orEmpty())
                }
                adapter.clear()
                adapter.addAll(filtered.map(displayLabel))
                adapter.notifyDataSetChanged()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        dialog.show()
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.92f).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    private fun showAddTrackDialog() {
        val files = indexedGameFiles.filter {
            val p = it.relativePath.replace('\\', '/').lowercase(Locale.ROOT)
            p.startsWith("tracks/data/") && p.endsWith(".bin.nct") && !p.endsWith("ttk.dat.nct")
        }
        if (files.isEmpty()) { trackInspectorStatus.text = "No indexed track records were found. Index the RR3 depot first."; return }
        trackInspectorStatus.text = "Reading donor track names…"
        Rr3BackgroundExecutor.execute {
            data class Donor(val entry: GameDataFile, val data: JSONObject)
            val donors = files.mapNotNull { entry ->
                runCatching {
                    val data = JSONObject(NativeBridge.nativeInspectRr3Track(readGameFile(entry)))
                    if (data.optBoolean("ok") && data.optString("id").isNotBlank()) Donor(entry, data) else null
                }.getOrNull()
            }.distinctBy { it.data.optString("id") }.sortedBy { it.data.optString("name").lowercase(Locale.ROOT) }
            runOnUiThread {
                if (donors.isEmpty()) { trackInspectorStatus.text = "No supported track donor records could be read."; return@runOnUiThread }
                var chosen: Donor? = null
                val donorLabel = text("No donor selected", 11, UiPalette.textMuted)
                val name = editBox("New in-game track name", "", numeric = false)
                val location = editBox("Location (optional)", "", numeric = false)
                val country = editBox("Country (optional)", "", numeric = false)
                val time = editBox("Time of day (optional)", "", numeric = false)
                val body = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), dp(4))
                    addView(text("Choose a donor. RR3 reuses its track model/layout while creating a new track ID and localized name.", 12, UiPalette.textMuted), matchWrap(bottom = 8))
                    addView(actionButton("Choose donor track") {
                        showSearchableChoiceDialog(
                            "Choose donor track",
                            "Search in-game name, ID, folder or file",
                            donors,
                            { "${it.data.optString("name")} · ID ${it.data.optString("id")}" },
                            {
                                listOf(
                                    it.data.optString("name"), it.data.optString("id"),
                                    it.data.optString("folder"), it.entry.relativePath
                                )
                            }
                        ) { selected ->
                            chosen = selected
                            donorLabel.text = "${selected.data.optString("name")} · ID ${selected.data.optString("id")}"
                            if (location.text.isNullOrBlank()) location.setText(selected.data.optString("folder"))
                            if (country.text.isNullOrBlank()) country.setText(selected.data.optString("country"))
                            if (time.text.isNullOrBlank()) time.setText(selected.data.optString("time"))
                        }
                    }, matchWrap(bottom = 4))
                    addView(donorLabel, matchWrap(bottom = 8)); addView(name, matchWrap(bottom = 7))
                    addView(location, matchWrap(bottom = 7)); addView(country, matchWrap(bottom = 7)); addView(time, matchWrap())
                }
                val dialog = AlertDialog.Builder(this@MainActivity).setTitle("Add a track")
                    .setView(ScrollView(this@MainActivity).apply { addView(body) })
                    .setNegativeButton("Cancel", null).setPositiveButton("Create track", null).create()
                dialog.setOnShowListener {
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        val donor = chosen
                        val title = name.text.toString().trim()
                        if (donor == null) { trackInspectorStatus.text = "Choose a donor track first."; return@setOnClickListener }
                        if (title.isBlank()) { trackInspectorStatus.text = "Enter the name that should appear in RR3."; return@setOnClickListener }
                        dialog.dismiss()
                        buildAndInstallTrack(donor.entry, donor.data.optString("name"), title,
                            location.text.toString().trim(), country.text.toString().trim(), time.text.toString().trim())
                    }
                }
                dialog.show()
            }
        }
    }

    private fun buildAndInstallTrack(
        donor: GameDataFile, donorName: String, newName: String,
        location: String, country: String, timeLabel: String
    ) {
        trackInspectorStatus.text = "Building the new track record, career references and localized name…"
        Rr3BackgroundExecutor.execute {
            var workspace: File? = null
            val output = newCacheFile("rr3-track-add-output")
            try {
                val staged = stageNativeAssetWorkspace("rr3-track-add-assets", true, true)
                val workspaceDir = staged.first
                workspace = workspaceDir
                output.mkdirs()
                val result = JSONObject(NativeBridge.nativeBuildRr3TrackPackage(
                    workspaceDir.absolutePath, staged.second, donorName, newName, location, country, timeLabel, output.absolutePath))
                if (!result.optBoolean("ok")) throw IllegalStateException(result.optString("error", "Could not create the RR3 track."))
                val expected = nativeWorkspaceFingerprints(workspaceDir, staged.second)
                val written = writeDepotPackageFromDirectory(output, "Track Creator", expected)
                runOnUiThread {
                    trackInspectorStatus.text = result.optString("report") + "\nVerified ${written.size} depot file(s)."
                    renderTrackIndexedChoices()
                    val created = written.firstOrNull {
                        it.startsWith("Tracks/data/", true) && it.endsWith(".bin.nct", true) && !it.endsWith("ttk.dat.nct", true)
                    }?.let { path -> indexedGameFiles.firstOrNull { it.relativePath.equals(path, true) } }
                    if (created != null) inspectTrackGameFile(created)
                }
            } catch (e: Exception) { runOnUiThread { trackInspectorStatus.text = e.message ?: "Could not create the RR3 track." } }
            finally { workspace?.deleteRecursively(); output.deleteRecursively() }
        }
    }

    private fun inspectTrackGameFile(entry: GameDataFile) {
        preferences.edit().putBoolean("track_indexed_files_expanded", false).apply()
        renderTrackIndexedChoices()
        trackInspectorStatus.text = "Reading ${entry.relativePath}…"
        Rr3BackgroundExecutor.execute {
            try {
                val bytes = readGameFile(entry)
                val payload = JSONObject(NativeBridge.nativeInspectRr3Track(bytes))
                if (!payload.optBoolean("ok")) {
                    throw IllegalStateException(payload.optString("error", "Could not parse this track file."))
                }
                runOnUiThread {
                    val displayName = payload.optString("name")
                    if (displayName.isNotBlank()) indexedTrackNameCache[entry.relativePath.lowercase(Locale.ROOT)] = displayName
                    renderTrackDetails(entry.name, bytes.size, payload, entry)
                    trackInspectorStatus.text = "Inspected ${entry.relativePath} (${bytes.size} bytes)."
                    recordRecentFile(entry.name, "asset:${entry.relativePath}", "track")
                    selectTabFromView("Track Inspector")
                    openToolFullScreen("Track Inspector · ${entry.name}", trackInspectorStatus, trackDetailsContainer)
                }
            } catch (e: Exception) {
                runOnUiThread { trackInspectorStatus.text = e.message ?: "Could not inspect this track file." }
            }
        }
    }
    private fun openTrackInspectorFile(uri: Uri) {
        trackInspectorStatus.text = "Reading track data file…"
        Rr3BackgroundExecutor.execute {
            try {
                val name = displayName(uri)
                recordRecentFile(name, uri.toString(), "track")
                if (!name.lowercase().endsWith(".bin.nct")) {
                    throw IllegalArgumentException("Choose an RR3 track-data file ending in .bin.nct.")
                }
                val input = contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("Could not open the selected track file.")
                val bytes = input.use { it.readBytes() }
                val payload = JSONObject(NativeBridge.nativeInspectRr3Track(bytes))
                if (!payload.optBoolean("ok")) {
                    throw IllegalStateException(payload.optString("error", "Could not parse this track file."))
                }
                runOnUiThread {
                    renderTrackDetails(name, bytes.size, payload, null)
                    trackInspectorStatus.text = "Inspected $name (${bytes.size} bytes)."
                    openToolFullScreen("Track Inspector · $name", trackInspectorStatus, trackDetailsContainer)
                }
            } catch (e: Exception) {
                runOnUiThread { trackInspectorStatus.text = e.message ?: "Could not inspect this track file." }
            }
        }
    }
    private fun renderTrackDetails(name: String, size: Int, payload: JSONObject, sourceEntry: GameDataFile? = null) {
        trackDetailsContainer.removeAllViews()
        if (sourceEntry != null) {
            trackDetailsContainer.addView(
                actionButton("Rename in-game track name") { showTrackRenameDialog(sourceEntry, payload) },
                matchWrap(bottom = 9)
            )
        }
        val trackIdPresent = payload.has("id") && !payload.isNull("id")
        val trackId = payload.optString("id", "")
        if (trackIdPresent) {
            trackDetailsContainer.addView(
                actionButton("Copy track ID · $trackId") {
                    val clipboard = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    clipboard.setPrimaryClip(android.content.ClipData.newPlainText("RR3 track ID", trackId))
                    trackInspectorStatus.text = "Copied track ID $trackId."
                },
                matchWrap(bottom = 10)
            )
        }
        val groups = listOf(
            "TRACK IDENTITY" to listOf(
                Triple("Track ID", "id", trackId),
                Triple("Display name", "name", payload.optString("name")),
                Triple("Track folder", "folder", payload.optString("folder")),
                Triple("Country", "country", payload.optString("country"))
            ),
            "LAYOUT" to listOf(
                Triple("Layout", "layout", payload.optString("layout")),
                Triple("Time of day", "time", payload.optString("time"))
            ),
            "SOURCE FILE" to listOf(
                Triple("Data file", "", name),
                Triple("File size", "", "$size bytes")
            )
        )
        for ((heading, values) in groups) {
            trackDetailsContainer.addView(
                text(heading, 11, UiPalette.accent, bold = true),
                matchWrap(top = 9, bottom = 6)
            )
            for ((label, key, value) in values) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(11), dp(9), dp(11), dp(9))
                    background = rounded(UiPalette.background, dp(10).toFloat())
                }
                trackDetailsContainer.addView(row, matchWrap(bottom = 6))
                row.addView(text(label, 11, UiPalette.textSecondary, bold = true), matchWrap())
                val displayed = if (key.isNotEmpty() && (!payload.has(key) || payload.isNull(key))) {
                    "Not provided by this file"
                } else {
                    value.ifBlank { "Not provided by this file" }
                }
                row.addView(text(displayed, 14, UiPalette.text), matchWrap(top = 3))
            }
        }
    }
    private fun renderCarEditorIndexedChoices() {
        if (!::carEditorIndexedCarsContainer.isInitialized) return
        carEditorIndexedCarsContainer.removeAllViews()
        if (indexedGameFiles.isEmpty() || rr3IndexedCars.isEmpty()) {
            carEditorIndexedCarsContainer.addView(
                text("No indexed car records are available. " + rr3CarCatalogStatus, 12, UiPalette.textSubtle),
                matchWrap()
            )
            return
        }
        val query = if (::carEditorVehicleSearch.isInitialized) {
            carEditorVehicleSearch.text?.toString()?.trim().orEmpty()
        } else ""
        val visibleCars = rr3IndexedCars.filter { car ->
            Rr3EditorLogic.matchesVehicleQuery(
                VehicleDonorSortKey(
                    car, car.brand, car.displayName,
                    car.modelFolder + " " + car.dataFolder + " " + car.id
                ),
                query
            )
        }
        val listExpanded = preferences.getBoolean("car_editor_vehicle_list_expanded", true)
        carEditorIndexedCarsContainer.addView(
            sectionToggleRow(
                "ALL VEHICLES",
                if (query.isNotBlank()) "${visibleCars.size} / ${rr3IndexedCars.size}" else "${visibleCars.size} cars",
                listExpanded
            ) {
                preferences.edit().putBoolean("car_editor_vehicle_list_expanded", !listExpanded).apply()
                renderCarEditorIndexedChoices()
            },
            matchWrap(bottom = 3)
        )
        if (!listExpanded) return
        if (visibleCars.isEmpty()) {
            carEditorIndexedCarsContainer.addView(
                text("No cars match this search. Clear the filter to see the complete catalogue.", 11, UiPalette.textSubtle),
                matchWrap()
            )
            return
        }

        val groups = visibleCars.groupBy { it.brand.ifBlank { "Other" } }
            .toSortedMap(compareBy<String> { it.lowercase(Locale.ROOT) })
        for ((brand, cars) in groups) {
            val expanded = brand in expandedCarEditorBrands
            val header = text(
                (if (expanded) "▾  " else "▸  ") + brand + "  ·  " + cars.size + " car(s)",
                13, UiPalette.text, bold = true
            ).apply {
                setPadding(dp(10), dp(10), dp(10), dp(10))
                background = rounded(UiPalette.surface, dp(8).toFloat())
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    if (brand in expandedCarEditorBrands) expandedCarEditorBrands.remove(brand)
                    else expandedCarEditorBrands.add(brand)
                    renderCarEditorIndexedChoices()
                }
            }
            carEditorIndexedCarsContainer.addView(header, matchWrap(bottom = 4))
            if (!expanded) continue
            for (car in cars) {
                val expectedName = car.id.toString() + "_" + car.dataFolder.substringAfterLast('/') + ".bin.nct"
                val entry = indexedGameFiles.firstOrNull {
                    it.name.equals(expectedName, ignoreCase = true) ||
                        it.relativePath.substringAfterLast('/').equals(expectedName, ignoreCase = true)
                }
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(10), dp(5), dp(6), dp(5))
                    background = rounded(UiPalette.background, dp(8).toFloat())
                }
                val details = text(
                    if (entry == null) car.displayName + " · data file not indexed"
                    else car.displayName + " · " + expectedName,
                    12, if (entry == null) UiPalette.textSubtle else UiPalette.text
                ).apply {
                    setPadding(dp(2), dp(5), dp(4), dp(5))
                    isEnabled = entry != null
                    if (entry != null) {
                        isClickable = true
                        isFocusable = true
                        setOnClickListener {
                            preferences.edit().putBoolean("car_editor_vehicle_list_expanded", false).apply()
                            renderCarEditorIndexedChoices()
                            inspectCarGameFile(entry)
                        }
                    }
                }
                row.addView(details, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(
                    compactActionButton("Remove") { confirmRemoveCar(car) },
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                )
                carEditorIndexedCarsContainer.addView(row, matchWrap(bottom = 3))
            }
        }
    }

    private fun confirmRemoveCar(car: Rr3IndexedCar) {
        val folder = car.modelFolder.trim().replace('\\', '/')
        if (folder.isBlank() || folder in setOf("data", "livery") || '/' in folder || folder.contains("..")) {
            carEditorStatus.text = "Removal blocked: this car has an invalid model-folder mapping."
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Remove ${car.displayName}?")
            .setMessage(
                "This removes the car's assets and its entries from RR3's shared vehicle registries:\n\n" +
                    "vehicles/$folder/\n" +
                    "vehicles/data/${car.id}_${car.dataFolder.substringAfterLast('/')}.bin.nct\n" +
                    "vehicles/data/liveries/$folder.liveries.bin.nct\n" +
                    "cardesc, appearances, damage, suspension and asset-list records\n\n" +
                    "The registry files are verified after writing. Continue?"
            )
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Remove car") { _, _ -> removeCarFolders(car, folder) }
            .show()
    }

    private fun removeCarFolders(car: Rr3IndexedCar, modelFolder: String) {
        val depotPath = preferences.getString("game_data_root_dir", null)?.takeIf { it.isNotBlank() }
            ?: run { carEditorStatus.text = "Detect the RR3 .depot before removing a car."; return }
        val backend = preferences.getString("game_data_backend", "root") ?: "root"
        if (backend == "shizuku" && shizukuStorageService == null) {
            ensureShizukuStorageService { removeCarFolders(car, modelFolder) }
            return
        }
        val dataFolder = car.dataFolder.substringAfterLast('/')
        val carDataFile = car.id.toString() + "_" + dataFolder + ".bin.nct"
        val dataPath = "vehicles/data/" + carDataFile
        val registryPaths = listOf(
            "vehicles/data/cardesc.list.nct",
            "vehicles/data/carappearances.appearances.nct",
            "vehicles/data/cardamagethresholds.damage.nct",
            "vehicles/data/suspensionbehaviour.suspensiondata.nct",
            "asset_list_base.txtCache.txt"
        )
        carEditorStatus.text = "Preparing safe removal of " + car.displayName + "…"
        Rr3BackgroundExecutor.execute {
            try {
                fun normalPath(entry: GameDataFile) =
                    entry.relativePath.replace('\\', '/').trimStart('/').lowercase(Locale.ROOT)
                fun findEntry(path: String): GameDataFile =
                    indexedGameFiles.firstOrNull { normalPath(it) == path.lowercase(Locale.ROOT) }
                        ?: throw IllegalStateException("Required depot file is missing from the index: " + path)
                val carDataEntry = findEntry(dataPath)
                val registryEntries = registryPaths.map(::findEntry)
                val result = JSONObject(NativeBridge.nativeRemoveRr3CarRegistries(
                    readGameFile(carDataEntry),
                    readGameFile(registryEntries[0]),
                    readGameFile(registryEntries[1]),
                    readGameFile(registryEntries[2]),
                    readGameFile(registryEntries[3]),
                    readGameFile(registryEntries[4]),
                    modelFolder
                ))
                if (!result.optBoolean("ok")) throw IllegalStateException(
                    result.optString("error", "RR3 refused to prepare the registry changes.")
                )
                if (result.optInt("carId", -1) != car.id) {
                    throw IllegalStateException("Selected data file ID does not match the catalogue entry. No depot files were changed.")
                }
                val outputFiles = result.optJSONArray("files")
                    ?: throw IllegalStateException("The native car-removal planner returned no registry files.")
                if (outputFiles.length() != registryPaths.size)
                    throw IllegalStateException("The car-removal planner returned an incomplete registry update.")
                val updates = ArrayList<Pair<GameDataFile, ByteArray>>(outputFiles.length())
                for (index in 0 until outputFiles.length()) {
                    val item = outputFiles.optJSONObject(index)
                        ?: throw IllegalStateException("A registry update was malformed.")
                    val path = item.optString("path")
                    val expected = registryPaths.firstOrNull { it.equals(path, true) }
                        ?: throw IllegalStateException("Unexpected registry path: " + path)
                    val bytes = try { Base64.decode(item.optString("data"), Base64.DEFAULT) }
                    catch (_: IllegalArgumentException) {
                        throw IllegalStateException("Could not decode updated registry: " + expected)
                    }
                    if (bytes.isEmpty()) throw IllegalStateException("Updated registry is empty: " + expected)
                    updates.add(findEntry(expected) to bytes)
                }
                if (updates.map { normalPath(it.first) }.toSet().size != registryPaths.size)
                    throw IllegalStateException("The native planner returned duplicate registry updates.")

                fun writeAndVerify(entry: GameDataFile, bytes: ByteArray) {
                    when (backend) {
                        "saf" -> GameDataBrowser.writeFile(contentResolver, Uri.parse(depotPath), entry.relativePath, bytes)
                        "shizuku" -> {
                            val service = shizukuStorageService
                                ?: throw IllegalStateException("Shizuku disconnected. Start it again and retry.")
                            val pipe = ParcelFileDescriptor.createPipe()
                            val failure = AtomicReference<Exception?>(null)
                            val writer = Thread {
                                try { service.writeFile(depotPath, entry.relativePath, pipe[0], false) }
                                catch (error: Exception) {
                                    failure.set(error)
                                    runCatching { pipe[0].close() }
                                }
                            }
                            writer.start()
                            try {
                                ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use {
                                    it.write(bytes)
                                    it.flush()
                                }
                            } catch (error: Exception) {
                                runCatching { pipe[1].close() }
                                throw error
                            }
                            writer.join()
                            failure.get()?.let { throw IllegalStateException(it.message ?: "Shizuku write failed.", it) }
                        }
                        else -> {
                            val rootPath = entry.rootPath
                                ?: throw IllegalStateException("Lost root path for " + entry.relativePath + ". Re-index the depot.")
                            val staged = newCacheFile("rr3-registry-write", ".bin")
                            try {
                                FileOutputStream(staged).use { it.write(bytes); it.fd.sync() }
                                copyToRootPath(staged, rootPath)
                            } finally { staged.delete() }
                        }
                    }
                    if (!readGameFile(entry).contentEquals(bytes))
                        throw IllegalStateException("Read-back verification failed for " + entry.relativePath + ".")
                }

                val originals = updates.map { it.first to readGameFile(it.first) }
                val written = ArrayList<Pair<GameDataFile, ByteArray>>()
                try {
                    for ((entry, bytes) in updates) {
                        written.add(entry to originals.first { it.first === entry }.second)
                        writeAndVerify(entry, bytes)
                    }
                } catch (writeError: Exception) {
                    val rollbackErrors = ArrayList<String>()
                    for ((entry, original) in written.asReversed()) {
                        try { writeAndVerify(entry, original) }
                        catch (rollbackError: Exception) {
                            rollbackErrors.add(entry.relativePath + ": " + (rollbackError.message ?: "rollback failed"))
                        }
                    }
                    if (rollbackErrors.isNotEmpty()) throw IllegalStateException(
                        (writeError.message ?: "Registry update failed.") +
                            " WARNING: registry rollback incomplete: " + rollbackErrors.joinToString("; ")
                    )
                    throw IllegalStateException(
                        (writeError.message ?: "Registry update failed.") + " Original registry files were restored."
                    )
                }

                val deleted = when (backend) {
                    "shizuku" -> shizukuStorageService!!.deleteCarFolders(depotPath, modelFolder, carDataFile)
                    "saf" -> GameDataBrowser.deleteCarFolders(contentResolver, Uri.parse(depotPath), modelFolder, carDataFile)
                    else -> {
                        val vehiclesRoot = File(depotPath, "vehicles").canonicalFile
                        val targets = listOf(
                            File(vehiclesRoot, modelFolder).canonicalFile,
                            File(vehiclesRoot, "data/" + carDataFile).canonicalFile,
                            File(vehiclesRoot, "data/liveries/" + modelFolder + ".liveries.bin.nct").canonicalFile
                        )
                        val prefix = vehiclesRoot.path.trimEnd(File.separatorChar) + File.separator
                        if (targets.any { !it.path.startsWith(prefix) })
                            throw SecurityException("Removal blocked: target path escaped vehicles/.")
                        var count = 0
                        for (target in targets) {
                            if (!target.exists()) continue
                            if (target.isDirectory) runRootCommand("rm -rf -- " + shellQuote(target.path))
                            else {
                                if (!target.isFile) throw IllegalStateException("Expected a car asset file: " + target.path)
                                runRootCommand("rm -f -- " + shellQuote(target.path))
                            }
                            if (target.exists()) throw IllegalStateException("Could not remove " + target.path + ".")
                            count++
                        }
                        if (count == 0) throw IllegalStateException("No model folder or per-car asset file was found.")
                        count
                    }
                }
                val removedPrefixes = listOf(
                    ("vehicles/" + modelFolder + "/").lowercase(Locale.ROOT),
                    ("vehicles/data/" + carDataFile).lowercase(Locale.ROOT),
                    ("vehicles/data/liveries/" + modelFolder + ".liveries.bin.nct").lowercase(Locale.ROOT)
                )
                indexedGameFiles = indexedGameFiles.filterNot { file ->
                    val path = normalPath(file)
                    removedPrefixes.any { path.startsWith(it) }
                }
                rr3IndexedCars = rr3IndexedCars.filterNot {
                    it.id == car.id && it.modelFolder.equals(car.modelFolder, true)
                }
                saveRr3IndexCache(depotPath, backend, indexedGameFiles, rr3IndexedCars, rr3CarCatalogStatus)
                runOnUiThread {
                    renderCarEditorIndexedChoices()
                    renderLiveryCarChoices()
                    carEditorStatus.text = "Removed " + car.displayName + ": updated " + updates.size +
                        " shared registries and deleted " + deleted + " car asset item(s)."
                    gameFilesStatus.text = "Index updated · " + indexedGameFiles.size + " files remain."
                }
            } catch (error: Exception) {
                runOnUiThread {
                    carEditorStatus.text = "Could not remove " + car.displayName + ": " +
                        (error.message ?: "unknown error")
                }
            }
        }
    }


    private fun readCarIdentity(entry: GameDataFile): Pair<String, String> {
        val payload = JSONObject(NativeBridge.nativeInspectRr3Car(readGameFile(entry)))
        if (!payload.optBoolean("ok")) throw IllegalStateException(payload.optString("error", "Could not inspect the selected vehicle."))
        var make = ""; var key = ""
        val fields = payload.optJSONArray("fields") ?: return make to key
        for (i in 0 until fields.length()) {
            val field = fields.optJSONObject(i) ?: continue
            when (field.optString("key")) {
                "make" -> make = field.optString("value")
                "make_key" -> key = field.optString("value")
            }
        }
        return make to key
    }

    private fun showNewCarCreatorDialog() {
        val candidateFiles = indexedGameFiles.filter {
            it.relativePath.replace('\\', '/').lowercase().matches(Regex("""vehicles/data/\d+_.+\.bin\.nct"""))
        }
        val mappedCandidates = candidateFiles.mapNotNull { entry ->
            val leaf = entry.relativePath.substringAfterLast('/')
            val donorId = leaf.substringBefore('_').toIntOrNull() ?: return@mapNotNull null
            val donorDataFolder = leaf.substringAfter('_').substringBefore(".bin.nct")
            val catalogueCar = rr3IndexedCars.firstOrNull {
                it.id == donorId && it.dataFolder.equals(donorDataFolder, ignoreCase = true)
            } ?: return@mapNotNull null
            entry to catalogueCar
        }
        val sortedCandidates = Rr3EditorLogic.sortVehicleDonors(
            mappedCandidates.map { (entry, car) ->
                VehicleDonorSortKey(entry to car, car.brand, car.displayName, entry.relativePath)
            }
        ).map { it.value }
        if (sortedCandidates.isEmpty()) {
            carEditorStatus.text = "Index the RR3 .depot folder first. The new-car creator needs the vehicle registry and donor assets."
            return
        }
        fun showDonorPicker(
            title: String,
            onSelected: (Pair<GameDataFile, Rr3IndexedCar>) -> Unit
        ) {
            val body = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(4), dp(12), dp(4))
            }
            val search = editBox("Filter brand, year, vehicle or folder", "", numeric = false)
            val list = ListView(this)
            body.addView(search, matchWrap(bottom = 7))
            body.addView(list, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(380)
            ))
            fun labelOf(choice: Pair<GameDataFile, Rr3IndexedCar>): String {
                val car = choice.second
                val year = Rr3EditorLogic.vehicleYear(car.displayName)?.toString() ?: "Year unknown"
                return listOf(car.brand.ifBlank { "Other" }, year, car.displayName, car.modelFolder)
                    .filter { it.isNotBlank() }.joinToString("  ·  ")
            }
            var filtered = sortedCandidates
            val adapter = ArrayAdapter(
                this, android.R.layout.simple_list_item_1,
                filtered.map(::labelOf).toMutableList()
            )
            list.adapter = adapter
            val dialog = AlertDialog.Builder(this)
                .setTitle(title)
                .setView(body)
                .setNegativeButton("Cancel", null)
                .create()
            list.setOnItemClickListener { _, _, position, _ ->
                val choice = filtered.getOrNull(position) ?: return@setOnItemClickListener
                dialog.dismiss()
                onSelected(choice)
            }
            search.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    val term = s?.toString().orEmpty()
                    filtered = sortedCandidates.filter { choice ->
                        Rr3EditorLogic.matchesVehicleQuery(
                            VehicleDonorSortKey(
                                choice, choice.second.brand, choice.second.displayName,
                                choice.first.relativePath + " " + choice.second.modelFolder
                            ),
                            term
                        )
                    }
                    adapter.clear()
                    adapter.addAll(filtered.map(::labelOf))
                    adapter.notifyDataSetChanged()
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })
            dialog.show()
            dialog.window?.setLayout(
                (resources.displayMetrics.widthPixels * 0.92f).toInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        var donorEntry: GameDataFile? = null
        var donorModelFolder: String? = null
        val folderInput = EditText(this).apply { setSingleLine(true); setText("2026_new_car"); hint = "2026_make_model" }
        val makeInput = EditText(this).apply { setSingleLine(true); hint = "Manufacturer / brand" }
        val makeKeyInput = EditText(this).apply { setSingleLine(true); hint = "Manufacturer key (optional)" }
        val modelInput = EditText(this).apply { setSingleLine(true); hint = "Model name" }
        val donorLabel = text("No donor selected", 12, 0xFFB7C8D9.toInt())
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(4))
            addView(text("A donor supplies the base data, vehicle assets, liveries and supporting records. The new car receives its own registry entry.", 12, 0xFF9BAFC5.toInt()), matchWrap(bottom = 10))
            addView(actionButton("Choose donor vehicle") {
                showDonorPicker("Choose donor vehicle") { choice ->
                    val selected = choice.first
                    val catalogueCar = choice.second
                    if (catalogueCar.modelFolder.isBlank()) {
                        donorEntry = null
                        donorModelFolder = null
                        donorLabel.text = "Could not map this donor to its vehicle model folder"
                        carEditorStatus.text = "The selected donor has no model-folder mapping in the RR3 car catalogue. Re-index the depot and choose another donor."
                    } else {
                        donorEntry = selected
                        donorModelFolder = catalogueCar.modelFolder
                        donorLabel.text = selected.relativePath + "\nAsset folder: vehicles/${catalogueCar.modelFolder}/"
                        val guessedFolder = catalogueCar.modelFolder
                        if (folderInput.text.toString() == "2026_new_car") folderInput.setText("2026_${guessedFolder}_new")
                        Rr3BackgroundExecutor.execute {
                            val donorKey = runCatching { readCarIdentity(selected).second }.getOrDefault("")
                            runOnUiThread {
                                makeInput.setText(catalogueCar.brand.takeIf {
                                    it.isNotBlank() && !it.equals("Other", true)
                                } ?: "")
                                makeKeyInput.setText(donorKey)
                            }
                        }
                    }
                }
            }, matchWrap(bottom = 5))
            addView(donorLabel, matchWrap(bottom = 10))
            addView(text("New vehicle folder", 11, 0xFF8FA4BA.toInt(), bold = true), matchWrap(bottom = 3))
            addView(folderInput, matchWrap(bottom = 9))
            addView(text("Brand", 11, 0xFF8FA4BA.toInt(), bold = true), matchWrap(bottom = 3))
            addView(makeInput, matchWrap(bottom = 5))
            addView(actionButton("Add a new brand") {
                makeInput.setText("")
                makeKeyInput.setText("")
                makeInput.requestFocus()
            }, matchWrap(bottom = 5))
            addView(actionButton("Select an existing brand") {
                showDonorPicker("Choose a vehicle whose brand to reuse") { choice ->
                    Rr3BackgroundExecutor.execute {
                        try {
                            val donorBrand = choice.second.brand
                            val donorKey = runCatching { readCarIdentity(choice.first).second }.getOrDefault("")
                            runOnUiThread {
                                makeInput.setText(donorBrand.takeIf {
                                    it.isNotBlank() && !it.equals("Other", true)
                                } ?: "")
                                makeKeyInput.setText(donorKey)
                            }
                        } catch (e: Exception) {
                            runOnUiThread { carEditorStatus.text = e.message ?: "Could not read the selected brand." }
                        }
                    }
                }
            }, matchWrap(bottom = 5))
            addView(text("Manufacturer key (optional for an existing brand)", 11, 0xFF8FA4BA.toInt()), matchWrap(bottom = 3))
            addView(makeKeyInput, matchWrap(bottom = 9))
            addView(text("Model name", 11, 0xFF8FA4BA.toInt(), bold = true), matchWrap(bottom = 3))
            addView(modelInput, matchWrap(bottom = 8))
            addView(text("For a new brand, enter a unique manufacturer key. Its localized display strings will need validation against the game's language files.", 11, 0xFF8FA4BA.toInt()), matchWrap())
        }
        val dialog = AlertDialog.Builder(this).setTitle("Create a new RR3 car")
            .setView(ScrollView(this).apply { addView(content) })
            .setNegativeButton("Cancel", null).setPositiveButton("Build car package", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val donor = donorEntry
                val folder = folderInput.text.toString().trim().lowercase(Locale.ROOT)
                val make = makeInput.text.toString().trim()
                val makeKey = makeKeyInput.text.toString().trim()
                val model = modelInput.text.toString().trim()
                val donorFolder = donorModelFolder
                if (donor == null || donorFolder.isNullOrBlank()) { carEditorStatus.text = "Choose a donor vehicle with a valid model-folder mapping first."; return@setOnClickListener }
                if (!folder.matches(Regex("""\d{4}_[a-z0-9_-]+"""))) {
                    carEditorStatus.text = "Folder must use YYYY_make_model with lowercase letters, numbers, underscores or hyphens."
                    return@setOnClickListener
                }
                if (model.isBlank()) { carEditorStatus.text = "Enter the new car's model name."; return@setOnClickListener }
                dialog.dismiss()
                pendingNewCarDraft = NewCarDraft(donor, donorFolder, folder, make, makeKey, model)
                showNewCarModelOptions()
            }
        }
        dialog.show()
    }

    private fun showNewCarModelOptions() {
        val draft = pendingNewCarDraft ?: return
        var selectingModel = false
        lateinit var dialog: AlertDialog
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(4))
            addView(
                text(
                    "Import OBJ or FBX models to replace the donor's exterior and/or interior. Leave either one empty to retain that donor model. The importer builds RR3 M3G output using the donor's material and mesh structure.",
                    12,
                    0xFF9BAFC5.toInt()
                ),
                matchWrap(bottom = 12)
            )
            addView(text("Exterior: " + (draft.exteriorModel?.name ?: "donor model retained"), 12, 0xFFB7C8D9.toInt()), matchWrap(bottom = 5))
            addView(actionButton("Import exterior model (.obj / .fbx)") {
                selectingModel = true
                dialog.dismiss()
                chooseNewCarModel(requestNewCarExteriorModel)
            }, matchWrap(bottom = 10))
            addView(text("Interior: " + (draft.interiorModel?.name ?: "donor interior retained"), 12, 0xFFB7C8D9.toInt()), matchWrap(bottom = 5))
            addView(actionButton("Import interior model (.obj / .fbx)") {
                selectingModel = true
                dialog.dismiss()
                chooseNewCarModel(requestNewCarInteriorModel)
            }, matchWrap(bottom = 8))
        }
        dialog = AlertDialog.Builder(this)
            .setTitle("Optional model imports")
            .setView(content)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Build car package", null)
            .create()
        dialog.setOnDismissListener {
            if (!selectingModel && pendingNewCarDraft === draft) {
                draft.exteriorModel?.delete()
                draft.interiorModel?.delete()
                pendingNewCarDraft = null
            }
        }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                pendingNewCarDraft = null
                dialog.dismiss()
                confirmNewCarPreflight(draft) {
                    createNewCarPackage(
                        draft.donor, draft.donorFolder, draft.folder, draft.make, draft.makeKey, draft.model,
                        draft.exteriorModel, draft.interiorModel
                    )
                }
            }
        }
        dialog.show()
    }

    private fun confirmNewCarPreflight(draft: NewCarDraft, onContinue: () -> Unit) {
        val files = indexedGameFiles
        fun normalPath(entry: GameDataFile) =
            entry.relativePath.replace('\\', '/').trimStart('/').lowercase(Locale.ROOT)

        val folder = draft.folder.trim().lowercase(Locale.ROOT)
        val donorFolder = draft.donorFolder.trim().replace('\\', '/').trim('/').lowercase(Locale.ROOT)
        val modelPrefix = "vehicles/$folder/"
        val liveryDefinitionPath = "vehicles/data/liveries/$folder.liveries.bin.nct"
        val donorPrefix = "vehicles/$donorFolder/"
        val donorAssets = files.count { normalPath(it).startsWith(donorPrefix) }
        val carDataCount = files.count {
            val path = normalPath(it)
            path.substringBeforeLast('/', "") == "vehicles/data" &&
                Regex("^[0-9]{1,6}_.+\\.bin\\.nct$", RegexOption.IGNORE_CASE)
                    .matches(path.substringAfterLast('/'))
        }
        val localizedTextCount = files.count {
            val leaf = it.name.lowercase(Locale.ROOT)
            leaf.startsWith("text_") && leaf.endsWith(".txt")
        }
        val gametextPresent = files.any { normalPath(it) == "gametext.txt" }
        val modelCollision = files.any { normalPath(it).startsWith(modelPrefix) } ||
            rr3IndexedCars.any { it.modelFolder.equals(folder, true) || it.dataFolder.equals(folder, true) }
        val liveryCollision = files.any { normalPath(it) == liveryDefinitionPath }
        val dataCollision = files.any {
            val path = normalPath(it)
            path.substringBeforeLast('/', "") == "vehicles/data" &&
                path.substringAfterLast('/').endsWith("_$folder.bin.nct", true)
        }
        val donorIndexed = files.any { normalPath(it) == normalPath(draft.donor) }
        val errors = mutableListOf<String>()
        if (!folder.matches(Regex("""\d{4}_[a-z0-9_-]+"""))) errors += "The destination folder does not match YYYY_make_model."
        if (draft.make.isBlank()) errors += "Manufacturer / brand is blank."
        if (draft.model.isBlank()) errors += "Model name is blank."
        if (donorFolder.isBlank() || donorFolder.contains('/') || donorFolder.contains("..")) errors += "The donor model-folder mapping is invalid."
        if (!donorIndexed) errors += "The selected donor data file is no longer in the current index."
        if (donorAssets == 0) errors += "No files were indexed under vehicles/$donorFolder/."
        if (modelCollision) errors += "The destination model folder or catalogue mapping already exists."
        if (liveryCollision) errors += "The destination livery definition already exists."
        if (dataCollision) errors += "A vehicle data file already uses the destination folder name."

        if (errors.isNotEmpty()) {
            draft.exteriorModel?.delete()
            draft.interiorModel?.delete()
            AlertDialog.Builder(this)
                .setTitle("New-car preflight failed")
                .setMessage(errors.joinToString("\n") { "• $it" } + "\n\nNo package was built and no RR3 depot file was changed.")
                .setPositiveButton("OK", null)
                .show()
            carEditorStatus.text = "New-car preflight blocked: " + errors.joinToString(" ")
            return
        }

        val warnings = mutableListOf<String>()
        if (!gametextPresent) warnings += "gametext.txt was not found in the index."
        if (localizedTextCount == 0) warnings += "No text_<language>.txt localization files were indexed."
        if (draft.makeKey.isBlank()) warnings += "No manufacturer key was supplied; review the generated brand mapping."
        if (draft.exteriorModel == null) warnings += "The donor exterior model will be retained."
        if (draft.interiorModel == null) warnings += "The donor interior model will be retained."
        val message = buildString {
            append("Destination: vehicles/").append(folder).append("/")
            append("\nDonor: ").append(draft.donor.relativePath)
            append("\nDonor model assets: ").append(donorAssets)
            append("\nIndexed per-car data records: ").append(carDataCount)
            append("\nLocalized text files: ").append(localizedTextCount)
            append("\nTotal indexed depot files: ").append(files.size)
            append("\n")
            if (warnings.isNotEmpty()) {
                append("\nWARNINGS\n")
                warnings.forEach { append("• ").append(it).append('\n') }
            } else {
                append("\nNo preflight warnings.")
            }
            append("\n\nThis creates a separate package ZIP. It does not install or overwrite anything in the game.")
        }
        AlertDialog.Builder(this)
            .setTitle("New-car preflight")
            .setMessage(message)
            .setNegativeButton("Cancel") { _, _ ->
                draft.exteriorModel?.delete()
                draft.interiorModel?.delete()
            }
            .setPositiveButton("Build package") { _, _ -> onContinue() }
            .setOnCancelListener {
                draft.exteriorModel?.delete()
                draft.interiorModel?.delete()
            }
            .show()
    }

    private fun chooseNewCarModel(requestCode: Int) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivityForResult(intent, requestCode)
    }

    private fun importNewCarModel(uri: Uri, requestCode: Int) {
        val draft = pendingNewCarDraft ?: return
        Rr3BackgroundExecutor.execute {
            var staged: File? = null
            try {
                val name = displayName(uri)
                val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                if (extension !in setOf("obj", "fbx")) {
                    throw IllegalArgumentException("Choose an OBJ or FBX model file.")
                }
                staged = newCacheFile("rr3-newcar-model", ".$extension")
                copyUriToFile(uri, staged!!)
                runOnUiThread {
                    if (requestCode == requestNewCarExteriorModel) {
                        draft.exteriorModel?.delete()
                        draft.exteriorModel = staged
                    } else {
                        draft.interiorModel?.delete()
                        draft.interiorModel = staged
                    }
                    showNewCarModelOptions()
                }
            } catch (e: Exception) {
                staged?.delete()
                runOnUiThread {
                    carEditorStatus.text = e.message ?: "Could not import the selected model."
                    showNewCarModelOptions()
                }
            }
        }
    }

    private fun createNewCarPackage(
        donorEntry: GameDataFile,
        donorFolder: String,
        folder: String,
        make: String,
        makeKey: String,
        model: String,
        exteriorModel: File?,
        interiorModel: File?
    ) {
        carEditorStatus.text = "Preparing the complete RR3 asset index…"
        Rr3BackgroundExecutor.execute {
            val assetRoot = newCacheFile("rr3-newcar-assets")
            val outputRoot = newCacheFile("rr3-newcar-output")
            val zipFile = newCacheFile("rr3-newcar-package", ".zip")
            try {
                // Reuse the exact entries produced by the app's completed depot index.
                // Re-scanning here with runRootCommand broke Shizuku/rootless installs,
                // and could produce a different path set from the one shown in the UI.
                val allAssets = indexedGameFiles.toList()
                if (allAssets.isEmpty()) {
                    throw IllegalStateException("The RR3 asset index is empty. Complete Index first, then retry.")
                }

                fun normalizedAssetPath(entry: GameDataFile): String =
                    entry.relativePath.replace('\\', '/').trimStart('/').lowercase(Locale.ROOT)

                val resolvedDonorFolder = donorFolder.trim().replace('\\', '/').trim('/').lowercase(Locale.ROOT)
                if (resolvedDonorFolder.isBlank() || resolvedDonorFolder.contains('/') || resolvedDonorFolder.contains("..")) {
                    throw IllegalStateException("The selected donor has an invalid model-folder mapping: $donorFolder")
                }
                val donorFolderPrefix = "vehicles/${resolvedDonorFolder}/"
                val required = allAssets.filter { entry ->
                    val path = normalizedAssetPath(entry)
                    path.startsWith("vehicles/data/") || path.startsWith(donorFolderPrefix) ||
                        path == "gametext.txt" || path == "asset_list_base.txtcache.txt" ||
                        (!path.contains('/') && path.substringAfterLast('/').let { it.startsWith("text_") && it.endsWith(".txt") })
                }
                val donorAssets = required.filter { normalizedAssetPath(it).startsWith(donorFolderPrefix) }
                if (donorAssets.isEmpty()) {
                    val indexedMatches = allAssets.count {
                        normalizedAssetPath(it).startsWith("vehicles/") &&
                            normalizedAssetPath(it).contains(resolvedDonorFolder)
                    }
                    throw IllegalStateException(
                        "The indexed depot does not contain vehicles/${resolvedDonorFolder}/. " +
                            "The index contains ${allAssets.size} files; found ${indexedMatches} similarly named vehicle paths. " +
                            "Check that the selected donor's model-folder name matches its vehicle asset folder."
                    )
                }
                assetRoot.mkdirs(); outputRoot.mkdirs()
                for (entry in required) copyGameFileToFile(entry, File(assetRoot, entry.relativePath))
                val assetPaths = allAssets.map { it.relativePath.replace('\\', '/') }.distinct().toTypedArray()
                val result = JSONObject(NativeBridge.nativeCreateRr3CarPackage(
                    assetRoot.absolutePath, assetPaths, donorFolder, folder, make, makeKey, model,
                    outputRoot.absolutePath, exteriorModel?.absolutePath ?: "", interiorModel?.absolutePath ?: ""
                ))
                if (!result.optBoolean("ok")) throw IllegalStateException(result.optString("error", "The RR3 new-car creator failed."))
                ZipOutputStream(FileOutputStream(zipFile)).use { zip ->
                    outputRoot.walkTopDown().filter { it.isFile }.forEach { file ->
                        zip.putNextEntry(ZipEntry(file.relativeTo(outputRoot).invariantSeparatorsPath))
                        FileInputStream(file).use { it.copyTo(zip, 512 * 1024) }
                        zip.closeEntry()
                    }
                }
                pendingTransformedData = null
                pendingTransformedFile?.delete()
                pendingTransformedFile = zipFile
                pendingTransformedName = "${folder}_rr3_car_package.zip"
                pendingOutputForDataEditor = false
                pendingOutputForBrowser = false
                pendingOutputForCarEditor = true
                runOnUiThread {
                    carEditorStatus.text = "Created ${result.optInt("files")} files. Choose where to save the ZIP package.\n" + result.optString("report")
                    launchRr3OutputPicker()
                }
            } catch (e: Exception) {
                zipFile.delete()
                runOnUiThread { carEditorStatus.text = e.message ?: "Could not create the new car package." }
            } catch (e: OutOfMemoryError) {
                zipFile.delete()
                runOnUiThread { carEditorStatus.text = "Android ran out of memory while preparing donor assets. No game files were changed." }
            } finally {
                assetRoot.deleteRecursively(); outputRoot.deleteRecursively()
                exteriorModel?.delete()
                interiorModel?.delete()
            }
        }
    }

    private fun chooseCarEditorFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivityForResult(intent, requestCarEditorInput)
    }
    private fun chooseCareerInspectorFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivityForResult(intent, requestCareerInspectorInput)
    }
    private fun inspectCarGameFile(entry: GameDataFile) {
        carEditorStatus.text = "Reading ${entry.relativePath}…"
        Rr3BackgroundExecutor.execute {
            try {
                val bytes = readGameFile(entry)
                val payload = JSONObject(NativeBridge.nativeInspectRr3Car(bytes))
                if (!payload.optBoolean("ok")) {
                    throw IllegalStateException(payload.optString("error", "Could not parse this car file."))
                }
                runOnUiThread {
                    currentCarOriginal = bytes
                    currentCarEntry = entry
                    currentCarName = entry.name
                    renderCarFields(payload)
                    carEditorStatus.text = "Loaded ${entry.relativePath} (${bytes.size} bytes) · No unsaved changes."
                    recordRecentFile(entry.name, "asset:${entry.relativePath}", "car")
                    selectTabFromView("Car Editor")
                    openToolFullScreen("Car Editor · ${entry.name}", carEditorStatus, carFieldsContainer)
                }
            } catch (e: Exception) {
                runOnUiThread { carEditorStatus.text = e.message ?: "Could not inspect this car file." }
            } catch (e: OutOfMemoryError) {
                runOnUiThread { carEditorStatus.text = "Android ran out of memory while reading this car file." }
            }
        }
    }
    private fun readRr3EnglishTextLookup(): Map<String, String> {
        // These are parallel tables. When duplicate leaf names exist, pair
        // them from the same depot directory instead of taking unrelated files.
        fun leaf(entry: GameDataFile): String =
            entry.relativePath.replace('\\', '/').substringAfterLast('/')

        fun parent(entry: GameDataFile): String =
            entry.relativePath.replace('\\', '/').substringBeforeLast('/', "")

        val keyCandidates = indexedGameFiles.filter { leaf(it).equals("gametext.txt", ignoreCase = true) }
        val englishCandidates = indexedGameFiles.filter { leaf(it).equals("text_en.txt", ignoreCase = true) }
        var keyEntry: GameDataFile? = null
        var englishEntry: GameDataFile? = null
        for (candidate in keyCandidates) {
            val matchingEnglish = englishCandidates.firstOrNull { parent(it) == parent(candidate) }
            if (matchingEnglish != null) {
                keyEntry = candidate
                englishEntry = matchingEnglish
                break
            }
        }
        if (keyEntry == null || englishEntry == null) {
            // A single unambiguous pair is still usable if the depot stores
            // the two files in different directories.
            if (keyCandidates.size != 1 || englishCandidates.size != 1) return emptyMap()
            keyEntry = keyCandidates.single()
            englishEntry = englishCandidates.single()
        }

        fun lines(entry: GameDataFile): List<String> {
            val source = readGameFile(entry)
            val decoded = if (NativeBridge.nativeRr3TextIsPlain(source)) source else
                NativeBridge.nativeTransformRr3Text(source)
                    ?: throw IllegalStateException("Could not decode ${entry.name} to resolve in-game names.")
            return String(decoded, Charsets.UTF_8).split(Regex("\\r\\n|\\n|\\r"))
        }
        val keys = lines(keyEntry)
        val values = lines(englishEntry)
        return Rr3Localization.buildEnglishLookup(keys, values)
    }

    private fun careerEventTypeLabel(type: Int): String = when (type) {
        0 -> "Elimination"
        1 -> "Head-to-head"
        2 -> "Cup"
        4 -> "Endurance"
        7 -> "Speed record"
        9 -> "Autocross"
        10 -> "Speed snap"
        11 -> "Drag race"
        12 -> "Hunter"
        13 -> "Time trial"
        else -> "Event type $type"
    }

    private fun showAddCareerEventDialog(
        seriesId: Int, tierId: Int, eventId: Int = -1,
        initialType: Int? = null, initialTrack: String? = null,
        initialLaps: Int = 0, initialFame: Int = -1, initialReward: Int = -1
    ) {
        val entry = currentCareerEntry ?: run {
            careerInspectorStatus.text = "The indexed events.dat file is not available for editing."
            return
        }
        if (careerTrackNames.isEmpty() || careerAvailableEventTypes.isEmpty()) {
            careerInspectorStatus.text = "No track or event templates are available in the loaded career database."
            return
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        val destination = selectedCareerDestinationLabel.takeIf {
            selectedCareerDestinationIds == (seriesId to tierId) && it.isNotBlank()
        }
        if (destination != null) {
            body.addView(text("CAREER DESTINATION", 10, UiPalette.accent, bold = true), matchWrap(bottom = 4))
            body.addView(text(destination, 13, UiPalette.text, bold = true), matchWrap(bottom = 10))
        } else {
            body.addView(
                text("Destination · Series $seriesId  ›  Tier $tierId", 12, UiPalette.textSecondary),
                matchWrap(bottom = 10)
            )
        }
        val typeSpinner = Spinner(this)
        val typeAdapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            careerAvailableEventTypes.map { "${careerEventTypeLabel(it)} · $it" }
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        typeSpinner.adapter = typeAdapter
        if (initialType != null) typeSpinner.setSelection(careerAvailableEventTypes.indexOf(initialType).coerceAtLeast(0))
        body.addView(text("EVENT TYPE", 10, UiPalette.accent, bold = true), matchWrap(bottom = 4))
        body.addView(typeSpinner, matchWrap(bottom = 10))

        val trackSpinner = Spinner(this)
        val trackAdapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            careerTrackNames
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        trackSpinner.adapter = trackAdapter
        if (initialTrack != null) trackSpinner.setSelection(careerTrackNames.indexOf(initialTrack).coerceAtLeast(0))
        body.addView(text("TRACK", 10, UiPalette.accent, bold = true), matchWrap(bottom = 4))
        body.addView(trackSpinner, matchWrap(bottom = 10))

        body.addView(
            text("Optional event values. Enter 0 for laps or -1 for fame/reward to keep the selected type's template value.", 11, UiPalette.textSubtle),
            matchWrap(bottom = 8)
        )
        body.addView(text("LAPS", 10, UiPalette.accent, bold = true), matchWrap(bottom = 4))
        val lapsInput = editBox("0 = keep template", initialLaps.toString(), numeric = true)
        body.addView(lapsInput, matchWrap(bottom = 8))
        body.addView(text("FAME", 10, UiPalette.accent, bold = true), matchWrap(bottom = 4))
        val fameInput = editBox("-1 = keep template", initialFame.toString(), numeric = true)
        body.addView(fameInput, matchWrap(bottom = 8))
        body.addView(text("REWARD", 10, UiPalette.accent, bold = true), matchWrap(bottom = 4))
        val rewardInput = editBox("-1 = keep template", initialReward.toString(), numeric = true)
        body.addView(rewardInput, matchWrap(bottom = 8))

        val dialog = AlertDialog.Builder(this)
            .setTitle(if (eventId >= 0) "Modify event $eventId" else "Add event to tier $tierId")
            .setView(ScrollView(this).apply { addView(body) })
            .setNegativeButton("Cancel", null)
            .setPositiveButton(if (eventId >= 0) "Save changes" else "Add event", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val type = careerAvailableEventTypes.getOrNull(typeSpinner.selectedItemPosition)
                val track = careerTrackNames.getOrNull(trackSpinner.selectedItemPosition)
                val laps = lapsInput.text.toString().trim().toIntOrNull()
                val fame = fameInput.text.toString().trim().toIntOrNull()
                val reward = rewardInput.text.toString().trim().toIntOrNull()
                when {
                    type == null -> careerInspectorStatus.text = "Choose an event type."
                    track.isNullOrBlank() -> careerInspectorStatus.text = "Choose a track."
                    laps == null || laps < 0 -> careerInspectorStatus.text = "Laps must be zero or a positive whole number."
                    fame == null || fame < -1 -> careerInspectorStatus.text = "Fame must be -1 or a non-negative whole number."
                    reward == null || reward < -1 -> careerInspectorStatus.text = "Reward must be -1 or a non-negative whole number."
                    else -> {
                        dialog.dismiss()
                        runCareerEventPackage(
                            entry, seriesId, tierId, eventId = eventId,
                            eventType = type, track = track,
                            laps = laps, fame = fame, reward = reward
                        )
                    }
                }
            }
        }
        dialog.show()
    }

    private fun confirmRemoveCareerEvent(seriesId: Int, tierId: Int, eventId: Int, track: String) {
        val entry = currentCareerEntry ?: return
        AlertDialog.Builder(this)
            .setTitle("Remove this event?")
            .setMessage(
                "Remove event $eventId (${track.ifBlank { "unknown track" }}) from tier $tierId? " +
                    "Only this event record will be removed. The series and its other events will remain."
            )
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Continue") { _, _ ->
                AlertDialog.Builder(this)
                    .setTitle("Confirm event deletion")
                    .setMessage("This permanently removes this event record from the rebuilt events.dat. This cannot be undone from the editor. Continue?")
                    .setNegativeButton("Keep event", null)
                    .setPositiveButton("Delete permanently") { _, _ ->
                        runCareerEventPackage(
                            entry, seriesId, tierId, eventId = eventId,
                            eventType = 0, track = "", laps = 0, fame = -1, reward = -1
                        )
                    }
                    .show()
            }
            .show()
    }

    private fun showModifyCareerEventDialog(seriesId: Int, tierId: Int, event: JSONObject) {
        showAddCareerEventDialog(
            seriesId = seriesId,
            tierId = tierId,
            eventId = event.optInt("id", -1),
            initialType = event.optInt("type"),
            initialTrack = event.optString("track"),
            initialLaps = event.optInt("laps"),
            initialFame = event.optInt("fame", -1),
            initialReward = event.optInt("reward", -1)
        )
    }

    private fun showCareerPackageProgress(message: String) {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(14))
        }
        content.addView(ProgressBar(this).apply { isIndeterminate = true }, LinearLayout.LayoutParams(dp(32), dp(32)))
        content.addView(
            text(message, 12, UiPalette.text, bold = false),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(14)
            }
        )
        careerPackageProgressDialog?.dismiss()
        careerPackageProgressDialog = AlertDialog.Builder(this)
            .setTitle("Updating career")
            .setView(content)
            .setCancelable(false)
            .create()
            .also {
                it.setCanceledOnTouchOutside(false)
                it.show()
            }
    }

    private fun hideCareerPackageProgress() {
        careerPackageProgressDialog?.dismiss()
        careerPackageProgressDialog = null
    }

    private fun refreshLoadingProgressUi() {
        val message = sharedLoadingProgressTasks.values.lastOrNull()
        val dedicatedProgressVisible =
            careerPackageProgressDialog?.isShowing == true || indexingDialog?.isShowing == true
        if (message == null || dedicatedProgressVisible) {
            sharedLoadingProgressDialog?.dismiss()
            sharedLoadingProgressDialog = null
            sharedLoadingProgressLabel = null
            return
        }
        if (sharedLoadingProgressDialog == null) {
            val content = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(15), dp(20), dp(17))
            }
            sharedLoadingProgressLabel = text(message, 12, UiPalette.text, bold = false)
            content.addView(sharedLoadingProgressLabel, matchWrap(bottom = 10))
            content.addView(
                ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                    isIndeterminate = true
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(7))
            )
            sharedLoadingProgressDialog = AlertDialog.Builder(this)
                .setTitle("Working")
                .setView(content)
                .setCancelable(false)
                .create()
                .also {
                    it.setCanceledOnTouchOutside(false)
                    it.show()
                }
        } else {
            sharedLoadingProgressLabel?.text = message
        }
    }

    private fun beginLoadingProgress(message: String): Long {
        val token = ++sharedLoadingProgressNextToken
        sharedLoadingProgressTasks[token] = message
        refreshLoadingProgressUi()
        return token
    }

    private fun endLoadingProgress(token: Long) {
        runOnUiThread {
            sharedLoadingProgressTasks.remove(token)
            refreshLoadingProgressUi()
        }
    }

    private fun updateBackgroundTaskProgress(taskId: Long, started: Boolean) {
        runOnUiThread {
            val token = -taskId
            if (started) sharedLoadingProgressTasks[token] = "Processing RR3 data…"
            else sharedLoadingProgressTasks.remove(token)
            refreshLoadingProgressUi()
        }
    }

    private fun refreshEventsLoadingStatusUi() {
        val view = eventsLoadingStatusView ?: return
        val message = eventsLoadingStatusTasks.values.lastOrNull()
        view.text = message.orEmpty()
        view.visibility = if (message == null) View.GONE else View.VISIBLE
    }

    private fun beginEventsLoadingStatus(message: String): Long {
        val token = ++eventsLoadingStatusNextToken
        runOnUiThread {
            eventsLoadingStatusTasks[token] = message
            refreshEventsLoadingStatusUi()
        }
        return token
    }

    private fun endEventsLoadingStatus(token: Long) {
        runOnUiThread {
            eventsLoadingStatusTasks.remove(token)
            refreshEventsLoadingStatusUi()
        }
    }

    private fun runCareerPackageOperation(
        entry: GameDataFile,
        packageLabel: String,
        progressMessage: String,
        operation: (String, Array<String>, String) -> String,
        afterBuild: (JSONObject) -> Unit = {},
        afterRefresh: () -> Unit = {}
    ) {
        if (careerPackageWriteInProgress) {
            careerInspectorStatus.text = "Another Career edit is already being applied. Wait for it to finish."
            return
        }
        val path = entry.relativePath.replace('\\', '/').lowercase(Locale.ROOT)
        if (!path.endsWith("data/events.dat.nct")) {
            careerInspectorStatus.text = "Career editing requires the indexed data/events.dat.nct file."
            return
        }
        careerPackageWriteInProgress = true
        careerPackageRefreshPending = false
        afterCareerPackageRefresh = null
        showCareerPackageProgress(progressMessage)
        careerInspectorStatus.text = progressMessage
        logRr3("events", "$packageLabel · ${entry.relativePath}")
        Rr3BackgroundExecutor.execute {
            var workspace: File? = null
            val output = newCacheFile("rr3-career-package-output")
            try {
                val staged = stageNativeAssetWorkspace("rr3-career-package-assets", true, false)
                val workspaceDir = staged.first
                workspace = workspaceDir
                output.mkdirs()
                val result = JSONObject(
                    operation(workspaceDir.absolutePath, staged.second, output.absolutePath)
                )
                if (!result.optBoolean("ok")) {
                    throw IllegalStateException(result.optString("error", "The career edit failed."))
                }
                val expected = nativeWorkspaceFingerprints(workspaceDir, staged.second)
                val written = writeDepotPackageFromDirectory(output, packageLabel, expected)
                val report = result.optString("report").ifBlank { "Career data updated." }
                logRr3("events", "$report · verified ${written.size} depot file(s)")
                careerPackageRefreshPending = true
                runOnUiThread {
                    afterBuild(result)
                    afterCareerPackageRefresh = afterRefresh
                    careerInspectorStatus.text = "$report\nVerified ${written.size} depot file(s). Reloading the selected Career page…"
                    val refreshedEntry = indexedGameFiles.firstOrNull {
                        it.relativePath.equals(entry.relativePath, true)
                    }
                    if (refreshedEntry != null) {
                        inspectCareerGameFile(refreshedEntry, forceReload = true)
                    } else {
                        afterCareerPackageRefresh = null
                        careerPackageRefreshPending = false
                        careerPackageWriteInProgress = false
                        hideCareerPackageProgress()
                        careerInspectorStatus.text = "$report\nVerified ${written.size} depot file(s). Re-index the depot to reload Career data."
                    }
                }
            } catch (error: Exception) {
                logRr3("events", "$packageLabel failed", error)
                runOnUiThread {
                    careerPackageRefreshPending = false
                    careerPackageWriteInProgress = false
                    hideCareerPackageProgress()
                    careerInspectorStatus.text = error.message ?: "Could not update career data."
                }
            } catch (error: OutOfMemoryError) {
                runOnUiThread {
                    careerPackageRefreshPending = false
                    careerPackageWriteInProgress = false
                    hideCareerPackageProgress()
                    careerInspectorStatus.text =
                        "Android ran out of memory while preparing this Career edit. No depot files were deliberately modified."
                }
            } finally {
                workspace?.deleteRecursively()
                output.deleteRecursively()
                runOnUiThread {
                    if (!careerPackageRefreshPending) {
                        careerPackageWriteInProgress = false
                        hideCareerPackageProgress()
                    }
                }
            }
        }
    }

    private fun runCareerEventPackage(
        entry: GameDataFile,
        seriesId: Int,
        tierId: Int,
        eventId: Int,
        eventType: Int,
        track: String,
        laps: Int,
        fame: Int,
        reward: Int
    ) {
        runCareerPackageOperation(
            entry,
            "Career Event Editor",
            if (eventId >= 0 && track.isBlank()) "Removing event $eventId and verifying events.dat…"
            else if (eventId >= 0) "Updating event $eventId and verifying events.dat…"
            else "Adding event to tier $tierId and verifying events.dat…",
            { root, assets, output ->
                NativeBridge.nativeEditRr3CareerEventPackage(
                    root, assets, seriesId, tierId, eventId, eventType,
                    track, laps, fame, reward, output
                )
            }
        )
    }

    private fun showCareerAllowedCarsDialog(
        seriesId: Int,
        tierId: Int,
        allowedCars: org.json.JSONArray?
    ) {
        val entry = currentCareerEntry ?: return
        data class CarChoice(val id: Int, val label: String)
        val existingIds = (0 until (allowedCars?.length() ?: 0))
            .mapNotNull { allowedCars?.optInt(it) }
            .filter { it >= 0 }
            .toSet()
        if (rr3IndexedCars.isEmpty() && existingIds.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Allowed cars")
                .setMessage("Index the car data first so available vehicle IDs can be selected.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        val knownCars = rr3IndexedCars.distinctBy { it.id }.sortedWith(
            compareBy<Rr3IndexedCar>({ it.brand.lowercase(Locale.ROOT) },
                { it.displayName.lowercase(Locale.ROOT) }, { it.id })
        )
        val knownIds = knownCars.mapTo(mutableSetOf()) { it.id }
        val choices = knownCars.map { car ->
            CarChoice(car.id, (car.displayName.ifBlank { car.modelFolder } + " · #" + car.id))
        } + existingIds.filterNot { it in knownIds }.sorted().map { id ->
            CarChoice(id, "Unknown car · #$id")
        }
        val checked = BooleanArray(choices.size) { choices[it].id in existingIds }
        AlertDialog.Builder(this)
            .setTitle("Allowed cars · Tier $tierId")
            .setMultiChoiceItems(choices.map { it.label }.toTypedArray(), checked) { _, which, isChecked ->
                if (which in checked.indices) checked[which] = isChecked
            }
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save list") { _, _ ->
                val ids = choices.filterIndexed { index, _ -> checked[index] }
                    .map { it.id }.distinct()
                runCareerTierPackage(entry, seriesId, tierId, -1, "set_cars", ids.joinToString(","))
            }
            .show()
    }
    private fun runCareerTierPackage(
        entry: GameDataFile,
        seriesId: Int,
        tierId: Int,
        templateTierId: Int,
        operation: String,
        name: String = "",
        display: String = "",
        afterBuild: (JSONObject) -> Unit = {}
    ) {
        runCareerPackageOperation(
            entry,
            "Career Tier Editor",
            when (operation) {
                "add" -> "Creating the tier from its template and verifying events.dat…"
                "rename" -> "Updating tier labels and verifying the language tables…"
                "set_cars" -> "Updating the allowed-car list and verifying events.dat…"
                else -> "Removing the tier and verifying the remaining tier references…"
            },
            { root, assets, output ->
                NativeBridge.nativeEditRr3CareerTierPackage(
                    root, assets, seriesId, tierId, templateTierId,
                    operation, name, display, output
                )
            },
            afterBuild
        )
    }

    private fun careerMenuOverrideKey(superGroupIndex: Int, nodePath: String, field: String): String =
        "career_menu_override_${superGroupIndex}_${nodePath.replace('/', '_')}_$field"

    private fun clearCareerMenuOverrides(superGroupIndex: Int, nodePath: String) {
        val keyPrefix = "career_menu_override_${superGroupIndex}_${nodePath.replace('/', '_')}"
        val editor = preferences.edit()
        preferences.all.keys
            .filter { it == "${keyPrefix}_name" || it == "${keyPrefix}_flavour" ||
                it.startsWith("${keyPrefix}_") }
            .forEach(editor::remove)
        editor.apply()
    }

    private fun runCareerMenuNodePackage(
        entry: GameDataFile,
        superGroupIndex: Int,
        nodePath: String,
        operation: String,
        name: String = "",
        flavour: String = "",
        templateNodePath: String = "",
        afterBuild: (JSONObject) -> Unit = {}
    ) {
        runCareerPackageOperation(
            entry,
            "Career Menu Editor",
            when (operation) {
                "add_class" -> "Adding the class selection and updating its language keys…"
                "add_variant" -> "Adding the season/variant and preserving the hub structure…"
                "remove_class", "remove_variant" -> "Removing the menu selection and verifying linked records…"
                else -> "Updating the menu selection and language keys…"
            },
            { root, assets, output ->
                NativeBridge.nativeEditRr3CareerMenuNodePackage(
                    root, assets, superGroupIndex, nodePath, templateNodePath, operation,
                    name, flavour, output
                )
            },
            afterBuild
        )
    }


    private data class CareerHubGroupOption(
        val index: Int,
        val label: String,
        val sampleSeriesIds: Set<Int>
    )

    private fun careerHubGroupOptions(
        classNode: JSONObject?,
        seriesById: Map<Int, JSONObject>
    ): List<CareerHubGroupOption> {
        if (classNode == null) return emptyList()
        val samples = Array(3) { linkedSetOf<Int>() }
        var foundHub = false

        fun visit(node: JSONObject) {
            val hub = node.optJSONObject("hub")
            if (hub != null) {
                foundHub = true
                val lists = hub.optJSONArray("seriesLists")
                for (groupIndex in 0 until minOf(3, lists?.length() ?: 0)) {
                    val ids = lists?.optJSONArray(groupIndex) ?: continue
                    for (itemIndex in 0 until ids.length()) {
                        val id = ids.optInt(itemIndex, -1)
                        if (id >= 0) samples[groupIndex].add(id)
                    }
                }
            }
            val children = node.optJSONArray("children")
            for (index in 0 until (children?.length() ?: 0)) {
                children?.optJSONObject(index)?.let(::visit)
            }
        }
        visit(classNode)
        if (!foundHub) return emptyList()

        return (0..2).map { groupIndex ->
            val ids = samples[groupIndex]
            val examples = ids.mapNotNull(seriesById::get)
            val keys = examples.joinToString(" ") {
                it.optString("titleKey") + " " + it.optString("displayTitle") + " " +
                    it.optString("titleText")
            }.uppercase(Locale.ROOT)
            val hasType = examples.map { it.optInt("type", -1) }.toSet()
            val descriptor = when {
                keys.contains("INVITATIONAL") || 8 in hasType -> "Invitational"
                keys.contains("RD_F1") || keys.contains("QUEST_F1") ||
                    keys.contains("RACE DAY") || 4 in hasType -> "Race Day / Grand Prix"
                ids.isNotEmpty() -> "Additional"
                groupIndex == 0 -> "Invitational"
                groupIndex == 1 -> "Race Day / Grand Prix"
                else -> "Other / special"
            }
            CareerHubGroupOption(groupIndex, "Group ${groupIndex + 1} · $descriptor", ids.toSet())
        }
    }

    private fun inferCareerHubGroupIndex(
        templateId: Int,
        groupOptions: List<CareerHubGroupOption>,
        seriesById: Map<Int, JSONObject>
    ): Int {
        groupOptions.firstOrNull { templateId in it.sampleSeriesIds }?.let { return it.index }
        val template = seriesById[templateId] ?: return 0
        val key = (template.optString("titleKey") + " " +
            template.optString("displayTitle") + " " + template.optString("titleText"))
            .uppercase(Locale.ROOT)
        return when {
            key.contains("INVITATIONAL") || template.optInt("type", -1) == 8 -> 0
            key.contains("RD_F1") || key.contains("QUEST_F1") ||
                key.contains("RACE DAY") || template.optInt("type", -1) == 4 -> 1
            else -> 0
        }
    }

    private fun runCareerHubFieldPackage(
        entry: GameDataFile,
        superGroupIndex: Int,
        nodePath: String,
        section: Int,
        fieldIndex: Int,
        value: String,
        afterBuild: (JSONObject) -> Unit = {}
    ) {
        runCareerPackageOperation(
            entry,
            "Career Hub Editor",
            "Updating the selected season hub field and verifying events.dat and language tables…",
            { root, assets, output ->
                NativeBridge.nativeEditRr3CareerHubFieldPackage(
                    root, assets, superGroupIndex, nodePath, section, fieldIndex, value, output
                )
            },
            afterBuild
        )
    }

    private fun showCareerHubFieldsDialog(
        entry: GameDataFile,
        superGroupIndex: Int,
        nodePath: String,
        hub: JSONObject
    ) {
        data class HubField(
            val section: Int,
            val index: Int,
            val label: String,
            val value: String,
            val editable: Boolean,
            val clearable: Boolean
        )
        val fields = mutableListOf<HubField>()
        val headerLabels = listOf(
            "Hub screen name",
            "Season card title",
            "Season card description",
            "Season card image",
            "Season screen name"
        )
        val headerStrings = hub.optJSONArray("headerStrings")
        val footerStrings = hub.optJSONArray("footerStrings")
        fun hasSeasonFields(fields: org.json.JSONArray?): Boolean =
            listOf(1, 2, 4).all { index -> !fields?.optString(index).isNullOrBlank() }
        val legacySeasonFieldsInFooter =
            !hasSeasonFields(headerStrings) && hasSeasonFields(footerStrings)
        val legacyFooterLabels = listOf(
            "Legacy season feature ID",
            "Season card title",
            "Season card description",
            "Season card image",
            "Season screen name"
        )
        fun collect(section: Int, rawName: String, textName: String, count: Int) {
            val raw = hub.optJSONArray(rawName)
            val resolved = hub.optJSONArray(textName)
            for (index in 0 until count) {
                val key = raw?.optString(index).orEmpty()
                val value = resolved?.optString(index).orEmpty().ifBlank { key }
                // Hub arrays also contain image paths, feature identifiers and
                // fixed layout slots. Only actual GAMETEXT references are safe
                // to edit; an empty slot is not automatically a text field.
                val editable = key.startsWith("GAMETEXT_", ignoreCase = true)
                if (section == 2 && index == 0) continue
                val label = when (section) {
                    0 -> headerLabels.getOrElse(index) { "Header slot " + (index + 1) }
                    2 -> listOf(
                        "", "Parent card title", "Parent card title (one line)",
                        "Parent card description", "Parent card locked message (owned)",
                        "Parent card locked message (unowned)"
                    ).getOrElse(index) { "Parent card slot " + (index + 1) }
                    else -> if (legacySeasonFieldsInFooter && index < legacyFooterLabels.size) {
                        legacyFooterLabels[index]
                    } else {
                        "Footer text slot " + (index + 1)
                    }
                }
                val clearable = editable && (
                    section == 1 || (section == 2 && index >= 4) ||
                        (section == 3 && index % 2 == 1)
                    )
                fields += HubField(section, index, label, value, editable, clearable)
            }
        }
        collect(0, "headerStrings", "headerTexts", 5)
        collect(1, "footerStrings", "footerTexts", 14)
        collect(2, "parentCardStrings", "parentCardTexts", 6)

        // Series cards carry their own title/description keys inside the hub.
        // They were visible in the inspector but missing from the edit list.
        val hubCards = hub.optJSONArray("cards")
        for (cardIndex in 0 until (hubCards?.length() ?: 0)) {
            val card = hubCards?.optJSONObject(cardIndex) ?: continue
            val seriesId = card.optInt("seriesId", -1)
            val titleKey = card.optString("titleKey")
            val descriptionKey = card.optString("descriptionKey")
            val titleEditable = titleKey.isBlank() || titleKey.startsWith("GAMETEXT_", ignoreCase = true)
            val descriptionEditable = descriptionKey.isBlank() || descriptionKey.startsWith("GAMETEXT_", ignoreCase = true)
            fields += HubField(
                3, cardIndex * 2,
                "Series card ${cardIndex + 1} title · ID $seriesId",
                card.optString("titleText"), titleEditable, false
            )
            fields += HubField(
                3, cardIndex * 2 + 1,
                "Series card ${cardIndex + 1} description · ID $seriesId",
                card.optString("descriptionText"), descriptionEditable, true
            )
        }

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(6), dp(14), dp(6))
            addView(
                text(
                    "RR3 stores these in fixed positions. Text-key fields can be edited; image paths, feature IDs and empty layout slots stay read-only.",
                    11, UiPalette.textSecondary
                ),
                matchWrap(bottom = 9)
            )
        }
        lateinit var dialog: AlertDialog
        var seriesCardSectionShown = false
        fields.forEach { field ->
            if (field.section == 3 && !seriesCardSectionShown) {
                seriesCardSectionShown = true
                body.addView(
                    text("INDIVIDUAL SERIES CARDS", 10, UiPalette.textSecondary, bold = true),
                    matchWrap(top = 10, bottom = 4)
                )
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(5), 0, dp(5))
            }
            val detail = field.value.ifBlank {
                if (field.editable) "Empty text" else "Reserved / empty slot"
            }
            val description = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
            description.addView(
                text(field.label, 11, UiPalette.text, bold = true),
                matchWrap()
            )
            description.addView(
                text(detail, 10, UiPalette.textSecondary).apply {
                    maxLines = 3
                    ellipsize = android.text.TextUtils.TruncateAt.END
                },
                matchWrap(top = 2)
            )
            row.addView(
                description,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            if (field.editable) {
                row.addView(
                    compactActionButton("Edit") {
                        dialog.dismiss()
                        showCareerHubFieldEditDialog(
                            entry, superGroupIndex, nodePath,
                            field.section, field.index, field.label, field.value
                        )
                    },
                    LinearLayout.LayoutParams(dp(58), dp(34)).apply { marginStart = dp(6) }
                )
                if (field.clearable) {
                    row.addView(
                        compactActionButton("Clear") {
                            AlertDialog.Builder(this)
                                .setTitle("Clear " + field.label + "?")
                                .setMessage("This removes only the selected optional text reference.")
                                .setNegativeButton("Cancel", null)
                                .setPositiveButton("Clear") { _, _ ->
                                    dialog.dismiss()
                                    runCareerHubFieldPackage(
                                        entry, superGroupIndex, nodePath,
                                        field.section, field.index, ""
                                    )
                                }
                                .show()
                        },
                        LinearLayout.LayoutParams(dp(62), dp(34)).apply { marginStart = dp(4) }
                    )
                }
            } else {
                row.addView(
                    text("Read-only", 9, UiPalette.textSubtle),
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                        .apply { marginStart = dp(6) }
                )
            }
            body.addView(row, matchWrap())
            body.addView(
                View(this).apply { setBackgroundColor(UiPalette.outline) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
            )
        }
        dialog = AlertDialog.Builder(this)
            .setTitle("Season hub fields")
            .setView(ScrollView(this).apply { addView(body) })
            .setNegativeButton("Close", null)
            .create()
        dialog.show()
    }

    private fun showCareerHubFieldEditDialog(
        entry: GameDataFile,
        superGroupIndex: Int,
        nodePath: String,
        section: Int,
        fieldIndex: Int,
        label: String,
        initialValue: String
    ) {
        val input = editBox(label, initialValue, numeric = false)
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (initialValue.isBlank()) "Add " + label else "Edit " + label)
            .setMessage(
                when {
                    section == 0 -> "Required hub header text. This field cannot be cleared."
                    section == 2 && fieldIndex <= 3 -> "Required parent-card text. This field cannot be cleared."
                    section == 2 -> "Optional parent-card lock text. Leave it blank to clear this slot."
                    section == 3 && fieldIndex % 2 == 0 -> "Required series-card title. This field cannot be cleared."
                    section == 3 -> "Series-card description. Leave it blank to remove the description."
                    else -> "Optional hub footer text. Leave it blank to clear this slot."
                }
            )
            .setView(input)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save field", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val value = input.text.toString().trim()
                when {
                    (section == 0 || (section == 2 && fieldIndex <= 3) ||
                        (section == 3 && fieldIndex % 2 == 0)) && value.isBlank() ->
                        careerInspectorStatus.text = "Required hub, parent-card and series-card titles cannot be cleared."
                    value.length > 256 ->
                        careerInspectorStatus.text = "Hub text must be 256 characters or fewer."
                    else -> {
                        dialog.dismiss()
                        runCareerHubFieldPackage(
                            entry, superGroupIndex, nodePath, section, fieldIndex, value
                        )
                    }
                }
            }
        }
        dialog.show()
    }

    private fun runCareerSeriesLinkPackage(
        entry: GameDataFile,
        superGroupIndex: Int,
        nodePath: String,
        seriesId: Int,
        hubListIndex: Int = -1,
        cardTemplateSeriesId: Int = -1,
        replaceHubContent: Boolean = false,
        afterBuild: (JSONObject) -> Unit = {}
    ) {
        runCareerPackageOperation(
            entry,
            "Career Menu Editor",
            if (replaceHubContent)
                "Creating a single-card season hub and verifying events.dat…"
            else
                "Linking series " + seriesId + " to the selected class/season group and verifying events.dat…",
            { root, assets, output ->
                NativeBridge.nativeLinkRr3CareerSeriesMenuPackage(
                    root, assets, superGroupIndex, nodePath, seriesId, hubListIndex,
                    cardTemplateSeriesId, replaceHubContent, output
                )
            },
            afterBuild
        )
    }

    private fun runCareerDeleteSeriesPackage(entry: GameDataFile, seriesId: Int) {
        runCareerPackageOperation(
            entry,
            "Career Series Deletion",
            "Removing the series, its tiers and all menu references, then verifying events.dat…",
            { root, assets, output ->
                NativeBridge.nativeDeleteRr3CareerSeriesPackage(root, assets, seriesId, output)
            },
            {
                selectedCareerSeriesId = -1
                selectedCareerTierId = -1
                selectedCareerDestinationIds = null
                selectedCareerDestinationLabel = ""
            }
        )
    }

    private fun runCareerSeriesPackage(
        entry: GameDataFile,
        seriesId: Int,
        templateId: Int,
        title: String,
        description: String,
        hideFromMenu: Boolean = false,
        afterBuild: (JSONObject) -> Unit = {},
        afterRefresh: () -> Unit = {}
    ) {
        runCareerPackageOperation(
            entry,
            if (hideFromMenu) "Career Menu Editor" else "Career Name Editor",
            if (hideFromMenu) "Removing the series from menu pages and verifying events.dat…"
            else "Updating the series and localized names, then verifying the package…",
            { root, assets, output ->
                if (hideFromMenu) {
                    NativeBridge.nativeHideRr3SeriesPackage(root, assets, seriesId, output)
                } else {
                    NativeBridge.nativeBuildRr3SeriesPackage(
                        root, assets, seriesId, templateId, title, description, output
                    )
                }
            },
            afterBuild,
            afterRefresh
        )
    }

    private fun showNewCareerSeriesDialog(
        series: List<JSONObject>,
        superGroupIndex: Int,
        nodePath: String,
        groupOptions: List<CareerHubGroupOption> = emptyList(),
        destinationLabel: String = ""
    ) {
        val entry = currentCareerEntry ?: return
        val options = series
        if (options.isEmpty()) {
            careerInspectorStatus.text = "No existing series are available to use as an event template."
            return
        }
        var selectedTemplate: Int? = null
        val templateLabel = text("No template selected", 11, UiPalette.textMuted)
        val groupSpinner = Spinner(this).apply {
            background = rounded(UiPalette.surfaceRaised, dp(11).toFloat()).apply {
                setStroke(dp(1), UiPalette.outline)
            }
            minimumHeight = dp(46)
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_item,
                groupOptions.map { it.label }
            ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        }
        val title = editBox("Name shown in RR3", "", numeric = false)
        val description = editBox("Description shown in RR3", "", numeric = false)
        val onlySelectedCard = CheckBox(this).apply {
            text = "Replace all existing series cards in this hub"
            isChecked = false
            setTextColor(UiPalette.text)
            buttonTintList = android.content.res.ColorStateList.valueOf(UiPalette.accent)
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(4))
            addView(text("DESTINATION", 10, UiPalette.textMuted, bold = true), matchWrap(bottom = 3))
            addView(
                text(destinationLabel.ifBlank { "Selected menu location could not be resolved" }, 12, UiPalette.text, bold = true),
                matchWrap(bottom = 9)
            )
            addView(text("A new series copies the event structure of an existing series. Choose which group in this season hub should contain it.", 12, UiPalette.textMuted), matchWrap(bottom = 9))
            addView(actionButton("Choose event template") {
                showSearchableChoiceDialog(
                    "Choose template series",
                    "Search series name, description or ID",
                    options,
                    {
                        "${it.optString("displayTitle").ifBlank { it.optString("titleText") }} · ID ${it.optInt("id")}"
                    },
                    {
                        listOf(
                            it.optString("titleText"), it.optString("titleKey"),
                            it.optString("descriptionText"), it.optString("descriptionKey"),
                            it.optInt("id").toString()
                        )
                    }
                ) { selected ->
                    selectedTemplate = selected.optInt("id")
                    templateLabel.text = selected.optString("displayTitle")
                        .ifBlank { selected.optString("titleText") } + " · ID " + selectedTemplate
                    val inferred = inferCareerHubGroupIndex(
                        selectedTemplate ?: -1, groupOptions,
                        options.associateBy { it.optInt("id", -1) }
                    )
                    val position = groupOptions.indexOfFirst { it.index == inferred }
                    if (position >= 0) groupSpinner.setSelection(position)
                }
            }, matchWrap(bottom = 4))
            addView(templateLabel, matchWrap(bottom = 9))
            if (groupOptions.isNotEmpty()) {
                addView(text("GROUP", 10, UiPalette.textMuted, bold = true), matchWrap(bottom = 4))
                addView(groupSpinner, matchWrap(bottom = 5))
                addView(onlySelectedCard, matchWrap(bottom = 3))
                addView(
                    text(
                        "When enabled, all three series groups and their existing card entries in this season hub are cleared before adding the new series. The underlying series, tier and event records are not deleted.",
                        11, UiPalette.textMuted
                    ),
                    matchWrap(bottom = 9)
                )
            }
            addView(title, matchWrap(bottom = 8))
            addView(description, matchWrap())
        }
        val dialog = AlertDialog.Builder(this).setTitle("Add a Career series")
            .setView(ScrollView(this).apply { addView(body) })
            .setNegativeButton("Cancel", null).setPositiveButton("Create series", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val template = selectedTemplate
                val name = title.text.toString().trim()
                val desc = description.text.toString().trim()
                if (template == null) { careerInspectorStatus.text = "Choose an event template first."; return@setOnClickListener }
                if (name.isBlank()) { careerInspectorStatus.text = "Enter the name that should appear in RR3."; return@setOnClickListener }
                val selectedHubList = groupOptions.getOrNull(groupSpinner.selectedItemPosition)?.index ?: -1
                val keepOnlySelectedCard = groupOptions.isNotEmpty() && onlySelectedCard.isChecked
                dialog.dismiss()
                var createdSeriesId = -1
                runCareerSeriesPackage(
                    entry, -1, template, name, desc,
                    afterBuild = { result ->
                        createdSeriesId = result.optInt("id", -1)
                        if (createdSeriesId >= 0) {
                            selectedCareerSeriesId = createdSeriesId
                            selectedCareerTierId = -1
                            selectedCareerDestinationIds = null
                            selectedCareerDestinationLabel = ""
                        }
                    },
                    afterRefresh = {
                        if (createdSeriesId >= 0) {
                            runCareerSeriesLinkPackage(
                                entry, superGroupIndex, nodePath, createdSeriesId,
                                selectedHubList, cardTemplateSeriesId = template,
                                replaceHubContent = keepOnlySelectedCard
                            ) {
                                selectedCareerSeriesId = createdSeriesId
                                selectedCareerTierId = -1
                                selectedCareerDestinationIds = null
                                selectedCareerDestinationLabel = ""
                            }
                        }
                    }
                )
            }
        }
        dialog.show()
    }

    private fun showRenameCareerSeriesDialog(item: JSONObject) {
        val entry = currentCareerEntry ?: return
        val title = editBox("Name shown in RR3", item.optString("titleText").ifBlank { item.optString("displayTitle") }, numeric = false)
        val description = editBox("Description shown in RR3", item.optString("descriptionText").ifBlank { item.optString("displayDescription") }, numeric = false)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(4))
            addView(text("These are the resolved English display strings referenced by this series. The series ID, tiers and event structure remain unchanged.", 12, UiPalette.textMuted), matchWrap(bottom = 9))
            addView(title, matchWrap(bottom = 8))
            addView(description, matchWrap())
        }
        val dialog = AlertDialog.Builder(this).setTitle("Rename Career series")
            .setView(body).setNegativeButton("Cancel", null).setPositiveButton("Save names", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = title.text.toString().trim()
                val desc = description.text.toString().trim()
                if (name.isBlank() && desc.isBlank()) { careerInspectorStatus.text = "Enter a series title or description."; return@setOnClickListener }
                dialog.dismiss()
                val id = item.optInt("id")
                runCareerSeriesPackage(entry, id, id, name, desc)
            }
        }
        dialog.show()
    }

    private fun confirmHideCareerSeries(item: JSONObject) {
        val entry = currentCareerEntry ?: return
        val id = item.optInt("id")
        val display = item.optString("displayTitle").ifBlank { item.optString("titleText") }
        AlertDialog.Builder(this)
            .setTitle("Hide $display from the game menu?")
            .setMessage("This hides the series from standard Career menu pages. The underlying series, tier and event records remain in events.dat so their IDs and other game references stay valid; no records are deleted.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Remove from menu") { _, _ ->
                runCareerSeriesPackage(entry, id, id, "", "", hideFromMenu = true)
            }
            .show()
    }

    private fun confirmDeleteCareerSeries(item: JSONObject) {
        val entry = currentCareerEntry ?: return
        val id = item.optInt("id", -1)
        if (id < 0) return
        val title = item.optString("displayTitle").ifBlank {
            item.optString("titleText").ifBlank { "series " + id }
        }
        AlertDialog.Builder(this)
            .setTitle("Delete " + title + "?")
            .setMessage(
                "This permanently deletes the series record, all of its tier/event records, and every class/season menu link to it. " +
                    "The game-text entries are left harmlessly unused. This cannot be undone from the editor."
            )
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete series") { _, _ ->
                runCareerDeleteSeriesPackage(entry, id)
            }
            .show()
    }

    private fun careerAutoLoadKey(entry: GameDataFile): String =
        (preferences.getString("game_data_root_dir", "") ?: "") + "|" + entry.relativePath

    private fun ensureCareerDetailsLoaded() {
        if (!::careerDetailsContainer.isInitialized) return
        if (indexedGameFiles.isEmpty()) {
            currentCareerEntry = null
            loadedCareerAutoLoadKey = null
            loadingCareerIndexPath = null
            careerDetailsContainer.removeAllViews()
            if (::careerPathSelectorContainer.isInitialized) {
                careerPathSelectorContainer.removeAllViews()
                careerPathSelectorContainer.addView(
                    text("Waiting for the depot index…", 11, UiPalette.textSubtle), matchWrap()
                )
            }
            careerInspectorStatus.text = "Career data will load automatically when the depot index is ready."
            return
        }
        val entry = indexedGameFiles.firstOrNull { candidate ->
            candidate.relativePath.replace('\\', '/').lowercase(Locale.ROOT).endsWith("data/events.dat.nct")
        }
        if (entry == null) {
            currentCareerEntry = null
            loadedCareerAutoLoadKey = null
            loadingCareerIndexPath = null
            careerDetailsContainer.removeAllViews()
            if (::careerPathSelectorContainer.isInitialized) {
                careerPathSelectorContainer.removeAllViews()
                careerPathSelectorContainer.addView(
                    text("No indexed data/events.dat.nct file was found. Index the RR3 depot or import the career file below.", 11, UiPalette.textSubtle),
                    matchWrap()
                )
            }
            careerInspectorStatus.text = "No indexed data/events.dat.nct file was found."
            return
        }
        val key = careerAutoLoadKey(entry)
        if (loadedCareerAutoLoadKey == key || loadingCareerIndexPath == entry.relativePath) return
        inspectCareerGameFile(entry, forceReload = false)
    }

    private fun inspectCareerGameFile(entry: GameDataFile, forceReload: Boolean = false) {
        val key = careerAutoLoadKey(entry)
        if (!forceReload && (loadedCareerAutoLoadKey == key || loadingCareerIndexPath == entry.relativePath)) return
        // Career database files live in persistent app storage; do not delete them when switching views.
        currentCareerPlainFile = null
        loadingCareerIndexPath = entry.relativePath
        careerInspectorStatus.text = "Loading ${entry.relativePath}…"
        val loadingToken = if (careerPackageWriteInProgress) null
            else beginEventsLoadingStatus("Loading EVENTS…")
        Rr3BackgroundExecutor.execute(showProgress = false) {
            val plainFile = newCacheFile("rr3-career-plain")
            try {
                val cacheDirectory = File(filesDir, "career_events_cache").apply { mkdirs() }
                val sourceModified = entry.rootPath?.let { runCatching { File(it).lastModified() }.getOrDefault(0L) } ?: 0L
                val cacheKey = ("career-inspector-hub-fields-v2|" + key + "|" + entry.sizeBytes + "|" + sourceModified).hashCode().toUInt().toString(16)
                val persistentPlain = File(cacheDirectory, "$cacheKey.dat")
                val persistentPayload = File(cacheDirectory, "$cacheKey.json")
                val cacheHit = !forceReload && persistentPlain.isFile &&
                    persistentPlain.length() > 0L && persistentPayload.isFile
                val payload: JSONObject
                val size: Long
                if (cacheHit) {
                    size = persistentPlain.length()
                    payload = JSONObject(persistentPayload.readText(Charsets.UTF_8))
                    if (!payload.optBoolean("ok") || (payload.optJSONArray("menu")?.length() ?: 0) == 0) {
                        throw IllegalStateException("The saved career cache is incomplete. Reload the career database to rebuild it.")
                    }
                } else {
                    val sourceFile = newCacheFile("rr3-career-inspect-source")
                    try {
                        copyGameFileToFile(entry, sourceFile)
                        decodeCareerFile(sourceFile, entry.name, plainFile)
                        size = plainFile.length()
                        // The byte-array inspector includes the actual in-game menu tree.
                        // The file-path inspector currently omits that hierarchy.
                        payload = JSONObject(NativeBridge.nativeInspectRr3Career(sourceFile.readBytes()))
                        if (!payload.optBoolean("ok")) {
                            throw IllegalStateException(payload.optString("error", "Could not parse this career file."))
                        }
                        plainFile.copyTo(persistentPlain, overwrite = true)
                    } finally {
                        sourceFile.delete()
                    }
                }
                currentCareerPlainFile = persistentPlain
                val names = runCatching { readRr3EnglishTextLookup() }.getOrDefault(emptyMap())
                val seriesItems = payload.optJSONArray("series")
                for (index in 0 until (seriesItems?.length() ?: 0)) {
                    val item = seriesItems?.optJSONObject(index) ?: continue
                    val resolvedTitle = Rr3Localization.resolve(item.optString("titleKey"), names)
                    val resolvedDescription = Rr3Localization.resolve(item.optString("descriptionKey"), names)
                    item.put("titleText", resolvedTitle.orEmpty())
                    item.put("descriptionText", resolvedDescription.orEmpty())
                    item.put("displayTitle", resolvedTitle ?: Rr3Localization.fallbackName(item.optString("titleKey")))
                    item.put("displayDescription", resolvedDescription ?: item.optString("descriptionKey").takeIf { it.isNotBlank() }?.let { Rr3Localization.fallbackName(it) }.orEmpty())
                    item.put("titleResolved", resolvedTitle != null)
                    item.put("descriptionResolved", resolvedDescription != null)
                }
                val tierItems = payload.optJSONArray("tiers")
                for (index in 0 until (tierItems?.length() ?: 0)) {
                    val item = tierItems?.optJSONObject(index) ?: continue
                    val nameKey = item.optString("nameKey")
                    val displayKey = item.optString("displayKey")
                    val resolvedName = Rr3Localization.resolve(nameKey, names)
                    val resolvedDisplay = Rr3Localization.resolve(displayKey, names)
                    item.put("nameText", resolvedName.orEmpty())
                    item.put("displayText", resolvedDisplay.orEmpty())
                    item.put("displayName", resolvedName ?: nameKey.takeIf { it.isNotBlank() }?.let { Rr3Localization.fallbackName(it) }.orEmpty())
                    item.put("displayTitle", resolvedDisplay ?: displayKey.takeIf { it.isNotBlank() }?.let { Rr3Localization.fallbackName(it) }.orEmpty())
                    item.put("nameResolved", resolvedName != null)
                    item.put("displayResolved", resolvedDisplay != null)
                }
                val menuItems = payload.optJSONArray("menu")
                fun resolveMenuNode(node: JSONObject, superGroupIndex: Int, nodePath: String) {
                    val nameKey = node.optString("nameKey")
                    val flavourKey = node.optString("flavourKey")
                    val resolvedName = Rr3Localization.resolve(nameKey, names)
                    val resolvedFlavour = Rr3Localization.resolve(flavourKey, names)
                    val savedName = preferences.getString(
                        careerMenuOverrideKey(superGroupIndex, nodePath, "name"), null
                    )
                    val savedFlavour = preferences.getString(
                        careerMenuOverrideKey(superGroupIndex, nodePath, "flavour"), null
                    )
                    node.put("nameText", savedName ?: resolvedName ?: Rr3Localization.fallbackName(nameKey))
                    node.put("flavourText", savedFlavour ?: resolvedFlavour.orEmpty())
                    val hub = node.optJSONObject("hub")
                    if (hub != null) {
                        fun resolveHubFields(sourceName: String, targetName: String) {
                            val source = hub.optJSONArray(sourceName)
                            val resolved = org.json.JSONArray()
                            for (fieldIndex in 0 until (source?.length() ?: 0)) {
                                val key = source?.optString(fieldIndex).orEmpty()
                                val text = Rr3Localization.resolve(key, names)
                                    ?: if (key.startsWith("GAMETEXT_")) Rr3Localization.fallbackName(key) else key
                                resolved.put(text)
                            }
                            hub.put(targetName, resolved)
                        }
                        node.optJSONArray("parentCardStrings")?.let {
                            hub.put("parentCardStrings", it)
                        }
                        resolveHubFields("headerStrings", "headerTexts")
                        resolveHubFields("footerStrings", "footerTexts")
                        resolveHubFields("parentCardStrings", "parentCardTexts")
                    }
                    val hubCards = hub?.optJSONArray("cards")
                    for (cardIndex in 0 until (hubCards?.length() ?: 0)) {
                        val card = hubCards?.optJSONObject(cardIndex) ?: continue
                        val titleKey = card.optString("titleKey")
                        val descriptionKey = card.optString("descriptionKey")
                        card.put("titleText", Rr3Localization.resolve(titleKey, names)
                            ?: Rr3Localization.fallbackName(titleKey))
                        card.put("descriptionText", Rr3Localization.resolve(descriptionKey, names).orEmpty())
                    }
                    val children = node.optJSONArray("children")
                    for (childIndex in 0 until (children?.length() ?: 0)) {
                        children?.optJSONObject(childIndex)?.let {
                            resolveMenuNode(it, superGroupIndex, "$nodePath/$childIndex")
                        }
                    }
                }
                for (menuIndex in 0 until (menuItems?.length() ?: 0)) {
                    val group = menuItems?.optJSONObject(menuIndex) ?: continue
                    val nodes = group.optJSONArray("groups")
                    for (nodeIndex in 0 until (nodes?.length() ?: 0)) {
                        nodes?.optJSONObject(nodeIndex)?.let {
                            resolveMenuNode(it, menuIndex, nodeIndex.toString())
                        }
                    }
                }
                if (!cacheHit) {
                    val temporaryPayload = File(cacheDirectory, "$cacheKey.json.tmp")
                    temporaryPayload.writeText(payload.toString(), Charsets.UTF_8)
                    if (persistentPayload.exists()) persistentPayload.delete()
                    if (!temporaryPayload.renameTo(persistentPayload)) {
                        temporaryPayload.delete()
                        throw IllegalStateException("Could not persist the decoded career menu cache.")
                    }
                }
                runOnUiThread {
                    currentCareerEntry = entry.takeIf {
                        it.relativePath.replace('\\', '/').lowercase(Locale.ROOT).endsWith("data/events.dat.nct")
                    }
                    renderCareerDetails(entry.name, size.toInt(), payload)
                    val totalSeries = seriesItems?.length() ?: 0
                    val resolvedSeries = (0 until totalSeries).count { index ->
                        seriesItems?.optJSONObject(index)?.optBoolean("titleResolved", false) == true
                    }
                    val totalTiers = tierItems?.length() ?: 0
                    val resolvedTiers = (0 until totalTiers).count { index ->
                        val tier = tierItems?.optJSONObject(index)
                        tier?.optBoolean("nameResolved", false) == true || tier?.optBoolean("displayResolved", false) == true
                    }
                    loadingCareerIndexPath = null
                    loadedCareerAutoLoadKey = careerAutoLoadKey(entry)
                    careerInspectorStatus.text = "Loaded ${entry.relativePath} (${size} bytes). English names resolved for ${resolvedSeries}/${totalSeries} series and ${resolvedTiers}/${totalTiers} tiers; remaining keys use readable fallbacks."
                    recordRecentFile(entry.name, "asset:${entry.relativePath}", "career")
                    if (careerPackageRefreshPending) {
                        careerPackageRefreshPending = false
                        careerPackageWriteInProgress = false
                        hideCareerPackageProgress()
                        val followUp = afterCareerPackageRefresh
                        afterCareerPackageRefresh = null
                        followUp?.invoke()
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    loadingCareerIndexPath = null
                    careerInspectorStatus.text = e.message ?: "Could not load this career file."
                    if (careerPackageRefreshPending) {
                        careerPackageRefreshPending = false
                        careerPackageWriteInProgress = false
                        hideCareerPackageProgress()
                        afterCareerPackageRefresh = null
                    }
                }
            } catch (e: OutOfMemoryError) {
                runOnUiThread {
                    loadingCareerIndexPath = null
                    careerInspectorStatus.text = "Android ran out of memory while loading this career file."
                    if (careerPackageRefreshPending) {
                        careerPackageRefreshPending = false
                        careerPackageWriteInProgress = false
                        hideCareerPackageProgress()
                        afterCareerPackageRefresh = null
                    }
                }
            } finally {
                plainFile.delete()
                loadingToken?.let(::endEventsLoadingStatus)
            }
        }
    }
    private fun openCarEditorFile(uri: Uri) {
        carEditorStatus.text = "Reading car data file…"
        val loadingToken = beginLoadingProgress("Reading car data file…")
        Rr3BackgroundExecutor.execute(showProgress = false) {
            try {
                val name = displayName(uri)
                recordRecentFile(name, uri.toString(), "car")
                if (!name.lowercase().endsWith(".bin.nct")) {
                    throw IllegalArgumentException("Choose a car data file ending in .bin.nct.")
                }
                val input = contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("Could not open the selected car data file.")
                val bytes = input.use { it.readBytes() }
                val payload = JSONObject(NativeBridge.nativeInspectRr3Car(bytes))
                if (!payload.optBoolean("ok")) {
                    throw IllegalStateException(payload.optString("error", "Could not parse this car file."))
                }
                runOnUiThread {
                    currentCarOriginal = bytes
                    currentCarEntry = null
                    currentCarName = name
                    renderCarFields(payload)
                    carEditorStatus.text = "Loaded $name (${bytes.size} bytes) · No unsaved changes."
                    openToolFullScreen("Car Editor · $name", carEditorStatus, carFieldsContainer)
                }
            } catch (e: Exception) {
                runOnUiThread { carEditorStatus.text = e.message ?: "Could not inspect this car file." }
            } catch (e: OutOfMemoryError) {
                runOnUiThread { carEditorStatus.text = "Android ran out of memory while reading this car file." }
            } finally {
                endLoadingProgress(loadingToken)
            }
        }
    }
    private fun renderCarFields(payload: JSONObject) {
        carFieldsContainer.removeAllViews()
        carFieldInputs.clear()
        val fields = payload.optJSONArray("fields") ?: return
        val original = linkedMapOf<String, String>()
        val textByteLimits = linkedMapOf<String, Int>()
        for (i in 0 until fields.length()) {
            val item = fields.optJSONObject(i) ?: continue
            val key = item.optString("key")
            if (key.isBlank() || key == "id") continue
            val label = item.optString("label", key)
            val value = item.optString("value")
            original[key] = value
            if (item.optBoolean("text")) {
                textByteLimits[key] = value.toByteArray(Charsets.UTF_8).size
            }
            val fieldCard = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(11), dp(12), dp(11))
                background = rounded(UiPalette.background, dp(12).toFloat())
            }
            carFieldsContainer.addView(fieldCard, matchWrap(bottom = 8))
            fieldCard.addView(text(label, 12, UiPalette.textMuted, bold = true), matchWrap())
            val isNumericField = !item.optBoolean("text") && key != "gear_ratios"
            val input = editBox("Whole number value", value, numeric = isNumericField)
            fieldCard.addView(input, matchWrap(top = 7))
            if (item.optBoolean("text")) {
                val originalByteCount = value.toByteArray(Charsets.UTF_8).size
                val byteStatus = text(
                    "UTF-8 length: $originalByteCount / $originalByteCount bytes",
                    10,
                    UiPalette.textSubtle
                )
                fieldCard.addView(byteStatus, matchWrap(top = 5))
                input.addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                        val currentBytes = s?.toString()?.toByteArray(Charsets.UTF_8)?.size ?: 0
                        val valid = currentBytes == originalByteCount
                        byteStatus.text = "UTF-8 length: $currentBytes / $originalByteCount bytes"
                        byteStatus.setTextColor(if (valid) UiPalette.textSubtle else UiPalette.accent)
                    }
                    override fun afterTextChanged(s: Editable?) = Unit
                })
            }
            val wholeNumber = value.toLongOrNull()
            if (isNumericField && wholeNumber != null &&
                wholeNumber in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()
            ) {
                val span = (if (wholeNumber < 0) -wholeNumber else wholeNumber)
                    .div(2L).plus(100L).coerceIn(100L, 1_000_000L)
                val rangeMin = (wholeNumber - span).coerceAtLeast(Int.MIN_VALUE.toLong())
                val rangeMax = (wholeNumber + span).coerceAtMost(Int.MAX_VALUE.toLong())
                if (rangeMax > rangeMin) {
                    fieldCard.addView(text("Adjust with slider", 10, UiPalette.textSubtle), matchWrap(top = 8))
                    val slider = SeekBar(this).apply {
                        max = 1000
                        progress = 500
                    }
                    var syncingSlider = false
                    slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                            if (syncingSlider) return
                            val edited = rangeMin + ((rangeMax - rangeMin) * progress.toLong() / 1000L)
                            val next = edited.toString()
                            if (input.text.toString() != next) input.setText(next)
                        }
                        override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                        override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
                    })
                    input.addTextChangedListener(object : TextWatcher {
                        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                            val edited = s?.toString()?.toLongOrNull() ?: return
                            if (edited !in rangeMin..rangeMax) return
                            val progress = (((edited - rangeMin) * 1000L) / (rangeMax - rangeMin))
                                .toInt().coerceIn(0, 1000)
                            if (slider.progress != progress) {
                                syncingSlider = true
                                slider.progress = progress
                                syncingSlider = false
                            }
                        }
                        override fun afterTextChanged(s: Editable?) = Unit
                    })
                    fieldCard.addView(slider, matchWrap(top = 2))
                }
            }
            carFieldInputs[key] = input
        }
        currentCarOriginalFields = original
        carUndoHistory.clear()
        carRedoHistory.clear()
        carUndoHistory.add(carFieldInputs.mapValues { it.value.text.toString() })
        carFieldInputs.values.forEach { input ->
            input.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    if (!applyingCarHistory) {
                        pushCarUndoSnapshot()
                        updateCarEditorDirtyStatus()
                    }
                }
            })
        }
        if (carFieldInputs.isEmpty()) {
            carFieldsContainer.addView(text("No editable fields were returned.", 12, UiPalette.textSubtle), matchWrap())
            return
        }
        val historyRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        carUndoButton = compactActionButton("Undo") { undoCarEdit() }
        carRedoButton = compactActionButton("Redo") { redoCarEdit() }
        historyRow.addView(carUndoButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(6)
        })
        historyRow.addView(carRedoButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        carFieldsContainer.addView(historyRow, matchWrap(top = 8, bottom = 4))
        updateCarHistoryButtons()
        updateCarEditorDirtyStatus()
        carFieldsContainer.addView(
            actionButton(if (currentCarEntry != null) "Save changes to depot" else "Build and export") { buildCarEditorOutput() },
            matchWrap(top = 8)
        )
    }
    private fun pushCarUndoSnapshot() {
        val snapshot = carFieldInputs.mapValues { it.value.text.toString() }
        if (carUndoHistory.lastOrNull() == snapshot) return
        carUndoHistory.add(snapshot)
        if (carUndoHistory.size > 120) carUndoHistory.removeAt(0)
        carRedoHistory.clear()
        updateCarHistoryButtons()
    }

    private fun applyCarHistorySnapshot(snapshot: Map<String, String>) {
        applyingCarHistory = true
        try {
            carFieldInputs.forEach { (key, input) ->
                val value = snapshot[key] ?: return@forEach
                if (input.text.toString() != value) input.setText(value)
            }
        } finally {
            applyingCarHistory = false
        }
        updateCarHistoryButtons()
        updateCarEditorDirtyStatus()
    }

    private fun undoCarEdit() {
        if (carUndoHistory.size <= 1) return
        carRedoHistory.add(carUndoHistory.removeAt(carUndoHistory.lastIndex))
        applyCarHistorySnapshot(carUndoHistory.last())
    }

    private fun redoCarEdit() {
        if (carRedoHistory.isEmpty()) return
        val next = carRedoHistory.removeAt(carRedoHistory.lastIndex)
        carUndoHistory.add(next)
        applyCarHistorySnapshot(next)
    }

    private fun updateCarHistoryButtons() {
        if (::carUndoButton.isInitialized) {
            carUndoButton.isEnabled = carUndoHistory.size > 1
            carUndoButton.alpha = if (carUndoHistory.size > 1) 1f else 0.45f
        }
        if (::carRedoButton.isInitialized) {
            carRedoButton.isEnabled = carRedoHistory.isNotEmpty()
            carRedoButton.alpha = if (carRedoHistory.isNotEmpty()) 1f else 0.45f
        }
    }

    private fun updateCarEditorDirtyStatus() {
        if (!::carEditorStatus.isInitialized || carFieldInputs.isEmpty()) return
        val changed = carFieldInputs.count { (key, input) ->
            input.text.toString() != currentCarOriginalFields[key]
        }
        carEditorStatus.text = if (changed == 0) {
            "Loaded $currentCarName · No unsaved changes."
        } else {
            "$changed unsaved field change(s) · ${if (currentCarEntry != null) "Save changes to depot" else "Build and export"} when ready."
        }
    }

    private fun buildCarEditorOutput() {
        val original = currentCarOriginal ?: run {
            carEditorStatus.text = "Open a car data file first."
            return
        }
        // Capture every field on the UI thread before starting the worker.
        val editedValues = carFieldInputs.mapValues { (_, input) -> input.text.toString() }
        val changedValues = editedValues.filter { (key, value) ->
            value != currentCarOriginalFields[key]
        }
        if (changedValues.isEmpty()) {
            carEditorStatus.text = "No changes detected. Edit at least one field before building."
            return
        }

        val revisionName = currentCarName
        carEditorStatus.text = "Rebuilding " + changedValues.size + " changed field(s)…"
        Rr3BackgroundExecutor.execute {
            try {
                var output = original
                for ((key, value) in changedValues) {
                    output = NativeBridge.nativeSetRr3CarField(output, key, value)
                        ?: throw IllegalStateException(NativeBridge.nativeGetRr3CarError())
                }
                if (output.contentEquals(original)) {
                    throw IllegalStateException("The rebuilt data is identical to the original. Check that the edited values are different.")
                }
                val indexedSource = currentCarEntry
                val localizationFields = setOf("name_key", "make_key", "model", "make")
                if (indexedSource == null && changedValues.keys.any { it in localizationFields }) {
                    throw IllegalStateException(
                        "Changing a car name or make needs the matching gametext.txt and text_en.txt files. " +
                            "Open this car from the indexed RR3 depot so the car data and translations can be updated together."
                    )
                }
                if (indexedSource != null) {
                    var workspace: File? = null
                    val packageDirectory = newCacheFile("rr3-car-editor-package")
                    try {
                        val relativePath = indexedSource.relativePath.replace('\\', '/')
                        val staged = stageNativeAssetWorkspace(
                            "rr3-car-editor-assets", false, false, setOf(relativePath)
                        )
                        workspace = staged.first
                        packageDirectory.deleteRecursively()
                        if (!packageDirectory.mkdirs()) {
                            throw IllegalStateException("Could not create a temporary car-edit package folder.")
                        }
                        val result = JSONObject(NativeBridge.nativeBuildRr3CarEditorPackage(
                            workspace.absolutePath,
                            staged.second,
                            original,
                            relativePath,
                            changedValues.keys.toTypedArray(),
                            changedValues.values.toTypedArray(),
                            packageDirectory.absolutePath
                        ))
                        if (!result.optBoolean("ok")) {
                            throw IllegalStateException(result.optString("error", "Could not rebuild the car package."))
                        }
                        val expected = nativeWorkspaceFingerprints(workspace, staged.second)
                        val written = writeDepotPackageFromDirectory(
                            packageDirectory, "Car Editor", expected
                        )
                        val carOutput = File(packageDirectory, relativePath.replace('/', File.separatorChar))
                        if (!carOutput.isFile) {
                            throw IllegalStateException("The verified package did not contain the rebuilt car data file.")
                        }
                        val updatedCar = carOutput.readBytes()
                        runOnUiThread {
                            currentCarOriginal = updatedCar.copyOf()
                            currentCarOriginalFields = editedValues
                            carUndoHistory.clear()
                            carUndoHistory.add(editedValues)
                            carRedoHistory.clear()
                            updateCarHistoryButtons()
                            updateCarEditorDirtyStatus()
                            carEditorStatus.text =
                                result.optString("report", "Saved the car package.") +
                                    "\\nSaved and verified ${written.size} depot file(s)."
                        }
                    } finally {
                        workspace?.deleteRecursively()
                        packageDirectory.deleteRecursively()
                    }
                } else {
                    runCatching {
                        Rr3WorkshopStore.recordRevision(
                            this@MainActivity, "Car Editor", revisionName,
                            original, output, changedValues.keys.toList()
                        )
                    }
                    pendingTransformedFile?.delete()
                    pendingTransformedFile = null
                    pendingTransformedData = output
                    pendingTransformedName = currentCarName
                    pendingOutputForDataEditor = false
                    pendingOutputForBrowser = false
                    pendingOutputForCarEditor = true
                    runOnUiThread {
                        carEditorStatus.text = "Car data rebuilt successfully (${output.size} bytes). Choose an output destination."
                        launchRr3OutputPicker()
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    carEditorStatus.text = e.message ?: "Could not rebuild this car file."
                }
            } catch (e: OutOfMemoryError) {
                runOnUiThread {
                    carEditorStatus.text = "Android ran out of memory while rebuilding this car file. The original remains unchanged."
                }
            }
        }
    }
    private fun openCareerInspectorFile(uri: Uri) {
        careerInspectorStatus.text = "Streaming and inspecting career file…"
        val loadingToken = beginEventsLoadingStatus("Loading EVENTS…")
        Rr3BackgroundExecutor.execute(showProgress = false) {
            val plainFile = newCacheFile("rr3-career-plain")
            try {
                val name = displayName(uri)
                recordRecentFile(name, uri.toString(), "career")
                if (!name.equals("events.dat.nct", ignoreCase = true)) {
                    throw IllegalArgumentException("Choose the RR3 data/events.dat.nct file.")
                }
                val size = transformUriToCache(uri, plainFile)
                currentCareerPlainFile = plainFile
                val payload = JSONObject(NativeBridge.nativeInspectRr3CareerFile(plainFile.absolutePath))
                if (!payload.optBoolean("ok")) {
                    throw IllegalStateException(payload.optString("error", "Could not parse this career file."))
                }
                runOnUiThread {
                    currentCareerEntry = null
                    renderCareerDetails(name, size.toInt(), payload)
                    careerInspectorStatus.text = "Inspected $name (${size} bytes)."
                    openToolFullScreen("Career Inspector · $name", careerInspectorStatus, careerDetailsContainer)
                }
            } catch (e: Exception) {
                runOnUiThread { careerInspectorStatus.text = e.message ?: "Could not inspect this career file." }
            } catch (e: OutOfMemoryError) {
                runOnUiThread { careerInspectorStatus.text = "Android ran out of memory while inspecting this career file." }
            } finally {
                if (currentCareerPlainFile !== plainFile) plainFile.delete()
                endEventsLoadingStatus(loadingToken)
            }
        }
    }
    private fun renderCareerPathSelector(
        menu: org.json.JSONArray?,
        seriesById: Map<Int, JSONObject>,
        tiersBySeriesId: Map<Int, List<JSONObject>>
    ) {
        data class VariantOption(val label: String, val node: JSONObject, val path: String)

        val categories = (0 until (menu?.length() ?: 0)).mapNotNull { menu?.optJSONObject(it) }
        careerPathSelectorContainer.removeAllViews()
        if (categories.isEmpty()) {
            careerPathSelectorContainer.addView(
                text("The decoded events.dat file contains no career menu categories to build a path from.", 11, UiPalette.textSubtle),
                matchWrap()
            )
            return
        }

        val dropdownHeaderRows = mutableMapOf<String, LinearLayout>()

        fun addDropdown(label: String): Spinner {
            val header = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            header.addView(
                text(label.uppercase(Locale.ROOT), 10, UiPalette.textMuted, bold = true),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            dropdownHeaderRows[label] = header
            careerPathSelectorContainer.addView(header, matchWrap(top = 7, bottom = 3))
            return Spinner(this).also { spinner ->
                spinner.background = rounded(UiPalette.surfaceRaised, dp(11).toFloat()).apply {
                    setStroke(dp(1), UiPalette.outline)
                }
                spinner.setPopupBackgroundDrawable(rounded(UiPalette.surfaceRaised, dp(12).toFloat()).apply {
                    setStroke(dp(1), UiPalette.outline)
                })
                spinner.dropDownVerticalOffset = dp(5)
                spinner.dropDownWidth = ViewGroup.LayoutParams.MATCH_PARENT
                spinner.minimumHeight = dp(48)
                careerPathSelectorContainer.addView(spinner, matchWrap(bottom = 5))
            }
        }

        fun addDropdownPlus(label: String, onEdit: (() -> Unit)? = null, onClick: () -> Unit) {
            val header = dropdownHeaderRows[label] ?: return
            val plus = compactActionButton("+", onClick).apply {
                textSize = 19f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                minWidth = dp(40)
                minHeight = dp(34)
                setPadding(dp(4), 0, dp(4), 0)
                contentDescription = "Add $label"
            }
            header.addView(
                plus,
                LinearLayout.LayoutParams(dp(42), dp(34)).apply { marginStart = dp(6) }
            )
            if (onEdit != null) {
                val edit = compactActionButton("✎", onEdit).apply {
                    textSize = 14f
                    typeface = Typeface.DEFAULT
                    gravity = Gravity.CENTER
                    minWidth = dp(32)
                    minHeight = dp(30)
                    setPadding(dp(3), 0, dp(3), 0)
                    contentDescription = "Edit $label"
                }
                header.addView(
                    edit,
                    LinearLayout.LayoutParams(dp(34), dp(30)).apply { marginStart = dp(3) }
                )
            }
        }

        fun setOptions(
            spinner: Spinner,
            labels: List<String>,
            initialPosition: Int = 0,
            onSelected: (Int) -> Unit
        ) {
            spinner.adapter = object : ArrayAdapter<String>(
                this,
                android.R.layout.simple_spinner_item,
                labels
            ) {
                private fun styledRow(position: Int, recycled: View?, parent: ViewGroup, dropDown: Boolean): View {
                    val row = (recycled as? TextView) ?: TextView(this@MainActivity)
                    row.text = if (dropDown) labels[position] else labels[position] + "   ▾"
                    row.textSize = if (dropDown) 13f else 12f
                    row.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                    row.setTextColor(
                        if (dropDown && position == spinner.selectedItemPosition) UiPalette.primary
                        else UiPalette.text
                    )
                    row.gravity = Gravity.CENTER_VERTICAL
                    row.includeFontPadding = false
                    row.maxLines = if (dropDown) 4 else 3
                    row.ellipsize = null
                    row.setPadding(dp(13), dp(if (dropDown) 12 else 13), dp(13), dp(if (dropDown) 12 else 13))
                    row.minimumHeight = dp(46)
                    row.setBackgroundColor(
                        if (dropDown && position == spinner.selectedItemPosition) UiPalette.burgundy
                        else Color.TRANSPARENT
                    )
                    return row
                }

                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                    styledRow(position, convertView, parent, false)

                override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View =
                    styledRow(position, convertView, parent, true)
            }
            spinner.isEnabled = labels.isNotEmpty()
            if (labels.isEmpty()) return
            val safePosition = initialPosition.coerceIn(labels.indices)
            spinner.setSelection(safePosition, false)
            spinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
                override fun onItemSelected(
                    parent: android.widget.AdapterView<*>?,
                    view: View?,
                    position: Int,
                    id: Long
                ) {
                    if (position in labels.indices) onSelected(position)
                }
            }
            onSelected(safePosition)
        }

        fun nodeLabel(node: JSONObject, kind: String = "auto"): String =
            Rr3EditorLogic.cleanCareerMenuLabel(
                node.optString("nameText").ifBlank { node.optString("nameKey") },
                kind
            ).ifBlank { "Unnamed selection" }

        fun collectVariantOptions(classNode: JSONObject, classPath: String): List<VariantOption> {
            val options = mutableListOf(VariantOption("Direct series", classNode, classPath))
            fun visit(node: JSONObject, nodePath: String, parentLabels: List<String>) {
                val pathLabels = parentLabels + nodeLabel(node, "variant")
                options.add(VariantOption(pathLabels.joinToString("  ›  "), node, nodePath))
                val children = node.optJSONArray("children")
                for (index in 0 until (children?.length() ?: 0)) {
                    val child = children?.optJSONObject(index) ?: continue
                    visit(child, "$nodePath/$index", pathLabels)
                }
            }
            val children = classNode.optJSONArray("children")
            for (index in 0 until (children?.length() ?: 0)) {
                val child = children?.optJSONObject(index) ?: continue
                visit(child, "$classPath/$index", emptyList())
            }
            return options
        }

        fun addActionRow(buttons: List<TextView>) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            buttons.forEachIndexed { index, button ->
                row.addView(
                    button,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (index > 0) marginStart = dp(5)
                    }
                )
            }
            careerPathSelectorContainer.addView(row, matchWrap(top = 5, bottom = 2))
        }

        val categorySpinner = addDropdown("Category")
        val classSpinner = addDropdown("Class")
        val variantSpinner = addDropdown("Season / Variant")
        val seriesSpinner = addDropdown("Series")
        val tierSpinner = addDropdown("Tier")
        val selectedTierContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        careerPathSelectorContainer.addView(selectedTierContainer, matchWrap(top = 8))

        var activeClass: JSONObject? = null
        var activeVariant: JSONObject? = null
        var activeVariantPath = ""

        if (currentCareerEntry != null) {
            addDropdownPlus("Class", onEdit = {
                val selected = activeClass
                val entry = currentCareerEntry
                if (selected == null || entry == null) careerInspectorStatus.text = "Choose a class to edit first."
                else showCareerMenuNodeDialog(entry, selectedCareerSuperGroupIndex, selectedCareerClassPath, "rename_class", selected)
            }) {
                currentCareerEntry?.let {
                    showCareerMenuNodeDialog(it, selectedCareerSuperGroupIndex, "", "add_class", null)
                }
            }
            addDropdownPlus("Season / Variant", onEdit = {
                val selected = activeVariant
                val entry = currentCareerEntry
                if (selected == null || entry == null || activeVariantPath == selectedCareerClassPath ||
                    (selected.optInt("type", -1) != 2 && selectedCareerCategoryName != "Career")) {
                    careerInspectorStatus.text = "Choose a season / variant to edit first."
                } else {
                    showCareerMenuNodeDialog(entry, selectedCareerSuperGroupIndex, activeVariantPath, "rename_variant", selected)
                }
            }) {
                val entry = currentCareerEntry
                val classNode = activeClass
                if (entry == null || classNode == null) {
                    careerInspectorStatus.text = "Choose a class before adding a season / variant."
                } else {
                    val isCareerCategory = categories.getOrNull(selectedCareerSuperGroupIndex)
                        ?.optInt("kind", -1) == 0
                    val selectedNode = activeVariant
                    val addParent = if (isCareerCategory && selectedNode != null) selectedNode else classNode
                    val addParentPath = if (isCareerCategory && selectedNode != null)
                        activeVariantPath else selectedCareerClassPath
                    val children = addParent.optJSONArray("children")
                    val templates = if (isCareerCategory) emptyList() else
                        (0 until (children?.length() ?: 0)).mapNotNull { childIndex ->
                            val child = children?.optJSONObject(childIndex) ?: return@mapNotNull null
                            if (child.optInt("type", -1) != 2) return@mapNotNull null
                            val label = nodeLabel(child, "variant")
                            if (label.isBlank()) return@mapNotNull null
                            "$addParentPath/$childIndex" to label
                        }
                    showCareerMenuNodeDialog(
                        entry, selectedCareerSuperGroupIndex, addParentPath,
                        "add_variant", null, templates
                    )
                }
            }
            addDropdownPlus("Series", onEdit = {
                val selected = seriesById[selectedCareerSeriesId]
                if (selected == null) careerInspectorStatus.text = "Choose a series to edit first."
                else showRenameCareerSeriesDialog(selected)
            }) {
                if (activeVariant != null) {
                    currentCareerEntry?.let {
                        val groupOptions = if (activeVariant?.optInt("type", -1) == 2) {
                            careerHubGroupOptions(activeClass, seriesById)
                        } else emptyList()
                        val destinationParts = mutableListOf<String>()
                        Rr3EditorLogic.cleanCareerMenuLabel(selectedCareerCategoryName)
                            .takeIf { it.isNotBlank() }?.let(destinationParts::add)
                        activeClass?.let { nodeLabel(it, "class") }
                            ?.takeIf { it.isNotBlank() }?.let(destinationParts::add)
                        if (activeVariantPath != selectedCareerClassPath) {
                            activeVariant?.let { nodeLabel(it, "variant") }
                                ?.takeIf { it.isNotBlank() }?.let(destinationParts::add)
                        }
                        showNewCareerSeriesDialog(
                            seriesById.values.toList(), selectedCareerSuperGroupIndex,
                            activeVariantPath, groupOptions,
                            destinationParts.joinToString("  ›  ")
                        )
                    }
                } else {
                    careerInspectorStatus.text = "Choose a class or season before adding a series."
                }
            }
            addDropdownPlus("Tier", onEdit = {
                val seriesId = selectedCareerSeriesId
                val entry = currentCareerEntry
                val selected = tiersBySeriesId[seriesId].orEmpty().firstOrNull {
                    it.optInt("id", -1) == selectedCareerTierId
                }
                if (entry == null || seriesId < 0 || selected == null) {
                    careerInspectorStatus.text = "Choose a tier to edit first."
                } else {
                    showCareerTierDialog(
                        entry, seriesId, selected.optInt("id", -1), "rename",
                        selected.optString("nameText").ifBlank { selected.optString("displayName") },
                        selected.optString("displayText").ifBlank { selected.optString("displayTitle") }
                    )
                }
            }) {
                val seriesId = selectedCareerSeriesId
                val entry = currentCareerEntry
                if (entry == null || seriesId < 0) {
                    careerInspectorStatus.text = "Choose a series before adding a tier."
                } else {
                    val availableTiers = tiersBySeriesId[seriesId].orEmpty().sortedBy { it.optInt("index") }
                    val template = availableTiers.firstOrNull { it.optInt("id", -1) == selectedCareerTierId }
                        ?: availableTiers.firstOrNull()
                    if (template == null) {
                        careerInspectorStatus.text = "This series has no tier to use as a template."
                    } else {
                        showCareerTierDialog(
                            entry, seriesId, template.optInt("id", -1), "add",
                            template.optString("displayName").ifBlank { template.optString("nameText") },
                            template.optString("displayTitle").ifBlank { template.optString("displayText") }
                        )
                    }
                }
            }
        }

        val categoryLabels = categories.map { it.optString("name").ifBlank { "Career" } }
        val savedCategoryIndex = selectedCareerSuperGroupIndex.takeIf {
            it in categories.indices && categories[it].optString("name") == selectedCareerCategoryName
        } ?: categories.indexOfFirst { it.optString("name") == selectedCareerCategoryName }
            .takeIf { it >= 0 } ?: 0

        setOptions(categorySpinner, categoryLabels, savedCategoryIndex) { categoryIndex ->
            val category = categories[categoryIndex]
            val categoryName = category.optString("name")
            if (selectedCareerCategoryName != categoryName || selectedCareerSuperGroupIndex != categoryIndex) {
                selectedCareerClassPath = "0"
                selectedCareerVariantPath = ""
                selectedCareerSeriesId = -1
                selectedCareerTierId = -1
                selectedCareerDestinationIds = null
                selectedCareerDestinationLabel = ""
            }
            selectedCareerCategoryName = categoryName
            selectedCareerSuperGroupIndex = categoryIndex
            val groups = category.optJSONArray("groups")
            val classes = (0 until (groups?.length() ?: 0)).mapNotNull { groups?.optJSONObject(it) }
            val classLabels = classes.map { nodeLabel(it, "class") }
            val desiredClassIndex = selectedCareerClassPath.toIntOrNull()
                ?.takeIf { it in classes.indices } ?: 0

            setOptions(classSpinner, classLabels, desiredClassIndex) { classIndex ->
                val selectedClass = classes[classIndex]
                val classPath = classIndex.toString()
                if (selectedCareerClassPath != classPath) {
                    selectedCareerVariantPath = classPath
                    selectedCareerSeriesId = -1
                    selectedCareerTierId = -1
                    selectedCareerDestinationIds = null
                    selectedCareerDestinationLabel = ""
                }
                selectedCareerClassPath = classPath
                activeClass = selectedClass
                val variants = collectVariantOptions(selectedClass, classPath)
                val desiredVariantIndex = variants.indexOfFirst {
                    it.path == selectedCareerVariantPath
                }.takeIf { it >= 0 } ?: 0

                setOptions(variantSpinner, variants.map { it.label }, desiredVariantIndex) { variantIndex ->
                    val selectedVariantOption = variants[variantIndex]
                    val selectedVariant = selectedVariantOption.node
                    val variantPath = selectedVariantOption.path
                    if (selectedCareerVariantPath != variantPath) {
                        selectedCareerSeriesId = -1
                        selectedCareerTierId = -1
                        selectedCareerDestinationIds = null
                        selectedCareerDestinationLabel = ""
                    }
                    selectedCareerVariantPath = variantPath
                    activeVariant = selectedVariant
                    activeVariantPath = variantPath
                    val seriesItems = careerMenuSeriesItems(selectedVariant, seriesById)
                    val desiredSeriesIndex = seriesItems.indexOfFirst {
                        it.first == selectedCareerSeriesId
                    }.takeIf { it >= 0 } ?: 0

                    setOptions(seriesSpinner, seriesItems.map { (id, series) ->
                        series.optString("displayTitle")
                            .ifBlank { series.optString("titleText") }
                            .ifBlank { series.optString("titleKey") }
                            .ifBlank { "Series $id" }
                    }, desiredSeriesIndex) { seriesIndex ->
                        val (seriesId, _) = seriesItems[seriesIndex]
                        if (selectedCareerSeriesId != seriesId) selectedCareerTierId = -1
                        selectedCareerSeriesId = seriesId
                        val tiers = tiersBySeriesId[seriesId].orEmpty().sortedBy { it.optInt("index") }
                        val desiredTierIndex = tiers.indexOfFirst {
                            it.optInt("id", -1) == selectedCareerTierId
                        }.takeIf { it >= 0 } ?: 0

                        setOptions(tierSpinner, tiers.map { tier ->
                            Rr3EditorLogic.formatCareerTierName(
                                tier.optString("displayName").ifBlank {
                                    tier.optString("nameText").ifBlank { tier.optString("nameKey") }
                                },
                                tier.optString("displayTitle").ifBlank { tier.optString("displayText") },
                                tier.optInt("index")
                            )
                        }, desiredTierIndex) { tierIndex ->
                            val tier = tiers[tierIndex]
                            val tierId = tier.optInt("id", -1)
                            selectedCareerTierId = tierId
                            val categoryLabel = Rr3EditorLogic.cleanCareerMenuLabel(category.optString("name"), "auto")
                            val classLabel = nodeLabel(selectedClass, "class")
                            val variantLabel = selectedVariantOption.label
                            val seriesLabel = seriesItems[seriesIndex].second.optString("displayTitle")
                                .ifBlank { seriesItems[seriesIndex].second.optString("titleText") }
                                .ifBlank { seriesItems[seriesIndex].second.optString("titleKey") }
                            val tierLabel = Rr3EditorLogic.formatCareerTierName(
                                tier.optString("displayName").ifBlank {
                                    tier.optString("nameText").ifBlank { tier.optString("nameKey") }
                                },
                                tier.optString("displayTitle").ifBlank { tier.optString("displayText") },
                                tier.optInt("index")
                            )
                            selectedCareerDestinationIds = seriesId to tierId
                            selectedCareerDestinationLabel = listOf(
                                categoryLabel, classLabel, variantLabel, seriesLabel, tierLabel
                            ).filter { it.isNotBlank() }.joinToString("  ›  ")
                            selectedTierContainer.removeAllViews()
                            val card = LinearLayout(this).apply {
                                orientation = LinearLayout.VERTICAL
                                setPadding(dp(10), dp(9), dp(10), dp(9))
                                background = rounded(UiPalette.surface, dp(9).toFloat())
                            }
                            selectedTierContainer.addView(card, matchWrap())
                            card.addView(
                                text(selectedCareerDestinationLabel, 12, UiPalette.text, bold = true),
                                matchWrap()
                            )
                            card.addView(
                                text("${tier.optInt("events")} event configuration(s)", 10, UiPalette.textSecondary),
                                matchWrap(top = 3)
                            )
                            if (currentCareerEntry != null) {
                                card.addView(
                                    compactActionButton("Allowed cars · ${tier.optInt("cars")}") {
                                        showCareerAllowedCarsDialog(seriesId, tierId, tier.optJSONArray("allowedCars"))
                                    },
                                    matchWrap(top = 6)
                                )
                                card.addView(
                                    compactActionButton("＋  Add event") {
                                        showAddCareerEventDialog(seriesId, tierId)
                                    },
                                    matchWrap(top = 5)
                                )
                                card.addView(
                                    compactActionButton("Rename tier") {
                                        showCareerTierDialog(
                                            currentCareerEntry!!, seriesId, tierId, "rename",
                                            tier.optString("displayName").ifBlank { tier.optString("nameText") },
                                            tier.optString("displayTitle").ifBlank { tier.optString("displayText") }
                                        )
                                    },
                                    matchWrap(top = 5)
                                )
                                card.addView(
                                    compactActionButton("Remove tier") {
                                        confirmRemoveCareerTier(seriesId, tierId, tier.optString("displayName"))
                                    },
                                    matchWrap(top = 5)
                                )
                            }
                            lateinit var loadButton: TextView
                            loadButton = compactActionButton("Load event configurations") {
                                loadCareerTierEvents(seriesId, tierId, card, loadButton)
                            }
                            card.addView(loadButton, matchWrap(top = 5))
                        }
                        if (tiers.isEmpty()) {
                            selectedTierContainer.removeAllViews()
                            careerInspectorStatus.text = "This series has no tier records."
                        }
                    }
                    if (seriesItems.isEmpty()) {
                        setOptions(tierSpinner, emptyList()) {}
                        selectedTierContainer.removeAllViews()
                        careerInspectorStatus.text = "No series are linked to this season or variant."
                    }
                }
                if (variants.isEmpty()) {
                    setOptions(seriesSpinner, emptyList()) {}
                    setOptions(tierSpinner, emptyList()) {}
                    selectedTierContainer.removeAllViews()
                    careerInspectorStatus.text = "No season, variant or series entries were found under this class."
                }
            }
            if (classes.isEmpty()) {
                setOptions(variantSpinner, emptyList()) {}
                setOptions(seriesSpinner, emptyList()) {}
                setOptions(tierSpinner, emptyList()) {}
                selectedTierContainer.removeAllViews()
                careerInspectorStatus.text = "No class selections were found in this category."
            }
        }

        if (currentCareerEntry != null) {
            addActionRow(listOf(
                compactActionButton("Rename class") {
                    val node = activeClass
                    if (node != null) currentCareerEntry?.let {
                        showCareerMenuNodeDialog(it, selectedCareerSuperGroupIndex, selectedCareerClassPath, "rename_class", node)
                    }
                },
                compactActionButton("Remove class") {
                    val node = activeClass
                    if (node != null) currentCareerEntry?.let {
                        confirmRemoveCareerMenuNode(it, selectedCareerSuperGroupIndex, selectedCareerClassPath, "class", node)
                    }
                }
            ))
            addActionRow(listOf(
                compactActionButton("Rename variant") {
                    val node = activeVariant
                    if (node != null && activeVariantPath != selectedCareerClassPath) currentCareerEntry?.let {
                        showCareerMenuNodeDialog(it, selectedCareerSuperGroupIndex, activeVariantPath, "rename_variant", node)
                    } else careerInspectorStatus.text = "Choose a nested season/variant to rename."
                },
                compactActionButton("Remove variant") {
                    val node = activeVariant
                    if (node != null && activeVariantPath != selectedCareerClassPath) currentCareerEntry?.let {
                        confirmRemoveCareerMenuNode(it, selectedCareerSuperGroupIndex, activeVariantPath, "season/variant", node)
                    } else careerInspectorStatus.text = "Choose a nested season/variant to remove."
                },
                compactActionButton("Link existing series") {
                    if (activeVariant != null) currentCareerEntry?.let {
                        val groupOptions = if (activeVariant?.optInt("type", -1) == 2) {
                            careerHubGroupOptions(activeClass, seriesById)
                        } else emptyList()
                        showCareerLinkSeriesDialog(
                            it, selectedCareerSuperGroupIndex, activeVariantPath,
                            seriesById.values.toList(), groupOptions
                        )
                    }
                }
            ))
            addActionRow(listOf(
                compactActionButton("Edit hub fields") {
                    val entry = currentCareerEntry
                    val selectedNode = activeVariant
                    // The class itself can also be a type-2 hub (for example
                    // the Formula 1 parent hub). Do not reject it merely
                    // because its path equals the selected class path.
                    val node = selectedNode?.takeIf { it.optInt("type", -1) == 2 }
                        ?: activeClass?.takeIf { it.optInt("type", -1) == 2 }
                    val nodePath = if (node === selectedNode) activeVariantPath else selectedCareerClassPath
                    val hub = node?.optJSONObject("hub")
                    when {
                        entry == null -> careerInspectorStatus.text = "Open the indexed events.dat.nct from the RR3 depot to edit hub fields."
                        node == null || hub == null || hub.optBoolean("parseError") ->
                            careerInspectorStatus.text = "Select a valid Season / Variant hub first. Its hub record could not be decoded."
                        else -> {
                            careerInspectorStatus.text = "Opening hub fields for " +
                                node.optString("nameText").ifBlank { node.optString("nameKey") } + "…"
                            showCareerHubFieldsDialog(
                                entry, selectedCareerSuperGroupIndex, nodePath, hub
                            )
                        }
                    }
                }
            ))
        }
    }

    private fun showCareerMenuNodeDialog(
        entry: GameDataFile,
        superGroupIndex: Int,
        nodePath: String,
        operation: String,
        node: JSONObject?,
        templateOptions: List<Pair<String, String>> = emptyList()
    ) {
        val isRename = operation.startsWith("rename")
        val nameInput = editBox("Selection name", if (isRename) node?.optString("nameText").orEmpty() else "", numeric = false)
        val flavourInput = editBox("Optional description", if (isRename) node?.optString("flavourText").orEmpty() else "", numeric = false)
        val kind = if (operation.contains("variant")) "season / variant" else "class selection"
        val templateSpinner = if (operation == "add_variant" && templateOptions.isNotEmpty()) {
            Spinner(this).apply {
                adapter = ArrayAdapter(
                    this@MainActivity,
                    android.R.layout.simple_spinner_dropdown_item,
                    templateOptions.map { it.second }
                )
                setSelection(0, false)
            }
        } else null
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(4))
            addView(text(if (operation == "add_class") "A new class copies a neutral class layout. Its menu records are independent." else if (operation == "add_variant" && selectedCareerCategoryName == "Career") "A new Career selection starts as an empty menu entry, so it has no playable content yet. After adding it, select it and use + Series to create a series or Link existing series to attach one." else if (operation == "add_variant") "A new Motorsport season/variant is added under its class and receives a compatible season hub. Series links start empty." else "This changes the menu label and localized text. Existing series links are retained.", 12, UiPalette.textSecondary), matchWrap(bottom = 10))
            addView(text("NAME", 10, UiPalette.accent, bold = true), matchWrap(bottom = 4))
            addView(nameInput, matchWrap(bottom = 9))
            if (templateSpinner != null) {
                addView(text("COPY STRUCTURE FROM", 10, UiPalette.accent, bold = true), matchWrap(top = 10, bottom = 4))
                addView(templateSpinner, matchWrap(bottom = 7))
            }
            addView(text("DESCRIPTION / FLAVOUR", 10, UiPalette.accent, bold = true), matchWrap(bottom = 4))
            addView(flavourInput, matchWrap())
        }
        val title = when (operation) { "add_class" -> "Add class selection"; "add_variant" -> "Add season / variant"; else -> "Rename " + kind }
        val dialog = AlertDialog.Builder(this).setTitle(title).setView(body).setNegativeButton("Cancel", null).setPositiveButton(if (isRename) "Save changes" else "Add", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = nameInput.text.toString().trim()
                val flavour = flavourInput.text.toString().trim()
                when {
                    name.isBlank() -> careerInspectorStatus.text = "Enter a name for this " + kind + "."
                    name.length > 128 -> careerInspectorStatus.text = "The name must be 128 characters or fewer."
                    flavour.length > 256 -> careerInspectorStatus.text = "The description must be 256 characters or fewer."
                    else -> {
                        dialog.dismiss()
                        val selectedTemplatePath = templateSpinner?.selectedItemPosition
                            ?.let(templateOptions::getOrNull)?.first.orEmpty()
                        runCareerMenuNodePackage(
                            entry, superGroupIndex, nodePath, operation, name, flavour,
                            selectedTemplatePath
                        ) { result ->
                            val madeIndex = result.optInt("id", -1)
                            val labelPath = when (operation) {
                                "add_class" -> madeIndex.takeIf { it >= 0 }?.toString()
                                "add_variant" -> madeIndex.takeIf { it >= 0 }?.let { "$nodePath/$it" }
                                "rename_class", "rename_variant" -> nodePath
                                else -> null
                            }
                            if (labelPath != null) {
                                preferences.edit()
                                    .putString(careerMenuOverrideKey(superGroupIndex, labelPath, "name"), name)
                                    .putString(careerMenuOverrideKey(superGroupIndex, labelPath, "flavour"), flavour)
                                    .apply()
                            }
                            when (operation) {
                                "add_class" -> if (madeIndex >= 0) {
                                    selectedCareerClassPath = madeIndex.toString()
                                    selectedCareerVariantPath = selectedCareerClassPath
                                    selectedCareerSeriesId = -1
                                    selectedCareerTierId = -1
                                    selectedCareerDestinationIds = null
                                }
                                "add_variant" -> if (madeIndex >= 0) {
                                    selectedCareerVariantPath = nodePath + "/" + madeIndex
                                    selectedCareerSeriesId = -1
                                    selectedCareerTierId = -1
                                    selectedCareerDestinationIds = null
                                }
                            }
                        }
                    }
                }
            }
        }
        dialog.show()
    }

    private fun confirmRemoveCareerMenuNode(entry: GameDataFile, superGroupIndex: Int, nodePath: String, kind: String, node: JSONObject) {
        val displayName = Rr3EditorLogic.cleanCareerMenuLabel(node.optString("nameText").ifBlank { node.optString("nameKey") }, "auto")
        val operation = if (kind == "class") "remove_class" else "remove_variant"
        AlertDialog.Builder(this).setTitle("Remove " + displayName + "?")
            .setMessage("This removes the " + kind + " selection from the Career menu. Its linked series, tiers and events remain in events.dat. Any nested season/variant selections beneath it are removed as menu entries too.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Remove selection") { _, _ ->
                runCareerMenuNodePackage(entry, superGroupIndex, nodePath, operation) {
                    clearCareerMenuOverrides(superGroupIndex, nodePath)
                    if (kind == "class") { selectedCareerClassPath = "0"; selectedCareerVariantPath = "0" }
                    else selectedCareerVariantPath = selectedCareerClassPath
                    selectedCareerSeriesId = -1
                    selectedCareerTierId = -1
                    selectedCareerDestinationIds = null
                    selectedCareerDestinationLabel = ""
                }
            }.show()
    }

    private fun showCareerLinkSeriesDialog(
        entry: GameDataFile,
        superGroupIndex: Int,
        nodePath: String,
        options: List<JSONObject>,
        groupOptions: List<CareerHubGroupOption> = emptyList()
    ) {
        if (options.isEmpty()) { careerInspectorStatus.text = "There are no series available to link."; return }
        showSearchableChoiceDialog(
            "Link a series", "Search series name, description or ID", options,
            { it.optString("displayTitle").ifBlank { it.optString("titleText").ifBlank { it.optString("titleKey") } } + " · ID " + it.optInt("id") },
            { item -> listOf(item.optString("titleText"), item.optString("titleKey"), item.optString("descriptionText"), item.optString("descriptionKey"), item.optInt("id").toString()) }
        ) { selected ->
            val id = selected.optInt("id", -1)
            if (id >= 0) {
                val link = { groupIndex: Int ->
                    runCareerSeriesLinkPackage(entry, superGroupIndex, nodePath, id, groupIndex) {
                        selectedCareerSeriesId = id
                        selectedCareerTierId = -1
                        selectedCareerDestinationIds = null
                    }
                }
                if (groupOptions.isEmpty()) {
                    link(-1)
                } else {
                    AlertDialog.Builder(this)
                        .setTitle("Choose season group")
                        .setSingleChoiceItems(groupOptions.map { it.label }.toTypedArray(), 0) { dialog, which ->
                            dialog.dismiss()
                            groupOptions.getOrNull(which)?.let { link(it.index) }
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }
        }
    }

    private fun showCareerTierDialog(entry: GameDataFile, seriesId: Int, tierId: Int, operation: String, initialName: String, initialDisplay: String = "") {
        val add = operation == "add"
        val nameInput = editBox("Tier name", if (add) "" else initialName, numeric = false)
        val displayInput = editBox("Tier display title (optional)", if (add) "" else initialDisplay, numeric = false)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(4))
            addView(text(if (add) "The new tier copies this tier's RR3 event and allowed-car structure, then receives a new ID and position." else "Only the tier's localized labels change. Its events, allowed cars and series reference are preserved.", 12, UiPalette.textSecondary), matchWrap(bottom = 10))
            addView(text("NAME", 10, UiPalette.accent, bold = true), matchWrap(bottom = 4))
            addView(nameInput, matchWrap(bottom = 9))
            addView(text("DISPLAY TITLE", 10, UiPalette.accent, bold = true), matchWrap(bottom = 4))
            addView(displayInput, matchWrap())
        }
        val dialog = AlertDialog.Builder(this).setTitle(if (add) "Add tier" else "Rename tier").setView(body).setNegativeButton("Cancel", null).setPositiveButton(if (add) "Create tier" else "Save changes", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = nameInput.text.toString().trim()
                val display = displayInput.text.toString().trim().ifBlank { name }
                when {
                    name.isBlank() -> careerInspectorStatus.text = "Enter a name for this tier."
                    name.length > 128 || display.length > 128 -> careerInspectorStatus.text = "Tier labels must be 128 characters or fewer."
                    else -> {
                        dialog.dismiss()
                        runCareerTierPackage(entry, seriesId, if (add) -1 else tierId, if (add) tierId else -1, operation, name, display) { result ->
                            selectedCareerSeriesId = seriesId
                            selectedCareerTierId = if (add) result.optInt("id", -1) else tierId
                            selectedCareerDestinationIds = selectedCareerTierId.takeIf { it >= 0 }?.let { seriesId to it }
                        }
                    }
                }
            }
        }
        dialog.show()
    }

    private fun confirmRemoveCareerTier(seriesId: Int, tierId: Int, displayName: String) {
        val entry = currentCareerEntry ?: return
        AlertDialog.Builder(this).setTitle("Remove " + displayName.ifBlank { "tier " + tierId } + "?")
            .setMessage("This permanently removes the tier record and its event configurations from events.dat. The series must retain at least one tier. This cannot be undone from the editor.")
            .setNegativeButton("Keep tier", null)
            .setPositiveButton("Remove tier") { _, _ ->
                runCareerTierPackage(entry, seriesId, tierId, -1, "remove") {
                    selectedCareerSeriesId = seriesId
                    selectedCareerTierId = -1
                    selectedCareerDestinationIds = null
                    selectedCareerDestinationLabel = ""
                }
            }.show()
    }
    private fun careerMenuSeriesReferences(node: JSONObject): List<Int> {
        val refs = mutableListOf<Int>()
        val pages = node.optJSONArray("pages")
        for (p in 0 until (pages?.length() ?: 0)) {
            val page = pages?.optJSONArray(p)
            for (i in 0 until (page?.length() ?: 0)) {
                page?.optInt(i, -1)?.takeIf { it >= 0 }?.let(refs::add)
            }
        }
        val lists = node.optJSONObject("hub")?.optJSONArray("seriesLists")
        for (p in 0 until (lists?.length() ?: 0)) {
            val list = lists?.optJSONArray(p)
            for (i in 0 until (list?.length() ?: 0)) {
                list?.optInt(i, -1)?.takeIf { it >= 0 }?.let(refs::add)
            }
        }
        return refs.distinct()
    }

    /**
     * Career menu page/list entries and hub-card seriesId fields are RR3's
     * internal series IDs, not positions in the series array. Resolve every
     * link through the ID map so one season cannot pick an unrelated series
     * whose array index happens to equal that ID.
     */
    private fun careerMenuSeriesItems(
        node: JSONObject,
        seriesById: Map<Int, JSONObject>
    ): List<Pair<Int, JSONObject>> {
        val found = linkedMapOf<Int, JSONObject>()
        careerMenuSeriesReferences(node).forEach { seriesId ->
            seriesById[seriesId]?.let { series ->
                found.putIfAbsent(seriesId, series)
            }
        }
        val cards = node.optJSONObject("hub")?.optJSONArray("cards")
        for (index in 0 until (cards?.length() ?: 0)) {
            val seriesId = cards?.optJSONObject(index)?.optInt("seriesId", -1) ?: -1
            if (seriesId >= 0) {
                seriesById[seriesId]?.let { found.putIfAbsent(seriesId, it) }
            }
        }
        return found.entries.map { it.key to it.value }
    }

    private fun renderCareerMenuNode(
        node: JSONObject,
        depth: Int,
        target: LinearLayout,
        seriesById: Map<Int, JSONObject>,
        tiersBySeriesId: Map<Int, List<JSONObject>>
    ) {
        val title = Rr3EditorLogic.cleanCareerMenuLabel(
            node.optString("nameText").ifBlank { node.optString("nameKey") }
        )
        val subtitle = Rr3EditorLogic.cleanCareerMenuLabel(node.optString("flavourText"), "variant")
        val pages = node.optJSONArray("pages")
        val seriesRefs = (0 until (pages?.length() ?: 0)).sumOf { pageIndex ->
            pages?.optJSONArray(pageIndex)?.length() ?: 0
        }
        val hub = node.optJSONObject("hub")
        val hubHeaderTexts = hub?.optJSONArray("headerTexts")
        val visibleHubHeader = (0 until (hubHeaderTexts?.length() ?: 0))
            .mapNotNull { index -> hubHeaderTexts?.optString(index)?.takeIf { it.isNotBlank() } }
            .joinToString(" · ")
        val hubLists = hub?.optJSONArray("seriesLists")
        val hubSeriesRefs = (0 until (hubLists?.length() ?: 0)).sumOf { listIndex ->
            hubLists?.optJSONArray(listIndex)?.length() ?: 0
        }
        val hubCards = hub?.optJSONArray("cards")
        val linkedSeries = careerMenuSeriesItems(node, seriesById)
        val indent = dp((depth * 12).coerceAtMost(48))
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10) + indent, dp(8), dp(10), dp(8))
            background = rounded(UiPalette.surface, dp(9).toFloat())
        }
        target.addView(card, matchWrap(bottom = 6))
        card.addView(text(title, 12, UiPalette.text, bold = true), matchWrap())
        if (subtitle.isNotBlank()) {
            card.addView(text(subtitle, 10, UiPalette.textSecondary), matchWrap(top = 2))
        }
        if (visibleHubHeader.isNotBlank()) {
            card.addView(
                text("Hub fields · " + visibleHubHeader, 9, UiPalette.textSecondary),
                matchWrap(top = 3)
            )
        }
        val childCount = node.optJSONArray("children")?.length() ?: 0
        if (seriesRefs > 0 || hubSeriesRefs > 0 || childCount > 0) {
            card.addView(
                text("${seriesRefs + hubSeriesRefs} series reference(s) · ${hubCards?.length() ?: 0} hub card(s) · $childCount nested group(s)", 9, UiPalette.textSubtle),
                matchWrap(top = 3)
            )
        }
        for (cardIndex in 0 until (hubCards?.length() ?: 0)) {
            val hubCard = hubCards?.optJSONObject(cardIndex) ?: continue
            val hubTitle = hubCard.optString("titleText").ifBlank { hubCard.optString("titleKey") }
            val hubDescription = hubCard.optString("descriptionText")
            card.addView(text(hubTitle, 11, UiPalette.text, bold = true), matchWrap(top = 5))
            if (hubDescription.isNotBlank()) {
                card.addView(text(hubDescription, 10, UiPalette.textSecondary), matchWrap(top = 2))
            }
        }
        for ((seriesId, seriesItem) in linkedSeries.take(12)) {
            val seriesTitle = seriesItem.optString("displayTitle").ifBlank {
                seriesItem.optString("titleText").ifBlank { seriesItem.optString("titleKey") }
            }
            val seriesDescription = seriesItem.optString("displayDescription")
            val linkedTiers = tiersBySeriesId[seriesId].orEmpty()
            val seriesCard = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(8), dp(7), dp(8), dp(7))
                background = rounded(UiPalette.background, dp(8).toFloat())
            }
            card.addView(seriesCard, matchWrap(top = 5))
            seriesCard.addView(text(seriesTitle, 11, UiPalette.text, bold = true), matchWrap())
            if (seriesDescription.isNotBlank()) {
                seriesCard.addView(text(seriesDescription, 9, UiPalette.textSecondary), matchWrap(top = 2))
            }
            if (linkedTiers.isNotEmpty()) {
                val tiersContainer = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    visibility = View.GONE
                }
                val tiersToggle = actionButton("Show ${linkedTiers.size} tier(s)") {
                    tiersContainer.visibility =
                        if (tiersContainer.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                }
                seriesCard.addView(tiersToggle, matchWrap(top = 5))
                seriesCard.addView(tiersContainer, matchWrap(top = 3))
                linkedTiers.sortedBy { it.optInt("index") }.forEach { tier ->
                    val tierId = tier.optInt("id", -1)
                    val tierTitle = Rr3EditorLogic.formatCareerTierName(
                        tier.optString("displayName").ifBlank {
                            tier.optString("nameText").ifBlank { tier.optString("nameKey") }
                        },
                        tier.optString("displayTitle").ifBlank { tier.optString("displayText") },
                        tier.optInt("index")
                    )
                    val tierCard = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(8), dp(7), dp(8), dp(7))
                        background = rounded(UiPalette.surfaceRaised, dp(7).toFloat())
                    }
                    tiersContainer.addView(tierCard, matchWrap(top = 4))
                    tierCard.addView(
                        text(tierTitle.ifBlank { "Tier " + (tier.optInt("index") + 1) }, 11, UiPalette.text, bold = true),
                        matchWrap()
                    )
                    tierCard.addView(
                        text("${tier.optInt("events")} event configuration(s)", 9, UiPalette.textSubtle),
                        matchWrap(top = 2)
                    )
                    if (tierId >= 0 && seriesId >= 0) {
                        lateinit var eventsButton: TextView
                        eventsButton = compactActionButton("Show event configurations") {
                            loadCareerTierEvents(seriesId, tierId, tierCard, eventsButton)
                        }
                        tierCard.addView(eventsButton, matchWrap(top = 4))
                    }
                }
            }
        }
        if (linkedSeries.size > 12) {
            card.addView(
                text("Showing 12 of ${linkedSeries.size} linked series", 9, UiPalette.textSubtle),
                matchWrap(top = 3)
            )
        }
        val children = node.optJSONArray("children")
        for (index in 0 until (children?.length() ?: 0)) {
            children?.optJSONObject(index)?.let {
                renderCareerMenuNode(it, depth + 1, target, seriesById, tiersBySeriesId)
            }
        }
    }

    private fun renderCareerDetails(name: String, size: Int, payload: JSONObject) {
        careerDetailsContainer.removeAllViews()
        careerPathSelectorContainer.removeAllViews()
        val summary = text(
            "$name · $size bytes\nFormat version: 0x${payload.optInt("version").toString(16).uppercase()}\n" +
                "Tracks: ${payload.optInt("tracks")} · Series: ${payload.optInt("seriesCount")} · " +
                "Tiers: ${payload.optInt("tiersCount")} · Events: ${payload.optInt("eventsCount")} · " +
                "Career groups: ${payload.optInt("superGroups")}",
            13,
            UiPalette.text
        )
        careerDetailsContainer.addView(summary, matchWrap(bottom = 12))
        val menu = payload.optJSONArray("menu")
        val menuSeries = payload.optJSONArray("series")
        // Every career menu page, hub list and card points to the series'
        // internal RR3 ID. Never use the series array position as a fallback.
        val menuSeriesById = linkedMapOf<Int, JSONObject>()
        for (index in 0 until (menuSeries?.length() ?: 0)) {
            val item = menuSeries?.optJSONObject(index) ?: continue
            val id = item.optInt("id", -1)
            if (id >= 0) menuSeriesById[id] = item
        }
        val menuTiers = payload.optJSONArray("tiers")
        val menuTiersBySeriesId = (0 until (menuTiers?.length() ?: 0))
            .mapNotNull { menuTiers?.optJSONObject(it) }
            .groupBy { it.optInt("seriesId", -1) }
        if ((menu?.length() ?: 0) > 0) {
            renderCareerPathSelector(menu, menuSeriesById, menuTiersBySeriesId)
            val hierarchyExpanded = preferences.getBoolean("career_menu_hierarchy_expanded", true)
            careerDetailsContainer.addView(
                sectionToggleRow("IN-GAME MENU HIERARCHY", "${menu?.length() ?: 0} groups", hierarchyExpanded) {
                    preferences.edit()
                        .putBoolean("career_menu_hierarchy_expanded", !hierarchyExpanded)
                        .apply()
                    renderCareerDetails(name, size, payload)
                },
                matchWrap(bottom = 7)
            )
            if (hierarchyExpanded) {
                for (menuIndex in 0 until (menu?.length() ?: 0)) {
                    val group = menu?.optJSONObject(menuIndex) ?: continue
                    val groupCard = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(11), dp(9), dp(11), dp(9))
                        background = rounded(UiPalette.surfaceRaised, dp(10).toFloat())
                    }
                    careerDetailsContainer.addView(groupCard, matchWrap(bottom = 8))
                    groupCard.addView(
                        text(Rr3EditorLogic.cleanCareerMenuLabel(group.optString("name")), 14, UiPalette.text, bold = true),
                        matchWrap(bottom = 5)
                    )
                    val nodes = group.optJSONArray("groups")
                    for (nodeIndex in 0 until (nodes?.length() ?: 0)) {
                        nodes?.optJSONObject(nodeIndex)?.let {
                            renderCareerMenuNode(it, 0, groupCard, menuSeriesById, menuTiersBySeriesId)
                        }
                    }
                }
            }
        } else {
            careerPathSelectorContainer.addView(
                text("No career menu hierarchy was found in this events.dat file. The path selector needs the menu records to map categories to series.", 11, UiPalette.textSubtle),
                matchWrap()
            )
        }
        val series = payload.optJSONArray("series")
        val trackNames = payload.optJSONArray("trackNames")
        careerTrackNames = (0 until (trackNames?.length() ?: 0))
            .mapNotNull { trackNames?.optString(it)?.takeIf(String::isNotBlank) }
            .distinct()
        val tierPayload = payload.optJSONArray("tiers")
        val eventTypePayload = payload.optJSONArray("eventTypes")
        careerAvailableEventTypes = (0 until (eventTypePayload?.length() ?: 0))
            .mapNotNull { eventTypePayload?.optInt(it) }
            .distinct().sorted()
        val search = editBox("Search series, tier names, text keys or IDs", "", numeric = false)
        careerDetailsContainer.addView(search, matchWrap(bottom = 10))
        val results = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        careerDetailsContainer.addView(results, matchWrap())
        val tiers = payload.optJSONArray("tiers")
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                renderCareerSearchResults(s?.toString().orEmpty(), series, tiers, results)
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        renderCareerSearchResults("", series, tiers, results)
    }

    private fun renderCareerSearchResults(
        rawQuery: String,
        series: org.json.JSONArray?,
        tiers: org.json.JSONArray?,
        target: LinearLayout
    ) {
        target.removeAllViews()
        val query = rawQuery.trim().lowercase(Locale.ROOT)
        val maxRowsPerGroup = 120
        val seriesItems = (0 until (series?.length() ?: 0)).mapNotNull { series?.optJSONObject(it) }
        val seriesById = seriesItems.associateBy { it.optInt("id") }
        val matchingSeries = seriesItems.filter { item ->
            Rr3EditorLogic.matchesTextQuery(
                listOf(
                    item.optInt("id").toString(), item.optString("titleKey"),
                    item.optString("descriptionKey"), item.optString("titleText"),
                    item.optString("descriptionText"), item.optString("displayTitle"),
                    item.optString("displayDescription"), item.optInt("type").toString()
                ), query
            )
        }
        val seriesExpanded = preferences.getBoolean("career_series_results_expanded", true)
        target.addView(
            sectionToggleRow("SERIES", "${matchingSeries.size} match(es)", seriesExpanded) {
                preferences.edit().putBoolean("career_series_results_expanded", !seriesExpanded).apply()
                renderCareerSearchResults(rawQuery, series, tiers, target)
            },
            matchWrap(bottom = 3)
        )
        if (seriesExpanded) {
            matchingSeries.take(maxRowsPerGroup).forEach { item ->
                val title = item.optString("displayTitle").ifBlank { item.optString("titleText") }
                val description = item.optString("displayDescription").ifBlank { item.optString("descriptionText") }
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(10), dp(9), dp(10), dp(9))
                    background = rounded(UiPalette.surface, dp(9).toFloat())
                }
                target.addView(card, matchWrap(bottom = 6))
                card.addView(text("${item.optInt("id")}  ·  $title", 13, UiPalette.text, bold = true), matchWrap())
                card.addView(text(description.ifBlank { "No description string resolved" }, 11, UiPalette.textSecondary), matchWrap(top = 3))
                val unresolved = !item.optBoolean("titleResolved", false) ||
                    (item.optString("descriptionKey").isNotBlank() && !item.optBoolean("descriptionResolved", false))
                card.addView(
                    text(if (unresolved) "Readable fallback · type ${item.optInt("type")}" else "RR3 series · type ${item.optInt("type")}", 9, UiPalette.textSubtle),
                    matchWrap(top = 3)
                )
                if (currentCareerEntry != null) {
                    val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                    actions.addView(
                        compactActionButton("Rename") { showRenameCareerSeriesDialog(item) },
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) }
                    )
                    actions.addView(
                        compactActionButton("Hide from game menu") { confirmHideCareerSeries(item) },
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    )
                    card.addView(actions, matchWrap(top = 7))
                    card.addView(
                        compactActionButton("Delete series and all tiers") { confirmDeleteCareerSeries(item) },
                        matchWrap(top = 5)
                    )
                }
            }
            if (matchingSeries.size > maxRowsPerGroup) {
                target.addView(text("Showing the first $maxRowsPerGroup of ${matchingSeries.size} matches. Refine the search to find a specific series.", 11, UiPalette.textSubtle), matchWrap(top = 4))
            }
        }
        val matchingTiers = (0 until (tiers?.length() ?: 0)).mapNotNull { tiers?.optJSONObject(it) }.filter { item ->
            val parentSeries = seriesById[item.optInt("seriesId")]
            val parentTitle = parentSeries?.optString("displayTitle").orEmpty()
                .ifBlank { parentSeries?.optString("titleText").orEmpty() }
            Rr3EditorLogic.matchesTextQuery(
                listOf(
                    item.optInt("id").toString(), item.optInt("seriesId").toString(),
                    item.optInt("cars").toString(), item.optInt("events").toString(),
                    item.optString("nameKey"), item.optString("displayKey"),
                    item.optString("nameText"), item.optString("displayText"),
                    item.optString("displayName"), item.optString("displayTitle"),
                    parentTitle, parentSeries?.optString("titleKey").orEmpty()
                ), query
            )
        }
        val tiersExpanded = preferences.getBoolean("career_tiers_results_expanded", true)
        target.addView(
            sectionToggleRow("TIER STRUCTURE", "${matchingTiers.size} match(es)", tiersExpanded) {
                preferences.edit().putBoolean("career_tiers_results_expanded", !tiersExpanded).apply()
                renderCareerSearchResults(rawQuery, series, tiers, target)
            },
            matchWrap(top = 10, bottom = 3)
        )
        if (tiersExpanded) {
            matchingTiers.take(maxRowsPerGroup).forEach { item ->
                val tierLabel = Rr3EditorLogic.formatCareerTierName(
                    item.optString("displayName").ifBlank {
                        item.optString("nameText").ifBlank { item.optString("nameKey") }
                    },
                    item.optString("displayTitle").ifBlank { item.optString("displayText") },
                    item.optInt("index")
                ).ifBlank { "Tier " + (item.optInt("index") + 1) }
                val seriesId = item.optInt("seriesId")
                val tierId = item.optInt("id")
                val parentSeries = seriesById[seriesId]
                val parentTitle = parentSeries?.optString("displayTitle").orEmpty()
                    .ifBlank { parentSeries?.optString("titleText").orEmpty() }
                val tierCard = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(10), dp(9), dp(10), dp(9))
                    background = rounded(UiPalette.surface, dp(9).toFloat())
                }
                target.addView(tierCard, matchWrap(bottom = 7))
                tierCard.addView(text(tierLabel, 12, UiPalette.text, bold = true), matchWrap())
                tierCard.addView(
                    text(parentTitle + " · Tier " + (item.optInt("index") + 1) + " · Series " + seriesId +
                        " · " + item.optInt("cars") + " allowed cars · " + item.optInt("events") + " events",
                        10, UiPalette.textSecondary),
                    matchWrap(top = 3)
                )
                if (currentCareerEntry != null) {
                    tierCard.addView(
                        compactActionButton("Allowed cars · ${item.optInt("cars")}") {
                            showCareerAllowedCarsDialog(seriesId, tierId, item.optJSONArray("allowedCars"))
                        },
                        matchWrap(top = 7, bottom = 3)
                    )
                    tierCard.addView(
                        compactActionButton("＋  Add event") { showAddCareerEventDialog(seriesId, tierId) },
                        matchWrap(top = 3, bottom = 5)
                    )
                }
                if (item.optInt("events") > 0) {
                    var loadButton: TextView? = null
                    loadButton = compactActionButton("Show ${item.optInt("events")} event(s)") {
                        loadCareerTierEvents(seriesId, tierId, tierCard, loadButton)
                    }
                    tierCard.addView(loadButton, matchWrap(top = 5))
                } else {
                    tierCard.addView(text("No event records in this tier.", 11, UiPalette.textSubtle), matchWrap(top = 5))
                }
            }
            if (matchingTiers.size > maxRowsPerGroup) {
                target.addView(text("Showing the first $maxRowsPerGroup of ${matchingTiers.size} matches. Search by series name, tier name or ID to narrow the list.", 11, UiPalette.textSubtle), matchWrap(top = 4))
            }
        }
        if (matchingSeries.isEmpty() && matchingTiers.isEmpty()) {
            target.addView(text("No series or tiers match this search.", 12, UiPalette.textSubtle), matchWrap())
        }
    }

    private fun loadCareerTierEvents(
        seriesId: Int,
        tierId: Int,
        tierCard: LinearLayout,
        it: TextView?
    ) {
        val source = currentCareerPlainFile
        if (source == null || !source.isFile) {
            careerInspectorStatus.text = "The decoded events.dat cache is no longer available. Reload Career data and try again."
            return
        }
        it?.isEnabled = false
        it?.text = "Loading events…"
        val loadingToken = beginEventsLoadingStatus("Loading EVENTS…")
        Rr3BackgroundExecutor.execute(showProgress = false) {
            try {
                val payload = JSONObject(NativeBridge.nativeInspectRr3CareerTierFile(source.absolutePath, seriesId, tierId))
                if (!payload.optBoolean("ok")) throw IllegalStateException(payload.optString("error", "Could not load this tier's events."))
                val events = payload.optJSONArray("eventItems") ?: org.json.JSONArray()
                val requestedTrackNames = (0 until events.length()).mapNotNull { index ->
                    events.optJSONObject(index)?.optString("track")?.takeIf { it.isNotBlank() }
                }.toSet()
                val unresolvedTrackNames = requestedTrackNames.map { it.lowercase(Locale.ROOT) }.toMutableSet()
                unresolvedTrackNames.removeAll(careerTrackDetailsCache.keys)
                if (unresolvedTrackNames.isNotEmpty()) {
                    val trackEntries = indexedGameFiles.filter { entry ->
                        val path = entry.relativePath.replace('\\', '/').lowercase(Locale.ROOT)
                        path.startsWith("tracks/data/") && path.endsWith(".bin.nct")
                    }
                    for (trackEntry in trackEntries) {
                        if (unresolvedTrackNames.isEmpty()) break
                        val fileKey = trackEntry.relativePath.replace('\\', '/').lowercase(Locale.ROOT)
                        val trackInfo = careerTrackFileDetailsCache[fileKey] ?: runCatching {
                            JSONObject(NativeBridge.nativeInspectRr3Track(readGameFile(trackEntry)))
                        }.getOrNull()?.takeIf { it.optBoolean("ok") }?.also {
                            careerTrackFileDetailsCache[fileKey] = it
                        }
                        val displayName = trackInfo?.optString("name").orEmpty()
                        if (displayName.isNotBlank()) {
                            val displayKey = displayName.lowercase(Locale.ROOT)
                            careerTrackDetailsCache[displayKey] = trackInfo!!
                            unresolvedTrackNames.remove(displayKey)
                        }
                    }
                }
                val eventTrackDetails = requestedTrackNames.associateWith { trackName ->
                    careerTrackDetailsCache[trackName.lowercase(Locale.ROOT)]
                }
                runOnUiThread {
                    it?.let { button -> tierCard.removeView(button) }
                    if (events.length() == 0) {
                        tierCard.addView(text("No event records in this tier.", 11, UiPalette.textSubtle), matchWrap(top = 5))
                    } else {
                        for (eventIndex in 0 until events.length()) {
                            val event = events.optJSONObject(eventIndex) ?: continue
                            val eventId = event.optInt("id", -1)
                            val eventType = event.optInt("type")
                            val eventTrack = event.optString("track")
                            val trackInfo = eventTrackDetails[eventTrack]
                            val trackFolder = trackInfo?.optString("folder").orEmpty()
                            val circuitBaseName = trackFolder.substringAfterLast('/').replace('_', ' ')
                                .takeIf { it.isNotBlank() } ?: eventTrack
                            val timeVariant = trackInfo?.optString("time").orEmpty().takeIf {
                                it.isNotBlank() && !it.equals("Noon", true) && !it.equals("Day", true)
                            }
                            val circuitName = if (timeVariant != null) "$circuitBaseName ($timeVariant)" else circuitBaseName
                            val circuitLayout = trackInfo?.optString("layout").orEmpty()
                            val eventPathLabel = buildList {
                                add(careerEventTypeLabel(eventType).uppercase(Locale.ROOT).replace("-", " "))
                                if (circuitName.isNotBlank()) add(circuitName)
                                if (circuitLayout.isNotBlank()) add(circuitLayout)
                            }.joinToString("  >  ")
                            val eventRow = LinearLayout(this).apply {
                                orientation = LinearLayout.VERTICAL
                                setPadding(dp(9), dp(8), dp(9), dp(8))
                                background = rounded(UiPalette.background, dp(8).toFloat())
                            }
                            tierCard.addView(eventRow, matchWrap(top = 5))
                            eventRow.addView(text(eventPathLabel.ifBlank { "Event $eventId  ·  $eventTrack" }, 12, UiPalette.text, bold = true), matchWrap())
                            eventRow.addView(
                                text("${careerEventTypeLabel(eventType)} · ${event.optInt("laps")} laps · Fame ${event.optInt("fame")} · Reward ${event.optInt("reward")}", 10, UiPalette.textSecondary),
                                matchWrap(top = 3)
                            )
                            if (currentCareerEntry != null && eventId >= 0) {
                                eventRow.addView(
                                    compactActionButton("Modify event") {
                                        showModifyCareerEventDialog(seriesId, tierId, event)
                                    },
                                    matchWrap(top = 6)
                                )
                                eventRow.addView(
                                    compactActionButton("Remove event") {
                                        confirmRemoveCareerEvent(seriesId, tierId, eventId, eventTrack)
                                    },
                                    matchWrap(top = 6)
                                )
                            }
                        }
                    }
                }
            } catch (error: Exception) {
                runOnUiThread {
                    it?.isEnabled = true
                    it?.text = "Retry loading events"
                    careerInspectorStatus.text = error.message ?: "Could not load tier events."
                }
            } catch (error: OutOfMemoryError) {
                runOnUiThread {
                    it?.isEnabled = true
                    it?.text = "Retry loading events"
                    careerInspectorStatus.text = "Android ran out of memory while loading this tier's events."
                }
            } finally {
                endEventsLoadingStatus(loadingToken)
            }
        }
    }

    private fun renderHomeQuickAccess() {
        if (!::homeQuickAccessContainer.isInitialized) return
        homeQuickAccessContainer.removeAllViews()
        val tools = listOf(
            "Index", "Save Editor", "Data Editor", "Car Editor", "Liveries",
            "Career", "Track Inspector", "Vehicle Lab", "UV Export", "Livery Studio",
            "Batch Tools", "Asset Graph", "Event Explorer", "Binary Lab",
            "Depot Diagnostics", "Modification History", "Projects", "Settings", "About"
        ).distinct()
        val popular = tools.map { tool ->
            Triple(tool, preferences.getInt("tool_usage_$tool", 0), preferences.getLong("tool_last_used_$tool", 0L))
        }.filter { it.second > 0 }
            .sortedWith(compareByDescending<Triple<String, Int, Long>> { it.second }.thenByDescending { it.third })
            .take(6).map { it.first }
        if (popular.isEmpty()) {
            homeQuickAccessContainer.addView(text("Your most-used tools will appear here as you use them.", 11, UiPalette.textSubtle), matchWrap())
            return
        }
        popular.chunked(2).forEachIndexed { rowIndex, rowTools ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            rowTools.forEachIndexed { index, tool ->
                val button = actionButton(tool) { selectTabAction?.invoke(tool) }
                row.addView(button, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (index == 0 && rowTools.size > 1) marginEnd = dp(6)
                })
            }
            homeQuickAccessContainer.addView(row, matchWrap(top = if (rowIndex == 0) 0 else 6))
        }
    }

    private fun recentFiles(): List<JSONObject> {
        val stored = preferences.getString("recent_files", "[]") ?: "[]"
        val array = runCatching { org.json.JSONArray(stored) }.getOrElse { org.json.JSONArray() }
        return (0 until array.length()).mapNotNull { array.optJSONObject(it) }
    }

    private fun recordRecentFile(name: String, source: String?, kind: String) {
        val next = org.json.JSONArray()
        val identity = source?.ifBlank { name } ?: name
        next.put(
            JSONObject()
                .put("name", name)
                .put("source", source ?: "")
                .put("kind", kind)
        )
        for (item in recentFiles()) {
            val oldIdentity = item.optString("source").ifBlank { item.optString("name") }
            if (oldIdentity == identity) continue
            if (next.length() >= 8) break
            next.put(item)
        }
        preferences.edit().putString("recent_files", next.toString()).apply()
    }

    private fun openRecentFile(item: JSONObject) {
        val source = item.optString("source")
        val kind = item.optString("kind")
        if (source.startsWith("content://")) {
            val uri = runCatching { Uri.parse(source) }.getOrNull() ?: return
            when (kind) {
                "car" -> { selectTabFromView("Car Editor"); openCarEditorFile(uri) }
                "track" -> { selectTabFromView("Track Inspector"); openTrackInspectorFile(uri) }
                "career" -> { selectTabFromView("Career"); openCareerInspectorFile(uri) }
                else -> { selectTabFromView("Data Editor"); openEditableDataFile(uri) }
            }
            return
        }
        val path = source.removePrefix("asset:")
        val entry = indexedGameFiles.firstOrNull { it.relativePath == path }
        if (entry == null) {
            setGameDataStatus("This recent depot file is no longer in the current index. Run a depot scan and retry.")
            return
        }
        when (kind) {
            "car" -> { selectTabFromView("Car Editor"); inspectCarGameFile(entry) }
            "track" -> { selectTabFromView("Track Inspector"); inspectTrackGameFile(entry) }
            "career" -> { selectTabFromView("Career"); inspectCareerGameFile(entry) }
            else -> {
                selectTabFromView("Index")
                gameFilesSearch.setText(entry.name)
            }
        }
    }

    private fun selectTabFromView(name: String) {
        selectTabAction?.invoke(name)
    }
    private fun chooseEditableDataFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivityForResult(intent, requestEditableDataInput)
    }
    /**
     * Opens an RR3 binary table as editable text. Plain .dat/.evt/.sounddef
     * files go straight to Monkey Tool's reversible listing. If that parser
     * specifically identifies the bytes as encrypted, try the RR3 NCT stream
     * and only accept the result when the native data parser recognises it.
     * An explicit .nct suffix always means decode first and re-encode on export.
     */
    private fun prepareBinaryDataEditorFile(
        sourceName: String,
        sourceBytes: ByteArray
    ): PreparedBinaryDataEditorFile {
        if (sourceBytes.isEmpty()) {
            throw IllegalArgumentException("The selected RR3 data file is empty.")
        }
        val hasNctSuffix = sourceName.endsWith(".nct", ignoreCase = true)
        val formatName = if (hasNctSuffix) sourceName.dropLast(4) else sourceName
        val decodedBytes = if (hasNctSuffix) {
            NativeBridge.nativeTransformRr3Data(sourceBytes)
                ?: throw IllegalStateException(NativeBridge.nativeGetRr3TransformError())
        } else {
            sourceBytes
        }
        val editable = NativeBridge.nativeOpenDataAsText(formatName, decodedBytes)
        if (editable != null) {
            return PreparedBinaryDataEditorFile(
                formatName = formatName,
                original = decodedBytes,
                editableText = editable,
                reencodeNct = hasNctSuffix
            )
        }
        val parseError = NativeBridge.nativeGetDataEditError()
        if (hasNctSuffix || !parseError.contains("encrypted", ignoreCase = true)) {
            throw IllegalStateException(parseError)
        }
        val nctDecoded = NativeBridge.nativeTransformRr3Data(sourceBytes)
            ?: throw IllegalStateException(
                "The file appears encrypted, but RR3 NCT decoding failed: " +
                    NativeBridge.nativeGetRr3TransformError()
            )
        val decodedEditable = NativeBridge.nativeOpenDataAsText(formatName, nctDecoded)
            ?: throw IllegalStateException(
                "RR3 NCT decoding did not produce a supported $formatName data table. " +
                    NativeBridge.nativeGetDataEditError()
            )
        return PreparedBinaryDataEditorFile(
            formatName = formatName,
            original = nctDecoded,
            editableText = decodedEditable,
            reencodeNct = true
        )
    }
    private fun openEditableDataFile(uri: Uri) {
        closeDataEditorAction?.invoke()
        dataEditorStatus.text = "Reading data file…"
        val loadingToken = beginLoadingProgress("Reading and preparing data file…")
        Rr3BackgroundExecutor.execute(showProgress = false) {
            val careerFile = newCacheFile("rr3-career-source")
            val careerTextFile = newCacheFile("rr3-career-edit", ".txt")
            val plainTextFile = newCacheFile("rr3-plain-text-source", ".txt")
            var careerFilesHandedToEditor = false
            var careerPager: CareerTextPager? = null
            var plainTextHandedToEditor = false
            var plainTextPager: DiskBackedTextDocument? = null
            try {
                val name = displayName(uri)
                recordRecentFile(name, uri.toString(), "data")
                val lowerName = name.lowercase(Locale.ROOT)
                // events.dat is binary RRCE data, not raw UTF-8. Decode/copy it to
                // disk, then export its editable fields to a compact .txt working
                // file. The native writer merges edits into the original structure,
                // preserving unknown fields and opaque binary data.
                if (lowerName == "events.dat" || lowerName == "events.dat.nct") {
                    val careerSourceFile = newCacheFile("rr3-career-selected-source")
                    val decodedSize = try {
                        copyUriToFile(uri, careerSourceFile)
                        decodeCareerFile(careerSourceFile, name, careerFile)
                        careerFile.length()
                    } finally {
                        careerSourceFile.delete()
                    }
                    val summary = JSONObject(
                        NativeBridge.nativeExportRr3CareerText(
                            careerFile.absolutePath, careerTextFile.absolutePath
                        )
                    )
                    if (!summary.optBoolean("ok")) {
                        throw IllegalStateException(
                            summary.optString("error", "Could not create the editable career text.")
                        )
                    }
                    val pager = CareerTextPager(careerTextFile)
                    careerPager = pager
                    val firstPage = pager.readNextPage()
                        ?: throw IllegalStateException("The editable career text file contains no records.")
                    careerFilesHandedToEditor = true
                    runOnUiThread {
                        dataEditorStatus.text =
                            "Loaded events.dat (" + decodedSize + " bytes) as a sectioned editor. " +
                            summary.optInt("series") + " series, " +
                            summary.optInt("tiers") + " tiers, " +
                            summary.optInt("events") + " events."
                        showCareerEditableEditor(name, careerFile, careerTextFile, pager, firstPage, summary)
                    }
                    return@execute
                }
                val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                if (extension == "txt") {
                    val input = contentResolver.openInputStream(uri)
                        ?: throw IllegalStateException("Could not open the selected text file.")
                    input.use { source ->
                        FileOutputStream(plainTextFile).use { destination ->
                            source.copyTo(destination, 256 * 1024)
                        }
                    }
                    val isGameText = lowerName == "gametext.txt" ||
                        (lowerName.startsWith("text_") && lowerName.endsWith(".txt"))
                    val needsGameTextEncoding = if (isGameText) {
                        prepareRr3TextFileForEditing(
                            plainTextFile,
                            isGameTextIndex = lowerName == "gametext.txt"
                        )
                    } else {
                        false
                    }
                    val pager = DiskBackedTextDocument(plainTextFile)
                    plainTextPager = pager
                    val firstPage = pager.readNextPage() ?: ""
                    plainTextHandedToEditor = true
                    runOnUiThread {
                        dataEditorStatus.text = "Opened $name as one continuous virtualised document. Find searches the entire file."
                        showPagedTextEditorInline(
                            name, plainTextFile, pager, firstPage,
                            encodeGameText = needsGameTextEncoding
                        )
                    }
                    return@execute
                }
                if (extension == "gui") {
                    throw IllegalArgumentException("Use the RR3 File Conversion card in Data Editor for this .gui file.")
                }
                val input = contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("Could not open the selected file.")
                val sourceBytes = input.use { it.readBytes() }
                val prepared = prepareBinaryDataEditorFile(name, sourceBytes)
                runOnUiThread {
                    dataEditorStatus.text = "Opened " + name + " (" +
                        prepared.original.size + " decoded bytes" +
                        (if (prepared.reencodeNct) ", RR3 NCT" else "") + ")."
                    showEditableDataEditor(
                        name,
                        prepared.original,
                        prepared.editableText,
                        dataFormatName = prepared.formatName,
                        reencodeNct = prepared.reencodeNct
                    )
                }
            } catch (e: Exception) {
                runOnUiThread { dataEditorStatus.text = e.message ?: "Could not open this data file." }
            } catch (e: OutOfMemoryError) {
                runOnUiThread {
                    dataEditorStatus.text =
                        "Android ran out of memory while preparing the editable file. The original remains unchanged."
                }
            } finally {
                if (!careerFilesHandedToEditor) {
                    careerPager?.close()
                    careerFile.delete()
                    careerTextFile.delete()
                }
                if (!plainTextHandedToEditor) {
                    plainTextPager?.close()
                    plainTextFile.delete()
                }
                endLoadingProgress(loadingToken)
            }
        }
    }
    private fun keepOuterPageFromStealingEditorTouch(editor: EditText) {
        editor.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> rootScrollView.requestDisallowInterceptTouchEvent(true)
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL -> rootScrollView.requestDisallowInterceptTouchEvent(false)
            }
            false
        }
    }
    /**
     * Let a vertical finger drag scroll the paging viewport instead of moving
     * the EditText caret. Screen coordinates stay stable while the ScrollView
     * itself moves; local event.y does not. A real text selection keeps native
     * long-press/selection dragging behaviour.
     */
    private fun attachVerticalSwipeScrolling(editor: EditText, viewport: ViewGroup) {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var lastRawY = 0f
        var scrolling = false
        editor.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    lastRawY = event.rawY
                    scrolling = false
                    viewport.requestDisallowInterceptTouchEvent(true)
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val totalX = event.rawX - downRawX
                    val totalY = event.rawY - downRawY
                    val hasActiveTextSelection =
                        editor.selectionStart >= 0 &&
                            editor.selectionEnd >= 0 &&
                            editor.selectionStart != editor.selectionEnd
                    if (!scrolling && !hasActiveTextSelection &&
                        kotlin.math.abs(totalY) > touchSlop &&
                        kotlin.math.abs(totalY) > kotlin.math.abs(totalX)
                    ) {
                        scrolling = true
                    }
                    if (scrolling) {
                        viewport.scrollBy(0, (lastRawY - event.rawY).toInt())
                        lastRawY = event.rawY
                        true
                    } else {
                        false
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val consumed = scrolling
                    scrolling = false
                    viewport.requestDisallowInterceptTouchEvent(false)
                    consumed
                }
                else -> scrolling
            }
        }
    }
    private data class PagedTextMatch(
        val editor: EditText,
        val start: Int,
        val end: Int
    )
    /**
     * Search every section currently materialised in the paged editor.
     * Typing is debounced by one second, and Previous/Next navigate matches
     * without rebuilding or altering the text.
     */
    private fun addPagedTextFindControls(
        parent: LinearLayout,
        pageEditors: MutableList<EditText>,
        viewport: ScrollView
    ): () -> Unit {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(2), 0, dp(8))
        }
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val queryInput = editBox("Find in loaded text…", "", numeric = false)
        controls.addView(queryInput, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ).apply { marginEnd = dp(6) })
        val matches = mutableListOf<PagedTextMatch>()
        val watchedEditors = HashSet<EditText>()
        var selectedMatch = -1
        var matchAnchor: PagedTextMatch? = null
        var searchPending = false
        var preserveAnchorOnNextSearch = false
        var jumpToFirstOnNextSearch = true
        val status = text(
            "Enter text to find. Search runs 1 second after you stop typing. Only loaded sections are searched.",
            11, UiPalette.textSecondary
        )
        val handler = Handler(Looper.getMainLooper())
        lateinit var searchRunnable: Runnable
        fun updateStatus() {
            status.text = when {
                queryInput.text.isNullOrBlank() -> "Enter text to find. Search runs 1 second after you stop typing."
                searchPending -> "Searching loaded sections…"
                matches.isEmpty() -> "No matches in the currently loaded sections."
                else -> "Match ${selectedMatch + 1} of ${matches.size} · loaded sections"
            }
        }
        fun goToMatch(index: Int) {
            if (matches.isEmpty()) return
            selectedMatch = ((index % matches.size) + matches.size) % matches.size
            val match = matches[selectedMatch]
            if (match.start < 0 || match.end > match.editor.text.length || match.start >= match.end) {
                matches.clear()
                selectedMatch = -1
                updateStatus()
                return
            }
            match.editor.requestFocus()
            match.editor.setSelection(match.start, match.end)
            match.editor.post {
                val layout = match.editor.layout
                if (layout != null && match.editor.isAttachedToWindow) {
                    val lineTop = layout.getLineTop(layout.getLineForOffset(match.start))
                    viewport.smoothScrollTo(0, (match.editor.top + lineTop - viewport.height / 3).coerceAtLeast(0))
                }
            }
            updateStatus()
        }
        fun rebuildMatches(preserveCurrent: Boolean, jumpToFirst: Boolean) {
            val previous = if (preserveCurrent) matchAnchor else null
            matchAnchor = null
            val query = queryInput.text.toString()
            matches.clear()
            selectedMatch = -1
            if (query.isNotEmpty()) {
                for (editor in pageEditors) {
                    val content = editor.text.toString()
                    var from = 0
                    while (from <= content.length - query.length) {
                        val found = content.indexOf(query, from, ignoreCase = true)
                        if (found < 0) break
                        matches.add(PagedTextMatch(editor, found, found + query.length))
                        from = found + maxOf(1, query.length)
                    }
                }
            }
            searchPending = false
            if (matches.isEmpty()) {
                updateStatus()
                return
            }
            val previousIndex = previous?.let { old ->
                matches.indexOfFirst { it.editor === old.editor && it.start == old.start && it.end == old.end }
            } ?: -1
            if (previousIndex >= 0) {
                selectedMatch = previousIndex
                updateStatus()
            } else {
                selectedMatch = 0
                if (jumpToFirst) goToMatch(0) else updateStatus()
            }
        }
        fun scheduleSearch(preserveCurrent: Boolean = false, jumpToFirst: Boolean = true) {
            if (preserveCurrent && selectedMatch in matches.indices) matchAnchor = matches[selectedMatch]
            else if (!preserveCurrent) matchAnchor = null
            preserveAnchorOnNextSearch = preserveCurrent
            jumpToFirstOnNextSearch = jumpToFirst
            matches.clear()
            selectedMatch = -1
            searchPending = queryInput.text.isNotBlank()
            handler.removeCallbacks(searchRunnable)
            updateStatus()
            if (queryInput.text.isBlank()) {
                searchPending = false
                matchAnchor = null
                updateStatus()
            } else handler.postDelayed(searchRunnable, 1000L)
        }
        searchRunnable = Runnable {
            val preserve = preserveAnchorOnNextSearch
            val jump = jumpToFirstOnNextSearch
            preserveAnchorOnNextSearch = false
            rebuildMatches(preserve, jump)
        }
        fun watchNewEditors() {
            for (editor in pageEditors) {
                if (!watchedEditors.add(editor)) continue
                editor.addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                        if (queryInput.text.isNotBlank()) scheduleSearch(preserveCurrent = false, jumpToFirst = false)
                    }
                    override fun afterTextChanged(s: Editable?) = Unit
                })
            }
        }
        queryInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                scheduleSearch(false)
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        val previousButton = actionButton("Prev") {
            if (!searchPending && matches.isNotEmpty()) goToMatch(selectedMatch - 1)
        }
        controls.addView(previousButton, LinearLayout.LayoutParams(
            dp(64), LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(5) })
        val nextButton = actionButton("Next") {
            if (!searchPending && matches.isNotEmpty()) goToMatch(selectedMatch + 1)
        }
        controls.addView(nextButton, LinearLayout.LayoutParams(dp(64), LinearLayout.LayoutParams.WRAP_CONTENT))
        panel.addView(controls, matchWrap())
        panel.addView(status, matchWrap(top = 5))
        parent.addView(panel, matchWrap(bottom = 5))
        watchNewEditors()
        return {
            watchNewEditors()
            if (queryInput.text.isNotBlank()) scheduleSearch(preserveCurrent = true)
        }
    }
    private fun openToolFullScreen(title: String, vararg views: View) {
        if (editorScreen.visibility == View.VISIBLE) {
            closeDataEditorAction?.invoke()
        }
        val detached = views.mapNotNull { view ->
            val parent = view.parent as? ViewGroup ?: return@mapNotNull null
            val index = parent.indexOfChild(view)
            val layoutParams = view.layoutParams
            parent.removeView(view)
            DetachedToolView(view, parent, index, layoutParams)
        }
        if (detached.isEmpty()) return

        fullScreenToolViews = detached
        editorScreenTitle.text = title
        dataEditorWorkspace.removeAllViews()
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = true
            isNestedScrollingEnabled = true
            setPadding(dp(16), dp(8), dp(16), dp(18))
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        detached.forEach { content.addView(it.view, matchWrap(bottom = 8)) }
        scroll.addView(content)
        dataEditorWorkspace.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        fullScreenToolContent = content
        rootScrollView.visibility = View.GONE
        editorScreen.visibility = View.VISIBLE
        closeDataEditorAction = { closeToolFullScreen() }
    }

    private fun closeToolFullScreen() {
        val detached = fullScreenToolViews
        detached.forEach { item -> fullScreenToolContent?.removeView(item.view) }
        dataEditorWorkspace.removeAllViews()
        detached.sortedBy { it.index }.forEach { item ->
            val insertionIndex = item.index.coerceIn(0, item.parent.childCount)
            item.parent.addView(item.view, insertionIndex, item.layoutParams)
        }
        fullScreenToolViews = emptyList()
        fullScreenToolContent = null
        editorScreen.visibility = View.GONE
        rootScrollView.visibility = View.VISIBLE
        closeDataEditorAction = null
    }

    private fun openDataEditorScreen(title: String) {
        editorScreenTitle.text = title
        dataEditorWorkspace.removeAllViews()
        rootScrollView.visibility = View.GONE
        editorScreen.visibility = View.VISIBLE
    }
    private fun closeDataEditorScreen() {
        if (!::editorScreen.isInitialized) return
        dataEditorWorkspace.removeAllViews()
        editorScreen.visibility = View.GONE
        rootScrollView.visibility = View.VISIBLE
        closeDataEditorAction = null
    }
    override fun onResume() {
        super.onResume()
        val backend = preferences.getString("game_data_backend", "root")
        if (backend == "shizuku" &&
            shizukuStorageService == null &&
            !shizukuBindPending &&
            !shizukuAutoReconnectAttempted &&
            Shizuku.pingBinder()
        ) {
            shizukuAutoReconnectAttempted = true
            ensureShizukuStorageService {
                setGameDataStatus(
                    "Shizuku reconnected. The saved depot index is ready; RR3 files can be opened again."
                )
            }
        } else if (backend == "shizuku" &&
            shizukuStorageService == null &&
            !Shizuku.pingBinder()
        ) {
            setGameDataStatus(
                "The saved index is available. Start Shizuku and return here to reconnect for file access."
            )
        }
    }
    override fun onPause() {
        super.onPause()
    }
    override fun onDestroy() {
        Rr3BackgroundExecutor.setProgressObserver(null)
        runCatching { Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener) }
        if (shizukuBound) runCatching {
            Shizuku.unbindUserService(shizukuServiceArgs, shizukuServiceConnection, true)
        }
        shizukuStorageService = null
        shizukuBound = false
        logRr3("app", "RR3 Tool session ended")
        runCatching { rr3LogExecutor.shutdown() }
        super.onDestroy()
    }
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (::editorScreen.isInitialized && editorScreen.visibility == View.VISIBLE) {
            closeDataEditorAction?.invoke() ?: closeDataEditorScreen()
        } else super.onBackPressed()
    }
    private fun showCareerEditableEditor(
        sourceName: String,
        sourcePlainFile: File,
        workingTextFile: File,
        pager: CareerTextPager,
        firstPage: CareerTextPage,
        summary: JSONObject,
        sourceEntry: GameDataFile? = null
    ) {
        val encryptedSource = sourceName.lowercase(Locale.ROOT).endsWith(".nct")
        val pageEditors = mutableListOf<EditText>()
        var refreshFindResults: (() -> Unit)? = null
        var isLoadingPage = false
        var reachedEnd = false
        var building = false
        var closed = false
        var activeCareerHit: CareerTextSearchHit? = null
        var findGeneration = 0
        val findHandler = Handler(Looper.getMainLooper())
        var pendingCareerFind: Runnable? = null
        var buildButton: TextView? = null
        var closeButton: TextView? = null
        val help = text(
            "Career data · " +
                summary.optInt("series") + " series · " +
                summary.optInt("tiers") + " tiers · " +
                summary.optInt("events") + " events. " +
                "Scroll through the file; more text is loaded before the bottom. Fixed IDs and indexes should be left unchanged.",
            12,
            UiPalette.textMuted
        )
        val pageContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiPalette.background)
        }
        val editorScroll = ScrollView(this).apply {
            isFillViewport = false
            isSmoothScrollingEnabled = true
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = false
            scrollBarStyle = View.SCROLLBARS_INSIDE_INSET
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                setScrollBarSize(dp(12))
            }
            addView(
                pageContainer,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }
        val loadStatus = text("Scroll to load more of the file…", 11, UiPalette.accent)
        val findInput = editBox("Find across all series, tiers and events…", "", numeric = false).apply {
            setSingleLine(true)
        }
        val findStatus = text("Find searches the complete career file, including unloaded sections.", 10, UiPalette.textSecondary)
        val findPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = rounded(UiPalette.surface, dp(11).toFloat())
        }
        val findControls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val previousFind = actionButton("Prev") { }
        val nextFind = actionButton("Next") { }
        findControls.addView(findInput, LinearLayout.LayoutParams(0, dp(44), 1f).apply {
            marginEnd = dp(5)
        })
        findControls.addView(previousFind, LinearLayout.LayoutParams(dp(68), dp(44)).apply {
            marginEnd = dp(5)
        })
        findControls.addView(nextFind, LinearLayout.LayoutParams(dp(68), dp(44)))
        findPanel.addView(findControls, matchWrap())
        findPanel.addView(findStatus, matchWrap(top = 5))
        fun addPage(page: CareerTextPage) {
            val rowEditor = EditText(this).apply {
                setText(page.text)
                setTextColor(UiPalette.text)
                setHintTextColor(UiPalette.textHint)
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                gravity = Gravity.TOP or Gravity.START
                inputType = InputType.TYPE_CLASS_TEXT or
                    InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                    InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                setHorizontallyScrolling(false)
                isVerticalScrollBarEnabled = false
                setPadding(dp(10), dp(2), dp(10), dp(2))
                background = rounded(UiPalette.background, 0f)
                val lineCount = maxOf(1, page.text.count { it == '\n' } + 1)
                minLines = minOf(lineCount, 4)
                maxLines = 100_000
            }
            attachVerticalSwipeScrolling(rowEditor, editorScroll)
            pageEditors.add(rowEditor)
            pageContainer.addView(rowEditor, matchWrap())
            refreshFindResults?.invoke()
        }
        fun closeEditor() {
            if (building) {
                loadStatus.text = "Wait for the rebuild to finish before closing the editor."
                return
            }
            if (closed) return
            closed = true
            pendingCareerFind?.let(findHandler::removeCallbacks)
            findGeneration++
            pager.close()
            sourcePlainFile.delete()
            workingTextFile.delete()
            closeDataEditorScreen()
        }
        val pendingPageLoadCallbacks = mutableListOf<() -> Unit>()
        fun loadNextSection(onLoaded: (() -> Unit)? = null) {
            if (isLoadingPage) {
                onLoaded?.let(pendingPageLoadCallbacks::add)
                return
            }
            if (reachedEnd || building || closed) {
                onLoaded?.invoke()
                return
            }
            isLoadingPage = true
            loadStatus.text = "Loading more career data…"
            Rr3BackgroundExecutor.execute {
                var nextPage: CareerTextPage? = null
                var failure: String? = null
                try {
                    nextPage = pager.readNextPage()
                } catch (e: Exception) {
                    failure = e.message ?: "Could not read the next part of the file."
                } catch (e: OutOfMemoryError) {
                    failure = "Android ran out of memory while loading the next career section."
                }
                runOnUiThread {
                    isLoadingPage = false
                    if (closed) return@runOnUiThread
                    if (failure != null) {
                        reachedEnd = true
                        loadStatus.text = failure
                    } else if (nextPage == null) {
                        reachedEnd = true
                        loadStatus.text = "End of file."
                    } else {
                        addPage(nextPage!!)
                        loadStatus.text = "Keep scrolling; more text is loaded automatically."
                    }
                    onLoaded?.invoke()
                    val queued = pendingPageLoadCallbacks.toList()
                    pendingPageLoadCallbacks.clear()
                    queued.forEach { it.invoke() }
                    editorScroll.post {
                        val child = editorScroll.getChildAt(0)
                        if (child != null &&
                            editorScroll.scrollY + editorScroll.height >= child.height - dp(600)
                        ) {
                            loadNextSection()
                        }
                    }
                }
            }
        }
        fun ensureCareerPageLoaded(pageIndex: Int, onReady: () -> Unit) {
            if (pageEditors.size > pageIndex) {
                onReady()
                return
            }
            if (closed) return
            if (reachedEnd) {
                findStatus.text = "The requested career section could not be loaded."
                return
            }
            loadNextSection { ensureCareerPageLoaded(pageIndex, onReady) }
        }
        fun performCareerFind(forward: Boolean, restart: Boolean) {
            if (closed || building) return
            if (isLoadingPage) {
                findStatus.text = "A career section is loading. Try again when it finishes."
                return
            }
            val query = findInput.text.toString()
            if (query.isEmpty()) {
                activeCareerHit = null
                findStatus.text = "Enter text to find throughout the career file."
                return
            }
            val generation = ++findGeneration
            val current = activeCareerHit
            val startPage = if (restart || current == null) {
                if (forward) 0 else Int.MAX_VALUE
            } else current.pageIndex
            val startOffset = if (restart || current == null) {
                if (forward) 0 else Int.MAX_VALUE
            } else {
                if (forward) current.end else current.start - 1
            }
            val overrides = pageEditors.map { it.text.toString() }
            findStatus.text = "Searching all series, tiers and events…"
            Rr3BackgroundExecutor.execute {
                val found = try {
                    pager.findMatch(query, startPage, startOffset, forward, overrides)
                } catch (error: Exception) {
                    null
                }
                runOnUiThread {
                    if (closed || generation != findGeneration) return@runOnUiThread
                    if (found == null) {
                        activeCareerHit = null
                        findStatus.text = "No match found throughout the career file."
                        return@runOnUiThread
                    }
                    ensureCareerPageLoaded(found.pageIndex) {
                        if (closed || generation != findGeneration) return@ensureCareerPageLoaded
                        val editor = pageEditors.getOrNull(found.pageIndex)
                        if (editor == null) {
                            findStatus.text = "Could not display the matching career section."
                            return@ensureCareerPageLoaded
                        }
                        val safeStart = found.start.coerceIn(0, editor.text.length)
                        val safeEnd = found.end.coerceIn(safeStart, editor.text.length)
                        if (safeStart >= safeEnd) {
                            findStatus.text = "The matching text changed while Find was navigating."
                            return@ensureCareerPageLoaded
                        }
                        activeCareerHit = found.copy(start = safeStart, end = safeEnd)
                        editor.requestFocus()
                        editor.setSelection(safeStart, safeEnd)
                        editor.post {
                            val layout = editor.layout ?: return@post
                            val lineTop = layout.getLineTop(layout.getLineForOffset(safeStart))
                            editorScroll.smoothScrollTo(
                                0,
                                (editor.top + lineTop - editorScroll.height / 3).coerceAtLeast(0)
                            )
                        }
                        findStatus.text = "Match at line ${found.lineNumber} · section ${found.pageIndex + 1}. Prev/Next wrap through the entire file."
                    }
                }
            }
        }
        previousFind.setOnClickListener {
            pendingCareerFind?.let(findHandler::removeCallbacks)
            performCareerFind(forward = false, restart = activeCareerHit == null)
        }
        nextFind.setOnClickListener {
            pendingCareerFind?.let(findHandler::removeCallbacks)
            performCareerFind(forward = true, restart = activeCareerHit == null)
        }
        findInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                pendingCareerFind?.let(findHandler::removeCallbacks)
                activeCareerHit = null
                findGeneration++
                if (s.isNullOrBlank()) {
                    findStatus.text = "Find searches the complete career file, including unloaded sections."
                } else {
                    findStatus.text = "Ready to search the complete career file…"
                    val task = Runnable { performCareerFind(forward = true, restart = true) }
                    pendingCareerFind = task
                    findHandler.postDelayed(task, 400L)
                }
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        fun buildOutput() {
            if (isLoadingPage || building || closed) {
                loadStatus.text = "Wait for the current loading operation to finish."
                return
            }
            building = true
            buildButton?.isEnabled = false
            closeButton?.isEnabled = false
            val editedPages = pageEditors.map { it.text.toString() }
            loadStatus.text = "Merging the edited text and rebuilding the career file…"
            dataEditorStatus.text = "Rebuilding " + sourceName + "…"
            Rr3BackgroundExecutor.execute {
                val mergedTextFile = newCacheFile("rr3-career-merged", ".txt")
                val rebuiltPlain = newCacheFile("rr3-career-built")
                var outputFile: File? = null
                try {
                    pager.writeMerged(editedPages, mergedTextFile)
                    val build = JSONObject(
                        NativeBridge.nativeBuildRr3CareerText(
                            sourcePlainFile.absolutePath,
                            mergedTextFile.absolutePath,
                            rebuiltPlain.absolutePath
                        )
                    )
                    mergedTextFile.delete()
                    if (!build.optBoolean("ok")) {
                        throw IllegalStateException(
                            build.optString("error", "Could not rebuild the career file.")
                        )
                    }
                    if (encryptedSource) {
                        outputFile = newCacheFile("rr3-career-encoded")
                        FileInputStream(rebuiltPlain).use { input ->
                            FileOutputStream(outputFile!!).use { output ->
                                transformNctStream(input, output)
                            }
                        }
                        rebuiltPlain.delete()
                    } else {
                        outputFile = rebuiltPlain
                    }
                    val readyFile = outputFile
                        ?: throw IllegalStateException("The rebuilt career file was not created.")
                    if (sourceEntry != null) {
                        writeIndexedDepotFileFromCache(
                            sourceEntry, readyFile, "Career Editor", listOf("career text sections")
                        )
                        readyFile.delete()
                        runOnUiThread {
                            building = false
                            closeEditor()
                            dataEditorStatus.text =
                                "Saved and verified ${sourceEntry.relativePath} · " +
                                    (if (encryptedSource) "RR3 NCT encryption retained." else "career data rebuilt.")
                            loadStatus.text = "Saved directly to the indexed RR3 depot."
                        }
                    } else {
                        pendingTransformedData = null
                        pendingTransformedFile?.delete()
                        pendingTransformedFile = readyFile
                        pendingTransformedSize = readyFile.length()
                        pendingTransformedName = sourceName
                        pendingOutputForDataEditor = true
                        pendingOutputForBrowser = false
                        pendingOutputForCarEditor = false
                        runOnUiThread {
                            building = false
                            closeEditor()
                            val outputKind = if (encryptedSource) "re-encoded .dat.nct" else "rebuilt .dat"
                            dataEditorStatus.text =
                                "Built " + outputKind + " (" + readyFile.length() + " bytes). Choose where to save it."
                            launchRr3OutputPicker()
                        }
                    }
                } catch (e: Exception) {
                    rebuiltPlain.delete()
                    mergedTextFile.delete()
                    outputFile?.delete()
                    runOnUiThread {
                        building = false
                        buildButton?.isEnabled = true
                        closeButton?.isEnabled = true
                        loadStatus.text = e.message ?: "Could not rebuild the career file."
                    }
                } catch (e: OutOfMemoryError) {
                    rebuiltPlain.delete()
                    mergedTextFile.delete()
                    outputFile?.delete()
                    runOnUiThread {
                        building = false
                        buildButton?.isEnabled = true
                        closeButton?.isEnabled = true
                        loadStatus.text =
                            "Android ran out of memory while rebuilding. The original file remains unchanged."
                    }
                }
            }
        }
        addPage(firstPage)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(help, matchWrap(bottom = 8))
            addView(findPanel, matchWrap(bottom = 6))
            addView(
                editorScroll,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                )
            )
            addView(loadStatus, matchWrap(top = 8, bottom = 8))
            val actions = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            buildButton = actionButton(if (sourceEntry != null) "Save changes to depot" else "Build and export") { buildOutput() }
            closeButton = actionButton("Close editor") { closeEditor() }
            actions.addView(
                buildButton,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(6)
                }
            )
            actions.addView(
                closeButton,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            addView(actions, matchWrap())
        }
        editorScroll.setOnScrollChangeListener { view: View, _, scrollY: Int, _, _ ->
            val child = (view as ScrollView).getChildAt(0)
            if (child != null && scrollY + view.height >= child.height - dp(600)) {
                loadNextSection()
            }
        }
        closeDataEditorAction = { closeEditor() }
        openDataEditorScreen(sourceName)
        dataEditorWorkspace.addView(content, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT
        ))
        editorScroll.post {
            val child = editorScroll.getChildAt(0)
            if (child != null && child.height <= editorScroll.height + dp(120)) {
                loadNextSection()
            }
        }
    }
    /**
     * Plain text and RR3 localisation files use the same section-at-a-time
     * editor interaction as events.dat.nct. The backing store remains
     * disk-based, so unopened sections are never materialised as EditTexts.
     */
    private fun showSectionedTextFileEditor(
        sourceName: String,
        sourceFile: File,
        pager: DiskBackedTextDocument,
        firstPage: String,
        encodeGameText: Boolean,
        sourceEntry: GameDataFile? = null
    ) {
        val pageEditors = mutableListOf<EditText>()
        var refreshFindResults: (() -> Unit)? = null
        var loading = false
        var reachedEnd = false
        var building = false
        var closed = false
        var buildAction: () -> Unit = {}
        val help = text(
            "Text file · ${pager.pageCount} section(s) indexed. Scroll to load more; edits are saved section by section.",
            12,
            UiPalette.textMuted
        )
        val pageContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiPalette.background)
        }
        val editorScroll = ScrollView(this).apply {
            isFillViewport = false
            isSmoothScrollingEnabled = true
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = false
            scrollBarStyle = View.SCROLLBARS_INSIDE_INSET
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                setScrollBarSize(dp(12))
            }
            addView(
                pageContainer,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }
        val loadStatus = text("Scroll to load more of the file…", 11, UiPalette.accent)
        fun disposeEditor() {
            if (closed) return
            closed = true
            pager.close()
            pager.deleteEditedPages()
            sourceFile.delete()
            closeDataEditorScreen()
        }
        fun closeEditor() {
            if (building) {
                loadStatus.text = "Wait for the rebuild to finish before closing the editor."
                return
            }
            disposeEditor()
        }
        fun addPage(pageText: String) {
            val pageIndex = pageEditors.size
            val lineCount = maxOf(
                1,
                pageText.count { it == '\n' } +
                    if (pageText.endsWith("\n")) 0 else 1
            )
            val editor = EditText(this).apply {
                setText(pageText)
                setTextColor(UiPalette.text)
                setHintTextColor(UiPalette.textHint)
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                gravity = Gravity.TOP or Gravity.START
                inputType = InputType.TYPE_CLASS_TEXT or
                    InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                    InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                setHorizontallyScrolling(false)
                isVerticalScrollBarEnabled = false
                setPadding(dp(10), dp(2), dp(10), dp(2))
                background = rounded(UiPalette.background, 0f)
                minLines = minOf(lineCount, 4)
                // Each section is bounded; avoid the unbounded 100,000-line
                // measurement request used by the old RecyclerView editor.
                maxLines = (lineCount + 64).coerceIn(24, 4096)
                hint = "Section ${pageIndex + 1}"
            }
            attachVerticalSwipeScrolling(editor, editorScroll)
            pageEditors.add(editor)
            pageContainer.addView(editor, matchWrap())
            refreshFindResults?.invoke()
        }
        var checkNearBottom: (() -> Unit)? = null
        fun loadNextSection() {
            if (loading || reachedEnd || building || closed) return
            loading = true
            loadStatus.text = "Loading the next section…"
            val loadingToken = beginLoadingProgress("Loading the next text section…")
            Rr3BackgroundExecutor.execute(showProgress = false) {
                var nextPage: String? = null
                var failure: String? = null
                try {
                    nextPage = pager.readNextPage()
                } catch (error: Exception) {
                    failure = error.message ?: "Could not read the next part of the text file."
                } catch (error: OutOfMemoryError) {
                    failure = "Android ran out of memory while loading this section."
                }
                runOnUiThread {
                    loading = false
                    if (closed) return@runOnUiThread
                    when {
                        failure != null -> {
                            reachedEnd = true
                            loadStatus.text = failure
                        }
                        nextPage == null -> {
                            reachedEnd = true
                            loadStatus.text = "End of file."
                        }
                        else -> {
                            addPage(nextPage!!)
                            loadStatus.text = "Keep scrolling; more sections load automatically."
                            editorScroll.post { checkNearBottom?.invoke() }
                        }
                    }
                }
                endLoadingProgress(loadingToken)
            }
        }
        checkNearBottom = {
            if (!closed && !loading && !reachedEnd && !building) {
                val child = editorScroll.getChildAt(0)
                if (child != null &&
                    editorScroll.scrollY + editorScroll.height >= child.height - dp(600)
                ) {
                    loadNextSection()
                }
            }
        }
        addPage(firstPage)
        editorScroll.setOnScrollChangeListener { view: View, _, scrollY: Int, _, _ ->
            val child = (view as ScrollView).getChildAt(0)
            if (child != null && scrollY + view.height >= child.height - dp(600)) {
                loadNextSection()
            }
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(help, matchWrap(bottom = 8))
            refreshFindResults = addPagedTextFindControls(this, pageEditors, editorScroll)
            addView(
                editorScroll,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                )
            )
            addView(loadStatus, matchWrap(top = 8, bottom = 8))
            val actions = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val buildButton = actionButton(if (sourceEntry != null) "Save changes to depot" else "Build and export") { buildAction() }
            val closeButton = actionButton("Close editor") { closeEditor() }
            actions.addView(buildButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            })
            actions.addView(closeButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(actions, matchWrap(top = 8))
        }
        fun buildOutput() {
            if (loading || building || closed) {
                loadStatus.text = "Wait for the current section to finish loading."
                return
            }
            building = true
            // Snapshot EditText contents on the UI thread; the worker only
            // writes immutable strings to the disk-backed page overlays.
            val editedPages = pageEditors.map { it.text.toString() }
            pageEditors.forEach { it.isEnabled = false }
            loadStatus.text = "Saving edited sections and rebuilding the text file…"
            dataEditorStatus.text = "Building $sourceName…"
            Rr3BackgroundExecutor.execute {
                val plainOutput = newCacheFile("rr3-text-edited", ".txt")
                var encodedOutput: File? = null
                var roundTripFile: File? = null
                try {
                    for (index in editedPages.indices) {
                        pager.saveEditedPage(index, editedPages[index])
                    }
                    pager.writeMerged(plainOutput, preserveLineCount = encodeGameText)
                    var readyFile = plainOutput
                    if (encodeGameText) {
                        encodedOutput = newCacheFile("rr3-text-encoded", ".txt")
                        val encodedSize = NativeBridge.nativeTransformRr3TextFile(
                            plainOutput.absolutePath, encodedOutput!!.absolutePath
                        )
                        if (encodedSize < 0L || encodedSize != plainOutput.length()) {
                            throw IllegalStateException("Could not encode the edited RR3 game text.")
                        }
                        roundTripFile = newCacheFile("rr3-text-roundtrip", ".txt")
                        val decodedSize = NativeBridge.nativeTransformRr3TextFile(
                            encodedOutput!!.absolutePath, roundTripFile!!.absolutePath
                        )
                        if (decodedSize != plainOutput.length() ||
                            !filesAreEqual(plainOutput, roundTripFile!!)
                        ) {
                            throw IllegalStateException(
                                "The rebuilt game text failed its decode check. The original has not been changed."
                            )
                        }
                        roundTripFile!!.delete()
                        roundTripFile = null
                        plainOutput.delete()
                        readyFile = encodedOutput!!
                    }
                    if (sourceEntry != null) {
                        writeIndexedDepotFileFromCache(
                            sourceEntry, readyFile, "Data Editor", listOf("edited text sections")
                        )
                        readyFile.delete()
                        runOnUiThread {
                            building = false
                            disposeEditor()
                            dataEditorStatus.text =
                                "Saved and verified ${sourceEntry.relativePath} · " +
                                    (if (encodeGameText) "RR3 game-text encoding retained." else "text output verified.")
                            loadStatus.text = "Saved directly to the indexed RR3 depot."
                        }
                    } else {
                        pendingTransformedData = null
                        pendingTransformedFile?.delete()
                        pendingTransformedFile = readyFile
                        pendingTransformedSize = readyFile.length()
                        pendingTransformedName = sourceName
                        pendingOutputForDataEditor = true
                        pendingOutputForBrowser = false
                        pendingOutputForCarEditor = false
                        runOnUiThread {
                            building = false
                            disposeEditor()
                            dataEditorStatus.text =
                                "Built " + readyFile.length() + " bytes" +
                                    (if (encodeGameText) " with RR3 game-text encoding." else ".") +
                                    " Choose where to save the edited text."
                            launchRr3OutputPicker()
                        }
                    }
                } catch (error: Exception) {
                    plainOutput.delete()
                    encodedOutput?.delete()
                    roundTripFile?.delete()
                    runOnUiThread {
                        building = false
                        pageEditors.forEach { it.isEnabled = true }
                        loadStatus.text = error.message ?: "Could not rebuild the text file."
                    }
                } catch (error: OutOfMemoryError) {
                    plainOutput.delete()
                    encodedOutput?.delete()
                    roundTripFile?.delete()
                    runOnUiThread {
                        building = false
                        pageEditors.forEach { it.isEnabled = true }
                        loadStatus.text = "Android ran out of memory. The original text file remains unchanged."
                    }
                }
            }
        }
        buildAction = { buildOutput() }
        closeDataEditorAction = { closeEditor() }
        openDataEditorScreen(sourceName)
        dataEditorWorkspace.addView(
            content,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
        )
        editorScroll.post { checkNearBottom?.invoke() }
    }
    private fun showPagedTextEditorInline(
        sourceName: String,
        sourceFile: File,
        pager: DiskBackedTextDocument,
        firstPage: String,
        encodeGameText: Boolean = false
    ) {
        var closed = false
        var building = false
        var searchGeneration = 0
        var activeHit: TextSearchHit? = null
        var pendingSearch: Runnable? = null
        val searchHandler = Handler(Looper.getMainLooper())
        val help = text(
            "Virtualised text editor · " + sourceName +
                ". 160-line pages are prepared ahead while scrolling; only a small page cache is kept in memory. Edited pages are stored separately, and Find searches the entire document.",
            12,
            UiPalette.textMuted
        )
        val layoutManager = LinearLayoutManager(this)
        val editorList = RecyclerView(this).apply {
            setBackgroundColor(UiPalette.background)
            this.layoutManager = layoutManager
            setHasFixedSize(false)
            setItemViewCacheSize(2)
            itemAnimator = null
            isNestedScrollingEnabled = false
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                setScrollBarSize(dp(12))
            }
        }
        class PageHolder(val editor: EditText) : RecyclerView.ViewHolder(editor) {
            var pageIndex: Int = RecyclerView.NO_POSITION
            var watcher: TextWatcher? = null
            var dirty: Boolean = false
        }
        fun saveHolder(holder: PageHolder) {
            if (!holder.dirty || holder.pageIndex == RecyclerView.NO_POSITION) return
            pager.saveEditedPage(holder.pageIndex, holder.editor.text.toString())
            holder.dirty = false
        }
        val adapter = object : RecyclerView.Adapter<PageHolder>() {
            override fun getItemCount(): Int = pager.pageCount
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageHolder {
                val editor = EditText(this@MainActivity).apply {
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                    setTextColor(UiPalette.text)
                    setHintTextColor(UiPalette.textHint)
                    textSize = 12f
                    typeface = Typeface.MONOSPACE
                    gravity = Gravity.TOP or Gravity.START
                    inputType = InputType.TYPE_CLASS_TEXT or
                        InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                        InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                    setHorizontallyScrolling(false)
                    isVerticalScrollBarEnabled = false
                    setPadding(dp(10), dp(5), dp(10), dp(5))
                    background = rounded(UiPalette.background, 0f)
                    minLines = 4
                    maxLines = 100_000
                }
                attachVerticalSwipeScrolling(editor, editorList)
                return PageHolder(editor)
            }
            override fun onBindViewHolder(holder: PageHolder, position: Int) {
                saveHolder(holder)
                holder.watcher?.let(holder.editor::removeTextChangedListener)
                holder.pageIndex = position
                holder.dirty = false
                holder.editor.setText(pager.readPage(position))
                holder.editor.hint = "Page " + (position + 1) + " of " + pager.pageCount
                val watcher = object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                        holder.dirty = true
                    }
                    override fun afterTextChanged(s: Editable?) = Unit
                }
                holder.watcher = watcher
                holder.editor.addTextChangedListener(watcher)
            }
            override fun onViewDetachedFromWindow(holder: PageHolder) {
                saveHolder(holder)
                super.onViewDetachedFromWindow(holder)
            }
            override fun onViewRecycled(holder: PageHolder) {
                saveHolder(holder)
                holder.watcher?.let(holder.editor::removeTextChangedListener)
                holder.watcher = null
                holder.pageIndex = RecyclerView.NO_POSITION
                super.onViewRecycled(holder)
            }
        }
        editorList.adapter = adapter
        editorList.setItemViewCacheSize(4)
        editorList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                val first = layoutManager.findFirstVisibleItemPosition()
                val last = layoutManager.findLastVisibleItemPosition()
                if (first != RecyclerView.NO_POSITION && last != RecyclerView.NO_POSITION) {
                    // Keep several pages ahead/behind ready before a fast fling
                    // reaches them; the pager caps the cache to eight small pages.
                    pager.prefetchPages(
                        (first - 2).coerceAtLeast(0),
                        (last + 5).coerceAtMost(pager.pageCount - 1)
                    )
                }
            }
        })
        fun flushAttachedEditors() {
            for (index in 0 until editorList.childCount) {
                val child = editorList.getChildAt(index)
                val holder = editorList.getChildViewHolder(child) as? PageHolder ?: continue
                saveHolder(holder)
            }
        }
        val queryInput = editBox("Find in the entire file…", "", numeric = false)
        val searchStatus = text(
            "Ready · " + pager.pageCount + " page(s) indexed. Search includes text not yet displayed.",
            11,
            UiPalette.textSecondary
        )
        fun performSearch(forward: Boolean, restart: Boolean) {
            if (closed || building) return
            val query = queryInput.text.toString()
            if (query.isEmpty()) {
                searchGeneration++
                activeHit = null
                searchStatus.text = "Enter text to find in the entire file."
                return
            }
            val generation = ++searchGeneration
            val current = activeHit
            val startPage = if (restart || current == null) {
                if (forward) 0 else pager.pageCount - 1
            } else {
                current.pageIndex
            }
            val startOffset = if (restart || current == null) {
                if (forward) 0 else Int.MAX_VALUE
            } else {
                if (forward) current.end else current.start - 1
            }
            try {
                flushAttachedEditors()
            } catch (error: Exception) {
                searchStatus.text = error.message ?: "Could not save the current edited page before searching."
                return
            }
            searchStatus.text = "Searching the entire file…"
            Rr3BackgroundExecutor.execute {
                val outcome = try {
                    pager.findMatch(query, startPage, startOffset, forward) to null
                } catch (error: Exception) {
                    null to (error.message ?: "Could not search this text file.")
                }
                runOnUiThread {
                    if (closed || generation != searchGeneration) return@runOnUiThread
                    val result = outcome.first
                    if (result == null) {
                        activeHit = null
                        searchStatus.text = outcome.second ?: "No match found in the entire file."
                        return@runOnUiThread
                    }
                    activeHit = result
                    searchStatus.text = "Found at line " + result.lineNumber +
                        " · page " + (result.pageIndex + 1) + " of " + pager.pageCount
                    layoutManager.scrollToPositionWithOffset(result.pageIndex, dp(18))
                    fun selectVisibleMatch(attempt: Int) {
                        editorList.post selectPost@{
                            if (closed || generation != searchGeneration) return@selectPost
                            val holder = editorList.findViewHolderForAdapterPosition(result.pageIndex) as? PageHolder
                            if (holder == null) {
                                if (attempt < 12) {
                                    editorList.postDelayed({ selectVisibleMatch(attempt + 1) }, 24L)
                                }
                                return@selectPost
                            }
                            holder.editor.requestFocus()
                            val safeStart = result.start.coerceIn(0, holder.editor.text.length)
                            val safeEnd = result.end.coerceIn(safeStart, holder.editor.text.length)
                            holder.editor.setSelection(safeStart, safeEnd)
                            holder.editor.post centerPost@{
                                val layout = holder.editor.layout ?: return@centerPost
                                val lineTop = layout.getLineTop(layout.getLineForOffset(safeStart))
                                editorList.smoothScrollBy(
                                    0,
                                    holder.editor.top + lineTop - editorList.height / 3
                                )
                            }
                        }
                    }
                    selectVisibleMatch(0)
                }
            }
        }
        fun scheduleSearch() {
            pendingSearch?.let(searchHandler::removeCallbacks)
            // Invalidate a search already running on the worker thread as soon
            // as the query changes, not when the next debounce fires.
            searchGeneration++
            activeHit = null
            val query = queryInput.text.toString()
            if (query.isBlank()) {
                searchGeneration++
                searchStatus.text = "Enter text to find in the entire file."
                return
            }
            searchStatus.text = "Ready to search the entire file…"
            val task = Runnable { performSearch(forward = true, restart = true) }
            pendingSearch = task
            searchHandler.postDelayed(task, 300L)
        }
        queryInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                scheduleSearch()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        val findButton = actionButton("Find") {
            pendingSearch?.let(searchHandler::removeCallbacks)
            performSearch(forward = true, restart = true)
        }
        val previousButton = actionButton("Prev") {
            pendingSearch?.let(searchHandler::removeCallbacks)
            performSearch(forward = false, restart = false)
        }
        val nextButton = actionButton("Next") {
            pendingSearch?.let(searchHandler::removeCallbacks)
            performSearch(forward = true, restart = false)
        }
        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(queryInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(5)
            })
            addView(findButton, LinearLayout.LayoutParams(dp(62), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(4)
            })
            addView(previousButton, LinearLayout.LayoutParams(dp(62), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(4)
            })
            addView(nextButton, LinearLayout.LayoutParams(dp(62), ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        fun closeEditor() {
            if (building) {
                searchStatus.text = "Wait for the output to finish building before closing the editor."
                return
            }
            if (closed) return
            closed = true
            searchGeneration++
            pendingSearch?.let(searchHandler::removeCallbacks)
            pager.close()
            pager.deleteEditedPages()
            sourceFile.delete()
            closeDataEditorScreen()
        }
        val closeButton = actionButton("Close editor") { closeEditor() }
        var buildButton: TextView? = null
        buildButton = actionButton("Build and export") {
            if (building || closed) return@actionButton
            try {
                flushAttachedEditors()
            } catch (error: Exception) {
                searchStatus.text = error.message ?: "Could not save the edited pages."
                return@actionButton
            }
            building = true
            buildButton?.isEnabled = false
            closeButton.isEnabled = false
            findButton.isEnabled = false
            previousButton.isEnabled = false
            nextButton.isEnabled = false
            queryInput.isEnabled = false
            searchStatus.text = "Merging edited pages into a new text file…"
            dataEditorStatus.text = "Building " + sourceName + "…"
            Rr3BackgroundExecutor.execute {
                val outputFile = newCacheFile("rr3-text-edited", ".txt")
                var encodedFile: File? = null
                var roundTripFile: File? = null
                try {
                    pager.writeMerged(outputFile, preserveLineCount = encodeGameText)
                    var readyFile = outputFile
                    if (encodeGameText) {
                        encodedFile = newCacheFile("rr3-text-encoded", ".txt")
                        val encodedSize = NativeBridge.nativeTransformRr3TextFile(
                            outputFile.absolutePath,
                            encodedFile!!.absolutePath
                        )
                        if (encodedSize < 0L || encodedSize != outputFile.length()) {
                            throw IllegalStateException("Could not encode the edited RR3 game text.")
                        }
                        // Verify the stream cipher by decoding the output back
                        // to a second disk file, then compare without heap copies.
                        roundTripFile = newCacheFile("rr3-text-roundtrip", ".txt")
                        val decodedSize = NativeBridge.nativeTransformRr3TextFile(
                            encodedFile!!.absolutePath,
                            roundTripFile!!.absolutePath
                        )
                        if (decodedSize != outputFile.length() ||
                            !filesAreEqual(outputFile, roundTripFile!!)
                        ) {
                            throw IllegalStateException(
                                "The rebuilt game text failed its decode check. The original file has not been changed."
                            )
                        }
                        roundTripFile!!.delete()
                        roundTripFile = null
                        outputFile.delete()
                        readyFile = encodedFile!!
                    }
                    pendingTransformedData = null
                    pendingTransformedFile?.delete()
                    pendingTransformedFile = readyFile
                    pendingTransformedSize = readyFile.length()
                    pendingTransformedName = sourceName
                    pendingOutputForDataEditor = true
                    pendingOutputForBrowser = false
                    pendingOutputForCarEditor = false
                    runOnUiThread {
                        building = false
                        closeEditor()
                        dataEditorStatus.text =
                            "Built " + readyFile.length() + " bytes" +
                                (if (encodeGameText) " with RR3 game-text encoding." else ".") +
                                " Choose where to save the edited text."
                        launchRr3OutputPicker()
                    }
                } catch (error: Exception) {
                    outputFile.delete()
                    encodedFile?.delete()
                    roundTripFile?.delete()
                    runOnUiThread {
                        building = false
                        buildButton?.isEnabled = true
                        closeButton.isEnabled = true
                        findButton.isEnabled = true
                        previousButton.isEnabled = true
                        nextButton.isEnabled = true
                        queryInput.isEnabled = true
                        searchStatus.text = error.message ?: "Could not build the text file."
                    }
                } catch (error: OutOfMemoryError) {
                    outputFile.delete()
                    encodedFile?.delete()
                    roundTripFile?.delete()
                    runOnUiThread {
                        building = false
                        buildButton?.isEnabled = true
                        closeButton.isEnabled = true
                        findButton.isEnabled = true
                        previousButton.isEnabled = true
                        nextButton.isEnabled = true
                        queryInput.isEnabled = true
                        searchStatus.text = "Android ran out of memory. The original text file remains unchanged."
                    }
                }
            }
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(help, matchWrap(bottom = 8))
            addView(searchRow, matchWrap(bottom = 3))
            addView(searchStatus, matchWrap(top = 3, bottom = 7))
            addView(
                editorList,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                )
            )
            val actions = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(buildButton!!, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(6)
                })
                addView(closeButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            addView(actions, matchWrap(top = 8))
        }
        closeDataEditorAction = { closeEditor() }
        openDataEditorScreen(sourceName)
        dataEditorWorkspace.addView(content, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.MATCH_PARENT
        ))
        if (pager.pageCount == 0) {
            searchStatus.text = "The text file is empty."
        } else {
            searchStatus.text = "Ready · " + pager.pageCount +
                " page(s) indexed. Search includes text not yet displayed."
        }
        editorList.scrollToPosition(0)
        editorList.post {
            pager.prefetchPages(1, minOf(5, pager.pageCount - 1))
        }
    }
    private fun showEditableDataEditor(
        name: String,
        original: ByteArray,
        editableText: String,
        dataFormatName: String = name,
        reencodeNct: Boolean = false,
        sourceEntry: GameDataFile? = null
    ) {
        val originalText = editableText
        val editor = EditText(this).apply {
            setText(editableText)
            setTextColor(UiPalette.text)
            setHintTextColor(UiPalette.textHint)
            textSize = 13f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setHorizontallyScrolling(false)
            isVerticalScrollBarEnabled = true
            isHorizontalScrollBarEnabled = false
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = rounded(UiPalette.surfaceRaised, dp(12).toFloat()).apply {
                setStroke(dp(1), UiPalette.outline)
            }
            minLines = 18
            maxLines = 100_000
        }
        val fileMeta = text(
            "DECODED DATA  ·  " + original.size + " source bytes",
            9,
            UiPalette.accent,
            bold = true
        ).apply { letterSpacing = 0.12f }
        val fileTitle = text(name, 16, UiPalette.text, bold = true)
        val changeMeta = text("", 11, UiPalette.textSecondary)
        fun updateEditorMeta() {
            val value = editor.text
            val lineCount = if (value.isEmpty()) 1 else value.count { it == '\n' } + 1
            val changed = value.toString() != originalText
            changeMeta.text = (if (changed) "UNSAVED CHANGES" else "NO UNSAVED CHANGES") +
                "   ·   " + lineCount + " lines   ·   " + value.length + " characters"
            changeMeta.setTextColor(if (changed) UiPalette.accent else UiPalette.textSecondary)
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(15), dp(13), dp(15), dp(13))
            background = rounded(UiPalette.surface, dp(13).toFloat()).apply {
                setStroke(dp(1), UiPalette.outline)
            }
            addView(fileMeta, matchWrap())
            addView(fileTitle, matchWrap(top = 5))
            addView(changeMeta, matchWrap(top = 6))
        }
        val searchInput = editBox("Find text in this file…", "", numeric = false)
        searchInput.setSingleLine(true)
        val searchStatus = text("Search is local to the opened file.", 10, UiPalette.textSecondary)
        var lastSearchIndex = -1
        fun searchInEditor(forward: Boolean) {
            val query = searchInput.text.toString()
            if (query.isEmpty()) {
                searchStatus.text = "Enter text to find."
                return
            }
            val content = editor.text.toString()
            val cursor = editor.selectionStart.coerceAtLeast(0)
            val found = if (forward) {
                val from = if (lastSearchIndex >= 0 && cursor == lastSearchIndex) cursor + query.length else cursor
                content.indexOf(query, from.coerceAtMost(content.length)).takeIf { it >= 0 }
                    ?: content.indexOf(query)
            } else {
                val from = if (lastSearchIndex >= 0 && cursor == lastSearchIndex) cursor - 1 else cursor
                content.lastIndexOf(query, (from - 1).coerceAtLeast(0)).takeIf { it >= 0 }
                    ?: content.lastIndexOf(query)
            }
            if (found == null || found < 0) {
                lastSearchIndex = -1
                searchStatus.text = "No match found."
                return
            }
            lastSearchIndex = found
            editor.requestFocus()
            editor.setSelection(found, found + query.length)
            searchStatus.text = "Match at character " + (found + 1) + "."
        }
        val previousMatch = actionButton("Previous") { searchInEditor(false) }
        val nextMatch = actionButton("Next") { searchInEditor(true) }
        val searchActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(searchInput, LinearLayout.LayoutParams(0, dp(46), 1f).apply {
                marginEnd = dp(6)
            })
            addView(previousMatch, LinearLayout.LayoutParams(dp(92), dp(46)).apply {
                marginEnd = dp(6)
            })
            addView(nextMatch, LinearLayout.LayoutParams(dp(76), dp(46)))
        }
        val searchPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(8))
            background = rounded(UiPalette.surface, dp(12).toFloat()).apply {
                setStroke(dp(1), UiPalette.outline)
            }
            addView(searchActions, matchWrap())
            addView(searchStatus, matchWrap(top = 5))
        }
        val status = text(
            "The original remains unchanged. Build and export creates a separate output file.",
            11,
            UiPalette.textMuted
        )
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val buildButton = actionButton(if (sourceEntry != null) "Save changes to depot" else "Build and export") { }
        val closeButton = actionButton("Close editor") {
            closeDataEditorAction?.invoke()
        }
        actions.addView(
            buildButton,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        )
        actions.addView(
            closeButton,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(header, matchWrap(bottom = 8))
            addView(searchPanel, matchWrap(bottom = 8))
            addView(editor, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ))
            addView(status, matchWrap(top = 8, bottom = 8))
            addView(actions, matchWrap())
        }
        editor.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                updateEditorMeta()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        updateEditorMeta()
        closeDataEditorAction = { closeDataEditorScreen() }
        buildButton.setOnClickListener {
            buildButton.isEnabled = false
            closeButton.isEnabled = false
            previousMatch.isEnabled = false
            nextMatch.isEnabled = false
            val editedText = editor.text.toString()
            status.text = "Rebuilding the RR3 data file…"
            dataEditorStatus.text = "Rebuilding " + name + "…"
            Rr3BackgroundExecutor.execute {
                try {
                    val rebuiltPlain = NativeBridge.nativeBuildEditedData(
                        dataFormatName, editedText, original
                    ) ?: throw IllegalStateException(NativeBridge.nativeGetDataEditError())
                    val output = if (reencodeNct) {
                        val encoded = NativeBridge.nativeTransformRr3Data(rebuiltPlain)
                            ?: throw IllegalStateException(NativeBridge.nativeGetRr3TransformError())
                        val roundTrip = NativeBridge.nativeTransformRr3Data(encoded)
                            ?: throw IllegalStateException(
                                "The rebuilt RR3 NCT file could not be decoded for verification: " +
                                    NativeBridge.nativeGetRr3TransformError()
                            )
                        if (!roundTrip.contentEquals(rebuiltPlain)) {
                            throw IllegalStateException(
                                "The rebuilt RR3 NCT file failed its decode check. The original is unchanged."
                            )
                        }
                        encoded
                    } else {
                        rebuiltPlain
                    }
                    runCatching {
                        Rr3WorkshopStore.recordRevision(
                            this@MainActivity, "Data Editor", name,
                            original, output, listOf("editable text data")
                        )
                    }
                    if (sourceEntry != null) {
                        writeIndexedDepotFilesAtomically(
                            listOf(sourceEntry to output),
                            "Data Editor",
                            listOf("edited structured data"),
                            mapOf(
                                sourceEntry.relativePath.replace('\\', '/').trimStart('/').lowercase(Locale.ROOT) to
                                    Rr3EditorLogic.sha256(original)
                            )
                        )
                        runOnUiThread {
                            closeDataEditorAction?.invoke()
                            dataEditorStatus.text =
                                "Saved and verified ${sourceEntry.relativePath} · ${output.size} bytes written to the RR3 depot."
                        }
                    } else {
                        pendingTransformedFile?.delete()
                        pendingTransformedFile = null
                        pendingTransformedData = output
                        pendingTransformedName = name
                        pendingOutputForDataEditor = true
                        pendingOutputForBrowser = false
                        pendingOutputForCarEditor = false
                        runOnUiThread {
                            closeDataEditorAction?.invoke()
                            dataEditorStatus.text =
                                "Built " + output.size + " bytes" +
                                    (if (reencodeNct) " with RR3 NCT encoding." else ".") +
                                    " Choose a new output file."
                            launchRr3OutputPicker()
                        }
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        buildButton.isEnabled = true
                        closeButton.isEnabled = true
                        previousMatch.isEnabled = true
                        nextMatch.isEnabled = true
                        status.text = e.message ?: "Could not rebuild the data file."
                    }
                }
            }
        }
        openDataEditorScreen(name)
        dataEditorWorkspace.addView(content, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.MATCH_PARENT
        ))
    }
    private fun chooseRr3DataFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivityForResult(intent, requestRr3TransformInput)
    }
    private fun displayName(uri: Uri): String {
        val cursor = contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null
        ) ?: return uri.lastPathSegment ?: "rr3-data.bin"
        cursor.use {
            val index = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index >= 0 && it.moveToFirst()) return it.getString(index)
        }
        return uri.lastPathSegment ?: "rr3-data.bin"
    }
    private fun rr3CareerHeaderVersion(file: File): Long? {
        if (!file.isFile || file.length() < 8L) return null
        val header = ByteArray(8)
        FileInputStream(file).use { input ->
            var offset = 0
            while (offset < header.size) {
                val count = input.read(header, offset, header.size - offset)
                if (count < 0) break
                offset += count
            }
        }
        if (String(header.copyOfRange(0, 4), Charsets.US_ASCII) != "RRCE") return null
        return (header[4].toLong() and 0xffL) or
            ((header[5].toLong() and 0xffL) shl 8) or
            ((header[6].toLong() and 0xffL) shl 16) or
            ((header[7].toLong() and 0xffL) shl 24)
    }

    private fun decodeCareerFile(sourceFile: File, sourceName: String, outputFile: File): String {
        val isNctNamed = sourceName.equals("events.dat.nct", ignoreCase = true)
        if (isNctNamed) {
            val decodedSize = FileInputStream(sourceFile).use { input ->
                FileOutputStream(outputFile).use { output -> transformNctStream(input, output) }
            }
            if (decodedSize != sourceFile.length()) {
                throw IllegalStateException(
                    "The NCT stream produced $decodedSize bytes from a ${sourceFile.length()}-byte events.dat.nct source."
                )
            }
        } else {
            sourceFile.copyTo(outputFile, overwrite = true)
        }

        var version = rr3CareerHeaderVersion(outputFile)
        var usedFallback = false
        if (version == null && !isNctNamed) {
            val fallback = newCacheFile("rr3-events-nct-fallback", ".dat")
            try {
                val decodedSize = FileInputStream(sourceFile).use { input ->
                    FileOutputStream(fallback).use { output -> transformNctStream(input, output) }
                }
                val fallbackVersion = rr3CareerHeaderVersion(fallback)
                if (decodedSize == sourceFile.length() && fallbackVersion != null) {
                    if (outputFile.exists() && !outputFile.delete()) {
                        throw IllegalStateException("Could not replace the temporary events.dat copy.")
                    }
                    if (!fallback.renameTo(outputFile)) {
                        FileInputStream(fallback).use { input ->
                            FileOutputStream(outputFile).use { output -> input.copyTo(output, 256 * 1024) }
                        }
                    }
                    version = fallbackVersion
                    usedFallback = true
                }
            } finally {
                fallback.delete()
            }
        }

        if (version == null) {
            outputFile.delete()
            throw IllegalStateException(
                "This file did not decode to the RR3 career signature (RRCE). " +
                    "The source was not changed. A plain events.dat must already start with RRCE; " +
                    "events.dat.nct is decoded with the NCT stream before that check."
            )
        }
        if (version != 0x82L) {
            outputFile.delete()
            throw IllegalStateException(
                "RR3 career data was detected, but its version is 0x" +
                    version.toString(16).uppercase(Locale.ROOT) +
                    ". This editor supports version 0x82 (RR3 14.x). The source file was not changed."
            )
        }
        val versionLabel = "RRCE version 0x" + version.toString(16).uppercase(Locale.ROOT)
        return when {
            isNctNamed -> "Decoded events.dat.nct · $versionLabel · ${outputFile.length()} bytes."
            usedFallback -> "Decoded encrypted events.dat · $versionLabel · ${outputFile.length()} bytes."
            else -> "events.dat was already plaintext · $versionLabel · ${outputFile.length()} bytes. No cipher transform was applied."
        }
    }

    private fun transformRr3File(uri: Uri) {
        dataStatus.text = "Reading RR3 data file…"
        Rr3BackgroundExecutor.execute {
            try {
                val name = displayName(uri)
                val lower = name.lowercase(Locale.ROOT)
                if (lower == "events.dat" || lower == "events.dat.nct") {
                    val sourceFile = newCacheFile("rr3-events-source")
                    val outputFile = newCacheFile("rr3-events-plain", ".dat")
                    try {
                        copyUriToFile(uri, sourceFile)
                        val detail = decodeCareerFile(sourceFile, name, outputFile)
                        pendingTransformedData = null
                        pendingTransformedFile?.delete()
                        pendingTransformedFile = outputFile
                        pendingTransformedSize = outputFile.length()
                        pendingOutputForDataEditor = false
                        pendingOutputForBrowser = false
                        pendingOutputForCarEditor = false
                        pendingTransformedName = "events.dat"
                        runOnUiThread {
                            dataStatus.text = detail + " Choose where to save the decoded file."
                            launchRr3OutputPicker()
                        }
                    } catch (error: Exception) {
                        outputFile.delete()
                        throw error
                    } finally {
                        sourceFile.delete()
                    }
                    return@execute
                }
                val extension = name.substringAfterLast('.', "").lowercase()
                val isGameText = extension == "txt" &&
                    (lower == "gametext.txt" ||
                        (lower.startsWith("text_") && lower.length > 9))
                if (extension !in setOf("nct", "bin", "gui", "xml") && !isGameText && lower != "events.dat") {
                    throw IllegalArgumentException("Choose .nct/.bin/.gui/.xml or RR3 gametext/text_<language>.txt.")
                }
                if (isGameText) {
                    // All RR3 language files now use the same disk-backed,
                    // paged editor as files opened from the Index browser.
                    // Do not materialise the full gametext file in a ByteArray.
                    runOnUiThread { openEditableDataFile(uri) }
                    return@execute
                }
                if (extension == "nct") {
                    val outputFile = newCacheFile("rr3-decoded")
                    try {
                        val size = transformUriToCache(uri, outputFile)
                        pendingTransformedData = null
                        pendingTransformedFile?.delete()
                        pendingTransformedFile = outputFile
                        pendingTransformedSize = size
                        pendingOutputForDataEditor = false
                        pendingOutputForBrowser = false
                        pendingOutputForCarEditor = false
                        pendingTransformedName = name.substringBeforeLast('.', name)
                        runOnUiThread {
                            dataStatus.text = "Decoded $size bytes using streaming NCT. Choose where to save the output."
                            launchRr3OutputPicker()
                        }
                    } catch (e: Exception) {
                        outputFile.delete()
                        throw e
                    }
                    return@execute
                }
                val input = contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("Could not open the selected file.")
                val bytes = input.use { it.readBytes() }
                val alreadyPlainGui = extension == "gui" &&
                    bytes.size >= 5 &&
                    bytes.copyOfRange(0, 5).toString(Charsets.US_ASCII) == "<?xml"
                val transformed = if (alreadyPlainGui) {
                    bytes
                } else {
                    NativeBridge.nativeTransformRr3Data(bytes)
                        ?: throw IllegalStateException(NativeBridge.nativeGetRr3TransformError())
                }
                val baseName = name.substringBeforeLast('.', name)
                pendingTransformedFile?.delete()
                pendingTransformedFile = null
                pendingTransformedData = transformed
                pendingOutputForDataEditor = false
                pendingOutputForBrowser = false
                pendingOutputForCarEditor = false
                pendingTransformedName = when (extension) {
                    "nct" -> baseName
                    "bin" -> baseName + ".nct"
                    "gui" -> baseName + ".xml"
                    "xml" -> baseName + ".gui"
                    else -> "rr3-data.bin"
                }
                runOnUiThread {
                    dataStatus.text = "Transformed " + transformed.size + " bytes. Choose where to save the output."
                    launchRr3OutputPicker()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    dataStatus.text = e.message ?: "RR3 data transform failed."
                }
            } catch (e: OutOfMemoryError) {
                runOnUiThread { dataStatus.text = "Android ran out of memory while transforming this file. Close other apps and retry." }
            }
        }
    }
    private fun showRr3TextMode(name: String, source: ByteArray) {
        AlertDialog.Builder(this)
            .setTitle(name)
            .setItems(arrayOf("Decode game text", "Encode text for RR3")) { _, which ->
                transformRr3TextFile(name, source, encode = which == 1)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
    private fun transformRr3TextFile(name: String, source: ByteArray, encode: Boolean) {
        dataStatus.text = if (encode) "Encoding RR3 game text…" else "Decoding RR3 game text…"
        Rr3BackgroundExecutor.execute {
            try {
                val alreadyPlain = NativeBridge.nativeRr3TextIsPlain(source)
                val output = if (!encode && alreadyPlain) {
                    source
                } else {
                    NativeBridge.nativeTransformRr3Text(source)
                        ?: throw IllegalStateException("The RR3 text transform failed.")
                }
                pendingTransformedFile?.delete()
                pendingTransformedFile = null
                pendingTransformedData = output
                pendingOutputForDataEditor = false
                pendingOutputForBrowser = false
                pendingOutputForCarEditor = false
                pendingTransformedName = name
                runOnUiThread {
                    dataStatus.text = (if (encode) "Encoded " else "Decoded ") +
                        output.size + " bytes. Choose where to save the output."
                    launchRr3OutputPicker()
                }
            } catch (e: Exception) {
                runOnUiThread { dataStatus.text = e.message ?: "RR3 text transform failed." }
            }
        }
    }
    private fun launchRr3OutputPicker() {
        val outputIntent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            putExtra(Intent.EXTRA_TITLE, pendingTransformedName)
        }
        try {
            startActivityForResult(outputIntent, requestRr3TransformOutput)
        } catch (error: Exception) {
            setPendingOutputStatus(
                "Android could not open a document save screen: " +
                    (error.message ?: error.javaClass.simpleName) +
                    ". The rebuilt file is still held in the app; enable a Files/Documents provider and retry."
            )
        }
    }
    private fun writeTransformedRr3File(uri: Uri) {
        val bytes = pendingTransformedData
        val file = pendingTransformedFile
        if (bytes == null && file == null) {
            setPendingOutputStatus("There is no transformed data waiting to be saved.")
            return
        }
        val size = file?.length() ?: (bytes?.size?.toLong() ?: 0L)
        setPendingOutputStatus("Writing output file and preparing read-back verification…")
        Rr3BackgroundExecutor.execute {
            val expectedFile = file ?: newCacheFile("rr3-export-expected")
            val verificationFile = newCacheFile("rr3-export-readback")
            var wroteOutput = false
            try {
                if (file == null) {
                    FileOutputStream(expectedFile).use { output -> output.write(bytes!!) }
                }
                if (!expectedFile.isFile || expectedFile.length() != size) {
                    throw IllegalStateException("The staged output changed before it could be exported.")
                }
                val output = contentResolver.openOutputStream(uri, "wt")
                    ?: throw IllegalStateException("Could not open the output file.")
                output.use { destination ->
                    FileInputStream(expectedFile).use { source -> source.copyTo(destination, 512 * 1024) }
                }
                wroteOutput = true
                copyUriToFile(uri, verificationFile)
                if (!saveFilesMatch(expectedFile, verificationFile)) {
                    throw IllegalStateException("The saved file did not match the staged output when read back.")
                }
                val digest = sha256File(verificationFile)
                pendingTransformedData = null
                pendingTransformedFile = null
                pendingTransformedSize = 0L
                file?.delete()
                runOnUiThread {
                    setPendingOutputStatus("Saved and verified " + size + " bytes · SHA-256 " + digest)
                    pendingOutputForDataEditor = false
                    pendingOutputForBrowser = false
                    pendingOutputForCarEditor = false
                }
            } catch (error: Exception) {
                val detail = if (wroteOutput) {
                    "The output was written, but read-back verification failed: " +
                        (error.message ?: "content mismatch") +
                        ". The staged copy is retained so you can retry or choose another destination."
                } else {
                    error.message ?: "Could not save output data. The staged copy is retained."
                }
                runOnUiThread { setPendingOutputStatus(detail) }
            } catch (error: OutOfMemoryError) {
                val detail = if (wroteOutput) {
                    "The output was written, but Android ran out of memory during read-back verification. " +
                        "The staged copy is retained."
                } else {
                    "Android ran out of memory while saving. The staged copy is retained."
                }
                runOnUiThread { setPendingOutputStatus(detail) }
            } finally {
                verificationFile.delete()
                if (file == null) expectedFile.delete()
            }
        }
    }
    private fun setPendingOutputStatus(message: String) {
        if (pendingOutputForCarEditor && ::carEditorStatus.isInitialized) {
            carEditorStatus.text = message
        } else if (pendingOutputForBrowser && ::gameFilesStatus.isInitialized) {
            gameFilesStatus.text = message
        } else if (pendingOutputForDataEditor && ::dataEditorStatus.isInitialized) {
            dataEditorStatus.text = message
        } else if (::dataStatus.isInitialized) {
            dataStatus.text = message
        }
    }
    private fun addSection(parent: LinearLayout, title: String) {
        parent.addView(
            text(title, 10, UiPalette.accent, bold = true).apply {
                sofachromeRegular?.let { typeface = it }
                letterSpacing = 0.13f
            },
            matchWrap(top = 20, bottom = 9)
        )
    }
    private fun card(parent: LinearLayout): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = rounded(UiPalette.surface, dp(16).toFloat()).apply {
                setStroke(dp(1), UiPalette.outline)
            }
        }
        parent.addView(box, matchWrap(bottom = 10))
        return box
    }
    private fun manualImportAction(label: String, action: () -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        val importButton = ImageButton(this).apply {
            setImageResource(R.drawable.ic_upload)
            setColorFilter(UiPalette.primary)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            contentDescription = label
            tooltipText = label
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = interactiveBackground(UiPalette.surfaceRaised, dp(10).toFloat())
            isClickable = true
            isFocusable = true
            setOnClickListener {
                if (preferences.getBoolean("haptics_enabled", true)) {
                    performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                }
                action()
            }
        }
        row.addView(importButton, LinearLayout.LayoutParams(dp(42), dp(42)))
        return row
    }

    private fun actionButton(label: String, action: () -> Unit): TextView {
        return text(label, 14, UiPalette.text, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(13), dp(16), dp(13))
            background = interactiveBackground(UiPalette.primary, dp(12).toFloat())
            elevation = dp(1).toFloat()
            isClickable = true
            isFocusable = true
            setOnClickListener {
                if (preferences.getBoolean("haptics_enabled", true)) {
                    performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                }
                action()
            }
        }
    }

    private fun compactActionButton(label: String, action: () -> Unit): TextView {
        return text(label, 11, UiPalette.text, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(7), dp(10), dp(7))
            minHeight = dp(30)
            background = interactiveBackground(UiPalette.burgundy, dp(10).toFloat())
            isClickable = true
            isFocusable = true
            setOnClickListener {
                if (preferences.getBoolean("haptics_enabled", true)) {
                    performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                }
                action()
            }
        }
    }
    private fun sectionToggleRow(
        title: String,
        detail: String,
        expanded: Boolean,
        action: () -> Unit
    ): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(3), dp(5), dp(3), dp(5))
            minimumHeight = dp(32)
            background = interactiveBackground(Color.TRANSPARENT, dp(5).toFloat())
            isClickable = true
            isFocusable = true
            addView(
                text(title.uppercase(Locale.ROOT), 11, UiPalette.textMuted, bold = true),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            if (detail.isNotBlank()) {
                addView(
                    text(detail, 10, UiPalette.textSubtle),
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                )
            }
            addView(
                text(if (expanded) "⌄" else "›", 17, UiPalette.textSecondary, bold = true).apply {
                    setPadding(dp(9), 0, dp(2), 0)
                },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            )
            setOnClickListener {
                if (preferences.getBoolean("haptics_enabled", true)) {
                    performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                }
                action()
            }
        }
    }

    private fun text(
        value: String,
        size: Int,
        color: Int,
        bold: Boolean = false
    ): TextView {
        return TextView(this).apply {
            text = value
            textSize = size.toFloat()
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }
    }
    private fun editBox(hintText: String, value: String, numeric: Boolean = true): EditText {
        return EditText(this).apply {
            setSingleLine(true)
            textSize = 15f
            setTextColor(UiPalette.text)
            setHintTextColor(UiPalette.textHint)
            hint = hintText
            inputType = if (numeric) {
                InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED or
                    InputType.TYPE_NUMBER_FLAG_DECIMAL
            } else {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            }
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = rounded(UiPalette.surfaceRaised, dp(10).toFloat()).apply {
                setStroke(dp(1), UiPalette.outline)
            }
            setText(value)
        }
    }
    private fun interactiveBackground(color: Int, radius: Float): android.graphics.drawable.Drawable {
        return android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(UiPalette.ripple),
            rounded(color, radius),
            rounded(UiPalette.rippleMask, radius)
        )
    }
    private fun rounded(color: Int, radius: Float): GradientDrawable {
        return GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius
        }
    }
    private fun matchWrap(top: Int = 0, bottom: Int = 0): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            if (top != 0 || bottom != 0) {
                topMargin = dp(top)
                bottomMargin = dp(bottom)
            }
        }
    }
    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
    private fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"
    private fun runRootCommand(command: String): String {
        val process = ProcessBuilder("su", "-c", command)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        val exitCode = process.waitFor()
        if (exitCode != 0) {
            throw IllegalStateException(
                output.trim().ifBlank { "Root command failed (exit $exitCode)." }
            )
        }
        return output.trim()
    }
    private fun rootFileExists(path: String): Boolean {
        val result = runRootCommand("if [ -f ${shellQuote(path)} ]; then printf yes; fi")
        return result == "yes"
    }
    private fun locateRootSaveFolder() {
        rootSaveValue.text = "Requesting root and locating RR3 save…"
        Rr3BackgroundExecutor.execute {
            try {
                val uid = runRootCommand("id -u").substringAfterLast('\n').trim()
                if (uid != "0") throw IllegalStateException("Superuser access was not granted.")
                val candidates = listOf(
                    "/data/user/0/com.ea.games.r3_row/files/doc",
                    "/data/data/com.ea.games.r3_row/files/doc"
                )
                val found = candidates.firstOrNull { candidate ->
                    rootFileExists("$candidate/character.2.dat")
                } ?: throw IllegalStateException(
                    "Root access works, but character.2.dat was not found in the standard RR3 doc folder. Select the folder manually or check the installed game package."
                )
                preferences.edit()
                    .putString("save_root_dir", found)
                    .remove("save_tree")
                    .apply()
                runOnUiThread {
                    rootSaveValue.text = "Root folder: $found"
                    saveFolderValue.text = "Using private RR3 folder"
                    saveStatus.text = "Root access granted. Tap Load RR3 save."
                }
            } catch (e: Exception) {
                runOnUiThread {
                    rootSaveValue.text = e.message ?: "Could not access the RR3 save folder."
                }
            }
        }
    }
    private fun restoreRootSaveSelection() {
        val root = preferences.getString("save_root_dir", null)
        rootSaveValue.text = if (root.isNullOrBlank()) {
            "Root access not configured"
        } else {
            "Root folder: $root"
        }
    }
    private fun copyFromRootPath(sourcePath: String, target: File) {
        target.parentFile?.mkdirs()
        val process = ProcessBuilder("su", "-c", "cat -- ${shellQuote(sourcePath)}").start()
        process.inputStream.use { input ->
            FileOutputStream(target).use { output -> input.copyTo(output) }
        }
        val error = process.errorStream.bufferedReader().use { it.readText() }
        val exitCode = process.waitFor()
        if (exitCode != 0) {
            target.delete()
            throw IllegalStateException(error.trim().ifBlank { "Could not read $sourcePath with root." })
        }
    }
    private fun copyToRootPath(source: File, targetPath: String) {
        require(source.isFile) { "The staged source file is missing." }
        val target = File(targetPath).canonicalFile
        val parent = target.parentFile
            ?: throw IllegalStateException("The depot destination has no parent directory.")
        val temporary = File(parent, ".${target.name}.rr3tool-${System.nanoTime()}.tmp")
        try {
            runRootCommand(
                "cp -- ${shellQuote(source.absolutePath)} ${shellQuote(temporary.path)} && " +
                    "sync && mv -f -- ${shellQuote(temporary.path)} ${shellQuote(target.path)} && sync"
            )
        } catch (error: Exception) {
            runCatching { runRootCommand("rm -f -- ${shellQuote(temporary.path)}") }
            throw IllegalStateException(
                "Could not atomically replace ${target.name}; the existing depot file was left in place. " +
                    (error.message ?: "Root write failed."),
                error
            )
        }
    }
    private fun createPersistentRootBackups(rootDir: String) {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val backupDir = "$rootDir/save_editor_backup_$stamp"
        val commands = StringBuilder()
        commands.append("mkdir -p ${shellQuote(backupDir)} && ")
        commands.append("cp -- ${shellQuote("$rootDir/character.2.dat")} ${shellQuote("$backupDir/character.2.dat")}")
        val tempPath = "$rootDir/TempSaveGame.dat"
        if (rootFileExists(tempPath)) {
            commands.append(" && cp -- ${shellQuote(tempPath)} ${shellQuote("$backupDir/TempSaveGame.dat")}")
        }
        runRootCommand(commands.toString())
    }
    private fun chooseFolder(requestCode: Int) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            addFlags(Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
        }
        startActivityForResult(intent, requestCode)
    }
    @Deprecated("Using the document-tree activity result to persist a folder grant")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (activeWorkshopPages?.handleActivityResult(requestCode, resultCode, data) == true) return
        if (requestCode == requestGameDataTree) {
            if (resultCode != RESULT_OK || data?.data == null) {
                setGameDataStatus("Rootless depot selection cancelled.")
                return
            }
            val treeUri = data.data!!
            val grantFlags = data.flags and (
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            try {
                contentResolver.takePersistableUriPermission(treeUri, grantFlags)
            } catch (error: Exception) {
                setGameDataStatus("Could not retain the selected folder permission: " + (error.message ?: "permission unavailable"))
                return
            }
            preferences.edit()
                .putString("game_data_root_dir", treeUri.toString())
                .putString("game_data_backend", "saf")
                .remove("game_data_tree")
                .putBoolean("setup_complete", false)
                .apply()
            rr3IndexCacheFile.delete()
            indexedGameFiles = emptyList()
            rr3IndexedCars = emptyList()
            rr3CarCatalogStatus = "The RR3 car catalogue has not been indexed yet."
            gameDataValue.text = displayFolder(treeUri) + " · Android Files (rootless)"
            setupIndexButton.isEnabled = true
            setupStatus.text = "Folder permission saved. Indexing the depot…"
            setGameDataStatus("Using the saved Android Files permission. The original depot remains in place.")
            indexGameDataFiles()
            return
        }
        if (requestCode == requestNewCarExteriorModel || requestCode == requestNewCarInteriorModel) {
            if (resultCode == RESULT_OK && data?.data != null) importNewCarModel(data.data!!, requestCode) else showNewCarModelOptions()
            return
        }
        if (requestCode == requestLiverySwatchInput) {
            if (resultCode == RESULT_OK && data?.data != null) {
                applyLiverySwatchImage(data.data!!)
            } else {
                pendingLiverySwatchEdit = null
                liveryStatus.text = "Preview image selection cancelled."
            }
            return
        }
        if (requestCode == requestRr3TransformOutput) {
            if (resultCode == RESULT_OK && data?.data != null) {
                writeTransformedRr3File(data.data!!)
            } else {
                setPendingOutputStatus(
                    "Save cancelled. Your rebuilt file is still ready in the app; run Export again to choose a destination."
                )
            }
            return
        }
        if (resultCode != RESULT_OK || data?.data == null) return
        val uri = data.data ?: return
        val persistedFlags = data.flags and (
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        )
        try {
            contentResolver.takePersistableUriPermission(uri, persistedFlags)
        } catch (_: Exception) {
            // Some document providers grant access only for the current activity session.
        }
        if (requestCode == requestRr3TransformInput) {
            transformRr3File(uri)
            return
        }
        if (requestCode == requestEditableDataInput) {
            openEditableDataFile(uri)
            return
        }
        if (requestCode == requestCarEditorInput) {
            openCarEditorFile(uri)
            return
        }
        if (requestCode == requestCareerInspectorInput) {
            openCareerInspectorFile(uri)
            return
        }
        if (requestCode == requestTrackInspectorInput) {
            openTrackInspectorFile(uri)
            return
        }
        if (requestCode == requestCamTweaksInput) {
            openCamTweaksFile(uri)
            return
        }
        if (requestCode == requestManualLiveryInput) {
            openManualLiveryFile(uri)
            return
        }
        val accessFlags = data.flags and (
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        )
        try {
            contentResolver.takePersistableUriPermission(uri, accessFlags)
        } catch (_: SecurityException) {
            // Some document providers return a temporary grant only.
        }
        when (requestCode) {
            requestSaveFolder -> {
                preferences.edit().putString("save_tree", uri.toString()).remove("save_root_dir").apply()
                saveFolderValue.text = displayFolder(uri)
                rootSaveValue.text = "Using selected document folder"
                saveStatus.text = "Folder selected. Tap Load RR3 save."
                saveFieldsContainer.removeAllViews()
            }
        }
    }
    private fun restoreSelection(target: TextView, key: String) {
        val saved = preferences.getString(key, null)
        if (saved.isNullOrBlank()) {
            target.text = "No folder selected"
            return
        }
        val uri = runCatching { Uri.parse(saved) }.getOrNull()
        target.text = if (uri == null) "Saved folder permission unavailable" else displayFolder(uri)
    }
    private fun displayFolder(uri: Uri): String {
        val documentId = runCatching {
            DocumentsContract.getTreeDocumentId(uri)
        }.getOrNull()
        val relative = documentId?.substringAfter(':', documentId)?.trim('/')
        return if (relative.isNullOrBlank()) "Selected folder" else relative.substringAfterLast('/')
    }
    private fun updateEngineStatus() {
        engineValue.text = runCatching { NativeBridge.nativeStatus() }
            .getOrElse { "Native engine failed to load: " + (it.message ?: "unknown error") }
    }
    private fun runBackground(task: () -> Unit) {
        Rr3BackgroundExecutor.execute {
            try {
                task()
            } catch (e: Exception) {
                runOnUiThread {
                    saveStatus.text = e.message ?: "Operation failed."
                }
            }
        }
    }
    private fun loadRr3Save() {
        if (pendingSaveEdits.isNotEmpty()) {
            saveStatus.text = "Apply or discard the staged changes before loading another save copy."
            return
        }
        val rootDir = preferences.getString("save_root_dir", null)
        val stored = preferences.getString("save_tree", null)
        if (rootDir.isNullOrBlank() && stored.isNullOrBlank()) {
            saveStatus.text = "Choose a save folder or locate the private RR3 folder with root."
            return
        }
        saveStatus.text = "Reading RR3 save…"
        loadSaveButton.isEnabled = false
        runBackground {
            try {
                stageDir.mkdirs()
                if (!rootDir.isNullOrBlank()) {
                    copyFromRootPath("$rootDir/character.2.dat", stagedSave)
                    val tempPath = "$rootDir/TempSaveGame.dat"
                    if (rootFileExists(tempPath)) copyFromRootPath(tempPath, stagedTempSave)
                    else stagedTempSave.delete()
                } else {
                    val treeUri = Uri.parse(stored!!)
                    val saveUri = findChildDocument(treeUri, "character.2.dat")
                        ?: throw IllegalStateException("character.2.dat was not found in the selected folder.")
                    copyUriToFile(saveUri, stagedSave)
                    val tempUri = findChildDocument(treeUri!!, "TempSaveGame.dat")
                    if (tempUri != null) copyUriToFile(tempUri, stagedTempSave) else stagedTempSave.delete()
                }
                val result = NativeBridge.nativeInspectRr3Save(stagedSave.absolutePath, keysFile.absolutePath)
                val json = JSONObject(result)
                if (!json.optBoolean("ok")) {
                    throw IllegalStateException(json.optString("error", "Could not read the RR3 save."))
                }
                runOnUiThread {
                    pendingSaveEdits.clear()
                    saveStatus.text = "Save loaded. Calibrate hidden values once using the values shown in-game."
                    renderSavePayload(json)
                }
            } finally {
                runOnUiThread { loadSaveButton.isEnabled = true }
            }
        }
    }
    private fun findChildDocument(treeUri: Uri, displayName: String): Uri? {
        val treeId = DocumentsContract.getTreeDocumentId(treeUri)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME
        )
        val cursor: Cursor = contentResolver.query(childrenUri, projection, null, null, null)
            ?: return null
        cursor.use {
            val idColumn = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameColumn = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            while (it.moveToNext()) {
                if (it.getString(nameColumn).equals(displayName, ignoreCase = true)) {
                    return DocumentsContract.buildDocumentUriUsingTree(treeUri, it.getString(idColumn))
                }
            }
        }
        return null
    }
    private fun copyUriToFile(uri: Uri, target: File) {
        val input = contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Could not read $uri")
        input.use { source ->
            FileOutputStream(target).use { destination -> source.copyTo(destination) }
        }
    }
    private fun copyFileToUri(source: File, target: Uri) {
        val output = contentResolver.openOutputStream(target, "wt")
            ?: throw IllegalStateException("Could not write to $target")
        output.use { destination ->
            FileInputStream(source).use { input -> input.copyTo(destination) }
        }
    }
    private fun saveFilesMatch(expected: File, actual: File): Boolean {
        if (!expected.isFile || !actual.isFile || expected.length() != actual.length()) return false
        return FileInputStream(expected).use { first ->
            FileInputStream(actual).use inner@{ second ->
                val firstBuffer = ByteArray(256 * 1024)
                val secondBuffer = ByteArray(256 * 1024)
                fun readChunk(input: FileInputStream, buffer: ByteArray): Int {
                    var total = 0
                    while (total < buffer.size) {
                        val count = input.read(buffer, total, buffer.size - total)
                        if (count < 0) break
                        total += count
                    }
                    return total
                }
                while (true) {
                    val firstCount = readChunk(first, firstBuffer)
                    val secondCount = readChunk(second, secondBuffer)
                    if (firstCount != secondCount) return@inner false
                    if (firstCount == 0) return@inner true
                    for (index in 0 until firstCount) {
                        if (firstBuffer[index] != secondBuffer[index]) return@inner false
                    }
                }
                false
            }
        }
    }

    private fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count > 0) digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { byte ->
            "%02x".format(Locale.ROOT, byte.toInt() and 0xff)
        }
    }
    private fun createPersistentBackups(
        treeUri: Uri,
        saveSource: File = stagedSave,
        tempSource: File? = stagedTempSave.takeIf { it.exists() }
    ) {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val treeId = DocumentsContract.getTreeDocumentId(treeUri)
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeId)
        fun createBackup(source: File, originalName: String) {
            val backupName = originalName + ".backup_" + stamp
            val backupUri = DocumentsContract.createDocument(
                contentResolver,
                parentUri,
                "application/octet-stream",
                backupName
            ) ?: throw IllegalStateException("Could not create backup file: $backupName")
            copyFileToUri(source, backupUri)
        }
        createBackup(saveSource, "character.2.dat")
        tempSource?.takeIf { it.exists() }?.let { createBackup(it, "TempSaveGame.dat") }
    }
    private fun renderSavePayload(payload: JSONObject) {
        currentSavePayload = payload
        renderHiddenFields(payload)
        renderSavePendingChanges()
        renderAdvancedFields()
    }

    private fun currentSaveFieldValue(field: String): String? {
        val payload = currentSavePayload ?: return null
        val fields = payload.optJSONArray("fields")
        if (fields != null) {
            for (index in 0 until fields.length()) {
                val item = fields.optJSONObject(index) ?: continue
                if (item.optString("name") == field && item.has("value")) return item.optString("value")
            }
        }
        val hidden = payload.optJSONArray("hidden")
        if (hidden != null) {
            for (index in 0 until hidden.length()) {
                val item = hidden.optJSONObject(index) ?: continue
                if (item.optString("field") == field && item.has("value")) return item.optString("value")
            }
        }
        return null
    }

    private fun stageSaveEdit(field: String, value: String) {
        if (saveWriteInProgress) {
            saveStatus.text = "A save batch is currently being written."
            return
        }
        val original = pendingSaveEdits[field]?.originalValue ?: currentSaveFieldValue(field)
        pendingSaveEdits[field] = SaveStagedEdit(original, value)
        saveStatus.text = "Staged " + pendingSaveEdits.size + " save change(s). Nothing has been written yet."
        renderSavePendingChanges()
    }

    private fun removeStagedSaveEdit(field: String) {
        if (saveWriteInProgress) {
            saveStatus.text = "Wait for the save batch to finish before removing a staged field."
            return
        }
        pendingSaveEdits.remove(field)
        saveStatus.text = "Removed '" + field + "' from staged changes. The live save is unchanged."
        renderSavePendingChanges()
    }

    private fun renderSavePendingChanges() {
        if (!::savePendingContainer.isInitialized) return
        savePendingContainer.removeAllViews()
        if (pendingSaveEdits.isEmpty()) {
            savePendingContainer.addView(
                text("No staged changes. Stage fields below, then apply them together.", 11, UiPalette.textSubtle),
                matchWrap()
            )
            return
        }
        savePendingContainer.addView(
            text("STAGED SAVE CHANGES · " + pendingSaveEdits.size, 11, UiPalette.accent, bold = true),
            matchWrap(bottom = 6)
        )
        pendingSaveEdits.forEach { (field, edit) ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val details = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
            details.addView(text(field, 12, UiPalette.text, bold = true), matchWrap())
            details.addView(
                text("Original: " + (edit.originalValue ?: "not available"), 10, UiPalette.textSecondary),
                matchWrap(top = 2)
            )
            details.addView(
                text("Proposed: " + edit.proposedValue, 11, UiPalette.text),
                matchWrap(top = 2)
            )
            row.addView(details, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(
                actionButton("Remove") { removeStagedSaveEdit(field) },
                LinearLayout.LayoutParams(dp(76), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(6)
                }
            )
            savePendingContainer.addView(row, matchWrap(bottom = 8))
        }
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        actions.addView(
            actionButton("Apply " + pendingSaveEdits.size + " change(s)") { applyPendingSaveEdits() },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        )
        actions.addView(
            actionButton("Discard all") {
                if (saveWriteInProgress) {
                    saveStatus.text = "Wait for the save batch to finish before discarding."
                } else {
                    pendingSaveEdits.clear()
                    saveStatus.text = "Staged changes discarded. The save was not changed."
                    renderSavePendingChanges()
                }
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.65f)
        )
        savePendingContainer.addView(actions, matchWrap(top = 5))
    }

    private fun renderAdvancedFields() {
        if (!::advancedFieldsContainer.isInitialized) return
        advancedFieldsContainer.removeAllViews()
        val payload = currentSavePayload ?: return
        val fields = payload.optJSONArray("fields") ?: return
        val query = if (::advancedSearch.isInitialized) advancedSearch.text.toString().trim().lowercase() else ""
        if (query.isEmpty()) {
            advancedFieldsContainer.addView(
                text("Search by field name to inspect or edit individual save values.", 12, UiPalette.textSubtle),
                matchWrap()
            )
            return
        }
        var shown = 0
        for (i in 0 until fields.length()) {
            val item = fields.optJSONObject(i) ?: continue
            val name = item.optString("name")
            if (name.isBlank() || !name.lowercase().contains(query)) continue
            val value = item.optString("value")
            val editable = item.optBoolean("editable")
            val type = item.optInt("type", -1)
            val fieldCard = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(12), dp(12), dp(12))
                background = rounded(UiPalette.background, dp(12).toFloat())
            }
            advancedFieldsContainer.addView(fieldCard, matchWrap(bottom = 8))
            fieldCard.addView(text(name, 13, UiPalette.text, bold = true), matchWrap())
            if (editable) {
                val numeric = type == 1 || type == 2 || type == 5
                val input = editBox("Value", value, numeric)
                fieldCard.addView(input, matchWrap(top = 8, bottom = 8))
                fieldCard.addView(
                    actionButton("Stage field") { stageSaveEdit(name, input.text.toString()) },
                    matchWrap()
                )
            } else {
                fieldCard.addView(
                    text(value, 12, UiPalette.textMuted),
                    matchWrap(top = 5)
                )
            }
            shown++
            if (shown >= 25) break
        }
        if (shown == 0) {
            advancedFieldsContainer.addView(
                text("No matching fields.", 12, UiPalette.textSubtle),
                matchWrap()
            )
        } else if (shown == 25) {
            advancedFieldsContainer.addView(
                text("Showing the first 25 matches. Refine the search to narrow the list.", 11, UiPalette.textSubtle),
                matchWrap(top = 4)
            )
        }
    }
    private fun renderHiddenFields(payload: JSONObject) {
        saveFieldsContainer.removeAllViews()
        val hidden = payload.optJSONArray("hidden") ?: return
        for (index in 0 until hidden.length()) {
            val item = hidden.optJSONObject(index) ?: continue
            val label = item.optString("label")
            val field = item.optString("field")
            val calibrated = item.optBoolean("calibrated")
            val currentValue = if (calibrated) item.optString("value") else ""
            val fieldCard = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(12), dp(12), dp(12))
                background = rounded(UiPalette.background, dp(12).toFloat())
            }
            saveFieldsContainer.addView(fieldCard, matchWrap(bottom = 9))
            fieldCard.addView(
                text(label, 16, UiPalette.text, bold = true),
                matchWrap()
            )
            fieldCard.addView(
                text(
                    if (calibrated) "Calibration saved on this device" else "Not calibrated yet",
                    12,
                    if (calibrated) UiPalette.primary else UiPalette.accent
                ),
                matchWrap(top = 4, bottom = 8)
            )
            val valueInput = editBox(
                if (calibrated) "New value" else "Enter the value currently shown in-game",
                currentValue
            )
            fieldCard.addView(valueInput, matchWrap(bottom = 9))
            fieldCard.addView(
                actionButton(if (calibrated) "Save $label" else "Calibrate $label") {
                    val entered = valueInput.text.toString().trim()
                    if (entered.isEmpty()) {
                        saveStatus.text = "Enter a value first."
                    } else if (calibrated) {
                        stageSaveEdit(field, entered)
                    } else {
                        calibrateHiddenField(index, entered)
                    }
                },
                matchWrap()
            )
        }
    }
    private fun calibrateHiddenField(index: Int, shownValue: String) {
        val rootDir = preferences.getString("save_root_dir", null)
        val stored = preferences.getString("save_tree", null)
        if (rootDir.isNullOrBlank() && stored.isNullOrBlank()) return
        saveStatus.text = "Calibrating…"
        runBackground {
            val result = JSONObject(
                NativeBridge.nativeCalibrateRr3Save(
                    stagedSave.absolutePath,
                    keysFile.absolutePath,
                    index,
                    shownValue
                )
            )
            if (!result.optBoolean("ok")) {
                throw IllegalStateException(result.optString("error", "Calibration failed."))
            }
            val inspected = JSONObject(
                NativeBridge.nativeInspectRr3Save(stagedSave.absolutePath, keysFile.absolutePath)
            )
            runOnUiThread {
                saveStatus.text = "Calibration saved privately on this device."
                renderSavePayload(inspected)
            }
        }
    }
    private fun applyPendingSaveEdits() {
        val edits = pendingSaveEdits.mapValues { it.value.proposedValue }
        if (edits.isEmpty()) {
            saveStatus.text = "There are no staged save changes to apply."
            return
        }
        val rootDir = preferences.getString("save_root_dir", null)
        val stored = preferences.getString("save_tree", null)
        if (rootDir.isNullOrBlank() && stored.isNullOrBlank()) return
        if (saveWriteInProgress) {
            saveStatus.text = "A save write is already in progress."
            return
        }
        saveWriteInProgress = true
        if (::loadSaveButton.isInitialized) loadSaveButton.isEnabled = false
        renderSavePendingChanges()
        saveStatus.text = "Preparing a verified batch of ${edits.size} save change(s)…"
        runBackground {
            val treeUri = if (rootDir.isNullOrBlank()) Uri.parse(stored!!) else null
            val rollbackSave = File(stageDir, "rollback_character.2.dat")
            val rollbackTemp = File(stageDir, "rollback_TempSaveGame.dat")
            val candidateSave = File(stageDir, "candidate_character.2.dat")
            val verifySave = File(stageDir, "verify_character.2.dat")
            val verifyTemp = File(stageDir, "verify_TempSaveGame.dat")
            var saveUri: Uri? = null
            var tempUri: Uri? = null
            var hasTemp = false
            var mainWriteAttempted = false
            var tempWriteAttempted = false
            try {
                stageDir.mkdirs()
                if (!rootDir.isNullOrBlank()) {
                    copyFromRootPath("$rootDir/character.2.dat", rollbackSave)
                    hasTemp = stagedTempSave.exists()
                    val liveTempExists = rootFileExists("$rootDir/TempSaveGame.dat")
                    if (hasTemp && !liveTempExists) {
                        throw IllegalStateException("TempSaveGame.dat disappeared after the save was loaded. Reload the save before editing.")
                    }
                    if (hasTemp) copyFromRootPath("$rootDir/TempSaveGame.dat", rollbackTemp)
                } else {
                    saveUri = findChildDocument(treeUri!!, "character.2.dat")
                        ?: throw IllegalStateException("character.2.dat was not found in the selected folder.")
                    copyUriToFile(saveUri!!, rollbackSave)
                    hasTemp = stagedTempSave.exists()
                    tempUri = findChildDocument(treeUri, "TempSaveGame.dat")
                    if (hasTemp && tempUri == null) {
                        throw IllegalStateException("TempSaveGame.dat disappeared after the save was loaded. Reload the save before editing.")
                    }
                    if (hasTemp) copyUriToFile(tempUri!!, rollbackTemp)
                }

                if (!saveFilesMatch(stagedSave, rollbackSave)) {
                    throw IllegalStateException("character.2.dat changed outside the editor after it was loaded. Reload the save before making changes.")
                }
                if (hasTemp && !saveFilesMatch(stagedTempSave, rollbackTemp)) {
                    throw IllegalStateException("TempSaveGame.dat changed outside the editor after it was loaded. Reload the save before making changes.")
                }

                rollbackSave.copyTo(candidateSave, overwrite = true)
                for ((field, value) in edits) {
                    val result = JSONObject(
                        NativeBridge.nativeSetRr3SaveField(
                            candidateSave.absolutePath,
                            keysFile.absolutePath,
                            field,
                            value
                        )
                    )
                    if (!result.optBoolean("ok")) {
                        throw IllegalStateException(
                            "Could not stage '$field': " + result.optString("error", "The save writer rejected this value.")
                        )
                    }
                }
                val candidateInspection = JSONObject(
                    NativeBridge.nativeInspectRr3Save(candidateSave.absolutePath, keysFile.absolutePath)
                )
                if (!candidateInspection.optBoolean("ok")) {
                    throw IllegalStateException(
                        candidateInspection.optString("error", "The edited save did not pass inspection; nothing was written.")
                    )
                }

                if (!rootDir.isNullOrBlank()) createPersistentRootBackups(rootDir)
                else createPersistentBackups(treeUri!!, rollbackSave, rollbackTemp.takeIf { hasTemp })

                if (!rootDir.isNullOrBlank()) {
                    mainWriteAttempted = true
                    copyToRootPath(candidateSave, "$rootDir/character.2.dat")
                    if (hasTemp) {
                        tempWriteAttempted = true
                        copyToRootPath(rollbackTemp, "$rootDir/TempSaveGame.dat")
                    }
                    copyFromRootPath("$rootDir/character.2.dat", verifySave)
                    if (!saveFilesMatch(candidateSave, verifySave)) {
                        throw IllegalStateException("The written character.2.dat did not match the staged output.")
                    }
                    if (hasTemp) {
                        copyFromRootPath("$rootDir/TempSaveGame.dat", verifyTemp)
                        if (!saveFilesMatch(rollbackTemp, verifyTemp)) {
                            throw IllegalStateException("The written TempSaveGame.dat did not match its original contents.")
                        }
                    }
                } else {
                    mainWriteAttempted = true
                    copyFileToUri(candidateSave, saveUri!!)
                    if (hasTemp) {
                        tempWriteAttempted = true
                        copyFileToUri(rollbackTemp, tempUri!!)
                    }
                    copyUriToFile(saveUri!!, verifySave)
                    if (!saveFilesMatch(candidateSave, verifySave)) {
                        throw IllegalStateException("The written character.2.dat did not match the staged output.")
                    }
                    if (hasTemp) {
                        copyUriToFile(tempUri!!, verifyTemp)
                        if (!saveFilesMatch(rollbackTemp, verifyTemp)) {
                            throw IllegalStateException("The written TempSaveGame.dat did not match its original contents.")
                        }
                    }
                }

                candidateSave.copyTo(stagedSave, overwrite = true)
                if (hasTemp) rollbackTemp.copyTo(stagedTempSave, overwrite = true)
                runOnUiThread {
                    pendingSaveEdits.clear()
                    saveStatus.text =
                        "Applied and verified ${edits.size} save change(s). One backup pair was created for this batch."
                    renderSavePayload(candidateInspection)
                }
            } catch (failure: Exception) {
                val rollbackFailures = ArrayList<String>()
                if (tempWriteAttempted) {
                    try {
                        if (!rootDir.isNullOrBlank()) {
                            copyToRootPath(rollbackTemp, "$rootDir/TempSaveGame.dat")
                            copyFromRootPath("$rootDir/TempSaveGame.dat", verifyTemp)
                        } else {
                            copyFileToUri(rollbackTemp, tempUri!!)
                            copyUriToFile(tempUri!!, verifyTemp)
                        }
                        if (!saveFilesMatch(rollbackTemp, verifyTemp)) {
                            throw IllegalStateException("TempSaveGame.dat rollback did not verify")
                        }
                    } catch (rollbackError: Exception) {
                        rollbackFailures.add("TempSaveGame.dat: " + (rollbackError.message ?: "restore failed"))
                    }
                }
                if (mainWriteAttempted) {
                    try {
                        if (!rootDir.isNullOrBlank()) {
                            copyToRootPath(rollbackSave, "$rootDir/character.2.dat")
                            copyFromRootPath("$rootDir/character.2.dat", verifySave)
                        } else {
                            copyFileToUri(rollbackSave, saveUri!!)
                            copyUriToFile(saveUri!!, verifySave)
                        }
                        if (!saveFilesMatch(rollbackSave, verifySave)) {
                            throw IllegalStateException("character.2.dat rollback did not verify")
                        }
                    } catch (rollbackError: Exception) {
                        rollbackFailures.add("character.2.dat: " + (rollbackError.message ?: "restore failed"))
                    }
                }
                if (rollbackFailures.isNotEmpty()) {
                    throw IllegalStateException(
                        (failure.message ?: "Save update failed.") +
                            " Rollback verification failed (" + rollbackFailures.joinToString("; ") +
                            "). Do not launch RR3 until you restore the persistent backup.",
                        failure
                    )
                }
                throw failure
            } finally {
                rollbackSave.delete()
                rollbackTemp.delete()
                candidateSave.delete()
                verifySave.delete()
                verifyTemp.delete()
                runOnUiThread {
                    saveWriteInProgress = false
                    if (::loadSaveButton.isInitialized) loadSaveButton.isEnabled = true
                    renderSavePendingChanges()
                }
            }
        }
    }

}
