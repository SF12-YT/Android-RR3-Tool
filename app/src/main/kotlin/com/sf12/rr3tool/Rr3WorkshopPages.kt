package com.sf12.rr3tool

import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.os.Handler
import android.os.Looper
import android.content.DialogInterface
import android.content.ContentValues
import android.provider.MediaStore
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.LinearGradient
import android.graphics.Shader
import android.graphics.DashPathEffect
import android.graphics.Typeface
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ImageView
import android.widget.FrameLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal data class WorkshopCar(
    val id: Int,
    val dataFolder: String,
    val modelFolder: String,
    val displayName: String,
    val brand: String,
    val dataFile: GameDataFile
)

/**
 * The Workshop contains analysis and project tools which share the same depot
 * index and file reader as the existing editors. It never writes into .depot:
 * batch edits are delivered as a user-selected patch archive.
 */
internal class Rr3WorkshopPages(
    private val activity: Activity,
    private val indexedFiles: () -> List<GameDataFile>,
    private val cars: () -> List<WorkshopCar>,
    private val readFile: (GameDataFile) -> ByteArray,
    private val inspectCar: (GameDataFile) -> JSONObject,
    private val openFile: (GameDataFile) -> Unit,
    private val openCareer: (GameDataFile) -> Unit,
    private val openTool: (String) -> Unit,
    private val exportFile: (File, String) -> Unit
) {
    private val requestImportM3g = 23817
    private var importedM3gBytes: ByteArray? = null
    private var importedM3gName: String? = null
    private var currentModelStatus: TextView? = null
    private var refreshCurrentModelPreview: (() -> Unit)? = null
    private var currentModelUsesUv = false

    fun handleActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != requestImportM3g) return false
        val uri = data?.data
        if (resultCode != Activity.RESULT_OK || uri == null) {
            currentModelStatus?.text = "M3G import cancelled."
            return true
        }
        currentModelStatus?.text = "Reading and validating the selected M3G…"
        Rr3BackgroundExecutor.execute {
            try {
                val bytes = activity.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IllegalStateException("Android could not open the selected file.")
                if (bytes.isEmpty() || bytes.size > 64 * 1024 * 1024) {
                    throw IllegalStateException("The selected M3G is empty or exceeds the 64 MB import limit.")
                }
                val name = uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':')
                    ?.takeIf { it.isNotBlank() } ?: "Imported M3G"
                val report = JSONObject(NativeBridge.nativeInspectRr3M3g(bytes))
                if (!report.optBoolean("ok")) {
                    throw IllegalArgumentException(
                        report.optString("error", "The selected file is not a readable JSR-184 M3G model.")
                    )
                }
                activity.runOnUiThread {
                    importedM3gBytes = bytes
                    importedM3gName = name
                    currentModelStatus?.text = "Imported $name · rendering preview…"
                    refreshCurrentModelPreview?.invoke()
                }
            } catch (error: Exception) {
                activity.runOnUiThread {
                    currentModelStatus?.text = error.message ?: "The selected M3G could not be imported."
                }
            }
        }
        return true
    }

    /** Saves a generated UV atlas into the user's public Pictures collection. */
    private fun saveUvAtlasToPictures(png: ByteArray, modelName: String): String {
        if (android.os.Build.VERSION.SDK_INT < 29) {
            throw IllegalStateException("Saving UV atlases to Pictures requires Android 10 or newer.")
        }
        val cleanBase = modelName.substringAfterLast('/')
            .substringBeforeLast('.')
            .replace(Regex("[^A-Za-z0-9._-]+"), "_")
            .trim('_', '.', '-')
            .take(64)
            .ifBlank { "RR3_M3G" }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = cleanBase + "_UV_" + stamp + ".png"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/RR3 Tool")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = activity.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Android could not create the UV atlas in Pictures/RR3 Tool.")
        try {
            resolver.openOutputStream(uri, "w")?.use { output -> output.write(png) }
                ?: throw IllegalStateException("Android could not open the new UV atlas for writing.")
            val published = ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }
            resolver.update(uri, published, null, null)
            return "Pictures/RR3 Tool/" + fileName
        } catch (error: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw error
        }
    }
    private fun chooseM3gImport() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        activity.startActivityForResult(intent, requestImportM3g)
    }

    private fun dp(value: Int): Int =
        (value * activity.resources.displayMetrics.density).toInt()

    private fun column(): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
    }

    private fun label(value: String, size: Int = 13, muted: Boolean = false, bold: Boolean = false): TextView =
        TextView(activity).apply {
            text = value
            textSize = size.toFloat()
            setTextColor(if (muted) UiPalette.textMuted else UiPalette.text)
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    private fun card(parent: LinearLayout, title: String, description: String? = null): LinearLayout {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(UiPalette.surface)
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), UiPalette.outline)
            }
        }
        parent.addView(box, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(10) })
        box.addView(label(title, 16, bold = true), wrap())
        if (!description.isNullOrBlank()) {
            box.addView(label(description, 12, muted = true), wrap(top = 5))
        }
        return box
    }

    private fun wrap(top: Int = 0, bottom: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(top)
            bottomMargin = dp(bottom)
        }

    private fun button(text: String, action: () -> Unit): TextView =
        TextView(activity).apply {
            this.text = text
            textSize = 13f
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(UiPalette.text)
            setPadding(dp(12), dp(11), dp(12), dp(11))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(UiPalette.primary)
                cornerRadius = dp(10).toFloat()
            }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                if (activity.getSharedPreferences("rr3_tool", 0).getBoolean("haptics_enabled", true)) {
                    performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                }
                action()
            }
        }

    private fun compactButton(text: String, action: () -> Unit): TextView =
        button(text, action).apply {
            textSize = 11f
            setPadding(dp(9), dp(7), dp(9), dp(7))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(UiPalette.burgundy)
                cornerRadius = dp(9).toFloat()
            }
        }

    private fun input(hint: String, value: String = "", multiline: Boolean = false): EditText =
        EditText(activity).apply {
            this.hint = hint
            setText(value)
            textSize = 14f
            setTextColor(UiPalette.text)
            setHintTextColor(UiPalette.textHint)
            setPadding(dp(11), dp(9), dp(11), dp(9))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(UiPalette.surfaceRaised)
                cornerRadius = dp(9).toFloat()
                setStroke(dp(1), UiPalette.outline)
            }
            if (multiline) {
                minLines = 3
                maxLines = 7
                gravity = Gravity.TOP
            } else {
                setSingleLine(true)
            }
        }

    private fun page(title: String, description: String): LinearLayout =
        column().apply {
            addView(label(title, 23, bold = true), wrap(bottom = 4))
            addView(label(description, 12, muted = true), wrap(bottom = 13))
        }

    private fun status(parent: LinearLayout, initial: String = "Ready"): TextView =
        label(initial, 12, muted = true).also { parent.addView(it, wrap(top = 8)) }

    private fun fileName(entry: GameDataFile): String =
        entry.relativePath + if (entry.sizeBytes >= 0L) "  ·  " + humanSize(entry.sizeBytes) else ""

    private fun humanSize(bytes: Long): String {
        if (bytes < 0L) return "size unknown"
        if (bytes < 1024L) return bytes.toString() + " B"
        if (bytes < 1024L * 1024L) return String.format(Locale.ROOT, "%.1f KiB", bytes / 1024.0)
        if (bytes < 1024L * 1024L * 1024L) return String.format(Locale.ROOT, "%.1f MiB", bytes / (1024.0 * 1024.0))
        return String.format(Locale.ROOT, "%.2f GiB", bytes / (1024.0 * 1024.0 * 1024.0))
    }

    private fun filePicker(title: String, onPicked: (GameDataFile) -> Unit) {
        val entries = indexedFiles()
        if (entries.isEmpty()) {
            AlertDialog.Builder(activity).setTitle(title)
                .setMessage("Index the RR3 .depot first.")
                .setPositiveButton("OK", null).show()
            return
        }
        val body = column().apply { setPadding(dp(12), dp(4), dp(12), dp(4)) }
        val query = input("Filter by file name or path")
        val list = ListView(activity)
        body.addView(query, wrap(bottom = 7))
        body.addView(list, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(390)
        ))
        var filtered = entries.take(5000)
        val adapter = ArrayAdapter(activity, android.R.layout.simple_list_item_1,
            filtered.map { fileName(it) }.toMutableList())
        list.adapter = adapter
        val dialog = AlertDialog.Builder(activity).setTitle(title).setView(body)
            .setNegativeButton("Cancel", null).create()
        list.setOnItemClickListener { _, _, position, _ ->
            val selected = filtered.getOrNull(position) ?: return@setOnItemClickListener
            dialog.dismiss()
            onPicked(selected)
        }
        query.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val term = s?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
                filtered = entries.asSequence()
                    .filter { term.isEmpty() || it.relativePath.lowercase(Locale.ROOT).contains(term) }
                    .take(120)
                    .toList()
                adapter.clear()
                adapter.addAll(filtered.map { fileName(it) })
                adapter.notifyDataSetChanged()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        dialog.show()
        dialog.window?.setLayout(
            (activity.resources.displayMetrics.widthPixels * 0.94f).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    private fun carPicker(title: String, onPicked: (WorkshopCar) -> Unit) {
        val available = cars()
        if (available.isEmpty()) {
            AlertDialog.Builder(activity).setTitle(title)
                .setMessage("The RR3 car catalogue is not available. Run the depot index first.")
                .setPositiveButton("OK", null).show()
            return
        }
        val brands = available.map { it.brand.ifBlank { "Other" } }
            .distinct()
            .sortedBy { it.lowercase(Locale.ROOT) }
        val body = column().apply { setPadding(dp(14), dp(8), dp(14), dp(4)) }
        body.addView(label("BRAND", 10, muted = true, bold = true), wrap(bottom = 4))
        val brandSpinner = Spinner(activity)
        val brandAdapter = ArrayAdapter(activity, android.R.layout.simple_spinner_item, brands)
        brandAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        brandSpinner.adapter = brandAdapter
        body.addView(brandSpinner, wrap(bottom = 12))

        body.addView(label("MODEL", 10, muted = true, bold = true), wrap(bottom = 4))
        val modelSpinner = Spinner(activity)
        val models = mutableListOf<WorkshopCar>()
        val modelAdapter = ArrayAdapter(activity, android.R.layout.simple_spinner_item, mutableListOf<String>())
        modelAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        modelSpinner.adapter = modelAdapter
        body.addView(modelSpinner, wrap(bottom = 8))

        fun updateModels(brand: String) {
            models.clear()
            models.addAll(
                available.filter { (it.brand.ifBlank { "Other" }).equals(brand, true) }
                    .sortedWith(compareBy<WorkshopCar>(
                        { Rr3EditorLogic.vehicleYear(it.displayName) ?: Int.MAX_VALUE },
                        { it.displayName.lowercase(Locale.ROOT) },
                        { it.modelFolder.lowercase(Locale.ROOT) }
                    ))
            )
            modelAdapter.clear()
            modelAdapter.addAll(models.map { it.displayName + "  ·  " + it.modelFolder })
            modelAdapter.notifyDataSetChanged()
            if (models.isNotEmpty()) modelSpinner.setSelection(0)
        }

        val dialog = AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(body)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Select", null)
            .create()
        brandSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {
                models.clear()
                modelAdapter.clear()
                modelAdapter.notifyDataSetChanged()
                dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = false
            }
            override fun onItemSelected(
                parent: android.widget.AdapterView<*>?,
                view: View?,
                position: Int,
                id: Long
            ) {
                updateModels(brands.getOrNull(position).orEmpty())
                if (dialog.isShowing) dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = models.isNotEmpty()
            }
        }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val selected = models.getOrNull(modelSpinner.selectedItemPosition)
                if (selected == null) {
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
                    return@setOnClickListener
                }
                dialog.dismiss()
                onPicked(selected)
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
            updateModels(brands.first())
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = models.isNotEmpty()
        }
        dialog.show()
        dialog.window?.setLayout(
            (activity.resources.displayMetrics.widthPixels * 0.94f).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    fun create(tool: String): View = when (tool) {
        "Vehicle Lab" -> vehicleLab()
        "UV Export" -> uvExporter()
        "Livery Studio" -> liveryStudio()
        "Batch Tools" -> batchTools()
        "Asset Graph" -> assetGraph()
        "Event Explorer" -> eventExplorer()
        "Binary Lab" -> binaryLab()
        "Depot Diagnostics" -> depotDiagnostics()
        "Modification History" -> modificationHistory()
        "Projects" -> projects()
        else -> page(tool, "Workshop tool")
    }

    private data class CarSnapshot(
        val car: WorkshopCar,
        val payload: JSONObject,
        val fields: LinkedHashMap<String, Pair<String, String>>
    )

    private fun inspectSnapshot(car: WorkshopCar): CarSnapshot {
        val payload = inspectCar(car.dataFile)
        if (!payload.optBoolean("ok")) {
            throw IllegalStateException(payload.optString("error", "RR3 car inspection failed."))
        }
        val fields = linkedMapOf<String, Pair<String, String>>()
        val array = payload.optJSONArray("fields") ?: JSONArray()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val key = item.optString("key")
            if (key.isNotBlank()) fields[key] = item.optString("label", key) to item.optString("value")
        }
        return CarSnapshot(car, payload, fields)
    }

    private fun vehicleLab(): View {
        val root = page(
            "Vehicle Configuration Lab",
            "Inspect and compare the actual RR3 vehicle data fields. Ratios are calculated from raw stored values; the app does not assume undocumented units."
        )
        val selection = card(root, "Selected vehicles", "Compare two catalogue-mapped cars without changing either source file.")
        val firstLabel = label("Vehicle A: not selected", 12, muted = true)
        val secondLabel = label("Vehicle B: optional comparison", 12, muted = true)
        selection.addView(firstLabel, wrap(top = 8))
        selection.addView(secondLabel, wrap(top = 5))
        var first: WorkshopCar? = null
        var second: WorkshopCar? = null
        var firstSnapshot: CarSnapshot? = null
        var secondSnapshot: CarSnapshot? = null
        val details = column()
        val result = status(selection)
        val actions = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        actions.addView(compactButton("Choose A") {
            carPicker("Choose primary vehicle") {
                first = it
                firstSnapshot = null
                firstLabel.text = "Vehicle A: " + it.displayName
                result.text = "Vehicle selected. Tap Analyse."
            }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(5) })
        actions.addView(compactButton("Choose B") {
            carPicker("Choose comparison vehicle") {
                second = it
                secondSnapshot = null
                secondLabel.text = "Vehicle B: " + it.displayName
            }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        selection.addView(actions, wrap(top = 9))
        selection.addView(button("Analyse selected vehicles") {
            val a = first
            if (a == null) {
                result.text = "Choose Vehicle A first."
                return@button
            }
            result.text = "Reading vehicle records…"
            Rr3BackgroundExecutor.execute {
                try {
                    val loadedA = inspectSnapshot(a)
                    val loadedB = second?.takeIf { it.id != a.id }?.let { inspectSnapshot(it) }
                    activity.runOnUiThread {
                        firstSnapshot = loadedA
                        secondSnapshot = loadedB
                        renderVehicleComparison(details, loadedA, loadedB)
                        result.text = "Loaded " + a.displayName +
                            if (loadedB == null) "." else " and " + loadedB.car.displayName + "."
                    }
                } catch (error: Exception) {
                    activity.runOnUiThread { result.text = error.message ?: "Vehicle analysis failed." }
                }
            }
        }, wrap(top = 9))
        selection.addView(button("Open Vehicle A in Car Editor") {
            val a = first
            if (a == null) result.text = "Choose Vehicle A first."
            else openFile(a.dataFile)
        }, wrap(top = 7))
        root.addView(details, wrap())
        return root
    }

    private fun uvExporter(): View {
        val root = page("UV Export", "Generate a UV atlas from an indexed vehicle M3G model.")
        val selection = card(root, "Vehicle")
        val selectedLabel = label("No vehicle selected.", 12, muted = true)
        val content = column()
        selection.addView(selectedLabel, wrap(top = 7))
        selection.addView(button("Choose vehicle") {
            carPicker("Choose vehicle for UV export") { car ->
                selectedLabel.text = car.displayName + "  ·  " + car.modelFolder
                importedM3gBytes = null
                importedM3gName = null
                content.removeAllViews()
                renderVehicleModelPreview(content, car, uvOnly = true)
            }
        }, wrap(top = 8))
        root.addView(content, wrap())
        return root
    }

    private data class TrackPreset(
        val name: String,
        val distanceKm: Double,
        val aliases: List<String>,
        val variants: List<TrackVariant> = emptyList()
    )

    private data class TrackVariant(
        val label: String,
        val trackDataPath: String,
        val trackName: String,
        val folder: String,
        val assetFile: String,
        val time: String,
        val layout: String
    )

    private data class TrackMapAssets(
        val title: String,
        val route: TrackRoutePath?,
        val aiMetadata: TrackAiMetadata?
    )

    private fun normalizedTrackKey(value: String): String =
        value.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "")

    /**
     * RR3's Tracks/data entries are time-of-day records, not separate circuits.
     * The metadata folder identifies the physical circuit shared by Day/Dusk/Night.
     */
    private fun trackCircuitKey(variant: TrackVariant): String {
        val rawIdentity = listOf(variant.trackName, variant.folder, variant.assetFile).joinToString(" ")
        val identity = normalizedTrackKey(rawIdentity)
        return if (identity.contains("circuitoftheamericas") ||
            Regex("(^|[^a-z])cota([^a-z]|$)", RegexOption.IGNORE_CASE).containsMatchIn(rawIdentity)
        ) "circuitoftheamericas"
        else normalizedTrackKey(variant.folder).ifBlank { normalizedTrackKey(variant.trackName) }
    }

    private fun inspectTrackVariant(entry: GameDataFile): TrackVariant? = runCatching {
        val info = JSONObject(NativeBridge.nativeInspectRr3Track(readFile(entry)))
        if (!info.optBoolean("ok")) return@runCatching null

        val name = info.optString("name").ifBlank {
            entry.relativePath.substringAfterLast('/').removeSuffix(".bin.nct")
        }
        val folder = info.optString("folder").replace('\\', '/').trim('/')
        if (folder.isBlank()) return@runCatching null
        val assetFile = info.optString("file")
        val time = info.optString("time").ifBlank {
            val stem = entry.relativePath.substringAfterLast('/').substringBeforeLast('.')
                .substringBeforeLast('.')
            Regex("(?i)(?:^|[_\\s-])(afternoon|morning|sunset|night|dawn)$")
                .find(stem)?.groupValues?.get(1).orEmpty()
        }
        val layout = info.optString("layout")
        val display = listOf(name, time, layout)
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(" · ")
        TrackVariant(display, entry.relativePath, name, folder, assetFile, time, layout)
    }.getOrNull()

    private fun discoverTrackCatalog(): List<TrackVariant> =
        indexedFiles()
            .filter { Rr3TrackAssetPathRules.isTrackDataCatalogAsset(it.relativePath) }
            .mapNotNull(::inspectTrackVariant)
            .distinctBy { it.trackDataPath.lowercase(Locale.ROOT) }
            .sortedWith(compareBy<TrackVariant>(
                { it.trackName.lowercase(Locale.ROOT) },
                { it.time.lowercase(Locale.ROOT) },
                { it.layout.lowercase(Locale.ROOT) },
                { it.trackDataPath.lowercase(Locale.ROOT) }
            ))

    private fun discoverTrackVariants(preset: TrackPreset): List<TrackVariant> {
        if (preset.aliases.isEmpty()) return emptyList()
        if (preset.variants.isNotEmpty()) return preset.variants

        val aliases = preset.aliases.map(::normalizedTrackKey).filter { it.length >= 3 }
        return indexedFiles()
            .filter { Rr3TrackAssetPathRules.isTrackDataCatalogAsset(it.relativePath) }
            .mapNotNull(::inspectTrackVariant)
            .filter { variant ->
                val identity = normalizedTrackKey(
                    listOf(
                        variant.trackDataPath, variant.trackName, variant.folder,
                        variant.assetFile, variant.time, variant.layout
                    ).joinToString(" ")
                )
                aliases.any { identity.contains(it) }
            }
            .distinctBy { it.trackDataPath.lowercase(Locale.ROOT) }
            .sortedWith(compareBy<TrackVariant>(
                { it.trackName.lowercase(Locale.ROOT) },
                { it.time.lowercase(Locale.ROOT) },
                { it.layout.lowercase(Locale.ROOT) },
                { it.trackDataPath.lowercase(Locale.ROOT) }
            ))
    }
    /**
     * Shape-preserving cubic Hermite interpolation. Unlike Catmull–Rom this
     * limits tangents to the slope of adjacent samples, so the plotted line
     * cannot swing past a point or make a sudden hook between measurements.
     */
    private fun smoothPath(points: List<Pair<Float, Float>>): Path {
        val path = Path()
        if (points.isEmpty()) return path
        path.moveTo(points.first().first, points.first().second)
        if (points.size == 1) return path

        val safe = ArrayList<Pair<Double, Double>>(points.size)
        for (point in points) {
            val x = point.first.toDouble()
            val y = point.second.toDouble()
            if (!x.isFinite() || !y.isFinite()) continue
            val previous = safe.lastOrNull()
            if (previous != null && x <= previous.first + 1e-5) {
                // A repeated x cannot be represented by a function y(x).
                // Keep the newest value at this x rather than introduce a
                // vertical tangent that would look like a graph spike.
                safe[safe.lastIndex] = x to y
            } else {
                safe += x to y
            }
        }
        if (safe.size < 2) {
            safe.lastOrNull()?.let { path.lineTo(it.first.toFloat(), it.second.toFloat()) }
            return path
        }

        val count = safe.size
        val h = DoubleArray(count - 1)
        val delta = DoubleArray(count - 1)
        for (i in 0 until count - 1) {
            h[i] = (safe[i + 1].first - safe[i].first).coerceAtLeast(1e-6)
            delta[i] = (safe[i + 1].second - safe[i].second) / h[i]
        }
        val tangent = DoubleArray(count)
        if (count == 2) {
            tangent[0] = delta[0]
            tangent[1] = delta[0]
        } else {
            for (i in 1 until count - 1) {
                val before = delta[i - 1]
                val after = delta[i]
                tangent[i] = if (before == 0.0 || after == 0.0 || before * after <= 0.0) {
                    0.0
                } else {
                    val w1 = 2.0 * h[i] + h[i - 1]
                    val w2 = h[i] + 2.0 * h[i - 1]
                    (w1 + w2) / (w1 / before + w2 / after)
                }
            }
            tangent[0] = ((2.0 * h[0] + h[1]) * delta[0] - h[0] * delta[1]) /
                (h[0] + h[1])
            if (tangent[0] * delta[0] <= 0.0) tangent[0] = 0.0
            else if (delta[0] * delta[1] < 0.0 && kotlin.math.abs(tangent[0]) > 3.0 * kotlin.math.abs(delta[0])) {
                tangent[0] = 3.0 * delta[0]
            }
            val last = count - 1
            tangent[last] = ((2.0 * h[last - 1] + h[last - 2]) * delta[last - 1] -
                h[last - 1] * delta[last - 2]) / (h[last - 1] + h[last - 2])
            if (tangent[last] * delta[last - 1] <= 0.0) tangent[last] = 0.0
            else if (delta[last - 1] * delta[last - 2] < 0.0 &&
                kotlin.math.abs(tangent[last]) > 3.0 * kotlin.math.abs(delta[last - 1])) {
                tangent[last] = 3.0 * delta[last - 1]
            }
        }

        for (i in 0 until count - 1) {
            val x0 = safe[i].first
            val x1 = safe[i + 1].first
            val y0 = safe[i].second
            val y1 = safe[i + 1].second
            val span = h[i]
            val c1x = x0 + span / 3.0
            val c2x = x1 - span / 3.0
            val c1y = y0 + tangent[i] * span / 3.0
            val c2y = y1 - tangent[i + 1] * span / 3.0
            path.cubicTo(
                c1x.toFloat(), c1y.toFloat(),
                c2x.toFloat(), c2y.toFloat(),
                x1.toFloat(), y1.toFloat()
            )
        }
        return path
    }

    private fun renderVehicleModelPreview(
        parent: LinearLayout,
        car: WorkshopCar,
        uvOnly: Boolean = false
    ) {
        val box = card(parent, if (uvOnly) "UV Export" else "Vehicle model")
        val modelFolder = car.modelFolder
            .replace('\\', '/')
            .trim('/')
            .lowercase(Locale.ROOT)
        val modelFolderLeaf = modelFolder.substringAfterLast('/')
        val folderRoot = if (modelFolder.startsWith("vehicles/")) {
            modelFolder
        } else {
            "vehicles/$modelFolder"
        }
        fun normalPath(value: String) = value.replace('\\', '/')
            .trimStart('/')
            .lowercase(Locale.ROOT)
        fun isInVehicleFolder(path: String): Boolean {
            val candidate = normalPath(path)
            return candidate.startsWith("${folderRoot}/") ||
                candidate.contains("/${folderRoot}/")
        }

        val indexed = indexedFiles()
        val modelEntries = indexed.filter { entry ->
            isInVehicleFolder(entry.relativePath) &&
                normalPath(entry.relativePath).endsWith(".m3g")
        }.sortedBy { it.relativePath.lowercase(Locale.ROOT) }
        val fallbackModels = if (modelEntries.isNotEmpty()) modelEntries else indexed.filter {
            normalPath(it.relativePath).substringAfterLast('/') ==
                "${modelFolderLeaf}_a.m3g"
        }
        val preferredModel = fallbackModels.firstOrNull {
            normalPath(it.relativePath).substringAfterLast('/') ==
                "${modelFolderLeaf}_a.m3g"
        } ?: fallbackModels.firstOrNull {
            normalPath(it.relativePath).substringAfterLast('/').endsWith("_a.m3g")
        } ?: fallbackModels.firstOrNull()

        var selectedModel = preferredModel
        var previewRequest = 0
        val status = label(
            if (uvOnly) "Ready to generate a UV atlas." else "Looking for the selected car's exterior M3G…",
            11, muted = true
        )
        currentModelUsesUv = uvOnly
        currentModelStatus = status
        box.addView(status, wrap(top = 8))
        val preview = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            minimumHeight = dp(190)
            setBackgroundColor(android.graphics.Color.rgb(18, 22, 28))
            contentDescription = "Vehicle M3G or generated UV atlas preview"
        }
        box.addView(preview, wrap(top = 7).apply { height = dp(220) })

        fun render(useUv: Boolean) {
            currentModelUsesUv = useUv
            val modelEntry = selectedModel
            val externalModel = importedM3gBytes
            if (externalModel == null && modelEntry == null) {
                status.text = "No M3G found under ${folderRoot}. Import an M3G file or re-index the depot."
                preview.setImageDrawable(null)
                return
            }
            val token = ++previewRequest
            status.text = if (useUv) "Extracting UV coordinates and generating atlas…" else "Rendering textured M3G model…"
            preview.layoutParams = preview.layoutParams.apply {
                height = dp(if (useUv) 280 else 220)
            }
            Rr3BackgroundExecutor.execute {
                try {
                    val modelBytes = externalModel ?: readFile(modelEntry!!)
                    val modelName = importedM3gName
                        ?: modelEntry?.relativePath?.substringAfterLast('/')
                        ?: "M3G model"

                    val png = if (useUv) {
                        // 1024² is ample for the on-screen atlas and keeps peak
                        // memory and the merge step small on older Android phones.
                        NativeBridge.nativeRenderRr3M3gUvAtlas(modelBytes, 1024, 1024)
                    } else {
                        NativeBridge.nativeRenderRr3M3gPreview(modelBytes, null, 720, 480)
                    } ?: throw IllegalStateException(
                        if (useUv) "The M3G was decoded, but no UV triangles could be rasterised into an atlas."
                        else "M3G was decoded, but the 3D preview renderer could not draw its meshes."
                    )
                    val savedUvPath = if (useUv) saveUvAtlasToPictures(png, modelName) else null
                    val bitmap = BitmapFactory.decodeByteArray(png, 0, png.size)
                        ?: throw IllegalStateException("The native renderer returned an unreadable PNG.")
                    activity.runOnUiThread {
                        if (token != previewRequest) {
                            bitmap.recycle()
                            return@runOnUiThread
                        }
                        preview.setImageBitmap(bitmap)
                        status.text = if (useUv) {
                            "UV atlas saved to $savedUvPath"
                        } else {
                            "Loaded $modelName"
                        }
                    }
                } catch (error: Exception) {
                    activity.runOnUiThread {
                        if (token != previewRequest) return@runOnUiThread
                        status.text = error.message ?: "Could not render the selected vehicle model."
                        preview.setImageDrawable(null)
                    }
                }
            }
        }
        refreshCurrentModelPreview = {
            if (uvOnly) status.text = "Ready to generate a UV atlas."
            else render(false)
        }

        val controls = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        if (!uvOnly) {
            controls.addView(compactButton("3D MODEL") {
                render(false)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = dp(5) })
        }
        if (uvOnly) {
            controls.addView(compactButton("GENERATE UV ATLAS") {
                render(true)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = dp(5) })
        }
        controls.addView(compactButton("Choose M3G") {
            if (fallbackModels.isEmpty()) {
                status.text = "No M3G files are indexed under ${folderRoot}."
            } else {
                AlertDialog.Builder(activity)
                    .setTitle("Select vehicle M3G")
                    .setItems(fallbackModels.map { it.relativePath.substringAfterLast('/') }.toTypedArray()) { _, which ->
                        selectedModel = fallbackModels.getOrNull(which)
                        importedM3gBytes = null
                        importedM3gName = null
                        if (uvOnly) {
                            status.text = "Ready to generate a UV atlas."
                            preview.setImageDrawable(null)
                        } else render(false)
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        box.addView(controls, wrap(top = 8))
        box.addView(compactButton("Import M3G") {
            chooseM3gImport()
        }, wrap(top = 6))
        if (!uvOnly) render(false)
    }

    private fun renderVehicleComparison(
        parent: LinearLayout,
        a: CarSnapshot,
        b: CarSnapshot?
    ) {
        parent.removeAllViews()
        val summary = card(parent, a.car.displayName, "Vehicle ID " + a.car.id + "  ·  " + a.car.brand)
        val weight = fieldNumber(a, "weight_lb")
        val power = fieldNumber(a, "power_hp")
        if (power != null && weight != null && weight > 0.0) {
            summary.addView(
                label("Power-to-weight: " + String.format(Locale.ROOT, "%.4f hp/lb", power / weight), 12),
                wrap(top = 8)
            )
        } else {
            summary.addView(label("Power-to-weight unavailable: RR3 did not expose both numeric fields.", 11, muted = true), wrap(top = 7))
        }
        renderVehicleModelPreview(parent, a.car)
        renderPerformanceGraph(parent, a, b)
        renderTrackTimeSimulator(parent, a, b)

        val all = card(parent, "Stored vehicle fields", "Exact keys and values returned by the RR3 native reader.")
        for ((key, pair) in a.fields) {
            all.addView(label(pair.first + "  ·  " + pair.second + "   [" + key + "]", 11), wrap(top = 4))
        }
        if (b != null) {
            val compare = card(parent, "Differences against " + b.car.displayName, "Numeric deltas use B − A. Text changes are shown verbatim.")
            val keys = (a.fields.keys + b.fields.keys).distinct()
            var differences = 0
            for (key in keys) {
                val av = a.fields[key]?.second
                val bv = b.fields[key]?.second
                if (av == bv) continue
                differences++
                val an = av?.toDoubleOrNull()
                val bn = bv?.toDoubleOrNull()
                val suffix = if (an != null && bn != null) {
                    "  ·  Δ " + String.format(Locale.ROOT, "%.5f", bn - an)
                } else ""
                compare.addView(label(key + ": A=" + (av ?: "—") + "  |  B=" + (bv ?: "—") + suffix, 11), wrap(top = 4))
            }
            if (differences == 0) compare.addView(label("No differing inspected fields.", 12, muted = true), wrap(top = 6))
        }
    }

    private fun fieldNumber(snapshot: CarSnapshot, key: String, fallback: String? = null): Double? =
        (snapshot.fields[key]?.second ?: fallback?.let { snapshot.fields[it]?.second })
            ?.toDoubleOrNull()
            ?.takeIf { it.isFinite() }

    private fun speedProfile(snapshot: CarSnapshot): List<Double>? {
        val topSpeed = fieldNumber(snapshot, "top_speed_max") ?: fieldNumber(snapshot, "top_speed") ?: return null
        val limiter = fieldNumber(snapshot, "limiter") ?: fieldNumber(snapshot, "redline") ?: return null
        val shift = fieldNumber(snapshot, "shift_up") ?: limiter
        val ratios = snapshot.fields["gear_ratios"]?.second
            ?.split(',')
            ?.mapNotNull { it.trim().toDoubleOrNull()?.takeIf { value -> value.isFinite() && value > 0.0 } }
            .orEmpty()
        if (ratios.isEmpty()) return null
        return Rr3EditorLogic.speedAtGearChanges(topSpeed, limiter, shift, ratios)
    }

    private data class VehicleTimeProfile(
        val acceleration: List<Pair<Double, Double>>,
        val braking: List<Pair<Double, Double>>,
        val gearChanges: List<Pair<Double, Double>>
    )

    private data class SpeedTimeCurve(
        val points: List<Pair<Double, Double>>,
        val color: Int,
        val braking: Boolean = false,
        val markersOnly: Boolean = false
    )

    private fun vehicleTimeProfile(snapshot: CarSnapshot): VehicleTimeProfile? {
        val topSpeed = fieldNumber(snapshot, "top_speed_max") ?: fieldNumber(snapshot, "top_speed") ?: return null
        val zeroToSixty = fieldNumber(snapshot, "accel_max") ?: fieldNumber(snapshot, "accel") ?: return null
        val brakingDistance = fieldNumber(snapshot, "braking_max") ?: fieldNumber(snapshot, "braking") ?: return null
        val weight = fieldNumber(snapshot, "weight_lb") ?: return null
        val power = fieldNumber(snapshot, "power_hp") ?: return null
        val grip = fieldNumber(snapshot, "grip_max") ?: fieldNumber(snapshot, "grip") ?: return null
        val acceleration = Rr3EditorLogic.longitudinalSpeedProfile(weight, power, grip, zeroToSixty, topSpeed)
            ?: return null
        val braking = Rr3EditorLogic.brakingSpeedProfile(brakingDistance) ?: return null
        val gearChanges = speedProfile(snapshot).orEmpty().mapNotNull { speed ->
            Rr3EditorLogic.timeAtSpeed(acceleration, speed)?.let { it to speed }
        }
        return VehicleTimeProfile(acceleration, braking, gearChanges)
    }

    private fun nextPerformanceGraphColor(
        preferenceKey: String,
        palette: IntArray,
        excluded: Set<Int> = emptySet()
    ): Int {
        val preferences = activity.getSharedPreferences("rr3_tool", 0)
        val previous = preferences.getInt(preferenceKey, 0)
        val usable = palette.filter { it !in excluded }
        val candidates = usable.filter { it != previous }
        val chosen = (candidates.ifEmpty { usable.ifEmpty { palette.toList() } }).random()
        preferences.edit().putInt(preferenceKey, chosen).apply()
        return chosen
    }

    private fun renderPerformanceGraph(parent: LinearLayout, a: CarSnapshot, b: CarSnapshot?) {
        val profileA = vehicleTimeProfile(a)
        val profileB = b?.let(::vehicleTimeProfile)
        val accelerationPalette = intArrayOf(
            android.graphics.Color.rgb(0, 160, 105),
            android.graphics.Color.rgb(0, 190, 145),
            android.graphics.Color.rgb(0, 155, 205),
            android.graphics.Color.rgb(35, 125, 225),
            android.graphics.Color.rgb(55, 175, 210),
            android.graphics.Color.rgb(75, 155, 190)
        )
        val brakingPalette = intArrayOf(
            android.graphics.Color.rgb(225, 55, 45),
            android.graphics.Color.rgb(245, 85, 45),
            android.graphics.Color.rgb(255, 112, 45),
            android.graphics.Color.rgb(235, 95, 25),
            android.graphics.Color.rgb(255, 145, 55),
            android.graphics.Color.rgb(195, 65, 35)
        )
        val accelerationColorA = nextPerformanceGraphColor(
            "performance_graph_a_acceleration", accelerationPalette
        )
        val brakingColorA = nextPerformanceGraphColor(
            "performance_graph_a_braking", brakingPalette
        )
        val accelerationColorB = b?.let {
            nextPerformanceGraphColor(
                "performance_graph_b_acceleration", accelerationPalette, setOf(accelerationColorA)
            )
        }
        val brakingColorB = b?.let {
            nextPerformanceGraphColor(
                "performance_graph_b_braking", brakingPalette, setOf(brakingColorA)
            )
        }
        val graphCard = card(parent, "Performance graph · speed vs time")
        val toggles = column()
        val graphContainer = column()
        graphCard.addView(label("PLOT DATA", 10, muted = true, bold = true), wrap(top = 9))
        graphCard.addView(toggles, wrap(top = 3))
        graphCard.addView(graphContainer, wrap(top = 5))
        val selected = linkedSetOf<String>()
        if (profileA != null) selected.addAll(listOf("a_accel", "a_brake", "a_gears"))
        if (profileB != null) selected.addAll(listOf("b_accel", "b_brake", "b_gears"))

        fun render() {
            graphContainer.removeAllViews()
            val curves = mutableListOf<SpeedTimeCurve>()
            if ("a_accel" in selected) profileA?.let { curves += SpeedTimeCurve(it.acceleration, accelerationColorA) }
            if ("a_brake" in selected) profileA?.let { curves += SpeedTimeCurve(it.braking, brakingColorA, braking = true) }
            if ("a_gears" in selected) profileA?.let { curves += SpeedTimeCurve(it.gearChanges, accelerationColorA, markersOnly = true) }
            if ("b_accel" in selected) profileB?.let {
                curves += SpeedTimeCurve(it.acceleration, accelerationColorB ?: accelerationColorA)
            }
            if ("b_brake" in selected) profileB?.let {
                curves += SpeedTimeCurve(it.braking, brakingColorB ?: brakingColorA, braking = true)
            }
            if ("b_gears" in selected) profileB?.let {
                curves += SpeedTimeCurve(it.gearChanges, accelerationColorB ?: accelerationColorA, markersOnly = true)
            }
            if (curves.isEmpty()) {
                graphContainer.addView(
                    label("No complete vehicle time profile is available. Required RR3 fields include 0–60, 60–0, weight, power, grip and top speed.", 11, muted = true),
                    wrap(top = 6)
                )
            } else {
                graphContainer.addView(speedTimeGraph(curves), wrap())
            }
        }

        fun addToggle(key: String, title: String, enabled: Boolean) {
            val toggle = CheckBox(activity).apply {
                text = title
                textSize = 12f
                setTextColor(UiPalette.text)
                buttonTintList = android.content.res.ColorStateList.valueOf(UiPalette.primary)
                isChecked = key in selected
                isEnabled = enabled
                setPadding(dp(3), dp(2), dp(6), dp(2))
                setOnCheckedChangeListener { _, checked ->
                    if (checked) selected.add(key) else selected.remove(key)
                    render()
                }
            }
            toggles.addView(toggle, wrap())
        }
        addToggle("a_accel", "Vehicle A · acceleration", profileA != null)
        addToggle("a_brake", "Vehicle A · braking", profileA != null)
        addToggle("a_gears", "Vehicle A · gear-change points", profileA?.gearChanges?.isNotEmpty() == true)
        if (b != null) {
            addToggle("b_accel", "Vehicle B · acceleration", profileB != null)
            addToggle("b_brake", "Vehicle B · braking", profileB != null)
            addToggle("b_gears", "Vehicle B · gear-change points", profileB?.gearChanges?.isNotEmpty() == true)
        }
        if (profileA == null) {
            graphCard.addView(
                label("Vehicle A is missing numeric data needed to calculate its speed/time curves.", 10, muted = true),
                wrap(top = 4)
            )
        }
        if (b != null && profileB == null) {
            graphCard.addView(
                label("Vehicle B is missing numeric data needed to calculate its speed/time curves.", 10, muted = true),
                wrap(top = 4)
            )
        }
        render()
    }

    private fun speedTimeGraph(curves: List<SpeedTimeCurve>): View = object : View(activity) {
        private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = UiPalette.outline
            strokeWidth = dp(1).toFloat()
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = UiPalette.textMuted
            textSize = dp(9).toFloat()
        }
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(3).toFloat()
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }

        init {
            minimumHeight = dp(265)
            contentDescription = "Vehicle speed plotted against time for acceleration, braking and gear changes."
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val left = dp(42).toFloat()
            val right = (width - dp(12)).toFloat()
            val top = dp(24).toFloat()
            val bottom = (height - dp(38)).toFloat()
            val plotWidth = (right - left).coerceAtLeast(1f)
            val maxTime = curves.flatMap { it.points }.maxOfOrNull { it.first }?.coerceAtLeast(0.1) ?: 1.0
            val maxSpeed = curves.flatMap { it.points }.maxOfOrNull { it.second }?.coerceAtLeast(1.0) ?: 1.0
            fun x(time: Double): Float = left + (time / maxTime).toFloat().coerceIn(0f, 1f) * plotWidth
            fun y(speed: Double): Float = bottom - (speed / maxSpeed).toFloat().coerceIn(0f, 1f) * (bottom - top)

            for (step in 0..4) {
                val speed = maxSpeed * step / 4.0
                val py = y(speed)
                canvas.drawLine(left, py, right, py, gridPaint)
                canvas.drawText(String.format(Locale.ROOT, "%.0f", speed), dp(5).toFloat(), py + dp(3), textPaint)
                val seconds = maxTime * step / 4.0
                val px = x(seconds)
                canvas.drawLine(px, top, px, bottom, gridPaint)
                canvas.drawText(String.format(Locale.ROOT, "%.1f", seconds), px - dp(8), bottom + dp(15), textPaint)
            }
            canvas.drawText("SPEED (MPH)", dp(5).toFloat(), dp(13).toFloat(), textPaint)
            canvas.drawText("TIME (SECONDS)", left, height - dp(5).toFloat(), textPaint)

            for (curve in curves) {
                linePaint.color = curve.color
                markerPaint.color = curve.color
                if (curve.markersOnly) {
                    curve.points.forEach { (time, speed) ->
                        canvas.drawCircle(x(time), y(speed), dp(4).toFloat(), markerPaint)
                    }
                } else {
                    linePaint.pathEffect = if (curve.braking) {
                        DashPathEffect(floatArrayOf(dp(7).toFloat(), dp(4).toFloat()), 0f)
                    } else null
                    val points = curve.points.map { x(it.first) to y(it.second) }
                    canvas.drawPath(smoothPath(points), linePaint)
                    linePaint.pathEffect = null
                    curve.points.filterIndexed { index, _ -> index == 0 || index == curve.points.lastIndex }
                        .forEach { (time, speed) ->
                            canvas.drawCircle(x(time), y(speed), dp(3).toFloat(), markerPaint)
                        }
                }
            }
            val legendY = dp(18).toFloat()
            val accelerationLegendColor = curves.firstOrNull { !it.braking && !it.markersOnly }?.color
                ?: android.graphics.Color.rgb(0, 160, 105)
            val brakingLegendColor = curves.firstOrNull { it.braking }?.color
                ?: android.graphics.Color.rgb(245, 85, 45)
            linePaint.pathEffect = null
            linePaint.color = accelerationLegendColor
            canvas.drawLine(left, legendY, left + dp(18), legendY, linePaint)
            canvas.drawText("Acceleration", left + dp(23), legendY + dp(3), textPaint)
            linePaint.color = brakingLegendColor
            linePaint.pathEffect = DashPathEffect(floatArrayOf(dp(5).toFloat(), dp(3).toFloat()), 0f)
            canvas.drawLine(left + dp(112), legendY, left + dp(130), legendY, linePaint)
            linePaint.pathEffect = null
            canvas.drawText("Braking", left + dp(135), legendY + dp(3), textPaint)
            markerPaint.color = accelerationLegendColor
            canvas.drawCircle(left + dp(214), legendY - dp(1), dp(3).toFloat(), markerPaint)
            canvas.drawText("Gears", left + dp(221), legendY + dp(3), textPaint)
        }
    }

    private fun findTrackMapAssets(
        preset: TrackPreset,
        variant: TrackVariant,
        vehicleGripG: Double,
        vehicleTopSpeedKmh: Double
    ): TrackMapAssets? {
        if (preset.aliases.isEmpty()) return null

        fun cleanPath(value: String): String =
            value.replace('\\', '/').trim('/').lowercase(Locale.ROOT)
        val allRouteFiles = indexedFiles().filter { entry ->
            val path = cleanPath(entry.relativePath)
            Rr3TrackAssetPathRules.isTrackSplineAsset(path) ||
                Rr3TrackAssetPathRules.isTrackAiAsset(path)
        }
        val folder = cleanPath(variant.folder)
        val folderLeaf = folder.substringAfterLast('/')
        fun isInSelectedFolder(path: String): Boolean {
            val candidate = cleanPath(path)
            return candidate.startsWith("$folder/") ||
                candidate.contains("/$folder/") ||
                (folderLeaf.isNotBlank() &&
                    (candidate.substringBeforeLast('/', "").endsWith("/$folderLeaf") ||
                        candidate.substringBeforeLast('/', "") == folderLeaf))
        }

        val exactFolderFiles = allRouteFiles.filter { isInSelectedFolder(it.relativePath) }
        val identityTokens = listOf(
            variant.trackName,
            variant.assetFile.substringAfterLast('/').substringBeforeLast('.'),
            variant.time,
            variant.layout,
            variant.trackDataPath.substringAfterLast('/').removeSuffix(".bin.nct")
        ).map(::normalizedTrackKey).filter { it.length >= 4 }.distinct()
        val fallbackFiles = if (exactFolderFiles.isNotEmpty()) exactFolderFiles else {
            allRouteFiles.filter { entry ->
                val key = normalizedTrackKey(entry.relativePath)
                identityTokens.any { key.contains(it) }
            }
        }
        if (fallbackFiles.isEmpty()) return null

        val splineEntries = fallbackFiles.filter {
            Rr3TrackAssetPathRules.isTrackSplineAsset(cleanPath(it.relativePath))
        }
        val aiEntries = fallbackFiles.filter {
            Rr3TrackAssetPathRules.isTrackAiAsset(cleanPath(it.relativePath))
        }
        if (splineEntries.isEmpty()) return null

        data class Candidate(
            val route: TrackRoutePath,
            val metadata: TrackAiMetadata?,
            val title: String,
            val score: Int
        )

        val nameKey = normalizedTrackKey(variant.trackName)
        val timeKey = normalizedTrackKey(variant.time)
        val layoutKey = normalizedTrackKey(variant.layout)
        val candidates = splineEntries.mapNotNull { splineEntry ->
            val rawSpline = runCatching { readFile(splineEntry) }.getOrNull()
                ?: return@mapNotNull null
            val splinePath = cleanPath(splineEntry.relativePath)

            fun parseStoredSpline(bytes: ByteArray, assetName: String): TrackRoutePath? {
                // RR3 normally unwraps .bin assets by extension. Spa's route
                // is named spa.spline, but may still contain a .bin frame.
                // Probe the original name and a synthetic .bin alias; the
                // native reader validates the frame header before accepting it.
                val unwrapNames = linkedSetOf(
                    assetName,
                    "$assetName.bin",
                    "$assetName.z",
                    assetName.removeSuffix(".spline") + ".bin",
                    assetName.removeSuffix(".spline") + ".z"
                )
                for (name in unwrapNames) {
                    val unwrapped = NativeBridge.nativeUnwrapRr3Asset(name, bytes)
                    if (unwrapped != null) {
                        val route = runCatching {
                            Rr3TrackRouteParser.parseSpline(unwrapped)
                        }.getOrNull()
                        if (route != null) return route
                    }
                }
                return runCatching { Rr3TrackRouteParser.parseSpline(bytes) }.getOrNull()
            }

            // RR3 route assets can be raw, NCT-transformed, or wrapped in an
            // inner .bin container even when their visible name is .spline.
            val transformedSpline =
                NativeBridge.nativeTransformRr3Data(rawSpline.copyOf())
            val parsed = parseStoredSpline(rawSpline, splinePath)
                ?: transformedSpline?.let { transformed ->
                    parseStoredSpline(transformed, splinePath.removeSuffix(".nct"))
                }
                ?: return@mapNotNull null

            val splineStem = Rr3TrackAssetPathRules.trackRouteAssetStem(
                cleanPath(splineEntry.relativePath)
            ) ?: return@mapNotNull null
            val splineParent = splineStem.substringBeforeLast('/', "")
            val pairedAi = aiEntries.firstOrNull { aiEntry ->
                Rr3TrackAssetPathRules.trackRouteAssetStem(cleanPath(aiEntry.relativePath)) == splineStem
            } ?: aiEntries.firstOrNull { aiEntry ->
                Rr3TrackAssetPathRules.trackRouteAssetStem(cleanPath(aiEntry.relativePath))
                    ?.substringBeforeLast('/', "") == splineParent
            }
            val metadata = pairedAi?.let { aiEntry ->
                runCatching {
                    val rawAi = readFile(aiEntry)
                    val aiPath = cleanPath(aiEntry.relativePath).removeSuffix(".nct")
                    val aiCandidates = listOfNotNull(
                        rawAi,
                        NativeBridge.nativeTransformRr3Data(rawAi.copyOf())
                    )
                    var parsedMetadata: TrackAiMetadata? = null
                    loop@ for (candidate in aiCandidates) {
                        val unwrapNames = linkedSetOf(
                            aiPath,
                            "$aiPath.bin",
                            "$aiPath.z",
                            aiPath.removeSuffix(".rr_ai") + ".bin",
                            aiPath.removeSuffix(".rr_ai") + ".z"
                        )
                        val payloads = ArrayList<ByteArray>(unwrapNames.size + 1)
                        payloads += candidate
                        for (name in unwrapNames) {
                            NativeBridge.nativeUnwrapRr3Asset(name, candidate)?.let {
                                payloads += it
                            }
                        }
                        for (payload in payloads) {
                            val decoded = NativeBridge.nativeDecodeRr3TrackAi(payload)
                                ?: continue
                            parsedMetadata = Rr3TrackRouteParser.parseAiMetadata(decoded)
                            if (parsedMetadata != null) break@loop
                        }
                    }
                    parsedMetadata
                }.getOrNull()
            }

            var score = if (exactFolderFiles.isNotEmpty() &&
                isInSelectedFolder(splineEntry.relativePath)
            ) 100 else 0
            val pathKey = normalizedTrackKey(splineEntry.relativePath)
            if (nameKey.length >= 4 && pathKey.contains(nameKey)) score += 45
            if (timeKey.length >= 4 && pathKey.contains(timeKey)) score += 35
            if (layoutKey.length >= 4 && pathKey.contains(layoutKey)) score += 30
            if (metadata != null) {
                val metadataKey = normalizedTrackKey(metadata.trackName)
                if (metadataKey == nameKey) score += 120
                else if (nameKey.length >= 4 && metadataKey.contains(nameKey)) score += 70
                if (timeKey.length >= 4 && metadataKey.contains(timeKey)) score += 25
            }
            Candidate(parsed, metadata, variant.label, score)
        }
        val selected = candidates.maxWithOrNull(
            compareBy<Candidate>({ it.score }, { it.route.points.size })
        ) ?: return null
        val estimatedRoute = Rr3TrackRouteParser.estimateCorneringSpeeds(
            selected.route, vehicleGripG, vehicleTopSpeedKmh
        ) ?: return null
        return TrackMapAssets(selected.title, estimatedRoute, selected.metadata)
    }

    private inner class TrackRouteOverlayView : View(activity) {
        var routePoints: List<TrackRoutePoint> = emptyList()
            set(value) {
                field = value
                activePointIndex = -1
                invalidate()
            }
        var speedTopSpeedKmh: Double = 300.0
            set(value) {
                field = value.coerceAtLeast(1.0)
                invalidate()
            }
        var activePointIndex: Int = -1
            set(value) {
                field = value
                invalidate()
            }
        var vehicleBPointIndex: Int = -1
            set(value) {
                field = value
                invalidate()
            }
        var sectorBoundaryDistances: List<Double> = emptyList()
            set(value) {
                field = value.filter { it.isFinite() }.sorted()
                invalidate()
            }
        private var sectorCalloutNumber: Int = 0
        private var sectorCalloutDistance: Double = 0.0
        private var sectorCalloutValue: String? = null
        private var sectorCalloutAlpha = 0f
        private var sectorTextCrossfade = 1f
        private var sectorBraceOpenFraction = 1f
        private var sectorCalloutAnimator: ValueAnimator? = null
        private var sectorBraceAnimator: ValueAnimator? = null
        private var sectorCalloutAnimationToken = 0

        private fun animateSectorValue(from: Float, to: Float, durationMs: Long, onEnd: (() -> Unit)? = null) {
            val token = ++sectorCalloutAnimationToken
            sectorCalloutAnimator?.cancel()
            sectorCalloutAnimator = ValueAnimator.ofFloat(from, to).apply {
                duration = durationMs
                addUpdateListener {
                    sectorCalloutAlpha = it.animatedValue as Float
                    invalidate()
                }
                if (onEnd != null) {
                    addListener(object : android.animation.AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: android.animation.Animator) {
                            if (token == sectorCalloutAnimationToken) onEnd()
                        }
                    })
                }
                start()
            }
        }

        private fun animateSectorBrace(from: Float, to: Float, durationMs: Long, onEnd: (() -> Unit)? = null) {
            val token = sectorCalloutAnimationToken
            sectorBraceAnimator?.cancel()
            sectorBraceAnimator = ValueAnimator.ofFloat(from, to).apply {
                duration = durationMs
                addUpdateListener {
                    sectorBraceOpenFraction = it.animatedValue as Float
                    invalidate()
                }
                if (onEnd != null) {
                    addListener(object : android.animation.AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: android.animation.Animator) {
                            if (token == sectorCalloutAnimationToken) onEnd()
                        }
                    })
                }
                start()
            }
        }

        fun showSectorCallout(number: Int, distanceMeters: Double) {
            sectorCalloutNumber = number.coerceIn(1, 3)
            sectorCalloutDistance = distanceMeters
            sectorCalloutValue = null
            sectorTextCrossfade = 1f
            sectorBraceOpenFraction = 1f
            sectorBraceAnimator?.cancel()
            sectorCalloutAlpha = 0f
            animateSectorValue(0f, 1f, 540L)
        }

        fun setSectorCalloutTime(value: String) {
            if (sectorCalloutNumber <= 0) return
            val token = ++sectorCalloutAnimationToken
            sectorCalloutAnimator?.cancel()
            sectorBraceAnimator?.cancel()
            // Close the brace first. Change the label only once it has folded
            // into its centre, then reopen around the completed sector time.
            animateSectorBrace(sectorBraceOpenFraction, 0.04f, 600L) {
                if (token != sectorCalloutAnimationToken) return@animateSectorBrace
                sectorCalloutValue = value
                sectorTextCrossfade = 0f
                animateSectorBrace(0.04f, 1f, 700L)
                val textAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 600L
                    addUpdateListener {
                        sectorTextCrossfade = it.animatedValue as Float
                        invalidate()
                    }
                }
                textAnimator.start()
            }
        }

        fun hideSectorCallout() {
            if (sectorCalloutNumber <= 0) return
            sectorBraceAnimator?.cancel()
            val startAlpha = sectorCalloutAlpha
            animateSectorValue(startAlpha, 0f, 1_300L) {
                sectorCalloutNumber = 0
                sectorCalloutValue = null
                sectorTextCrossfade = 1f
                sectorBraceOpenFraction = 1f
                invalidate()
            }
        }

        fun clearSectorCallout() {
            sectorCalloutAnimationToken++
            sectorCalloutAnimator?.cancel()
            sectorBraceAnimator?.cancel()
            sectorCalloutAnimator = null
            sectorBraceAnimator = null
            sectorCalloutNumber = 0
            sectorCalloutValue = null
            sectorCalloutAlpha = 0f
            sectorTextCrossfade = 1f
            sectorBraceOpenFraction = 1f
            invalidate()
        }

        private val routePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(4).toFloat()
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val startPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.rgb(25, 145, 82)
            style = Paint.Style.FILL
        }
        private val playbackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            style = Paint.Style.FILL
            setShadowLayer(dp(4).toFloat(), 0f, 0f, android.graphics.Color.BLACK)
        }
        private val playbackRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.rgb(0, 165, 255)
            style = Paint.Style.STROKE
            strokeWidth = dp(2).toFloat()
        }
        private val vehicleBPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.rgb(255, 55, 65)
            style = Paint.Style.FILL
        }
        private val vehicleBOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = dp(2).toFloat()
        }
        private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            textSize = dp(10).toFloat()
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setShadowLayer(dp(3).toFloat(), 0f, 0f, android.graphics.Color.BLACK)
        }
        private val sectorTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.rgb(190, 195, 202)
            style = Paint.Style.STROKE
            strokeWidth = dp(1).toFloat()
            strokeCap = Paint.Cap.SQUARE
        }
        private val sectorTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            textSize = dp(9).toFloat()
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
            setShadowLayer(dp(3).toFloat(), 0f, dp(1).toFloat(), android.graphics.Color.BLACK)
        }
        private val sectorBraceGlyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.rgb(190, 195, 202)
            style = Paint.Style.STROKE
            strokeWidth = dp(1).toFloat()
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            setShadowLayer(dp(1).toFloat(), 0f, dp(1).toFloat(), android.graphics.Color.BLACK)
        }

        init {
            // Standalone map: render only the selected AI spline, no minimap layer.
            setBackgroundColor(android.graphics.Color.rgb(42, 44, 48))
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val points = routePoints
            if (points.size < 2 || width <= 0 || height <= 0) {
                canvas.drawText("AI route unavailable", dp(12).toFloat(), dp(22).toFloat(), labelPaint)
                return
            }

            val minX = points.minOf { it.xMeters }
            val maxX = points.maxOf { it.xMeters }
            val minZ = points.minOf { it.zMeters }
            val maxZ = points.maxOf { it.zMeters }
            val spanX = (maxX - minX).coerceAtLeast(1.0).toFloat()
            val spanZ = (maxZ - minZ).coerceAtLeast(1.0).toFloat()
            // Reserve a clear outer band for sector callouts, keeping them outside the circuit.
            val padding = dp(44).toFloat()
            val scale = minOf(
                (width - padding * 2f) / spanX,
                (height - padding * 2f) / spanZ
            )
            val left = (width - spanX * scale) * 0.5f
            val top = (height - spanZ * scale) * 0.5f
            // Rotate the map 180 degrees without changing spline point order
            // or the simulated lap's travel direction.
            fun sx(p: TrackRoutePoint) = left + (maxX - p.xMeters).toFloat() * scale
            fun sy(p: TrackRoutePoint) = top + (maxZ - p.zMeters).toFloat() * scale
            fun pointAtDistance(distanceMeters: Double): TrackRoutePoint {
                val target = distanceMeters.coerceIn(
                    points.first().distanceMeters, points.last().distanceMeters
                )
                val upper = points.indexOfFirst { it.distanceMeters >= target }
                    .let { if (it < 1) 1 else it.coerceAtMost(points.lastIndex) }
                val before = points[upper - 1]
                val after = points[upper]
                val span = after.distanceMeters - before.distanceMeters
                val fraction = if (span > 1e-9) {
                    ((target - before.distanceMeters) / span).coerceIn(0.0, 1.0)
                } else 0.0
                return TrackRoutePoint(
                    xMeters = before.xMeters + (after.xMeters - before.xMeters) * fraction,
                    zMeters = before.zMeters + (after.zMeters - before.zMeters) * fraction,
                    distanceMeters = target,
                    estimatedSpeedKmh = before.estimatedSpeedKmh +
                        (after.estimatedSpeedKmh - before.estimatedSpeedKmh) * fraction
                )
            }

            // Smooth speed scale relative to this vehicle's maximum KPH.
            // Below 0.27× is blood red; 0.27–0.48× transitions to red;
            // 0.48–0.63× transitions to yellow; then transitions to green at max speed.
            val bloodRed = android.graphics.Color.rgb(112, 0, 18)
            val red = android.graphics.Color.rgb(235, 45, 45)
            val yellow = android.graphics.Color.rgb(255, 220, 0)
            val green = android.graphics.Color.rgb(35, 190, 85)
            fun blend(from: Int, to: Int, fraction: Double): Int {
                val t = fraction.coerceIn(0.0, 1.0).toFloat()
                return android.graphics.Color.rgb(
                    (android.graphics.Color.red(from) +
                        (android.graphics.Color.red(to) - android.graphics.Color.red(from)) * t).toInt(),
                    (android.graphics.Color.green(from) +
                        (android.graphics.Color.green(to) - android.graphics.Color.green(from)) * t).toInt(),
                    (android.graphics.Color.blue(from) +
                        (android.graphics.Color.blue(to) - android.graphics.Color.blue(from)) * t).toInt()
                )
            }
            fun colour(speed: Double): Int {
                val relativeSpeed = (speed / speedTopSpeedKmh.coerceAtLeast(1.0)).coerceIn(0.0, 1.0)
                return when {
                    relativeSpeed < 0.27 -> bloodRed
                    relativeSpeed < 0.48 -> blend(bloodRed, red, (relativeSpeed - 0.27) / (0.48 - 0.27))
                    relativeSpeed < 0.63 -> blend(red, yellow, (relativeSpeed - 0.48) / (0.63 - 0.48))
                    else -> blend(yellow, green, (relativeSpeed - 0.63) / (1.0 - 0.63))
                }
            }

            // The unvisited route stays visible in white. Reveal its speed
            // colouring progressively only after the playback dot passes it.
            routePaint.strokeWidth = dp(3).toFloat()
            routePaint.color = android.graphics.Color.WHITE
            routePaint.alpha = 255
            for (index in 0 until points.lastIndex) {
                val a = points[index]
                val b = points[index + 1]
                canvas.drawLine(sx(a), sy(a), sx(b), sy(b), routePaint)
            }
            val passedPointLimit = activePointIndex.coerceIn(0, points.lastIndex)
            routePaint.alpha = 235
            for (index in 0 until passedPointLimit) {
                val a = points[index]
                val b = points[index + 1]
                routePaint.color = colour((a.estimatedSpeedKmh + b.estimatedSpeedKmh) * 0.5)
                canvas.drawLine(sx(a), sy(a), sx(b), sy(b), routePaint)
            }
            // Sector boundaries are deliberately neutral annotations: they
            // never tint or overwrite the speed-coloured route underneath.
            val tickHalf = dp(5).toFloat()
            sectorBoundaryDistances.forEachIndexed { boundaryIndex, distance ->
                val anchor = pointAtDistance(distance)
                val before = pointAtDistance(distance - 2.0)
                val after = pointAtDistance(distance + 2.0)
                val ax = sx(anchor)
                val ay = sy(anchor)
                val dx = sx(after) - sx(before)
                val dy = sy(after) - sy(before)
                val magnitude = kotlin.math.hypot(dx.toDouble(), dy.toDouble())
                    .toFloat().coerceAtLeast(0.001f)
                val px = -dy / magnitude
                val py = dx / magnitude
                canvas.drawLine(
                    ax - px * tickHalf, ay - py * tickHalf,
                    ax + px * tickHalf, ay + py * tickHalf, sectorTickPaint
                )
                sectorTextPaint.textSize = dp(8).toFloat()
                sectorTextPaint.alpha = 210
                val tag = "S${boundaryIndex + 1}"
                canvas.drawText(tag, ax + dp(8), ay - dp(7), sectorTextPaint)
            }

            if (sectorCalloutNumber > 0 && sectorCalloutAlpha > 0.005f) {
                val anchor = pointAtDistance(sectorCalloutDistance)
                val anchorX = sx(anchor)
                val anchorY = sy(anchor)
                val currentText = sectorCalloutValue ?: "SECTOR ${sectorCalloutNumber}"
                sectorTextPaint.textSize = dp(9).toFloat()

                val trackLeft = left
                val trackRight = left + spanX * scale
                val trackTop = top
                val trackBottom = top + spanZ * scale
                val edgeDistances = listOf(
                    anchorY - trackTop,
                    trackBottom - anchorY,
                    anchorX - trackLeft,
                    trackRight - anchorX
                )
                val nearestEdge = edgeDistances.indices.minByOrNull { edgeDistances[it] } ?: 0
                val alongEdgeMargin = dp(48).toFloat()
                fun clampAlongEdge(value: Float, minimum: Float, maximum: Float): Float {
                    val low = minimum + alongEdgeMargin
                    val high = maximum - alongEdgeMargin
                    return if (low <= high) value.coerceIn(low, high)
                    else (minimum + maximum) * 0.5f
                }

                val centerX: Float
                val centerY: Float
                val braceRotation: Float
                val braceX: Float
                val braceY: Float
                val textBaselineOffset = dp(4).toFloat()
                val fontMetrics = sectorTextPaint.fontMetrics
                val labelWidth = sectorTextPaint.measureText(currentText).coerceAtLeast(dp(10).toFloat())
                val labelHeight = (fontMetrics.descent - fontMetrics.ascent).coerceAtLeast(dp(8).toFloat())
                val labelCenterOffsetY = textBaselineOffset + (fontMetrics.ascent + fontMetrics.descent) * 0.5f
                val labelCenterY: Float
                val braceGap = dp(5).toFloat()
                when (nearestEdge) {
                    0 -> {
                        centerX = clampAlongEdge(anchorX, trackLeft, trackRight)
                        centerY = trackTop - dp(19).toFloat()
                        // The brace's narrow centre points inward, towards the track.
                        braceRotation = -90f
                        labelCenterY = centerY + labelCenterOffsetY
                        braceX = centerX
                        braceY = labelCenterY + labelHeight * 0.5f + braceGap
                    }
                    1 -> {
                        centerX = clampAlongEdge(anchorX, trackLeft, trackRight)
                        centerY = trackBottom + dp(19).toFloat()
                        braceRotation = 90f
                        labelCenterY = centerY + labelCenterOffsetY
                        braceX = centerX
                        braceY = labelCenterY - labelHeight * 0.5f - braceGap
                    }
                    2 -> {
                        centerX = trackLeft - dp(22).toFloat() - labelWidth * 0.5f
                        centerY = clampAlongEdge(anchorY, trackTop, trackBottom)
                        braceRotation = 180f
                        labelCenterY = centerY + labelCenterOffsetY
                        braceX = trackLeft - braceGap
                        braceY = labelCenterY
                    }
                    else -> {
                        centerX = trackRight + dp(22).toFloat() + labelWidth * 0.5f
                        centerY = clampAlongEdge(anchorY, trackTop, trackBottom)
                        braceRotation = 0f
                        labelCenterY = centerY + labelCenterOffsetY
                        braceX = trackRight + braceGap
                        braceY = labelCenterY
                    }
                }

                val visibilityAlpha = (255f * sectorCalloutAlpha).toInt().coerceIn(0, 255)
                val oldTextAlpha = sectorTextPaint.alpha
                val oldBraceAlpha = sectorBraceGlyphPaint.alpha
                val oldBraceStrokeWidth = sectorBraceGlyphPaint.strokeWidth
                val openFraction = sectorBraceOpenFraction.coerceIn(0.04f, 1f)
                sectorTextPaint.alpha =
                    (visibilityAlpha * sectorTextCrossfade).toInt().coerceIn(0, 255)
                sectorBraceGlyphPaint.alpha = visibilityAlpha
                sectorBraceGlyphPaint.strokeWidth = dp(1).toFloat() * openFraction

                // Draw a fine outlined curly brace sized from the actual label.
                // The long axis follows the label width on horizontal edges and
                // its text height on vertical edges, so the brace never crosses
                // a longer timing string.
                val braceSpan = if (nearestEdge == 0 || nearestEdge == 1) {
                    labelWidth + dp(8).toFloat()
                } else {
                    labelHeight + dp(8).toFloat()
                }.coerceIn(dp(14).toFloat(), dp(100).toFloat()) * openFraction
                val halfSpan = braceSpan * 0.5f
                val halfWidth = dp(4).toFloat() * openFraction
                val bracePath = Path().apply {
                    moveTo(halfWidth, -halfSpan)
                    cubicTo(-halfWidth, -halfSpan, -halfWidth, -halfSpan * 0.72f, -halfWidth, -halfSpan * 0.56f)
                    cubicTo(-halfWidth, -halfSpan * 0.36f, -halfWidth * 0.25f, -halfSpan * 0.18f, -halfWidth, 0f)
                    cubicTo(-halfWidth * 0.25f, halfSpan * 0.18f, -halfWidth, halfSpan * 0.36f, -halfWidth, halfSpan * 0.56f)
                    cubicTo(-halfWidth, halfSpan * 0.72f, -halfWidth, halfSpan, halfWidth, halfSpan)
                }

                canvas.save()
                canvas.drawText(currentText, centerX, centerY + textBaselineOffset, sectorTextPaint)
                canvas.restore()

                canvas.save()
                canvas.translate(braceX, braceY)
                canvas.rotate(braceRotation)
                canvas.drawPath(bracePath, sectorBraceGlyphPaint)
                canvas.restore()

                sectorTextPaint.alpha = oldTextAlpha
                sectorBraceGlyphPaint.alpha = oldBraceAlpha
                sectorBraceGlyphPaint.strokeWidth = oldBraceStrokeWidth
            }
            val first = points.first()
            canvas.drawCircle(sx(first), sy(first), dp(5).toFloat(), startPaint)
            canvas.drawText("START", sx(first) + dp(7), sy(first) - dp(7), labelPaint)

            val active = points.getOrNull(activePointIndex)
            if (active != null) {
                canvas.drawCircle(sx(active), sy(active), dp(8).toFloat(), playbackRingPaint)
                canvas.drawCircle(sx(active), sy(active), dp(4).toFloat(), playbackPaint)
            }
            val vehicleB = points.getOrNull(vehicleBPointIndex)
            if (vehicleB != null) {
                canvas.drawCircle(sx(vehicleB), sy(vehicleB), dp(7).toFloat(), vehicleBOutlinePaint)
                canvas.drawCircle(sx(vehicleB), sy(vehicleB), dp(5).toFloat(), vehicleBPaint)
            }
        }
    }

    private inner class TrackGForceMeterView : View(activity) {
        var longitudinalG: Double = 0.0
            set(value) {
                field = value.takeIf { it.isFinite() } ?: 0.0
                invalidate()
            }
        var lateralG: Double = 0.0
            set(value) {
                field = value.takeIf { it.isFinite() } ?: 0.0
                invalidate()
            }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = UiPalette.outline
            style = Paint.Style.STROKE
            strokeWidth = dp(1).toFloat()
        }
        private val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = UiPalette.textMuted
            alpha = 150
            strokeWidth = dp(1).toFloat()
        }
        private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.rgb(0, 180, 255)
            style = Paint.Style.FILL
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = UiPalette.textMuted
            textSize = dp(8).toFloat()
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        init {
            minimumWidth = dp(136)
            minimumHeight = dp(136)
        }
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val desired = dp(148)
            val width = resolveSize(desired, widthMeasureSpec)
            val height = resolveSize(desired, heightMeasureSpec)
            setMeasuredDimension(width, height)
        }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f + dp(1)
            val radius = minOf(width, height) * 0.30f
            canvas.drawCircle(cx, cy, radius, ringPaint)
            canvas.drawCircle(cx, cy, radius * 0.5f, ringPaint)
            canvas.drawLine(cx - radius, cy, cx + radius, cy, axisPaint)
            canvas.drawLine(cx, cy - radius, cx, cy + radius, axisPaint)
            canvas.drawCircle(cx, cy, dp(2).toFloat(), axisPaint)
            canvas.drawText("FORWARD +G", cx - textPaint.measureText("FORWARD +G") / 2f, dp(10).toFloat(), textPaint)
            canvas.drawText("BACK −G", cx - textPaint.measureText("BACK −G") / 2f, height - dp(3).toFloat(), textPaint)
            canvas.drawText("LEFT", dp(2).toFloat(), cy + dp(3).toFloat(), textPaint)
            canvas.drawText("RIGHT", width - dp(30).toFloat(), cy + dp(3).toFloat(), textPaint)
            // The full vector magnitude reaches the edge at 8 G.
            val magnitude = kotlin.math.hypot(longitudinalG, lateralG)
            val limitScale = if (magnitude > 8.0) 8.0 / magnitude else 1.0
            val x = cx + (lateralG * limitScale / 8.0).toFloat() * radius
            val y = cy - (longitudinalG * limitScale / 8.0).toFloat() * radius
            canvas.drawCircle(x, y, dp(5).toFloat(), markerPaint)
            canvas.drawCircle(x, y, dp(5).toFloat(), ringPaint)
        }
    }

    private inner class TrackTelemetryGraphView : View(activity) {
        var samples: List<TrackTelemetrySample> = emptyList()
            set(value) {
                field = value
                invalidate()
                requestLayout()
            }
        var metrics: List<String> = listOf("Speed")
            set(value) {
                field = value.distinct().ifEmpty { listOf("Speed") }
                invalidate()
                requestLayout()
            }
        var currentTimeSeconds: Double = 0.0
            set(value) {
                field = value.takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0
                invalidate()
            }
        private var zoom = 1.0
        private var lastTouchX = 0f
        private var lastTouchY = 0f
        private var horizontalDrag = false
        private val lineColors = listOf(
            android.graphics.Color.rgb(0, 190, 255),
            android.graphics.Color.rgb(255, 153, 45),
            android.graphics.Color.rgb(0, 225, 120),
            android.graphics.Color.rgb(190, 110, 255),
            android.graphics.Color.rgb(255, 90, 150)
        )
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2).toFloat()
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = UiPalette.outline
            strokeWidth = dp(1).toFloat()
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = UiPalette.textMuted
            textSize = dp(9).toFloat()
        }
        fun zoomIn() {
            zoom = (zoom * 1.35).coerceAtMost(6.0)
            invalidate()
        }
        fun zoomOut() {
            zoom = (zoom / 1.35).coerceAtLeast(0.5)
            invalidate()
        }
        fun resetZoom() {
            zoom = 1.0
            invalidate()
        }
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val desiredHeight = dp(235)
            setMeasuredDimension(
                resolveSize(suggestedMinimumWidth, widthMeasureSpec),
                resolveSize(desiredHeight, heightMeasureSpec)
            )
        }
        override fun onTouchEvent(event: MotionEvent): Boolean {
            // Live telemetry follows playback; leave touch handling to the page ScrollView.
            return false
        }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val data = samples
            if (data.size < 2) {
                canvas.drawText("No live telemetry yet — start the replay.", dp(8).toFloat(), dp(20).toFloat(), textPaint)
                return
            }
            val now = currentTimeSeconds
            val windowSeconds = (10.0 / zoom).coerceIn(1.5, 20.0)
            val startTime = (now - windowSeconds).coerceAtLeast(0.0)
            val endTime = now.coerceAtLeast(startTime + 0.05)
            val visible = data.withIndex().filter { (_, sample) ->
                sample.elapsedSeconds >= startTime && sample.elapsedSeconds <= endTime
            }
            if (visible.size < 2) {
                canvas.drawText("Waiting for more live samples…", dp(8).toFloat(), dp(20).toFloat(), textPaint)
                return
            }
            val plotLeft = dp(43).toFloat()
            val plotRight = (width - dp(8)).toFloat()
            val plotTop = dp(49).toFloat()
            val plotBottom = height - dp(23).toFloat()
            val plotWidth = (plotRight - plotLeft).coerceAtLeast(1f)
            val plotHeight = (plotBottom - plotTop).coerceAtLeast(1f)
            for (step in 0..2) {
                val y = plotTop + plotHeight * step / 2f
                canvas.drawLine(plotLeft, y, plotRight, y, gridPaint)
            }
            val latest = data.lastOrNull { it.elapsedSeconds <= now } ?: data.first()
            metrics.forEachIndexed { metricIndex, metric ->
                val current = when (metric) {
                    "Speed" -> latest.speedKmh
                    "Brake" -> latest.brakeFraction * 100.0
                    "Throttle" -> latest.throttleFraction * 100.0
                    "Gear" -> latest.gear.toDouble()
                    else -> latest.rpm
                }
                val unit = when (metric) {
                    "Speed" -> "km/h"
                    "Brake", "Throttle" -> "%"
                    "Gear" -> "gear"
                    else -> "rpm"
                }
                val valueText = if (metric == "Gear") current.toInt().toString()
                    else String.format(Locale.ROOT, "%.0f", current)
                val legend = "$metric $valueText $unit"
                textPaint.color = lineColors[metricIndex % lineColors.size]
                val legendX = if (metricIndex % 2 == 0) dp(5).toFloat() else width * 0.52f
                val legendY = dp(12 + (metricIndex / 2) * 12).toFloat()
                canvas.drawText(legend, legendX, legendY, textPaint)
                val values = visible.map { (_, sample) ->
                    when (metric) {
                        "Speed" -> sample.speedKmh
                        "Brake" -> sample.brakeFraction * 100.0
                        "Throttle" -> sample.throttleFraction * 100.0
                        "Gear" -> sample.gear.toDouble()
                        else -> sample.rpm
                    }
                }
                val minValue = if (metric == "Brake" || metric == "Throttle") 0.0
                    else values.minOrNull() ?: 0.0
                val maxValue = (if (metric == "Brake" || metric == "Throttle") 100.0
                    else values.maxOrNull() ?: 1.0).coerceAtLeast(minValue + 1e-6)
                val path = Path()
                values.forEachIndexed { index, value ->
                    val sample = visible[index].value
                    val xFraction = ((sample.elapsedSeconds - startTime) / (endTime - startTime))
                        .coerceIn(0.0, 1.0)
                    val yFraction = ((value - minValue) / (maxValue - minValue)).coerceIn(0.0, 1.0)
                    val x = plotLeft + plotWidth * xFraction.toFloat()
                    val y = plotBottom - plotHeight * yFraction.toFloat()
                    if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                linePaint.color = lineColors[metricIndex % lineColors.size]
                canvas.drawPath(path, linePaint)
            }
            textPaint.color = UiPalette.textMuted
            val leftLabel = String.format(Locale.ROOT, "%.1f s", startTime)
            val rightLabel = String.format(Locale.ROOT, "%.1f s", now)
            canvas.drawText(leftLabel, plotLeft, height - dp(5).toFloat(), textPaint)
            canvas.drawText(rightLabel, plotRight - textPaint.measureText(rightLabel), height - dp(5).toFloat(), textPaint)
        }
    }

    private inner class TrackTelemetryBarView(private val barColor: Int) : View(activity) {
        var fraction: Double = 0.0
            set(value) {
                field = value.coerceIn(0.0, 1.0)
                invalidate()
            }
        private val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = UiPalette.surfaceRaised
            style = Paint.Style.FILL
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = barColor
            style = Paint.Style.FILL
        }
        init {
            minimumHeight = dp(11)
        }
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val desiredHeight = dp(12)
            val measuredHeight = resolveSize(desiredHeight, heightMeasureSpec)
            setMeasuredDimension(resolveSize(suggestedMinimumWidth, widthMeasureSpec), measuredHeight)
        }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val radius = height / 2f
            canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), radius, radius, backgroundPaint)
            val fillWidth = width * fraction.toFloat()
            if (fillWidth > 0f) {
                canvas.drawRoundRect(0f, 0f, fillWidth, height.toFloat(), radius, radius, fillPaint)
            }
        }
    }

    private fun renderTrackTimeSimulator(parent: LinearLayout, a: CarSnapshot, b: CarSnapshot?) {
        var presets = mutableListOf(
            TrackPreset("Mount Panorama", 6.213, listOf("bathurst", "mount_panorama")),
            TrackPreset("Spa-Francorchamps", 7.004, listOf("spa")),
            TrackPreset("Suzuka", 5.807, listOf("suzuka")),
            TrackPreset("Silverstone GP", 5.891, listOf("silverstone")),
            TrackPreset("Monza", 5.793, listOf("monza")),
            TrackPreset("Monaco", 3.337, listOf("monaco")),
            TrackPreset("Melbourne GP", 5.278, listOf("melbourne", "albert_park")),
            TrackPreset("Le Mans", 13.626, listOf("lemans", "le_mans")),
            TrackPreset("Custom distance", 5.000, emptyList())
        )
        val box = card(
            parent,
            "Track-time simulator",
            "An idealised acceleration → braking → cruise integral. It uses each car's calibrated power/weight/grip curve and stored 60–0 distance. Corner speed and telemetry are modelled estimates, not recorded RR3 telemetry."
        )
        val trackSpinner = Spinner(activity)
        val trackAdapter = ArrayAdapter(
            activity,
            android.R.layout.simple_spinner_item,
            presets.map { it.name }
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        trackSpinner.adapter = trackAdapter
        var refreshTrackCatalogAction: (() -> Unit)? = null
        box.addView(label("CIRCUIT", 10, muted = true, bold = true), wrap(top = 9))
        val trackControls = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        trackControls.addView(trackSpinner, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ).apply { marginEnd = dp(6) })
        trackControls.addView(compactButton("Scan tracks") {
            refreshTrackCatalogAction?.invoke()
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        box.addView(trackControls, wrap(top = 3))
        val distanceInput = input("Track length in kilometres", "6.213")
        distanceInput.inputType = android.text.InputType.TYPE_CLASS_NUMBER or
            android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
        box.addView(label("TRACK LENGTH (KM)", 10, muted = true, bold = true), wrap(top = 8))
        box.addView(distanceInput, wrap(top = 3))
        val cornerLabel = label("Effective corner speed: 65% of maximum", 11, muted = true)
        box.addView(cornerLabel, wrap(top = 8))
        val cornerSeek = SeekBar(activity).apply {
            max = 60
            progress = 40
        }
        box.addView(cornerSeek, wrap(top = 2))

        box.addView(label("TRACK MAP CARD", 10, muted = true, bold = true), wrap(top = 11))
        val variantSpinner = Spinner(activity)
        val variantAdapter = ArrayAdapter(activity, android.R.layout.simple_spinner_item, mutableListOf<String>())
            .apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        variantSpinner.adapter = variantAdapter
        box.addView(label("TIME PERIOD / TRACK LAYOUT", 10, muted = true, bold = true), wrap(top = 8))
        var refreshLayoutsAction: (() -> Unit)? = null
        val variantControls = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        variantControls.addView(variantSpinner, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ).apply { marginEnd = dp(6) })
        variantControls.addView(compactButton("Refresh") {
            refreshLayoutsAction?.invoke()
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        box.addView(variantControls, wrap(top = 3))

        val mapModeButton = compactButton("MAP") { }
        val graphModeButton = compactButton("GRAPH") { }
        val modeControls = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(mapModeButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = dp(6) })
            addView(graphModeButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        box.addView(modeControls, wrap(top = 8))

        val mapFrame = FrameLayout(activity).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.rgb(42, 44, 48))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), UiPalette.outline)
            }
            clipToOutline = true
        }
        val routeOverlay = TrackRouteOverlayView()
        mapFrame.addView(routeOverlay, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        box.addView(mapFrame, wrap(top = 5).apply { height = dp(220) })
        val mapStatus = label("Choose a circuit and layout variant to load its AI route.", 10, muted = true)
        box.addView(mapStatus, wrap(top = 5))

        val speedLegend = object : View(activity) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            init { minimumHeight = dp(40) }
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                val bloodRed = android.graphics.Color.rgb(112, 0, 18)
                val red = android.graphics.Color.rgb(235, 45, 45)
                val yellow = android.graphics.Color.rgb(255, 220, 0)
                val green = android.graphics.Color.rgb(35, 190, 85)
                paint.shader = LinearGradient(
                    0f, 0f, width.toFloat(), 0f,
                    intArrayOf(green, yellow, red, bloodRed, bloodRed),
                    floatArrayOf(0f, 0.37f, 0.52f, 0.73f, 1f),
                    Shader.TileMode.CLAMP
                )
                canvas.drawRoundRect(0f, 0f, width.toFloat(), dp(10).toFloat(), dp(5).toFloat(), dp(5).toFloat(), paint)
                paint.shader = null
                paint.color = UiPalette.textMuted
                paint.textSize = dp(7).toFloat()
                val progressLegend = "WHITE = NOT YET PASSED · COLOUR = RECORDED SPEED"
                val speedLegendText = "GREEN = MAX · YELLOW <0.63× · RED <0.48× · BLOOD <0.27×"
                canvas.drawText(
                    progressLegend,
                    (width - paint.measureText(progressLegend)).coerceAtLeast(0f) / 2f,
                    dp(22).toFloat(),
                    paint
                )
                canvas.drawText(
                    speedLegendText,
                    (width - paint.measureText(speedLegendText)).coerceAtLeast(0f) / 2f,
                    dp(37).toFloat(),
                    paint
                )
            }
        }
        box.addView(speedLegend, wrap(top = 8))

        val graphPanel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(UiPalette.background)
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), UiPalette.outline)
            }
        }
        graphPanel.addView(label("GRAPH VEHICLE", 9, muted = true, bold = true), wrap())
        val graphVehicleSpinner = Spinner(activity)
        val graphVehicleNames = mutableListOf("Vehicle A")
        if (b != null) graphVehicleNames += "Vehicle B"
        val graphVehicleAdapter = ArrayAdapter(
            activity, android.R.layout.simple_spinner_item, graphVehicleNames
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        graphVehicleSpinner.adapter = graphVehicleAdapter
        graphPanel.addView(graphVehicleSpinner, wrap(top = 2))

        val selectedGraphMetrics = linkedSetOf("Speed")
        val graphMetricChecks = linkedMapOf<String, CheckBox>()
        fun addGraphMetricRow(parent: LinearLayout, names: List<String>) {
            val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            names.forEach { metric ->
                val check = CheckBox(activity).apply {
                    text = metric
                    textSize = 10f
                    setTextColor(UiPalette.text)
                    buttonTintList = android.content.res.ColorStateList.valueOf(UiPalette.accent)
                    isChecked = metric == "Speed"
                }
                graphMetricChecks[metric] = check
                row.addView(check, LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ))
            }
            parent.addView(row, wrap())
        }
        graphPanel.addView(label("CHANNELS · MULTI-SELECT", 9, muted = true, bold = true), wrap(top = 7))
        val graphMetricRows = column()
        addGraphMetricRow(graphMetricRows, listOf("Speed", "Brake", "Throttle"))
        addGraphMetricRow(graphMetricRows, listOf("Gear", "RPM"))
        graphPanel.addView(graphMetricRows, wrap(top = 1))
        val graphZoomControls = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val graphZoomOut = compactButton("−") { }
        val graphZoomIn = compactButton("+") { }
        val graphZoomReset = compactButton("Reset zoom") { }
        graphZoomControls.addView(graphZoomOut, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ).apply { marginEnd = dp(5) })
        graphZoomControls.addView(graphZoomIn, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ).apply { marginEnd = dp(5) })
        graphZoomControls.addView(graphZoomReset, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ))
        graphPanel.addView(graphZoomControls, wrap(top = 6))
        val graphView = TrackTelemetryGraphView()
        graphView.samples = emptyList()
        graphPanel.addView(graphView, wrap(top = 5))
        box.addView(graphPanel, wrap(top = 5))

        mapModeButton.setOnClickListener {
            mapFrame.visibility = View.VISIBLE
            mapStatus.visibility = View.VISIBLE
            speedLegend.visibility = View.VISIBLE
            graphPanel.visibility = View.GONE
        }
        graphModeButton.setOnClickListener {
            mapFrame.visibility = View.GONE
            mapStatus.visibility = View.GONE
            speedLegend.visibility = View.GONE
            graphPanel.visibility = View.VISIBLE
        }
        graphZoomOut.setOnClickListener { graphView.zoomOut() }
        graphZoomIn.setOnClickListener { graphView.zoomIn() }
        graphZoomReset.setOnClickListener { graphView.resetZoom() }
        graphMetricChecks.forEach { (metric, check) ->
            check.setOnCheckedChangeListener { _, checked ->
                if (checked) selectedGraphMetrics.add(metric)
                else if (selectedGraphMetrics.size > 1) selectedGraphMetrics.remove(metric)
                else check.isChecked = true
                graphView.metrics = selectedGraphMetrics.toList()
            }
        }

        // Live replay panel: the bars deliberately have no numeric percentage labels.
        val telemetryCard = card(box, "Live lap telemetry")

        val barsRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val throttleColumn = column()
        throttleColumn.addView(label("THROTTLE", 10, bold = true).apply {
            setTextColor(android.graphics.Color.rgb(0, 225, 120))
        }, wrap(bottom = 5))
        val throttleBar = TrackTelemetryBarView(android.graphics.Color.rgb(0, 225, 120))
        throttleColumn.addView(throttleBar, wrap())
        val brakeColumn = column()
        brakeColumn.addView(label("BRAKE", 10, bold = true).apply {
            setTextColor(android.graphics.Color.rgb(255, 153, 45))
        }, wrap(bottom = 5))
        val brakeBar = TrackTelemetryBarView(android.graphics.Color.rgb(255, 153, 45))
        brakeColumn.addView(brakeBar, wrap())
        barsRow.addView(throttleColumn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            .apply { marginEnd = dp(12) })
        barsRow.addView(brakeColumn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        telemetryCard.addView(barsRow, wrap(top = 10))

        val speedAndGs = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val speedColumn = column()
        speedColumn.addView(label("CURRENT SPEED", 9, muted = true, bold = true), wrap(bottom = 1))
        val speedValue = label("—", 21, bold = true)
        speedColumn.addView(speedValue, wrap())
        speedColumn.addView(label("km/h", 10, muted = true), wrap())
        speedAndGs.addView(speedColumn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.7f))
        val gColumn = column().apply { gravity = Gravity.CENTER_HORIZONTAL }
        gColumn.addView(label("G-FORCE", 9, muted = true, bold = true), wrap(bottom = 1))
        val gForceMeter = TrackGForceMeterView()
        gColumn.addView(gForceMeter, wrap())
        val gForceReadout = label("LONG + LAT 0.00 G", 9, muted = true)
        gColumn.addView(gForceReadout, wrap(top = 1))
        val peakGReadout = label("5S PEAK 0.00 G", 9, muted = true)
        gColumn.addView(peakGReadout, wrap(top = 1))
        speedAndGs.addView(gColumn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f))
        telemetryCard.addView(speedAndGs, wrap(top = 8))

        val lapTimeLabel = label("LAP TIME  — / —", 10, muted = true)
        telemetryCard.addView(lapTimeLabel, wrap(top = 8))
        val deltaLabel = label("DELTA  —", 11, bold = true).apply {
            setTextColor(UiPalette.textMuted)
        }
        telemetryCard.addView(deltaLabel, wrap(top = 3))
        val playbackSeekBar = SeekBar(activity).apply {
            max = 1000
            progress = 0
            isEnabled = false
        }
        telemetryCard.addView(playbackSeekBar, wrap(top = 1))
        val speedLimitLabel = label("VEHICLE SPEED LIMIT · 100%  (adjust while paused)", 9, muted = true)
        telemetryCard.addView(speedLimitLabel, wrap(top = 2))
        val speedLimitSeekBar = SeekBar(activity).apply {
            max = 50
            progress = 50
            isEnabled = false
        }
        telemetryCard.addView(speedLimitSeekBar, wrap(top = 1))

        val transport = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        lateinit var playButton: TextView
        val output = label("Select a track and adjust the corner-speed assumption to calculate an estimate.", 12)
        box.addView(output, wrap(top = 10))

        fun formatTime(seconds: Double): String {
            val minutes = (seconds / 60.0).toInt()
            return String.format(Locale.ROOT, "%d:%05.2f (%.1f s)", minutes, seconds - minutes * 60.0, seconds)
        }
        fun clockTime(seconds: Double): String {
            val minutes = (seconds / 60.0).toInt()
            return String.format(Locale.ROOT, "%02d:%05.2f", minutes, seconds - minutes * 60.0)
        }
        fun estimate(snapshot: CarSnapshot, distanceKm: Double, cornerFraction: Double): Rr3EditorLogic.LapTimeEstimate? {
            val acceleration = vehicleTimeProfile(snapshot)?.acceleration ?: return null
            val brakingDistance = fieldNumber(snapshot, "braking_max") ?: fieldNumber(snapshot, "braking") ?: return null
            return Rr3EditorLogic.estimateLapTimeByIntegration(distanceKm, acceleration, brakingDistance, cornerFraction)
        }
        fun updateEstimate() {
            val distance = distanceInput.text.toString().trim().toDoubleOrNull()
            val cornerFraction = 0.25 + cornerSeek.progress / 100.0
            cornerLabel.text = "Effective corner speed: " + (cornerFraction * 100.0).toInt() + "% of maximum"
            if (distance == null || distance <= 0.0) {
                output.text = "Enter a valid track distance greater than zero."
                return
            }
            fun describe(snapshot: CarSnapshot): String {
                val value = estimate(snapshot, distance, cornerFraction)
                    ?: return "Unavailable · insufficient vehicle data or the distance is too short for this model"
                return formatTime(value.totalSeconds) +
                    "\n  Acceleration: " + String.format(Locale.ROOT, "%.2f s", value.accelerationSeconds) +
                    " / " + String.format(Locale.ROOT, "%.2f km", value.accelerationDistanceMeters / 1000.0) +
                    "\n  Braking: " + String.format(Locale.ROOT, "%.2f s", value.brakingSeconds) +
                    " / " + String.format(Locale.ROOT, "%.2f km", value.brakingDistanceMeters / 1000.0) +
                    "\n  Cruise: " + String.format(Locale.ROOT, "%.2f s", value.cruiseSeconds) +
                    " at " + String.format(Locale.ROOT, "%.1f mph", value.cruiseSpeedMph)
            }
            output.text = "Vehicle A · " + describe(a) +
                (b?.let { "\n\nVehicle B · " + describe(it) } ?: "") +
                "\n\nTrack distance: " + String.format(Locale.ROOT, "%.3f km", distance) +
                " · effective corner speed: " + (cornerFraction * 100.0).toInt() + "%"
        }

        var availableVariants: List<TrackVariant> = emptyList()
        var selectedVariantPath: String? = null
        var mapRequest = 0
        var variantRequest = 0
        var updatingVariants = false
        var telemetryLap: TrackTelemetryLap? = null
        var telemetryLapB: TrackTelemetryLap? = null
        var telemetryBaseRoute: TrackRoutePath? = null
        var telemetryBaseRouteB: TrackRoutePath? = null
        var telemetryVehicleProfile: VehicleTimeProfile? = null
        var telemetryVehicleProfileB: VehicleTimeProfile? = null
        var telemetryBrakingDistanceFeet: Double? = null
        var telemetryBrakingDistanceFeetB: Double? = null
        var telemetryGripG: Double? = null
        var telemetryGripGB: Double? = null
        var telemetryGearShiftSpeedsMph: List<Double> = emptyList()
        var telemetryGearShiftSpeedsMphB: List<Double> = emptyList()
        var telemetryShiftRpm: Double = 0.0
        var telemetryShiftRpmB: Double = 0.0
        // Normal replay keeps a small tyre-load reserve. The optimiser can
        // progressively use that reserve up to the validated grip envelope.
        val baselineCorneringUtilization = 0.90
        var corneringUtilization = baselineCorneringUtilization
        var speedLimitFraction = 1.0
        var simulationTime = 0.0
        var playbackRunning = false
        var userSeeking = false
        var lastPlaybackNanos = 0L
        var sectorSplitDistances: List<Double> = emptyList()
        var sectorSplitTimes: List<Double> = emptyList()
        var nextSectorCalloutIndex = 0
        var sectorLastEvaluatedTime = 0.0
        var sectorCalloutGeneration = 0
        val playbackHandler = Handler(Looper.getMainLooper())

        fun distanceAtTime(lap: TrackTelemetryLap, seconds: Double): Double {
            val samples = lap.samples
            if (samples.isEmpty()) return 0.0
            val time = seconds.coerceIn(0.0, lap.totalSeconds)
            var index = 0
            while (index < samples.lastIndex && samples[index + 1].elapsedSeconds <= time) index++
            val before = samples[index]
            val after = samples[(index + 1).coerceAtMost(samples.lastIndex)]
            val span = after.elapsedSeconds - before.elapsedSeconds
            val fraction = if (span > 1e-9) ((time - before.elapsedSeconds) / span).coerceIn(0.0, 1.0) else 0.0
            return before.distanceMeters + (after.distanceMeters - before.distanceMeters) * fraction
        }

        fun timeAtDistance(lap: TrackTelemetryLap, distance: Double): Double {
            val samples = lap.samples
            if (samples.isEmpty()) return 0.0
            if (distance <= samples.first().distanceMeters) return samples.first().elapsedSeconds
            for (index in 0 until samples.lastIndex) {
                val before = samples[index]
                val after = samples[index + 1]
                if (distance <= after.distanceMeters) {
                    val span = after.distanceMeters - before.distanceMeters
                    val fraction = if (span > 1e-9) {
                        ((distance - before.distanceMeters) / span).coerceIn(0.0, 1.0)
                    } else 0.0
                    return before.elapsedSeconds + (after.elapsedSeconds - before.elapsedSeconds) * fraction
                }
            }
            return lap.totalSeconds
        }

        fun configureSectorSplits(lap: TrackTelemetryLap?) {
            sectorSplitDistances = emptyList()
            sectorSplitTimes = emptyList()
            nextSectorCalloutIndex = 0
            sectorLastEvaluatedTime = 0.0
            sectorCalloutGeneration++
            routeOverlay.clearSectorCallout()

            // Sector map cuts come from the route itself, so they remain visible
            // even when this vehicle lacks enough data to simulate a timed lap.
            val routePoints = telemetryBaseRoute?.points.orEmpty()
            val startDistance = lap?.samples?.firstOrNull()?.distanceMeters
                ?: routePoints.firstOrNull()?.distanceMeters
                ?: run {
                    routeOverlay.sectorBoundaryDistances = emptyList()
                    return
                }
            val endDistance = lap?.samples?.lastOrNull()?.distanceMeters
                ?: routePoints.lastOrNull()?.distanceMeters
                ?: run {
                    routeOverlay.sectorBoundaryDistances = emptyList()
                    return
                }
            val span = endDistance - startDistance
            if (!span.isFinite() || span <= 1.0) {
                routeOverlay.sectorBoundaryDistances = emptyList()
                return
            }
            val mapCuts = listOf(startDistance + span / 3.0, startDistance + span * 2.0 / 3.0)
            routeOverlay.sectorBoundaryDistances = mapCuts
            if (lap == null || lap.samples.size < 2) return

            sectorSplitDistances = mapCuts + endDistance
            sectorSplitTimes = sectorSplitDistances.map { timeAtDistance(lap, it) }
        }

        fun refreshGraphSamples() {
            graphView.samples = if (graphVehicleSpinner.selectedItemPosition == 1) {
                telemetryLapB?.samples.orEmpty()
            } else telemetryLap?.samples.orEmpty()
            graphView.currentTimeSeconds = simulationTime
        }

        graphVehicleSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parentView: android.widget.AdapterView<*>?) = Unit
            override fun onItemSelected(parentView: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                refreshGraphSamples()
            }
        }

        fun updateTelemetryAt(seconds: Double) {
            val lap = telemetryLap ?: return
            val samples = lap.samples
            if (samples.isEmpty()) return
            simulationTime = seconds.coerceIn(0.0, lap.totalSeconds)
            if (playbackRunning && !userSeeking) {
                while (nextSectorCalloutIndex < sectorSplitTimes.size) {
                    val sectorIndex = nextSectorCalloutIndex
                    val splitTime = sectorSplitTimes[sectorIndex]
                    if (sectorLastEvaluatedTime >= splitTime - 1e-6 ||
                        simulationTime < splitTime - 1e-6
                    ) break
                    val previousSplitTime = if (sectorIndex == 0) {
                        timeAtDistance(lap, lap.samples.first().distanceMeters)
                    } else {
                        sectorSplitTimes[sectorIndex - 1]
                    }
                    val sectorDuration = (splitTime - previousSplitTime).coerceAtLeast(0.0)
                    routeOverlay.showSectorCallout(
                        sectorIndex + 1, sectorSplitDistances[sectorIndex]
                    )
                    val calloutToken = ++sectorCalloutGeneration
                    val sectorTimeText = String.format(Locale.ROOT, "%.2f s", sectorDuration)
                    playbackHandler.postDelayed({
                        if (calloutToken == sectorCalloutGeneration) {
                            routeOverlay.setSectorCalloutTime(sectorTimeText)
                            // Keep the completed split visible for five seconds,
                            // then fade the callout away over one full second.
                            playbackHandler.postDelayed({
                                if (calloutToken == sectorCalloutGeneration) {
                                    routeOverlay.hideSectorCallout()
                                }
                            }, 5_000L)
                        }
                    }, 5_000L)
                    nextSectorCalloutIndex++
                }
                sectorLastEvaluatedTime = simulationTime
            } else {
                // Seeking while paused positions the lap without replaying old
                // split pop-ups when playback is resumed.
                while (nextSectorCalloutIndex < sectorSplitTimes.size &&
                    sectorSplitTimes[nextSectorCalloutIndex] <= simulationTime + 1e-6
                ) {
                    nextSectorCalloutIndex++
                }
                sectorLastEvaluatedTime = simulationTime
            }
            graphView.currentTimeSeconds = simulationTime
            var index = 0
            while (index < samples.lastIndex &&
                samples[index + 1].elapsedSeconds <= simulationTime
            ) index++
            val before = samples[index]
            val after = samples[(index + 1).coerceAtMost(samples.lastIndex)]
            val span = after.elapsedSeconds - before.elapsedSeconds
            val fraction = if (span > 1e-9) {
                ((simulationTime - before.elapsedSeconds) / span).coerceIn(0.0, 1.0)
            } else 0.0
            fun mix(first: Double, second: Double) = first + (second - first) * fraction
            val throttle = mix(before.throttleFraction, after.throttleFraction)
            val brake = mix(before.brakeFraction, after.brakeFraction)
            val speed = mix(before.speedKmh, after.speedKmh)
            val longitudinal = mix(before.longitudinalG, after.longitudinalG)
            val lateral = mix(before.lateralG, after.lateralG)

            routeOverlay.activePointIndex = index
            throttleBar.fraction = throttle
            brakeBar.fraction = brake
            speedValue.text = String.format(Locale.ROOT, "%.0f", speed)
            gForceMeter.longitudinalG = longitudinal
            gForceMeter.lateralG = lateral
            val combinedG = kotlin.math.hypot(longitudinal, lateral)
            val fiveSecondStart = (simulationTime - 5.0).coerceAtLeast(0.0)
            val sampledPeakG = samples.asSequence()
                .filter { it.elapsedSeconds >= fiveSecondStart && it.elapsedSeconds <= simulationTime }
                .map { kotlin.math.hypot(it.longitudinalG, it.lateralG) }
                .filter { it.isFinite() }
                .maxOrNull() ?: combinedG
            val peakFiveSecondG = maxOf(combinedG, sampledPeakG)
            gForceReadout.text = "LONG + LAT " + String.format(Locale.ROOT, "%.2f G", combinedG)
            peakGReadout.text = "5S PEAK " + String.format(Locale.ROOT, "%.2f G", peakFiveSecondG)
            lapTimeLabel.text = "LAP TIME  " + clockTime(simulationTime) + " / " + clockTime(lap.totalSeconds)

            val comparisonLap = telemetryLapB
            if (comparisonLap != null) {
                val referenceDistance = distanceAtTime(lap, simulationTime)
                val comparisonDistance = distanceAtTime(comparisonLap, simulationTime)
                val bIndex = comparisonLap.samples.indices.minByOrNull { sampleIndex ->
                    kotlin.math.abs(comparisonLap.samples[sampleIndex].distanceMeters - comparisonDistance)
                } ?: -1
                routeOverlay.vehicleBPointIndex = bIndex
                val bArrivalAtReference = timeAtDistance(comparisonLap, referenceDistance)
                // Positive means B reaches A's current position earlier (B is ahead).
                // Negative means B is behind A. A is always the reference.
                val delta = simulationTime - bArrivalAtReference
                deltaLabel.text = "DELTA  " + String.format(Locale.ROOT, "%+.2f s", delta) +
                    if (delta > 0.005) "  B AHEAD" else if (delta < -0.005) "  B BEHIND" else "  EVEN"
                deltaLabel.setTextColor(when {
                    delta > 0.005 -> android.graphics.Color.rgb(255, 215, 0)
                    delta < -0.005 -> android.graphics.Color.rgb(0, 210, 95)
                    else -> UiPalette.textMuted
                })
            } else {
                routeOverlay.vehicleBPointIndex = -1
                deltaLabel.text = "DELTA  —"
                deltaLabel.setTextColor(UiPalette.textMuted)
            }
            graphView.currentTimeSeconds = if (graphVehicleSpinner.selectedItemPosition == 1 &&
                comparisonLap != null
            ) {
                timeAtDistance(comparisonLap, distanceAtTime(lap, simulationTime))
            } else simulationTime
            if (!userSeeking) {
                playbackSeekBar.progress = (simulationTime / lap.totalSeconds * playbackSeekBar.max)
                    .toInt().coerceIn(0, playbackSeekBar.max)
            }
        }

        lateinit var replayTicker: Runnable
        replayTicker = object : Runnable {
            override fun run() {
                if (!playbackRunning) return
                val now = System.nanoTime()
                val elapsedReal = ((now - lastPlaybackNanos) / 1_000_000_000.0).coerceIn(0.0, 0.25)
                lastPlaybackNanos = now
                val lap = telemetryLap ?: run {
                    playbackRunning = false
                    return
                }
                simulationTime += elapsedReal
                if (simulationTime >= lap.totalSeconds) {
                    updateTelemetryAt(lap.totalSeconds)
                    playbackRunning = false
                    playbackHandler.removeCallbacks(this)
                    playButton.text = "Replay lap"
                    playbackSeekBar.isEnabled = true
                    speedLimitSeekBar.isEnabled = true
                    return
                }
                updateTelemetryAt(simulationTime)
                playbackHandler.postDelayed(this, 33L)
            }
        }

        fun pauseReplay() {
            playbackRunning = false
            playbackHandler.removeCallbacks(replayTicker)
            playbackSeekBar.isEnabled = telemetryLap != null
            speedLimitSeekBar.isEnabled = telemetryLap != null
            playButton.text = "Resume"
        }

        fun resetReplay() {
            playbackRunning = false
            playbackHandler.removeCallbacks(replayTicker)
            simulationTime = 0.0
            nextSectorCalloutIndex = 0
            sectorLastEvaluatedTime = 0.0
            sectorCalloutGeneration++
            routeOverlay.clearSectorCallout()
            routeOverlay.activePointIndex = -1
            playbackSeekBar.progress = 0
            playbackSeekBar.isEnabled = telemetryLap != null
            speedLimitSeekBar.isEnabled = telemetryLap != null
            playButton.text = "Play simulated lap"
            if (telemetryLap != null) updateTelemetryAt(0.0)
        }

        fun startReplay() {
            val lap = telemetryLap ?: return
            if (simulationTime >= lap.totalSeconds) resetReplay()
            playbackRunning = true
            playbackSeekBar.isEnabled = false
            speedLimitSeekBar.isEnabled = false
            playButton.text = "Pause"
            sectorLastEvaluatedTime = simulationTime
            lastPlaybackNanos = System.nanoTime()
            playbackHandler.post(replayTicker)
        }

        playButton = compactButton("Play simulated lap") {
            if (playbackRunning) pauseReplay() else startReplay()
        }.apply {
            isEnabled = false
            alpha = 0.55f
        }
        val resetButton = compactButton("Reset") { resetReplay() }
        transport.addView(playButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            .apply { marginEnd = dp(6) })
        transport.addView(resetButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        telemetryCard.addView(transport, wrap(top = 10))

        val optimisationStatus = label(
            "Deterministic grip-envelope search · no neural networks.",
            9,
            muted = true
        )
        lateinit var optimiseButton: TextView
        optimiseButton = compactButton("Optimise Vehicle A lap") {
            if (playbackRunning) {
                optimisationStatus.text = "Pause the lap before running optimisation."
                return@compactButton
            }
            val baseRoute = telemetryBaseRoute
            val profile = telemetryVehicleProfile
            val braking = telemetryBrakingDistanceFeet
            val grip = telemetryGripG
            if (baseRoute == null || profile == null || braking == null || grip == null) {
                optimisationStatus.text = "Vehicle A does not have enough data for optimisation."
                return@compactButton
            }
            val requestToken = mapRequest
            val oldLap = telemetryLap
            val progress = if (oldLap != null && oldLap.totalSeconds > 0.0) {
                (simulationTime / oldLap.totalSeconds).coerceIn(0.0, 1.0)
            } else 0.0
            optimisationStatus.text = "Searching 33 deterministic grip-envelope candidates…"
            optimiseButton.isEnabled = false
            Rr3BackgroundExecutor.execute {
                val result = Rr3TrackRouteParser.optimiseLap(
                    path = baseRoute,
                    accelerationProfile = profile.acceleration,
                    brakingDistanceFeet = braking,
                    gripG = grip,
                    speedLimitFraction = speedLimitFraction,
                    gearShiftSpeedsMph = telemetryGearShiftSpeedsMph,
                    shiftRpm = telemetryShiftRpm,
                    attempts = 33
                )
                activity.runOnUiThread {
                    optimiseButton.isEnabled = true
                    if (requestToken != mapRequest) return@runOnUiThread
                    if (result == null) {
                        optimisationStatus.text = "No grip-valid candidate could be produced from the current vehicle data."
                    } else {
                        val previousSeconds = oldLap?.totalSeconds ?: result.lap.totalSeconds
                        val gain = previousSeconds - result.lap.totalSeconds
                        val comparison = when {
                            gain > 0.005 -> String.format(Locale.ROOT, " · %.2f s faster", gain)
                            gain < -0.005 -> String.format(Locale.ROOT, " · %.2f s slower", -gain)
                            else -> " · no measurable time change"
                        }
                        telemetryLap = result.lap
                        configureSectorSplits(result.lap)
                        corneringUtilization = result.corneringUtilization
                        simulationTime = result.lap.totalSeconds * progress
                        refreshGraphSamples()
                        updateTelemetryAt(simulationTime)
                        optimisationStatus.text =
                            "Search complete · ${result.attempts} candidates · " +
                                String.format(Locale.ROOT, "%.0f%% grip use", result.corneringUtilization * 100.0) +
                                comparison +
                                ". Grip envelope checked; track-edge and wall geometry are not present in this spline."
                        playbackSeekBar.isEnabled = true
                        speedLimitSeekBar.isEnabled = true
                    }
                }
            }
        }.apply {
            isEnabled = false
            alpha = 0.55f
        }
        telemetryCard.addView(optimiseButton, wrap(top = 8))
        telemetryCard.addView(optimisationStatus, wrap(top = 4))

        playbackSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val lap = telemetryLap ?: return
                if (fromUser && !playbackRunning) {
                    updateTelemetryAt(lap.totalSeconds * progress.toDouble() / playbackSeekBar.max)
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) { userSeeking = true }
            override fun onStopTrackingTouch(seekBar: SeekBar?) { userSeeking = false }
        })
        speedLimitSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                speedLimitFraction = 0.5 + progress / 100.0
                speedLimitLabel.text = "VEHICLE SPEED LIMIT · " +
                    (speedLimitFraction * 100.0).toInt() + "%  (adjust while paused)"
                if (!fromUser || playbackRunning) return

                val baseRoute = telemetryBaseRoute ?: return
                val profile = telemetryVehicleProfile ?: return
                val brakingDistance = telemetryBrakingDistanceFeet ?: return
                val oldLap = telemetryLap
                val progressThroughLap = if (oldLap != null && oldLap.totalSeconds > 0.0) {
                    (simulationTime / oldLap.totalSeconds).coerceIn(0.0, 1.0)
                } else 0.0
                val adjustedLap = Rr3TrackRouteParser.simulateLap(
                    path = baseRoute,
                    accelerationProfile = profile.acceleration,
                    brakingDistanceFeet = brakingDistance,
                    speedLimitFraction = speedLimitFraction,
                    gripG = telemetryGripG ?: return,
                    gearShiftSpeedsMph = telemetryGearShiftSpeedsMph,
                    shiftRpm = telemetryShiftRpm,
                    corneringUtilization = corneringUtilization
                ) ?: return
                telemetryLap = adjustedLap
                configureSectorSplits(adjustedLap)
                val baseRouteB = telemetryBaseRouteB
                val profileB = telemetryVehicleProfileB
                val brakeB = telemetryBrakingDistanceFeetB
                val gripB = telemetryGripGB
                telemetryLapB = if (baseRouteB != null && profileB != null && brakeB != null && gripB != null) {
                    Rr3TrackRouteParser.simulateLap(
                        path = baseRouteB,
                        accelerationProfile = profileB.acceleration,
                        brakingDistanceFeet = brakeB,
                        speedLimitFraction = speedLimitFraction,
                        gripG = gripB,
                        gearShiftSpeedsMph = telemetryGearShiftSpeedsMphB,
                        shiftRpm = telemetryShiftRpmB,
                        corneringUtilization = baselineCorneringUtilization
                    )
                } else null
                refreshGraphSamples()
                simulationTime = adjustedLap.totalSeconds * progressThroughLap
                updateTelemetryAt(simulationTime)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        fun clearTelemetry() {
            playbackRunning = false
            playbackHandler.removeCallbacks(replayTicker)
            telemetryLap = null
            telemetryLapB = null
            telemetryBaseRoute = null
            telemetryBaseRouteB = null
            telemetryVehicleProfile = null
            telemetryVehicleProfileB = null
            telemetryBrakingDistanceFeet = null
            telemetryBrakingDistanceFeetB = null
            telemetryGripG = null
            telemetryGripGB = null
            telemetryGearShiftSpeedsMph = emptyList()
            telemetryGearShiftSpeedsMphB = emptyList()
            telemetryShiftRpm = 0.0
            telemetryShiftRpmB = 0.0
            corneringUtilization = baselineCorneringUtilization
            speedLimitFraction = 1.0
            speedLimitSeekBar.progress = 50
            speedLimitLabel.text = "VEHICLE SPEED LIMIT · 100%  (adjust while paused)"
            simulationTime = 0.0
            routeOverlay.activePointIndex = -1
            routeOverlay.vehicleBPointIndex = -1
            configureSectorSplits(null)
            refreshGraphSamples()
            telemetryCard.visibility = View.GONE
            playButton.text = "Play simulated lap"
            playButton.isEnabled = false
            playButton.alpha = 0.55f
            optimiseButton.isEnabled = false
            optimiseButton.alpha = 0.55f
            optimisationStatus.text = "Deterministic grip-envelope search · no neural networks."
            playbackSeekBar.isEnabled = false
            speedLimitSeekBar.isEnabled = false
        }

        fun requestMap(preset: TrackPreset, variant: TrackVariant?) {
            val token = ++mapRequest
            clearTelemetry()
            routeOverlay.visibility = View.GONE
            routeOverlay.routePoints = emptyList()
            mapStatus.text = "Loading selected AI route layout…"
            if (preset.aliases.isEmpty() || variant == null) {
                mapStatus.text = if (preset.aliases.isEmpty()) {
                    "Custom distance has no linked RR3 circuit."
                } else "No selectable route layouts were found for this circuit."
                return
            }

            val vehicleGrip = fieldNumber(a, "grip_max") ?: fieldNumber(a, "grip") ?: 1.0
            val vehicleTopSpeed = (
                fieldNumber(a, "top_speed_max") ?: fieldNumber(a, "top_speed") ?: 190.0
            ) * 1.609344
            val vehicleProfileB = b?.let(::vehicleTimeProfile)
            val vehicleGripB = b?.let {
                fieldNumber(it, "grip_max") ?: fieldNumber(it, "grip")
            }
            val vehicleTopSpeedB = b?.let {
                (fieldNumber(it, "top_speed_max") ?: fieldNumber(it, "top_speed") ?: 190.0) * 1.609344
            }
            routeOverlay.speedTopSpeedKmh = vehicleTopSpeed
            speedLegend.invalidate()
            Rr3BackgroundExecutor.execute {
                val result = runCatching {
                    findTrackMapAssets(preset, variant, vehicleGrip, vehicleTopSpeed)
                }.getOrNull()
                val vehicleProfile = vehicleTimeProfile(a)
                val brakingDistance = fieldNumber(a, "braking_max") ?: fieldNumber(a, "braking")
                val gearShifts = speedProfile(a).orEmpty()
                val shiftRpm = fieldNumber(a, "shift_up") ?: fieldNumber(a, "limiter")
                    ?: fieldNumber(a, "redline") ?: 0.0
                val routeB = if (result?.route != null && vehicleGripB != null &&
                    vehicleTopSpeedB != null
                ) {
                    Rr3TrackRouteParser.estimateCorneringSpeeds(
                        result.route, vehicleGripB, vehicleTopSpeedB
                    )
                } else null
                val brakingDistanceB = b?.let {
                    fieldNumber(it, "braking_max") ?: fieldNumber(it, "braking")
                }
                val gearShiftsB = b?.let(::speedProfile).orEmpty()
                val shiftRpmB = b?.let {
                    fieldNumber(it, "shift_up") ?: fieldNumber(it, "limiter")
                        ?: fieldNumber(it, "redline") ?: 0.0
                } ?: 0.0
                val lap = result?.route?.let { route ->
                    if (vehicleProfile != null && brakingDistance != null) {
                        Rr3TrackRouteParser.simulateLap(
                            path = route,
                            accelerationProfile = vehicleProfile.acceleration,
                            brakingDistanceFeet = brakingDistance,
                            speedLimitFraction = speedLimitFraction,
                            gripG = vehicleGrip,
                            gearShiftSpeedsMph = gearShifts,
                            shiftRpm = shiftRpm,
                            corneringUtilization = baselineCorneringUtilization
                        )
                    } else null
                }
                val lapB = routeB?.let { route ->
                    if (vehicleProfileB != null && brakingDistanceB != null && vehicleGripB != null) {
                        Rr3TrackRouteParser.simulateLap(
                            path = route,
                            accelerationProfile = vehicleProfileB.acceleration,
                            brakingDistanceFeet = brakingDistanceB,
                            speedLimitFraction = speedLimitFraction,
                            gripG = vehicleGripB,
                            gearShiftSpeedsMph = gearShiftsB,
                            shiftRpm = shiftRpmB,
                            corneringUtilization = baselineCorneringUtilization
                        )
                    } else null
                }
                activity.runOnUiThread {
                    if (token != mapRequest) return@runOnUiThread
                    val route = result?.route
                    routeOverlay.routePoints = route?.points.orEmpty()
                    routeOverlay.vehicleBPointIndex = -1
                    routeOverlay.visibility = if (route != null) View.VISIBLE else View.GONE
                    val ai = result?.aiMetadata
                    mapStatus.text = if (route == null) {
                        "No valid spline route (raw, wrapped, or extensionless) was found for " + variant.folder + "."
                    } else buildString {
                        append(result?.title?.ifBlank { preset.name } ?: preset.name)
                        append(" · ")
                        append(route.points.size)
                        append(" AI points · ")
                        append(String.format(Locale.ROOT, "%.3f km", route.lengthMeters / 1000.0))
                        append(" · provisional equal-distance S1–S3 splits")
                        append(" · A grip ")
                        append(String.format(Locale.ROOT, "%.3f G", vehicleGrip))
                        if (ai != null) {
                            append(" · .rr_ai v")
                            append(ai.version)
                            append(" · ")
                            append(ai.primaryRecordCount)
                            append("/")
                            append(ai.secondaryRecordCount)
                        }
                        append(" · ")
                        append(variant.trackDataPath.substringAfterLast('/'))
                    }

                    if (route != null) {
                        telemetryCard.visibility = View.VISIBLE
                        telemetryBaseRoute = route
                        telemetryBaseRouteB = routeB
                        telemetryVehicleProfile = vehicleProfile
                        telemetryVehicleProfileB = vehicleProfileB
                        telemetryBrakingDistanceFeet = brakingDistance
                        telemetryBrakingDistanceFeetB = brakingDistanceB
                        telemetryGripG = vehicleGrip
                        telemetryGripGB = vehicleGripB
                        telemetryGearShiftSpeedsMph = gearShifts
                        telemetryGearShiftSpeedsMphB = gearShiftsB
                        telemetryShiftRpm = shiftRpm
                        telemetryShiftRpmB = shiftRpmB
                        telemetryLap = lap
                        telemetryLapB = lapB
                        configureSectorSplits(lap)
                        corneringUtilization = baselineCorneringUtilization
                        refreshGraphSamples()
                        if (lap != null) {
                            playButton.isEnabled = true
                            playButton.alpha = 1f
                            optimiseButton.isEnabled = true
                            optimiseButton.alpha = 1f
                            playbackSeekBar.isEnabled = true
                            speedLimitSeekBar.isEnabled = true
                            updateTelemetryAt(0.0)
                        } else {
                            playButton.isEnabled = false
                            playButton.alpha = 0.55f
                            optimiseButton.isEnabled = false
                            optimiseButton.alpha = 0.55f
                            playbackSeekBar.isEnabled = false
                            speedLimitSeekBar.isEnabled = false
                        }
                    }
                }
            }
        }

        fun loadVariants(preset: TrackPreset) {
            val token = ++variantRequest
            ++mapRequest
            clearTelemetry()
            routeOverlay.visibility = View.GONE
            routeOverlay.routePoints = emptyList()
            mapStatus.text = "Inspecting RR3 track metadata and finding all layouts…"
            variantAdapter.clear()
            availableVariants = emptyList()
            selectedVariantPath = null
            if (preset.aliases.isEmpty()) {
                mapStatus.text = "Custom distance has no linked RR3 circuit."
                return
            }
            Rr3BackgroundExecutor.execute {
                val variants = runCatching {
                    Rr3TrackVariantRules.collapseTimeOfDayDuplicates(
                        discoverTrackVariants(preset),
                        name = { it.trackName },
                        folder = { it.folder },
                        time = { it.time },
                        layout = { it.layout }
                    )
                }.getOrDefault(emptyList())
                activity.runOnUiThread {
                    if (token != variantRequest) return@runOnUiThread
                    val selectedPreset = presets.getOrNull(trackSpinner.selectedItemPosition)
                    if (selectedPreset != preset) return@runOnUiThread
                    availableVariants = variants
                    updatingVariants = true
                    variantAdapter.clear()
                    variantAdapter.addAll(variants.map { it.label })
                    variantAdapter.notifyDataSetChanged()
                    updatingVariants = false
                    if (variants.isEmpty()) {
                        mapStatus.text = "No matching RR3 track-data variants were found. Try Refresh after indexing the depot."
                    } else {
                        selectedVariantPath = variants.first().trackDataPath
                        variantSpinner.setSelection(0, false)
                        requestMap(preset, variants.first())
                    }
                }
            }
        }

        refreshTrackCatalogAction = {
            val previousName = presets.getOrNull(trackSpinner.selectedItemPosition)?.name
            mapStatus.text = "Scanning Tracks/data for all RR3 circuits…"
            Rr3BackgroundExecutor.execute {
                val catalog = runCatching { discoverTrackCatalog() }.getOrDefault(emptyList())
                activity.runOnUiThread {
                    val knownPresets = presets.filter { it.aliases.isNotEmpty() }
                    val customPreset = presets.firstOrNull { it.aliases.isEmpty() }
                        ?: TrackPreset("Custom distance", 5.000, emptyList())
                    // Track-level matching deliberately ignores time and layout.
                    // Those are record-level choices that belong in the variant picker.
                    fun matches(preset: TrackPreset, variant: TrackVariant): Boolean {
                        val identity = normalizedTrackKey(
                            listOf(variant.trackName, variant.folder).joinToString(" ")
                        )
                        return preset.aliases.map(::normalizedTrackKey)
                            .filter { it.length >= 3 }
                            .any { identity.contains(it) }
                    }
                    val refreshedKnown = knownPresets.map { preset ->
                        preset.copy(variants = catalog.filter { matches(preset, it) })
                    }
                    val knownCircuitKeys = refreshedKnown
                        .flatMap { it.variants }
                        .map(::trackCircuitKey)
                        .toSet()
                    // Group by RR3's physical folder so Day/Dusk/Night records
                    // become one circuit entry rather than duplicate track choices.
                    val dynamicPresets = catalog
                        .groupBy(::trackCircuitKey)
                        .values
                        .mapNotNull { variants ->
                            val firstVariant = variants.firstOrNull() ?: return@mapNotNull null
                            val circuitKey = trackCircuitKey(firstVariant)
                            if (circuitKey in knownCircuitKeys ||
                                knownPresets.any { known -> variants.any { matches(known, it) } }
                            ) return@mapNotNull null

                            val canonicalName = variants
                                .map { Rr3EditorLogic.trackBaseName(it.trackName, it.folder, it.time) }
                                .filter { it.isNotBlank() }
                                .groupingBy { it }
                                .eachCount()
                                .maxWithOrNull(compareBy<Map.Entry<String, Int>>(
                                    { it.value }, { -it.key.length }
                                ))
                                ?.key
                                ?.ifBlank { firstVariant.folder.substringAfterLast('/') }
                                ?: firstVariant.folder.substringAfterLast('/')
                            val displayCircuitName = if (variants.any {
                                trackCircuitKey(it) == "circuitoftheamericas"
                            }) "Circuit of the Americas" else canonicalName
                            val folderAlias = firstVariant.folder.substringAfterLast('/')
                            val aliases = listOf(
                                displayCircuitName, canonicalName, "Circuit of the Americas",
                                "COTA", firstVariant.folder, folderAlias
                            )
                                .filter { normalizedTrackKey(it).length >= 3 }
                                .distinct()
                            TrackPreset(
                                name = displayCircuitName,
                                distanceKm = 5.000,
                                aliases = aliases,
                                variants = variants.sortedWith(compareBy<TrackVariant>(
                                    { Rr3EditorLogic.trackTimeSortOrder(it.time) },
                                    { it.layout.lowercase(Locale.ROOT) },
                                    { it.trackDataPath.lowercase(Locale.ROOT) }
                                ))
                            )
                        }
                        .sortedBy { it.name.lowercase(Locale.ROOT) }

                    presets = (refreshedKnown + dynamicPresets + customPreset).toMutableList()
                    trackAdapter.clear()
                    trackAdapter.addAll(presets.map { it.name })
                    trackAdapter.notifyDataSetChanged()

                    val selectedIndex = presets.indexOfFirst { it.name == previousName }
                        .takeIf { it >= 0 } ?: 0
                    trackSpinner.setSelection(selectedIndex, false)
                    if (catalog.isEmpty()) {
                        mapStatus.text = "No readable Tracks/data/*.bin.nct records found. Re-index the depot, then scan again."
                    } else {
                        mapStatus.text = "Found ${catalog.size} track records across ${presets.size - 1} circuits."
                        val selectedPreset = presets.getOrNull(selectedIndex)
                        if (selectedPreset != null) {
                            distanceInput.setText(String.format(Locale.ROOT, "%.3f", selectedPreset.distanceKm))
                            loadVariants(selectedPreset)
                        }
                    }
                }
            }
        }
        refreshLayoutsAction = {
            val preset = presets.getOrNull(trackSpinner.selectedItemPosition)
            if (preset != null) loadVariants(preset)
        }
        variantSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parentView: android.widget.AdapterView<*>?) = Unit
            override fun onItemSelected(parentView: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (updatingVariants) return
                val preset = presets.getOrNull(trackSpinner.selectedItemPosition) ?: return
                val variant = availableVariants.getOrNull(position) ?: return
                if (variant.trackDataPath == selectedVariantPath) return
                selectedVariantPath = variant.trackDataPath
                requestMap(preset, variant)
            }
        }

        trackSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parentView: android.widget.AdapterView<*>?) = Unit
            override fun onItemSelected(parentView: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                val preset = presets.getOrNull(position) ?: return
                distanceInput.setText(String.format(Locale.ROOT, "%.3f", preset.distanceKm))
                cornerSeek.progress = 40
                updateEstimate()
                loadVariants(preset)
            }
        }
        distanceInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = updateEstimate()
            override fun afterTextChanged(s: Editable?) = Unit
        })
        cornerSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) = updateEstimate()
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
        box.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = Unit
            override fun onViewDetachedFromWindow(view: View) {
                playbackRunning = false
                playbackHandler.removeCallbacks(replayTicker)
            }
        })
        updateEstimate()
        refreshTrackCatalogAction?.invoke()
    }

    private fun liveryStudio(): View {
        val root = page(
            "Livery Development Studio",
            "Inspect car-specific livery assets, image formats and texture dimensions. Editing and slot operations continue through the existing Livery Manager."
        )
        val pickCard = card(root, "Vehicle resources")
        var selected: WorkshopCar? = null
        val selectedLabel = label("No vehicle selected.", 12, muted = true)
        val summary = label("Choose a vehicle to inspect its registered livery folder.", 12, muted = true)
        val list = column()
        pickCard.addView(selectedLabel, wrap(top = 6))
        pickCard.addView(button("Choose vehicle") {
            carPicker("Choose vehicle for livery inspection") {
                selected = it
                selectedLabel.text = it.displayName + "  ·  " + it.modelFolder
                renderLiveryAssets(it, summary, list)
            }
        }, wrap(top = 8))
        pickCard.addView(summary, wrap(top = 8))
        pickCard.addView(button("Open existing Livery Manager") { openTool("Liveries") }, wrap(top = 8))
        root.addView(list, wrap())
        return root
    }

    private fun renderLiveryAssets(car: WorkshopCar, summary: TextView, list: LinearLayout) {
        list.removeAllViews()
        val all = indexedFiles()
        val liveryPrefix = "vehicles/livery/" + car.modelFolder.trim('/') + "/"
        val modelPrefix = "vehicles/" + car.modelFolder.trim('/') + "/"
        val livery = all.filter { it.relativePath.replace('\\', '/').startsWith(liveryPrefix, true) }
        val model = all.filter { it.relativePath.replace('\\', '/').startsWith(modelPrefix, true) }
        val textures = (livery + model).distinctBy { it.relativePath }.filter { isTextureCandidate(it) }
        summary.text = "Livery-folder files: " + livery.size +
            "  ·  model-folder files: " + model.size +
            "  ·  texture candidates: " + textures.size
        if (textures.isEmpty()) {
            list.addView(label("No recognised texture extensions were found in the indexed model/livery folders. Other sidecar files are still listed below.", 11, muted = true), wrap())
        }
        val displayed = (livery + model).distinctBy { it.relativePath }.take(120)
        for (entry in displayed) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(UiPalette.surface)
                    cornerRadius = dp(9).toFloat()
                    setStroke(dp(1), UiPalette.outline)
                }
            }
            val textureTag = if (isTextureCandidate(entry)) "TEXTURE" else "ASSET"
            row.addView(label(textureTag + "  ·  " + entry.name, 11, bold = true), wrap())
            row.addView(label(entry.relativePath + "  ·  " + humanSize(entry.sizeBytes), 10, muted = true), wrap(top = 3))
            val assetStatus = label(
                if (isTextureCandidate(entry)) "Texture dimensions not read yet." else "Non-texture resource.",
                10, muted = true
            )
            row.addView(assetStatus, wrap(top = 5))
            val actions = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            if (isTextureCandidate(entry)) {
                actions.addView(compactButton("Read dimensions") {
                    if (entry.sizeBytes > 32L * 1024L * 1024L) {
                        assetStatus.text = "Skipped: asset exceeds the 32 MiB header-inspection limit."
                    } else {
                        assetStatus.text = "Reading texture header…"
                        Rr3BackgroundExecutor.execute {
                            try {
                                val bytes = readFile(entry)
                                val dimensions = textureDimensions(entry.name, bytes)
                                activity.runOnUiThread { assetStatus.text = dimensions }
                            } catch (error: Exception) {
                                activity.runOnUiThread {
                                    assetStatus.text = error.message ?: "Could not read texture header."
                                }
                            } catch (_: OutOfMemoryError) {
                                activity.runOnUiThread {
                                    assetStatus.text = "Android ran out of memory; the asset was not modified."
                                }
                            }
                        }
                    }
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(5)
                })
            }
            actions.addView(compactButton("Inspect asset") { openFile(entry) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(actions, wrap(top = 6))
            list.addView(row, wrap(top = 5))
        }
        if (displayed.size < livery.size + model.size) {
            list.addView(label("Showing the first 120 files. Use the Depot Index search for the complete folder listing.", 11, muted = true), wrap(top = 7))
        }
    }

    private fun readU32Le(bytes: ByteArray, offset: Int): Long {
        if (offset < 0 || offset + 4 > bytes.size) return -1L
        return (bytes[offset].toLong() and 0xffL) or
            ((bytes[offset + 1].toLong() and 0xffL) shl 8) or
            ((bytes[offset + 2].toLong() and 0xffL) shl 16) or
            ((bytes[offset + 3].toLong() and 0xffL) shl 24)
    }

    private fun readU32Be(bytes: ByteArray, offset: Int): Long {
        if (offset < 0 || offset + 4 > bytes.size) return -1L
        return ((bytes[offset].toLong() and 0xffL) shl 24) or
            ((bytes[offset + 1].toLong() and 0xffL) shl 16) or
            ((bytes[offset + 2].toLong() and 0xffL) shl 8) or
            (bytes[offset + 3].toLong() and 0xffL)
    }

    private fun hasBytes(bytes: ByteArray, offset: Int, signature: IntArray): Boolean {
        if (offset < 0 || offset + signature.size > bytes.size) return false
        return signature.indices.all { (bytes[offset + it].toInt() and 0xff) == signature[it] }
    }

    private fun textureDimensions(name: String, bytes: ByteArray): String {
        fun result(format: String, width: Long, height: Long): String {
            if (width <= 0L || height <= 0L || width > 131072L || height > 131072L) {
                return "$format header found, but dimensions are invalid."
            }
            return "$format  ·  $width × $height px"
        }

        when {
            hasBytes(bytes, 0, intArrayOf(0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)) ->
                return result("PNG", readU32Be(bytes, 16), readU32Be(bytes, 20))
            hasBytes(bytes, 0, intArrayOf(0x44, 0x44, 0x53, 0x20)) ->
                return result("DDS", readU32Le(bytes, 16), readU32Le(bytes, 12))
            hasBytes(bytes, 0, intArrayOf(0xab, 0x4b, 0x54, 0x58, 0x20, 0x31, 0x31, 0xbb, 0x0d, 0x0a, 0x1a, 0x0a)) ->
                return result("KTX 1", readU32Le(bytes, 36), readU32Le(bytes, 40))
            hasBytes(bytes, 0, intArrayOf(0xab, 0x4b, 0x54, 0x58, 0x20, 0x32, 0x30, 0xbb, 0x0d, 0x0a, 0x1a, 0x0a)) ->
                return result("KTX 2", readU32Le(bytes, 20), readU32Le(bytes, 24))
            hasBytes(bytes, 0, intArrayOf(0x13, 0xab, 0xa1, 0x5c)) -> {
                if (bytes.size < 16) return "ASTC header is incomplete."
                val width = (bytes[7].toLong() and 0xffL) or
                    ((bytes[8].toLong() and 0xffL) shl 8) or
                    ((bytes[9].toLong() and 0xffL) shl 16)
                val height = (bytes[10].toLong() and 0xffL) or
                    ((bytes[11].toLong() and 0xffL) shl 8) or
                    ((bytes[12].toLong() and 0xffL) shl 16)
                return result("ASTC", width, height)
            }
            hasBytes(bytes, 0, intArrayOf(0x50, 0x56, 0x52, 0x03)) ->
                return result("PVR v3", readU32Le(bytes, 28), readU32Le(bytes, 24))
            hasBytes(bytes, 0, intArrayOf(0xff, 0xd8)) -> {
                var offset = 2
                while (offset + 4 < bytes.size) {
                    while (offset < bytes.size && (bytes[offset].toInt() and 0xff) != 0xff) offset++
                    while (offset < bytes.size && (bytes[offset].toInt() and 0xff) == 0xff) offset++
                    if (offset >= bytes.size) break
                    val marker = bytes[offset].toInt() and 0xff
                    offset++
                    if (marker == 0xd8 || marker == 0xd9 || marker in 0xd0..0xd7 || marker == 0x01) continue
                    if (offset + 1 >= bytes.size) break
                    val segmentLength = ((bytes[offset].toInt() and 0xff) shl 8) or
                        (bytes[offset + 1].toInt() and 0xff)
                    if (segmentLength < 2 || offset + segmentLength > bytes.size) break
                    if (marker in listOf(0xc0, 0xc1, 0xc2, 0xc3, 0xc5, 0xc6, 0xc7, 0xc9, 0xca, 0xcb, 0xcd, 0xce, 0xcf)) {
                        if (segmentLength < 7) break
                        val height = ((bytes[offset + 3].toInt() and 0xff) shl 8) or
                            (bytes[offset + 4].toInt() and 0xff)
                        val width = ((bytes[offset + 5].toInt() and 0xff) shl 8) or
                            (bytes[offset + 6].toInt() and 0xff)
                        return result("JPEG", width.toLong(), height.toLong())
                    }
                    offset += segmentLength
                }
                return "JPEG file found, but no supported SOF dimensions were present in the first 32 MiB."
            }
        }
        return "No recognised image-dimension header. It may be a wrapped RR3 texture or another proprietary format."
    }

    private fun isTextureCandidate(file: GameDataFile): Boolean {
        val lower = file.name.lowercase(Locale.ROOT)
        return listOf(".dds", ".png", ".jpg", ".jpeg", ".ktx", ".ktx2", ".astc", ".pvr", ".texture", ".tex")
            .any { lower.endsWith(it) } || file.relativePath.contains("/textures/", true)
    }

    private fun assetGraph(): View {
        val root = page(
            "Asset Dependency Graph",
            "The graph separates catalogue/path-convention matches from weaker filename candidates. A filename match is not treated as a proven runtime dependency."
        )
        val selection = card(root, "Vehicle dependency view")
        var selected: WorkshopCar? = null
        val selectedLabel = label("No vehicle selected.", 12, muted = true)
        val status = label("Choose a catalogue vehicle.", 12, muted = true)
        val results = column()
        selection.addView(selectedLabel, wrap(top = 6))
        selection.addView(button("Choose vehicle") {
            carPicker("Choose vehicle for dependency graph") {
                selected = it
                selectedLabel.text = it.displayName + "  ·  ID " + it.id
                renderAssetGraph(it, status, results)
            }
        }, wrap(top = 8))
        selection.addView(status, wrap(top = 7))
        root.addView(results, wrap())
        return root
    }

    private fun renderAssetGraph(car: WorkshopCar, status: TextView, results: LinearLayout) {
        results.removeAllViews()
        val files = indexedFiles()
        val modelPrefix = "vehicles/" + car.modelFolder.trim('/') + "/"
        val liveryPrefix = "vehicles/livery/" + car.modelFolder.trim('/') + "/"
        val modelFiles = files.filter { it.relativePath.replace('\\', '/').startsWith(modelPrefix, true) }
        val liveryFiles = files.filter { it.relativePath.replace('\\', '/').startsWith(liveryPrefix, true) }
        val dataFile = car.dataFile
        val dataFolder = car.dataFolder.substringAfterLast('/').lowercase(Locale.ROOT)
        val idText = car.id.toString()
        val known = (listOf(dataFile) + modelFiles + liveryFiles).distinctBy { it.relativePath }
        val knownPaths = known.map { it.relativePath }.toSet()
        val candidates = files.filter {
            it.relativePath !in knownPaths &&
                (it.relativePath.lowercase(Locale.ROOT).contains(car.modelFolder.lowercase(Locale.ROOT)) ||
                    it.name.lowercase(Locale.ROOT).contains(dataFolder) ||
                    Regex("(^|[^0-9])" + Regex.escape(idText) + "([^0-9]|$)").containsMatchIn(it.relativePath))
        }.take(100)
        status.text = "Catalogue/path matches: " + known.size + "  ·  filename candidates: " + candidates.size
        val dataCard = card(results, "Vehicle data", "Exact indexed file selected by the car catalogue.")
        addAssetRows(dataCard, listOf(dataFile))
        val modelCard = card(results, "Model folder", modelPrefix)
        addAssetRows(modelCard, modelFiles.take(100))
        val liveryCard = card(results, "Livery folder", liveryPrefix)
        addAssetRows(liveryCard, liveryFiles.take(100))
        val candidatesCard = card(results, "Filename candidates", "Heuristic only. Verify these before changing or deleting anything.")
        if (candidates.isEmpty()) candidatesCard.addView(label("No additional filename candidates.", 11, muted = true), wrap(top = 5))
        else addAssetRows(candidatesCard, candidates)
    }

    private fun addAssetRows(parent: LinearLayout, entries: List<GameDataFile>) {
        if (entries.isEmpty()) {
            parent.addView(label("No indexed files found.", 11, muted = true), wrap(top = 5))
            return
        }
        entries.forEach { entry ->
            val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            row.addView(label(entry.name + "  ·  " + humanSize(entry.sizeBytes), 10, muted = true),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(compactButton("Open") { openFile(entry) })
            parent.addView(row, wrap(top = 4))
        }
        if (entries.size >= 100) parent.addView(label("List capped at 100 files.", 10, muted = true), wrap(top = 5))
    }

    private fun eventExplorer(): View {
        val root = page(
            "Event Database Explorer",
            "Find event and career assets in the indexed depot. Structured events.dat inspection uses the existing native Career Inspector and preserves opaque RR3 records during supported edits."
        )
        val summaryCard = card(root, "Event-related files")
        val status = label("Scanning the current file index…", 12, muted = true)
        val list = column()
        summaryCard.addView(status, wrap(top = 6))
        summaryCard.addView(button("Refresh event file list") { renderEventFiles(status, list) }, wrap(top = 8))
        root.addView(list, wrap())
        renderEventFiles(status, list)
        return root
    }

    private fun renderEventFiles(status: TextView, list: LinearLayout) {
        list.removeAllViews()
        val candidates = indexedFiles().filter {
            val path = it.relativePath.lowercase(Locale.ROOT)
            val leaf = it.name.lowercase(Locale.ROOT)
            leaf.contains("events.dat") || path.contains("/events/") ||
                path.contains("career") || leaf.endsWith(".evt") || leaf.endsWith(".sounddef")
        }.sortedBy {
            when {
                it.name.equals("events.dat.nct", true) -> 0
                it.name.equals("events.dat", true) -> 1
                it.relativePath.contains("/events/", true) -> 2
                else -> 3
            }
        }
        val main = candidates.firstOrNull {
            it.name.equals("events.dat.nct", true) || it.name.equals("events.dat", true)
        }
        status.text = candidates.size.toString() + " event/career-related file(s) indexed."
        if (main != null) {
            list.addView(button("Open events.dat in Career Inspector") { openCareer(main) }, wrap(top = 8, bottom = 8))
        } else {
            list.addView(label("The canonical events.dat input was not found. You can still inspect matching event assets below.", 11, muted = true), wrap(top = 7))
        }
        for (entry in candidates.take(100)) {
            val row = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            row.addView(label(entry.relativePath, 11), wrap())
            row.addView(compactButton("Open file actions") { openFile(entry) }, wrap(top = 4))
            list.addView(row, wrap(top = 8))
        }
        if (candidates.size > 100) list.addView(label("Showing the first 100 matching paths.", 10, muted = true), wrap(top = 7))
    }

    private data class BinaryAnalysis(
        val size: Int,
        val sha256: String,
        val signature: String,
        val entropy: Double,
        val printablePercent: Double,
        val uniqueBytes: Int,
        val hexDump: String
    )

    private fun binaryAnalysis(name: String, bytes: ByteArray): BinaryAnalysis {
        val sampleLength = minOf(bytes.size, 1024 * 1024)
        val counts = IntArray(256)
        var printable = 0
        for (i in 0 until sampleLength) {
            val value = bytes[i].toInt() and 0xff
            counts[value]++
            if (value in 32..126 || value == 9 || value == 10 || value == 13) printable++
        }
        var entropy = 0.0
        if (sampleLength > 0) {
            for (count in counts) if (count > 0) {
                val probability = count.toDouble() / sampleLength
                entropy -= probability * (kotlin.math.ln(probability) / kotlin.math.ln(2.0))
            }
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        val signature = detectSignature(name, bytes)
        val dump = StringBuilder()
        val limit = minOf(bytes.size, 512)
        var offset = 0
        while (offset < limit) {
            val end = minOf(offset + 16, limit)
            dump.append(String.format(Locale.ROOT, "%08X  ", offset))
            for (i in offset until offset + 16) {
                if (i < end) dump.append(String.format(Locale.ROOT, "%02X ", bytes[i].toInt() and 0xff))
                else dump.append("   ")
            }
            dump.append(" |")
            for (i in offset until end) {
                val v = bytes[i].toInt() and 0xff
                dump.append(if (v in 32..126) v.toChar() else '.')
            }
            dump.append("|\n")
            offset += 16
        }
        return BinaryAnalysis(
            bytes.size, digest, signature, entropy,
            if (sampleLength == 0) 0.0 else printable * 100.0 / sampleLength,
            counts.count { it > 0 },
            dump.toString()
        )
    }

    private fun detectSignature(name: String, bytes: ByteArray): String {
        fun ascii(offset: Int, value: String): Boolean {
            if (offset + value.length > bytes.size) return false
            for (i in value.indices) if ((bytes[offset + i].toInt() and 0xff) != value[i].code) return false
            return true
        }
        val lower = name.lowercase(Locale.ROOT)
        return when {
            bytes.size >= 8 && (bytes.take(8).toByteArray().contentEquals(byteArrayOf(
                0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a
            ))) -> "PNG image"
            ascii(0, "DDS ") -> "DirectDraw Surface (DDS) texture"
            ascii(0, "RIFF") && ascii(8, "WAVE") -> "RIFF/WAVE audio"
            ascii(0, "RIFF") && ascii(8, "Wwise") -> "Wwise RIFF container"
            ascii(0, "OggS") -> "Ogg container"
            ascii(0, "BKHD") -> "Wwise sound bank header"
            ascii(0, "KTX ") -> "KTX texture"
            ascii(0, "SDF2") -> "Possible RR3 save container"
            ascii(0, "PK\u0003\u0004") -> "ZIP archive"
            lower.endsWith(".nct") -> "RR3 NCT-wrapped file (encrypted signature not visible)"
            lower.endsWith(".bin") -> "Binary file; no known header matched"
            lower.endsWith(".txt") || lower.endsWith(".xml") -> "Text/XML candidate"
            else -> "Unknown / undocumented signature"
        }
    }

    private fun binaryLab(): View {
        val root = page(
            "Binary Inspector & Format Research",
            "Inspect signatures, offsets, byte distributions and file differences. Research notes are saved locally per path; the original depot file is never changed."
        )
        val selection = card(root, "Files to inspect")
        var first: GameDataFile? = null
        var second: GameDataFile? = null
        var firstBytes: ByteArray? = null
        val result = status(selection)
        val comparisonStatus = label("Choose both files to compare.", 12, muted = true)
        val offsetText = input("Offset (decimal or 0x hex)")
        val typeText = input("Field type (u32, f32, string, bytes…)")
        val noteText = input("What this field appears to represent", multiline = true)
        var firstLabel = label("Primary file: not selected", 11, muted = true)
        var secondLabel = label("Comparison file: optional", 11, muted = true)
        selection.addView(firstLabel, wrap(top = 6))
        selection.addView(secondLabel, wrap(top = 4))
        val chooseRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        chooseRow.addView(compactButton("Choose primary") {
            filePicker("Choose binary file") {
                first = it
                firstBytes = null
                firstLabel.text = "Primary: " + it.relativePath
                val note = Rr3WorkshopStore.formatNote(activity, it.relativePath)
                noteText.setText(note?.optString("note").orEmpty())
                offsetText.setText(note?.optString("offset").orEmpty())
                typeText.setText(note?.optString("type").orEmpty())
                result.text = "Selected " + it.name + ". Tap Analyse."
            }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(5) })
        chooseRow.addView(compactButton("Choose compare") {
            filePicker("Choose comparison file") {
                second = it
                secondLabel.text = "Comparison: " + it.relativePath
            }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        selection.addView(chooseRow, wrap(top = 8))
        val details = label("", 11, muted = true)
        details.typeface = Typeface.MONOSPACE
        val hex = label("", 10)
        hex.typeface = Typeface.MONOSPACE
        val firstCard = card(root, "Header and byte analysis")
        firstCard.addView(details, wrap(top = 8))
        firstCard.addView(hex, wrap(top = 8))
        val comparison = card(root, "Binary comparison", "Compares byte arrays and reports the first differing offset plus total differing bytes.")
        comparison.addView(button("Compare selected files") {
            val a = first
            val b = second
            if (a == null || b == null) {
                comparisonStatus.text = "Choose both files first."
                return@button
            }
            if (a.sizeBytes > 32L * 1024L * 1024L || b.sizeBytes > 32L * 1024L * 1024L) {
                comparisonStatus.text = "Comparison is limited to 32 MiB per file to keep memory usage predictable."
                return@button
            }
            comparisonStatus.text = "Reading comparison files…"
            Rr3BackgroundExecutor.execute {
                try {
                    val left = firstBytes ?: readFile(a)
                    val right = readFile(b)
                    if (left.size > 32 * 1024 * 1024 || right.size > 32 * 1024 * 1024) {
                        throw IllegalStateException("A selected file exceeds the 32 MiB comparison limit.")
                    }
                    val common = minOf(left.size, right.size)
                    var firstDifference = -1
                    var differences = 0
                    for (i in 0 until common) if (left[i] != right[i]) {
                        if (firstDifference < 0) firstDifference = i
                        differences++
                    }
                    val message = if (firstDifference < 0 && left.size == right.size) {
                        "Files are byte-identical (" + left.size + " bytes)."
                    } else {
                        "First difference: " + if (firstDifference < 0) "none in shared range" else "0x" + firstDifference.toString(16).uppercase(Locale.ROOT) +
                            " (" + firstDifference + ")" +
                            "\nDifferent bytes in shared range: " + differences +
                            "\nLength A: " + left.size + " bytes · Length B: " + right.size +
                            "\nLength delta (B − A): " + (right.size - left.size)
                    }
                    activity.runOnUiThread { comparisonStatus.text = message }
                } catch (error: Exception) {
                    activity.runOnUiThread { comparisonStatus.text = error.message ?: "Binary comparison failed." }
                }
            }
        }, wrap(top = 8))
        comparison.addView(comparisonStatus, wrap(top = 8))
        val noteCard = card(root, "Format documentation note", "Record a known offset, type and explanation for the selected file. Notes are stored in the app's private workshop catalogue.")
        noteCard.addView(offsetText, wrap(top = 7))
        noteCard.addView(typeText, wrap(top = 7))
        noteCard.addView(noteText, wrap(top = 7))
        noteCard.addView(button("Save format note") {
            val entry = first
            if (entry == null) result.text = "Choose a primary file before saving a format note."
            else {
                val note = JSONObject()
                    .put("offset", offsetText.text.toString().trim())
                    .put("type", typeText.text.toString().trim())
                    .put("note", noteText.text.toString().trim())
                Rr3WorkshopStore.saveFormatNote(activity, entry.relativePath, note)
                result.text = "Research note saved for " + entry.relativePath + "."
            }
        }, wrap(top = 8))
        selection.addView(button("Analyse primary file") {
            val entry = first
            if (entry == null) {
                result.text = "Choose a primary file first."
                return@button
            }
            if (entry.sizeBytes > 32L * 1024L * 1024L) {
                result.text = "This file exceeds the 32 MiB in-memory analysis limit. Use a smaller file for full hashing and hex inspection."
                return@button
            }
            result.text = "Reading " + entry.relativePath + "…"
            Rr3BackgroundExecutor.execute {
                try {
                    val bytes = readFile(entry)
                    if (bytes.size > 32 * 1024 * 1024) throw IllegalStateException("This file exceeds the 32 MiB analysis limit.")
                    val analysis = binaryAnalysis(entry.name, bytes)
                    activity.runOnUiThread {
                        firstBytes = bytes
                        details.text = "File: " + entry.relativePath +
                            "\nSize: " + humanSize(analysis.size.toLong()) +
                            "\nSignature: " + analysis.signature +
                            "\nSHA-256: " + analysis.sha256 +
                            "\nSample entropy: " + String.format(Locale.ROOT, "%.4f", analysis.entropy) + " bits/byte" +
                            "\nPrintable sample: " + String.format(Locale.ROOT, "%.1f", analysis.printablePercent) + "%" +
                            "\nUnique byte values: " + analysis.uniqueBytes + "/256"
                        hex.text = analysis.hexDump.ifBlank { "(empty file)" }
                        result.text = "Analysis complete."
                    }
                } catch (error: Exception) {
                    activity.runOnUiThread { result.text = error.message ?: "Could not analyse this file." }
                } catch (_: OutOfMemoryError) {
                    activity.runOnUiThread { result.text = "Android ran out of memory. The selected file was not modified." }
                }
            }
        }, wrap(top = 8))
        return root
    }

    private fun depotDiagnostics(): View {
        val root = page(
            "Depot Diagnostics & Performance",
            "Measure the index, identify suspicious entries and hash same-size small-file candidates for exact duplicate detection. Expensive reads are bounded."
        )
        root.addView(
            label("RR3 Tool session logs are written inside the installed game depot at .rr3tool/logs/ (under Android/data/.../files/.depot). The log folder is excluded from the asset index.", 11, muted = true),
            wrap(bottom = 10)
        )
        val summaryCard = card(root, "Index health")
        val result = label("No diagnostic scan has been run in this session.", 12, muted = true)
        val reportView = label("", 11)
        summaryCard.addView(result, wrap(top = 7))
        summaryCard.addView(button("Run depot diagnostics") { runDiagnostics(result, reportView) }, wrap(top = 8))
        summaryCard.addView(button("Export last diagnostic report") {
            val text = reportView.text.toString()
            if (text.isBlank()) result.text = "Run a diagnostic scan first."
            else exportFile(writeTemp("rr3-depot-diagnostics.txt", text), "rr3-depot-diagnostics.txt")
        }, wrap(top = 7))
        root.addView(reportView, wrap())
        Rr3WorkshopStore.diagnosticSummary(activity)?.let {
            result.text = "Last saved scan: " + SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date(it.optLong("savedAt")))
        }
        return root
    }

    private fun runDiagnostics(status: TextView, reportView: TextView) {
        val snapshot = indexedFiles()
        if (snapshot.isEmpty()) {
            status.text = "Index the RR3 depot before running diagnostics."
            return
        }
        status.text = "Inspecting " + snapshot.size + " indexed entries…"
        Rr3BackgroundExecutor.execute {
            try {
                val started = System.currentTimeMillis()
                val byExtension = snapshot.groupingBy {
                    val leaf = it.name.lowercase(Locale.ROOT)
                    if ('.' in leaf) leaf.substringAfterLast('.') else "(no extension)"
                }.eachCount().toList().sortedByDescending { it.second }
                val knownSizes = snapshot.filter { it.sizeBytes >= 0L }
                val zeroSized = knownSizes.count { it.sizeBytes == 0L }
                val largeFiles = knownSizes.filter { it.sizeBytes >= 512L * 1024L * 1024L }
                val sameSize = knownSizes.filter { it.sizeBytes > 0L }.groupBy { it.sizeBytes }
                    .filterValues { it.size > 1 }
                val candidates = sameSize.values.flatten().distinctBy { it.relativePath }
                    .filter { it.sizeBytes <= 8L * 1024L * 1024L }.take(200)
                val hashes = linkedMapOf<String, MutableList<String>>()
                var hashedBytes = 0L
                var readFailures = 0
                var skipped = 0
                var hashedFiles = 0
                for (entry in candidates) {
                    if (hashedBytes + entry.sizeBytes > 64L * 1024L * 1024L) {
                        skipped++
                        continue
                    }
                    try {
                        val bytes = readFile(entry)
                        if (bytes.size > 8 * 1024 * 1024 || hashedBytes + bytes.size > 64L * 1024L * 1024L) {
                            skipped++
                            continue
                        }
                        val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
                            .joinToString("") { "%02x".format(it) }
                        hashes.getOrPut(hash) { mutableListOf() }.add(entry.relativePath)
                        hashedBytes += bytes.size
                        hashedFiles++
                    } catch (_: Exception) {
                        readFailures++
                    }
                }
                val duplicateGroups = hashes.values.filter { it.size > 1 }
                val elapsed = System.currentTimeMillis() - started
                val totalKnown = knownSizes.sumOf { it.sizeBytes.coerceAtLeast(0L) }
                val output = StringBuilder()
                output.append("DEPOT DIAGNOSTIC REPORT\n")
                output.append("Indexed files: ").append(snapshot.size).append('\n')
                output.append("Known total size: ").append(humanSize(totalKnown)).append('\n')
                output.append("Files with unknown size: ").append(snapshot.size - knownSizes.size).append('\n')
                output.append("Zero-byte files: ").append(zeroSized).append('\n')
                output.append("Files ≥512 MiB: ").append(largeFiles.size).append('\n')
                output.append("Same-size candidate groups: ").append(sameSize.size).append('\n')
                output.append("Exact duplicate hash groups: ").append(duplicateGroups.size).append('\n')
                output.append("Files hashed: ").append(hashedFiles).append(" (").append(humanSize(hashedBytes)).append(")\n")
                output.append("Candidates skipped by safety limit: ").append(skipped).append('\n')
                output.append("Read failures: ").append(readFailures).append('\n')
                output.append("Index diagnostics time: ").append(elapsed).append(" ms\n\n")
                output.append("EXTENSIONS\n")
                for ((ext, count) in byExtension.take(20)) output.append(ext).append(": ").append(count).append('\n')
                if (duplicateGroups.isNotEmpty()) {
                    output.append("\nEXACT DUPLICATE GROUPS\n")
                    for (group in duplicateGroups.take(30)) {
                        output.append("- ").append(group.size).append(" files, SHA-256 ").append(
                            hashes.entries.firstOrNull { it.value === group }?.key ?: ""
                        ).append('\n')
                        group.forEach { output.append("  ").append(it).append('\n') }
                    }
                }
                val rendered = output.toString()
                val reportJson = JSONObject()
                    .put("indexedFiles", snapshot.size)
                    .put("knownBytes", totalKnown)
                    .put("zeroSized", zeroSized)
                    .put("largeFiles", largeFiles.size)
                    .put("duplicateGroups", duplicateGroups.size)
                    .put("hashedFiles", hashedFiles)
                    .put("readFailures", readFailures)
                    .put("elapsedMillis", elapsed)
                Rr3WorkshopStore.saveDiagnostics(activity, reportJson)
                activity.runOnUiThread {
                    reportView.text = rendered
                    status.text = "Diagnostics complete in " + elapsed + " ms."
                }
            } catch (error: Exception) {
                activity.runOnUiThread { status.text = error.message ?: "Depot diagnostics failed." }
            }
        }
    }

    private fun batchTools(): View {
        data class BatchFieldRow(
            val container: LinearLayout,
            val key: Spinner,
            val value: EditText
        )

        val root = page(
            "Batch Vehicle Modifications",
            "Apply several inspected RR3 car fields to multiple vehicles and package the results with original backups. This creates an export archive; it does not modify the installed depot."
        )
        val setup = card(root, "Batch selection")
        val selectedCars = linkedMapOf<Int, WorkshopCar>()
        val selectedLabel = label("No vehicles selected.", 12, muted = true)
        val fieldRowsContainer = column()
        val fieldRows = mutableListOf<BatchFieldRow>()
        var availableKeys: List<String> = emptyList()
        val status = label("Choose one or more vehicles.", 12, muted = true)

        fun updateFieldAdapters() {
            fieldRows.forEach { row ->
                val selected = row.key.selectedItem?.toString()
                val adapter = ArrayAdapter(
                    activity,
                    android.R.layout.simple_spinner_item,
                    availableKeys
                )
                adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
                row.key.adapter = adapter
                val index = availableKeys.indexOf(selected)
                if (index >= 0) row.key.setSelection(index)
            }
        }

        fun addFieldRow() {
            val rowContainer = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(9), dp(8), dp(9), dp(8))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(UiPalette.background)
                    cornerRadius = dp(9).toFloat()
                }
            }
            val selector = Spinner(activity)
            val keyAdapter = ArrayAdapter(
                activity,
                android.R.layout.simple_spinner_item,
                availableKeys
            )
            keyAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            selector.adapter = keyAdapter
            val replacement = input("Replacement value")
            val heading = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            heading.addView(label("FIELD ${fieldRows.size + 1}", 10, muted = true, bold = true),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            heading.addView(compactButton("Remove") {
                val item = fieldRows.firstOrNull { it.container === rowContainer } ?: return@compactButton
                fieldRows.remove(item)
                fieldRowsContainer.removeView(rowContainer)
                if (fieldRows.isEmpty()) addFieldRow()
            })
            rowContainer.addView(heading, wrap())
            rowContainer.addView(selector, wrap(top = 5))
            rowContainer.addView(replacement, wrap(top = 5))
            fieldRowsContainer.addView(rowContainer, wrap(top = 6))
            fieldRows.add(BatchFieldRow(rowContainer, selector, replacement))
        }

        setup.addView(selectedLabel, wrap(top = 7))
        setup.addView(button("Add vehicle") {
            carPicker("Add vehicle to batch") { car ->
                selectedCars[car.id] = car
                selectedLabel.text = selectedCars.values.joinToString("\n") {
                    it.displayName + "  ·  " + it.dataFile.name
                }
                status.text = "Inspecting field schema from " + car.displayName + "…"
                Rr3BackgroundExecutor.execute {
                    try {
                        val snapshot = inspectSnapshot(car)
                        val keys = snapshot.fields.keys.toList()
                        activity.runOnUiThread {
                            if (availableKeys.isEmpty()) {
                                availableKeys = keys
                                if (fieldRows.isEmpty()) addFieldRow() else updateFieldAdapters()
                            }
                            status.text = keys.size.toString() +
                                " editable field key(s) loaded from " + car.displayName +
                                ". Fields are validated against every selected vehicle before export."
                        }
                    } catch (error: Exception) {
                        activity.runOnUiThread {
                            status.text = error.message ?: "Could not inspect vehicle fields."
                        }
                    }
                }
            }
        }, wrap(top = 8))
        setup.addView(button("Clear vehicle selection") {
            selectedCars.clear()
            selectedLabel.text = "No vehicles selected."
        }, wrap(top = 7))
        setup.addView(label("Modification fields", 11, muted = true, bold = true), wrap(top = 10))
        setup.addView(fieldRowsContainer, wrap())
        setup.addView(button("Add another field") {
            if (availableKeys.isEmpty()) {
                status.text = "Add a vehicle and load its field schema first."
            } else {
                addFieldRow()
            }
        }, wrap(top = 7))
        if (fieldRows.isEmpty()) addFieldRow()

        setup.addView(button("Build batch patch ZIP") {
            val targets = selectedCars.values.toList()
            val changes = fieldRows.mapNotNull { row ->
                val key = row.key.selectedItem?.toString().orEmpty().trim()
                val replacement = row.value.text.toString().trim()
                if (key.isBlank() || replacement.isBlank()) null else key to replacement
            }
            if (targets.isEmpty()) {
                status.text = "Add at least one vehicle."
                return@button
            }
            if (changes.isEmpty() || changes.size != fieldRows.size) {
                status.text = "Choose a field key and enter a replacement value for every row."
                return@button
            }
            if (changes.map { it.first }.distinct().size != changes.size) {
                status.text = "Each field may appear only once in a batch. Remove duplicate rows."
                return@button
            }
            status.text = "Validating ${changes.size} field(s) across ${targets.size} vehicle(s)…"
            Rr3BackgroundExecutor.execute {
                val output = File(activity.cacheDir, "rr3-batch-" + System.currentTimeMillis() + ".zip")
                try {
                    val manifest = JSONObject()
                        .put("format", "RR3_TOOL_BATCH_PATCH_V1")
                        .put("createdAt", System.currentTimeMillis())
                    val changeArray = JSONArray()
                    changes.forEach { (key, replacement) ->
                        changeArray.put(JSONObject().put("field", key).put("replacement", replacement))
                    }
                    manifest.put("changes", changeArray)
                    val report = JSONArray()
                    ZipOutputStream(FileOutputStream(output).buffered()).use { zip ->
                        for (car in targets) {
                            val original = readFile(car.dataFile)
                            val inspected = inspectSnapshot(car)
                            val oldValues = JSONObject()
                            var modified = original
                            for ((key, replacement) in changes) {
                                val oldValue = inspected.fields[key]?.second
                                    ?: throw IllegalStateException(
                                        car.displayName + " does not contain the field '" + key +
                                            "'. No archive was produced."
                                    )
                                oldValues.put(key, oldValue)
                                modified = NativeBridge.nativeSetRr3CarField(modified, key, replacement)
                                    ?: throw IllegalStateException(
                                        car.displayName + ": " + NativeBridge.nativeGetRr3CarError()
                                    )
                            }
                            if (modified.contentEquals(original)) {
                                throw IllegalStateException(
                                    car.displayName + ": native writer produced no byte changes."
                                )
                            }
                            val destinationPath = car.dataFile.relativePath.replace('\\', '/')
                            zip.putNextEntry(ZipEntry(destinationPath))
                            zip.write(modified)
                            zip.closeEntry()
                            zip.putNextEntry(ZipEntry("originals/" + destinationPath))
                            zip.write(original)
                            zip.closeEntry()
                            Rr3WorkshopStore.recordRevision(
                                activity, "Batch Tools", destinationPath, original, modified,
                                changes.map { it.first }
                            )
                            val newValues = JSONObject()
                            changes.forEach { (key, replacement) -> newValues.put(key, replacement) }
                            report.put(
                                JSONObject()
                                    .put("id", car.id)
                                    .put("name", car.displayName)
                                    .put("path", destinationPath)
                                    .put("oldValues", oldValues)
                                    .put("newValues", newValues)
                                    .put("originalSha256", sha(original))
                                    .put("modifiedSha256", sha(modified))
                            )
                        }
                        manifest.put("vehicles", report)
                        zip.putNextEntry(ZipEntry("rr3-batch-manifest.json"))
                        zip.write(manifest.toString(2).toByteArray(Charsets.UTF_8))
                        zip.closeEntry()
                        zip.putNextEntry(ZipEntry("README.txt"))
                        zip.write((
                            "RR3 Tool batch patch. Review the manifest and backups before importing.\n" +
                                "The archive does not install itself into the game.\n"
                            ).toByteArray(Charsets.UTF_8))
                        zip.closeEntry()
                    }
                    activity.runOnUiThread {
                        status.text = "Validated and built ${changes.size} field change(s) across ${targets.size} vehicle(s), with originals and manifest. Choose where to save the ZIP."
                        exportFile(output, "rr3-batch-modifications.zip")
                    }
                } catch (error: Exception) {
                    output.delete()
                    activity.runOnUiThread {
                        status.text = error.message ?: "Batch modification failed."
                    }
                } catch (_: OutOfMemoryError) {
                    output.delete()
                    activity.runOnUiThread {
                        status.text = "Android ran out of memory. No depot files were changed."
                    }
                }
            }
        }, wrap(top = 10))
        setup.addView(status, wrap(top = 7))
        return root
    }

    private fun sha(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun projects(): View {
        val root = page(
            "Modification Projects",
            "Organise car builds, tracks, depot files and research notes into named projects. Project references point to indexed depot paths; they do not copy or modify game files."
        )
        val createCard = card(root, "Project workspace")
        val status = status(createCard)
        val list = column()
        root.addView(list, wrap())
        val nameInput = input("New project name")
        createCard.addView(nameInput, wrap(top = 7))
        createCard.addView(button("Create project") {
            try {
                val id = Rr3WorkshopStore.createProject(activity, nameInput.text.toString())
                nameInput.setText("")
                renderProjects(list)
                status.text = "Project created: " + id
            } catch (error: Exception) {
                status.text = error.message ?: "Could not create project."
            }
        }, wrap(top = 8))
        createCard.addView(button("Attach depot file to active project") {
            val active = Rr3WorkshopStore.projects(activity).firstOrNull { it.active }
            if (active == null) status.text = "Create or activate a project first."
            else filePicker("Choose depot file to attach") {
                Rr3WorkshopStore.addProjectReference(activity, active.id, "file:" + it.relativePath)
                renderProjects(list)
                status.text = "Attached " + it.relativePath + " to " + active.name + "."
            }
        }, wrap(top = 7))
        createCard.addView(button("Attach vehicle to active project") {
            val active = Rr3WorkshopStore.projects(activity).firstOrNull { it.active }
            if (active == null) status.text = "Create or activate a project first."
            else carPicker("Choose vehicle to attach") {
                Rr3WorkshopStore.addProjectReference(activity, active.id,
                    "vehicle:" + it.id + ":" + it.modelFolder)
                renderProjects(list)
                status.text = "Attached " + it.displayName + " to " + active.name + "."
            }
        }, wrap(top = 7))
        renderProjects(list)
        return root
    }

    private fun renderProjects(list: LinearLayout) {
        list.removeAllViews()
        val all = Rr3WorkshopStore.projects(activity)
        if (all.isEmpty()) {
            list.addView(label("No projects yet. Create a project to begin grouping modifications and research.", 12, muted = true), wrap())
            return
        }
        for (project in all) {
            val box = card(list, (if (project.active) "● ACTIVE  ·  " else "") + project.name,
                "Created " + SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date(project.createdAt)))
            box.addView(label(project.references.size.toString() + " linked resource(s)", 11, muted = true), wrap(top = 6))
            if (project.references.isNotEmpty()) {
                project.references.take(30).forEach { box.addView(label("• " + it, 10, muted = true), wrap(top = 3)) }
                if (project.references.size > 30) box.addView(label("More references not shown.", 10, muted = true), wrap(top = 3))
            }
            val note = input("Project notes", project.notes, multiline = true)
            box.addView(note, wrap(top = 7))
            val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(compactButton(if (project.active) "Active" else "Make active") {
                Rr3WorkshopStore.setActiveProject(activity, project.id)
                renderProjects(list)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(5) })
            row.addView(compactButton("Save notes") {
                Rr3WorkshopStore.saveProjectNotes(activity, project.id, note.text.toString())
                note.clearFocus()
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            box.addView(row, wrap(top = 7))
            box.addView(compactButton("Delete project") {
                AlertDialog.Builder(activity).setTitle("Delete project?")
                    .setMessage("This removes the project record only. It does not delete any RR3 files or revision snapshots.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Delete") { _, _ ->
                        Rr3WorkshopStore.removeProject(activity, project.id)
                        renderProjects(list)
                    }.show()
            }, wrap(top = 7))
        }
        list.addView(button("Export project manifest") {
            val manifest = JSONObject()
                .put("format", "RR3_TOOL_PROJECTS_V1")
                .put("exportedAt", System.currentTimeMillis())
            val array = JSONArray()
            for (project in all) {
                array.put(JSONObject().put("id", project.id).put("name", project.name)
                    .put("createdAt", project.createdAt).put("notes", project.notes)
                    .put("references", JSONArray(project.references)).put("active", project.active))
            }
            manifest.put("projects", array)
            exportFile(writeTemp("rr3-projects.json", manifest.toString(2)), "rr3-projects.json")
        }, wrap(top = 8))
    }

    private fun modificationHistory(): View {
        val root = page(
            "Modification History & Recovery",
            "Car Editor and batch exports create app-private before/after snapshots when the files are within the snapshot limit. Export a snapshot to recover or compare it; no snapshot is applied to the depot automatically."
        )
        val info = card(root, "Revision store")
        val status = label("Loading revision history…", 12, muted = true)
        info.addView(status, wrap(top = 6))
        val list = column()
        root.addView(list, wrap())
        renderHistory(status, list)
        return root
    }

    private fun renderHistory(status: TextView, list: LinearLayout) {
        list.removeAllViews()
        val revisions = Rr3WorkshopStore.revisions(activity)
        status.text = revisions.size.toString() + " revision(s) stored. Snapshots are limited to 12 MiB per file and 40 revisions."
        if (revisions.isEmpty()) {
            list.addView(label("No modification snapshots recorded yet. Build a changed car file or create a batch patch to start the history.", 12, muted = true), wrap())
            return
        }
        for (revision in revisions) {
            val box = card(list, revision.tool + "  ·  " + revision.fileName,
                SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date(revision.timeMillis)))
            box.addView(label("Before SHA-256: " + revision.beforeSha256, 9, muted = true), wrap(top = 5))
            box.addView(label("After SHA-256:  " + revision.afterSha256, 9, muted = true), wrap(top = 3))
            if (revision.changedFields.isNotEmpty()) {
                box.addView(label("Changed fields: " + revision.changedFields.joinToString(", "), 10), wrap(top = 5))
            }
            if (revision.snapshotsAvailable) {
                val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                row.addView(compactButton("Export original") {
                    val file = Rr3WorkshopStore.exportRevisionSnapshot(activity, revision.id, true)
                    if (file == null) status.text = "Original snapshot is unavailable."
                    else exportFile(file, revision.fileName.substringAfterLast('/') + ".original")
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(5) })
                row.addView(compactButton("Export modified") {
                    val file = Rr3WorkshopStore.exportRevisionSnapshot(activity, revision.id, false)
                    if (file == null) status.text = "Modified snapshot is unavailable."
                    else exportFile(file, revision.fileName.substringAfterLast('/') + ".modified")
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                box.addView(row, wrap(top = 7))
            } else {
                box.addView(label("Hashes recorded; file was too large for a local before/after snapshot.", 10, muted = true), wrap(top = 6))
            }
        }
    }

    private fun writeTemp(name: String, contents: String): File {
        val file = File(activity.cacheDir, name + "-" + System.currentTimeMillis())
        FileOutputStream(file).use { it.write(contents.toByteArray(Charsets.UTF_8)) }
        return file
    }
}
