package com.sf12.rr3tool

import android.app.Activity
import android.app.AlertDialog
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

class ModelViewerActivity : Activity() {
    private val preferences by lazy { getSharedPreferences("rr3_tool", MODE_PRIVATE) }
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var statusView: TextView
    private lateinit var detailView: TextView
    private lateinit var imageView: ImageView
    private lateinit var progressBar: ProgressBar
    private lateinit var chooseButton: TextView
    private lateinit var textureButton: TextView
    private lateinit var kitButton: TextView

    private val worker: ExecutorService = Executors.newSingleThreadExecutor()
    private var assets: List<GameDataFile> = emptyList()
    private var carModels: List<GameDataFile> = emptyList()
    @Volatile private var activeHandle: Long = 0L
    @Volatile private var destroyed = false
    private var renderGeneration = 0
    private var selectedModel: GameDataFile? = null

    private var yaw = 0.6f
    private var pitch = 0.25f
    private var distanceScale = 1f
    private var panX = 0f
    private var panY = 0f
    private var textured = true
    private var kit = "stock"
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var lastPointerCount = 0
    private var pendingRender: Runnable? = null

    private val scaleDetector by lazy {
        ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                distanceScale = (distanceScale / detector.scaleFactor).coerceIn(0.28f, 4.0f)
                scheduleRender()
                return true
            }
        })
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(9, 17, 29)
        window.navigationBarColor = Color.rgb(9, 17, 29)
        buildLayout()
        loadAssetIndex()
    }

    private fun buildLayout() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(9, 17, 29))
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }

        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        toolbar.addView(control("Back") { finish() }, weightedWrap(0f))
        val heading = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        heading.addView(label("RR3 3D VIEWER", 14, Color.WHITE, true), matchWrap())
        heading.addView(label("Landscape model inspection", 10, 0xFF8FA4BA.toInt()), matchWrap())
        toolbar.addView(heading, LinearLayout.LayoutParams(0, dp(42), 1f))
        chooseButton = control("Choose car") { showCarPicker() }
        toolbar.addView(chooseButton, weightedWrap(0f))
        root.addView(toolbar, matchWrap(bottom = 5))

        statusView = label("Scanning the RR3 .depot folder…", 12, 0xFFB7C8D9.toInt())
        root.addView(statusView, matchWrap(top = 2))
        detailView = label("", 10, 0xFF8FA4BA.toInt())
        root.addView(detailView, matchWrap(top = 2, bottom = 5))

        val stage = FrameLayout(this).apply {
            setBackgroundColor(Color.rgb(17, 29, 43))
        }
        imageView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.rgb(17, 29, 43))
            setOnTouchListener { _, event -> handleTouch(event) }
        }
        stage.addView(imageView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))
        progressBar = ProgressBar(this).apply { visibility = View.GONE }
        stage.addView(progressBar, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.CENTER))
        root.addView(stage, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ).apply {
            topMargin = dp(2)
            bottomMargin = dp(7)
        })

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        controls.addView(control("Reset") { resetCamera() }, weightedWrap(1f))
        textureButton = control("Textures: ON") {
            textured = !textured
            textureButton.text = if (textured) "Textures: ON" else "Textures: OFF"
            scheduleRender()
        }
        controls.addView(textureButton, weightedWrap(1f))
        kitButton = control("Kit: Stock") {
            kit = if (kit == "stock") "all" else "stock"
            kitButton.text = if (kit == "stock") "Kit: Stock" else "Kit: All"
            scheduleRender()
        }
        controls.addView(kitButton, weightedWrap(1f))
        root.addView(controls, matchWrap())
        setContentView(root)
    }

    private fun loadAssetIndex() {
        val rootPath = preferences.getString("game_data_root_dir", null)
        val tree = preferences.getString("game_data_tree", null)
        if (rootPath.isNullOrBlank() && tree.isNullOrBlank()) {
            setStatus("Choose your RR3 files/.depot folder in the Game Data tab first.")
            return
        }

        showProgress(true)
        setStatus("Indexing RR3 models, hardpoints, animations and textures…")
        worker.execute {
            try {
                val found = if (!rootPath.isNullOrBlank()) {
                    val listing = runRootCommand("find ${shellQuote(rootPath)} -type f -print")
                    GameDataBrowser.fromRootListingForViewer(rootPath, listing)
                } else {
                    GameDataBrowser.scanViewer(contentResolver, Uri.parse(tree!!))
                }
                val models = found.filter { isExteriorModel(it) }
                    .sortedWith(compareBy<GameDataFile> { !logicalPath(it.relativePath).endsWith("_a.m3g") }
                        .thenBy { it.relativePath.lowercase(Locale.ROOT) })
                mainHandler.post {
                    if (destroyed) return@post
                    assets = found
                    carModels = models
                    showProgress(false)
                    setStatus("Indexed ${found.size} model and texture assets · ${models.size} exterior models")
                    if (models.isEmpty()) {
                        detailView.text = "No exterior .m3g car models were found. Check that the selected folder is the RR3 .depot."
                    } else {
                        showCarPicker()
                    }
                }
            } catch (error: Exception) {
                mainHandler.post {
                    if (destroyed) return@post
                    showProgress(false)
                    setStatus(error.message ?: "Could not index RR3 viewer assets.")
                }
            }
        }
    }

    private fun isExteriorModel(file: GameDataFile): Boolean {
        val path = logicalPath(file.relativePath)
        if (!path.endsWith(".m3g")) return false
        val leaf = path.substringAfterLast('/')
        if (leaf.contains("_int") || leaf.contains("_shared") ||
            leaf.startsWith("driver") || leaf.contains("_driver") ||
            leaf.contains("wheel")) return false
        return true
    }

    private fun showCarPicker() {
        if (carModels.isEmpty()) {
            setStatus("No car models are indexed yet.")
            return
        }
        val labels = carModels.map { displayModelName(it.relativePath) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Select an RR3 car model")
            .setItems(labels) { _, which ->
                if (which in carModels.indices) loadCar(carModels[which])
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun displayModelName(path: String): String {
        val leaf = logicalPath(path).substringAfterLast('/')
        return leaf.removeSuffix(".m3g").removeSuffix("_a")
            .replace('_', ' ') + "  ·  " + path.substringBeforeLast('/', "")
    }

    private fun loadCar(entry: GameDataFile) {
        selectedModel = entry
        renderGeneration++
        imageView.setImageDrawable(null)
        detailView.text = entry.relativePath
        showProgress(true)
        setStatus("Loading ${entry.name}…")
        worker.execute {
            var newHandle = 0L
            try {
                val modelBytes = readAsset(entry)
                val modelPath = logicalPath(entry.relativePath)
                val related = NativeBridge.nativeRr3ViewerRelatedPaths(modelPath)
                fun relatedBytes(index: Int): ByteArray {
                    val relative = related.getOrNull(index).orEmpty()
                    if (relative.isBlank()) return ByteArray(0)
                    val candidate = findAsset(relative, entry)
                    return if (candidate != null) readAsset(candidate) else ByteArray(0)
                }

                newHandle = NativeBridge.nativeCreateRr3ViewerModel(
                    modelPath,
                    modelBytes,
                    relatedBytes(0),
                    relatedBytes(1),
                    relatedBytes(2),
                    relatedBytes(3),
                    relatedBytes(4),
                    relatedBytes(5),
                    findLiveryAsset(related.getOrNull(6), modelPath)?.let { readAsset(it) } ?: ByteArray(0),
                    assets.map { it.relativePath }.toTypedArray()
                )
                if (newHandle == 0L) {
                    throw IllegalStateException(
                        NativeBridge.nativeRr3ViewerLastError().ifBlank {
                            "The RR3 model could not be parsed."
                        }
                    )
                }

                val texturePaths = NativeBridge.nativeGetRr3ViewerTextures(newHandle)
                var loadedTextures = 0
                var skippedTextures = 0
                for (path in texturePaths) {
                    val texture = findAsset(path, entry)
                    if (texture == null) {
                        skippedTextures++
                        continue
                    }
                    val bytes = readAsset(texture)
                    if (bytes.size > 32 * 1024 * 1024) {
                        skippedTextures++
                        continue
                    }
                    if (NativeBridge.nativeSetRr3ViewerTexture(newHandle, path, bytes)) {
                        loadedTextures++
                    } else {
                        skippedTextures++
                    }
                }

                val info = NativeBridge.nativeGetRr3ViewerInfo(newHandle)
                if (destroyed) {
                    NativeBridge.nativeDestroyRr3ViewerModel(newHandle)
                    newHandle = 0L
                    return@execute
                }
                val old = activeHandle
                activeHandle = newHandle
                newHandle = 0L
                if (old != 0L) NativeBridge.nativeDestroyRr3ViewerModel(old)

                mainHandler.post {
                    if (destroyed) return@post
                    showProgress(false)
                    setStatus("Loaded ${entry.name}")
                    detailView.text = "$info · textures ready: $loadedTextures" +
                        if (skippedTextures > 0) " · unavailable: $skippedTextures" else ""
                    scheduleRender()
                }
            } catch (error: Exception) {
                if (newHandle != 0L) NativeBridge.nativeDestroyRr3ViewerModel(newHandle)
                mainHandler.post {
                    if (destroyed) return@post
                    showProgress(false)
                    setStatus(error.message ?: "Could not load this RR3 car.")
                }
            }
        }
    }

    private fun findLiveryAsset(path: String?, modelPath: String): GameDataFile? {
        if (!path.isNullOrBlank()) {
            findAsset(path, selectedModel ?: return null)?.let { return it }
        }
        val carName = modelPath.substringAfterLast('/').removeSuffix(".m3g").removeSuffix("_a")
        return assets.firstOrNull {
            it.name.equals("$carName.liveries.bin", ignoreCase = true) ||
                it.name.equals("${carName}_a.liveries.bin", ignoreCase = true)
        } ?: assets.firstOrNull {
            it.name.contains(carName, ignoreCase = true) &&
                it.name.endsWith(".liveries.bin", ignoreCase = true)
        }
    }

    private fun findAsset(path: String, model: GameDataFile): GameDataFile? {
        val wanted = logicalPath(path)
        val exact = assets.firstOrNull {
            logicalPath(it.relativePath).equals(wanted, ignoreCase = true)
        }
        if (exact != null) return exact

        val wantedLeaf = wanted.substringAfterLast('/')
        val sameFolder = assets.firstOrNull {
            logicalPath(it.relativePath).substringAfterLast('/').equals(wantedLeaf, ignoreCase = true) &&
                it.relativePath.substringBeforeLast('/', "") ==
                    model.relativePath.substringBeforeLast('/', "")
        }
        if (sameFolder != null) return sameFolder
        return assets.firstOrNull {
            logicalPath(it.relativePath).substringAfterLast('/').equals(wantedLeaf, ignoreCase = true)
        }
    }

    private fun logicalPath(path: String): String {
        var value = path.replace('\\', '/').trimStart('/')
        if (value.endsWith(".liveries.bin", ignoreCase = true)) return value
        repeat(2) {
            when {
                value.endsWith(".z", ignoreCase = true) -> value = value.dropLast(2)
                value.endsWith(".bin", ignoreCase = true) -> value = value.dropLast(4)
            }
        }
        return value
    }

    private fun readAsset(entry: GameDataFile): ByteArray {
        val rootPath = entry.rootPath
        if (!rootPath.isNullOrBlank()) {
            val process = ProcessBuilder("su", "-c", "cat -- ${shellQuote(rootPath)}").start()
            val bytes = process.inputStream.use { it.readBytes() }
            val error = process.errorStream.bufferedReader().use { it.readText() }
            val exitCode = process.waitFor()
            if (exitCode != 0) {
                throw IllegalStateException(
                    error.trim().ifBlank { "Could not read ${entry.relativePath} with root." }
                )
            }
            return bytes
        }

        val uri = entry.uri ?: throw IllegalStateException(
            "No readable URI was stored for ${entry.relativePath}."
        )
        return contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IllegalStateException("Could not open ${entry.relativePath}.")
    }

    private fun runRootCommand(command: String): String {
        val process = ProcessBuilder("su", "-c", command).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        val error = process.errorStream.bufferedReader().use { it.readText() }
        val exitCode = process.waitFor()
        if (exitCode != 0) {
            throw IllegalStateException(error.trim().ifBlank { "Root command failed." })
        }
        return output
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private fun handleTouch(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                lastTouchX = if (event.pointerCount > 1) {
                    (0 until event.pointerCount).map { event.getX(it) }.average().toFloat()
                } else event.x
                lastTouchY = if (event.pointerCount > 1) {
                    (0 until event.pointerCount).map { event.getY(it) }.average().toFloat()
                } else event.y
                lastPointerCount = event.pointerCount
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val x = if (event.pointerCount > 1) {
                    (0 until event.pointerCount).map { event.getX(it) }.average().toFloat()
                } else event.x
                val y = if (event.pointerCount > 1) {
                    (0 until event.pointerCount).map { event.getY(it) }.average().toFloat()
                } else event.y
                val dx = x - lastTouchX
                val dy = y - lastTouchY

                if (event.pointerCount > 1) {
                    val width = max(1, imageView.width).toFloat()
                    val height = max(1, imageView.height).toFloat()
                    panX = (panX - dx * 2f / width).coerceIn(-2f, 2f)
                    panY = (panY + dy * 2f / height).coerceIn(-2f, 2f)
                } else if (lastPointerCount == 1 && !scaleDetector.isInProgress) {
                    yaw += dx * 0.008f
                    pitch = (pitch + dy * 0.008f).coerceIn(-1.30f, 1.30f)
                }

                lastTouchX = x
                lastTouchY = y
                lastPointerCount = event.pointerCount
                scheduleRender()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_UP -> {
                lastPointerCount = 0
                return true
            }
        }
        return true
    }

    private fun resetCamera() {
        yaw = 0.6f
        pitch = 0.25f
        distanceScale = 1f
        panX = 0f
        panY = 0f
        scheduleRender()
    }

    private fun scheduleRender() {
        val generation = ++renderGeneration
        pendingRender?.let { mainHandler.removeCallbacks(it) }
        val task = Runnable {
            pendingRender = null
            renderFrame(generation)
        }
        pendingRender = task
        mainHandler.postDelayed(task, 60L)
    }

    private fun renderFrame(generation: Int) {
        if (destroyed || activeHandle == 0L || imageView.width < 10 || imageView.height < 10) return
        val width = imageView.width
        val height = imageView.height
        val shrink = min(1f, 1100f / max(width, height).toFloat())
        val renderWidth = max(240, (width * shrink).toInt())
        val renderHeight = max(160, (height * shrink).toInt())
        val handle = activeHandle
        val currentYaw = yaw
        val currentPitch = pitch
        val currentZoom = distanceScale
        val currentPanX = panX
        val currentPanY = panY
        val currentKit = kit
        val currentTextured = textured

        worker.execute {
            try {
                val png = NativeBridge.nativeRenderRr3Viewer(
                    handle, renderWidth, renderHeight,
                    currentYaw, currentPitch, currentZoom,
                    currentPanX, currentPanY, currentKit, currentTextured
                ) ?: throw IllegalStateException("The software renderer did not return an image.")
                val bitmap = BitmapFactory.decodeByteArray(png, 0, png.size)
                    ?: throw IllegalStateException("The rendered image could not be decoded.")
                mainHandler.post {
                    if (!destroyed && generation == renderGeneration) {
                        imageView.setImageBitmap(bitmap)
                    } else {
                        bitmap.recycle()
                    }
                }
            } catch (error: Exception) {
                mainHandler.post {
                    if (!destroyed && generation == renderGeneration) {
                        setStatus(error.message ?: "Could not render the selected model.")
                    }
                }
            }
        }
    }

    private fun showProgress(show: Boolean) {
        if (!::progressBar.isInitialized) return
        progressBar.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun setStatus(message: String) {
        if (::statusView.isInitialized) statusView.text = message
    }

    private fun label(text: String, size: Int, color: Int, bold: Boolean = false): TextView =
        TextView(this).apply {
            this.text = text
            textSize = size.toFloat()
            setTextColor(color)
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER_VERTICAL
        }

    private fun control(text: String, action: () -> Unit): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 11f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(11), dp(9), dp(11), dp(9))
            setBackgroundColor(Color.rgb(23, 102, 168))
            isClickable = true
            isFocusable = true
            setOnClickListener { action() }
        }

    private fun matchWrap(top: Int = 0, bottom: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            if (top > 0) topMargin = dp(top)
            if (bottom > 0) bottomMargin = dp(bottom)
        }

    private fun weightedWrap(weight: Float): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            if (weight == 0f) LinearLayout.LayoutParams.WRAP_CONTENT else 0,
            dp(42),
            weight
        )

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density + 0.5f).toInt()

    override fun onDestroy() {
        destroyed = true
        pendingRender?.let { mainHandler.removeCallbacks(it) }
        pendingRender = null
        val handle = activeHandle
        activeHandle = 0L
        worker.execute {
            if (handle != 0L) NativeBridge.nativeDestroyRr3ViewerModel(handle)
        }
        worker.shutdown()
        super.onDestroy()
    }

}
