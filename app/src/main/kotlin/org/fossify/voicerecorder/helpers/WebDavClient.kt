package org.fossify.voicerecorder.helpers

import android.util.Xml
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import okio.source
import org.fossify.voicerecorder.models.WebDavFile
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.StringReader
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

data class WebDavModelEntry(
    val name: String,
    val url: String,
    val size: Long,
    val lastModified: Long,
    val isDirectory: Boolean
)

object WebDavClient {
    private const val CONNECT_TIMEOUT_SEC = 15L
    private const val READ_TIMEOUT_SEC = 30L
    private const val DOWNLOAD_READ_TIMEOUT_SEC = 120L
    private const val WRITE_TIMEOUT_SEC = 60L

    private val AUDIO_EXTENSIONS = setOf(
        "m4a", "mp3", "ogg", "opus", "wav", "aac", "amr", "3gp", "flac", "webm", "m4b", "oga"
    )

    private val PROPFIND_TEST_BODY = """
        <?xml version="1.0" encoding="utf-8" ?>
        <d:propfind xmlns:d="DAV:">
            <d:prop>
                <d:resourcetype/>
            </d:prop>
        </d:propfind>
    """.trimIndent()

    private val PROPFIND_LIST_BODY = """
        <?xml version="1.0" encoding="utf-8" ?>
        <d:propfind xmlns:d="DAV:">
            <d:prop>
                <d:resourcetype/>
                <d:getcontentlength/>
                <d:getlastmodified/>
                <d:getcontenttype/>
                <d:displayname/>
            </d:prop>
        </d:propfind>
    """.trimIndent()

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SEC, TimeUnit.SECONDS)
            .writeTimeout(WRITE_TIMEOUT_SEC, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val downloadClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
            .readTimeout(DOWNLOAD_READ_TIMEOUT_SEC, TimeUnit.SECONDS)
            .writeTimeout(WRITE_TIMEOUT_SEC, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    fun isValidServerUrl(rawUrl: String): Boolean {
        return parseDirectoryUrl(rawUrl) != null
    }

    fun buildDirectoryUrl(serverUrl: String, relativeDirPath: String): String? {
        val baseUrl = parseDirectoryUrl(serverUrl) ?: return null
        val segments = relativeDirPath.trim('/').split('/').filter { it.isNotBlank() }
        if (segments.isEmpty()) return baseUrl.toString()
        val builder = baseUrl.newBuilder()
        segments.forEach { builder.addPathSegment(it) }
        builder.addPathSegment("")
        return builder.build().toString()
    }

    fun getRelativeFolderFromFileUrl(rootServerUrl: String, fileUrl: String): String {
        val rootUrl = parseDirectoryUrl(rootServerUrl) ?: return ""
        val itemUrl = parseFileUrl(fileUrl) ?: return ""
        val rootSegments = rootUrl.pathSegments.dropLastWhile { it.isEmpty() }
        val itemSegments = itemUrl.pathSegments.dropLastWhile { it.isEmpty() }
        if (itemSegments.size <= rootSegments.size + 1) return ""
        for (i in rootSegments.indices) {
            if (!itemSegments[i].equals(rootSegments[i], ignoreCase = true)) {
                return ""
            }
        }
        val folderSegments = itemSegments.subList(rootSegments.size, itemSegments.size - 1)
        return folderSegments.joinToString("/")
    }

    private fun parseDirectoryUrl(rawUrl: String): HttpUrl? {
        val trimmed = rawUrl.trim()
        if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return null
        }

        val parsed = trimmed.toHttpUrlOrNull() ?: return null
        if (parsed.host.isBlank()) return null

        val withTrailingSlash = if (trimmed.endsWith("/")) trimmed else "$trimmed/"
        return withTrailingSlash.toHttpUrlOrNull()
    }

    private fun parseFileUrl(rawUrl: String): HttpUrl? {
        val trimmed = rawUrl.trim()
        if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return null
        }
        val parsed = trimmed.toHttpUrlOrNull() ?: return null
        return if (parsed.host.isBlank()) null else parsed
    }

    fun authHeaders(username: String, password: String): Map<String, String> {
        return if (username.isNotEmpty() || password.isNotEmpty()) {
            mapOf("Authorization" to Credentials.basic(username, password, Charsets.UTF_8))
        } else {
            emptyMap()
        }
    }

    private fun Request.Builder.withAuth(username: String, password: String): Request.Builder {
        if (username.isNotEmpty() || password.isNotEmpty()) {
            header("Authorization", Credentials.basic(username, password, Charsets.UTF_8))
        }
        return this
    }

    fun testConnection(serverUrl: String, username: String, password: String): Result<Unit> {
        val baseUrl = parseDirectoryUrl(serverUrl)
            ?: return Result.failure(IllegalArgumentException("Invalid WebDAV URL"))

        val body = PROPFIND_TEST_BODY.toRequestBody("application/xml; charset=utf-8".toMediaTypeOrNull())
        val request = Request.Builder()
            .url(baseUrl)
            .method("PROPFIND", body)
            .header("Depth", "0")
            .withAuth(username, password)
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    Result.success(Unit)
                } else {
                    Result.failure(IOException("HTTP ${response.code} ${response.message}".trim()))
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun listCloudDirectory(
        dirUrl: String,
        username: String,
        password: String
    ): Result<ArrayList<WebDavFile>> {
        val entriesRes = propfindDepthOne(dirUrl, username, password)
        return entriesRes.map { entries ->
            val folders = ArrayList<WebDavFile>()
            val audioFiles = ArrayList<WebDavFile>()
            for (entry in entries) {
                if (entry.name.startsWith(".")) continue
                if (entry.isDirectory) {
                    val folderUrl = if (entry.url.endsWith("/")) entry.url else "${entry.url}/"
                    folders.add(
                        WebDavFile(
                            id = folderUrl.hashCode(),
                            title = entry.name,
                            url = folderUrl,
                            lastModified = entry.lastModified,
                            size = 0L,
                            contentType = "inode/directory",
                            isDirectory = true
                        )
                    )
                } else {
                    val ext = entry.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                    val isAudio = AUDIO_EXTENSIONS.contains(ext) ||
                        entry.contentType.startsWith("audio/", ignoreCase = true)
                    if (isAudio) {
                        audioFiles.add(
                            WebDavFile(
                                id = entry.url.hashCode(),
                                title = entry.name,
                                url = entry.url,
                                lastModified = entry.lastModified,
                                size = entry.size,
                                contentType = entry.contentType,
                                isDirectory = false
                            )
                        )
                    }
                }
            }
            folders.sortBy { it.title.lowercase(Locale.ROOT) }
            audioFiles.sortWith(compareByDescending<WebDavFile> { it.lastModified }.thenByDescending { it.title })
            ArrayList<WebDavFile>(folders.size + audioFiles.size).apply {
                addAll(folders)
                addAll(audioFiles)
            }
        }
    }

    fun listAudioFiles(
        serverUrl: String,
        username: String,
        password: String
    ): Result<ArrayList<WebDavFile>> {
        return listCloudDirectory(serverUrl, username, password).map { items ->
            ArrayList(items.filter { !it.isDirectory })
        }
    }

    data class CloudTimelineListing(
        val files: ArrayList<WebDavFile>,
        val folderTags: List<String>
    )

    fun listCloudTimelineRecursive(
        dirUrl: String,
        username: String,
        password: String,
        maxSubfolders: Int = 24
    ): Result<CloudTimelineListing> {
        return listCloudDirectory(dirUrl, username, password).map { rootItems ->
            val collected = ArrayList<WebDavFile>()
            val tags = LinkedHashSet<String>()
            val folders = rootItems.filter { it.isDirectory }.take(maxSubfolders)

            for (item in rootItems) {
                if (!item.isDirectory) {
                    collected.add(item)
                }
            }

            for (folder in folders) {
                tags.add(folder.title)
                val subRes = listCloudDirectory(folder.url, username, password)
                subRes.onSuccess { subItems ->
                    for (sub in subItems) {
                        if (!sub.isDirectory) {
                            collected.add(sub.copy(folderTag = folder.title))
                        } else {
                            tags.add(sub.title)
                            val deepRes = listCloudDirectory(sub.url, username, password)
                            deepRes.onSuccess { deepItems ->
                                for (deep in deepItems) {
                                    if (!deep.isDirectory) {
                                        collected.add(deep.copy(folderTag = sub.title))
                                    }
                                }
                            }
                        }
                    }
                }
            }

            collected.sortWith(compareByDescending<WebDavFile> { it.lastModified }.thenByDescending { it.title })
            CloudTimelineListing(collected, tags.toList())
        }
    }

    fun listFilesByExtensions(
        serverUrl: String,
        username: String,
        password: String,
        extensions: Set<String>
    ): Result<ArrayList<WebDavModelEntry>> {
        val normalizedExts = extensions.map { it.lowercase(Locale.ROOT).removePrefix(".") }.toSet()
        return propfindDepthOne(serverUrl, username, password).map { entries ->
            val list = entries
                .filter { !it.isDirectory }
                .filter { entry ->
                    val ext = entry.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                    normalizedExts.contains(ext)
                }
                .map {
                    WebDavModelEntry(
                        name = it.name,
                        url = it.url,
                        size = it.size,
                        lastModified = it.lastModified,
                        isDirectory = false
                    )
                }
                .sortedBy { it.name.lowercase(Locale.ROOT) }
            ArrayList(list)
        }
    }

    fun listSubdirectories(
        serverUrl: String,
        username: String,
        password: String
    ): Result<ArrayList<WebDavModelEntry>> {
        return propfindDepthOne(serverUrl, username, password).map { entries ->
            val list = entries
                .filter { it.isDirectory }
                .map {
                    WebDavModelEntry(
                        name = it.name,
                        url = if (it.url.endsWith("/")) it.url else "${it.url}/",
                        size = it.size,
                        lastModified = it.lastModified,
                        isDirectory = true
                    )
                }
                .sortedBy { it.name.lowercase(Locale.ROOT) }
            ArrayList(list)
        }
    }

    fun listAllFilesInDirectory(
        dirUrl: String,
        username: String,
        password: String
    ): Result<ArrayList<WebDavModelEntry>> {
        return propfindDepthOne(dirUrl, username, password).map { entries ->
            val list = entries
                .filter { !it.isDirectory }
                .map {
                    WebDavModelEntry(
                        name = it.name,
                        url = it.url,
                        size = it.size,
                        lastModified = it.lastModified,
                        isDirectory = false
                    )
                }
                .sortedBy { it.name.lowercase(Locale.ROOT) }
            ArrayList(list)
        }
    }

    fun createDirectoryPath(
        serverUrl: String,
        relativeDirPath: String,
        username: String,
        password: String
    ): Result<Unit> {
        val baseUrl = parseDirectoryUrl(serverUrl)
            ?: return Result.failure(IllegalArgumentException("Invalid WebDAV URL"))
        val segments = relativeDirPath.trim('/').split('/').filter { it.isNotBlank() }
        if (segments.isEmpty()) return Result.success(Unit)

        var currentBuilder = baseUrl.newBuilder()
        for (segment in segments) {
            currentBuilder.addPathSegment(segment)
            val dirUrl = currentBuilder.build().newBuilder().addPathSegment("").build()
            val mkcolReq = Request.Builder()
                .url(dirUrl)
                .method("MKCOL", null)
                .withAuth(username, password)
                .build()
            try {
                client.newCall(mkcolReq).execute().use { response ->
                    val code = response.code
                    val ok = response.isSuccessful || code == 405 || code == 301 || code == 302 || code == 308
                    if (!ok) {
                        return Result.failure(IOException("MKCOL HTTP $code ${response.message}".trim()))
                    }
                }
            } catch (e: Exception) {
                return Result.failure(e)
            }
            currentBuilder = dirUrl.newBuilder()
        }
        return Result.success(Unit)
    }

    fun uploadFileToRelativeFolder(
        serverUrl: String,
        relativeDirPath: String,
        username: String,
        password: String,
        filename: String,
        mimeType: String,
        contentLength: Long,
        openStream: () -> InputStream?
    ): Result<Unit> {
        val cleanRelative = relativeDirPath.trim('/')
        if (cleanRelative.isNotEmpty()) {
            val mkResult = createDirectoryPath(serverUrl, cleanRelative, username, password)
            if (mkResult.isFailure) return mkResult
        }
        val targetDirUrl = buildDirectoryUrl(serverUrl, cleanRelative)
            ?: return Result.failure(IllegalArgumentException("Invalid WebDAV URL"))
        return uploadFile(
            serverUrl = targetDirUrl,
            username = username,
            password = password,
            filename = filename,
            mimeType = mimeType,
            contentLength = contentLength,
            openStream = openStream
        )
    }

    fun moveRemotePath(
        serverUrl: String,
        sourceRelativePath: String,
        destRelativePath: String,
        isDirectory: Boolean,
        username: String,
        password: String
    ): Result<Unit> {
        val baseUrl = parseDirectoryUrl(serverUrl)
            ?: return Result.failure(IllegalArgumentException("Invalid WebDAV URL"))
        val srcSegments = sourceRelativePath.trim('/').split('/').filter { it.isNotBlank() }
        val dstSegments = destRelativePath.trim('/').split('/').filter { it.isNotBlank() }
        if (srcSegments.isEmpty() || dstSegments.isEmpty()) {
            return Result.failure(IllegalArgumentException("Invalid relative WebDAV path"))
        }

        if (dstSegments.size > 1) {
            val parentRelative = dstSegments.dropLast(1).joinToString("/")
            val mkResult = createDirectoryPath(serverUrl, parentRelative, username, password)
            if (mkResult.isFailure) return mkResult
        }

        val srcBuilder = baseUrl.newBuilder()
        srcSegments.forEach { srcBuilder.addPathSegment(it) }
        if (isDirectory) srcBuilder.addPathSegment("")
        val srcUrl = srcBuilder.build()

        val dstBuilder = baseUrl.newBuilder()
        dstSegments.forEach { dstBuilder.addPathSegment(it) }
        if (isDirectory) dstBuilder.addPathSegment("")
        val dstUrl = dstBuilder.build()

        if (srcUrl == dstUrl) return Result.success(Unit)

        val request = Request.Builder()
            .url(srcUrl)
            .method("MOVE", null)
            .header("Destination", dstUrl.toString())
            .header("Overwrite", "T")
            .withAuth(username, password)
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful || response.code == 404) {
                    Result.success(Unit)
                } else {
                    Result.failure(IOException("MOVE HTTP ${response.code} ${response.message}".trim()))
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun deleteRemotePath(
        serverUrl: String,
        relativePath: String,
        isDirectory: Boolean,
        username: String,
        password: String
    ): Result<Unit> {
        val baseUrl = parseDirectoryUrl(serverUrl)
            ?: return Result.failure(IllegalArgumentException("Invalid WebDAV URL"))
        val segments = relativePath.trim('/').split('/').filter { it.isNotBlank() }
        if (segments.isEmpty()) {
            return Result.failure(IllegalArgumentException("Invalid relative WebDAV path"))
        }
        val builder = baseUrl.newBuilder()
        segments.forEach { builder.addPathSegment(it) }
        if (isDirectory) builder.addPathSegment("")
        return deleteFile(builder.build().toString(), username, password)
    }

    private fun propfindDepthOne(
        serverUrl: String,
        username: String,
        password: String
    ): Result<List<ParsedEntry>> {
        val baseUrl = parseDirectoryUrl(serverUrl)
            ?: return Result.failure(IllegalArgumentException("Invalid WebDAV URL"))

        val body = PROPFIND_LIST_BODY.toRequestBody("application/xml; charset=utf-8".toMediaTypeOrNull())
        val request = Request.Builder()
            .url(baseUrl)
            .method("PROPFIND", body)
            .header("Depth", "1")
            .withAuth(username, password)
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return Result.failure(IOException("HTTP ${response.code} ${response.message}".trim()))
                }
                val xmlText = response.body?.string().orEmpty()
                Result.success(parsePropfindXmlEntries(xmlText, baseUrl))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun uploadFile(
        serverUrl: String,
        username: String,
        password: String,
        filename: String,
        mimeType: String,
        contentLength: Long,
        openStream: () -> InputStream?
    ): Result<Unit> {
        val baseUrl = parseDirectoryUrl(serverUrl)
            ?: return Result.failure(IllegalArgumentException("Invalid WebDAV URL"))

        val targetUrl = baseUrl.newBuilder()
            .addPathSegment(filename)
            .build()

        val mediaType = mimeType.ifBlank { "application/octet-stream" }.toMediaTypeOrNull()
        val requestBody = object : RequestBody() {
            override fun contentType() = mediaType

            override fun contentLength(): Long = if (contentLength > 0L) contentLength else -1L

            override fun writeTo(sink: BufferedSink) {
                val stream = openStream() ?: throw IOException("Unable to open recording stream")
                stream.use { input ->
                    sink.writeAll(input.source())
                }
            }
        }

        val request = Request.Builder()
            .url(targetUrl)
            .put(requestBody)
            .withAuth(username, password)
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    Result.success(Unit)
                } else {
                    Result.failure(IOException("HTTP ${response.code} ${response.message}".trim()))
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun deleteFile(fileUrl: String, username: String, password: String): Result<Unit> {
        val targetUrl = parseFileUrl(fileUrl)
            ?: return Result.failure(IllegalArgumentException("Invalid file URL"))

        val request = Request.Builder()
            .url(targetUrl)
            .delete()
            .withAuth(username, password)
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful || response.code == 404) {
                    Result.success(Unit)
                } else {
                    Result.failure(IOException("HTTP ${response.code} ${response.message}".trim()))
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun renameFile(
        fileUrl: String,
        newFilename: String,
        username: String,
        password: String
    ): Result<String> {
        val sourceUrl = parseFileUrl(fileUrl)
            ?: return Result.failure(IllegalArgumentException("Invalid file URL"))

        val isDir = fileUrl.endsWith("/")
        val cleanSegments = sourceUrl.pathSegments.dropLastWhile { it.isEmpty() }
        val parentSegments = if (cleanSegments.isNotEmpty()) cleanSegments.dropLast(1) else emptyList()
        val destBuilder = sourceUrl.newBuilder()
        for (i in sourceUrl.pathSize - 1 downTo 0) {
            destBuilder.removePathSegment(i)
        }
        parentSegments.forEach { segment ->
            if (segment.isNotEmpty()) {
                destBuilder.addPathSegment(segment)
            }
        }
        destBuilder.addPathSegment(newFilename)
        if (isDir) {
            destBuilder.addPathSegment("")
        }
        val destUrl = destBuilder.build()

        val request = Request.Builder()
            .url(sourceUrl)
            .method("MOVE", null)
            .header("Destination", destUrl.toString())
            .header("Overwrite", "F")
            .withAuth(username, password)
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    Result.success(destUrl.toString())
                } else {
                    Result.failure(IOException("HTTP ${response.code} ${response.message}".trim()))
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun downloadToFile(
        fileUrl: String,
        username: String,
        password: String,
        targetFile: File
    ): Result<File> {
        return downloadToFileWithProgress(
            fileUrl = fileUrl,
            username = username,
            password = password,
            targetFile = targetFile,
            isCancelled = { false },
            onProgress = { _, _ -> }
        )
    }

    fun downloadToFileWithProgress(
        fileUrl: String,
        username: String,
        password: String,
        targetFile: File,
        isCancelled: () -> Boolean,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): Result<File> {
        val sourceUrl = parseFileUrl(fileUrl)
            ?: return Result.failure(IllegalArgumentException("Invalid file URL"))

        val request = Request.Builder()
            .url(sourceUrl)
            .get()
            .withAuth(username, password)
            .build()

        val partFile = File(targetFile.parentFile, "${targetFile.name}.part")
        return try {
            downloadClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return Result.failure(IOException("HTTP ${response.code} ${response.message}".trim()))
                }
                val body = response.body ?: return Result.failure(IOException("Empty response body"))
                val totalBytes = body.contentLength()
                targetFile.parentFile?.mkdirs()
                if (partFile.exists()) partFile.delete()

                val buffer = ByteArray(32 * 1024)
                var downloaded = 0L
                body.byteStream().use { input ->
                    partFile.outputStream().use { output ->
                        while (true) {
                            if (isCancelled()) {
                                throw IOException("Cancelled")
                            }
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            onProgress(downloaded, totalBytes)
                        }
                        output.flush()
                    }
                }
                if (targetFile.exists()) targetFile.delete()
                if (!partFile.renameTo(targetFile)) {
                    partFile.copyTo(targetFile, overwrite = true)
                    partFile.delete()
                }
                Result.success(targetFile)
            }
        } catch (e: Exception) {
            partFile.delete()
            Result.failure(e)
        }
    }

    private data class ParsedEntry(
        val name: String,
        val url: String,
        val lastModified: Long,
        val size: Long,
        val contentType: String,
        val isDirectory: Boolean
    )

    private fun parsePropfindXmlEntries(xmlText: String, baseUrl: HttpUrl): List<ParsedEntry> {
        val result = ArrayList<ParsedEntry>()
        if (xmlText.isBlank()) return result

        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        parser.setInput(StringReader(xmlText))

        var inResponse = false
        var inPropstat = false
        var inProp = false
        var inResourceType = false

        var href = ""
        var displayName = ""
        var contentLength = 0L
        var lastModified = 0L
        var contentType = ""
        var isCollection = false

        var propStatStatus = ""
        var psDisplayName = ""
        var psContentLength = -1L
        var psLastModified = -1L
        var psContentType = ""
        var psIsCollection = false

        val baseNormalizedPath = baseUrl.encodedPath.trimEnd('/')

        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT) {
            val tagName = parser.name?.substringAfter(':')?.lowercase(Locale.ROOT).orEmpty()
            when (eventType) {
                XmlPullParser.DOCDECL -> {
                    throw IOException("Unsupported XML declaration")
                }

                XmlPullParser.START_TAG -> {
                    when (tagName) {
                        "response" -> {
                            inResponse = true
                            href = ""
                            displayName = ""
                            contentLength = 0L
                            lastModified = 0L
                            contentType = ""
                            isCollection = false
                        }

                        "propstat" -> if (inResponse) {
                            inPropstat = true
                            propStatStatus = ""
                            psDisplayName = ""
                            psContentLength = -1L
                            psLastModified = -1L
                            psContentType = ""
                            psIsCollection = false
                        }

                        "prop" -> if (inPropstat) {
                            inProp = true
                        }

                        "resourcetype" -> if (inProp) {
                            inResourceType = true
                        }

                        "collection" -> if (inResourceType) {
                            psIsCollection = true
                        }

                        "href" -> if (inResponse && !inPropstat) {
                            href = safeNextText(parser).trim()
                        }

                        "status" -> if (inPropstat && !inProp) {
                            propStatStatus = safeNextText(parser).trim()
                        }

                        "displayname" -> if (inProp) {
                            psDisplayName = safeNextText(parser).trim()
                        }

                        "getcontentlength" -> if (inProp) {
                            psContentLength = safeNextText(parser).trim().toLongOrNull() ?: -1L
                        }

                        "getlastmodified" -> if (inProp) {
                            psLastModified = parseHttpDate(safeNextText(parser).trim())
                        }

                        "getcontenttype" -> if (inProp) {
                            psContentType = safeNextText(parser).trim()
                        }
                    }
                }

                XmlPullParser.END_TAG -> {
                    when (tagName) {
                        "resourcetype" -> inResourceType = false
                        "prop" -> inProp = false
                        "propstat" -> {
                            if (inPropstat) {
                                val isOk = propStatStatus.isEmpty() || propStatStatus.contains(" 200 ")
                                if (isOk) {
                                    if (psDisplayName.isNotEmpty()) displayName = psDisplayName
                                    if (psContentLength >= 0L) contentLength = psContentLength
                                    if (psLastModified > 0L) lastModified = psLastModified
                                    if (psContentType.isNotEmpty()) contentType = psContentType
                                    if (psIsCollection) isCollection = true
                                }
                                inPropstat = false
                            }
                        }

                        "response" -> {
                            if (inResponse && href.isNotEmpty()) {
                                val resolvedUrl = baseUrl.resolve(href)
                                if (resolvedUrl != null) {
                                    val resolvedPath = resolvedUrl.encodedPath.trimEnd('/')
                                    val isBaseItself = resolvedPath == baseNormalizedPath
                                    if (!isBaseItself) {
                                        val rawSegment = resolvedUrl.encodedPathSegments
                                            .lastOrNull { it.isNotEmpty() }
                                            .orEmpty()
                                        val decodedSegment = try {
                                            URLDecoder.decode(rawSegment, "UTF-8")
                                        } catch (_: Exception) {
                                            rawSegment
                                        }
                                        val title = decodedSegment.ifBlank { displayName }
                                        val dirFlag = isCollection || href.endsWith("/")
                                        if (title.isNotBlank()) {
                                            result.add(
                                                ParsedEntry(
                                                    name = title,
                                                    url = resolvedUrl.toString(),
                                                    lastModified = lastModified,
                                                    size = contentLength,
                                                    contentType = contentType,
                                                    isDirectory = dirFlag
                                                )
                                            )
                                        }
                                    }
                                }
                            }
                            inResponse = false
                        }
                    }
                }
            }
            eventType = parser.next()
        }
        return result
    }

    private fun safeNextText(parser: XmlPullParser): String {
        return try {
            parser.nextText()
        } catch (_: Exception) {
            ""
        }
    }

    private fun parseHttpDate(dateText: String): Long {
        if (dateText.isBlank()) return 0L
        val patterns = listOf(
            "EEE, dd MMM yyyy HH:mm:ss zzz",
            "EEE, dd MMM yyyy HH:mm:ss Z",
            "EEEE, dd-MMM-yy HH:mm:ss zzz",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ssXXX"
        )
        for (pattern in patterns) {
            try {
                val sdf = SimpleDateFormat(pattern, Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("GMT")
                }
                val parsed = sdf.parse(dateText)
                if (parsed != null) return parsed.time
            } catch (_: Exception) {
            }
        }
        return 0L
    }
}
