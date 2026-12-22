package com.example.davgallery

import androidx.compose.foundation.ExperimentalFoundationApi
import com.example.davgallery.DavGalleryLog
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DriveFileMove
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.Android
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material.icons.rounded.Slideshow
import androidx.compose.material.icons.rounded.TableChart
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.davgallery.data.DavEntry
import com.example.davgallery.data.WebDavClient
import kotlinx.coroutines.launch

private enum class FileManagerOperation { COPY, MOVE }

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FileManager(
    entries: List<DavEntry>,
    client: WebDavClient,
    currentPath: String,
    onRefresh: () -> Unit,
    onOpenFolder: (DavEntry) -> Unit,
    onOpenFile: (DavEntry) -> Unit,
    onDownload: (DavEntry) -> Unit,
    onError: (String) -> Unit,
    onBusy: (Boolean, String?) -> Unit
) {
    val scope = rememberCoroutineScope()
    var selectedHrefs by remember { mutableStateOf<Set<String>>(emptySet()) }
    var menuEntry by remember { mutableStateOf<DavEntry?>(null) }
    var renameEntry by remember { mutableStateOf<DavEntry?>(null) }
    var renameText by remember { mutableStateOf("") }
    var deleteTargets by remember { mutableStateOf<List<DavEntry>?>(null) }
    var destinationTargets by remember { mutableStateOf<List<DavEntry>?>(null) }
    var operation by remember { mutableStateOf(FileManagerOperation.COPY) }
    var destinationPath by remember { mutableStateOf(currentPath) }
    var destinationFolders by remember { mutableStateOf<List<DavEntry>>(emptyList()) }
    var destinationLoading by remember { mutableStateOf(false) }
    var destinationLoadError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(destinationTargets != null, destinationPath) {
        if (destinationTargets != null) {
            destinationLoading = true
            destinationLoadError = null
            try {
                destinationFolders = client.list(destinationPath)
                    .filter { it.isDirectory }
                    .sortedBy { it.name.lowercase() }
            } catch (e: Exception) {
                destinationFolders = emptyList()
                destinationLoadError = e.message ?: "Не удалось загрузить папки"
            } finally {
                destinationLoading = false
            }
        }
    }

    LaunchedEffect(currentPath) {
        selectedHrefs = emptySet()
    }

    val selectedEntries = entries.filter { it.href in selectedHrefs }

    fun performBatch(
        targets: List<DavEntry>,
        label: String,
        action: suspend (DavEntry) -> Unit
    ) {
        if (targets.isEmpty()) return
        scope.launch {
            onBusy(true, label)
            try {
                for (target in targets) {
                    DavGalleryLog.write("Файловая операция начата: ${target.href}")
                    action(target)
                    DavGalleryLog.write("Файловая операция завершена: ${target.href}")
                }
                selectedHrefs = emptySet()
                onRefresh()
            } catch (e: Exception) {
                DavGalleryLog.write("Ошибка файловой операции: ${e.javaClass.simpleName}: ${e.message}")
                onError(e.message ?: "Не удалось выполнить операцию")
            } finally {
                onBusy(false, null)
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (selectedEntries.isNotEmpty()) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text(
                        "Выбрано: ${selectedEntries.size}",
                        fontWeight = FontWeight.SemiBold
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(onClick = {
                            operation = FileManagerOperation.COPY
                            destinationPath = currentPath
                            destinationTargets = selectedEntries
                        }) {
                            Icon(Icons.Rounded.ContentCopy, null)
                            Text("Копировать")
                        }
                        TextButton(onClick = {
                            operation = FileManagerOperation.MOVE
                            destinationPath = currentPath
                            destinationTargets = selectedEntries
                        }) {
                            Icon(Icons.Rounded.DriveFileMove, null)
                            Text("Переместить")
                        }
                        TextButton(onClick = {
                            deleteTargets = selectedEntries
                        }) {
                            Icon(Icons.Rounded.DeleteOutline, null)
                            Text("Удалить")
                        }
                        TextButton(onClick = { selectedHrefs = emptySet() }) {
                            Text("Снять")
                        }
                    }
                }
            }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            items(entries, key = { it.href }) { entry ->
                var expanded by remember(entry.href) { mutableStateOf(false) }
                val isSelected = entry.href in selectedHrefs

                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .combinedClickable(
                            onClick = {
                                if (selectedHrefs.isNotEmpty()) {
                                    selectedHrefs = if (isSelected) {
                                        selectedHrefs - entry.href
                                    } else {
                                        selectedHrefs + entry.href
                                    }
                                } else if (entry.isDirectory) {
                                    onOpenFolder(entry)
                                } else {
                                    onOpenFile(entry)
                                }
                            },
                            onLongClick = {
                                selectedHrefs = selectedHrefs + entry.href
                            }
                        )
                ) {
                    Row(
                        modifier = Modifier.padding(
                            horizontal = 10.dp,
                            vertical = 8.dp
                        ),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (selectedHrefs.isNotEmpty()) {
                            Checkbox(
                                checked = isSelected,
                                onCheckedChange = { checked ->
                                    selectedHrefs = if (checked) {
                                        selectedHrefs + entry.href
                                    } else {
                                        selectedHrefs - entry.href
                                    }
                                }
                            )
                        } else if (entry.isVideo) {
                            Box(Modifier.size(width = 58.dp, height = 48.dp)) {
                                VideoThumbnail(
                                    item = entry,
                                    client = client,
                                    local = null
                                )
                            }
                        } else {
                            Icon(
                                imageVector = fileTypeIcon(entry),
                                contentDescription = fileTypeLabel(entry),
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(30.dp)
                            )
                        }

                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                entry.name,
                                maxLines = 1,
                                fontWeight = FontWeight.Medium
                            )
                            if (!entry.isDirectory) {
                                Text(
                                    formatFileManagerSize(entry.size),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        if (!entry.isDirectory) {
                            IconButton(onClick = { onDownload(entry) }) {
                                Icon(Icons.Rounded.ContentCopy, "Скачать")
                            }
                        }
                        IconButton(onClick = {
                            menuEntry = entry
                            expanded = true
                        }) {
                            Icon(Icons.Rounded.MoreVert, "Действия")
                        }
                        DropdownMenu(
                            expanded = expanded,
                            onDismissRequest = { expanded = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text("Переименовать") },
                                leadingIcon = { Icon(Icons.Rounded.Edit, null) },
                                onClick = {
                                    expanded = false
                                    renameEntry = entry
                                    renameText = entry.name
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Копировать") },
                                leadingIcon = { Icon(Icons.Rounded.ContentCopy, null) },
                                onClick = {
                                    expanded = false
                                    operation = FileManagerOperation.COPY
                                    destinationPath = currentPath
                                    destinationTargets = listOf(entry)
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Переместить") },
                                leadingIcon = { Icon(Icons.Rounded.DriveFileMove, null) },
                                onClick = {
                                    expanded = false
                                    operation = FileManagerOperation.MOVE
                                    destinationPath = currentPath
                                    destinationTargets = listOf(entry)
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Удалить") },
                                leadingIcon = { Icon(Icons.Rounded.DeleteOutline, null) },
                                onClick = {
                                    expanded = false
                                    deleteTargets = listOf(entry)
                                }
                            )
                        }
                    }
                }
            }
        }
    }

    renameEntry?.let { entry ->
        AlertDialog(
            onDismissRequest = { renameEntry = null },
            title = { Text("Переименовать") },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    singleLine = true,
                    label = { Text("Новое имя") }
                )
            },
            confirmButton = {
                Button(
                    enabled = renameText.isNotBlank() &&
                            !renameText.contains('/') &&
                            renameText != entry.name,
                    onClick = {
                        val newName = renameText.trim()
                        renameEntry = null
                        performBatch(listOf(entry), "Переименование…") {
                            client.rename(it, newName)
                        }
                    }
                ) { Text("Сохранить") }
            },
            dismissButton = {
                TextButton(onClick = { renameEntry = null }) {
                    Text("Отмена")
                }
            }
        )
    }

    deleteTargets?.let { targets ->
        AlertDialog(
            onDismissRequest = { deleteTargets = null },
            title = { Text("Удалить?") },
            text = {
                Text(
                    if (targets.size == 1) "Удалить «${targets.first().name}»?"
                    else "Удалить выбранные объекты (${targets.size})?"
                )
            },
            confirmButton = {
                Button(onClick = {
                    deleteTargets = null
                    performBatch(targets, "Удаление…") { client.delete(it) }
                }) { Text("Удалить") }
            },
            dismissButton = {
                TextButton(onClick = { deleteTargets = null }) {
                    Text("Отмена")
                }
            }
        )
    }

    destinationTargets?.let { targets ->
        AlertDialog(
            onDismissRequest = { destinationTargets = null },
            title = {
                Text(
                    if (operation == FileManagerOperation.COPY) "Копировать в папку"
                    else "Переместить в папку"
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Текущая папка: /${destinationPath.trim('/').ifBlank { "" }}")
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(
                            enabled = destinationPath.isNotBlank() && !destinationLoading,
                            onClick = {
                                destinationPath = destinationPath.trimEnd('/')
                                    .substringBeforeLast('/', "")
                            }
                        ) { Text("↑ На уровень выше") }
                        Spacer(Modifier.weight(1f))
                        TextButton(
                            enabled = !destinationLoading,
                            onClick = { destinationPath = "" }
                        ) { Text("Корень") }
                    }
                    when {
                        destinationLoading -> Text("Загрузка папок…")
                        destinationLoadError != null -> Text(
                            destinationLoadError ?: "Ошибка",
                            color = MaterialTheme.colorScheme.error
                        )
                        destinationFolders.isEmpty() -> Text("В этой папке нет вложенных папок")
                    }
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        items(destinationFolders, key = { it.href }) { folder ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        destinationPath = listOf(
                                            destinationPath.trim('/'), folder.name
                                        ).filter(String::isNotBlank).joinToString("/")
                                    }
                                    .padding(vertical = 9.dp, horizontal = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Rounded.Folder, contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(10.dp))
                                Text(folder.name, maxLines = 1)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    val target = destinationPath.trim('/')
                    destinationTargets = null
                    performBatch(
                        targets,
                        if (operation == FileManagerOperation.COPY) "Копирование…" else "Перемещение…"
                    ) { entry ->
                        if (operation == FileManagerOperation.COPY) {
                            client.copy(entry, target)
                        } else {
                            client.move(entry, target)
                        }
                    }
                }) { Text("Выполнить") }
            },
            dismissButton = {
                TextButton(onClick = { destinationTargets = null }) {
                    Text("Отмена")
                }
            }
        )
    }
}

private fun formatFileManagerSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes Б"
    bytes < 1024L * 1024 -> "%.1f КБ".format(bytes / 1024.0)
    bytes < 1024L * 1024 * 1024 -> "%.1f МБ".format(bytes / (1024.0 * 1024))
    else -> "%.1f ГБ".format(bytes / (1024.0 * 1024 * 1024))
}


private fun fileExtension(name: String): String =
    name.substringAfterLast('.', "").lowercase()

private fun fileTypeIcon(entry: DavEntry): ImageVector {
    if (entry.isDirectory) return Icons.Rounded.Folder

    return when (fileExtension(entry.name)) {
        "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "avif",
        "tif", "tiff", "svg" -> Icons.Rounded.Image

        "mp4", "mkv", "avi", "mov", "webm", "m4v", "mpeg", "mpg", "3gp" ->
            Icons.Rounded.Movie

        "mp3", "flac", "wav", "ogg", "oga", "m4a", "aac", "opus", "wma" ->
            Icons.Rounded.MusicNote

        "pdf" -> Icons.Rounded.PictureAsPdf

        "doc", "docx", "odt", "rtf" -> Icons.Rounded.Description

        "xls", "xlsx", "ods", "csv" -> Icons.Rounded.TableChart

        "ppt", "pptx", "odp" -> Icons.Rounded.Slideshow

        "zip", "rar", "7z", "tar", "gz", "bz2", "xz" ->
            Icons.Rounded.Archive

        "apk", "aab" -> Icons.Rounded.Android

        "kt", "java", "kts", "js", "ts", "html", "css", "xml", "json",
        "py", "c", "cpp", "h", "sh", "gradle" -> Icons.Rounded.Code

        "txt", "md", "log", "ini", "cfg", "yaml", "yml" ->
            Icons.Rounded.Description

        else -> Icons.Rounded.InsertDriveFile
    }
}

private fun fileTypeLabel(entry: DavEntry): String {
    if (entry.isDirectory) return "Папка"

    return when (fileExtension(entry.name)) {
        "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "avif",
        "tif", "tiff", "svg" -> "Изображение"

        "mp4", "mkv", "avi", "mov", "webm", "m4v", "mpeg", "mpg", "3gp" ->
            "Видео"

        "mp3", "flac", "wav", "ogg", "oga", "m4a", "aac", "opus", "wma" ->
            "Аудио"

        "pdf" -> "PDF"
        "doc", "docx", "odt", "rtf" -> "Документ"
        "xls", "xlsx", "ods", "csv" -> "Таблица"
        "ppt", "pptx", "odp" -> "Презентация"
        "zip", "rar", "7z", "tar", "gz", "bz2", "xz" -> "Архив"
        "apk", "aab" -> "Приложение Android"
        else -> "Файл"
    }
}
