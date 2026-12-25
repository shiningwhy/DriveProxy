package ru.driveproxy.app

import android.content.Intent
import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import android.os.Bundle
import android.webkit.WebView
import android.webkit.WebViewClient
import android.view.View
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bookmarks
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.outlined.Bookmark
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Delete
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.filled.Edit
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

private data class Favorite(val title: String, val url: String)

class MainActivity : ComponentActivity() {
    private var sharedUrl by mutableStateOf("")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = android.graphics.Color.rgb(18, 19, 24)
        window.navigationBarColor = android.graphics.Color.rgb(18, 19, 24)
        window.decorView.systemUiVisibility = window.decorView.systemUiVisibility and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
        sharedUrl = extractSharedUrl(intent)
        setContent { DriveProxyScreen(sharedUrl) { sharedUrl = "" } }
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        sharedUrl = extractSharedUrl(intent)
    }
    private fun extractSharedUrl(intent: Intent?): String {
        if (intent?.action != Intent.ACTION_SEND) return ""
        val value = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
        return (Regex("""https?://\\S+""").find(value)?.value ?: "").trimEnd('.', ',', ')', ']', '>')
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DriveProxyScreen(incomingSharedUrl: String, onSharedConsumed: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { AppPrefs(context) }
    var nickname by remember { mutableStateOf(prefs.nickname) }
    var clientId by remember { mutableStateOf(prefs.clientId) }
    var url by remember { mutableStateOf("https://www.google.com") }
    var active by remember { mutableStateOf(prefs.active) }
    var connected by remember { mutableStateOf(prefs.token.isNotBlank()) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf(if (connected) "Яндекс Диск авторизован" else "Требуется авторизация") }
    var sentCount by remember { mutableIntStateOf(prefs.sentCount) }
    var code by remember { mutableStateOf("") }
    var tab by remember { mutableStateOf(0) }
    var pendingId by remember { mutableStateOf(prefs.pendingRequestId) }
    var pageText by remember { mutableStateOf("") }
    var pageContentType by remember { mutableStateOf("") }
    var pageFilename by remember { mutableStateOf("response.txt") }
    var pageTitle by remember { mutableStateOf("") }
    var pageUrl by remember { mutableStateOf("") }
    var pageArchivePath by remember { mutableStateOf("") }
    var restoreScrollY by remember { mutableIntStateOf(0) }
    var favoriteTitle by remember { mutableStateOf("") }
    var favoriteUrl by remember { mutableStateOf("") }
    var renameIndex by remember { mutableIntStateOf(-1) }
    var renameTitle by remember { mutableStateOf("") }
    var favorites by remember {
        mutableStateOf(runCatching {
            val a = JSONArray(prefs.favoritesJson)
            (0 until a.length()).mapNotNull { i ->
                a.optJSONObject(i)?.let { Favorite(it.optString("title"), it.optString("url")) }
            }
        }.getOrDefault(emptyList()))
    }

    fun persistFavorites(items: List<Favorite>) {
        favorites = items
        val array = JSONArray()
        items.forEach { array.put(JSONObject().put("title", it.title).put("url", it.url)) }
        prefs.favoritesJson = array.toString()
    }

    fun acceptResponse(response: PageResponse) {
        pageText = response.text
        pageContentType = response.contentType
        pageFilename = response.filename.ifBlank { "response.txt" }
        pageTitle = response.title.ifBlank { response.filename.ifBlank { response.url } }
        pageUrl = response.url
        pageArchivePath = response.archiveLocalPath.orEmpty()
        pendingId = ""
        prefs.pendingRequestId = ""
        status = "Ответ получен · HTTP ${response.statusCode}"
        tab = 0
    }

    suspend fun checkPending() {
        if (!connected || pendingId.isBlank()) return
        try {
            val response = YandexDisk.findResponse(context, prefs.token, nickname.trim(), pendingId)
            if (response != null) acceptResponse(response)
            
        } catch (e: Exception) {
            status = "Ошибка получения ответа: ${e.message}"
        }
    }

    val saveTextLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) runCatching {
            context.contentResolver.openOutputStream(uri)?.use { it.write(pageText.toByteArray(Charsets.UTF_8)) }
                ?: error("Не удалось открыть файл для записи")
        }.onSuccess { status = "Файл сохранён: $pageFilename" }
            .onFailure { status = "Ошибка сохранения: ${it.message}" }
    }

    LaunchedEffect(incomingSharedUrl) {
        if (incomingSharedUrl.isNotBlank()) {
            url = incomingSharedUrl
            tab = 0
            onSharedConsumed()
        }
    }

    LaunchedEffect(pendingId, connected, nickname) {
        while (pendingId.isNotBlank() && connected) {
            delay(750)
            checkPending()
        }
    }

    val appColors = darkColorScheme(
        primary = Color(0xFF8AB4F8),
        onPrimary = Color(0xFF10243F),
        primaryContainer = Color(0xFF203A5F),
        onPrimaryContainer = Color(0xFFDCE8FF),
        secondary = Color(0xFFB8C7DC),
        secondaryContainer = Color(0xFF26364B),
        onSecondaryContainer = Color(0xFFDCE8FF),
        background = Color(0xFF121318),
        surface = Color(0xFF121318),
        surfaceVariant = Color(0xFF24262D),
        onSurface = Color(0xFFE5E6EB),
        onSurfaceVariant = Color(0xFFAAADB7),
        outline = Color(0xFF454954),
        outlineVariant = Color(0xFF30333B)
    )
    val appTypography = Typography(
        bodyLarge = TextStyle(fontSize = 15.sp),
        bodyMedium = TextStyle(fontSize = 14.sp),
        bodySmall = TextStyle(fontSize = 12.sp),
        titleLarge = TextStyle(fontSize = 21.sp),
        titleMedium = TextStyle(fontSize = 17.sp),
        titleSmall = TextStyle(fontSize = 14.sp),
        labelLarge = TextStyle(fontSize = 14.sp),
        labelMedium = TextStyle(fontSize = 12.sp),
        labelSmall = TextStyle(fontSize = 11.sp)
    )
    MaterialTheme(colorScheme = appColors, typography = appTypography) {
        Scaffold(
            topBar = { TopAppBar(title = { Text("Drive Proxy") }) },
            bottomBar = {
                Row(
                    modifier = Modifier.fillMaxWidth().height(56.dp)
                        .background(MaterialTheme.colorScheme.surface)
                        .padding(horizontal = 44.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    listOf(Icons.Default.Language, Icons.Default.Bookmark, Icons.Default.Settings).forEachIndexed { index, image ->
                        val selected = tab == index
                        val indicatorShape = RoundedCornerShape(17.dp)
                        Box(
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                modifier = Modifier.size(width = 58.dp, height = 40.dp)
                                    .clip(indicatorShape)
                                    .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                                    .clickable { tab = index },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(image, contentDescription = listOf("Браузер", "Избранное", "Настройки")[index],
                                    modifier = Modifier.size(23.dp),
                                    tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        ) { padding ->
            when (tab) {
                0 -> {
                    Column(Modifier.padding(padding).fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            IconButton(
                                enabled = url.isNotBlank(),
                                onClick = {
                                    val normalized = toRequestUrl(url)
                                    if (favorites.none { it.url == normalized }) {
                                        favoriteTitle = normalized.removePrefix("https://").removePrefix("http://").take(36)
                                        favoriteUrl = normalized
                                        tab = 1
                                    } else status = "Этот адрес уже в избранном"
                                },
                                modifier = Modifier.size(38.dp)
                            ) { Icon(Icons.Outlined.Bookmark, "Добавить в избранное", tint = MaterialTheme.colorScheme.onSurfaceVariant) }
                            OutlinedTextField(
                                value = url, onValueChange = { url = it },
                                placeholder = { Text("Адрес или поиск", maxLines = 1) },
                                singleLine = true,
                                shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(
                                enabled = active && connected && !busy && url.isNotBlank(),
                                onClick = {
                                    busy = true
                                    scope.launch {
                                        sendUrl(url, nickname, prefs, onSent = { id, normalized ->
                                            pendingId = id; prefs.pendingRequestId = id; sentCount = prefs.sentCount
                                            url = normalized; status = "Поиск отправлен на ПК · ожидаю ответ…"
                                        }, onError = { status = it })
                                        busy = false
                                    }
                                },
                                modifier = Modifier.size(40.dp)
                            ) { Icon(Icons.Default.Search, "Отправить на ПК") }
                            IconButton(
                                enabled = active && connected && !busy && pageUrl.isNotBlank(),
                                onClick = {
                                    busy = true
                                    scope.launch {
                                        sendReload(pageUrl, nickname, prefs, onSent = { id ->
                                            pendingId = id; prefs.pendingRequestId = id; sentCount = prefs.sentCount
                                            status = "Обновление страницы запрошено на ПК…"
                                        }, onError = { status = it })
                                        busy = false
                                    }
                                },
                                modifier = Modifier.size(40.dp)
                            ) { Icon(Icons.Default.Refresh, "Обновить страницу") }
                        }
                        if (pendingId.isNotBlank()) {
                            Text("Ожидание ответа… проверка примерно каждые 0,75 секунды", style = MaterialTheme.typography.bodySmall)
                        }
                        if (pageText.isNotEmpty() || pageArchivePath.isNotBlank()) {
                            Text(pageTitle, style = MaterialTheme.typography.titleSmall, maxLines = 1)
                            Text(pageUrl, style = MaterialTheme.typography.bodySmall, maxLines = 1)
                            if (pageContentType.contains("mimearchive", ignoreCase = true) && pageArchivePath.isNotBlank()) {
                                key(pageArchivePath) {
                                    Box(
                                        modifier = Modifier.weight(1f).fillMaxWidth().clipToBounds()
                                    ) {
                                        AndroidView(
                                            factory = { viewContext ->
                                                WebView(viewContext).apply {
                                                    // MHTML is a self-contained snapshot downloaded from Yandex Disk.
                                                    // JavaScript stays disabled and all network access remains blocked.
                                                    settings.javaScriptEnabled = false
                                                    settings.domStorageEnabled = false
                                                    settings.blockNetworkLoads = true
                                                    settings.allowFileAccess = true
                                                    settings.allowFileAccessFromFileURLs = false
                                                    settings.allowUniversalAccessFromFileURLs = false
                                                    settings.allowContentAccess = false
                                                    isVerticalScrollBarEnabled = true
                                                    webViewClient = object : WebViewClient() {
                                                        override fun onPageFinished(view: WebView, finishedUrl: String?) {
                                                            if (restoreScrollY > 0) view.post { view.scrollTo(0, restoreScrollY) }
                                                        }
                                                        override fun shouldOverrideUrlLoading(view: WebView, request: android.webkit.WebResourceRequest): Boolean {
                                                            val target = request.url.toString()
                                                            val scheme = request.url.scheme?.lowercase()
                                                            if (scheme == "http" || scheme == "https") {
                                                                if (!busy && pendingId.isBlank()) {
                                                                    busy = true
                                                                    scope.launch {
                                                                        sendUrl(target, nickname, prefs, onSent = { id, normalized ->
                                                                            pendingId = id
                                                                            prefs.pendingRequestId = id
                                                                            sentCount = prefs.sentCount
                                                                            url = normalized
                                                                            status = "Переход отправлен на ПК · ожидаю страницу…"
                                                                        }, onError = { status = it })
                                                                        busy = false
                                                                    }
                                                                } else {
                                                                    status = "Подожди завершения предыдущего запроса"
                                                                }
                                                            }
                                                            // External navigation is never performed by the phone's WebView.
                                                            return true
                                                        }
                                                    }
                                                    var downX = 0f
                                                    var downY = 0f
                                                    setOnTouchListener { view, event ->
                                                        when (event.actionMasked) {
                                                            MotionEvent.ACTION_DOWN -> {
                                                                downX = event.x
                                                                downY = event.y
                                                            }
                                                            MotionEvent.ACTION_UP -> {
                                                                val dx = event.x - downX
                                                                val dy = event.y - downY
                                                                if (dx * dx + dy * dy < 400f && !busy && pendingId.isBlank()) {
                                                                    // Convert Android view pixels to CSS pixels. The PC maps this CSS
                                                                    // viewport to Chromium's 412px mobile viewport using the measured width.
                                                                    val pageScale = (view as WebView).getScale().coerceAtLeast(0.01f)
                                                                    val viewportWidthCss = view.width.toFloat() / pageScale
                                                                    val tapX = event.x / pageScale
                                                                    val tapY = event.y / pageScale
                                                                    val remoteScrollX = view.scrollX.toFloat() / pageScale
                                                                    val remoteScrollY = view.scrollY.toFloat() / pageScale
                                                                    view.postDelayed({
                                                                        val hit = (view as WebView).hitTestResult
                                                                        val externalAnchor = hit.type == WebView.HitTestResult.SRC_ANCHOR_TYPE &&
                                                                            hit.extra?.startsWith("http", ignoreCase = true) == true
                                                                        if (!externalAnchor && !busy && pendingId.isBlank()) {
                                                                            busy = true
                                                                            restoreScrollY = view.scrollY
                                                                            scope.launch {
                                                                                sendTap(pageUrl, tapX, tapY, remoteScrollX, remoteScrollY, viewportWidthCss, nickname, prefs,
                                                                                    onSent = { id ->
                                                                                        pendingId = id
                                                                                        prefs.pendingRequestId = id
                                                                                        sentCount = prefs.sentCount
                                                                                        status = "Нажатие отправлено на ПК · ожидаю обновлённую страницу…"
                                                                                    },
                                                                                    onError = { status = it }
                                                                                )
                                                                                busy = false
                                                                            }
                                                                        }
                                                                    }, 100)
                                                                }
                                                            }
                                                        }
                                                        false
                                                    }
                                                    setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                                                }
                                            },
                                            update = { view ->
                                                val localUrl = Uri.fromFile(java.io.File(pageArchivePath)).toString()
                                                if (view.tag != localUrl) {
                                                    view.tag = localUrl
                                                    view.loadUrl(localUrl)
                                                }
                                            },
                                            modifier = Modifier.fillMaxSize()
                                        )
                                    }
                                }
                                Text("Локальный архив · ресурсы сохранены Chromium", style = MaterialTheme.typography.bodySmall)
                            } else if (pageContentType.contains("html", ignoreCase = true)) {
                                key(pageText.hashCode()) {
                                    // Keep the native WebView strictly inside the content area.
                                    // The URL field and action buttons remain outside this clipped viewport.
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxWidth()
                                            .clipToBounds()
                                    ) {
                                        AndroidView(
                                            factory = { viewContext ->
                                                WebView(viewContext).apply {
                                                    settings.javaScriptEnabled = false
                                                    settings.domStorageEnabled = false
                                                    // The phone must never fetch page resources directly; all page data comes from Yandex Disk.
                                                    settings.blockNetworkLoads = true
                                                    settings.allowFileAccess = false
                                                    settings.allowContentAccess = false
                                                    isVerticalScrollBarEnabled = true
                                                    settings.javaScriptCanOpenWindowsAutomatically = false
                                                    settings.safeBrowsingEnabled = true
                                                    webViewClient = object : WebViewClient() {
                                                        override fun shouldOverrideUrlLoading(view: WebView, request: android.webkit.WebResourceRequest): Boolean = true
                                                    }
                                                    // Avoid WebView's separate rendering surface escaping the Compose viewport.
                                                    setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                                                }
                                            },
                                            update = { view ->
                                                if (view.tag != pageText) {
                                                    view.tag = pageText
                                                    view.loadDataWithBaseURL(null, pageText, "text/html", "UTF-8", null)
                                                }
                                            },
                                            modifier = Modifier.fillMaxSize()
                                        )
                                    }
                                }
                            } else {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(onClick = {
                                        val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        clipboard.setPrimaryClip(ClipData.newPlainText(pageFilename, pageText))
                                        status = "Скопировано: ${pageText.length} символов"
                                    }, modifier = Modifier.weight(1f)) { Text("Скопировать") }
                                    OutlinedButton(onClick = { saveTextLauncher.launch(pageFilename) }, modifier = Modifier.weight(1f)) { Text("Скачать") }
                                }
                                Card(Modifier.fillMaxWidth().weight(1f)) {
                                    SelectionContainer {
                                        Text(pageText, Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp), style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                                Text("${pageText.length} символов · $pageContentType", style = MaterialTheme.typography.bodySmall)
                            }
                        } else {
                            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                Text("Отправь адрес или поисковый запрос — ответ появится здесь.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                1 -> Column(
                    Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("Избранное", style = MaterialTheme.typography.titleLarge)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = favoriteTitle, onValueChange = { favoriteTitle = it },
                            placeholder = { Text("Название") }, singleLine = true,
                            modifier = Modifier.weight(0.85f),
                            shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp)
                        )
                        OutlinedTextField(
                            value = favoriteUrl, onValueChange = { favoriteUrl = it },
                            placeholder = { Text("URL") }, singleLine = true,
                            modifier = Modifier.weight(1.15f),
                            shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp)
                        )
                    }
                    FilledTonalButton(
                        enabled = favoriteUrl.isNotBlank(),
                        onClick = {
                            runCatching { toRequestUrl(favoriteUrl) }.onSuccess { normalized ->
                                val title = favoriteTitle.trim().ifBlank { normalized }
                                persistFavorites(favorites.filterNot { it.url == normalized } + Favorite(title, normalized))
                                favoriteTitle = ""; favoriteUrl = ""
                                status = "Добавлено в избранное"
                            }.onFailure { status = it.message ?: "Некорректный URL" }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Добавить адрес") }
                    if (favorites.isEmpty()) {
                        Text("Здесь будут храниться страницы и ссылки для обновления подписок.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    favorites.forEachIndexed { index, favorite ->
                        var dragOffset by remember(index, favorites) { mutableFloatStateOf(0f) }
                        Column(
                            modifier = Modifier.fillMaxWidth().graphicsLayer {
                                translationY = dragOffset
                                shadowElevation = if (dragOffset != 0f) 10.dp.toPx() else 0f
                            }
                        ) {
                            Row(
                                modifier = Modifier.padding(start = 4.dp, end = 6.dp, top = 2.dp, bottom = 2.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    Icons.Default.DragHandle, contentDescription = "Перетащить",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 5.dp).pointerInput(index, favorites) {
                                        detectDragGesturesAfterLongPress(
                                            onDragEnd = { dragOffset = 0f },
                                            onDragCancel = { dragOffset = 0f },
                                            onDrag = { change, amount ->
                                                change.consume()
                                                dragOffset += amount.y
                                                val threshold = 52.dp.toPx()
                                                if (dragOffset > threshold && index < favorites.lastIndex) {
                                                    val next = favorites.toMutableList()
                                                    val item = next.removeAt(index); next.add(index + 1, item)
                                                    persistFavorites(next); dragOffset = 0f
                                                } else if (dragOffset < -threshold && index > 0) {
                                                    val next = favorites.toMutableList()
                                                    val item = next.removeAt(index); next.add(index - 1, item)
                                                    persistFavorites(next); dragOffset = 0f
                                                }
                                            }
                                        )
                                    }
                                )
                                Column(Modifier.weight(1f).padding(vertical = 7.dp)) {
                                    Text(favorite.title, style = MaterialTheme.typography.titleSmall, maxLines = 1)
                                    Text(favorite.url, style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                                }
                                IconButton(onClick = { renameIndex = index; renameTitle = favorite.title }, modifier = Modifier.size(38.dp)) {
                                    Icon(Icons.Default.Edit, "Переименовать", modifier = Modifier.size(19.dp))
                                }
                                IconButton(
                                    enabled = active && connected && !busy,
                                    onClick = {
                                        busy = true
                                        scope.launch {
                                            sendUrl(favorite.url, nickname, prefs, onSent = { id, normalized ->
                                                pendingId = id; prefs.pendingRequestId = id; url = normalized; sentCount = prefs.sentCount
                                                status = "Быстрый запрос отправлен · ожидаю ответ…"; tab = 0
                                            }, onError = { status = it })
                                            busy = false
                                        }
                                    },
                                    modifier = Modifier.size(38.dp)
                                ) { Icon(Icons.Default.Send, "Открыть на ПК", modifier = Modifier.size(19.dp)) }
                                IconButton(
                                    onClick = { persistFavorites(favorites.filterNot { it.url == favorite.url }) },
                                    modifier = Modifier.size(38.dp)
                                ) { Icon(Icons.Default.Delete, "Удалить", modifier = Modifier.size(19.dp), tint = MaterialTheme.colorScheme.error) }
                            }
                            if (index < favorites.lastIndex) {
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, thickness = 0.7.dp)
                            }
                        }
                    }
                }
                else -> Column(
                    Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text("Подключение", style = MaterialTheme.typography.titleLarge)
                    OutlinedTextField(nickname, { nickname = it; prefs.nickname = it }, label = { Text("Ник / папка на Диске") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                    OutlinedTextField(clientId, { clientId = it.trim(); prefs.clientId = it.trim() }, label = { Text("Client ID Яндекс OAuth") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            if (clientId.isBlank()) { status = "Сначала укажи Client ID"; return@Button }
                            val verifier = Pkce.newVerifier()
                            prefs.pkceVerifier = verifier
                            val auth = Uri.parse("https://oauth.yandex.ru/authorize").buildUpon()
                                .appendQueryParameter("response_type", "code").appendQueryParameter("client_id", clientId)
                                .appendQueryParameter("redirect_uri", YandexOAuth.REDIRECT_URI)
                                .appendQueryParameter("scope", "cloud_api:disk.app_folder")
                                .appendQueryParameter("code_challenge", Pkce.challenge(verifier))
                                .appendQueryParameter("code_challenge_method", "S256").appendQueryParameter("force_confirm", "yes").build()
                            context.startActivity(Intent(Intent.ACTION_VIEW, auth))
                            status = "Разреши доступ Яндексу и вставь код ниже"
                        }, modifier = Modifier.weight(1f)) { Text(if (connected) "Переподключить" else "Подключить") }
                        OutlinedButton(onClick = {
                            prefs.token = ""; prefs.active = false; active = false; connected = false
                            status = "Токен удалён"
                        }) { Text("Выйти") }
                    }
                    OutlinedTextField(code, { code = it.trim() }, label = { Text("Код подтверждения Яндекса") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                    Button(
                        enabled = code.isNotBlank() && !busy,
                        onClick = {
                            busy = true
                            scope.launch {
                                runCatching { YandexOAuth.exchange(clientId, code, prefs.pkceVerifier) }
                                    .onSuccess { prefs.token = it; connected = true; code = ""; status = "Авторизация успешна" }
                                    .onFailure { status = "Ошибка авторизации: ${it.message}" }
                                busy = false
                            }
                        }, modifier = Modifier.fillMaxWidth()
                    ) { Text("Подтвердить код") }
                    HorizontalDivider()
                    Text("Работа приложения", style = MaterialTheme.typography.titleLarge)
                    FilledTonalButton(
                        enabled = connected,
                        onClick = { active = !active; prefs.active = active; status = if (active) "Режим включён" else "Режим выключен" },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(if (active) "Выключить отправку" else "Включить отправку") }
                    Text(if (connected) "Яндекс Диск подключён" else "Нет авторизации")
                    Text("Отправлено запросов: $sentCount")
                    if (pendingId.isNotBlank()) Text("Ожидающий код: $pendingId")
                    Text(status, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        if (renameIndex in favorites.indices) {
            AlertDialog(
                onDismissRequest = { renameIndex = -1 },
                title = { Text("Переименовать адрес") },
                text = { OutlinedTextField(value = renameTitle, onValueChange = { renameTitle = it }, singleLine = true, label = { Text("Название") }) },
                confirmButton = {
                    TextButton(onClick = {
                        val updated = favorites.toMutableList()
                        updated[renameIndex] = updated[renameIndex].copy(title = renameTitle.trim().ifBlank { updated[renameIndex].url })
                        persistFavorites(updated); renameIndex = -1
                    }) { Text("Сохранить") }
                },
                dismissButton = { TextButton(onClick = { renameIndex = -1 }) { Text("Отмена") } }
            )
        }
    }
}

private suspend fun sendReload(
    pageUrl: String, nickname: String, prefs: AppPrefs,
    onSent: (String) -> Unit, onError: (String) -> Unit
) {
    try {
        require(prefs.token.isNotBlank()) { "Сначала подключи Яндекс Диск в настройках" }
        val cleanNick = nickname.trim()
        require(cleanNick.matches(Regex("[A-Za-z0-9_-][A-Za-z0-9._-]{0,39}")) && cleanNick != "." && cleanNick != "..") { "Некорректное имя папки на Диске" }
        val id = RequestIds.next()
        val payload = JSONObject().put("id", id).put("action", "reload").put("url", pageUrl)
            .put("created_at", System.currentTimeMillis() / 1000).put("source", "android").toString(2)
        YandexDisk.uploadRequest(prefs.token, cleanNick, id, payload)
        prefs.sentCount = prefs.sentCount + 1
        onSent(id)
    } catch (e: Exception) { onError("Не удалось обновить страницу: ${e.message}") }
}

private suspend fun sendTap(
    pageUrl: String,
    x: Float,
    y: Float,
    scrollX: Float,
    scrollY: Float,
    viewportWidth: Float,
    nickname: String,
    prefs: AppPrefs,
    onSent: (String) -> Unit,
    onError: (String) -> Unit
) {
    try {
        require(prefs.token.isNotBlank()) { "Сначала подключи Яндекс Диск в настройках" }
        val cleanNick = nickname.trim()
        require(cleanNick.matches(Regex("[A-Za-z0-9_-][A-Za-z0-9._-]{0,39}")) && cleanNick != "." && cleanNick != "..") {
            "Некорректное имя папки на Диске"
        }
        val id = RequestIds.next()
        val payload = JSONObject()
            .put("id", id)
            .put("action", "tap")
            .put("url", pageUrl)
            .put("x", x.toDouble())
            .put("y", y.toDouble())
            .put("scroll_x", scrollX.toDouble())
            .put("scroll_y", scrollY.toDouble())
            .put("viewport_width", viewportWidth.toDouble())
            .put("coordinate_space", "css")
            .put("created_at", System.currentTimeMillis() / 1000)
            .put("source", "android")
            .toString(2)
        YandexDisk.uploadRequest(prefs.token, cleanNick, id, payload)
        prefs.sentCount = prefs.sentCount + 1
        onSent(id)
    } catch (e: Exception) {
        onError("Не удалось отправить нажатие: ${e.message}")
    }
}

private suspend fun sendUrl(
    raw: String,
    nickname: String,
    prefs: AppPrefs,
    onSent: (String, String) -> Unit,
    onError: (String) -> Unit
) {
    try {
        require(prefs.token.isNotBlank()) { "Сначала подключи Яндекс Диск в настройках" }
        val cleanNick = nickname.trim()
        require(cleanNick.matches(Regex("[A-Za-z0-9_-][A-Za-z0-9._-]{0,39}")) && cleanNick != "." && cleanNick != "..") {
            "Ник: 1–40 символов — латиница, цифры, точка, дефис и подчёркивание"
        }
        val normalized = toRequestUrl(raw)
        val id = RequestIds.next()
        YandexDisk.uploadRequest(prefs.token, cleanNick, id, RequestPayload(id, normalized).toJson())
        prefs.sentCount = prefs.sentCount + 1
        onSent(id, normalized)
    } catch (e: Exception) { onError("Не удалось отправить: ${e.message}") }
}

private fun toRequestUrl(raw: String): String {
    val input = raw.trim()
    val value = if (input.contains(" ") || (!input.contains(".") && !input.startsWith("http"))) {
        "https://www.google.com/search?q=" + URLEncoder.encode(input, "UTF-8")
    } else if (input.startsWith("http://") || input.startsWith("https://")) input else "https://$input"
    val uri = Uri.parse(value)
    require((uri.scheme == "https" || uri.scheme == "http") && !uri.host.isNullOrBlank()) {
        "Некорректный адрес. Поддерживаются только HTTP и HTTPS"
    }
    return value
}
