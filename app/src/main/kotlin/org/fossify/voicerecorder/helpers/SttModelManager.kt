package org.fossify.voicerecorder.helpers

import android.content.Context
import org.fossify.voicerecorder.extensions.config
import java.io.File
import java.io.IOException
import java.util.Locale

enum class SttModelType {
    WHISPER_BIN,
    ONNX_TRANSDUCER
}

data class LocalSttModel(
    val id: String,
    val displayName: String,
    val type: SttModelType,
    val sizeBytes: Long,
    val primaryPath: File
)

data class RemoteModelItem(
    val id: String,
    val displayName: String,
    val type: SttModelType,
    val remoteUrl: String,
    val sizeBytes: Long,
    val isDownloaded: Boolean,
    val localSizeBytes: Long
)

object SttModelManager {
    private const val ROOT_DIR = "stt_models"
    private const val BIN_DIR = "bin"
    private const val ONNX_DIR = "onnx"

    fun getBinRootDir(context: Context): File {
        return File(File(context.filesDir, ROOT_DIR), BIN_DIR).apply { mkdirs() }
    }

    fun getOnnxRootDir(context: Context): File {
        return File(File(context.filesDir, ROOT_DIR), ONNX_DIR).apply { mkdirs() }
    }

    fun listDownloadedModels(context: Context): List<LocalSttModel> {
        val list = ArrayList<LocalSttModel>()
        list.addAll(listDownloadedBinModels(context))
        list.addAll(listDownloadedOnnxModels(context))
        return list
    }

    fun listDownloadedBinModels(context: Context): List<LocalSttModel> {
        val dir = getBinRootDir(context)
        val files = dir.listFiles().orEmpty()
        return files
            .filter { it.isFile && it.name.lowercase(Locale.ROOT).endsWith(".bin") && it.length() > 0L }
            .sortedBy { it.name.lowercase(Locale.ROOT) }
            .map { file ->
                LocalSttModel(
                    id = "bin:${file.name}",
                    displayName = file.name.removeSuffix(".bin"),
                    type = SttModelType.WHISPER_BIN,
                    sizeBytes = file.length(),
                    primaryPath = file
                )
            }
    }

    fun listDownloadedOnnxModels(context: Context): List<LocalSttModel> {
        val dir = getOnnxRootDir(context)
        val subdirs = dir.listFiles().orEmpty()
        val result = ArrayList<LocalSttModel>()
        for (sub in subdirs) {
            if (!sub.isDirectory) continue
            val files = sub.listFiles().orEmpty().filter { it.isFile && it.length() > 0L }
            val hasEncoder = files.any {
                val n = it.name.lowercase(Locale.ROOT)
                n == "encoder-int8.onnx" || (n.startsWith("encoder") && n.endsWith(".onnx"))
            }
            val hasDecoder = files.any {
                val n = it.name.lowercase(Locale.ROOT)
                n == "decoder-joint-int8.onnx" || (n.startsWith("decoder") && n.endsWith(".onnx"))
            }
            if (hasEncoder && hasDecoder) {
                val totalSize = files.sumOf { it.length() }
                result.add(
                    LocalSttModel(
                        id = "onnx:${sub.name}",
                        displayName = "${sub.name} (ONNX)",
                        type = SttModelType.ONNX_TRANSDUCER,
                        sizeBytes = totalSize,
                        primaryPath = sub
                    )
                )
            }
        }
        return result.sortedBy { it.displayName.lowercase(Locale.ROOT) }
    }

    fun getModelById(context: Context, modelId: String): LocalSttModel? {
        if (modelId.isBlank()) return null
        return listDownloadedModels(context).firstOrNull { it.id == modelId }
    }

    fun deleteModel(context: Context, modelId: String): Boolean {
        val model = getModelById(context, modelId) ?: return false
        val deleted = if (model.primaryPath.isDirectory) {
            model.primaryPath.deleteRecursively()
        } else {
            model.primaryPath.delete()
        }
        if (deleted && context.config.selectedSttModelId == modelId) {
            val next = listDownloadedModels(context).firstOrNull()?.id.orEmpty()
            context.config.selectedSttModelId = next
        }
        return deleted
    }

    fun fetchRemoteModelsWithStatus(
        context: Context,
        type: SttModelType
    ): Result<List<RemoteModelItem>> {
        val cfg = context.config
        return when (type) {
            SttModelType.WHISPER_BIN -> {
                val localByName = listDownloadedBinModels(context).associateBy { it.primaryPath.name }
                if (!cfg.isWhisperWebDavConfigured()) {
                    val localsOnly = localByName.values.map {
                        RemoteModelItem(
                            id = it.id,
                            displayName = it.displayName,
                            type = SttModelType.WHISPER_BIN,
                            remoteUrl = "",
                            sizeBytes = it.sizeBytes,
                            isDownloaded = true,
                            localSizeBytes = it.sizeBytes
                        )
                    }
                    return Result.success(localsOnly)
                }

                val remoteRes = WebDavClient.listFilesByExtensions(
                    serverUrl = cfg.whisperWebDavUrl,
                    username = cfg.whisperWebDavUsername,
                    password = cfg.whisperWebDavPassword,
                    extensions = setOf("bin")
                )
                remoteRes.map { entries ->
                    val merged = ArrayList<RemoteModelItem>()
                    val seenNames = HashSet<String>()
                    for (entry in entries) {
                        seenNames.add(entry.name)
                        val local = localByName[entry.name]
                        merged.add(
                            RemoteModelItem(
                                id = "bin:${entry.name}",
                                displayName = entry.name.removeSuffix(".bin"),
                                type = SttModelType.WHISPER_BIN,
                                remoteUrl = entry.url,
                                sizeBytes = if (entry.size > 0L) entry.size else (local?.sizeBytes ?: 0L),
                                isDownloaded = local != null,
                                localSizeBytes = local?.sizeBytes ?: 0L
                            )
                        )
                    }
                    for ((name, local) in localByName) {
                        if (!seenNames.contains(name)) {
                            merged.add(
                                RemoteModelItem(
                                    id = local.id,
                                    displayName = local.displayName,
                                    type = SttModelType.WHISPER_BIN,
                                    remoteUrl = "",
                                    sizeBytes = local.sizeBytes,
                                    isDownloaded = true,
                                    localSizeBytes = local.sizeBytes
                                )
                            )
                        }
                    }
                    merged
                }
            }

            SttModelType.ONNX_TRANSDUCER -> {
                val localByFolder = listDownloadedOnnxModels(context).associateBy { it.primaryPath.name }
                if (!cfg.isOnnxWebDavConfigured()) {
                    val localsOnly = localByFolder.values.map {
                        RemoteModelItem(
                            id = it.id,
                            displayName = it.primaryPath.name,
                            type = SttModelType.ONNX_TRANSDUCER,
                            remoteUrl = "",
                            sizeBytes = it.sizeBytes,
                            isDownloaded = true,
                            localSizeBytes = it.sizeBytes
                        )
                    }
                    return Result.success(localsOnly)
                }

                val dirsRes = WebDavClient.listSubdirectories(
                    serverUrl = cfg.onnxWebDavUrl,
                    username = cfg.onnxWebDavUsername,
                    password = cfg.onnxWebDavPassword
                )
                dirsRes.map { entries ->
                    val merged = ArrayList<RemoteModelItem>()
                    val seenFolders = HashSet<String>()
                    for (entry in entries) {
                        seenFolders.add(entry.name)
                        val local = localByFolder[entry.name]
                        merged.add(
                            RemoteModelItem(
                                id = "onnx:${entry.name}",
                                displayName = entry.name,
                                type = SttModelType.ONNX_TRANSDUCER,
                                remoteUrl = entry.url,
                                sizeBytes = if (local != null) local.sizeBytes else entry.size,
                                isDownloaded = local != null,
                                localSizeBytes = local?.sizeBytes ?: 0L
                            )
                        )
                    }
                    for ((folderName, local) in localByFolder) {
                        if (!seenFolders.contains(folderName)) {
                            merged.add(
                                RemoteModelItem(
                                    id = local.id,
                                    displayName = folderName,
                                    type = SttModelType.ONNX_TRANSDUCER,
                                    remoteUrl = "",
                                    sizeBytes = local.sizeBytes,
                                    isDownloaded = true,
                                    localSizeBytes = local.sizeBytes
                                )
                            )
                        }
                    }
                    merged
                }
            }
        }
    }

    fun downloadModel(
        context: Context,
        item: RemoteModelItem,
        isCancelled: () -> Boolean,
        onProgress: (percent: Int) -> Unit
    ): Result<LocalSttModel> {
        val cfg = context.config
        return when (item.type) {
            SttModelType.WHISPER_BIN -> {
                val fileName = item.id.removePrefix("bin:")
                val destFile = File(getBinRootDir(context), fileName)
                val res = WebDavClient.downloadToFileWithProgress(
                    fileUrl = item.remoteUrl,
                    username = cfg.whisperWebDavUsername,
                    password = cfg.whisperWebDavPassword,
                    targetFile = destFile,
                    isCancelled = isCancelled,
                    onProgress = { dl, total ->
                        val denom = if (total > 0L) total else item.sizeBytes
                        val pct = if (denom > 0L) ((dl * 100L) / denom).toInt().coerceIn(0, 100) else 0
                        onProgress(pct)
                    }
                )
                res.map { file ->
                    val model = LocalSttModel(
                        id = item.id,
                        displayName = file.name.removeSuffix(".bin"),
                        type = SttModelType.WHISPER_BIN,
                        sizeBytes = file.length(),
                        primaryPath = file
                    )
                    if (cfg.selectedSttModelId.isBlank()) {
                        cfg.selectedSttModelId = model.id
                    }
                    model
                }
            }

            SttModelType.ONNX_TRANSDUCER -> {
                val folderName = item.id.removePrefix("onnx:")
                val finalDir = File(getOnnxRootDir(context), folderName)
                val stagingDir = File(getOnnxRootDir(context), ".staging_$folderName").apply {
                    deleteRecursively()
                    mkdirs()
                }
                try {
                    val listRes = WebDavClient.listAllFilesInDirectory(
                        dirUrl = item.remoteUrl,
                        username = cfg.onnxWebDavUsername,
                        password = cfg.onnxWebDavPassword
                    )
                    val remoteFiles = listRes.getOrElse {
                        stagingDir.deleteRecursively()
                        return Result.failure(it)
                    }
                    if (remoteFiles.isEmpty()) {
                        stagingDir.deleteRecursively()
                        return Result.failure(IOException("No files inside ONNX folder $folderName"))
                    }

                    val hasEncoder = remoteFiles.any {
                        val n = it.name.lowercase(Locale.ROOT)
                        n == "encoder-int8.onnx" || (n.startsWith("encoder") && n.endsWith(".onnx"))
                    }
                    val hasDecoder = remoteFiles.any {
                        val n = it.name.lowercase(Locale.ROOT)
                        n == "decoder-joint-int8.onnx" || (n.startsWith("decoder") && n.endsWith(".onnx"))
                    }
                    if (!hasEncoder || !hasDecoder) {
                        stagingDir.deleteRecursively()
                        return Result.failure(
                            IOException("Folder missing encoder-int8.onnx or decoder-joint-int8.onnx")
                        )
                    }

                    val totalKnownBytes = remoteFiles.sumOf { it.size.coerceAtLeast(0L) }
                    var completedBytes = 0L

                    for ((idx, rf) in remoteFiles.withIndex()) {
                        if (isCancelled()) {
                            throw IOException("Cancelled")
                        }
                        val target = File(stagingDir, rf.name)
                        val dlRes = WebDavClient.downloadToFileWithProgress(
                            fileUrl = rf.url,
                            username = cfg.onnxWebDavUsername,
                            password = cfg.onnxWebDavPassword,
                            targetFile = target,
                            isCancelled = isCancelled,
                            onProgress = { dl, fileTotal ->
                                val pct = if (totalKnownBytes > 0L) {
                                    (((completedBytes + dl) * 100L) / totalKnownBytes).toInt().coerceIn(0, 100)
                                } else {
                                    val fileFrac = if (fileTotal > 0L) dl.toFloat() / fileTotal else 0f
                                    (((idx + fileFrac) / remoteFiles.size) * 100f).toInt().coerceIn(0, 100)
                                }
                                onProgress(pct)
                            }
                        )
                        if (dlRes.isFailure) {
                            throw dlRes.exceptionOrNull() ?: IOException("Failed downloading ${rf.name}")
                        }
                        completedBytes += target.length()
                    }

                    if (finalDir.exists()) {
                        finalDir.deleteRecursively()
                    }
                    if (!stagingDir.renameTo(finalDir)) {
                        stagingDir.copyRecursively(finalDir, overwrite = true)
                        stagingDir.deleteRecursively()
                    }

                    val totalSize = finalDir.listFiles().orEmpty().sumOf { it.length() }
                    val model = LocalSttModel(
                        id = item.id,
                        displayName = "$folderName (ONNX)",
                        type = SttModelType.ONNX_TRANSDUCER,
                        sizeBytes = totalSize,
                        primaryPath = finalDir
                    )
                    if (cfg.selectedSttModelId.isBlank()) {
                        cfg.selectedSttModelId = model.id
                    }
                    Result.success(model)
                } catch (e: Exception) {
                    stagingDir.deleteRecursively()
                    Result.failure(e)
                }
            }
        }
    }

    fun importLocalModelFromFile(
        context: Context,
        source: File,
        expectedType: SttModelType? = null
    ): Result<LocalSttModel> {
        if (!source.exists()) {
            return Result.failure(IOException("Source does not exist: ${source.absolutePath}"))
        }
        return try {
            if (source.isDirectory) {
                if (expectedType == SttModelType.WHISPER_BIN) {
                    val binInside = source.listFiles().orEmpty()
                        .firstOrNull { it.isFile && it.name.lowercase(Locale.ROOT).endsWith(".bin") && it.length() > 0L }
                        ?: return Result.failure(IOException("No .bin file found in ${source.name}"))
                    return importBinFile(context, binInside)
                }
                return importOnnxDirectory(context, source)
            }

            val lowerName = source.name.lowercase(Locale.ROOT)
            when {
                lowerName.endsWith(".bin") -> {
                    if (expectedType == SttModelType.ONNX_TRANSDUCER) {
                        return Result.failure(IOException("Selected file is .bin, expected ONNX model"))
                    }
                    importBinFile(context, source)
                }

                lowerName.endsWith(".onnx") -> {
                    if (expectedType == SttModelType.WHISPER_BIN) {
                        return Result.failure(IOException("Selected file is .onnx, expected .bin file"))
                    }
                    val parent = source.parentFile
                        ?: return Result.failure(IOException("Invalid ONNX folder"))
                    importOnnxDirectory(context, parent)
                }

                lowerName.endsWith(".zip") -> importFromZipFile(context, source, expectedType)

                else -> Result.failure(IOException("Unsupported model format: ${source.name}"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun importBinFile(context: Context, sourceFile: File): Result<LocalSttModel> {
        if (!sourceFile.exists() || sourceFile.length() <= 0L) {
            return Result.failure(IOException("Empty or missing .bin file"))
        }
        val destFile = File(getBinRootDir(context), sourceFile.name)
        val tmpFile = File(getBinRootDir(context), ".import_${System.currentTimeMillis()}_${sourceFile.name}")
        return try {
            sourceFile.inputStream().use { input ->
                tmpFile.outputStream().use { out ->
                    input.copyTo(out)
                    out.flush()
                }
            }
            if (destFile.exists()) destFile.delete()
            if (!tmpFile.renameTo(destFile)) {
                tmpFile.copyTo(destFile, overwrite = true)
                tmpFile.delete()
            }
            val model = LocalSttModel(
                id = "bin:${destFile.name}",
                displayName = destFile.name.removeSuffix(".bin"),
                type = SttModelType.WHISPER_BIN,
                sizeBytes = destFile.length(),
                primaryPath = destFile
            )
            context.config.selectedSttModelId = model.id
            Result.success(model)
        } catch (e: Exception) {
            tmpFile.delete()
            Result.failure(e)
        }
    }

    private fun importOnnxDirectory(context: Context, sourceDir: File): Result<LocalSttModel> {
        val modelSourceDir = resolveOnnxFolderCandidate(sourceDir)
            ?: return Result.failure(IOException("Missing encoder/decoder .onnx files in ${sourceDir.name}"))

        val folderName = modelSourceDir.name.ifBlank { "onnx_model" }
        val finalDir = File(getOnnxRootDir(context), folderName)
        val stagingDir = File(getOnnxRootDir(context), ".import_onnx_${System.currentTimeMillis()}").apply {
            deleteRecursively()
            mkdirs()
        }

        return try {
            val filesToCopy = modelSourceDir.listFiles().orEmpty().filter { file ->
                if (!file.isFile || file.length() <= 0L) return@filter false
                val n = file.name.lowercase(Locale.ROOT)
                n.endsWith(".onnx") || n.endsWith(".txt") || n.endsWith(".json") ||
                    n.endsWith(".yaml") || n.endsWith(".yml") || n.endsWith(".model") ||
                    n.endsWith(".vocab")
            }
            if (filesToCopy.isEmpty()) {
                stagingDir.deleteRecursively()
                return Result.failure(IOException("No valid ONNX model files found"))
            }

            for (f in filesToCopy) {
                val target = File(stagingDir, f.name)
                f.inputStream().use { input ->
                    target.outputStream().use { out ->
                        input.copyTo(out)
                        out.flush()
                    }
                }
            }

            if (finalDir.exists()) {
                finalDir.deleteRecursively()
            }
            if (!stagingDir.renameTo(finalDir)) {
                stagingDir.copyRecursively(finalDir, overwrite = true)
                stagingDir.deleteRecursively()
            }

            val totalSize = finalDir.listFiles().orEmpty().sumOf { it.length() }
            val model = LocalSttModel(
                id = "onnx:$folderName",
                displayName = "$folderName (ONNX)",
                type = SttModelType.ONNX_TRANSDUCER,
                sizeBytes = totalSize,
                primaryPath = finalDir
            )
            context.config.selectedSttModelId = model.id
            Result.success(model)
        } catch (e: Exception) {
            stagingDir.deleteRecursively()
            Result.failure(e)
        }
    }

    private fun resolveOnnxFolderCandidate(dir: File): File? {
        if (!dir.exists() || !dir.isDirectory) return null
        if (hasEncoderAndDecoderFiles(dir)) return dir
        val subDirs = dir.listFiles().orEmpty().filter { it.isDirectory && !it.name.startsWith(".") }
        for (sub in subDirs) {
            if (hasEncoderAndDecoderFiles(sub)) return sub
        }
        return null
    }

    private fun hasEncoderAndDecoderFiles(dir: File): Boolean {
        val files = dir.listFiles().orEmpty().filter { it.isFile && it.length() > 0L }
        val hasEncoder = files.any {
            val n = it.name.lowercase(Locale.ROOT)
            n == "encoder-int8.onnx" || (n.startsWith("encoder") && n.endsWith(".onnx"))
        }
        val hasDecoder = files.any {
            val n = it.name.lowercase(Locale.ROOT)
            n == "decoder-joint-int8.onnx" || (n.startsWith("decoder") && n.endsWith(".onnx"))
        }
        return hasEncoder && hasDecoder
    }

    private fun importFromZipFile(
        context: Context,
        zipFile: File,
        expectedType: SttModelType?
    ): Result<LocalSttModel> {
        val stagingRoot = File(context.cacheDir, "stt_zip_import_${System.currentTimeMillis()}").apply {
            deleteRecursively()
            mkdirs()
        }
        return try {
            val stagingCanonical = stagingRoot.canonicalPath + File.separator
            java.util.zip.ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    val outFile = File(stagingRoot, entry.name)
                    if (!outFile.canonicalPath.startsWith(stagingCanonical)) {
                        throw SecurityException("Invalid zip entry: ${entry.name}")
                    }
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        outFile.outputStream().use { out ->
                            zis.copyTo(out)
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }

            if (expectedType != SttModelType.ONNX_TRANSDUCER) {
                val binFile = stagingRoot.walkTopDown()
                    .firstOrNull { it.isFile && it.name.lowercase(Locale.ROOT).endsWith(".bin") && it.length() > 0L }
                if (binFile != null) {
                    return importBinFile(context, binFile)
                }
            }

            if (expectedType != SttModelType.WHISPER_BIN) {
                val onnxDir = stagingRoot.walkTopDown()
                    .firstOrNull { it.isDirectory && hasEncoderAndDecoderFiles(it) }
                if (onnxDir != null) {
                    val cleanZipName = zipFile.name.removeSuffix(".zip")
                    val targetDir = if (onnxDir == stagingRoot) {
                        File(stagingRoot, cleanZipName).apply {
                            mkdirs()
                            onnxDir.listFiles().orEmpty()
                                .filter { it.isFile }
                                .forEach { it.copyTo(File(this, it.name), overwrite = true) }
                        }
                    } else {
                        onnxDir
                    }
                    return importOnnxDirectory(context, targetDir)
                }
            }

            Result.failure(IOException("Zip does not contain a supported .bin or ONNX model"))
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            stagingRoot.deleteRecursively()
        }
    }
}
