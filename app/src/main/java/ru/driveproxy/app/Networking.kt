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
    .readTimeout(30, TimeUnit.SECONDS)
    .writeTimeout(30, TimeUnit.SECONDS)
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
}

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


    suspend fun downloadLatestResponse(token: String, nickname: String): PageResponse = withContext(Dispatchers.IO) {
        require(token.isNotBlank()) { "Нет OAuth-токена" }
        require(nickname.matches(Regex("[A-Za-z0-9_-][A-Za-z0-9._-]{0,39}")) && nickname != "." && nickname != "..") {
            "Проверь ник / имя папки"
        }
        val folder = "app:/DriveProxy/$nickname/responses"
        val listRequest = Request.Builder()
            .url("$API/resources?path=${enc(folder)}&limit=100&sort=name")
            .header("Authorization", "OAuth $token")
            .get()
            .build()
        val files = http.newCall(listRequest).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) error(parseError(body, "Не удалось проверить ответы (${response.code})"))
            val items = JSONObject(body).optJSONObject("_embedded")?.optJSONArray("items")
            (0 until (items?.length() ?: 0)).mapNotNull { index ->
                items?.optJSONObject(index)?.takeIf { it.optString("type") == "file" && it.optString("name").endsWith(".json") }
            }
        }
        val latest = files.maxByOrNull { it.optString("modified") }
            ?: error("Ответов пока нет. Сначала отправь URL с телефона.")
        val filePath = latest.optString("path")
        val downloadRequest = Request.Builder()
            .url("$API/resources/download?path=${enc(filePath)}")
            .header("Authorization", "OAuth $token")
            .get()
            .build()
        val href = http.newCall(downloadRequest).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) error(parseError(body, "Не удалось получить ссылку ответа (${response.code})"))
            JSONObject(body).getString("href")
        }
        val content = http.newCall(Request.Builder().url(href).get().build()).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) error("Не удалось скачать ответ: HTTP ${response.code}")
            JSONObject(body)
        }
        PageResponse(
            id = content.optString("id"),
            title = content.optString("title").ifBlank { content.optString("url") },
            url = content.optString("url"),
            html = content.optString("html")
        )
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

data class PageResponse(val id: String, val title: String, val url: String, val html: String)
