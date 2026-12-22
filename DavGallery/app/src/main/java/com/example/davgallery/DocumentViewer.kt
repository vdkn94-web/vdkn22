package com.example.davgallery

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.File
import java.util.zip.ZipFile

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DocumentViewerScreen(file: File, title: String, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    val extension = title.substringAfterLast('.', "").lowercase()
    var text by remember(file) { mutableStateOf<String?>(null) }
    var pages by remember(file) { mutableStateOf<List<Bitmap>>(emptyList()) }
    var error by remember(file) { mutableStateOf<String?>(null) }
    var loading by remember(file) { mutableStateOf(true) }

    LaunchedEffect(file) {
        loading = true
        error = null
        try {
            if (extension == "pdf") {
                pages = withContext(Dispatchers.IO) {
                    val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                    descriptor.use { pfd ->
                        PdfRenderer(pfd).use { renderer ->
                            (0 until renderer.pageCount.coerceAtMost(150)).map { index ->
                                renderer.openPage(index).use { page ->
                                    val width = 1200
                                    val height = (width.toFloat() * page.height / page.width).toInt().coerceAtLeast(1)
                                    Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { bitmap ->
                                        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                text = withContext(Dispatchers.IO) {
                    when (extension) {
                        "docx" -> readOfficeXml(file, "word/document.xml")
                        "xlsx" -> readXlsx(file)
                        "pptx" -> readPptx(file)
                        "txt", "md", "csv" -> file.readText(Charsets.UTF_8).removePrefix("\uFEFF")
                        else -> error("Формат .$extension пока не поддерживается для просмотра")
                    }
                }
            }
        } catch (e: Exception) {
            error = e.message ?: "Не удалось открыть документ"
        } finally {
            loading = false
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title, maxLines = 1) },
                navigationIcon = { IconButton(onClick = onClose) { Icon(Icons.Rounded.ArrowBack, "Назад") } }
            )
        }
    ) { padding ->
        when {
            loading -> Box(Modifier.fillMaxSize().padding(padding), contentAlignment = androidx.compose.ui.Alignment.Center) {
                CircularProgressIndicator()
            }
            error != null -> Text(error!!, Modifier.padding(padding).padding(20.dp))
            extension == "pdf" -> LazyColumn(
                Modifier.fillMaxSize().padding(padding),
                contentPadding = PaddingValues(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                itemsIndexed(pages) { index, bitmap ->
                    Text("Страница ${index + 1}", style = MaterialTheme.typography.labelSmall)
                    Image(bitmap.asImageBitmap(), null, Modifier.fillMaxWidth())
                }
                if (pages.isEmpty()) item { Text("В PDF нет страниц") }
            }
            else -> SelectionContainerCompat(
                text.orEmpty().ifBlank { "Документ пуст или содержит неподдерживаемое содержимое." },
                Modifier.fillMaxSize().padding(padding).padding(16.dp)
            )
        }
    }
}

@Composable
private fun SelectionContainerCompat(value: String, modifier: Modifier = Modifier) {
    androidx.compose.foundation.text.selection.SelectionContainer {
        Text(value, modifier.verticalScroll(androidx.compose.foundation.rememberScrollState()), fontFamily = FontFamily.Monospace)
    }
}

private fun readOfficeXml(file: File, path: String): String =
    ZipFile(file).use { zip ->
        val entry = zip.getEntry(path) ?: error("В документе отсутствует содержимое")
        zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { xml ->
            extractXmlText(xml.readText())
        }
    }

private fun readXlsx(file: File): String = ZipFile(file).use { zip ->
    val shared = zip.getEntry("xl/sharedStrings.xml")?.let { entry ->
        zip.getInputStream(entry).bufferedReader().use { extractXmlText(it.readText()) }.lines()
    }.orEmpty()
    val sheet = zip.entries().asSequence()
        .filter { it.name.matches(Regex("xl/worksheets/sheet[0-9]+\\.xml")) }
        .sortedBy { it.name }
        .firstOrNull() ?: error("В книге не найден лист")
    zip.getInputStream(sheet).bufferedReader().use { extractXmlText(it.readText()) }
        .lines().filter(String::isNotBlank).joinToString("\n")
        .let { if (shared.isNotEmpty()) it + "\n\nТекстовые значения: " + shared.joinToString(" | ") else it }
}

private fun readPptx(file: File): String = ZipFile(file).use { zip ->
    zip.entries().asSequence()
        .filter { it.name.matches(Regex("ppt/slides/slide[0-9]+\\.xml")) }
        .sortedBy { it.name }
        .mapIndexed { index, entry ->
            "Слайд ${index + 1}\n" + zip.getInputStream(entry).bufferedReader().use { extractXmlText(it.readText()) }
        }.joinToString("\n\n")
}

private fun extractXmlText(xml: String): String {
    val parser = XmlPullParserFactory.newInstance().newPullParser()
    parser.setInput(xml.reader())
    val result = StringBuilder()
    var inText = false
    while (parser.eventType != XmlPullParser.END_DOCUMENT) {
        when (parser.eventType) {
            XmlPullParser.START_TAG -> if (parser.name == "t") inText = true
            XmlPullParser.TEXT -> if (inText) {
                if (result.isNotEmpty()) result.append(' ')
                result.append(parser.text)
            }
            XmlPullParser.END_TAG -> if (parser.name == "t") inText = false
        }
        parser.next()
    }
    return result.toString()
}
