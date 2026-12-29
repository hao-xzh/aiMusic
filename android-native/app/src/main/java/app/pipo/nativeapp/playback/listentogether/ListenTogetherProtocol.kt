package app.pipo.nativeapp.playback.listentogether

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import app.pipo.nativeapp.data.NativeTrack
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

internal const val LISTEN_TOGETHER_DEFAULT_ORIGIN = "https://8.166.101.20"

internal data class ListenTogetherSettings(
    val origin: String = LISTEN_TOGETHER_DEFAULT_ORIGIN,
    val hasCode: Boolean = false,
    val hasRoom: Boolean = false,
)

internal data class ListenTogetherResume(val id: String, val token: String, val invite: String)

internal fun listenTogetherOrigin(value: String): HttpUrl? =
    value.trim().toHttpUrlOrNull()?.takeIf {
        it.isHttps && it.username.isEmpty() && it.password.isEmpty() &&
            it.encodedPath == "/" && it.query == null && it.fragment == null
    }

internal class ListenTogetherCredentials(context: Context) {
    private val preferences = context.getSharedPreferences("listen_together", Context.MODE_PRIVATE)

    fun settings(): ListenTogetherSettings {
        val roomOrigin = preferences.getString("room_origin", null)
        val codeOrigin = preferences.getString("origin", null)
        val origin = roomOrigin ?: codeOrigin ?: LISTEN_TOGETHER_DEFAULT_ORIGIN
        return ListenTogetherSettings(origin, codeOrigin == origin && preferences.contains("host_code"), roomOrigin != null)
    }

    fun code(origin: HttpUrl): String? {
        if (preferences.getString("origin", null) != origin.toString().removeSuffix("/")) return null
        return decrypt("host_code", origin.toString())
    }

    fun room(origin: HttpUrl): ListenTogetherResume? {
        if (preferences.getString("room_origin", null) != origin.toString().removeSuffix("/")) return null
        val raw = decrypt("room_resume", "room:$origin") ?: return null
        return runCatching {
            val value = JSONObject(raw)
            ListenTogetherResume(value.getString("id"), value.getString("token"), value.optString("invite"))
        }.getOrNull()
    }

    fun saveRoom(origin: HttpUrl, room: ListenTogetherResume) {
        val raw = JSONObject().put("id", room.id).put("token", room.token).put("invite", room.invite).toString()
        check(preferences.edit().putString("room_origin", origin.toString().removeSuffix("/"))
            .putString("room_resume", encrypt(raw, "room:$origin")).commit())
    }

    fun forgetRoom(origin: HttpUrl, roomId: String) {
        if (room(origin)?.id == roomId) preferences.edit().remove("room_origin").remove("room_resume").commit()
    }

    private fun decrypt(key: String, binding: String): String? {
        val encrypted = preferences.getString(key, null) ?: return null
        return runCatching {
            val packed = Base64.decode(encrypted, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(CIPHER)
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, packed.copyOfRange(0, 12)))
            cipher.updateAAD(binding.toByteArray())
            cipher.doFinal(packed.copyOfRange(12, packed.size)).decodeToString()
        }.getOrNull()
    }

    fun save(origin: HttpUrl, code: String) {
        check(preferences.edit().putString("origin", origin.toString().removeSuffix("/"))
            .putString("host_code", encrypt(code, origin.toString())).commit())
    }

    private fun encrypt(value: String, binding: String): String {
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        cipher.updateAAD(binding.toByteArray())
        return Base64.encodeToString(cipher.iv + cipher.doFinal(value.toByteArray()), Base64.NO_WRAP)
    }

    private fun secretKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build())
        }.generateKey()
    }

    private companion object {
        const val KEY_ALIAS = "pipo_listen_together_v1"
        const val CIPHER = "AES/GCM/NoPadding"
    }
}

internal class ListenTogetherApi(val origin: HttpUrl) {
    suspend fun open(code: String, body: JSONObject): JSONObject = send("POST", code, body = body)

    suspend fun send(
        method: String,
        token: String,
        room: String? = null,
        action: String? = null,
        body: JSONObject? = null,
        knownRevision: Long? = null,
    ): JSONObject {
        val url = origin.newBuilder().addPathSegments("together/v2/rooms").apply {
            room?.let(::addPathSegment)
            action?.let(::addPathSegment)
            knownRevision?.let { addQueryParameter("known", it.toString()) }
        }.build()
        val request = Request.Builder().url(url)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .method(method, body?.toString()?.toRequestBody(JSON_MEDIA_TYPE)).build()
        return execute(request)
    }

    fun roomMediaUrl(room: String, path: String): HttpUrl? {
        if (!path.startsWith("/together/v2/rooms/$room/media/")) return null
        return origin.resolve(path)?.takeIf { isRoomMedia(room, it) }
    }

    fun isRoomMedia(room: String, url: HttpUrl): Boolean =
        url.isHttps && url.host == origin.host && url.port == origin.port &&
            url.username.isEmpty() && url.password.isEmpty() && url.fragment == null &&
            url.encodedPath.startsWith("/together/v2/rooms/$room/media/")

    private suspend fun execute(request: Request): JSONObject = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)
            override fun onResponse(call: Call, response: Response) {
                response.use {
                    val result = runCatching {
                        if (!it.isSuccessful) throw ListenTogetherHttpException(it.code)
                        val body = it.body?.string().orEmpty()
                        if (body.isBlank()) JSONObject() else JSONObject(body)
                    }
                    continuation.resumeWith(result)
                }
            }
        })
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val client = OkHttpClient.Builder()
            .followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(9, TimeUnit.SECONDS).build()
        val mediaClient = client.newBuilder().callTimeout(0, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS).build()
    }
}

internal class ListenTogetherHttpException(val status: Int) : IOException()

private val mediaDomains = setOf(
    "music.126.net", "music.163.com", "qqmusic.qq.com", "music.tc.qq.com",
    "qqmusic.tc.qq.com", "kugou.com", "kgimg.com", "kuwo.cn", "kuwo.com.cn",
)
private val coverDomains = setOf("music.126.net", "music.163.com", "gtimg.cn", "gtimg.com", "kgimg.com", "kuwo.cn")
private val credentialQueryKeys = setOf(
    "cookie", "authorization", "access_token", "accesstoken", "refresh_token", "token",
    "session", "sessionid", "session_id", "music_u", "music_a", "musickey", "qm_keyst", "skey",
    "qqmusic_key", "csrf", "__csrf",
)

internal fun shareableMediaUrl(value: String?): String? {
    val url = publicCdnUrl(value, mediaDomains) ?: return null
    if (url.queryParameterNames.any { it.lowercase() in credentialQueryKeys }) return null
    // QQ 的媒体签名随直链传递，账户号码从直链中移除。
    val cleaned = url.newBuilder().apply {
        url.queryParameterNames.filter { it.equals("uin", ignoreCase = true) }.forEach { key ->
            if (url.queryParameterValues(key).any { it != "0" }) removeAllQueryParameters(key)
        }
    }.build().toString()
    return cleaned.takeIf { it.toByteArray().size <= 8192 }
}

private fun publicCdnUrl(value: String?, domains: Set<String>): HttpUrl? =
    value?.toHttpUrlOrNull()?.takeIf { url ->
        url.username.isEmpty() && url.password.isEmpty() && url.fragment == null &&
            url.port == (if (url.isHttps) 443 else 80)
    }?.takeIf { url -> domains.any { url.host == it || url.host.endsWith(".$it") } }

internal fun NativeTrack.toRoomTrack(): JSONObject = JSONObject()
    .put("id", id)
    .put("title", title.take(300))
    .put("artist", artist.take(300))
    .put("durationMs", durationMs.coerceAtLeast(0L))
    .put("cover", publicCdnUrl(artworkUrl, coverDomains)?.newBuilder()?.query(null)
        ?.build()?.toString()?.takeIf { it.length <= 2048 }.orEmpty())

internal fun <T> roomArray(items: Sequence<T>, byteLimit: Int, encode: (T) -> JSONObject): JSONArray {
    val output = JSONArray()
    var remaining = byteLimit
    for (item in items) {
        val row = encode(item)
        remaining -= row.toString().toByteArray().size + 1
        if (remaining < 0) break
        output.put(row)
    }
    return output
}
