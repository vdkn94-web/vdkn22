package com.example.davgallery

import android.net.Uri
import android.content.pm.ActivityInfo
import android.app.Activity
import android.media.MediaMetadataRetriever
import android.os.Bundle
import android.view.ViewGroup
import android.util.LruCache
import android.graphics.BitmapFactory
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items as lazyItems
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.media3.ui.AspectRatioFrameLayout
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.example.davgallery.data.DavEntry
import com.example.davgallery.data.DavServer
import com.example.davgallery.data.SecureStore
import com.example.davgallery.data.WebDavClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode

class MainActivity : ComponentActivity() {
    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val darkTheme = getSharedPreferences(
            "davgallery_settings",
            android.content.Context.MODE_PRIVATE
        ).getBoolean("dark", false)
        window.statusBarColor = if (darkTheme) {
            android.graphics.Color.rgb(16, 17, 22)
        } else {
            android.graphics.Color.rgb(248, 249, 252)
        }
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = if (darkTheme) {
            0
        } else {
            android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        }
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            window.isStatusBarContrastEnforced = false
        }
        setContent { DavGalleryApp() }
    }
}

private enum class MainTab(val label: String) {
    VIDEO("Плеер"), AUDIO("Музыка"), DOCUMENTS("Доки"), MEDIA("Медиа"), FAVORITES("Избранное"), FOLDERS("Папки"), SEARCH("Поиск"), MORE("Ещё")
}

private enum class MoreSection { HOME, SERVERS, SETTINGS, LOGS }

internal object DavGalleryLog {
    @Volatile private var logFile: File? = null
    @Volatile private var enabled: Boolean = true
    fun init(context: android.content.Context, loggingEnabled: Boolean = true) { logFile = File(context.filesDir, "davgallery.log"); enabled = loggingEnabled }
    fun setEnabled(value: Boolean) { enabled = value }
    @Synchronized fun write(message: String) {
        if (!enabled) return
        runCatching {
            val file = logFile ?: return
            file.parentFile?.mkdirs()
            file.appendText("${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())}  $message\n")
            if (file.length() > 2L * 1024L * 1024L) {
                val lines = file.readLines().takeLast(500)
                file.writeText(lines.joinToString("\n", postfix = "\n"))
            }
        }
    }
    fun read(): String = runCatching { logFile?.takeIf { it.exists() }?.readText().orEmpty() }.getOrDefault("")
    fun clear() { runCatching { logFile?.writeText("") } }
}

@androidx.annotation.OptIn(UnstableApi::class)
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
private fun DavGalleryApp() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { SecureStore(context) }
    val settingsPrefs = remember { context.getSharedPreferences("davgallery_settings", android.content.Context.MODE_PRIVATE) }
    var loggingEnabled by remember { mutableStateOf(settingsPrefs.getBoolean("logging_enabled", true)) }
    SideEffect { DavGalleryLog.setEnabled(loggingEnabled) }
    var dark by remember { mutableStateOf(settingsPrefs.getBoolean("dark", store.darkTheme())) }
    var servers by remember { mutableStateOf(store.loadServers()) }
    var activeServer by remember { mutableStateOf<DavServer?>(servers.firstOrNull()) }
    var client by remember { mutableStateOf(activeServer?.let(::WebDavClient)) }
    var entries by remember { mutableStateOf(emptyList<DavEntry>()) }
    var path by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    var searchResults by remember { mutableStateOf(emptyList<Pair<String, DavEntry>>()) }
    var loading by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var tab by remember { mutableStateOf(if (client == null) MainTab.MORE else MainTab.VIDEO) }
    var moreSection by remember { mutableStateOf(MoreSection.HOME) }
    var logsText by remember { mutableStateOf("") }
    var deleteGalleryTarget by remember { mutableStateOf<DavEntry?>(null) }
    var showConnect by remember { mutableStateOf(false) }
    var showNewFolder by remember { mutableStateOf(false) }
    var newFolderName by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<DavEntry?>(null) }
    var favorites by remember { mutableStateOf(store.loadFavorites()) }
    var favoriteEntries by remember { mutableStateOf(emptyList<DavEntry>()) }
    var favoriteCategory by remember { mutableStateOf("Плеер") }
    var videoFavoritesOnly by remember { mutableStateOf(settingsPrefs.getBoolean("video_favorites_only", false)) }
    var musicFavoritesOnly by remember { mutableStateOf(settingsPrefs.getBoolean("music_favorites_only", false)) }
    var favoritesLoading by remember { mutableStateOf(false) }
    var viewerItems by remember { mutableStateOf(emptyList<DavEntry>()) }
    var viewerIndex by remember { mutableIntStateOf(0) }
    var showViewer by remember { mutableStateOf(false) }
    var documentFile by remember { mutableStateOf<File?>(null) }
    var documentTitle by remember { mutableStateOf("") }
    var documentEntry by remember { mutableStateOf<DavEntry?>(null) }
    var showDocumentViewer by remember { mutableStateOf(false) }
    var topMenuExpanded by remember { mutableStateOf(false) }
    var shuffleMode by remember { mutableIntStateOf(settingsPrefs.getInt("shuffle_mode", 1).coerceIn(0, 2)) }
    var shuffleRevision by remember { mutableIntStateOf(0) }
    var shuffleStartupPending by remember { mutableStateOf(true) }
    var offlineVersion by remember { mutableIntStateOf(0) }
    var offlineOnly by remember { mutableStateOf(false) }
    var sortMode by remember { mutableStateOf("Имя") }
    var mediaFolder by remember { mutableStateOf(settingsPrefs.getString("media_folder", null) ?: settingsPrefs.getString("photo_folder", "") ?: "") }
    var playerFolder by remember { mutableStateOf(settingsPrefs.getString("player_folder", null) ?: settingsPrefs.getString("video_folder", "") ?: "") }
    var musicFolder by remember {
        mutableStateOf(
            settingsPrefs.getString("music_folder", null)
                ?: activeServer?.let { server ->
                    context.getSharedPreferences(
                        "galleryd_audio_${sha256(server.url).take(16)}",
                        android.content.Context.MODE_PRIVATE
                    ).getString("music_folder", "")
                }.orEmpty()
        )
    }
    var documentsFolder by remember { mutableStateOf(settingsPrefs.getString("documents_folder", "") ?: "") }
    var folderPickerTarget by remember { mutableStateOf<String?>(null) }
    var folderPickerPath by remember { mutableStateOf("") }
    var folderPickerEntries by remember { mutableStateOf(emptyList<DavEntry>()) }
    var folderPickerLoading by remember { mutableStateOf(false) }
    // Состояние сетки остаётся в родительской композиции, пока открыт просмотрщик.
    val galleryGridState = rememberLazyGridState()
    // Кеш списков папок на короткое время: переходы назад/вперёд не должны
    // повторно выполнять PROPFIND, но ручное обновление всегда идёт на сервер.
    val folderListCache = remember { mutableMapOf<String, Pair<Long, List<DavEntry>>>() }

    val colors = if (dark) {
        darkColorScheme(
            primary = Color(0xFFAEC6FF),
            onPrimary = Color(0xFF102F60),
            secondary = Color(0xFFB9C9E8),
            background = Color(0xFF101116),
            surface = Color(0xFF191B22),
            surfaceVariant = Color(0xFF272A33),
            onBackground = Color(0xFFE4E1E9),
            onSurface = Color(0xFFE4E1E9)
        )
    } else {
        lightColorScheme(
            primary = Color(0xFF4169B2),
            secondary = Color(0xFF59677F),
            background = Color(0xFFF8F9FC),
            surface = Color(0xFFFFFFFF),
            surfaceVariant = Color(0xFFE9EDF5)
        )
    }

    SideEffect {
        val window = (context as? Activity)?.window
        if (window != null) {
            window.statusBarColor = colors.background.toArgb()
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = if (dark) {
                0
            } else {
                android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            }
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                window.isStatusBarContrastEnforced = false
            }
        }
    }

    fun sectionRoot(section: MainTab = tab): String = when (section) {
        MainTab.MEDIA -> mediaFolder
        MainTab.VIDEO -> playerFolder
        MainTab.AUDIO -> musicFolder
        MainTab.DOCUMENTS -> documentsFolder
        else -> ""
    }.trim('/')

    fun boundedPath(targetPath: String, section: MainTab = tab): String {
        val target = targetPath.trim('/')
        if (section !in setOf(MainTab.MEDIA, MainTab.VIDEO, MainTab.DOCUMENTS)) return target
        val root = sectionRoot(section)
        if (root.isBlank()) return target
        return if (target == root || target.startsWith("$root/")) target else root
    }

    fun refresh(targetPath: String = path, force: Boolean = true) {
        val current = client ?: return
        val safeTargetPath = boundedPath(targetPath)
        val cacheKey = "${activeServer?.url.orEmpty()}|${safeTargetPath.trim('/')}"
        val cached = folderListCache[cacheKey]
        if (!force && cached != null && System.currentTimeMillis() - cached.first < 30_000L) {
            entries = cached.second
            path = safeTargetPath
            loading = false
            DavGalleryLog.write("WebDAV LIST cache hit path='${safeTargetPath}' count=${cached.second.size}")
            return
        }
        loading = true
        error = null

        scope.launch {
            try {
                val startedAt = System.currentTimeMillis()
                val result = current.list(safeTargetPath)
                entries = result
                path = safeTargetPath
                folderListCache[cacheKey] = System.currentTimeMillis() to result
                DavGalleryLog.write("WebDAV LIST path='${safeTargetPath}' count=${result.size} elapsed=${System.currentTimeMillis() - startedAt}ms")
            } catch (e: Exception) {
                DavGalleryLog.write("WebDAV LIST error path='${safeTargetPath}': ${e.javaClass.simpleName}: ${e.message}")
                error = e.message ?: "Ошибка соединения"
            } finally {
                loading = false
            }
        }
    }

    // Системный жест «Назад» (слева или справа) поднимает на уровень выше.
    // На корневом экране Android продолжает выполнять обычное действие «Назад».
    BackHandler(enabled = !showViewer && !showDocumentViewer && path.trim('/') != sectionRoot() && tab !in setOf(MainTab.MORE, MainTab.AUDIO)) {
        val root = sectionRoot()
        val parent = path.substringBeforeLast('/', "")
        refresh(if (root.isNotBlank() && parent.length < root.length) root else parent, force = false)
    }

    LaunchedEffect(client) {
        if (client != null) {
            val initialPath = sectionRoot()
            refresh(initialPath, force = false)
        }
    }

    LaunchedEffect(tab, client, activeServer, favorites) {
        val current = client
        if (tab == MainTab.FAVORITES && current != null) {
            favoritesLoading = true
            try {
                val collected = mutableListOf<DavEntry>()
                val queue = ArrayDeque<String>()
                val visited = mutableSetOf<String>()
                queue.add("")
                while (queue.isNotEmpty() && visited.size < 1000) {
                    val folder = queue.removeFirst()
                    if (!visited.add(folder)) continue
                    val children = runCatching { current.list(folder) }.getOrDefault(emptyList())
                    children.forEach { entry ->
                        if (!entry.isDirectory && favoriteKey(activeServer, entry) in favorites) collected.add(entry)
                        if (entry.isDirectory) queue.add(listOf(folder.trim('/'), entry.name).filter(String::isNotBlank).joinToString("/"))
                    }
                }
                favoriteEntries = collected.distinctBy { it.href }
            } finally { favoritesLoading = false }
        }
    }

    client?.let { connectedClient ->
        VideoThumbnailPreloader(
            items = emptyList(),
            client = connectedClient,
            localFileFor = { null }
        )
    }

    fun activate(server: DavServer) {
        activeServer = server
        client = WebDavClient(server)
        path = ""
        query = ""
        searchResults = emptyList()
        tab = MainTab.VIDEO
    }

    fun offlineFile(href: String): File {
        val serverKey = sha256(activeServer?.url.orEmpty()).take(16)
        val fileKey = sha256(href)
        return File(context.filesDir, "offline/$serverKey/$fileKey")
    }

    val uploadPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        val current = client

        if (uri != null && current != null) scope.launch {
            loading = true
            progress = "Подготовка загрузки…"

            try {
                val temp = File(
                    context.cacheDir,
                    "upload-${System.currentTimeMillis()}"
                )

                withContext(Dispatchers.IO) {
                    val input = context.contentResolver.openInputStream(uri)
                        ?: error("Не удалось открыть выбранный файл для чтения")
                    input.use {
                        temp.outputStream().use { output -> it.copyTo(output) }
                    }
                    require(temp.exists()) { "Не удалось подготовить файл для загрузки" }
                }

                val name = context.contentResolver.query(
                    uri,
                    arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                } ?: uri.lastPathSegment
                    ?.substringAfterLast(':')
                    ?.substringAfterLast('/')
                ?: "upload.bin"

                progress = "Загрузка $name…"
                current.upload(path, name, temp)
                DavGalleryLog.write("Загрузка завершена: $name в '${path}'")
                temp.delete()
                refresh()
            } catch (e: Exception) {
                DavGalleryLog.write("Ошибка загрузки '$uri' в '${path}': ${e.javaClass.simpleName}: ${e.message}")
                error = e.message ?: "Не удалось загрузить файл"
            } finally {
                loading = false
                progress = null
            }
        }
    }

    val downloadPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri: Uri? ->
        val item = selected
        val current = client

        if (uri != null && item != null && current != null) scope.launch {
            loading = true
            progress = "Скачивание ${item.name}…"

            try {
                val temp = File(
                    context.cacheDir,
                    "download-${System.currentTimeMillis()}"
                )

                current.download(item, temp)

                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        temp.inputStream().use { it.copyTo(out) }
                    }
                    temp.delete()
                }

                selected = null
            } catch (e: Exception) {
                error = e.message ?: "Не удалось скачать файл"
            } finally {
                loading = false
                progress = null
            }
        }
    }

    val logSavePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                context.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use {
                    it.write(logsText.ifBlank { DavGalleryLog.read() })
                } ?: error("Не удалось сохранить TXT")
            }.onFailure { error = it.message ?: "Не удалось сохранить лог" }
        }
    }

    LaunchedEffect(folderPickerTarget, folderPickerPath, client) {
        if (folderPickerTarget != null && client != null) {
            folderPickerLoading = true
            try {
                folderPickerEntries = withContext(Dispatchers.IO) {
                    client!!.list(folderPickerPath).filter { it.isDirectory }
                }
            } catch (e: Exception) {
                error = e.message ?: "Не удалось открыть папку"
                folderPickerEntries = emptyList()
            } finally {
                folderPickerLoading = false
            }
        }
    }

    MaterialTheme(colorScheme = colors) {
        if (showDocumentViewer && documentFile != null) {
            DocumentViewerScreen(
                file = documentFile!!,
                title = documentTitle,
                isFavorite = documentEntry?.let { favoriteKey(activeServer, it) in favorites } == true,
                onFavorite = {
                    val item = documentEntry
                    if (item != null) {
                        val key = favoriteKey(activeServer, item)
                        favorites = if (key in favorites) favorites - key else favorites + key
                        store.saveFavorites(favorites)
                    }
                },
                onClose = { showDocumentViewer = false; documentFile = null }
            )
        } else if (showViewer && viewerItems.isNotEmpty() && client != null) {
            Box(Modifier.fillMaxSize()) {
                MediaViewer(
                    items = viewerItems,
                    initialIndex = viewerIndex,
                    shuffleMode = shuffleMode,
                    client = client!!,
                    dark = dark,
                    localFile = { item -> offlineFile(item.href) },
                    offlineVersion = offlineVersion,
                    isFavorite = { item ->
                        favorites.contains(favoriteKey(activeServer, item))
                    },
                    onFavorite = { item ->
                        val key = favoriteKey(activeServer, item)
                        favorites = if (favorites.contains(key)) favorites - key else favorites + key
                        store.saveFavorites(favorites)
                    },
                    onOffline = { item ->
                        val file = offlineFile(item.href)
                        scope.launch {
                            try {
                                if (file.exists()) {
                                    val deleted = withContext(Dispatchers.IO) { file.delete() }
                                    if (!deleted && file.exists()) {
                                        throw IllegalStateException("Не удалось удалить офлайн-копию")
                                    }
                                    offlineVersion++
                                    progress = "Удалено из офлайн-доступа"
                                } else {
                                    progress = "Сохранение для офлайн-доступа…"
                                    withContext(Dispatchers.IO) { file.parentFile?.mkdirs() }
                                    client!!.download(item, file)
                                    offlineVersion++
                                    progress = "Сохранено офлайн"
                                }
                            } catch (e: Exception) {
                                error = e.message ?: "Не удалось изменить офлайн-доступ"
                            }
                        }
                    },
                    onDownload = { item ->
                        selected = item
                        downloadPicker.launch(item.name)
                    },
                    onClose = {
                        showViewer = false
                        progress = null
                    }
                )

                progress?.let { message ->
                    AssistChip(
                        onClick = { progress = null },
                        label = { Text(message) },
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .statusBarsPadding()
                            .padding(top = 72.dp, start = 16.dp, end = 16.dp)
                    )
                }
            }
        } else {
            Scaffold(
                containerColor = MaterialTheme.colorScheme.background,
                topBar = {
                    TopAppBar(
                        title = {
                            Column {
                                Text(
                                    "DavGallery",
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    activeServer?.name ?: "Ваше WebDAV-хранилище",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        },
                        actions = {
                            Box {
                                IconButton(onClick = { topMenuExpanded = true }) { Icon(Icons.Rounded.MoreVert, "Меню") }
                                DropdownMenu(expanded = topMenuExpanded, onDismissRequest = { topMenuExpanded = false }) {
                                    listOf("Папки", "Серверы", "Настройки", "Логи").forEachIndexed { index, label ->
                                        DropdownMenuItem(text = { Text(label) }, onClick = {
                                            topMenuExpanded = false
                                            tab = MainTab.MORE
                                            moreSection = when (index) {
                                                0 -> { tab = MainTab.FOLDERS; path = ""; refresh("", force = false); MoreSection.HOME }
                                                1 -> MoreSection.SERVERS
                                                2 -> MoreSection.SETTINGS
                                                else -> { logsText = DavGalleryLog.read(); MoreSection.LOGS }
                                            }
                                        })
                                    }
                                }
                            }
                        },
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = MaterialTheme.colorScheme.background
                        )
                    )
                },
                bottomBar = {
                    NavigationBar {
                        listOf(MainTab.VIDEO, MainTab.AUDIO, MainTab.DOCUMENTS, MainTab.MEDIA, MainTab.FAVORITES, MainTab.SEARCH).forEach { destination ->
                            NavigationBarItem(
                                selected = tab == destination || (destination == MainTab.MORE && tab == MainTab.FOLDERS),
                                onClick = {
                                    tab = destination
                                    if (shuffleMode == 1 && destination in setOf(MainTab.VIDEO, MainTab.AUDIO)) shuffleRevision++
                                    if (shuffleMode == 2) shuffleStartupPending = false
                                    if (destination in setOf(MainTab.VIDEO, MainTab.MEDIA, MainTab.DOCUMENTS)) {
                                        val target = sectionRoot(destination)
                                        if (path.trim('/') != target) refresh(target, force = false)
                                    }
                                    if (destination == MainTab.FOLDERS) refresh("", force = false)
                                    error = null
                                },
                                icon = {
                                    Icon(
                                        when (destination) {
                                            MainTab.MEDIA -> Icons.Rounded.PhotoLibrary
                                            MainTab.VIDEO -> Icons.Rounded.Movie
                                            MainTab.FOLDERS -> Icons.Rounded.Folder
                                            MainTab.DOCUMENTS -> Icons.Rounded.Description
                                            MainTab.SEARCH -> Icons.Rounded.Search
                                            MainTab.FAVORITES -> Icons.Rounded.Favorite
                                            MainTab.MORE -> Icons.Rounded.MoreHoriz
                                            MainTab.AUDIO -> Icons.Rounded.MusicNote
                                        },
                                        null,
                                        modifier = Modifier.size(28.dp)
                                    )
                                },
                                label = null,
                                alwaysShowLabel = false
                            )
                        }
                    }
                },
                floatingActionButton = {
                    if (
                        client != null &&
                        tab != MainTab.MORE &&
                        tab != MainTab.SEARCH &&
                        tab != MainTab.AUDIO
                    ) {
                        FloatingActionButton(
                            onClick = {
                                uploadPicker.launch(arrayOf("*/*"))
                            }
                        ) {
                            Icon(Icons.Rounded.Add, "Загрузить")
                        }
                    }
                }
            ) { padding ->
                Column(
                    Modifier
                        .fillMaxSize()
                        .padding(padding)
                        .padding(horizontal = 16.dp)
                ) {
                    if (showConnect) {
                        ConnectDialog(
                            onDismiss = { showConnect = false },
                            onConnect = { server ->
                                servers = servers.filterNot {
                                    it.url == server.url
                                } + server

                                store.saveServers(servers)
                                showConnect = false
                                activate(server)
                            }
                        )
                    }

                    if (folderPickerTarget != null) {
                        AlertDialog(
                            onDismissRequest = { folderPickerTarget = null },
                            title = { Text("Выбор папки") },
                            text = {
                                Column(Modifier.heightIn(max = 440.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        IconButton(
                                            onClick = { folderPickerPath = folderPickerPath.substringBeforeLast('/', "") },
                                            enabled = folderPickerPath.isNotBlank()
                                        ) { Icon(Icons.Rounded.ArrowUpward, "На уровень выше") }
                                        Text(
                                            if (folderPickerPath.isBlank()) "/" else "/$folderPickerPath",
                                            maxLines = 1,
                                            style = MaterialTheme.typography.labelMedium
                                        )
                                    }
                                    if (folderPickerLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
                                    LazyColumn {
                                        lazyItems(folderPickerEntries, key = { it.href }) { folder ->
                                            ListItem(
                                                headlineContent = { Text(folder.name, maxLines = 1) },
                                                leadingContent = { Icon(Icons.Rounded.Folder, null) },
                                                modifier = Modifier.clickable {
                                                    folderPickerPath = listOf(folderPickerPath, folder.name)
                                                        .filter(String::isNotBlank).joinToString("/")
                                                }
                                            )
                                        }
                                    }
                                }
                            },
                            confirmButton = {
                                Button(onClick = {
                                    val chosen = folderPickerPath.trim('/')
                                    when (folderPickerTarget) {
                                        "media" -> {
                                            mediaFolder = chosen
                                            settingsPrefs.edit().putString("media_folder", chosen).putString("photo_folder", chosen).apply()
                                            if (tab == MainTab.MEDIA) refresh(chosen)
                                        }
                                        "player" -> {
                                            playerFolder = chosen
                                            settingsPrefs.edit().putString("player_folder", chosen).putString("video_folder", chosen).apply()
                                            if (tab == MainTab.VIDEO) refresh(chosen)
                                        }
                                        "music" -> {
                                            musicFolder = chosen
                                            settingsPrefs.edit().putString("music_folder", chosen).apply()
                                        }
                                        "documents" -> {
                                            documentsFolder = chosen
                                            settingsPrefs.edit().putString("documents_folder", chosen).apply()
                                            if (tab == MainTab.DOCUMENTS) refresh(chosen)
                                        }
                                    }
                                    folderPickerTarget = null
                                }) { Text("Выбрать эту папку") }
                            },
                            dismissButton = {
                                TextButton(onClick = { folderPickerTarget = null }) { Text("Отмена") }
                            }
                        )
                    }

                    deleteGalleryTarget?.let { target ->
                        AlertDialog(
                            onDismissRequest = { deleteGalleryTarget = null },
                            title = { Text("Удалить файл?") },
                            text = { Text("«${target.name}» будет удалён непосредственно с сервера. Это действие нельзя отменить.") },
                            confirmButton = {
                                TextButton(onClick = {
                                    deleteGalleryTarget = null
                                    scope.launch {
                                        try {
                                            loading = true
                                            client?.delete(target)
                                            DavGalleryLog.write("Удалён с сервера: ${target.href}")
                                            refresh()
                                        } catch (e: Exception) {
                                            DavGalleryLog.write("Ошибка удаления ${target.href}: ${e.message}")
                                            error = e.message ?: "Не удалось удалить файл"
                                        } finally { loading = false }
                                    }
                                }) { Text("Удалить") }
                            },
                            dismissButton = { TextButton(onClick = { deleteGalleryTarget = null }) { Text("Отмена") } }
                        )
                    }

                    if (showNewFolder) {
                        AlertDialog(
                            onDismissRequest = { showNewFolder = false },
                            title = { Text("Новая папка") },
                            text = {
                                OutlinedTextField(
                                    value = newFolderName,
                                    onValueChange = { newFolderName = it },
                                    label = { Text("Название папки") },
                                    singleLine = true
                                )
                            },
                            confirmButton = {
                                Button(
                                    onClick = {
                                        val current = client
                                        val name = newFolderName.trim()

                                        if (
                                            current != null &&
                                            name.isNotBlank() &&
                                            !name.contains('/')
                                        ) {
                                            scope.launch {
                                                try {
                                                    current.createDirectory(
                                                        listOf(
                                                            path.trim('/'),
                                                            name
                                                        )
                                                            .filter(String::isNotBlank)
                                                            .joinToString("/")
                                                    )

                                                    DavGalleryLog.write("Папка создана: ${listOf(path.trim('/'), name).filter(String::isNotBlank).joinToString("/")}")
                                                    showNewFolder = false
                                                    newFolderName = ""
                                                    refresh()
                                                } catch (e: Exception) {
                                                    DavGalleryLog.write("Ошибка создания папки '$name' в '$path': ${e.javaClass.simpleName}: ${e.message}")
                                                    error = e.message
                                                }
                                            }
                                        }
                                    },
                                    enabled = newFolderName.isNotBlank() &&
                                            !newFolderName.contains('/')
                                ) {
                                    Text("Создать")
                                }
                            },
                            dismissButton = {
                                TextButton(
                                    onClick = { showNewFolder = false }
                                ) {
                                    Text("Отмена")
                                }
                            }
                        )
                    }

                    when {
                        tab == MainTab.MORE && moreSection == MoreSection.HOME -> {
                            Spacer(Modifier.height(16.dp))
                            Text("Ещё", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                            listOf(
                                Triple("Папки", "Просмотр всего WebDAV-хранилища", Icons.Rounded.Folder),
                                Triple("Серверы", "Управление WebDAV-подключениями", Icons.Rounded.CloudQueue),
                                Triple("Настройки", "Внешний вид и папки разделов", Icons.Rounded.Settings),
                                Triple("Логи", "Диагностика ошибок и загрузок", Icons.Rounded.ReceiptLong)
                            ).forEachIndexed { index, item ->
                                Card(Modifier.fillMaxWidth().padding(vertical = 5.dp).clickable {
                                    when (index) {
                                        0 -> { tab = MainTab.FOLDERS; path = ""; refresh("", force = false) }
                                        1 -> moreSection = MoreSection.SERVERS
                                        2 -> moreSection = MoreSection.SETTINGS
                                        else -> { moreSection = MoreSection.LOGS; logsText = DavGalleryLog.read() }
                                    }
                                }) {
                                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Icon(item.third, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(28.dp))
                                        Spacer(Modifier.width(14.dp))
                                        Column(Modifier.weight(1f)) { Text(item.first, fontWeight = FontWeight.SemiBold); Text(item.second, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                                        Icon(Icons.Rounded.ChevronRight, null)
                                    }
                                }
                            }
                        }
                        tab == MainTab.MORE && moreSection == MoreSection.SETTINGS -> {
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
                                IconButton(onClick = { moreSection = MoreSection.HOME }) { Icon(Icons.Rounded.ArrowBack, "Назад") }
                                Text("Настройки", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                            }
                            Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) { Text("Тёмная тема", fontWeight = FontWeight.Medium); Text("Оформление приложения", style = MaterialTheme.typography.bodySmall) }
                                Switch(checked = dark, onCheckedChange = { dark = it; settingsPrefs.edit().putBoolean("dark", it).apply(); store.saveDarkTheme(it) })
                            }
                            Divider()
                            Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) { Text("Ведение журнала", fontWeight = FontWeight.Medium); Text("Если выключить, новые записи сохраняться не будут.", style = MaterialTheme.typography.bodySmall) }
                                Switch(checked = loggingEnabled, onCheckedChange = {
                                    loggingEnabled = it
                                    settingsPrefs.edit().putBoolean("logging_enabled", it).apply()
                                    DavGalleryLog.setEnabled(it)
                                })
                            }
                            Divider()
                            Text("Перемешивание", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 16.dp, bottom = 4.dp))
                            var shuffleMenuExpanded by remember { mutableStateOf(false) }
                            Box {
                                OutlinedButton(onClick = { shuffleMenuExpanded = true }, modifier = Modifier.fillMaxWidth()) {
                                    Text(listOf("Выключено", "При каждом входе", "При запуске приложения")[shuffleMode])
                                }
                                DropdownMenu(expanded = shuffleMenuExpanded, onDismissRequest = { shuffleMenuExpanded = false }) {
                                    listOf("Выключено", "При каждом входе", "При запуске приложения").forEachIndexed { index, label ->
                                        DropdownMenuItem(text = { Text(label) }, onClick = { shuffleMode = index; settingsPrefs.edit().putInt("shuffle_mode", index).apply(); shuffleMenuExpanded = false })
                                    }
                                }
                            }
                            Text("Для вкладок «Плеер» и «Музыка».", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text("Папки разделов", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 16.dp, bottom = 4.dp))
                            Text("Каждый раздел показывает только выбранную папку и её вложенные папки. Подняться выше неё нельзя.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            FolderSettingRow("Медиа (фото и видео)", mediaFolder) { folderPickerTarget = "media"; folderPickerPath = "" }
                            FolderSettingRow("Плеер (фильмы и клипы)", playerFolder) { folderPickerTarget = "player"; folderPickerPath = "" }
                            FolderSettingRow("Музыка", musicFolder) { folderPickerTarget = "music"; folderPickerPath = "" }
                            FolderSettingRow("Документы", documentsFolder) { folderPickerTarget = "documents"; folderPickerPath = "" }
                            Text("Кеш", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 16.dp, bottom = 8.dp))
                            Text("Миниатюры видео хранятся на устройстве, чтобы не загружать их повторно.", style = MaterialTheme.typography.bodySmall)
                            OutlinedButton(onClick = {
                                File(context.cacheDir, "video_thumbnails").deleteRecursively()
                                DavGalleryLog.write("Кеш миниатюр видео очищен пользователем")
                                progress = "Кеш миниатюр очищен"
                            }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) { Icon(Icons.Rounded.DeleteSweep, null); Spacer(Modifier.width(8.dp)); Text("Очистить кеш видео") }
                        }
                        tab == MainTab.MORE && moreSection == MoreSection.LOGS -> {
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
                                IconButton(onClick = { moreSection = MoreSection.HOME }) { Icon(Icons.Rounded.ArrowBack, "Назад") }
                                Text("Логи", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                                Spacer(Modifier.weight(1f))
                                IconButton(onClick = { logsText = DavGalleryLog.read() }) { Icon(Icons.Rounded.Refresh, "Обновить") }
                                TextButton(onClick = { logSavePicker.launch("DavGallery-logs.txt") }) { Icon(Icons.Rounded.SaveAlt, null); Text("TXT") }
                                IconButton(onClick = { DavGalleryLog.clear(); logsText = "" }) { Icon(Icons.Rounded.DeleteSweep, "Очистить") }
                            }
                            Text("Здесь сохраняются ошибки и время выполнения операций. Пароли не записываются.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            SelectionContainer { Text(logsText.ifBlank { "Лог пока пуст." }, modifier = Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()).padding(top = 10.dp), style = MaterialTheme.typography.bodySmall) }
                        }
                        tab == MainTab.MORE && moreSection == MoreSection.SERVERS -> {
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
                                IconButton(onClick = { moreSection = MoreSection.HOME }) { Icon(Icons.Rounded.ArrowBack, "Назад") }
                                Text("Серверы", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                                Spacer(Modifier.weight(1f))
                                TextButton(onClick = { showConnect = true }) { Icon(Icons.Rounded.Add, null); Text("Добавить") }
                            }

                            if (servers.isEmpty()) {
                                EmptyState(
                                    "Подключите своё облако",
                                    "Работает с WebDAV на домене или IP, через HTTP/HTTPS и любой порт.",
                                    Icons.Rounded.CloudOff
                                )
                            }

                            servers.forEach { server ->
                                Card(
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 5.dp)
                                        .clickable { activate(server) },
                                    shape = RoundedCornerShape(20.dp)
                                ) {
                                    Row(
                                        Modifier.padding(16.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Box(
                                            Modifier
                                                .size(46.dp)
                                                .clip(CircleShape)
                                                .background(
                                                    MaterialTheme.colorScheme.secondaryContainer
                                                ),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                Icons.Rounded.Cloud,
                                                null,
                                                tint = MaterialTheme.colorScheme.primary
                                            )
                                        }

                                        Spacer(Modifier.width(12.dp))

                                        Column(Modifier.weight(1f)) {
                                            Text(
                                                server.name,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                            Text(
                                                server.url,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1
                                            )
                                        }

                                        if (activeServer == server) {
                                            Icon(
                                                Icons.Rounded.CheckCircle,
                                                null,
                                                tint = MaterialTheme.colorScheme.primary
                                            )
                                        }

                                        IconButton(
                                            onClick = {
                                                servers = servers - server
                                                store.saveServers(servers)

                                                if (activeServer == server) {
                                                    activeServer = null
                                                    client = null
                                                }
                                            }
                                        ) {
                                            Icon(
                                                Icons.Rounded.DeleteOutline,
                                                "Удалить подключение"
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        tab == MainTab.FAVORITES -> {
                            Spacer(Modifier.height(8.dp))
                            Text("Избранное", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                listOf("Плеер", "Музыка", "Медиа", "Документы").forEach { section ->
                                    FilterChip(selected = favoriteCategory == section, onClick = { favoriteCategory = section }, label = { Text(section) })
                                }
                            }
                            if (favoritesLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
                            val categoryEntries = favoriteEntries.filter { entry ->
                                val ext = entry.name.substringAfterLast('.', "").lowercase()
                                when (favoriteCategory) {
                                    "Плеер" -> entry.isVideo
                                    "Музыка" -> ext in setOf("mp3", "m4a", "flac", "wav", "ogg", "aac", "opus", "wma")
                                    "Медиа" -> entry.isImage
                                    else -> ext in setOf("pdf", "txt", "md", "csv", "docx", "xlsx", "pptx")
                                }
                            }
                            if (categoryEntries.isEmpty() && !favoritesLoading) {
                                EmptyState("Здесь пока пусто", "Добавляйте файлы в избранное из просмотра.", Icons.Rounded.FavoriteBorder)
                            } else {
                                LazyColumn(Modifier.fillMaxSize()) {
                                    lazyItems(categoryEntries, key = { it.href }) { entry ->
                                        ListItem(
                                            headlineContent = { Text(entry.name, maxLines = 1) },
                                            supportingContent = { Text(entry.href.substringBeforeLast('/'), maxLines = 1) },
                                            leadingContent = { Icon(Icons.Rounded.Favorite, null) },
                                            trailingContent = {
                                                IconButton(onClick = {
                                                    favorites = favorites - favoriteKey(activeServer, entry)
                                                    store.saveFavorites(favorites)
                                                }) { Icon(Icons.Rounded.FavoriteBorder, "Убрать из избранного") }
                                            },
                                            modifier = Modifier.clickable {
                                                if (favoriteCategory == "Плеер" || favoriteCategory == "Медиа") {
                                                    viewerItems = categoryEntries
                                                    viewerIndex = categoryEntries.indexOfFirst { it.href == entry.href }.coerceAtLeast(0)
                                                    showViewer = true
                                                } else if (favoriteCategory == "Документы") {
                                                    scope.launch {
                                                        try {
                                                            val local = File(context.cacheDir, "documents/" + sha256(entry.href) + "-" + entry.name)
                                                            if (!local.exists() || local.length() == 0L) {
                                                                withContext(Dispatchers.IO) { local.parentFile?.mkdirs() }
                                                                client!!.download(entry, local)
                                                            }
                                                            documentFile = local
                                                            documentTitle = entry.name
                                                documentEntry = entry
                                                            showDocumentViewer = true
                                                        } catch (e: Exception) { error = e.message ?: "Не удалось открыть документ" }
                                                    }
                                                } else { tab = MainTab.AUDIO }
                                            }
                                        )
                                    }
                                }
                            }
                        }
                        tab == MainTab.AUDIO -> {
                            AudioPlayerScreen(
                                client = client!!,
                                serverKey = sha256(activeServer?.url.orEmpty()).take(16),
                                selectedFolder = musicFolder,
                                onError = { error = it },
                                shuffleOnEnter = shuffleMode == 1 || (shuffleMode == 2 && shuffleStartupPending),
                                onlyFavorites = musicFavoritesOnly,
                                onOnlyFavoritesChange = { enabled ->
                                    musicFavoritesOnly = enabled
                                    settingsPrefs.edit().putBoolean("music_favorites_only", enabled).apply()
                                },
                                isFavorite = { entry -> favoriteKey(activeServer, entry) in favorites },
                                onFavorite = { entry ->
                                    val key = favoriteKey(activeServer, entry)
                                    favorites = if (key in favorites) favorites - key else favorites + key
                                    store.saveFavorites(favorites)
                                }
                            )
                        }
                        client == null -> {
                            Spacer(Modifier.height(36.dp))

                            EmptyState(
                                "Все ваши фото — в одном месте",
                                "Чтобы подключить хранилище, откройте «Ещё» → «Серверы». Фото, видео, музыка и документы настраиваются отдельно.",
                                Icons.Rounded.Cloud
                            )

                        }

                        tab == MainTab.SEARCH -> {
                            Spacer(Modifier.height(10.dp))

                            OutlinedTextField(
                                value = query,
                                onValueChange = { query = it },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                placeholder = {
                                    Text("Найти фото, видео или файл")
                                },
                                leadingIcon = {
                                    Icon(Icons.Rounded.Search, null)
                                },
                                trailingIcon = {
                                    if (query.isNotEmpty()) {
                                        IconButton(
                                            onClick = {
                                                query = ""
                                                searchResults = emptyList()
                                            }
                                        ) {
                                            Icon(Icons.Rounded.Close, null)
                                        }
                                    }
                                },
                                shape = RoundedCornerShape(18.dp)
                            )

                            Spacer(Modifier.height(8.dp))

                            Button(
                                onClick = {
                                    val current = client ?: return@Button
                                    loading = true
                                    error = null
                                    searchResults = emptyList()

                                    scope.launch {
                                        try {
                                            loading = true
                                            error = null
                                            searchResults = current.search(query)
                                        } catch (e: Exception) {
                                            error = e.message ?: "Ошибка поиска"
                                        } finally {
                                            loading = false
                                        }
                                    }
                                },
                                enabled = query.isNotBlank() && !loading,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(Icons.Rounded.Search, null)
                                Spacer(Modifier.width(8.dp))
                                Text("Искать во всём хранилище")
                            }

                            if (loading) {
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                            }

                            error?.let { ErrorLine(it) }

                            if (searchResults.isEmpty() && !loading) {
                                EmptyState(
                                    if (query.isBlank()) "Поиск по всему серверу"
                                    else "Ничего не найдено",
                                    "Поиск проходит по папкам и вложенным каталогам.",
                                    Icons.Rounded.ManageSearch
                                )
                            }

                            LazyVerticalGrid(
                                columns = GridCells.Adaptive(148.dp),
                                contentPadding = PaddingValues(
                                    top = 12.dp,
                                    bottom = 88.dp
                                ),
                                horizontalArrangement = Arrangement.spacedBy(9.dp),
                                verticalArrangement = Arrangement.spacedBy(9.dp)
                            ) {
                                items(
                                    searchResults,
                                    key = { it.first }
                                ) { (foundPath, item) ->
                                    GalleryTile(
                                        item,
                                        client!!,
                                        offlineFile(item.href).takeIf(File::exists),
                                        onClick = {
                                            if (item.isDirectory) {
                                                path = foundPath
                                                tab = MainTab.FOLDERS
                                                refresh(foundPath, force = false)
                                            } else {
                                                viewerItems = searchResults
                                                    .map { it.second }
                                                    .filter { it.isImage || it.isVideo }

                                                viewerIndex = viewerItems
                                                    .indexOfFirst { it.href == item.href }
                                                    .coerceAtLeast(0)

                                                showViewer = true
                                            }
                                        },
                                        onDownload = {
                                            selected = item
                                            downloadPicker.launch(item.name)
                                        },
                                        onDelete = { deleteGalleryTarget = item }
                                    )
                                }
                            }
                        }

                        else -> {
                            Spacer(Modifier.height(8.dp))

                            if (tab == MainTab.MEDIA || tab == MainTab.VIDEO) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        if (tab == MainTab.MEDIA) "Медиа" else "Плеер",
                                        style = MaterialTheme.typography.headlineSmall,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.weight(1f)
                                    )

                                }
                            } else {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        if (tab == MainTab.DOCUMENTS) "Доки" else "Папки и файлы",
                                        style = MaterialTheme.typography.headlineSmall,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.weight(1f)
                                    )

                                    if (tab == MainTab.FOLDERS) {
                                        TextButton(
                                            onClick = {
                                                newFolderName = ""
                                                showNewFolder = true
                                            }
                                        ) {
                                            Icon(Icons.Rounded.CreateNewFolder, null)
                                            Text("Папка")
                                        }
                                    }

                                    IconButton(onClick = { refresh(path) }) {
                                        Icon(Icons.Rounded.Refresh, "Обновить")
                                    }
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    if (path.isBlank()) activeServer?.url ?: "/"
                                    else "/$path",
                                    modifier = Modifier.weight(1f),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1
                                )

                                if (path.trim('/') != sectionRoot()) {
                                    TextButton(
                                        onClick = {
                                            val root = sectionRoot()
                                            val parent = path.substringBeforeLast('/', "")
                                            refresh(if (root.isNotBlank() && parent.length < root.length) root else parent, force = false)
                                        }
                                    ) {
                                        Icon(Icons.Rounded.ArrowUpward, null)
                                        Text("Вверх")
                                    }
                                }
                            }

                            if (loading) {
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                            }

                            progress?.let {
                                Text(
                                    it,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }

                            error?.let { ErrorLine(it) }

                            val visibleUnsorted = entries.filter { entry ->
                                (
                                        tab == MainTab.FOLDERS || tab == MainTab.DOCUMENTS ||
                                                entry.isDirectory ||
                                                (tab == MainTab.MEDIA && (entry.isImage || entry.isVideo)) ||
                                                (tab == MainTab.VIDEO && entry.isVideo)
                                        ) && (
                                        tab == MainTab.DOCUMENTS || !offlineOnly || offlineFile(entry.href).exists()
                                        ) && (
                                        tab != MainTab.VIDEO || !videoFavoritesOnly || entry.isDirectory || favoriteKey(activeServer, entry) in favorites
                                        )
                            }
                            val visible = if (tab == MainTab.VIDEO && shuffleMode != 0) {
                                remember(visibleUnsorted, shuffleMode, shuffleRevision) { visibleUnsorted.shuffled() }
                            } else if (tab == MainTab.DOCUMENTS) visibleUnsorted else visibleUnsorted.sortedWith(
                                when (sortMode) {
                                    "Дата" -> compareByDescending<DavEntry> { it.modified }
                                    "Размер" -> compareByDescending<DavEntry> { it.size }
                                    else -> compareBy<DavEntry> { it.name.lowercase() }
                                }.let { comparator ->
                                    compareByDescending<DavEntry> { it.isDirectory }.then(comparator)
                                }
                            )

                            if (tab != MainTab.DOCUMENTS) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 4.dp, bottom = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    if (tab == MainTab.VIDEO) {
                                        FilterChip(
                                            selected = videoFavoritesOnly,
                                            onClick = {
                                                videoFavoritesOnly = !videoFavoritesOnly
                                                settingsPrefs.edit().putBoolean("video_favorites_only", videoFavoritesOnly).apply()
                                            },
                                            label = { Text("Только избранное") },
                                            leadingIcon = { Icon(Icons.Rounded.Favorite, null, Modifier.size(16.dp)) }
                                        )
                                    }
                                    FilterChip(
                                        selected = offlineOnly,
                                        onClick = { offlineOnly = !offlineOnly },
                                        label = { Text("Только офлайн") },
                                        leadingIcon = {
                                            Icon(Icons.Rounded.CloudDone, null, Modifier.size(16.dp))
                                        }
                                    )
                                    Spacer(Modifier.weight(1f))
                                    var sortMenuExpanded by remember { mutableStateOf(false) }
                                    Box {
                                        TextButton(onClick = { sortMenuExpanded = true }) {
                                            Icon(Icons.Rounded.Sort, null)
                                            Text(sortMode)
                                        }
                                        DropdownMenu(
                                            expanded = sortMenuExpanded,
                                            onDismissRequest = { sortMenuExpanded = false }
                                        ) {
                                            listOf("Имя", "Дата", "Размер").forEach { option ->
                                                DropdownMenuItem(
                                                    text = { Text(option) },
                                                    onClick = {
                                                        sortMode = option
                                                        sortMenuExpanded = false
                                                    },
                                                    leadingIcon = {
                                                        if (sortMode == option) {
                                                            Icon(Icons.Rounded.Check, null)
                                                        }
                                                    }
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            if (visible.isEmpty() && !loading) {
                                EmptyState(
                                    if (tab == MainTab.VIDEO) "Видео не найдено" else if (tab == MainTab.DOCUMENTS) "Документы не найдены" else "Здесь пока пусто",
                                    if (tab == MainTab.VIDEO) {
                                        "Проверь папку для видео в настройках или открой раздел «Папки»."
                                    } else {
                                        "Откройте папку или загрузите файлы на сервер."
                                    },
                                    if (tab == MainTab.VIDEO) Icons.Rounded.Movie
                                    else Icons.Rounded.PhotoLibrary
                                )
                            }


                            val grouped = visible
                                .filterNot { it.isDirectory }
                                .filter { if (tab == MainTab.VIDEO) it.isVideo else (it.isImage || it.isVideo) }
                                .groupBy {
                                    it.modified.take(16).ifBlank { "Без даты" }
                                }

                            if (tab == MainTab.FOLDERS || tab == MainTab.DOCUMENTS) {
                                FileManager(
                                    entries = visible,
                                    client = client!!,
                                    currentPath = path,
                                    onRefresh = { refresh(path) },
                                    onOpenFolder = { folder ->
                                        refresh(
                                            listOf(path, folder.name)
                                                .filter(String::isNotBlank)
                                                .joinToString("/"),
                                            force = false
                                        )
                                    },
                                    onOpenFile = { item ->
                                        if (tab == MainTab.DOCUMENTS) {
                                            scope.launch {
                                                try {
                                                    loading = true
                                                    progress = "Загрузка документа…"
                                                    val local = File(context.cacheDir, "documents/${sha256(item.href)}-${item.name}")
                                                    if (!local.exists() || local.length() == 0L) {
                                                        withContext(Dispatchers.IO) { local.parentFile?.mkdirs() }
                                                        client!!.download(item, local)
                                                    }
                                                    documentFile = local
                                                    documentTitle = item.name
                                    documentEntry = item
                                                    showDocumentViewer = true
                                                } catch (e: Exception) { error = e.message ?: "Не удалось открыть документ" }
                                                finally { loading = false; progress = null }
                                            }
                                        } else if (tab != MainTab.DOCUMENTS && (item.isImage || item.isVideo)) {
                                            viewerItems = listOf(item)
                                            viewerIndex = 0
                                            showViewer = true
                                        } else {
                                            selected = item
                                            downloadPicker.launch(item.name)
                                        }
                                    },
                                    onDownload = { item ->
                                        selected = item
                                        downloadPicker.launch(item.name)
                                    },
                                    onError = { error = it },
                                    onBusy = { busy, message ->
                                        loading = busy
                                        progress = message
                                    }
                                )
                            } else {
                                LazyVerticalGrid(
                                    state = galleryGridState,
                                    columns = GridCells.Adaptive(116.dp),
                                    contentPadding = PaddingValues(
                                        top = 10.dp,
                                        bottom = 92.dp
                                    ),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    items(
                                        visible.filter { it.isDirectory },
                                        key = { it.href }
                                    ) { folder ->
                                        GalleryTile(
                                            folder,
                                            client!!,
                                            null,
                                            onClick = {
                                                refresh(
                                                    listOf(path, folder.name)
                                                        .filter(String::isNotBlank)
                                                        .joinToString("/"),
                                                    force = false
                                                )
                                            },
                                            onDownload = {},
                                            onDelete = {}
                                        )
                                    }

                                    grouped.forEach { (date, media) ->
                                        item(
                                            span = { GridItemSpan(maxLineSpan) }
                                        ) {
                                            Text(
                                                date,
                                                style = MaterialTheme.typography.titleSmall,
                                                fontWeight = FontWeight.SemiBold,
                                                modifier = Modifier.padding(
                                                    top = 8.dp,
                                                    bottom = 2.dp
                                                )
                                            )
                                        }

                                        items(
                                            media,
                                            key = { it.href }
                                        ) { item ->
                                            GalleryTile(
                                                item,
                                                client!!,
                                                offlineFile(item.href).takeIf(File::exists),
                                                onClick = {
                                                    val list = visible.filter {
                                                        if (tab == MainTab.VIDEO) it.isVideo else (it.isImage || it.isVideo)
                                                    }
                                                    viewerItems = list
                                                    viewerIndex = list.indexOfFirst {
                                                        it.href == item.href
                                                    }.coerceAtLeast(0)
                                                    showViewer = true
                                                },
                                                onDownload = {
                                                    selected = item
                                                    downloadPicker.launch(item.name)
                                                },
                                                onDelete = { deleteGalleryTarget = item }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FolderSettingRow(
    title: String,
    value: String,
    onChoose: () -> Unit
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Medium)
            Text(
                if (value.isBlank()) "Корень сервера" else "/$value",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1
            )
        }
        OutlinedButton(onClick = onChoose) { Text("Выбрать") }
    }
}

private fun favoriteKey(
    server: DavServer?,
    entry: DavEntry
) = "${server?.url.orEmpty()}|${entry.href}"

private fun sha256(value: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray())
        .joinToString("") { "%02x".format(it) }

@Composable
private fun GalleryTile(
    item: DavEntry,
    client: WebDavClient,
    local: File?,
    onClick: () -> Unit,
    onDownload: () -> Unit,
    onDelete: () -> Unit
) {
    var menuExpanded by remember(item.href) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(RoundedCornerShape(15.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center
        ) {
            when {
                item.isImage -> {
                    val originalUrl = client.absoluteUrlForHref(item.href)
                    val thumbUrl = remember(originalUrl) {
                        VideoFrameCache.buildServerThumbUrl(originalUrl)
                    }
                    var useFallback by remember(item.href) { mutableStateOf(false) }
                    val imageData = when {
                        local != null -> local
                        !useFallback && thumbUrl != null -> thumbUrl
                        else -> originalUrl
                    }

                    AsyncImage(
                        model = ImageRequest.Builder(LocalContext.current)
                            .data(imageData)
                            .apply {
                                if (local == null) {
                                    addHeader(
                                        "Authorization",
                                        client.authorizationHeader()
                                    )
                                }
                            }
                            .crossfade(true)
                            .build(),
                        onError = {
                            if (local == null && !useFallback && thumbUrl != null) {
                                useFallback = true
                            }
                        },
                        contentDescription = item.name,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop
                    )
                }



                item.isDirectory -> Icon(
                    Icons.Rounded.Folder,
                    null,
                    modifier = Modifier.size(54.dp),
                    tint = MaterialTheme.colorScheme.primary
                )

                item.isVideo -> VideoThumbnail(
                    item = item,
                    client = client,
                    local = local
                )

                else -> Icon(
                    Icons.Rounded.InsertDriveFile,
                    null,
                    modifier = Modifier.size(48.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (local != null) {
                Icon(
                    Icons.Rounded.OfflinePin,
                    "Доступно офлайн",
                    tint = Color.White,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(7.dp)
                        .background(Color.Black.copy(.45f), CircleShape)
                        .padding(4.dp)
                )
            }

            if (!item.isDirectory) {
                Box(Modifier.align(Alignment.TopEnd).padding(3.dp)) {
                    IconButton(
                        onClick = { menuExpanded = true },
                        modifier = Modifier.size(30.dp).background(Color.Black.copy(.42f), CircleShape)
                    ) { Icon(Icons.Rounded.MoreVert, "Действия", tint = Color.White, modifier = Modifier.size(18.dp)) }
                    DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                        DropdownMenuItem(text = { Text("Скачать") }, leadingIcon = { Icon(Icons.Rounded.Download, null) }, onClick = { menuExpanded = false; onDownload() })
                        DropdownMenuItem(text = { Text("Удалить") }, leadingIcon = { Icon(Icons.Rounded.DeleteOutline, null) }, onClick = { menuExpanded = false; onDelete() })
                    }
                }
            }
        }

        Text(
            item.name,
            Modifier.padding(start = 3.dp, top = 5.dp, end = 3.dp),
            maxLines = 1,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun FileRow(
    item: DavEntry,
    onClick: () -> Unit,
    onDownload: () -> Unit
) {
    Card(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp)
    ) {
        Row(
            Modifier.padding(horizontal = 13.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                when {
                    item.isDirectory -> Icons.Rounded.Folder
                    item.isImage -> Icons.Rounded.Image
                    item.isVideo -> Icons.Rounded.Movie
                    else -> Icons.Rounded.InsertDriveFile
                },
                null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(29.dp)
            )

            Spacer(Modifier.width(12.dp))

            Column(Modifier.weight(1f)) {
                Text(item.name, maxLines = 1, fontWeight = FontWeight.Medium)

                if (!item.isDirectory) {
                    Text(
                        formatSize(item.size),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (!item.isDirectory) {
                IconButton(onClick = onDownload) {
                    Icon(Icons.Rounded.Download, "Скачать")
                }
            } else {
                Icon(Icons.Rounded.ChevronRight, null)
            }
        }
    }
}

@Composable
private fun ErrorLine(message: String) {
    Text(
        message,
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(vertical = 6.dp)
    )
}

@Composable
private fun EmptyState(
    title: String,
    subtitle: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector
) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 42.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            icon,
            null,
            modifier = Modifier.size(58.dp),
            tint = MaterialTheme.colorScheme.primary.copy(alpha = .8f)
        )

        Spacer(Modifier.height(14.dp))

        Text(
            title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold
        )

        Spacer(Modifier.height(5.dp))

        Text(
            subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun ConnectDialog(
    onDismiss: () -> Unit,
    onConnect: (DavServer) -> Unit
) {
    var name by remember { mutableStateOf("Мой сервер") }
    var url by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Новое подключение") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(9.dp)
            ) {
                Text(
                    "Введите адрес с протоколом, портом и путём WebDAV. Например: https://cloud.example.com:8443/remote.php/dav/files/user/. Для защиты пароля рекомендуется HTTPS: HTTP не шифрует трафик.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                OutlinedTextField(
                    name,
                    { name = it },
                    label = { Text("Название") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    url,
                    { url = it },
                    label = { Text("Адрес сервера") },
                    placeholder = { Text("https://domain:8443/dav/") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri
                    )
                )

                OutlinedTextField(
                    user,
                    { user = it },
                    label = { Text("Логин") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    password,
                    { password = it },
                    label = { Text("Пароль") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (url.isNotBlank()) {
                        onConnect(
                            DavServer(
                                name.ifBlank { url },
                                url,
                                user,
                                password
                            )
                        )
                    }
                }
            ) {
                Text("Подключить")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Отмена")
            }
        }
    )
}

@UnstableApi
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MediaViewer(
    items: List<DavEntry>,
    initialIndex: Int,
    shuffleMode: Int,
    client: WebDavClient,
    dark: Boolean,
    localFile: (DavEntry) -> File,
    offlineVersion: Int,
    isFavorite: (DavEntry) -> Boolean,
    onFavorite: (DavEntry) -> Unit,
    onOffline: (DavEntry) -> Unit,
    onDownload: (DavEntry) -> Unit,
    onClose: () -> Unit
) {
    val context = LocalContext.current

    // Системная кнопка и жест «Назад» закрывают просмотр.
    BackHandler(enabled = true) {
        onClose()
    }

    val playerPrefs = remember {
        context.getSharedPreferences("galleryd_player", android.content.Context.MODE_PRIVATE)
    }
    // Всегда открываем именно тот элемент, по которому нажал пользователь.
    // Позиция последнего видео сохраняется отдельно и применяется только
    // когда пользователь снова явно открывает это же видео.
    val pagerState = rememberPagerState(
        initialPage = initialIndex.coerceIn(items.indices)
    ) {
        items.size
    }

    val item = items[pagerState.currentPage]
    val isOffline = remember(item.href, offlineVersion) {
        localFile(item).exists()
    }
    var videoControlsVisible by remember { mutableStateOf(true) }
    var landscapeMode by remember { mutableStateOf(false) }
    val shuffleEnabled = shuffleMode != 0
    var resizeMode by remember {
        mutableIntStateOf(playerPrefs.getInt("resize_mode", AspectRatioFrameLayout.RESIZE_MODE_FIT))
    }
    var showPlayerSettings by remember { mutableStateOf(false) }
    var playbackSpeed by remember { mutableFloatStateOf(playerPrefs.getFloat("playback_speed", 1f)) }
    val activity = context as? Activity
    val viewerScope = rememberCoroutineScope()

    fun moveToNextVideo() {
        val videoIndices = items.indices.filter { items[it].isVideo }
        if (videoIndices.isEmpty()) return
        val currentIndex = pagerState.currentPage
        val nextIndex = if (shuffleEnabled && videoIndices.size > 1) {
            videoIndices.filter { it != currentIndex }.random()
        } else {
            videoIndices.firstOrNull { it > currentIndex } ?: videoIndices.first()
        }
        viewerScope.launch { pagerState.animateScrollToPage(nextIndex) }
    }

    fun moveToPreviousVideo() {
        val videoIndices = items.indices.filter { items[it].isVideo }
        if (videoIndices.isEmpty()) return
        val currentIndex = pagerState.currentPage
        val previousIndex = if (shuffleEnabled && videoIndices.size > 1) {
            videoIndices.filter { it != currentIndex }.random()
        } else {
            videoIndices.lastOrNull { it < currentIndex } ?: videoIndices.last()
        }
        viewerScope.launch { pagerState.animateScrollToPage(previousIndex) }
    }

    // При закрытии просмотрщика возвращаем обычную ориентацию и системные панели.
    DisposableEffect(dark) {
        activity?.window?.statusBarColor = android.graphics.Color.BLACK
        @Suppress("DEPRECATION")
        activity?.window?.decorView?.systemUiVisibility =
            (activity?.window?.decorView?.systemUiVisibility ?: 0) and
                    android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
        onDispose {
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            @Suppress("DEPRECATION")
            activity?.window?.decorView?.systemUiVisibility = 0
            activity?.window?.statusBarColor = if (dark) {
                android.graphics.Color.rgb(16, 17, 22)
            } else {
                android.graphics.Color.rgb(248, 249, 252)
            }
            @Suppress("DEPRECATION")
            activity?.window?.decorView?.systemUiVisibility = if (dark) {
                0
            } else {
                android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            }
        }
    }

    Surface(
        Modifier.fillMaxSize(),
        color = Color.Black
    ) {
        Box(Modifier.fillMaxSize()) {
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize(),
                key = { items[it].href }
            ) { page ->
                val entry = items[page]
                MediaPage(
                    entry,
                    client,
                    localFile(entry),
                    isActive = page == pagerState.currentPage,
                    resizeMode = resizeMode,
                    playbackSpeed = playbackSpeed,
                    onPreviousVideo = { moveToPreviousVideo() },
                    onNextVideo = { moveToNextVideo() },
                    onVideoEnded = { moveToNextVideo() },
                    onControllerVisibilityChanged = { videoControlsVisible = it }
                )
            }

            // statusBarsPadding опускает панель ниже системного статус-бара.
            if (!item.isVideo || videoControlsVisible) Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .background(Color.Black.copy(alpha = 0.48f))
                    .statusBarsPadding()
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onClose) {
                    Icon(
                        Icons.Rounded.Close,
                        "Закрыть",
                        tint = Color.White
                    )
                }

                Column(Modifier.weight(1f)) {
                    Text(
                        item.name,
                        color = Color.White,
                        maxLines = 1,
                        fontWeight = FontWeight.Medium
                    )

                    Text(
                        "${pagerState.currentPage + 1} из ${items.size}",
                        color = Color.White.copy(.7f),
                        style = MaterialTheme.typography.labelSmall
                    )
                }

                IconButton(onClick = { onFavorite(item) }) {
                    Icon(
                        if (isFavorite(item)) {
                            Icons.Rounded.Favorite
                        } else {
                            Icons.Rounded.FavoriteBorder
                        },
                        "В избранное",
                        tint = if (isFavorite(item)) {
                            Color(0xFFFF6B81)
                        } else {
                            Color.White
                        }
                    )
                }

                IconButton(onClick = { onOffline(item) }) {
                    Icon(
                        if (isOffline) Icons.Rounded.CloudDone
                        else Icons.Rounded.OfflinePin,
                        if (isOffline) "Удалить офлайн-копию"
                        else "Сохранить офлайн",
                        tint = Color.White
                    )
                }

                IconButton(onClick = { onDownload(item) }) {
                    Icon(
                        Icons.Rounded.Download,
                        "Скачать",
                        tint = Color.White
                    )
                }

                if (item.isVideo) {
                    Box {
                        IconButton(onClick = { showPlayerSettings = true }) {
                            Icon(Icons.Rounded.Settings, "Настройки плеера", tint = Color.White)
                        }
                        DropdownMenu(
                            expanded = showPlayerSettings,
                            onDismissRequest = { showPlayerSettings = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text("По центру") },
                                leadingIcon = { if (resizeMode == AspectRatioFrameLayout.RESIZE_MODE_FIT) Icon(Icons.Rounded.Check, null) },
                                onClick = {
                                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                                    playerPrefs.edit().putInt("resize_mode", resizeMode).apply()
                                    showPlayerSettings = false
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("По ширине") },
                                leadingIcon = { if (resizeMode == AspectRatioFrameLayout.RESIZE_MODE_FIXED_WIDTH) Icon(Icons.Rounded.Check, null) },
                                onClick = {
                                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIXED_WIDTH
                                    playerPrefs.edit().putInt("resize_mode", resizeMode).apply()
                                    showPlayerSettings = false
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Заполнить экран") },
                                leadingIcon = { if (resizeMode == AspectRatioFrameLayout.RESIZE_MODE_ZOOM) Icon(Icons.Rounded.Check, null) },
                                onClick = {
                                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                                    playerPrefs.edit().putInt("resize_mode", resizeMode).apply()
                                    showPlayerSettings = false
                                }
                            )
                            Divider()
                            listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f).forEach { speed ->
                                DropdownMenuItem(
                                    text = { Text("Скорость: ${speed}x") },
                                    leadingIcon = {
                                        if (playbackSpeed == speed) Icon(Icons.Rounded.Check, null)
                                    },
                                    onClick = {
                                        playbackSpeed = speed
                                        playerPrefs.edit().putFloat("playback_speed", speed).apply()
                                        showPlayerSettings = false
                                    }
                                )
                            }
                        }
                    }

                    IconButton(onClick = {
                        landscapeMode = !landscapeMode
                        if (landscapeMode) {
                            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                            @Suppress("DEPRECATION")
                            activity?.window?.decorView?.systemUiVisibility = (
                                    android.view.View.SYSTEM_UI_FLAG_FULLSCREEN or
                                            android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                                            android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                                            android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                                            android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                                            android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                                    )
                        } else {
                            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                            @Suppress("DEPRECATION")
                            activity?.window?.decorView?.systemUiVisibility = 0
                        }
                    }) {
                        Icon(
                            if (landscapeMode) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen,
                            if (landscapeMode) "Вернуть обычный экран" else "Развернуть горизонтально",
                            tint = Color.White
                        )
                    }
                }
            }
        }
    }
}

@UnstableApi
@OptIn(UnstableApi::class)
@Composable
private fun MediaPage(
    entry: DavEntry,
    client: WebDavClient,
    local: File,
    isActive: Boolean,
    resizeMode: Int,
    playbackSpeed: Float,
    onPreviousVideo: () -> Unit,
    onNextVideo: () -> Unit,
    onVideoEnded: () -> Unit,
    onControllerVisibilityChanged: (Boolean) -> Unit
) {
    val context = LocalContext.current
    val currentOnVideoEnded by rememberUpdatedState(onVideoEnded)
    val currentOnPreviousVideo by rememberUpdatedState(onPreviousVideo)
    val currentOnNextVideo by rememberUpdatedState(onNextVideo)

    if (entry.isVideo && isActive) {
        // У каждой активной страницы только один элемент. Переключением видео
        // управляет HorizontalPager, а не параллельный плейлист ExoPlayer.
        val player = remember(entry.href) {
            val dataSource = DefaultHttpDataSource.Factory()
                .setDefaultRequestProperties(
                    mapOf("Authorization" to client.authorizationHeader())
                )
            val mediaUri = if (local.exists()) {
                Uri.fromFile(local)
            } else {
                Uri.parse(client.absoluteUrlForHref(entry.href))
            }
            val mediaItem = MediaItem.Builder()
                .setMediaId(entry.href)
                .setUri(mediaUri)
                .setMimeType(
                    entry.contentType.takeIf { it.startsWith("video/") } ?: "video/mp4"
                )
                .build()

            ExoPlayer.Builder(context)
                .setMediaSourceFactory(
                    androidx.media3.exoplayer.source.DefaultMediaSourceFactory(dataSource)
                )
                .build()
                .apply {
                    val prefs = context.getSharedPreferences(
                        "galleryd_player",
                        android.content.Context.MODE_PRIVATE
                    )
                    val savedHref = prefs.getString("last_video_href", null)
                    val savedPosition = prefs.getLong("last_video_position", 0L)
                    val startPosition = if (savedHref == entry.href) savedPosition else 0L
                    setMediaItem(mediaItem, startPosition)
                    prepare()
                    setPlaybackSpeed(playbackSpeed)
                    playWhenReady = true
                }
        }

        DisposableEffect(player) {
            val listener = object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_ENDED) currentOnVideoEnded()
                }
            }
            player.addListener(listener)
            onDispose {
                player.removeListener(listener)
                player.currentMediaItem?.mediaId?.let { href ->
                    context.getSharedPreferences("galleryd_player", android.content.Context.MODE_PRIVATE)
                        .edit()
                        .putString("last_video_href", href)
                        .putLong("last_video_position", player.currentPosition)
                        .apply()
                }
                player.pause()
                player.release()
            }
        }

        var playerView by remember { mutableStateOf<PlayerView?>(null) }
        var controllerVisible by remember { mutableStateOf(true) }

        BoxWithConstraints(Modifier.fillMaxSize()) {
            AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        this.player = player
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                        useController = true
                        controllerShowTimeoutMs = 3000
                        setResizeMode(resizeMode)
                        // Убираем нижнюю шестерёнку Media3 (меню аудиодорожек/скорости).
                        findViewById<android.view.View>(androidx.media3.ui.R.id.exo_settings)
                            ?.visibility = android.view.View.GONE
                        // Переходы между видео выполняются нашими кнопками внизу справа.
                        // Штатные кнопки Media3 скрываем, чтобы не было дублей и неактивных значков.
                        findViewById<android.view.View>(androidx.media3.ui.R.id.exo_prev)
                            ?.visibility = android.view.View.GONE
                        findViewById<android.view.View>(androidx.media3.ui.R.id.exo_next)
                            ?.visibility = android.view.View.GONE
                        setControllerVisibilityListener(
                            PlayerView.ControllerVisibilityListener { visibility ->
                                controllerVisible = visibility == android.view.View.VISIBLE
                                onControllerVisibilityChanged(controllerVisible)
                            }
                        )
                        showController()
                        playerView = this
                    }
                },
                modifier = Modifier.fillMaxSize(),
                update = {
                    it.player = player
                    it.controllerShowTimeoutMs = 3000
                    it.setResizeMode(resizeMode)
                    player.setPlaybackSpeed(playbackSpeed)
                    playerView = it
                }
            )

        }
    } else if (entry.isVideo) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(color = Color.White)
        }
    } else {
        var scale by remember(entry.href) {
            mutableFloatStateOf(1f)
        }

        val transform = rememberTransformableState { zoom, _, _ ->
            scale = (scale * zoom).coerceIn(1f, 5f)
        }

        Box(
            Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            AsyncImage(
                model = ImageRequest.Builder(context)
                    .data(
                        if (local.exists()) {
                            local
                        } else {
                            client.absoluteUrlForHref(entry.href)
                        }
                    )
                    .apply {
                        if (!local.exists()) {
                            addHeader(
                                "Authorization",
                                client.authorizationHeader()
                            )
                        }
                    }
                    .crossfade(true)
                    .build(),
                contentDescription = entry.name,
                modifier = Modifier
                    .fillMaxWidth()
                    .graphicsLayer(
                        scaleX = scale,
                        scaleY = scale
                    )
                    .transformable(transform),
                contentScale = ContentScale.Fit
            )
        }
    }
}

private fun formatSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes Б"
    bytes < 1024 * 1024 ->
        "%.1f КБ".format(bytes / 1024.0)
    bytes < 1024L * 1024 * 1024 ->
        "%.1f МБ".format(bytes / (1024.0 * 1024))
    else ->
        "%.1f ГБ".format(bytes / (1024.0 * 1024 * 1024))
}
