package com.sf12.rr3tool

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.util.Log
import java.util.ArrayDeque

internal data class GameDataFile(
    val name: String,
    val relativePath: String,
    val uri: Uri?,
    val sizeBytes: Long,
    val rootPath: String? = null,
    val depotRootPath: String? = null,
    val isShizuku: Boolean = false
)

internal object GameDataBrowser {
    private data class Folder(
        val documentId: String,
        val path: String,
        val depth: Int
    )

    private data class Child(
        val documentId: String,
        val name: String,
        val isDirectory: Boolean,
        val sizeBytes: Long
    )

    private const val MAX_FILES = 250_000
    private const val MAX_FOLDERS_TO_FIND_DEPOT = 500
    private const val MAX_DEPOT_DEPTH = 6
    private const val MAX_DEPOT_CONTENT_FOLDERS_TO_CHECK = 256
    private const val MAX_DEPOT_FILES_TO_CONFIRM = 24
    private val preferredRr3Packages = listOf(
        "com.ea.games.r3_row",
        "com.ea.games.r3_na",
        "com.ea.games.r3_cn"
    )

    fun fromRootListing(
        rootPath: String,
        listing: String,
        useShizuku: Boolean = false,
    ): List<GameDataFile> = fromRootListingLines(rootPath, listing.lineSequence(), useShizuku)

    fun fromRootListingLines(
        rootPath: String,
        lines: Sequence<String>,
        useShizuku: Boolean = false,
        onFileProcessed: ((Int) -> Unit)? = null,
    ): List<GameDataFile> {
        val root = rootPath.trimEnd('/')
        val result = ArrayList<GameDataFile>()
        for (rawLine in lines) {
            val line = rawLine.trimEnd('\r')
            if (line.isEmpty()) continue
            // Root and Shizuku emit a size<TAB>absolute-path record. Keep
            // accepting the old path-only format so cached/older services
            // remain readable while their index is refreshed.
            val separator = line.indexOf('\t')
            val reportedSize = if (separator > 0) line.substring(0, separator).toLongOrNull() else null
            val absolutePath = if (reportedSize != null) line.substring(separator + 1) else line.trim()
            if (absolutePath.isEmpty() || !absolutePath.startsWith(root + "/")) continue
            val relativePath = absolutePath.removePrefix(root + "/")
            if (relativePath.isEmpty() || relativePath.split('/').any { it.equals(".rr3tool", ignoreCase = true) }) continue
            val name = relativePath.substringAfterLast('/')
            result.add(
                GameDataFile(
                    name = name,
                    relativePath = relativePath,
                    uri = null,
                    sizeBytes = reportedSize ?: -1L,
                    rootPath = absolutePath,
                    depotRootPath = root,
                    isShizuku = useShizuku
                )
            )
            if (result.size % 128 == 0) onFileProcessed?.invoke(result.size)
            if (result.size >= MAX_FILES) {
                throw IllegalStateException(
                    "The RR3 .depot folder contains more than $MAX_FILES files."
                )
            }
        }
        onFileProcessed?.invoke(result.size)
        // Keep filesystem traversal order; sorting hundreds of thousands of paths
        // here adds a costly O(n log n) pass before the UI can use the index.
        return result
    }

    fun scan(
        resolver: ContentResolver,
        treeUri: Uri,
        onFileProcessed: ((Int) -> Unit)? = null
    ): List<GameDataFile> {
        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        val rootName = rootId.substringAfterLast('/').substringAfterLast(':')
        val depot = (
            if (rootName.equals(".depot", ignoreCase = true)) {
                Folder(rootId, "", 0).takeIf {
                    countFilesInDepot(resolver, treeUri, rootId) > 0
                }
            } else {
                findDepotFolder(resolver, treeUri, rootId)
            }
        ) ?: throw IllegalStateException(
            "No populated RR3 .depot folder was found. Select Android/data (or the RR3 package folder) and make sure the game data is present."
        )

        val result = ArrayList<GameDataFile>()
        val queue = ArrayDeque<Folder>()
        val visitedFolders = HashSet<String>()
        queue.add(depot)

        while (queue.isNotEmpty()) {
            val folder = queue.removeFirst()
            if (!visitedFolders.add(folder.documentId)) continue

            for (child in children(resolver, treeUri, folder.documentId)) {
                val path = if (folder.path.isEmpty()) child.name else folder.path + "/" + child.name
                if (child.isDirectory) {
                    // Keep toolkit diagnostics out of the RR3 asset index.
                    if (!child.name.equals(".rr3tool", ignoreCase = true) && folder.depth < 128) {
                        queue.add(Folder(child.documentId, path, folder.depth + 1))
                    }
                    continue
                }
                if (path.split('/').any { it.equals(".rr3tool", ignoreCase = true) }) continue

                val effectiveName = child.name.removeSuffixIgnoreCase(".bin")
                    .removeSuffixIgnoreCase(".z")
                result.add(
                    GameDataFile(
                        name = child.name,
                        relativePath = path,
                        uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, child.documentId),
                        sizeBytes = child.sizeBytes
                    )
                )
                if (result.size % 128 == 0) onFileProcessed?.invoke(result.size)
                if (result.size >= MAX_FILES) {
                    throw IllegalStateException(
                        "The RR3 folder contains more than $MAX_FILES files. Narrow the selected folder to files/.depot."
                    )
                }
            }
        }
        onFileProcessed?.invoke(result.size)

        return result.sortedBy { it.relativePath.lowercase() }
    }


    fun writeFile(resolver: ContentResolver, treeUri: Uri, relativePath: String, bytes: ByteArray) {
        val staged = java.io.File.createTempFile("rr3-saf-stage-", ".bin")
        try {
            staged.writeBytes(bytes)
            writeFileFromFile(resolver, treeUri, relativePath, staged, createOnly = false)
        } finally {
            staged.delete()
        }
    }

    /**
     * Streams a staged file into an existing depot document and verifies it
     * without materialising the complete asset in memory.
     */
    fun writeFileFromFile(
        resolver: ContentResolver,
        treeUri: Uri,
        relativePath: String,
        sourceFile: java.io.File,
        createOnly: Boolean = false
    ): Uri {
        require(sourceFile.isFile) { "The staged output file does not exist." }
        val segments = relativePath.split('/')
        require(relativePath.isNotBlank() && !relativePath.startsWith("/") &&
            segments.all { it.isNotBlank() && it != "." && it != ".." }) {
            "Invalid RR3 depot-relative file path."
        }
        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        val rootName = rootId.substringAfterLast('/').substringAfterLast(':')
        val depot = (if (rootName.equals(".depot", ignoreCase = true)) Folder(rootId, "", 0)
            else findDepotFolder(resolver, treeUri, rootId))
            ?: throw IllegalStateException("The selected folder no longer contains a populated RR3 .depot.")

        var parentId = depot.documentId
        var existingTarget: Child? = null
        for ((index, segment) in segments.withIndex()) {
            val last = index == segments.lastIndex
            val existing = children(resolver, treeUri, parentId).firstOrNull {
                it.name.equals(segment, ignoreCase = true)
            }
            if (last) {
                existingTarget = existing
                if (existing?.isDirectory == true) {
                    throw IllegalStateException("Expected a file, not a directory: $relativePath")
                }
                if (createOnly && existing != null) {
                    throw IllegalStateException("An unindexed file already exists at $relativePath. Re-index the depot before installing.")
                }
            } else {
                val child = existing ?: run {
                    val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentId)
                    val created = DocumentsContract.createDocument(
                        resolver, parentUri, Document.MIME_TYPE_DIR, segment
                    ) ?: throw IllegalStateException("Could not create depot directory $segment.")
                    Child(DocumentsContract.getDocumentId(created), segment, true, 0L)
                }
                if (!child.isDirectory) {
                    throw IllegalStateException("A file already exists where a depot directory is required: $segment")
                }
                parentId = child.documentId
            }
        }

        val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentId)
        val targetName = segments.last()
        val stamp = System.nanoTime()
        val temporaryName = ".$targetName.rr3tool-$stamp.tmp"
        val backupName = ".$targetName.rr3tool-$stamp.bak"
        val temporaryUri = DocumentsContract.createDocument(
            resolver, parentUri, "application/octet-stream", temporaryName
        ) ?: throw IllegalStateException("Could not create a staged document beside $relativePath.")

        fun writeStaged(uri: Uri) {
            val output = resolver.openOutputStream(uri, "wt")
                ?: throw IllegalStateException("Could not open the staged document for $relativePath.")
            output.use { destination ->
                java.io.FileInputStream(sourceFile).use { source ->
                    source.copyTo(destination, 512 * 1024)
                }
                destination.flush()
            }
        }
        fun verify(uri: Uri) {
            val input = resolver.openInputStream(uri)
                ?: throw IllegalStateException("Could not read back $relativePath.")
            input.use { actual ->
                java.io.FileInputStream(sourceFile).use { expected ->
                    val expectedBuffer = ByteArray(512 * 1024)
                    val actualBuffer = ByteArray(512 * 1024)
                    while (true) {
                        val expectedCount = expected.read(expectedBuffer)
                        val actualCount = actual.read(actualBuffer)
                        if (expectedCount != actualCount) {
                            throw IllegalStateException("Read-back verification failed for $relativePath.")
                        }
                        if (expectedCount < 0) break
                        for (offset in 0 until expectedCount) {
                            if (expectedBuffer[offset] != actualBuffer[offset]) {
                                throw IllegalStateException("Read-back verification failed for $relativePath.")
                            }
                        }
                    }
                }
            }
        }

        var backupUri: Uri? = null
        var publishedUri: Uri? = null
        try {
            writeStaged(temporaryUri)
            verify(temporaryUri)

            val oldTarget = existingTarget?.let {
                DocumentsContract.buildDocumentUriUsingTree(treeUri, it.documentId)
            }
            if (oldTarget != null) {
                backupUri = DocumentsContract.renameDocument(resolver, oldTarget, backupName)
                    ?: throw IllegalStateException(
                        "The Android Files provider cannot stage a safe replacement for $relativePath. " +
                            "The original file was not changed."
                    )
            }

            publishedUri = DocumentsContract.renameDocument(resolver, temporaryUri, targetName)
                ?: throw IllegalStateException("Could not publish the verified replacement for $relativePath.")

            try {
                verify(publishedUri!!)
            } catch (verificationError: Exception) {
                runCatching { DocumentsContract.deleteDocument(resolver, publishedUri!!) }
                publishedUri = null
                if (backupUri != null) {
                    val restored = DocumentsContract.renameDocument(resolver, backupUri!!, targetName)
                    if (restored == null) {
                        throw IllegalStateException(
                            "The replacement failed verification and Android Files could not restore the original. " +
                                "The backup remains as $backupName.",
                            verificationError
                        )
                    }
                    backupUri = null
                }
                throw verificationError
            }

            backupUri?.let { runCatching { DocumentsContract.deleteDocument(resolver, it) } }
            backupUri = null
            return publishedUri!!
        } catch (error: Exception) {
            if (publishedUri == null && backupUri != null) {
                val restored = runCatching {
                    DocumentsContract.renameDocument(resolver, backupUri!!, targetName)
                }.getOrNull()
                if (restored != null) backupUri = null
            }
            runCatching { DocumentsContract.deleteDocument(resolver, temporaryUri) }
            throw error
        }
    }

    fun deleteFile(resolver: ContentResolver, treeUri: Uri, relativePath: String): Boolean {
        val segments = relativePath.split('/')
        if (relativePath.isBlank() || relativePath.startsWith("/") ||
            segments.any { it.isBlank() || it == "." || it == ".." }) return false
        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        val rootName = rootId.substringAfterLast('/').substringAfterLast(':')
        val depot = if (rootName.equals(".depot", ignoreCase = true)) {
            Folder(rootId, "", 0)
        } else {
            findDepotFolder(resolver, treeUri, rootId)
        } ?: return false
        var parentId = depot.documentId
        var found: Child? = null
        for ((index, segment) in segments.withIndex()) {
            val last = index == segments.lastIndex
            val child = children(resolver, treeUri, parentId).firstOrNull {
                it.name.equals(segment, ignoreCase = true) && (last || it.isDirectory)
            } ?: return true
            found = child
            parentId = child.documentId
        }
        val target = found ?: return false
        if (target.isDirectory) return false
        val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, target.documentId)
        return DocumentsContract.deleteDocument(resolver, uri)
    }

    /** Deletes the model folder, per-car data record and separate livery-definition file. */
    fun deleteCarFolders(
        resolver: ContentResolver,
        treeUri: Uri,
        modelFolder: String,
        carDataFile: String
    ): Int {
        require(modelFolder.isNotBlank() && '/' !in modelFolder && '\\' !in modelFolder && ".." !in modelFolder) {
            "Invalid car model folder."
        }
        require(carDataFile.isNotBlank() && '/' !in carDataFile && '\\' !in carDataFile && ".." !in carDataFile) {
            "Invalid car data filename."
        }

        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        val rootName = rootId.substringAfterLast('/').substringAfterLast(':')
        val depot = if (rootName.equals(".depot", ignoreCase = true)) {
            Folder(rootId, "", 0)
        } else {
            findDepotFolder(resolver, treeUri, rootId)
        } ?: throw IllegalStateException("The selected folder no longer contains a populated RR3 .depot.")

        fun findDocument(path: List<String>): Uri? {
            var parentId = depot.documentId
            var finalDocumentId: String? = null
            for ((index, segment) in path.withIndex()) {
                val last = index == path.lastIndex
                val child = children(resolver, treeUri, parentId).firstOrNull {
                    it.name.equals(segment, ignoreCase = true) && (last || it.isDirectory)
                } ?: return null
                finalDocumentId = child.documentId
                parentId = child.documentId
            }
            val documentId = finalDocumentId ?: return null
            return DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)
        }

        val targets = listOf(
            listOf("vehicles", modelFolder),
            listOf("vehicles", "data", carDataFile),
            listOf("vehicles", "data", "liveries", "$modelFolder.liveries.bin.nct")
        )
        var deleted = 0
        for (target in targets) {
            val uri = findDocument(target) ?: continue
            if (!DocumentsContract.deleteDocument(resolver, uri)) {
                throw IllegalStateException(
                    "The Android Files provider refused to delete " + target.joinToString("/") + "."
                )
            }
            deleted++
        }
        if (deleted == 0) {
            throw IllegalStateException("No matching car folders or data record were found in the selected depot.")
        }
        return deleted
    }

    /**
     * Lists every asset below one car's vehicles/<folder>/ directory, including
     * body textures. This is deliberately scoped to a single car instead of
     * indexing the entire depot's texture tree.
     */
    fun scanLiveryCarAssets(
        resolver: ContentResolver,
        treeUri: Uri,
        carFolder: String
    ): List<GameDataFile> {
        require(carFolder.isNotBlank() && '/' !in carFolder && '\\' !in carFolder) {
            "Invalid car folder."
        }
        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        val rootName = rootId.substringAfterLast('/').substringAfterLast(':')
        val depot = if (rootName.equals(".depot", ignoreCase = true)) {
            Folder(rootId, "", 0)
        } else {
            findDepotFolder(resolver, treeUri, rootId)
        } ?: throw IllegalStateException("The selected folder does not contain an RR3 .depot.")

        var current = depot
        for (segment in listOf("vehicles", carFolder)) {
            val child = children(resolver, treeUri, current.documentId)
                .firstOrNull { it.isDirectory && it.name.equals(segment, ignoreCase = true) }
                ?: throw IllegalStateException("Could not find vehicles/$carFolder in the selected depot.")
            val path = if (current.path.isEmpty()) segment else current.path + "/" + segment
            current = Folder(child.documentId, path, current.depth + 1)
        }

        val result = ArrayList<GameDataFile>()
        val queue = ArrayDeque<Folder>()
        val visited = HashSet<String>()
        queue.add(current)
        while (queue.isNotEmpty()) {
            val folder = queue.removeFirst()
            if (!visited.add(folder.documentId)) continue
            for (child in children(resolver, treeUri, folder.documentId)) {
                val path = if (folder.path.isEmpty()) child.name else folder.path + "/" + child.name
                if (child.isDirectory) {
                    queue.add(Folder(child.documentId, path, folder.depth + 1))
                } else {
                    result.add(
                        GameDataFile(
                            name = child.name,
                            relativePath = path,
                            uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, child.documentId),
                            sizeBytes = child.sizeBytes
                        )
                    )
                }
            }
        }
        return result.sortedBy { it.relativePath.lowercase() }
    }

    private fun findDepotFolder(
        resolver: ContentResolver,
        treeUri: Uri,
        rootId: String
    ): Folder? {
        val queue = ArrayDeque<Folder>()
        val visited = HashSet<String>()
        queue.add(Folder(rootId, "", 0))
        var inspected = 0
        var bestCandidate: Folder? = null
        var bestFileCount = 0

        while (queue.isNotEmpty() && inspected < MAX_FOLDERS_TO_FIND_DEPOT) {
            val folder = queue.removeFirst()
            if (!visited.add(folder.documentId)) continue
            inspected++

            val childFolders = children(resolver, treeUri, folder.documentId)
                .filter { it.isDirectory }
            val orderedFolders = if (folder.depth == 0) {
                childFolders.sortedBy { child ->
                    val index = preferredRr3Packages.indexOf(child.name.lowercase())
                    if (index < 0) Int.MAX_VALUE else index
                }
            } else {
                childFolders
            }
            for (child in orderedFolders) {
                val path = if (folder.path.isEmpty()) child.name else folder.path + "/" + child.name
                if (child.name.equals(".depot", ignoreCase = true)) {
                    val parentName = folder.path.substringAfterLast('/')
                    if (folder.path.isEmpty() || parentName.equals("files", ignoreCase = true)) {
                        val fileCount = countFilesInDepot(resolver, treeUri, child.documentId)
                        if (fileCount > bestFileCount) {
                            bestFileCount = fileCount
                            bestCandidate = Folder(child.documentId, "", 0)
                        }
                        // A populated RR3 depot reaches this cap quickly. Keep
                        // searching when a candidate is empty or only partial.
                        if (bestFileCount >= MAX_DEPOT_FILES_TO_CONFIRM) {
                            return bestCandidate
                        }
                    }
                    continue
                }
                if (folder.depth < MAX_DEPOT_DEPTH) {
                    queue.add(Folder(child.documentId, path, folder.depth + 1))
                }
            }
        }
        return bestCandidate
    }

    /**
     * Count actual files below a candidate .depot, not just the existence of
     * a directory with that name. This rejects stale/empty package folders and
     * prefers the candidate that looks like a populated game-data directory.
     */
    private fun countFilesInDepot(
        resolver: ContentResolver,
        treeUri: Uri,
        depotDocumentId: String
    ): Int {
        val queue = ArrayDeque<String>()
        val visited = HashSet<String>()
        queue.add(depotDocumentId)
        var inspected = 0
        var fileCount = 0

        while (queue.isNotEmpty() &&
            inspected < MAX_DEPOT_CONTENT_FOLDERS_TO_CHECK &&
            fileCount < MAX_DEPOT_FILES_TO_CONFIRM
        ) {
            val parentId = queue.removeFirst()
            if (!visited.add(parentId)) continue
            inspected++

            val entries = try {
                children(resolver, treeUri, parentId)
            } catch (_: Exception) {
                continue
            }
            for (entry in entries) {
                if (entry.isDirectory) {
                    queue.add(entry.documentId)
                } else {
                    fileCount++
                    if (fileCount >= MAX_DEPOT_FILES_TO_CONFIRM) break
                }
            }
        }
        return fileCount
    }

    private fun children(
        resolver: ContentResolver,
        treeUri: Uri,
        parentDocumentId: String
    ): List<Child> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            treeUri,
            parentDocumentId
        )
        val projection = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE
        )
        val cursor = resolver.query(childrenUri, projection, null, null, null)
            ?: throw IllegalStateException("The selected storage provider did not return a folder listing.")

        return cursor.use {
            val idCol = it.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID)
            val nameCol = it.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME)
            val mimeCol = it.getColumnIndexOrThrow(Document.COLUMN_MIME_TYPE)
            val sizeCol = it.getColumnIndex(Document.COLUMN_SIZE)
            val output = ArrayList<Child>()
            while (it.moveToNext()) {
                val id = it.getString(idCol) ?: continue
                val name = it.getString(nameCol) ?: continue
                val mime = it.getString(mimeCol)
                val size = if (sizeCol >= 0 && !it.isNull(sizeCol)) it.getLong(sizeCol) else -1L
                output.add(Child(id, name, mime == Document.MIME_TYPE_DIR, size))
            }
            output
        }
    }

    private fun String.removeSuffixIgnoreCase(suffix: String): String =
        if (endsWith(suffix, ignoreCase = true)) dropLast(suffix.length) else this
}
