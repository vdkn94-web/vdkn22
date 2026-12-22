package com.example.davgallery.data

import android.util.Base64
import com.example.davgallery.DavGalleryLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit


private class WebDavHttpException(
    val statusCode: Int,
    message: String
) : IOException(message)

data class DavEntry(
    val name: String,
    val href: String,
    val isDirectory: Boolean,
    val size: Long,
    val contentType: String,
    val modified: String
) {
    private val extension
        get() = name.substringAfterLast('.', "").lowercase()

    val isImage
        get() = contentType.startsWith("image/") ||
                extension in setOf(
            "jpg", "jpeg", "png", "gif", "webp",
            "heic", "bmp", "avif", "tif", "tiff"
        )

    val isVideo
        get() = contentType.startsWith("video/") ||
                extension in setOf(
            "mp4", "mkv", "mov", "webm", "avi",
            "m4v", "3gp", "mpeg", "mpg"
        )
}

data class DavServer(
    val name: String,
    val url: String,
    val username: String,
    val password: String,
    val allowInsecureTls: Boolean = false
)

class WebDavClient(val server: DavServer) {

    private val baseUrl = normalizeUrl(server.url)

    private val auth = "Basic " + Base64.encodeToString(
        "${server.username}:${server.password}".toByteArray(Charsets.UTF_8),
        Base64.NO_WRAP
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(0, TimeUnit.MILLISECONDS)
        .followRedirects(true)
        .build()

    private fun httpOperationError(action: String, response: okhttp3.Response): IOException {
        val details = runCatching { response.body?.string()?.trim().orEmpty() }.getOrDefault("")
        val suffix = if (details.isNotBlank()) "\nОтвет сервера: ${details.take(2500)}" else ""
        return IOException("$action: HTTP ${response.code} ${response.message}$suffix")
    }

    private fun normalizeUrl(raw: String): String {
        val value = raw.trim().let {
            if (
                it.startsWith("http://", true) ||
                it.startsWith("https://", true)
            ) {
                it
            } else {
                "https://$it"
            }
        }

        val uri = URI(value)

        require(uri.scheme == "http" || uri.scheme == "https") {
            "Поддерживаются только HTTP и HTTPS"
        }

        require(!uri.host.isNullOrBlank()) {
            "Проверьте домен или IP-адрес"
        }

        return value.trimEnd('/') + "/"
    }

    private fun encodePath(path: String): String =
        path.trim('/')
            .split('/')
            .filter(String::isNotBlank)
            .joinToString("/") {
                URLEncoder.encode(it, "UTF-8").replace("+", "%20")
            }

    fun url(path: String): String =
        baseUrl + encodePath(path)

    fun absoluteUrlForHref(href: String): String {
        val base = URI(baseUrl)
        val resolved = base.resolve(href)

        require(
            resolved.scheme.equals(base.scheme, ignoreCase = true) &&
                    resolved.host.equals(base.host, ignoreCase = true) &&
                    effectivePort(resolved) == effectivePort(base)
        ) {
            "Сервер вернул ссылку на другой адрес; запрос заблокирован"
        }

        return resolved.toString()
    }

    private fun effectivePort(uri: URI): Int =
        if (uri.port >= 0) {
            uri.port
        } else if (uri.scheme.equals("https", true)) {
            443
        } else {
            80
        }

    fun authorizationHeader() = auth

    // Получение списка файлов и папок
    suspend fun list(path: String): List<DavEntry> =
        withContext(Dispatchers.IO) {

            val target = if (path.isBlank()) {
                baseUrl
            } else {
                url(path).let {
                    if (it.endsWith('/')) it else "$it/"
                }
            }

            val xml = """
                <?xml version="1.0" encoding="utf-8"?>
                <d:propfind xmlns:d="DAV:">
                    <d:prop>
                        <d:resourcetype/>
                        <d:getcontentlength/>
                        <d:getcontenttype/>
                        <d:getlastmodified/>
                    </d:prop>
                </d:propfind>
            """.trimIndent()

            val body = xml.toRequestBody(
                "application/xml; charset=utf-8".toMediaTypeOrNull()
            )

            val request = Request.Builder()
                .url(target)
                .header("Authorization", auth)
                .header("Depth", "1")
                .method("PROPFIND", body)
                .build()

            client.newCall(request).execute().use { response ->

                if (!response.isSuccessful && response.code != 207) {
                    throw WebDavHttpException(
                        response.code,
                        "WebDAV ${response.code}: ${response.message}"
                    )
                }

                parseMultiStatus(
                    response.body?.byteStream()
                        ?: error("Пустой ответ сервера"),
                    target
                )
            }
        }

    // Поиск файлов и папок
    suspend fun search(
        query: String,
        startPath: String = "",
        maxDirectories: Int = 1500
    ): List<Pair<String, DavEntry>> =
        withContext(Dispatchers.IO) {

            val needle = query.trim()

            if (needle.isEmpty()) {
                return@withContext emptyList()
            }

            val queue = ArrayDeque<String>()
            val visited = mutableSetOf<String>()
            val matches = mutableListOf<Pair<String, DavEntry>>()

            queue.add(startPath)

            while (queue.isNotEmpty() && visited.size < maxDirectories) {
                val current = queue.removeFirst()

                if (!visited.add(current)) continue

                val children = try {
                    list(current)
                } catch (e: WebDavHttpException) {
                    if (e.statusCode == 403 && current != startPath) {
                        continue
                    }
                    throw e
                }

                children.forEach { entry ->

                    val childPath = listOf(
                        current.trim('/'),
                        entry.name
                    )
                        .filter(String::isNotBlank)
                        .joinToString("/")

                    if (entry.name.contains(needle, ignoreCase = true)) {
                        matches += childPath to entry
                    }

                    if (entry.isDirectory) {
                        queue.add(childPath)
                    }
                }
            }

            matches
        }

    // Скачивание файла
    suspend fun download(
        entry: DavEntry,
        destination: File
    ) = downloadHref(entry.href, destination)

    suspend fun downloadHref(
        href: String,
        destination: File
    ) = withContext(Dispatchers.IO) {

        destination.parentFile?.mkdirs()

        val request = Request.Builder()
            .url(absoluteUrlForHref(href))
            .header("Authorization", auth)
            .get()
            .build()

        client.newCall(request).execute().use { response ->

            if (!response.isSuccessful) {
                error("Скачивание не удалось: HTTP ${response.code}")
            }

            val body = response.body ?: error("Пустой файл")

            destination.outputStream().buffered().use { output ->
                body.byteStream().use {
                    it.copyTo(output)
                }
            }
        }
    }

    /**
     * Загружает начало файла для быстрого создания видеопревью.
     * Фиксирует, поддерживает ли WebDAV-сервер Range (HTTP 206) или
     * возвращает весь файл (HTTP 200), чтобы это было видно в логах Android.
     */
    suspend fun downloadPrefix(
        entry: DavEntry,
        destination: File,
        maxBytes: Long = 4L * 1024L * 1024L
    ): Long = withContext(Dispatchers.IO) {
        require(maxBytes > 0L) { "maxBytes должен быть больше нуля" }
        destination.parentFile?.mkdirs()

        val request = Request.Builder()
            .url(absoluteUrlForHref(entry.href))
            .header("Authorization", auth)
            .header("Range", "bytes=0-${maxBytes - 1}")
            .get()
            .build()

        val startedAt = System.currentTimeMillis()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw WebDavHttpException(
                    response.code,
                    "Чтение начала файла не удалось: HTTP ${response.code}"
                )
            }

            val body = response.body ?: error("Пустой ответ сервера")
            var copied = 0L
            destination.outputStream().buffered().use { output ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (copied < maxBytes) {
                        val wanted = minOf(buffer.size.toLong(), maxBytes - copied).toInt()
                        val count = input.read(buffer, 0, wanted)
                        if (count <= 0) break
                        output.write(buffer, 0, count)
                        copied += count
                    }
                }
            }
            android.util.Log.i(
                "DavGallery",
                "Video Range ${entry.name}: HTTP ${response.code}, " +
                    "Content-Range=${response.header("Content-Range")}, " +
                    "bytes=$copied, elapsed=${System.currentTimeMillis() - startedAt}ms"
            )
            copied
        }
    }

    // Загрузка файла на сервер
    suspend fun upload(
        path: String,
        fileName: String,
        source: File
    ) = withContext(Dispatchers.IO) {
        require(source.exists() && source.isFile) { "Файл для загрузки не найден" }
        require(source.canRead()) { "Нет доступа к локальному файлу для загрузки" }
        validateNewName(fileName)

        val targetPath = listOf(path.trim('/'), fileName)
            .filter(String::isNotBlank)
            .joinToString("/")
        val targetUrl = url(targetPath)
        DavGalleryLog.write("WebDAV PUT start path='${targetPath}' bytes=${source.length()}")

        val request = Request.Builder()
            .url(targetUrl)
            .header("Authorization", auth)
            .header("Content-Type", "application/octet-stream")
            .put(source.asRequestBody("application/octet-stream".toMediaTypeOrNull()))
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                val exception = httpOperationError("Загрузка не удалась", response)
                DavGalleryLog.write("WebDAV PUT error path='${targetPath}': ${exception.message}")
                throw exception
            }
            DavGalleryLog.write("WebDAV PUT success path='${targetPath}' HTTP ${response.code}")
        }
    }

    // Создание папки
    suspend fun createDirectory(path: String) =
        withContext(Dispatchers.IO) {
            require(path.isNotBlank()) { "Укажите имя папки" }
            val target = url(path).trimEnd('/') + "/"
            val request = Request.Builder()
                .url(target)
                .header("Authorization", auth)
                .method("MKCOL", null)
                .build()

            DavGalleryLog.write("WebDAV MKCOL start path='${path.trim('/')}')")
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    // 405 иногда означает, что коллекция уже существует.
                    if (response.code == 405) {
                        val parent = path.trim('/').substringBeforeLast('/', "")
                        val name = path.trim('/').substringAfterLast('/')
                        val exists = runCatching {
                            list(parent).any { it.isDirectory && it.name == name }
                        }.getOrDefault(false)
                        if (exists) return@withContext
                    }
                    val exception = httpOperationError("Не удалось создать папку", response)
                    DavGalleryLog.write("WebDAV MKCOL error path='${path.trim('/')}': ${exception.message}")
                    throw exception
                }
                DavGalleryLog.write("WebDAV MKCOL success path='${path.trim('/')}') HTTP ${response.code}")
            }
        }

    // Удаление файла или папки
    suspend fun delete(entry: DavEntry) =
        withContext(Dispatchers.IO) {

            val request = Request.Builder()
                .url(absoluteUrlForHref(entry.href))
                .header("Authorization", auth)
                .delete()
                .build()

            DavGalleryLog.write("WebDAV DELETE start href='${entry.href}'")
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    val exception = httpOperationError("Удаление не удалось", response)
                    DavGalleryLog.write("WebDAV DELETE error href='${entry.href}': ${exception.message}")
                    throw exception
                }
                DavGalleryLog.write("WebDAV DELETE success href='${entry.href}' HTTP ${response.code}")
            }
        }

    // Проверка нового имени
    private fun validateNewName(name: String) {
        require(name.isNotBlank()) {
            "Имя не может быть пустым"
        }

        require(
            name != "." &&
                    name != ".." &&
                    !name.contains("/") &&
                    !name.contains("\\")
        ) {
            "Недопустимое имя файла или папки"
        }
    }

    // Переименование файла или папки
    suspend fun rename(
        entry: DavEntry,
        newName: String
    ) = withContext(Dispatchers.IO) {

        validateNewName(newName)

        val source = absoluteUrlForHref(entry.href)
        val normalizedSource = source.trimEnd('/')

        val parent = normalizedSource.substringBeforeLast('/') + "/"

        val encodedName = URLEncoder.encode(
            newName,
            "UTF-8"
        ).replace("+", "%20")

        val destination = parent + encodedName +
                (if (entry.isDirectory) "/" else "")

        require(normalizedSource != destination.trimEnd('/')) {
            "Новое имя совпадает со старым"
        }

        val request = Request.Builder()
            .url(source)
            .header("Authorization", auth)
            .header("Destination", destination)
            .header("Overwrite", "F")
            .method("MOVE", null)
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw httpOperationError("Переименование не удалось", response)
            }
        }
    }

    // Перемещение файла или папки
    suspend fun move(
        entry: DavEntry,
        destinationFolder: String
    ) = withContext(Dispatchers.IO) {

        val source = absoluteUrlForHref(entry.href)

        val targetPath = listOf(
            destinationFolder.trim('/'),
            entry.name
        )
            .filter(String::isNotBlank)
            .joinToString("/")

        val destination = url(targetPath) +
                (if (entry.isDirectory) "/" else "")

        require(source.trimEnd('/') != destination.trimEnd('/')) {
            "Источник и место назначения совпадают"
        }

        val request = Request.Builder()
            .url(source)
            .header("Authorization", auth)
            .header("Destination", destination)
            .header("Overwrite", "F")
            .method("MOVE", null)
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw httpOperationError("Перемещение не удалось", response)
            }
        }
    }

    // Копирование файла или папки
    suspend fun copy(
        entry: DavEntry,
        destinationFolder: String
    ) = withContext(Dispatchers.IO) {

        val source = absoluteUrlForHref(entry.href)

        val targetPath = listOf(
            destinationFolder.trim('/'),
            entry.name
        )
            .filter(String::isNotBlank)
            .joinToString("/")

        val destination = url(targetPath) +
                (if (entry.isDirectory) "/" else "")

        val request = Request.Builder()
            .url(source)
            .header("Authorization", auth)
            .header("Destination", destination)
            .header("Overwrite", "F")
            .header(
                "Depth",
                if (entry.isDirectory) "infinity" else "0"
            )
            .method("COPY", null)
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw httpOperationError("Копирование не удалось", response)
            }
        }
    }

    // Разбор ответа WebDAV
    private fun parseMultiStatus(
        input: java.io.InputStream,
        requestedUrl: String
    ): List<DavEntry> {

        val parser = XmlPullParserFactory.newInstance().newPullParser().apply {
            setInput(input, "UTF-8")
        }

        val entries = mutableListOf<DavEntry>()

        var insideResponse = false
        var insideResourceType = false
        var href = ""
        var size = 0L
        var type = ""
        var modified = ""
        var directory = false
        var activeTag = ""

        while (parser.eventType != XmlPullParser.END_DOCUMENT) {

            when (parser.eventType) {

                XmlPullParser.START_TAG -> {
                    val tag = parser.name.substringAfter(':').lowercase()
                    activeTag = tag

                    if (tag == "response") {
                        insideResponse = true
                        href = ""
                        size = 0L
                        type = ""
                        modified = ""
                        directory = false
                    }

                    if (tag == "resourcetype") {
                        insideResourceType = true
                    }

                    if (tag == "collection" && insideResourceType) {
                        directory = true
                    }
                }

                XmlPullParser.TEXT,
                XmlPullParser.CDSECT -> {

                    if (insideResponse) {
                        val value = parser.text.orEmpty().trim()

                        when (activeTag) {
                            "href" -> if (value.isNotEmpty()) href += value
                            "getcontentlength" ->
                                size = value.toLongOrNull() ?: size
                            "getcontenttype" -> type = value
                            "getlastmodified" -> modified = value
                        }
                    }
                }

                XmlPullParser.END_TAG -> {
                    val tag = parser.name.substringAfter(':').lowercase()

                    if (tag == "resourcetype") {
                        insideResourceType = false
                    }

                    if (tag == "response") {

                        val absolute = try {
                            URI(requestedUrl).resolve(href).normalize()
                        } catch (_: Exception) {
                            null
                        }

                        val requested = try {
                            URI(requestedUrl).normalize()
                                .path.trimEnd('/')
                        } catch (_: Exception) {
                            ""
                        }

                        val entryPath = absolute?.path?.trimEnd('/') ?: ""

                        if (href.isNotBlank() && entryPath != requested) {

                            val decodedPath = try {
                                URLDecoder.decode(entryPath, "UTF-8")
                            } catch (_: Exception) {
                                entryPath
                            }

                            val name = decodedPath.substringAfterLast('/')

                            if (name.isNotBlank()) {
                                entries += DavEntry(
                                    name,
                                    absolute.toString(),
                                    directory,
                                    size,
                                    type,
                                    modified
                                )
                            }
                        }

                        insideResponse = false
                    }

                    activeTag = ""
                }
            }

            parser.next()
        }

        return entries
            .distinctBy { it.href }
            .sortedWith(
                compareByDescending<DavEntry> { it.isDirectory }
                    .thenBy { it.name.lowercase() }
            )
    }
}