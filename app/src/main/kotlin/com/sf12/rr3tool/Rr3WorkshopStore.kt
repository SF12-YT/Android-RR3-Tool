package com.sf12.rr3tool

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

internal data class WorkshopRevision(
    val id: String,
    val timeMillis: Long,
    val tool: String,
    val fileName: String,
    val beforeSha256: String,
    val afterSha256: String,
    val changedFields: List<String>,
    val snapshotsAvailable: Boolean
)

internal data class WorkshopProject(
    val id: String,
    val name: String,
    val createdAt: Long,
    val notes: String,
    val references: List<String>,
    val active: Boolean
)

/**
 * App-private workshop metadata. Revision snapshots and project data never
 * overwrite the installed RR3 depot; exports are always user initiated.
 */
internal object Rr3WorkshopStore {
    private const val MAX_REVISIONS = 40
    private const val MAX_SNAPSHOT_BYTES = 12L * 1024L * 1024L
    private val lock = Any()

    private fun root(context: Context): File =
        File(context.filesDir, "rr3_workshop").apply { if (!exists()) mkdirs() }

    private fun revisionsRoot(context: Context): File =
        File(root(context), "revisions").apply { if (!exists()) mkdirs() }

    private fun catalogFile(context: Context): File = File(root(context), "catalog.json")

    private fun readCatalog(context: Context): JSONObject {
        val file = catalogFile(context)
        if (file.isFile) {
            runCatching { return JSONObject(file.readText(Charsets.UTF_8)) }
        }
        val backup = File(file.parentFile, "catalog.json.bak")
        if (backup.isFile) runCatching { return JSONObject(backup.readText(Charsets.UTF_8)) }
        return JSONObject()
            .put("schema", 1)
            .put("revisions", JSONArray())
            .put("projects", JSONArray())
            .put("formatNotes", JSONObject())
            .put("diagnostics", JSONObject())
    }

    private fun atomicWrite(target: File, bytes: ByteArray) {
        val parent = target.parentFile ?: throw IllegalStateException("Missing parent directory.")
        if (!parent.isDirectory && !parent.mkdirs()) {
            throw IllegalStateException("Could not create \${parent.path}.")
        }
        val temp = File(parent, ".\${target.name}.\${System.nanoTime()}.tmp")
        FileOutputStream(temp).use { output ->
            output.write(bytes)
            output.flush()
            output.fd.sync()
        }
        if (target.exists()) {
            val backup = File(parent, target.name + ".bak")
            runCatching { target.copyTo(backup, overwrite = true) }
        }
        if (!temp.renameTo(target)) {
            FileOutputStream(target).use { output ->
                temp.inputStream().use { it.copyTo(output) }
                output.flush()
                output.fd.sync()
            }
            temp.delete()
        }
    }

    private fun writeCatalog(context: Context, catalog: JSONObject) {
        atomicWrite(catalogFile(context), catalog.toString(2).toByteArray(Charsets.UTF_8))
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Synchronized
    fun recordRevision(
        context: Context,
        tool: String,
        fileName: String,
        before: ByteArray,
        after: ByteArray,
        changedFields: List<String>
    ): String? = synchronized(lock) {
        if (before.contentEquals(after)) return@synchronized null
        val id = System.currentTimeMillis().toString() + "-" + (System.nanoTime() % 1_000_000L)
        val dir = File(revisionsRoot(context), id)
        var snapshotsAvailable = before.size.toLong() <= MAX_SNAPSHOT_BYTES &&
            after.size.toLong() <= MAX_SNAPSHOT_BYTES
        try {
            if (snapshotsAvailable) {
                if (!dir.mkdirs()) throw IllegalStateException("Could not create revision snapshot folder.")
                atomicWrite(File(dir, "before.bin"), before)
                atomicWrite(File(dir, "after.bin"), after)
            }
        } catch (_: Exception) {
            snapshotsAvailable = false
            dir.deleteRecursively()
        }
        val record = JSONObject()
            .put("id", id)
            .put("timeMillis", System.currentTimeMillis())
            .put("tool", tool)
            .put("fileName", fileName)
            .put("beforeSha256", sha256(before))
            .put("afterSha256", sha256(after))
            .put("beforeBytes", before.size)
            .put("afterBytes", after.size)
            .put("changedFields", JSONArray(changedFields))
            .put("snapshotsAvailable", snapshotsAvailable)
        val catalog = readCatalog(context)
        val revisions = catalog.optJSONArray("revisions") ?: JSONArray()
        val updated = JSONArray().put(record)
        for (i in 0 until revisions.length()) {
            val old = revisions.optJSONObject(i) ?: continue
            if (old.optString("id") == id) continue
            if (updated.length() < MAX_REVISIONS) updated.put(old)
            else File(revisionsRoot(context), old.optString("id")).deleteRecursively()
        }
        catalog.put("revisions", updated)
        writeCatalog(context, catalog)
        id
    }

    fun revisions(context: Context): List<WorkshopRevision> = synchronized(lock) {
        val array = readCatalog(context).optJSONArray("revisions") ?: JSONArray()
        (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            val changed = item.optJSONArray("changedFields") ?: JSONArray()
            WorkshopRevision(
                id = item.optString("id"),
                timeMillis = item.optLong("timeMillis"),
                tool = item.optString("tool"),
                fileName = item.optString("fileName"),
                beforeSha256 = item.optString("beforeSha256"),
                afterSha256 = item.optString("afterSha256"),
                changedFields = (0 until changed.length()).map { changed.optString(it) },
                snapshotsAvailable = item.optBoolean("snapshotsAvailable")
            )
        }.sortedByDescending { it.timeMillis }
    }

    fun exportRevisionSnapshot(context: Context, id: String, before: Boolean): File? = synchronized(lock) {
        val source = File(File(revisionsRoot(context), id), if (before) "before.bin" else "after.bin")
        if (!source.isFile) return@synchronized null
        val snapshotName = if (before) "original" else "modified"
        val output = File(context.cacheDir, "rr3-revision-$id-$snapshotName.bin")
        source.copyTo(output, overwrite = true)
        output
    }

    fun createProject(context: Context, name: String): String = synchronized(lock) {
        val clean = name.trim().take(80)
        require(clean.isNotEmpty()) { "Enter a project name." }
        val catalog = readCatalog(context)
        val projects = catalog.optJSONArray("projects") ?: JSONArray()
        val id = System.currentTimeMillis().toString() + "-" + (System.nanoTime() % 1_000_000L)
        val record = JSONObject()
            .put("id", id)
            .put("name", clean)
            .put("createdAt", System.currentTimeMillis())
            .put("notes", "")
            .put("references", JSONArray())
            .put("active", projects.length() == 0)
        val updated = JSONArray()
        for (i in 0 until projects.length()) {
            val old = projects.optJSONObject(i) ?: continue
            old.put("active", false)
            updated.put(old)
        }
        updated.put(record)
        catalog.put("projects", updated)
        writeCatalog(context, catalog)
        id
    }

    fun projects(context: Context): List<WorkshopProject> = synchronized(lock) {
        val array = readCatalog(context).optJSONArray("projects") ?: JSONArray()
        (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            val refs = item.optJSONArray("references") ?: JSONArray()
            WorkshopProject(
                id = item.optString("id"),
                name = item.optString("name"),
                createdAt = item.optLong("createdAt"),
                notes = item.optString("notes"),
                references = (0 until refs.length()).map { refs.optString(it) },
                active = item.optBoolean("active")
            )
        }.sortedByDescending { it.createdAt }
    }

    fun setActiveProject(context: Context, id: String) = synchronized(lock) {
        val catalog = readCatalog(context)
        val projects = catalog.optJSONArray("projects") ?: JSONArray()
        for (i in 0 until projects.length()) {
            val project = projects.optJSONObject(i) ?: continue
            project.put("active", project.optString("id") == id)
        }
        catalog.put("projects", projects)
        writeCatalog(context, catalog)
    }

    fun addProjectReference(context: Context, id: String, reference: String) = synchronized(lock) {
        val catalog = readCatalog(context)
        val projects = catalog.optJSONArray("projects") ?: JSONArray()
        for (i in 0 until projects.length()) {
            val project = projects.optJSONObject(i) ?: continue
            if (project.optString("id") != id) continue
            val old = project.optJSONArray("references") ?: JSONArray()
            if ((0 until old.length()).any { old.optString(it) == reference }) return@synchronized
            old.put(reference)
            project.put("references", old)
            break
        }
        catalog.put("projects", projects)
        writeCatalog(context, catalog)
    }

    fun saveProjectNotes(context: Context, id: String, notes: String) = synchronized(lock) {
        val catalog = readCatalog(context)
        val projects = catalog.optJSONArray("projects") ?: JSONArray()
        for (i in 0 until projects.length()) {
            val project = projects.optJSONObject(i) ?: continue
            if (project.optString("id") == id) {
                project.put("notes", notes.take(8000))
                break
            }
        }
        catalog.put("projects", projects)
        writeCatalog(context, catalog)
    }

    fun removeProject(context: Context, id: String) = synchronized(lock) {
        val catalog = readCatalog(context)
        val projects = catalog.optJSONArray("projects") ?: JSONArray()
        val updated = JSONArray()
        for (i in 0 until projects.length()) {
            val item = projects.optJSONObject(i) ?: continue
            if (item.optString("id") != id) updated.put(item)
        }
        catalog.put("projects", updated)
        writeCatalog(context, catalog)
    }

    fun saveFormatNote(context: Context, path: String, note: JSONObject) = synchronized(lock) {
        val catalog = readCatalog(context)
        val notes = catalog.optJSONObject("formatNotes") ?: JSONObject()
        notes.put(path, note)
        catalog.put("formatNotes", notes)
        writeCatalog(context, catalog)
    }

    fun formatNote(context: Context, path: String): JSONObject? = synchronized(lock) {
        readCatalog(context).optJSONObject("formatNotes")?.optJSONObject(path)
    }

    fun saveDiagnostics(context: Context, report: JSONObject) = synchronized(lock) {
        val catalog = readCatalog(context)
        catalog.put("diagnostics", report.put("savedAt", System.currentTimeMillis()))
        writeCatalog(context, catalog)
    }

    fun diagnosticSummary(context: Context): JSONObject? = synchronized(lock) {
        readCatalog(context).optJSONObject("diagnostics")
    }
}
