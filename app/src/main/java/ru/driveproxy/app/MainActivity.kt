package ru.driveproxy.app

import android.content.Intent
import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import android.os.Bundle
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private var sharedUrl by mutableStateOf("")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
        val match = Regex("""https?://\S+""").find(value)?.value ?: ""
        return match.trimEnd('.', ',', ')', ']', '>')
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DriveProxyScreen(incomingSharedUrl: String, onSharedConsumed: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { AppPrefs(context) }
    var nickname by remember { mutableStateOf(prefs.nickname) }
    var clientId by remember { mutableStateOf(prefs.clientId) }
    var url by remember { mutableStateOf(incomingSharedUrl) }
    var active by remember { mutableStateOf(prefs.active) }
    var connected by remember { mutableStateOf(prefs.token.isNotBlank()) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf(if (connected) "Яндекс Диск авторизован" else "Требуется авторизация") }
    var sentCount by remember { mutableIntStateOf(prefs.sentCount) }
    var code by remember { mutableStateOf("") }
    var pageText by remember { mutableStateOf("") }
    var pageContentType by remember { mutableStateOf("") }
    var pageFilename by remember { mutableStateOf("response.txt") }
    var pageTitle by remember { mutableStateOf("") }
    var pageUrl by remember { mutableStateOf("") }
    val saveTextLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.openOutputStream(uri)?.use { output ->
                    output.write(pageText.toByteArray(Charsets.UTF_8))
                } ?: error("Не удалось открыть файл для записи")
            }.onSuccess {
                status = "Файл сохранён: $pageFilename"
            }.onFailure {
                status = "Ошибка сохранения файла: ${it.message}"
            }
        }
    }

    LaunchedEffect(incomingSharedUrl) {
        if (incomingSharedUrl.isNotBlank()) {
            url = incomingSharedUrl
            onSharedConsumed()
        }
    }

    MaterialTheme(colorScheme = darkColorScheme()) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("Drive Proxy") },
                    actions = {
                        Icon(Icons.Default.Cloud, contentDescription = null, modifier = Modifier.padding(end = 16.dp))
                    }
                )
            }
        ) { padding ->
            Column(
                modifier = Modifier
                    .padding(padding)
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                OutlinedTextField(
                    value = nickname,
                    onValueChange = { nickname = it; prefs.nickname = it },
                    label = { Text("Ник / папка на Диске") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = clientId,
                    onValueChange = { clientId = it.trim(); prefs.clientId = it.trim() },
                    label = { Text("Client ID приложения Яндекс OAuth") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Button(
                        onClick = {
                            if (clientId.isBlank()) {
                                status = "Сначала укажи Client ID"
                                return@Button
                            }
                            val verifier = Pkce.newVerifier()
                            prefs.pkceVerifier = verifier
                            val auth = Uri.parse("https://oauth.yandex.ru/authorize").buildUpon()
                                .appendQueryParameter("response_type", "code")
                                .appendQueryParameter("client_id", clientId)
                                .appendQueryParameter("redirect_uri", YandexOAuth.REDIRECT_URI)
                                .appendQueryParameter("scope", "cloud_api:disk.app_folder")
                                .appendQueryParameter("code_challenge", Pkce.challenge(verifier))
                                .appendQueryParameter("code_challenge_method", "S256")
                                .appendQueryParameter("force_confirm", "yes")
                                .build()
                            context.startActivity(Intent(Intent.ACTION_VIEW, auth))
                            status = "Разреши доступ Яндексу, затем вставь код подтверждения ниже"
                        },
                        modifier = Modifier.weight(1f)
                    ) { Text(if (connected) "Переподключить" else "Подключить Яндекс") }

                    OutlinedButton(onClick = {
                        prefs.token = ""
                        prefs.active = false
                        active = false
                        connected = false
                        status = "Токен удалён"
                    }) { Text("Выйти") }
                }

                OutlinedTextField(
                    value = code,
                    onValueChange = { code = it.trim() },
                    label = { Text("Код подтверждения из Яндекса") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
                Button(
                    enabled = code.isNotBlank() && !busy,
                    onClick = {
                        busy = true
                        scope.launch {
                            runCatching { YandexOAuth.exchange(clientId, code, prefs.pkceVerifier) }
                                .onSuccess {
                                    prefs.token = it
                                    connected = true
                                    code = ""
                                    status = "Авторизация успешна"
                                }
                                .onFailure { status = "Ошибка авторизации: ${it.message}" }
                            busy = false
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text(if (busy) "Обработка…" else "Подтвердить код") }

                HorizontalDivider()
                Button(
                    enabled = connected && !busy,
                    onClick = {
                        busy = true
                        scope.launch {
                            runCatching { YandexDisk.findNextResponse(prefs.token, nickname.trim(), prefs.lastResponseAt) }
                                .onSuccess { response ->
                                    if (response == null) {
                                        status = "Новых ответов пока нет"
                                    } else {
                                        pageText = response.text
                                        pageContentType = response.contentType
                                        pageFilename = response.filename.ifBlank { "response.txt" }
                                        pageTitle = response.filename
                                        pageUrl = response.url
                                        prefs.lastResponseAt = response.createdAt
                                        status = "Получен ответ от ПК: ${response.id} · HTTP ${response.statusCode}"
                                    }
                                }
                                .onFailure { status = "Не удалось получить ответ: ${it.message}" }
                            busy = false
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text(if (busy) "Получение…" else "Получить ответ от ПК") }

                if (pageText.isNotBlank()) {
                    Text(pageTitle, style = MaterialTheme.typography.titleMedium)
                    Text(pageUrl, style = MaterialTheme.typography.bodySmall)
                    if (pageContentType.contains("html", ignoreCase = true)) {
                        AndroidView(
                            factory = { viewContext ->
                                WebView(viewContext).apply {
                                    settings.javaScriptEnabled = false
                                    settings.domStorageEnabled = false
                                    settings.allowFileAccess = false
                                    settings.allowContentAccess = false
                                    webViewClient = WebViewClient()
                                }
                            },
                            update = {
                                if (it.tag != pageText) {
                                    it.tag = pageText
                                    it.loadDataWithBaseURL(pageUrl, pageText, "text/html", "UTF-8", null)
                                }
                            },
                            modifier = Modifier.fillMaxWidth().height(420.dp)
                        )
                    } else {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    clipboard.setPrimaryClip(ClipData.newPlainText(pageFilename, pageText))
                                    status = "Скопировано всё содержимое: ${pageText.length} символов"
                                },
                                modifier = Modifier.weight(1f)
                            ) { Text("Скопировать всё") }
                            OutlinedButton(
                                onClick = { saveTextLauncher.launch(pageFilename) },
                                modifier = Modifier.weight(1f)
                            ) { Text("Скачать TXT") }
                        }
                        Card(Modifier.fillMaxWidth()) {
                            SelectionContainer {
                                Text(
                                    text = pageText,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 180.dp, max = 520.dp)
                                        .verticalScroll(rememberScrollState())
                                        .padding(12.dp),
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                        Text(
                            "${pageText.length} символов · $pageContentType",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    FilledTonalButton(
                        onClick = {
                            active = !active
                            prefs.active = active
                            status = if (active) "Режим включён — можно отправлять URL" else "Режим выключен"
                        },
                        enabled = connected,
                        modifier = Modifier.weight(1f).height(54.dp)
                    ) {
                        Icon(Icons.Default.PowerSettingsNew, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(if (active) "Выключить" else "Включить")
                    }
                    Column {
                        Text(if (active) "Включено" else "Выключено", style = MaterialTheme.typography.titleMedium)
                        Text(if (connected) "Диск подключён" else "Нет авторизации", style = MaterialTheme.typography.bodySmall)
                    }
                }

                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("URL для отправки") },
                    placeholder = { Text("https://example.com") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 1
                )
                Button(
                    enabled = active && connected && !busy && url.isNotBlank(),
                    onClick = {
                        busy = true
                        scope.launch {
                            runCatching {
                                val cleanNick = nickname.trim()
                                require(cleanNick.matches(Regex("[A-Za-z0-9_-][A-Za-z0-9._-]{0,39}")) && cleanNick != "." && cleanNick != "..") {
                                    "Ник: 1–40 символов — латиница, цифры, точка, дефис и подчёркивание"
                                }
                                val normalized = normalizeUrl(url)
                                val id = RequestIds.next(context)
                                YandexDisk.uploadRequest(prefs.token, cleanNick, id, RequestPayload(id, normalized).toJson())
                                prefs.sentCount = prefs.sentCount + 1
                                sentCount = prefs.sentCount
                                url = ""
                            }.onSuccess {
                                status = "Запрос доставлен на Яндекс Диск"
                            }.onFailure {
                                status = "Не удалось отправить: ${it.message}"
                            }
                            busy = false
                        }
                    },
                    modifier = Modifier.fillMaxWidth().height(50.dp)
                ) { Text(if (busy) "Отправка…" else "Отправить запрос") }

                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        Text("Состояние", style = MaterialTheme.typography.titleMedium)
                        Text(status, style = MaterialTheme.typography.bodyMedium)
                        HorizontalDivider()
                        Text("Отправлено запросов: $sentCount")
                        Text(
                            "Путь: app:/DriveProxy/${nickname.ifBlank { "ник" }}/requests/",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Text(
                    "ПК возвращает текстовые ответы (TXT, JSON, XML и другие), а HTML открывается в просмотрщике. Для текстовых файлов доступны копирование и сохранение.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

private fun normalizeUrl(raw: String): String {
    val value = raw.trim().let {
        if (it.startsWith("http://") || it.startsWith("https://")) it else "https://$it"
    }
    val uri = Uri.parse(value)
    require((uri.scheme == "https" || uri.scheme == "http") && !uri.host.isNullOrBlank()) {
        "Некорректный адрес. Поддерживаются только HTTP и HTTPS"
    }
    return value
}
