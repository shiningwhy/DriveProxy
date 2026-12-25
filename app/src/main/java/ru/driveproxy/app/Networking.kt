package ru.driveproxy.app

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import org.json.JSONObject
import java.net.URLEncoder
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit

private val http = OkHttpClient.Builder()
    .connectTimeout(20, TimeUnit.SECONDS)
    .readTimeout(45, TimeUnit.SECONDS)
    .writeTimeout(45, TimeUnit.SECONDS)
    .build()

class AppPrefs(context: Context) {
    private val masterKey = MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
    private val p = EncryptedSharedPreferences.create(
        context, "drive_proxy_secure", masterKey,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    var token: String
        get() = p.getString("token", "") ?: ""
        set(v) { p.edit().putString("token", v).apply() }
    var nickname: String
        get() = p.getString("nickname", "driveproxy") ?: "driveproxy"
        set(v) { p.edit().putString("nickname", v).apply() }
    var clientId: String
        get() = p.getString("client_id", "") ?: ""
        set(v) { p.edit().putString("client_id", v).apply() }
    var pkceVerifier: String
        get() = p.getString("pkce_verifier", "") ?: ""
        set(v) { p.edit().putString("pkce_verifier", v).apply() }
    var active: Boolean
        get() = p.getBoolean("active", false)
        set(v) { p.edit().putBoolean("active", v).apply() }
    var sentCount: Int
        get() = p.getInt("sent_count", 0)
        set(v) { p.edit().putInt("sent_count", v).apply() }
    var pendingRequestId: String
        get() = p.getString("pending_request_id", "") ?: ""
        set(v) { p.edit().putString("pending_request_id", v).apply() }
    var favoritesJson: String
        get() = p.getString("favorites_json", "[]") ?: "[]"
        set(v) { p.edit().putString("favorites_json", v).apply() }
}

data class PageResponse(val id: String, val url: String, val text: String, val contentType: String, val filename: String, val createdAt: Long, val statusCode: Int, val title: String = "", val archiveLocalPath: String? = null)

object Pkce {
    fun newVerifier(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun challenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }
}

object YandexOAuth {
    const val REDIRECT_URI = "https://oauth.yandex.ru/verification_code"

    suspend fun exchange(clientId: String, code: String, verifier: String): String = withContext(Dispatchers.IO) {
        require(verifier.isNotBlank()) { "Не найден PKCE verifier. Начни авторизацию заново." }
        val body = FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("code", code)
            .add("client_id", clientId)
            .add("redirect_uri", REDIRECT_URI)
            .add("code_verifier", verifier)
            .build()
        val request = Request.Builder().url("https://oauth.yandex.ru/token").post(body).build()
        http.newCall(request).execute().use { response ->
            val responseText = response.body?.string().orEmpty()
            if (!response.isSuccessful) error(parseError(responseText, "OAuth HTTP ${response.code}"))
            val json = JSONObject(responseText)
            json.optString("access_token").takeIf { it.isNotBlank() }
                ?: error(json.optString("error_description", "Яндекс не вернул токен"))
        }
    }
}

object YandexDisk {
    private const val API = "https://cloud-api.yandex.net/v1/disk"
    private val emptyBody = ByteArray(0).toRequestBody("application/octet-stream".toMediaType())
    private val readyFolders = mutableSetOf<String>()

    suspend fun uploadRequest(token: String, nickname: String, id: String, json: String) = withContext(Dispatchers.IO) {
        require(token.isNotBlank()) { "Нет OAuth-токена" }
        val base = "app:/DriveProxy/$nickname"
        ensureFolder(token, "app:/DriveProxy")
        ensureFolder(token, base)
        ensureFolder(token, "$base/requests")
        ensureFolder(token, "$base/responses")
        ensureFolder(token, "$base/status")
        val path = "$base/requests/$id.json"
        val uploadUrl = "$API/resources/upload?path=${enc(path)}&overwrite=false"
        val href = http.newCall(Request.Builder().url(uploadUrl).header("Authorization", "OAuth $token").get().build()).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) error(parseError(body, "Не удалось получить ссылку загрузки (${response.code})"))
            JSONObject(body).getString("href")
        }
        http.newCall(Request.Builder().url(href).put(json.toRequestBody("application/json; charset=utf-8".toMediaType())).build()).execute().use {
            if (!it.isSuccessful) error("Ошибка загрузки файла: HTTP ${it.code}")
        }
    }

    suspend fun findResponse(context: Context, token: String, nickname: String, requestId: String): PageResponse? = withContext(Dispatchers.IO) {
        if (requestId.isBlank()) return@withContext null
        val path = "app:/DriveProxy/$nickname/responses/$requestId.json"
        val href = http.newCall(
            Request.Builder().url("$API/resources/download?path=${enc(path)}")
                .header("Authorization", "OAuth $token").get().build()
        ).execute().use { response ->
            if (response.code == 404) return@withContext null
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) error(parseError(body, "Не удалось проверить ответ (${response.code})"))
            JSONObject(body).getString("href")
        }
        val jsonText = http.newCall(Request.Builder().url(href).get().build()).execute().use { response ->
            if (!response.isSuccessful) error("Ошибка скачивания ответа: HTTP ${response.code}")
            response.body?.string().orEmpty()
        }
        val json = JSONObject(jsonText)
        if (json.optString("id") != requestId) return@withContext null
        val contentType = json.optString("content_type", "text/html")
        var archiveLocalPath: String? = null
        if (contentType.contains("mimearchive", ignoreCase = true)) {
            val started = System.nanoTime()
            val archiveFile = File(context.cacheDir, "driveproxy-${requestId}.mhtml")
            val manifestChunks = json.optJSONArray("archive_chunks")
            val parts: List<ByteArray> = if (manifestChunks != null) {
                val expectedTotal = json.optLong("archive_size", -1L)
                require(expectedTotal in 1..(20L * 1024 * 1024)) { "Некорректный размер архива" }
                require(manifestChunks.length() in 1..64) { "Некорректное количество частей архива" }
                val allowedPrefix = "app:/DriveProxy/$nickname/responses/$requestId/"
                val semaphore = Semaphore(3)
                coroutineScope {
                    (0 until manifestChunks.length()).map { position ->
                        async(Dispatchers.IO) {
                            semaphore.withPermit {
                                val item = manifestChunks.getJSONObject(position)
                                val index = item.getInt("index")
                                val partPath = item.getString("path")
                                val expectedSize = item.getInt("size")
                                val expectedHash = item.getString("sha256")
                                require(index == position) { "Нарушен порядок частей архива" }
                                require(partPath.startsWith(allowedPrefix) && partPath.endsWith(".bin")) { "Некорректный путь части архива" }
                                require(expectedSize in 1..(512 * 1024)) { "Некорректный размер части архива" }
                                val partHref = http.newCall(
                                    Request.Builder().url("$API/resources/download?path=${enc(partPath)}")
                                        .header("Authorization", "OAuth $token").get().build()
                                ).execute().use { response ->
                                    val body = response.body?.string().orEmpty()
                                    if (!response.isSuccessful) error(parseError(body, "Не удалось получить ссылку на часть ${index + 1}"))
                                    JSONObject(body).getString("href")
                                }
                                val bytes = http.newCall(Request.Builder().url(partHref).get().build()).execute().use { response ->
                                    if (!response.isSuccessful) error("Ошибка скачивания части ${index + 1}: HTTP ${response.code}")
                                    response.body?.bytes() ?: ByteArray(0)
                                }
                                require(bytes.size == expectedSize) { "Размер части ${index + 1} не совпадает с манифестом" }
                                val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
                                    .joinToString("") { "%02x".format(it) }
                                require(hash.equals(expectedHash, ignoreCase = true)) { "Контрольная сумма части ${index + 1} не совпадает" }
                                bytes
                            }
                        }
                    }.awaitAll()
                }.also { downloaded ->
                    require(downloaded.sumOf { it.size.toLong() } == expectedTotal) { "Размер собранного архива не совпадает с манифестом" }
                }
            } else {
                // Older PC clients publish a single archive_path.
                val archivePath = json.optString("archive_path")
                require(archivePath.startsWith("app:/DriveProxy/")) { "Некорректный путь архива на Диске" }
                val archiveHref = http.newCall(
                    Request.Builder().url("$API/resources/download?path=${enc(archivePath)}")
                        .header("Authorization", "OAuth $token").get().build()
                ).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (!response.isSuccessful) error(parseError(body, "Не удалось получить ссылку на архив (${response.code})"))
                    JSONObject(body).getString("href")
                }
                listOf(http.newCall(Request.Builder().url(archiveHref).get().build()).execute().use { response ->
                    if (!response.isSuccessful) error("Ошибка скачивания архива: HTTP ${response.code}")
                    val bytes = response.body?.bytes() ?: ByteArray(0)
                    require(bytes.isNotEmpty() && bytes.size <= 20 * 1024 * 1024) { "Архив пуст или превышает 20 МБ" }
                    bytes
                })
            }
            archiveFile.outputStream().use { output -> parts.forEach { output.write(it) } }
            val elapsed = (System.nanoTime() - started) / 1_000_000
            android.util.Log.i("DriveProxy", "MHTML download+assembly: ${archiveFile.length()} bytes, ${parts.size} parts, ${elapsed} ms")
            archiveLocalPath = archiveFile.absolutePath
        }
        val result = PageResponse(
            id = json.optString("id"),
            url = json.optString("url"),
            text = json.optString("text", json.optString("html")),
            contentType = contentType,
            filename = json.optString("filename", "response.txt"),
            createdAt = json.optLong("created_at", 0L),
            statusCode = json.optInt("status_code", 0),
            title = json.optString("title"),
            archiveLocalPath = archiveLocalPath
        )
        deleteRequest(token, nickname, requestId)
        result
    }

    private fun deleteRequest(token: String, nickname: String, requestId: String) {
        val path = "app:/DriveProxy/$nickname/requests/$requestId.json"
        runCatching {
            http.newCall(
                Request.Builder().url("$API/resources?path=${enc(path)}")
                    .header("Authorization", "OAuth $token").delete().build()
            ).execute().use { response ->
                if (!response.isSuccessful && response.code != 404) {
                    error("Не удалось удалить обработанный запрос: HTTP ${response.code}")
                }
            }
        }
    }

    private fun ensureFolder(token: String, path: String) {
        synchronized(readyFolders) {
            if (path in readyFolders) return
        }
        val request = Request.Builder().url("$API/resources?path=${enc(path)}")
            .header("Authorization", "OAuth $token").put(emptyBody).build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful && response.code != 409) {
                val body = response.body?.string().orEmpty()
                error(parseError(body, "Не удалось создать папку $path (${response.code})"))
            }
        }
        synchronized(readyFolders) { readyFolders.add(path) }
    }

    private fun enc(value: String) = URLEncoder.encode(value, "UTF-8")
}

data class RequestPayload(val id: String, val url: String) {
    fun toJson(): String = JSONObject()
        .put("id", id).put("url", url).put("method", "GET")
        .put("created_at", System.currentTimeMillis() / 1000).put("source", "android").toString(2)
}

object RequestIds {
    private const val ALPHABET = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
    fun next(): String {
        val random = SecureRandom()
        return buildString(20) { repeat(20) { append(ALPHABET[random.nextInt(ALPHABET.length)]) } }
    }
}

private fun parseError(body: String, fallback: String): String = try {
    val json = JSONObject(body)
    json.optString("message").ifBlank { json.optString("error_description").ifBlank { fallback } }
} catch (_: Exception) { fallback }
