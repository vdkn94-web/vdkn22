package com.example.davgallery

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.example.davgallery.data.DavEntry
import com.example.davgallery.data.WebDavClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

private fun videoCacheSha256(value: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray())
        .joinToString("") { "%02x".format(it) }

internal object VideoFrameCache {
    private val cache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    private val semaphore = Semaphore(6)
    private val keyLocks = ConcurrentHashMap<String, Mutex>()

    fun get(key: String): Bitmap? = cache.get(key)

    internal fun buildServerThumbUrl(remoteMediaUrl: String): String? {
        return try {
            val uri = URI(remoteMediaUrl)
            val rawPath = uri.rawPath ?: return null
            val lastDot = rawPath.lastIndexOf('.')
            val pathWithoutExt = if (lastDot > rawPath.lastIndexOf('/')) {
                rawPath.substring(0, lastDot)
            } else {
                rawPath
            }
            val normalizedPath = if (pathWithoutExt.startsWith("/")) pathWithoutExt else "/$pathWithoutExt"
            val thumbRawPath = "/_thumbs$normalizedPath.jpg"

            URI(
                uri.scheme,
                uri.rawAuthority,
                null,
                null,
                null
            ).toString() + thumbRawPath
        } catch (_: Exception) {
            null
        }
    }

    private fun downloadThumbBitmap(thumbUrl: String, authorizationHeader: String): Bitmap? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(thumbUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000
                readTimeout = 8000
                if (authorizationHeader.isNotBlank()) {
                    setRequestProperty("Authorization", authorizationHeader)
                }
            }
            if (connection.responseCode in 200..299) {
                connection.inputStream.use { stream ->
                    BitmapFactory.decodeStream(stream)
                }
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    suspend fun load(
        key: String,
        remoteUrl: String,
        authorizationHeader: String,
        diskCacheDir: File
    ): Bitmap? {
        return keyLocks.getOrPut(key) { Mutex() }.withLock {
            cache.get(key)?.let { return@withLock it }

            semaphore.withPermit {
                cache.get(key)?.let { return@withPermit it }

                withContext(Dispatchers.IO) {
                    if (!diskCacheDir.exists()) {
                        diskCacheDir.mkdirs()
                    }

                    val diskFile = File(diskCacheDir, videoCacheSha256(key) + ".jpg")

                    if (diskFile.exists()) {
                        val saved = BitmapFactory.decodeFile(diskFile.absolutePath)
                        if (saved != null) {
                            cache.put(key, saved)
                            return@withContext saved
                        } else {
                            diskFile.delete()
                        }
                    }

                    val thumbUrl = buildServerThumbUrl(remoteUrl) ?: return@withContext null
                    val bitmap = downloadThumbBitmap(thumbUrl, authorizationHeader) ?: return@withContext null

                    runCatching {
                        FileOutputStream(diskFile).use { output ->
                            bitmap.compress(Bitmap.CompressFormat.JPEG, 80, output)
                            output.flush()
                        }
                        diskFile.setLastModified(System.currentTimeMillis())
                        trimDiskCache(diskCacheDir)
                    }

                    cache.put(key, bitmap)
                    bitmap
                }
            }
        }
    }

    private fun trimDiskCache(directory: File) {
        val files = directory.listFiles()
            ?.filter { it.isFile && it.extension == "jpg" }
            ?.sortedBy { it.lastModified() }
            ?: return

        var total = files.sumOf { it.length() }

        for (file in files) {
            if (total <= 300L * 1024L * 1024L) break
            val size = file.length()
            if (file.delete()) {
                total -= size
            }
        }
    }
}

@Suppress("UNUSED_PARAMETER")
@Composable
internal fun VideoThumbnail(
    item: DavEntry,
    client: WebDavClient,
    local: File?
) {
    val context = LocalContext.current
    val diskCacheDir = remember(context) {
        File(context.cacheDir, "video_thumbnails")
    }

    val remoteUrl = remember(item.href, client) {
        client.absoluteUrlForHref(item.href)
    }

    val authHeader = remember(client) {
        client.authorizationHeader()
    }

    val cacheKey = remember(item.href, item.size, item.modified) {
        "${item.href}|${item.size}|${item.modified}|server-thumb-v1"
    }

    var frame by remember(cacheKey) {
        mutableStateOf(VideoFrameCache.get(cacheKey))
    }

    LaunchedEffect(cacheKey) {
        frame = VideoFrameCache.load(
            key = cacheKey,
            remoteUrl = remoteUrl,
            authorizationHeader = authHeader,
            diskCacheDir = diskCacheDir
        )
    }

    Box(
        Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        frame?.let { bitmap ->
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = item.name,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop
            )
        }

        Icon(
            Icons.Rounded.PlayCircle,
            null,
            modifier = Modifier.size(58.dp),
            tint = Color.White
        )

        Text(
            "ВИДЕО",
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(8.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(Color.Black.copy(.55f))
                .padding(horizontal = 6.dp, vertical = 3.dp),
            color = Color.White,
            style = MaterialTheme.typography.labelSmall
        )
    }
}

@Suppress("UNUSED_PARAMETER")
@Composable
internal fun VideoThumbnailPreloader(
    items: List<DavEntry>,
    client: WebDavClient,
    localFileFor: (DavEntry) -> File?
) {
}
