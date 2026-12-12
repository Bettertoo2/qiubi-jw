package cn.gdou.edu.timetable.data.remote

import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

data class WebVpnProxiedTarget(
    val scheme: String,
    val host: String,
    val port: Int?,
    val baseUrl: String,
    val innerPathAndQuery: String
)

/**
 * URL codec and route detector for Wengine WebVPN (`https://webvpn.gdou.edu.cn`).
 *
 * Verified live against GDOU WebVPN:
 * `GET https://webvpn.gdou.edu.cn/login?cas_login=true` redirects to
 * `/https/77726476706e69737468656265737421f1e2559434357a467b1ac7ab9c5a367b4be103167901/authserver/login?...`
 * which matches AES-128-CFB (`AES/CFB/NoPadding`) with key/IV `"wrdvpnisthebest!"` byte-for-byte.
 */
object WengineWebVpnCodec {
    const val WEBVPN_HOST = "webvpn.gdou.edu.cn"
    const val WEBVPN_BASE_URL = "https://webvpn.gdou.edu.cn"
    const val WEBVPN_LOGIN_URL = "https://webvpn.gdou.edu.cn/login"
    const val WEBVPN_CAS_ENTRY_URL = "https://webvpn.gdou.edu.cn/login?cas_login=true"
    const val WEBVPN_LOGOUT_URL = "https://webvpn.gdou.edu.cn/logout"

    private const val WENGINE_KEY = "wrdvpnisthebest!"
    private const val WENGINE_IV = "wrdvpnisthebest!"
    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    private val PROXIED_PATH_REGEX = Regex(
        """^https?://webvpn\.gdou\.edu\.cn/(https?|ws|wss)(?:-(\d+))?/([0-9a-fA-F]{34,})(/.*)?$""",
        RegexOption.IGNORE_CASE
    )

    val ENCODED_JW_HOST: String = encodeHost("jw.gdou.edu.cn")
    val ENCODED_AUTHSERVER_HOST: String = encodeHost("authserver.gdou.edu.cn")

    val PROXIED_JW_HTTPS_BASE: String = toWebVpnUrl("https", "jw.gdou.edu.cn")
    val PROXIED_JW_HTTP_BASE: String = toWebVpnUrl("http", "jw.gdou.edu.cn")
    val PROXIED_JW_HTTPS_SSO_URL: String = "$PROXIED_JW_HTTPS_BASE/sso/jziotlogin"
    val PROXIED_JW_HTTP_SSO_URL: String = "$PROXIED_JW_HTTP_BASE/sso/jziotlogin"
    val PROXIED_JW_HOME_URL: String = "$PROXIED_JW_HTTPS_BASE/xtgl/index_initMenu.html"
    val PROXIED_JW_LOGOUT_URL: String = "$PROXIED_JW_HTTPS_BASE/logout"

    val PROXIED_CAS_BASE: String = toWebVpnUrl("https", "authserver.gdou.edu.cn", "/authserver")
    val PROXIED_CAS_LOGIN_URL: String =
        "$PROXIED_CAS_BASE/login?service=https%3A%2F%2Fwebvpn.gdou.edu.cn%2Flogin%3Fcas_login%3Dtrue"
    val PROXIED_CAS_CHECK_CAPTCHA_URL: String = "$PROXIED_CAS_BASE/checkNeedCaptcha.htl"
    val PROXIED_CAS_CAPTCHA_IMG_URL: String = "$PROXIED_CAS_BASE/getCaptcha.htl"
    val PROXIED_CAS_LOGOUT_URL: String = "$PROXIED_CAS_BASE/logout"

    fun encodeHost(host: String, ivText: String = WENGINE_IV): String {
        val normalizedHost = host.trim().lowercase()
        val keyBytes = WENGINE_KEY.toByteArray(Charsets.UTF_8)
        val ivBytes = ivText.toByteArray(Charsets.UTF_8)
        require(ivBytes.size == 16) { "Wengine IV must be 16 bytes" }

        val cipher = Cipher.getInstance("AES/CFB/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(keyBytes, "AES"),
            IvParameterSpec(ivBytes)
        )
        val encrypted = cipher.doFinal(normalizedHost.toByteArray(Charsets.UTF_8))
        return ivBytes.toHexString() + encrypted.toHexString()
    }

    fun decodeHost(encodedHex: String): String? {
        val hex = encodedHex.trim()
        if (hex.length <= 32 || hex.length % 2 != 0) return null
        return runCatching {
            val raw = hex.hexToByteArray()
            val ivBytes = raw.copyOfRange(0, 16)
            val cipherBytes = raw.copyOfRange(16, raw.size)
            val cipher = Cipher.getInstance("AES/CFB/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(WENGINE_KEY.toByteArray(Charsets.UTF_8), "AES"),
                IvParameterSpec(ivBytes)
            )
            String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
        }.getOrNull()
    }

    fun toWebVpnUrl(
        scheme: String,
        host: String,
        pathAndQuery: String = "",
        port: Int? = null
    ): String {
        val cleanScheme = scheme.trim().lowercase()
        val protoSegment = if (port != null) "$cleanScheme-$port" else cleanScheme
        val normalizedPath = when {
            pathAndQuery.isEmpty() -> ""
            pathAndQuery.startsWith("/") -> pathAndQuery
            else -> "/$pathAndQuery"
        }
        return "$WEBVPN_BASE_URL/$protoSegment/${encodeHost(host)}$normalizedPath"
    }

    fun extractProxiedTarget(url: String?): WebVpnProxiedTarget? {
        if (url.isNullOrBlank()) return null
        val match = PROXIED_PATH_REGEX.matchEntire(url.trim()) ?: return null
        val scheme = match.groupValues[1].lowercase()
        val port = match.groupValues[2].toIntOrNull()
        val encodedHex = match.groupValues[3]
        val innerPath = match.groupValues[4].ifEmpty { "/" }
        val host = decodeHost(encodedHex) ?: return null
        val protoSegment = if (port != null) "$scheme-$port" else scheme
        val baseUrl = "$WEBVPN_BASE_URL/$protoSegment/$encodedHex"
        return WebVpnProxiedTarget(
            scheme = scheme,
            host = host.lowercase(),
            port = port,
            baseUrl = baseUrl,
            innerPathAndQuery = innerPath
        )
    }

    fun isWebVpnUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val lower = url.trim().lowercase()
        return lower.startsWith("https://$WEBVPN_HOST") || lower.startsWith("http://$WEBVPN_HOST")
    }

    fun isWebVpnLoginUrl(url: String?): Boolean {
        if (!isWebVpnUrl(url)) return false
        val path = url!!.trim().lowercase()
            .substringAfter(WEBVPN_HOST, "")
            .substringBefore("?")
            .substringBefore("#")
        return path == "/login" || path.startsWith("/login/") || path.startsWith("/users/sign_in")
    }

    /**
     * Returns true when WebView or OkHttp has landed on the authenticated WebVPN portal page
     * (e.g. `https://webvpn.gdou.edu.cn/` or `/portal`) rather than `/login`, `/logout`, or a proxied site.
     */
    fun isWebVpnPortalUrl(url: String?): Boolean {
        if (!isWebVpnUrl(url)) return false
        if (extractProxiedTarget(url) != null) return false
        val path = url!!.trim().lowercase()
            .substringAfter(WEBVPN_HOST, "")
            .substringBefore("?")
            .substringBefore("#")
        if (path.startsWith("/login") ||
            path.startsWith("/logout") ||
            path.startsWith("/users/") ||
            path.startsWith("/auth") ||
            path.startsWith("/wengine-vpn") ||
            path.startsWith("/static") ||
            path.startsWith("/api")
        ) {
            return false
        }
        return path.isEmpty() || path == "/" || path.startsWith("/portal") || path.startsWith("/index")
    }

    fun isProxiedJwUrl(url: String?): Boolean =
        extractProxiedTarget(url)?.host == "jw.gdou.edu.cn"

    fun isProxiedAuthServerUrl(url: String?): Boolean =
        extractProxiedTarget(url)?.host == "authserver.gdou.edu.cn"

    fun isAnyJwUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val lower = url.trim().lowercase()
        if (lower.startsWith("https://jw.gdou.edu.cn") || lower.startsWith("http://jw.gdou.edu.cn")) {
            return true
        }
        return isProxiedJwUrl(url)
    }

    fun isAnyAuthServerUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val lower = url.trim().lowercase()
        if (lower.startsWith("https://authserver.gdou.edu.cn") || lower.startsWith("http://authserver.gdou.edu.cn")) {
            return true
        }
        return isProxiedAuthServerUrl(url)
    }

    fun extractJwBaseUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val lower = url.trim().lowercase()
        if (lower.startsWith("https://jw.gdou.edu.cn") || lower.startsWith("http://jw.gdou.edu.cn")) {
            return GdouJwApiService.BASE_URL
        }
        val proxied = extractProxiedTarget(url)
        if (proxied != null && proxied.host == "jw.gdou.edu.cn") {
            return proxied.baseUrl
        }
        return null
    }

    private fun ByteArray.toHexString(): String = buildString(size * 2) {
        for (b in this@toHexString) {
            val v = b.toInt() and 0xFF
            append(HEX_CHARS[v ushr 4])
            append(HEX_CHARS[v and 0x0F])
        }
    }

    private fun String.hexToByteArray(): ByteArray {
        val out = ByteArray(length / 2)
        for (i in out.indices) {
            val hi = Character.digit(this[i * 2], 16)
            val lo = Character.digit(this[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "Invalid hex string" }
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }
}
