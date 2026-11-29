// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.os.Build
import android.util.Base64
import com.hongguotv.core.Rendition
import com.hongguotv.core.StreamLadder
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** Connection details for a self-hosted kid941005/hongguo-web service. */
internal data class HongguoWebSdkEndpoint(
    val baseUrl: String,
    val token: String,
) {
    override fun toString(): String =
        "HongguoWebSdkEndpoint(baseUrl=$baseUrl, token=${if (token.isBlank()) "unset" else "<redacted>"})"
}

internal class HongguoWebSdkSettings(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("playback-sdk-helper", Context.MODE_PRIVATE)
    private val secretPrefs = app.getSharedPreferences("playback-sdk-helper-secret", Context.MODE_PRIVATE)
    private val keyAlias = "hongguotv.sdk.helper.v1"

    val isConfigured: Boolean
        get() = prefs.getString("base_url", null)?.let { normalizeBaseUrl(it) != null } == true

    @Synchronized
    fun endpoint(): HongguoWebSdkEndpoint? {
        val base = prefs.getString("base_url", null)?.let(::normalizeBaseUrl) ?: return null
        return HongguoWebSdkEndpoint(base, readToken())
    }

    @Synchronized
    fun save(baseUrl: String, replacementToken: String = "") {
        val normalized = normalizeBaseUrl(baseUrl)
            ?: throw IllegalArgumentException("請輸入有效的 http／https hongguo-web 網址")
        require(normalized.length <= 2048) { "伺服器網址過長" }
        require(replacementToken.length <= 2048) { "服務口令過長" }
        val previousBase = prefs.getString("base_url", null)
        val hasSavedToken = secretPrefs.contains("token")
        if (previousBase != null && previousBase != normalized && hasSavedToken && replacementToken.isBlank()) {
            throw IllegalArgumentException("更換伺服器網址時請重新輸入該伺服器的 TOKEN")
        }
        // Preserve an existing token only when the endpoint is unchanged.
        if (replacementToken.isNotBlank()) writeToken(replacementToken.trim())
        check(prefs.edit().putString("base_url", normalized).commit()) { "儲存 SDK helper 網址失敗" }
    }

    @Synchronized
    fun clear() {
        check(prefs.edit().clear().commit()) { "清除 SDK helper 設定失敗" }
        runCatching { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }
            .getOrNull()
            ?.let { store ->
                listOf(keyAlias, "$keyAlias.rsa").forEach { alias ->
                    if (store.containsAlias(alias)) store.deleteEntry(alias)
                }
            }
        check(secretPrefs.edit().clear().commit()) { "清除 SDK helper 口令失敗" }
    }

    private fun readToken(): String {
        val encoded = secretPrefs.getString("token", null) ?: return ""
        return try {
            val plain = AccountCipher.decrypt(Base64.decode(encoded, Base64.NO_WRAP), key(), usesLegacyKey())
            String(plain, Charsets.UTF_8)
        } catch (failure: Exception) {
            throw IOException("SDK helper 口令無法解密，請清除並重新設定", failure)
        }
    }

    private fun writeToken(value: String) {
        val encrypted = AccountCipher.encrypt(value.toByteArray(Charsets.UTF_8), key(), usesLegacyKey())
        check(secretPrefs.edit().putString("token", Base64.encodeToString(encrypted, Base64.NO_WRAP)).commit()) {
            "儲存 SDK helper 口令失敗"
        }
    }

    private fun usesLegacyKey() = Build.VERSION.SDK_INT < 23 || secretPrefs.contains("wrapped_key")

    private fun key(): SecretKey {
        if (usesLegacyKey()) return legacyKey()
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(keyAlias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
            init(
                android.security.keystore.KeyGenParameterSpec.Builder(
                    keyAlias,
                    android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or
                        android.security.keystore.KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
        }.generateKey()
    }

    @Suppress("DEPRECATION")
    private fun legacyKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val rsaAlias = "$keyAlias.rsa"
        val wrapped = secretPrefs.getString("wrapped_key", null)
        if (!store.containsAlias(rsaAlias)) {
            check(wrapped == null) { "SDK helper 加密金鑰遺失，請重新設定服務口令" }
            val start = java.util.Calendar.getInstance()
            val end = java.util.Calendar.getInstance().apply { add(java.util.Calendar.YEAR, 30) }
            java.security.KeyPairGenerator.getInstance("RSA", "AndroidKeyStore").apply {
                initialize(
                    android.security.KeyPairGeneratorSpec.Builder(app)
                        .setAlias(rsaAlias)
                        .setSubject(javax.security.auth.x500.X500Principal("CN=HongguoTV SDK Helper"))
                        .setSerialNumber(java.math.BigInteger.ONE)
                        .setStartDate(start.time)
                        .setEndDate(end.time)
                        .build(),
                )
            }.generateKeyPair()
        }
        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        if (wrapped != null) {
            cipher.init(Cipher.DECRYPT_MODE, store.getKey(rsaAlias, null))
            val unwrapped = cipher.doFinal(Base64.decode(wrapped, Base64.NO_WRAP))
            return javax.crypto.spec.SecretKeySpec(unwrapped, "AES")
        }
        val value = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        cipher.init(Cipher.ENCRYPT_MODE, store.getCertificate(rsaAlias).publicKey)
        check(
            secretPrefs.edit()
                .putString("wrapped_key", Base64.encodeToString(cipher.doFinal(value.encoded), Base64.NO_WRAP))
                .commit(),
        )
        return value
    }

    companion object {
        internal fun normalizeBaseUrl(raw: String): String? {
            val parsed = raw.trim().trimEnd('/').toHttpUrlOrNull() ?: return null
            if (parsed.scheme !in setOf("http", "https")) return null
            if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
            if (parsed.query != null || parsed.fragment != null) return null
            if (parsed.encodedPath.contains(Regex("%2f", RegexOption.IGNORE_CASE))) return null
            return parsed.toString().trimEnd('/')
        }
    }
}

/** Builds a quality ladder of server-decrypted MP4 Range endpoints. */
internal fun buildHongguoWebSdkLadder(
    baseUrl: String,
    token: String,
    episodeId: String,
    maxQuality: Int,
): StreamLadder {
    require(episodeId.matches(Regex("(?:[0-9]{1,30}|v1_[A-Za-z0-9_-]{20,40})"))) {
        "hongguo-web 不接受此格式的 episodeId"
    }
    val normalized = HongguoWebSdkSettings.normalizeBaseUrl(baseUrl)
        ?: throw IOException("SDK helper 網址無效")
    val base = normalized.toHttpUrlOrNull() ?: throw IOException("SDK helper 網址無效")
    val cap = maxQuality.coerceIn(360, 1080)
    val qualities = listOf(1080, 720, 540, 480, 360).filter { it <= cap }

    fun streamUrl(quality: String): String {
        return base.newBuilder()
            .addPathSegment("api")
            .addPathSegment("stream")
            .addPathSegment(episodeId)
            .addQueryParameter("q", quality)
            .build()
            .toString()
    }

    val rows = qualities.map { quality ->
        Rendition(
            quality = quality,
            codec = "unknown",
            width = null,
            height = null,
            url = streamUrl("${quality}p"),
            key = null,
            source = "sdk",
            authorization = token.takeIf { it.isNotBlank() }?.let { "Bearer $it" },
        )
    }.toMutableList()
    // compat is the server's explicit H.264 360p fallback; it is kept last for older TV decoders.
    rows += Rendition(
        quality = 360,
        codec = "h264",
        width = null,
        height = null,
        url = streamUrl("compat"),
        key = null,
        source = "sdk",
        authorization = token.takeIf { it.isNotBlank() }?.let { "Bearer $it" },
    )
    return StreamLadder(rows)
}

internal class HongguoWebSdkHelper(private val settings: HongguoWebSdkSettings) {
    fun resolvePlayback(episodeId: String, maxQuality: Int): StreamLadder {
        val endpoint = settings.endpoint() ?: throw IOException("尚未設定自託管 hongguo-web SDK helper")
        return buildHongguoWebSdkLadder(endpoint.baseUrl, endpoint.token, episodeId, maxQuality)
    }
}
