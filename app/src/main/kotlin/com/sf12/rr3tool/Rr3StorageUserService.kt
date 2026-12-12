package com.sf12.rr3tool

import android.os.ParcelFileDescriptor
import java.io.FileOutputStream
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.nio.charset.StandardCharsets

class Rr3StorageUserService : IRr3StorageService.Stub() {
    override fun getUid(): Int = android.os.Process.myUid()

    override fun findRr3Depot(): String {
        val storageRoots = listOf("/storage/emulated/0", "/mnt/user/0/primary", "/data/media/0")
        for (storageRoot in storageRoots) {
            val androidData = File(storageRoot, "Android/data")
            val packages = androidData.listFiles()
                ?.filter { it.isDirectory }
                ?.sortedWith(
                    compareBy<File> {
                        when (it.name.lowercase()) {
                            "com.ea.games.r3_row" -> 0
                            "com.ea.games.r3_na" -> 1
                            "com.ea.games.r3_cn" -> 2
                            else -> 3
                        }
                    }.thenBy { it.name }
                )
                ?: continue
            for (packageFolder in packages) {
                val depot = File(packageFolder, "files/.depot")
                if (depot.isDirectory && hasAtLeastOneFile(depot)) return depot.canonicalPath
            }
        }
        return ""
    }

    override fun listFiles(depotPath: String): ParcelFileDescriptor {
        val depot = validateDepot(depotPath)
        val pipe = ParcelFileDescriptor.createPipe()
        Thread({
            ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { output ->
                depot.walkTopDown()
                    .onEnter { directory -> directory == depot || !directory.name.equals(".rr3tool", ignoreCase = true) }
                    .filter { it.isFile }.forEach { file ->
                    // Include length with each path so the Android index can
                    // show byte sizes without opening every asset.
                    val record = file.length().toString() + "\t" + file.canonicalPath + "\n"
                    output.write(record.toByteArray(StandardCharsets.UTF_8))
                }
            }
        }, "rr3-shizuku-list").apply { isDaemon = true }.start()
        return pipe[0]
    }

    override fun openFile(depotPath: String, filePath: String): ParcelFileDescriptor {
        val depot = validateDepot(depotPath)
        val file = File(filePath).canonicalFile
        val rootPrefix = depot.canonicalPath.trimEnd(File.separatorChar) + File.separator
        if (!file.path.startsWith(rootPrefix) || !file.isFile) {
            throw SecurityException("The requested file is outside the selected RR3 .depot folder.")
        }
        val pipe = ParcelFileDescriptor.createPipe()
        Thread({
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { output ->
                    FileInputStream(file).use { input -> input.copyTo(output, 256 * 1024) }
                }
            } catch (error: Exception) {
                Log.e("RR3StorageService", "Failed to stream RR3 file", error)
                runCatching { pipe[1].close() }
            }
        }, "rr3-shizuku-read").apply { isDaemon = true }.start()
        return pipe[0]
    }

    private fun validateDepot(depotPath: String): File {
        val depot = File(depotPath).canonicalFile
        val validPath = Regex(
            "^(/storage/emulated/[0-9]+|/mnt/user/[0-9]+/primary|/data/media/[0-9]+)/Android/data/[^/]+/files/\\.depot$"
        ).matches(depot.path)
        if (!validPath || !depot.isDirectory) {
            throw SecurityException("Only an installed RR3 Android/data/.../files/.depot folder can be accessed.")
        }
        return depot
    }

    private fun hasAtLeastOneFile(depot: File): Boolean =
        runCatching { depot.walkTopDown().any { it.isFile } }.getOrDefault(false)

    override fun deleteCarFolders(depotPath: String, modelFolder: String, carDataFile: String): Int {
        if (modelFolder.isBlank() || modelFolder == "." || modelFolder == ".." ||
            '/' in modelFolder || '\\' in modelFolder || modelFolder.contains("..")) {
            throw SecurityException("Invalid RR3 model folder.")
        }
        if (carDataFile.isBlank() || '/' in carDataFile || '\\' in carDataFile || carDataFile.contains("..")) {
            throw SecurityException("Invalid per-car data filename.")
        }
        val depot = validateDepot(depotPath)
        val vehiclesRoot = File(depot, "vehicles").canonicalFile
        val targets = listOf(
            File(vehiclesRoot, modelFolder),
            File(vehiclesRoot, "data/$carDataFile"),
            File(vehiclesRoot, "data/liveries/$modelFolder.liveries.bin.nct")
        )
        var deleted = 0
        for (target in targets) {
            val canonical = target.canonicalFile
            val prefix = vehiclesRoot.path.trimEnd(File.separatorChar) + File.separator
            if (!canonical.path.startsWith(prefix)) {
                throw SecurityException("Refusing to delete a path outside vehicles/.")
            }
            if (!canonical.exists()) continue
            if (canonical.isDirectory) {
                if (!canonical.deleteRecursively()) throw IllegalStateException("Could not completely remove " + target.path + ".")
            } else {
                if (!canonical.isFile) throw IllegalStateException("Expected a car asset file: " + target.path)
                if (!canonical.delete()) throw IllegalStateException("Could not remove " + target.path + ".")
            }
            deleted++
        }
        if (deleted == 0) throw IllegalStateException("No matching car folders or data file were found.")
        return deleted
    }

    override fun writeFile(depotPath: String, relativePath: String, input: ParcelFileDescriptor, createOnly: Boolean) {
        if (relativePath.isBlank() || relativePath.startsWith("/") ||
            relativePath.split('/').any { it.isBlank() || it == "." || it == ".." }) {
            throw SecurityException("Invalid RR3 depot-relative file path.")
        }
        val depot = validateDepot(depotPath)
        val prefix = depot.path.trimEnd(File.separatorChar) + File.separator
        val target = File(depot, relativePath).canonicalFile
        if (!target.path.startsWith(prefix)) {
            throw SecurityException("The requested RR3 file is outside the selected depot.")
        }
        val parent = target.parentFile?.canonicalFile
            ?: throw SecurityException("The requested RR3 file has no parent directory.")
        if (parent.path != depot.path && !parent.path.startsWith(prefix)) {
            throw SecurityException("The requested RR3 parent directory is outside the selected depot.")
        }
        if (!parent.isDirectory && !parent.mkdirs()) {
            throw IllegalStateException("Could not create the depot directory for " + relativePath + ".")
        }
        if (target.exists() && !target.isFile) {
            throw IllegalStateException("A directory already exists at the requested file path.")
        }
        if (createOnly && target.exists()) {
            throw IllegalStateException("An unindexed file already exists at the requested path.")
        }
        val temporary = File(parent, ".${target.name}.rr3tool-${System.nanoTime()}.tmp")
        try {
            ParcelFileDescriptor.AutoCloseInputStream(input).use { source ->
                FileOutputStream(temporary, false).use { destination ->
                    source.copyTo(destination, 256 * 1024)
                    destination.fd.sync()
                }
            }
            try {
                if (createOnly) {
                    java.nio.file.Files.move(
                        temporary.toPath(), target.toPath(),
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE
                    )
                } else {
                    java.nio.file.Files.move(
                        temporary.toPath(), target.toPath(),
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING
                    )
                }
            } catch (error: java.nio.file.AtomicMoveNotSupportedException) {
                throw IllegalStateException(
                    "This depot filesystem does not support atomic file replacement. " +
                        "The existing RR3 file was left untouched.",
                    error
                )
            }
        } finally {
            temporary.delete()
        }
    }

    override fun deleteFile(depotPath: String, relativePath: String) {
        if (relativePath.isBlank() || relativePath.startsWith("/") ||
            relativePath.split('/').any { it.isBlank() || it == "." || it == ".." }) {
            throw SecurityException("Invalid RR3 depot-relative file path.")
        }
        val depot = validateDepot(depotPath)
        val target = File(depot, relativePath).canonicalFile
        val prefix = depot.path.trimEnd(File.separatorChar) + File.separator
        if (!target.path.startsWith(prefix)) {
            throw SecurityException("The requested RR3 file is outside the selected depot.")
        }
        if (!target.exists()) return
        if (!target.isFile || !target.delete()) {
            throw IllegalStateException("Could not remove the newly created depot file: " + relativePath + ".")
        }
    }
    override fun destroy() {
        System.exit(0)
    }
}
