package ru.driveproxy.app

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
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
    var lastResponseAt: Long
        get() = p.getLong("last_response_at", 0L)
        set(v) { p.edit().putLong("last_response_at", v).apply() }
}

data class PageResponse(val id: String, val url: String, val text: String, val contentType: String, val filename: String, val createdAt: Long, val statusCode: Int)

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
        val request = Request.Builder()
            .url("https://oauth.yandex.ru/token")
            .post(body)
            .build()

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
        val getUpload = Request.Builder()
            .url(uploadUrl)
            .header("Authorization", "OAuth $token")
            .get()
            .build()

        val href = http.newCall(getUpload).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) error(parseError(body, "Не удалось получить ссылку загрузки (${response.code})"))
            JSONObject(body).getString("href")
        }

        val put = Request.Builder()
            .url(href)
            .put(json.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        http.newCall(put).execute().use { response ->
            if (!response.isSuccessful) error("Ошибка загрузки файла: HTTP ${response.code}")
        }
    }

    suspend fun findNextResponse(token: String, nickname: String, afterTimestamp: Long): PageResponse? =
        withContext(Dispatchers.IO) {
            val folder = "app:/DriveProxy/$nickname/responses"
            val listRequest = Request.Builder()
                .url("$API/resources?path=${enc(folder)}&limit=100&sort=name")
                .header("Authorization", "OAuth $token")
                .get()
                .build()

            val items = http.newCall(listRequest).execute().use { response ->
                if (response.code == 404) return@withContext null
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) error(parseError(body, "Не удалось проверить ответы (${response.code})"))
                JSONObject(body).optJSONObject("_embedded")?.optJSONArray("items")
            } ?: return@withContext null

            var selected: PageResponse? = null
            for (index in 0 until items.length()) {
                val item = items.optJSONObject(index) ?: continue
                if (item.optString("type") != "file") continue
                val path = item.optString("path")
                if (!path.endsWith(".json")) continue

                val downloadRequest = Request.Builder()
                    .url("$API/resources/download?path=${enc(path)}")
                    .header("Authorization", "OAuth $token")
                    .get()
                    .build()
                val href = http.newCall(downloadRequest).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (!response.isSuccessful) error(parseError(body, "Не удалось получить ответ (${response.code})"))
                    JSONObject(body).getString("href")
                }
                val jsonText = http.newCall(Request.Builder().url(href).get().build()).execute().use { response ->
                    if (!response.isSuccessful) error("Ошибка скачивания ответа: HTTP ${response.code}")
                    response.body?.string().orEmpty()
                }
                val json = JSONObject(jsonText)
                val createdAt = json.optLong("created_at", 0L)
                if (createdAt <= afterTimestamp) continue
                val candidate = PageResponse(
                    id = json.optString("id", item.optString("name")),
                    url = json.optString("url"),
                    text = json.optString("text", json.optString("html")),
                    contentType = json.optString("content_type", "text/html"),
                    filename = json.optString("filename", "response.txt"),
                    createdAt = createdAt,
                    statusCode = json.optInt("status_code", 0)
                )
                if (selected == null || candidate.createdAt < selected.createdAt) selected = candidate
            }
            selected
        }

    private fun ensureFolder(token: String, path: String) {
        val url = "$API/resources?path=${enc(path)}"
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "OAuth $token")
            .put(emptyBody)
            .build()
        http.newCall(request).execute().use { response ->
            if (response.isSuccessful || response.code == 409) return
            val body = response.body?.string().orEmpty()
            error(parseError(body, "Не удалось создать папку $path (${response.code})"))
        }
    }

    private fun enc(value: String) = URLEncoder.encode(value, "UTF-8")
}

data class RequestPayload(val id: String, val url: String) {
    fun toJson(): String = JSONObject()
        .put("id", id)
        .put("url", url)
        .put("method", "GET")
        .put("created_at", System.currentTimeMillis() / 1000)
        .put("source", "android")
        .toString(2)
}

object RequestIds {
    fun next(context: Context): String {
        val prefs = context.getSharedPreferences("request_ids", Context.MODE_PRIVATE)
        val next = prefs.getLong("counter", 0L) + 1L
        prefs.edit().putLong("counter", next).apply()
        return "%08d-%s".format(next, UUID.randomUUID().toString().take(8))
    }
}

private fun parseError(body: String, fallback: String): String = try {
    val json = JSONObject(body)
    json.optString("message").ifBlank { json.optString("error_description").ifBlank { fallback } }
} catch (_: Exception) {
    fallback
}
