
package com.example.davgallery

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import androidx.annotation.OptIn
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.example.davgallery.data.DavEntry
import com.example.davgallery.data.WebDavClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.concurrent.Executor

private val AUDIO_EXTENSIONS = setOf(
    "mp3", "m4a", "aac", "flac", "ogg", "opus",
    "wav", "wma", "ape", "aiff", "alac"
)

private data class AudioTrackInfo(
    val entry: DavEntry,
    val title: String,
    val artist: String,
    val album: String,
    val artwork: Bitmap?
)

/** Сохраняет уже прочитанные треки между переходами по вкладкам. */
private object AudioLibraryCache {
    private val values = mutableMapOf<String, List<AudioTrackInfo>>()

    @Synchronized fun get(key: String): List<AudioTrackInfo>? = values[key]
    @Synchronized fun put(key: String, tracks: List<AudioTrackInfo>) {
        values[key] = tracks.toList()
    }
    @Synchronized fun clear(key: String) { values.remove(key) }
}

private fun DavEntry.isAudioFile(): Boolean =
    !isDirectory && (
            contentType.startsWith("audio/", ignoreCase = true) ||
                    name.substringAfterLast('.', "").lowercase() in AUDIO_EXTENSIONS
            )

private fun joinDavPath(parent: String, child: String): String =
    listOf(parent.trim('/'), child.trim('/'))
        .filter { it.isNotBlank() }
        .joinToString("/")

private fun Bitmap.toArtworkBytes(): ByteArray? {
    return runCatching {
        val output = ByteArrayOutputStream()
        compress(Bitmap.CompressFormat.JPEG, 85, output)
        output.toByteArray()
    }.getOrNull()
}

/*
 * Первый этап:
 * только ищем музыкальные файлы и сразу возвращаем их названия.
 * Обложки и метаданные здесь не загружаются.
 */
private suspend fun scanAudioFolder(
    client: WebDavClient,
    rootPath: String
): List<AudioTrackInfo> = withContext(Dispatchers.IO) {

    val queue = ArrayDeque<String>()
    val visited = mutableSetOf<String>()
    val audioEntries = mutableListOf<DavEntry>()

    queue.add(rootPath)

    while (queue.isNotEmpty() && visited.size < 2500) {
        val folder = queue.removeFirst()

        if (!visited.add(folder)) continue

        val children = client.list(folder)

        children.forEach { entry ->
            if (entry.isDirectory) {
                queue.add(joinDavPath(folder, entry.name))
            } else if (entry.isAudioFile()) {
                audioEntries.add(entry)
            }
        }
    }

    audioEntries
        .distinctBy { it.href }
        .sortedBy { it.name.lowercase() }
        .map { entry ->
            AudioTrackInfo(
                entry = entry,
                title = entry.name.substringBeforeLast('.'),
                artist = "Загрузка информации...",
                album = "",
                artwork = null
            )
        }
}

/*
 * Второй этап:
 * отдельно читаем название, исполнителя, альбом и обложку.
 */
private suspend fun readAudioMetadata(
    client: WebDavClient,
    entry: DavEntry,
    context: Context,
    serverKey: String,
    prefs: android.content.SharedPreferences
): AudioTrackInfo {
    val fallback = AudioTrackInfo(
        entry = entry,
        title = entry.name.substringBeforeLast('.'),
        artist = "Неизвестный исполнитель",
        album = "Неизвестный альбом",
        artwork = null
    )
    val digest = MessageDigest.getInstance("SHA-256")
        .digest("${entry.href}|${entry.size}|${entry.modified}".toByteArray())
        .joinToString("") { "%02x".format(it) }
    val titleKey = "meta_${digest}_title"
    val artistKey = "meta_${digest}_artist"
    val albumKey = "meta_${digest}_album"
    val artworkFile = File(context.filesDir, "audio_artwork/$serverKey/$digest.jpg")

    // Сначала используем сохранённые теги и обложку — повторный вход не обращается к файлу на сервере.
    if (prefs.getBoolean("meta_${digest}_ready", false)) {
        DavGalleryLog.write("Audio metadata cache hit: ${entry.name}")
        val cachedArtwork = withContext(Dispatchers.IO) {
            artworkFile.takeIf { it.exists() }?.let { file -> BitmapFactory.decodeFile(file.absolutePath) }
        }
        return AudioTrackInfo(
            entry,
            prefs.getString(titleKey, fallback.title) ?: fallback.title,
            prefs.getString(artistKey, fallback.artist) ?: fallback.artist,
            prefs.getString(albumKey, fallback.album) ?: fallback.album,
            cachedArtwork
        )
    }

    val tempFile = File(context.cacheDir, "audio-meta-$digest.tmp")
    val usePrefix = entry.name.substringAfterLast('.', "").equals("mp3", ignoreCase = true)
    return try {
        // Читаем теги из локального файла: некоторые WebDAV-серверы и контейнеры
        // некорректно отвечают на seek-запросы MediaMetadataRetriever по HTTP.
        // StreamResetException иногда бывает временным — повторяем скачивание.
        var downloadError: Exception? = null
        var downloaded = false
        for (attempt in 0..2) {
            try {
                tempFile.delete()
                if (usePrefix) {
                    val bytesRead = client.downloadPrefix(entry, tempFile, 4L * 1024L * 1024L)
                    DavGalleryLog.write("Audio metadata prefix: ${entry.name}; bytes=$bytesRead/${entry.size}")
                } else {
                    client.download(entry, tempFile)
                }
                if (!tempFile.exists() || tempFile.length() == 0L) {
                    throw java.io.IOException("Сервер вернул пустой аудиофайл")
                }
                downloaded = true
                if (attempt > 0) DavGalleryLog.write("Audio metadata download recovered: ${entry.name}; attempt=${attempt + 1}")
                break
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                downloadError = e
                tempFile.delete()
                DavGalleryLog.write("Audio metadata retry ${attempt + 1}/3 ${entry.name}: ${e.javaClass.simpleName}: ${e.message}")
                if (attempt < 2) delay(500L * (attempt + 1))
            }
        }
        if (!downloaded) throw (downloadError ?: java.io.IOException("Не удалось скачать аудиофайл"))

        suspend fun readMetadataFromTemp(): AudioTrackInfo = withContext(Dispatchers.IO) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(tempFile.absolutePath)
                val title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                    ?.takeIf { it.isNotBlank() } ?: fallback.title
                val artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                    ?.takeIf { it.isNotBlank() } ?: fallback.artist
                val album = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                    ?.takeIf { it.isNotBlank() } ?: fallback.album
                val artwork = retriever.embeddedPicture?.let { bytes ->
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    var sample = 1
                    while (bounds.outWidth / sample > 512 || bounds.outHeight / sample > 512) sample *= 2
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
                        inSampleSize = sample
                        inPreferredConfig = Bitmap.Config.RGB_565
                    })
                }
                AudioTrackInfo(entry, title, artist, album, artwork)
            } finally {
                retriever.release()
            }
        }

        val metadata = try {
            readMetadataFromTemp()
        } catch (prefixError: Exception) {
            if (!usePrefix) throw prefixError
            // Некоторые сборки Android не разбирают усечённый MP3-файл.
            // В таком случае сохраняем совместимость: один раз скачиваем целиком.
            DavGalleryLog.write("Audio prefix parse failed, fallback to full download: ${entry.name}; ${prefixError.javaClass.simpleName}")
            tempFile.delete()
            client.download(entry, tempFile)
            readMetadataFromTemp()
        }
        artworkFile.parentFile?.mkdirs()
        metadata.artwork?.let { bitmap ->
            withContext(Dispatchers.IO) {
                artworkFile.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 86, it) }
            }
        }
        prefs.edit()
            .putString(titleKey, metadata.title)
            .putString(artistKey, metadata.artist)
            .putString(albumKey, metadata.album)
            .putBoolean("meta_${digest}_ready", true)
            .apply()
        DavGalleryLog.write("Audio metadata loaded: ${entry.name}; cover=${metadata.artwork != null}")
        metadata
    } catch (error: kotlinx.coroutines.CancellationException) {
        throw error
    } catch (error: Exception) {
        DavGalleryLog.write("Audio metadata error ${entry.name}: ${error.javaClass.simpleName}: ${error.message}")
        android.util.Log.w("DavGalleryAudio", "Metadata failed for ${entry.name}: ${error.javaClass.simpleName}: ${error.message}")
        fallback
    } finally {
        tempFile.delete()
    }
}

@Composable
private fun AudioArtwork(
    track: AudioTrackInfo,
    modifier: Modifier = Modifier
) {
    if (track.artwork != null) {
        Image(
            bitmap = track.artwork.asImageBitmap(),
            contentDescription = "Обложка альбома",
            modifier = modifier
        )
    } else {
        Surface(
            modifier = modifier,
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceVariant
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    Icons.Rounded.Album,
                    contentDescription = null,
                    modifier = Modifier.size(88.dp),
                    tint = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
fun AudioPlayerScreen(
    client: WebDavClient,
    serverKey: String,
    selectedFolder: String,
    onError: (String) -> Unit,
    shuffleOnEnter: Boolean = false,
    onlyFavorites: Boolean = false,
    onOnlyFavoritesChange: (Boolean) -> Unit = {},
    isFavorite: (DavEntry) -> Boolean = { false },
    onFavorite: (DavEntry) -> Unit = {}
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()

    val prefs = remember(context, serverKey) {
        context.getSharedPreferences(
            "galleryd_audio_$serverKey",
            Context.MODE_PRIVATE
        )
    }

    var tracks by remember {
        mutableStateOf(emptyList<AudioTrackInfo>())
    }

    var loading by remember { mutableStateOf(false) }
    var fullScreenPlayer by remember { mutableStateOf(false) }
    var songListExpanded by remember { mutableStateOf(false) }

    var currentIndex by remember { mutableIntStateOf(-1) }
    var position by remember { mutableLongStateOf(0L) }
    var duration by remember { mutableLongStateOf(0L) }
    var shuffle by remember { mutableStateOf(shuffleOnEnter) }
    var repeatOne by remember { mutableStateOf(false) }
    var isPlaying by remember { mutableStateOf(false) }

    var player by remember {
        mutableStateOf<MediaController?>(null)
    }

    var controllerError by remember {
        mutableStateOf<String?>(null)
    }

    var scanJob by remember {
        mutableStateOf<Job?>(null)
    }

    // Подключаем экран к плееру в PlaybackService.
    DisposableEffect(context, client) {
        var disposed = false

        val serviceIntent = Intent(
            context,
            PlaybackService::class.java
        ).apply {
            putExtra(
                PlaybackService.EXTRA_AUTHORIZATION,
                client.authorizationHeader()
            )
        }

        context.startService(serviceIntent)

        val token = SessionToken(
            context,
            ComponentName(context, PlaybackService::class.java)
        )

        val controllerFuture =
            MediaController.Builder(context, token).buildAsync()

        controllerFuture.addListener(
            {
                runCatching {
                    controllerFuture.get()
                }.onSuccess { controller ->
                    if (disposed) {
                        controller.release()
                    } else {
                        player = controller
                    }
                }.onFailure { error ->
                    if (!disposed) {
                        controllerError =
                            error.message ?: "Не удалось подключить плеер"
                    }
                }
            },
            Executor { command -> command.run() }
        )

        onDispose {
            disposed = true
            player = null
            MediaController.releaseFuture(controllerFuture)
        }
    }

    LaunchedEffect(controllerError) {
        controllerError?.let {
            onError(it)
            controllerError = null
        }
    }

    val activePlayer = player
    val visibleTracks = if (onlyFavorites) tracks.filter { isFavorite(it.entry) } else tracks

    /*
     * Запускаем сканирование.
     * Сначала показываем найденные файлы,
     * затем параллельно загружаем их метаданные.
     */
    fun scanLibrary(folder: String, forceRefresh: Boolean = false) {
        scanJob?.cancel()

        scanJob = scope.launch {
            loading = true
            val libraryKey = "$serverKey|$folder"

            try {
                val cachedTracks = if (forceRefresh) null else AudioLibraryCache.get(libraryKey)
                val foundTracks = if (cachedTracks != null) {
                    DavGalleryLog.write("Audio library cache hit: folder='$folder' tracks=${cachedTracks.size}")
                    cachedTracks
                } else {
                    DavGalleryLog.write("Audio scan started: folder='$folder'")
                    scanAudioFolder(client, folder).also {
                        DavGalleryLog.write("Audio scan found ${it.size} tracks in '$folder'")
                    }
                }

                tracks = foundTracks
                currentIndex = -1
                loading = false

                // Уже заполненный кеш показываем мгновенно. Повторно обрабатываем
                // только треки, у которых метаданные ещё не были получены.
                val pendingTracks = foundTracks.withIndex().filter { (_, track) ->
                    track.artist == "Загрузка информации..."
                }
                if (pendingTracks.isEmpty()) {
                    AudioLibraryCache.put(libraryKey, foundTracks)
                    return@launch
                }

                // WebDAV-сервер в логах сбрасывал HTTP/2 потоки при трёх
                // параллельных загрузках. Ограничиваемся двумя + retry.
                val semaphore = Semaphore(2)
                coroutineScope {
                    pendingTracks.forEach { (index, track) ->
                        launch {
                            val updatedTrack = try {
                                semaphore.withPermit {
                                    withTimeoutOrNull(90_000L) {
                                        readAudioMetadata(client, track.entry, context, serverKey, prefs)
                                    }
                                } ?: track.copy(
                                    artist = "Неизвестный исполнитель",
                                    album = "Неизвестный альбом",
                                    artwork = null
                                )
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                DavGalleryLog.write("Audio metadata task failed ${track.entry.name}: ${e.javaClass.simpleName}: ${e.message}")
                                track.copy(
                                    artist = "Неизвестный исполнитель",
                                    album = "Неизвестный альбом",
                                    artwork = null
                                )
                            }

                            if (selectedFolder == folder && tracks.getOrNull(index)?.entry?.href == track.entry.href) {
                                val updated = tracks.toMutableList().also { it[index] = updatedTrack }
                                tracks = updated
                                AudioLibraryCache.put(libraryKey, updated)
                            }
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                DavGalleryLog.write("Audio scan error folder='$folder': ${e.javaClass.simpleName}: ${e.message}")
                onError(e.message ?: "Не удалось прочитать музыкальную папку")
            } finally {
                loading = false
            }
        }
    }

    // Запуск выбранного трека.
    fun playTrack(index: Int) {
        val controller = activePlayer ?: return
        if (index !in visibleTracks.indices) return

        currentIndex = index

        val mediaItems = visibleTracks.map { track ->
            val metadataBuilder = MediaMetadata.Builder()
                .setTitle(track.title)
                .setArtist(track.artist)
                .setAlbumTitle(track.album)

            track.artwork?.toArtworkBytes()?.let { artworkBytes ->
                metadataBuilder.setArtworkData(
                    artworkBytes,
                    MediaMetadata.PICTURE_TYPE_FRONT_COVER
                )
            }

            MediaItem.Builder()
                .setMediaId(track.entry.href)
                .setUri(client.absoluteUrlForHref(track.entry.href))
                .setMediaMetadata(metadataBuilder.build())
                .build()
        }

        controller.setMediaItems(mediaItems, index, 0L)
        controller.shuffleModeEnabled = shuffle

        controller.repeatMode =
            if (repeatOne) Player.REPEAT_MODE_ONE
            else Player.REPEAT_MODE_OFF

        controller.prepare()
        controller.play()

        fullScreenPlayer = true
    }

    // Перестраиваем очередь только когда меняется состав треков,
    // а не при обновлении метаданных (обложек/исполнителей).
    val visibleTrackHrefs = visibleTracks.map { it.entry.href }
    LaunchedEffect(onlyFavorites, visibleTrackHrefs, activePlayer) {
        val controller = activePlayer ?: return@LaunchedEffect
        if (selectedFolder.isBlank() || tracks.isEmpty() || controller.mediaItemCount == 0) {
            return@LaunchedEffect
        }

        val currentHref = controller.currentMediaItem?.mediaId
        val wasPlaying = controller.isPlaying
        val currentPosition = controller.currentPosition.coerceAtLeast(0L)
        val queue = visibleTracks

        if (queue.isEmpty()) {
            controller.clearMediaItems()
            currentIndex = -1
            return@LaunchedEffect
        }

        val preservedIndex = queue.indexOfFirst { it.entry.href == currentHref }
        val nextIndex = if (preservedIndex >= 0) preservedIndex
            else kotlin.random.Random.nextInt(queue.size)
        val nextPosition = if (preservedIndex >= 0) currentPosition else 0L
        val mediaItems = queue.map { track ->
            val metadataBuilder = MediaMetadata.Builder()
                .setTitle(track.title)
                .setArtist(track.artist)
                .setAlbumTitle(track.album)

            track.artwork?.toArtworkBytes()?.let { artworkBytes ->
                metadataBuilder.setArtworkData(
                    artworkBytes,
                    MediaMetadata.PICTURE_TYPE_FRONT_COVER
                )
            }

            MediaItem.Builder()
                .setMediaId(track.entry.href)
                .setUri(client.absoluteUrlForHref(track.entry.href))
                .setMediaMetadata(metadataBuilder.build())
                .build()
        }

        controller.setMediaItems(mediaItems, nextIndex, nextPosition)
        controller.shuffleModeEnabled = shuffle
        controller.prepare()
        if (wasPlaying || preservedIndex < 0) controller.play()
        currentIndex = nextIndex
    }

    // Следим за изменениями плеера,
    // в том числе при управлении из уведомления.
    DisposableEffect(activePlayer) {
        val controller = activePlayer

        if (controller == null) {
            onDispose { }
        } else {
            val listener = object : Player.Listener {

                override fun onMediaItemTransition(
                    mediaItem: MediaItem?,
                    reason: Int
                ) {
                    currentIndex = controller.currentMediaItemIndex
                }

                override fun onIsPlayingChanged(playing: Boolean) {
                    isPlaying = playing
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    duration = controller.duration.coerceAtLeast(0L)
                }
            }

            controller.addListener(listener)

            onDispose {
                controller.removeListener(listener)
            }
        }
    }

    LaunchedEffect(activePlayer, shuffle) {
        activePlayer?.shuffleModeEnabled = shuffle
    }

    LaunchedEffect(activePlayer) {
        val controller = activePlayer

        if (controller != null) {
            while (true) {
                position = controller.currentPosition.coerceAtLeast(0L)
                duration = controller.duration.coerceAtLeast(0L)
                currentIndex = controller.currentMediaItemIndex
                isPlaying = controller.isPlaying
                delay(500)
            }
        }
    }

    // Автоматически загружаем ранее выбранную папку.
    LaunchedEffect(client, selectedFolder) {
        if (selectedFolder.isNotBlank()) {
            scanLibrary(selectedFolder)
        }
    }

    val currentTrack = visibleTracks.getOrNull(currentIndex)

    // Основной экран музыкальной библиотеки.
    Column(
        Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    "Музыка",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold
                )

                Text(
                    if (selectedFolder.isBlank()) {
                        "Папка не выбрана"
                    } else {
                        "/$selectedFolder"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
            }

            IconButton(
                onClick = {
                    if (selectedFolder.isNotBlank()) {
                        scanLibrary(selectedFolder, forceRefresh = true)
                    }
                },
                enabled = selectedFolder.isNotBlank() && !loading
            ) {
                Icon(
                    Icons.Rounded.Refresh,
                    contentDescription = "Обновить библиотеку"
                )
            }
        }

        if (loading) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }

        if (activePlayer == null) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }

        if (currentTrack != null) {
            Card(
                Modifier
                    .fillMaxWidth()
                    .clickable {
                        if (visibleTracks.isNotEmpty()) {
                            playTrack(kotlin.random.Random.nextInt(visibleTracks.size))
                        } else {
                            fullScreenPlayer = true
                        }
                    },
                shape = RoundedCornerShape(22.dp)
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    AudioArtwork(
                        currentTrack,
                        Modifier.size(150.dp)
                    )

                    Spacer(Modifier.height(10.dp))

                    Text(
                        currentTrack.title,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1
                    )

                    Text(
                        currentTrack.artist,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1
                    )

                    Text(
                        "Нажми, чтобы открыть плеер",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        } else {
            Card(
                Modifier
                    .fillMaxWidth()
                    .then(
                        if (visibleTracks.isNotEmpty()) {
                            Modifier.clickable {
                                playTrack(kotlin.random.Random.nextInt(visibleTracks.size))
                            }
                        } else Modifier
                    ),
                shape = RoundedCornerShape(20.dp)
            ) {
                Column(
                    Modifier.padding(18.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        if (visibleTracks.isNotEmpty()) Icons.Rounded.Shuffle else Icons.Rounded.LibraryMusic,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )

                    Spacer(Modifier.height(8.dp))

                    Text(
                        if (visibleTracks.isNotEmpty()) "Случайный трек"
                        else if (selectedFolder.isBlank()) "Папка с музыкой не выбрана"
                        else "В этой папке пока нет музыкальных файлов",
                        fontWeight = FontWeight.SemiBold
                    )

                    Text(
                        if (visibleTracks.isNotEmpty()) "Нажми, чтобы запустить случайную песню"
                        else "Выбери папку для музыки в разделе «Ещё» → «Настройки». Приложение просканирует её и все вложенные папки.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            FilterChip(
                selected = onlyFavorites,
                onClick = { onOnlyFavoritesChange(!onlyFavorites) },
                label = { Text("Только избранное") },
                leadingIcon = { Icon(Icons.Rounded.Favorite, null, Modifier.size(16.dp)) }
            )

            Spacer(Modifier.weight(1f))

            Text(
                "${visibleTracks.size} треков",
                style = MaterialTheme.typography.labelSmall
            )
        }

        FilledTonalButton(
            onClick = { songListExpanded = !songListExpanded },
            modifier = Modifier.fillMaxWidth(),
            enabled = visibleTracks.isNotEmpty()
        ) {
            Icon(
                if (songListExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                contentDescription = null
            )
            Spacer(Modifier.width(8.dp))
            Text(if (songListExpanded) "Скрыть список песен" else "Показать список песен")
        }

        if (visibleTracks.isEmpty() && !loading) {
            Text(
                if (onlyFavorites) "В избранном пока нет музыкальных файлов." else "В выбранной папке пока не найдена музыка.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall
            )
        }

        if (songListExpanded) LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(bottom = 90.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            itemsIndexed(
                visibleTracks,
                key = { _, track -> track.entry.href }
            ) { index, track ->

                ListItem(
                    headlineContent = {
                        Text(
                            track.title,
                            maxLines = 1,
                            fontWeight = if (index == currentIndex) {
                                FontWeight.Bold
                            } else {
                                FontWeight.Normal
                            }
                        )
                    },
                    supportingContent = {
                        Text(
                            if (track.artist == "Загрузка информации...") {
                                "Загрузка информации о треке..."
                            } else {
                                "${track.artist} • ${track.album}"
                            },
                            maxLines = 1
                        )
                    },
                    leadingContent = {
                        if (track.artwork != null) {
                            Image(
                                bitmap = track.artwork.asImageBitmap(),
                                contentDescription = null,
                                modifier = Modifier.size(48.dp)
                            )
                        } else {
                            Icon(Icons.Rounded.MusicNote, null)
                        }
                    },
                    trailingContent = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (index == currentIndex && isPlaying) {
                                Icon(Icons.Rounded.GraphicEq, contentDescription = "Сейчас играет", tint = MaterialTheme.colorScheme.primary)
                            }
                            IconButton(onClick = { onFavorite(track.entry) }) {
                                Icon(if (isFavorite(track.entry)) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                                    contentDescription = if (isFavorite(track.entry)) "Убрать из избранного" else "В избранное",
                                    tint = if (isFavorite(track.entry)) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    },
                    modifier = Modifier.clickable {
                        playTrack(index)
                    }
                )

                HorizontalDivider()
            }
        }
    }

    // Полноэкранный плеер.
    if (fullScreenPlayer && currentTrack != null && activePlayer != null) {
        Dialog(
            onDismissRequest = {
                fullScreenPlayer = false
            },
            properties = DialogProperties(
                usePlatformDefaultWidth = false
            )
        ) {
            Surface(
                modifier = Modifier.fillMaxSize(),
                color = MaterialTheme.colorScheme.background
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 24.dp, vertical = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = {
                            fullScreenPlayer = false
                        }) {
                            Icon(
                                Icons.Rounded.ArrowBack,
                                contentDescription = "Назад"
                            )
                        }

                        Spacer(Modifier.weight(1f))

                        Text(
                            "СЕЙЧАС ИГРАЕТ",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        Spacer(Modifier.weight(1f))

                        IconButton(onClick = {
                            fullScreenPlayer = false
                        }) {
                            Icon(
                                Icons.Rounded.KeyboardArrowDown,
                                contentDescription = "Свернуть плеер"
                            )
                        }
                    }

                    Spacer(Modifier.height(24.dp))

                    AudioArtwork(
                        currentTrack,
                        Modifier
                            .fillMaxWidth()
                            .aspectRatio(1f)
                    )

                    Spacer(Modifier.height(28.dp))

                    Text(
                        currentTrack.title,
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                        maxLines = 2
                    )

                    Spacer(Modifier.height(6.dp))

                    Text(
                        currentTrack.artist,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )

                    Text(
                        currentTrack.album,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )

                    Spacer(Modifier.height(28.dp))

                    Slider(
                        value = if (duration > 0L) {
                            position.coerceAtMost(duration).toFloat()
                        } else {
                            0f
                        },
                        onValueChange = {
                            position = it.toLong()
                        },
                        onValueChangeFinished = {
                            activePlayer.seekTo(position)
                        },
                        valueRange = 0f..duration.coerceAtLeast(1L).toFloat()
                    )

                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            formatAudioTime(position),
                            style = MaterialTheme.typography.labelSmall
                        )

                        Text(
                            formatAudioTime(duration),
                            style = MaterialTheme.typography.labelSmall
                        )
                    }

                    Spacer(Modifier.height(22.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = {
                            shuffle = !shuffle
                            activePlayer.shuffleModeEnabled = shuffle
                        }) {
                            Icon(
                                Icons.Rounded.Shuffle,
                                contentDescription = "Перемешивание",
                                tint = if (shuffle) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        }

                        IconButton(onClick = {
                            activePlayer.seekToPreviousMediaItem()
                        }) {
                            Icon(
                                Icons.Rounded.SkipPrevious,
                                contentDescription = "Предыдущий трек",
                                modifier = Modifier.size(34.dp)
                            )
                        }

                        FilledIconButton(
                            onClick = {
                                if (activePlayer.isPlaying) {
                                    activePlayer.pause()
                                } else {
                                    activePlayer.play()
                                }
                            },
                            modifier = Modifier.size(72.dp)
                        ) {
                            Icon(
                                if (isPlaying) {
                                    Icons.Rounded.Pause
                                } else {
                                    Icons.Rounded.PlayArrow
                                },
                                contentDescription = "Воспроизвести или приостановить",
                                modifier = Modifier.size(42.dp)
                            )
                        }

                        IconButton(onClick = {
                            activePlayer.seekToNextMediaItem()
                        }) {
                            Icon(
                                Icons.Rounded.SkipNext,
                                contentDescription = "Следующий трек",
                                modifier = Modifier.size(34.dp)
                            )
                        }

                        IconButton(onClick = {
                            repeatOne = !repeatOne
                            activePlayer.repeatMode =
                                if (repeatOne) Player.REPEAT_MODE_ONE
                                else Player.REPEAT_MODE_OFF
                        }) {
                            Icon(
                                Icons.Rounded.RepeatOne,
                                contentDescription = "Повтор трека",
                                tint = if (repeatOne) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        }
                    }

                    Spacer(Modifier.height(24.dp))

                    Text(
                        "Трек ${currentIndex + 1} из ${visibleTracks.size}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Spacer(Modifier.height(20.dp))
                }
            }
        }
    }

}

private fun formatAudioTime(milliseconds: Long): String {
    val totalSeconds = (milliseconds / 1000L).coerceAtLeast(0L)
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L

    return "%d:%02d".format(minutes, seconds)
}
