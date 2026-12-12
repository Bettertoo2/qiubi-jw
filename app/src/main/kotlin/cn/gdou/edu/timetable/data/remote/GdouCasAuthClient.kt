package cn.gdou.edu.timetable.data.remote

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

data class CasLoginFormState(
    val lt: String,
    val execution: String,
    val eventId: String,
    val cllt: String,
    val dllt: String,
    val pwdEncryptSalt: String,
    val needCaptcha: Boolean = false,
    val alreadyAuthenticated: Boolean = false,
    val viaWebVpn: Boolean = false,
    val loginPageUrl: String = GdouCasAuthClient.CAS_LOGIN_URL,
    val casBaseUrl: String = GdouCasAuthClient.CAS_BASE_URL,
    val resolvedJwBaseUrl: String = GdouCasAuthClient.JW_BASE_URL
)

sealed interface CasLoginResult {
    data class Success(
        val finalUrl: String,
        val viaWebVpn: Boolean = false,
        val jwBaseUrl: String = GdouCasAuthClient.JW_BASE_URL
    ) : CasLoginResult

    data class CaptchaRequired(
        val message: String,
        val captchaBytes: ByteArray,
        val nextFormState: CasLoginFormState
    ) : CasLoginResult

    data class MfaRequired(
        val message: String,
        val mfaUrl: String,
        val viaWebVpn: Boolean = false
    ) : CasLoginResult

    data class Failure(
        val message: String,
        val nextFormState: CasLoginFormState? = null,
        val isNetworkError: Boolean = false
    ) : CasLoginResult
}

/**
 * Handles Unified Identity Authentication (CAS) login via either:
 * 1. Direct campus path: `https://authserver.gdou.edu.cn/authserver/login?service=...`
 * 2. Official Wengine WebVPN off-campus channel: `https://webvpn.gdou.edu.cn/login?cas_login=true`
 */
class GdouCasAuthClient(
    private val httpClient: OkHttpClient,
    private val cookieJar: PersistentCookieJar
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun prepareLoginPage(useWebVpn: Boolean = false): Result<CasLoginFormState> =
        withContext(Dispatchers.IO) {
            runCatching {
                val entryUrl = if (useWebVpn) {
                    WengineWebVpnCodec.WEBVPN_CAS_ENTRY_URL
                } else {
                    CAS_LOGIN_URL
                }
                val request = Request.Builder()
                    .url(entryUrl)
                    .get()
                    .build()
                httpClient.newCall(request).execute().use { response ->
                    val finalUrl = response.request.url.toString()
                    val html = response.body?.string().orEmpty()
                    if (isAlreadyInJwSystem(finalUrl, html)) {
                        val jwBase = WengineWebVpnCodec.extractJwBaseUrl(finalUrl)
                            ?: if (useWebVpn) WengineWebVpnCodec.PROXIED_JW_HTTPS_BASE else JW_BASE_URL
                        return@runCatching CasLoginFormState(
                            lt = "",
                            execution = "",
                            eventId = "submit",
                            cllt = "userNameLogin",
                            dllt = "generalLogin",
                            pwdEncryptSalt = "",
                            needCaptcha = false,
                            alreadyAuthenticated = true,
                            viaWebVpn = useWebVpn || WengineWebVpnCodec.isWebVpnUrl(finalUrl),
                            loginPageUrl = finalUrl,
                            casBaseUrl = extractCasBaseUrl(finalUrl, useWebVpn),
                            resolvedJwBaseUrl = jwBase
                        )
                    }
                    // If WebVPN ticket is already authenticated, we land directly on the WebVPN portal
                    if (useWebVpn && WengineWebVpnCodec.isWebVpnPortalUrl(finalUrl)) {
                        val jwRes = enterJwViaWebVpnInternal()
                        if (jwRes is CasLoginResult.Success) {
                            return@runCatching CasLoginFormState(
                                lt = "",
                                execution = "",
                                eventId = "submit",
                                cllt = "userNameLogin",
                                dllt = "generalLogin",
                                pwdEncryptSalt = "",
                                needCaptcha = false,
                                alreadyAuthenticated = true,
                                viaWebVpn = true,
                                loginPageUrl = jwRes.finalUrl,
                                casBaseUrl = WengineWebVpnCodec.PROXIED_CAS_BASE,
                                resolvedJwBaseUrl = jwRes.jwBaseUrl
                            )
                        }
                    }
                    val parsed = parseCasForm(html)
                    val resolvedViaWebVpn = useWebVpn || WengineWebVpnCodec.isWebVpnUrl(finalUrl)
                    parsed.copy(
                        viaWebVpn = resolvedViaWebVpn,
                        loginPageUrl = finalUrl,
                        casBaseUrl = extractCasBaseUrl(finalUrl, resolvedViaWebVpn),
                        resolvedJwBaseUrl = if (resolvedViaWebVpn) {
                            WengineWebVpnCodec.PROXIED_JW_HTTPS_BASE
                        } else {
                            JW_BASE_URL
                        }
                    )
                }
            }
        }

    suspend fun checkNeedCaptcha(
        username: String,
        useWebVpn: Boolean = false,
        casBaseUrlOverride: String? = null,
        refererOverride: String? = null
    ): Boolean = withContext(Dispatchers.IO) {
        if (username.isBlank()) return@withContext false
        val casBase = casBaseUrlOverride?.takeIf { it.isNotBlank() }
            ?: if (useWebVpn) WengineWebVpnCodec.PROXIED_CAS_BASE else CAS_BASE_URL
        val referer = refererOverride?.takeIf { it.isNotBlank() }
            ?: if (useWebVpn) WengineWebVpnCodec.PROXIED_CAS_LOGIN_URL else CAS_LOGIN_URL
        runCatching {
            val url = "$casBase/checkNeedCaptcha.htl?username=${
                java.net.URLEncoder.encode(username.trim(), "UTF-8")
            }&_=${System.currentTimeMillis()}"
            val request = Request.Builder()
                .url(url)
                .header("X-Requested-With", "XMLHttpRequest")
                .header("Referer", referer)
                .get()
                .build()
            httpClient.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                val element = json.parseToJsonElement(body).jsonObject
                element["isNeed"]?.jsonPrimitive?.booleanOrNull == true
            }
        }.getOrDefault(false)
    }

    suspend fun fetchCaptchaImage(
        useWebVpn: Boolean = false,
        casBaseUrlOverride: String? = null,
        refererOverride: String? = null
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        val casBase = casBaseUrlOverride?.takeIf { it.isNotBlank() }
            ?: if (useWebVpn) WengineWebVpnCodec.PROXIED_CAS_BASE else CAS_BASE_URL
        val referer = refererOverride?.takeIf { it.isNotBlank() }
            ?: if (useWebVpn) WengineWebVpnCodec.PROXIED_CAS_LOGIN_URL else CAS_LOGIN_URL
        runCatching {
            val request = Request.Builder()
                .url("$casBase/getCaptcha.htl?${System.currentTimeMillis()}")
                .header("Referer", referer)
                .get()
                .build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IllegalStateException("获取验证码失败 (HTTP ${response.code})")
                }
                val bytes = response.body?.bytes() ?: ByteArray(0)
                if (bytes.isEmpty()) throw IllegalStateException("验证码图片为空")
                bytes
            }
        }
    }

    /**
     * Exchanges a CAS SSO ticket URL (e.g. `https://jw.gdou.edu.cn/sso/jziotlogin?ticket=ST-...`)
     * directly via our IPv4-preferred OkHttpClient so jw.gdou.edu.cn's broken IPv6 endpoint on
     * 5G cellular networks never breaks WebView login with ERR_CONNECTION_REFUSED.
     */
    suspend fun exchangeSsoTicket(ssoUrl: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val normalizedUrl = if (ssoUrl.startsWith("http://", ignoreCase = true) &&
                ssoUrl.contains("gdou.edu.cn", ignoreCase = true)
            ) {
                "https://" + ssoUrl.substringAfter("://")
            } else {
                ssoUrl
            }
            val referer = if (WengineWebVpnCodec.isWebVpnUrl(normalizedUrl)) {
                WengineWebVpnCodec.WEBVPN_BASE_URL + "/"
            } else {
                CAS_LOGIN_URL
            }
            val request = Request.Builder()
                .url(normalizedUrl)
                .header("Referer", referer)
                .get()
                .build()
            httpClient.newCall(request).execute().use { response ->
                val finalUrl = response.request.url.toString()
                val body = response.body?.string().orEmpty()
                runCatching {
                    Log.d(
                        "GdouAuth",
                        "SSO ticket exchange -> code=${response.code} finalUrl=$finalUrl inJw=${isAlreadyInJwSystem(finalUrl, body)}"
                    )
                }
                finalUrl
            }
        }
    }

    /**
     * Once WebVPN (`wengine_vpn_ticket`) is authenticated, triggers JW SSO through WebVPN
     * (trying `/https/<enc(jw)>` first with automatic `/http/<enc(jw)>` fallback) so Wengine
     * negotiates the CAS service ticket and binds JW `JSESSIONID` on the server side.
     */
    suspend fun enterJwViaWebVpn(): CasLoginResult = withContext(Dispatchers.IO) {
        enterJwViaWebVpnInternal()
    }

    private fun enterJwViaWebVpnInternal(): CasLoginResult {
        val candidates = listOf(
            WengineWebVpnCodec.PROXIED_JW_HTTPS_SSO_URL,
            WengineWebVpnCodec.PROXIED_JW_HTTP_SSO_URL
        )
        var lastErrorMsg = "通过校外 WebVPN 进入教务系统失败"
        var lastWasNetworkError = false

        for (ssoUrl in candidates) {
            try {
                val req = Request.Builder()
                    .url(ssoUrl)
                    .header("Referer", WengineWebVpnCodec.WEBVPN_BASE_URL + "/")
                    .get()
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    val finalUrl = resp.request.url.toString()
                    val body = resp.body?.string().orEmpty()
                    runCatching {
                        Log.d(
                            "GdouAuth",
                            "WebVPN JW SSO $ssoUrl -> code=${resp.code} finalUrl=$finalUrl inJw=${isAlreadyInJwSystem(finalUrl, body)}"
                        )
                    }
                    if (isAlreadyInJwSystem(finalUrl, body)) {
                        val jwBase = WengineWebVpnCodec.extractJwBaseUrl(finalUrl)
                            ?: WengineWebVpnCodec.extractJwBaseUrl(ssoUrl)
                            ?: WengineWebVpnCodec.PROXIED_JW_HTTPS_BASE
                        return CasLoginResult.Success(
                            finalUrl = finalUrl,
                            viaWebVpn = true,
                            jwBaseUrl = jwBase
                        )
                    }
                    if (isMfaChallengePage(finalUrl, body)) {
                        return CasLoginResult.MfaRequired(
                            message = "统一身份认证要求完成多因子/二次认证，正在为您打开校外 WebVPN 网页认证",
                            mfaUrl = finalUrl,
                            viaWebVpn = true
                        )
                    }
                    if (WengineWebVpnCodec.isWebVpnLoginUrl(finalUrl)) {
                        lastErrorMsg = "校外 WebVPN 会话未激活或已过期，请重新登录"
                        lastWasNetworkError = false
                    } else if (resp.code >= 500) {
                        lastErrorMsg = "校外 WebVPN 转发教务系统异常 (HTTP ${resp.code})"
                        lastWasNetworkError = true
                    } else {
                        lastErrorMsg = extractCasErrorMessage(body).ifBlank {
                            "通过校外 WebVPN 进入教务系统失败 (HTTP ${resp.code})"
                        }
                        lastWasNetworkError = false
                    }
                }
            } catch (e: IOException) {
                val target = GdouHttpClientFactory.lastTargetHint()
                val targetSuffix = if (target.isNotBlank()) " @ $target" else ""
                lastErrorMsg = "校外 WebVPN 连接失败：${e.message ?: "请检查网络"}（${e.javaClass.simpleName}$targetSuffix）"
                lastWasNetworkError = true
            } catch (e: Exception) {
                lastErrorMsg = "通过校外 WebVPN 进入教务系统失败：${e.message ?: "未知异常"}"
                lastWasNetworkError = false
            }
        }
        return CasLoginResult.Failure(
            message = lastErrorMsg,
            isNetworkError = lastWasNetworkError
        )
    }

    /**
     * Best-effort, cancellable server-side CAS, JW & WebVPN logout so old tickets are invalidated.
     * Uses an immutable [cookieSnapshot] and a read-only CookieJar view so logout redirects can
     * never read or mutate the live [cookieJar]. Never throws.
     */
    suspend fun serverLogout(cookieSnapshot: List<Cookie> = cookieJar.snapshotAll()) = withContext(Dispatchers.IO) {
        if (cookieSnapshot.isEmpty()) return@withContext
        val readOnlyJar = object : CookieJar {
            override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = Unit
            override fun loadForRequest(url: HttpUrl): List<Cookie> =
                cookieSnapshot.filter { it.matches(url) }
        }
        val logoutClient = httpClient.newBuilder()
            .cookieJar(readOnlyJar)
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .callTimeout(2500, TimeUnit.MILLISECONDS)
            .build()

        val hasWebVpnCookie = cookieSnapshot.any {
            it.domain.equals(WengineWebVpnCodec.WEBVPN_HOST, ignoreCase = true) ||
                it.domain.endsWith(".${WengineWebVpnCodec.WEBVPN_HOST}", ignoreCase = true)
        }
        val urls = buildList {
            if (hasWebVpnCookie) {
                add(WengineWebVpnCodec.PROXIED_JW_LOGOUT_URL)
                add(WengineWebVpnCodec.WEBVPN_LOGOUT_URL)
            }
            add(JW_LOGOUT_URL)
            add(CAS_LOGOUT_URL)
        }

        coroutineScope {
            urls.map { url ->
                async {
                    runCatching {
                        val call = logoutClient.newCall(Request.Builder().url(url).get().build())
                        suspendCancellableCoroutine<Unit> { cont ->
                            cont.invokeOnCancellation { call.cancel() }
                            call.enqueue(object : Callback {
                                override fun onFailure(call: Call, e: IOException) {
                                    if (cont.isActive) cont.resume(Unit)
                                }

                                override fun onResponse(call: Call, response: Response) {
                                    response.close()
                                    if (cont.isActive) cont.resume(Unit)
                                }
                            })
                        }
                    }
                }
            }.awaitAll()
        }
    }

    suspend fun login(
        username: String,
        password: String,
        captcha: String = "",
        existingForm: CasLoginFormState? = null,
        clearOldCookies: Boolean = false,
        useWebVpn: Boolean = existingForm?.viaWebVpn ?: false
    ): CasLoginResult = withContext(Dispatchers.IO) {
        val trimmedUser = username.trim()
        if (trimmedUser.isEmpty() || password.isEmpty()) {
            return@withContext CasLoginResult.Failure("请输入学号和密码")
        }

        val expectedHost = if (useWebVpn) WengineWebVpnCodec.WEBVPN_HOST else "authserver.gdou.edu.cn"
        val canReuseExistingForm = existingForm != null &&
            !clearOldCookies &&
            existingForm.viaWebVpn == useWebVpn &&
            existingForm.execution.isNotBlank() &&
            existingForm.pwdEncryptSalt.isNotBlank() &&
            cookieJar.hasCookieForHost(expectedHost)

        if (clearOldCookies || !canReuseExistingForm) {
            // Preserve MULTIFACTOR_BROWSER_FINGERPRINT so trusted devices don't keep re-triggering MFA
            cookieJar.clearSessionCookies(preserveMfaFingerprint = true)
        }

        val formState = if (canReuseExistingForm) {
            existingForm
        } else {
            prepareLoginPage(useWebVpn = useWebVpn).getOrElse { err ->
                val isNetErr = err is IOException
                val channelLabel = if (useWebVpn) "校外 WebVPN 认证平台" else "统一身份认证平台"
                return@withContext CasLoginResult.Failure(
                    message = "无法连接$channelLabel：${err.message ?: "网络异常"}",
                    isNetworkError = isNetErr
                )
            }
        }

        if (formState.alreadyAuthenticated) {
            val jwBase = formState.resolvedJwBaseUrl.ifBlank {
                if (formState.viaWebVpn) WengineWebVpnCodec.PROXIED_JW_HTTPS_BASE else JW_BASE_URL
            }
            return@withContext CasLoginResult.Success(
                finalUrl = if (formState.viaWebVpn) "$jwBase/xtgl/index_initMenu.html" else JW_HOME_URL,
                viaWebVpn = formState.viaWebVpn,
                jwBaseUrl = jwBase
            )
        }

        if (formState.execution.isBlank() || formState.pwdEncryptSalt.isBlank()) {
            return@withContext CasLoginResult.Failure("认证页面初始化异常，请重试或改用网页认证登录")
        }

        val activeWebVpn = formState.viaWebVpn || useWebVpn
        val loginPostUrl = formState.loginPageUrl.ifBlank {
            if (activeWebVpn) WengineWebVpnCodec.PROXIED_CAS_LOGIN_URL else CAS_LOGIN_URL
        }
        val casBase = formState.casBaseUrl.ifBlank {
            if (activeWebVpn) WengineWebVpnCodec.PROXIED_CAS_BASE else CAS_BASE_URL
        }

        if (captcha.isBlank()) {
            val needCaptcha = formState.needCaptcha || checkNeedCaptcha(
                username = trimmedUser,
                useWebVpn = activeWebVpn,
                casBaseUrlOverride = casBase,
                refererOverride = loginPostUrl
            )
            if (needCaptcha) {
                val captchaBytes = fetchCaptchaImage(
                    useWebVpn = activeWebVpn,
                    casBaseUrlOverride = casBase,
                    refererOverride = loginPostUrl
                ).getOrNull() ?: ByteArray(0)
                return@withContext CasLoginResult.CaptchaRequired(
                    message = "教务系统要求输入图形验证码",
                    captchaBytes = captchaBytes,
                    nextFormState = formState.copy(needCaptcha = true)
                )
            }
        }

        val encryptedPassword = CasPasswordEncryptor.encryptPassword(
            plainPassword = password,
            pwdEncryptSalt = formState.pwdEncryptSalt
        )

        val formBody = FormBody.Builder()
            .add("username", trimmedUser)
            .add("password", encryptedPassword)
            .add("captcha", captcha.trim())
            .add("_eventId", formState.eventId.ifBlank { "submit" })
            .add("cllt", "userNameLogin")
            .add("dllt", formState.dllt.ifBlank { "generalLogin" })
            .add("lt", formState.lt)
            .add("execution", formState.execution)
            .build()

        runCatching {
            Log.d(
                "GdouAuth",
                "POST login viaWebVpn=$activeWebVpn url=$loginPostUrl cllt=userNameLogin dllt=${formState.dllt} exec=${formState.execution} hasSalt=${formState.pwdEncryptSalt.isNotBlank()} captchaLen=${captcha.trim().length}"
            )
        }

        val originHeader = if (activeWebVpn) {
            WengineWebVpnCodec.WEBVPN_BASE_URL
        } else {
            "https://authserver.gdou.edu.cn"
        }

        val postRequest = Request.Builder()
            .url(loginPostUrl)
            .header("Referer", loginPostUrl)
            .header("Origin", originHeader)
            .post(formBody)
            .build()

        // Do NOT auto-follow redirects on the POST so a transient drop never replays the consumed
        // CAS `execution` form — instead hand the 302 Location to an idempotent GET follow-up.
        val noRedirectClient = httpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        try {
            var redirectLocation: String? = null
            var initialCode = 0
            var initialFinalUrl = loginPostUrl
            var initialBody = ""

            noRedirectClient.newCall(postRequest).execute().use { response ->
                initialCode = response.code
                initialFinalUrl = response.request.url.toString()
                if (response.isRedirect) {
                    val rawLoc = response.header("Location").orEmpty().trim()
                    if (rawLoc.isNotBlank()) {
                        redirectLocation = response.request.url.resolve(rawLoc)?.toString() ?: rawLoc
                    }
                } else {
                    initialBody = response.body?.string().orEmpty()
                }
            }

            if (!redirectLocation.isNullOrBlank()) {
                val targetUrl = redirectLocation
                runCatching {
                    Log.d("GdouAuth", "POST login 302 -> $targetUrl")
                }
                if (isMfaChallengePage(targetUrl, "")) {
                    return@withContext CasLoginResult.MfaRequired(
                        message = "统一身份认证要求完成多因子/二次认证，正在为您打开网页认证页面",
                        mfaUrl = targetUrl,
                        viaWebVpn = activeWebVpn
                    )
                }
                val followReq = Request.Builder()
                    .url(targetUrl)
                    .header("Referer", loginPostUrl)
                    .get()
                    .build()
                httpClient.newCall(followReq).execute().use { followResp ->
                    initialCode = followResp.code
                    initialFinalUrl = followResp.request.url.toString()
                    initialBody = followResp.body?.string().orEmpty()
                }
            }

            runCatching {
                Log.d("GdouAuth", "POST login resolved viaWebVpn=$activeWebVpn code=$initialCode finalUrl=$initialFinalUrl")
            }

            if (isAlreadyInJwSystem(initialFinalUrl, initialBody)) {
                val jwBase = WengineWebVpnCodec.extractJwBaseUrl(initialFinalUrl)
                    ?: if (activeWebVpn) WengineWebVpnCodec.PROXIED_JW_HTTPS_BASE else JW_BASE_URL
                return@withContext CasLoginResult.Success(
                    finalUrl = initialFinalUrl,
                    viaWebVpn = activeWebVpn || WengineWebVpnCodec.isWebVpnUrl(initialFinalUrl),
                    jwBaseUrl = jwBase
                )
            }

            // Detect Multi-Factor Authentication (reAuthCheck / multifactor / mfa)
            if (isMfaChallengePage(initialFinalUrl, initialBody)) {
                return@withContext CasLoginResult.MfaRequired(
                    message = "统一身份认证要求完成多因子/二次认证，正在为您打开网页认证页面",
                    mfaUrl = initialFinalUrl,
                    viaWebVpn = activeWebVpn || WengineWebVpnCodec.isWebVpnUrl(initialFinalUrl)
                )
            }

            if (activeWebVpn) {
                // After WebVPN CAS ticket exchange (`/login?cas_login=true&ticket=ST-...`),
                // Wengine redirects to the WebVPN portal (`https://webvpn.gdou.edu.cn/`).
                // Now trigger proxied JW SSO using the active `wengine_vpn_ticket` + CAS `CASTGC`!
                val landedOnPortal = WengineWebVpnCodec.isWebVpnPortalUrl(initialFinalUrl)
                val landedOnAuthedCas = WengineWebVpnCodec.isProxiedAuthServerUrl(initialFinalUrl) &&
                    !initialFinalUrl.contains("/authserver/login", ignoreCase = true) &&
                    !initialBody.contains("pwdEncryptSalt")
                if (landedOnPortal || landedOnAuthedCas) {
                    return@withContext enterJwViaWebVpnInternal()
                }
            } else {
                // Direct path: sometimes CAS authenticates TGT and lands on authserver portal; trigger jziotlogin SSO explicitly
                if (initialFinalUrl.contains("authserver.gdou.edu.cn") &&
                    !initialFinalUrl.contains("/authserver/login")
                ) {
                    val ssoRequest = Request.Builder().url(JW_SSO_URL).get().build()
                    httpClient.newCall(ssoRequest).execute().use { ssoResp ->
                        val ssoFinal = ssoResp.request.url.toString()
                        val ssoBody = ssoResp.body?.string().orEmpty()
                        if (isAlreadyInJwSystem(ssoFinal, ssoBody)) {
                            return@withContext CasLoginResult.Success(
                                finalUrl = ssoFinal,
                                viaWebVpn = false,
                                jwBaseUrl = JW_BASE_URL
                            )
                        }
                        if (isMfaChallengePage(ssoFinal, ssoBody)) {
                            return@withContext CasLoginResult.MfaRequired(
                                message = "统一身份认证要求完成多因子/二次认证，正在为您打开网页认证页面",
                                mfaUrl = ssoFinal,
                                viaWebVpn = false
                            )
                        }
                    }
                }
            }

            val errorMessage = extractCasErrorMessage(initialBody).ifBlank {
                "登录失败（HTTP $initialCode），请核对学号、密码或验证码"
            }
            val refreshedForm = runCatching {
                parseCasForm(initialBody).copy(
                    viaWebVpn = activeWebVpn,
                    loginPageUrl = loginPostUrl,
                    casBaseUrl = casBase,
                    resolvedJwBaseUrl = if (activeWebVpn) WengineWebVpnCodec.PROXIED_JW_HTTPS_BASE else JW_BASE_URL
                )
            }.getOrNull()
            val nowNeedsCaptcha = (refreshedForm?.needCaptcha == true) ||
                errorMessage.contains("验证码") ||
                checkNeedCaptcha(
                    username = trimmedUser,
                    useWebVpn = activeWebVpn,
                    casBaseUrlOverride = casBase,
                    refererOverride = loginPostUrl
                )

            if (nowNeedsCaptcha && refreshedForm != null) {
                val captchaBytes = fetchCaptchaImage(
                    useWebVpn = activeWebVpn,
                    casBaseUrlOverride = casBase,
                    refererOverride = loginPostUrl
                ).getOrNull() ?: ByteArray(0)
                CasLoginResult.CaptchaRequired(
                    message = errorMessage,
                    captchaBytes = captchaBytes,
                    nextFormState = refreshedForm.copy(needCaptcha = true)
                )
            } else {
                CasLoginResult.Failure(
                    message = errorMessage,
                    nextFormState = refreshedForm,
                    isNetworkError = false
                )
            }
        } catch (e: IOException) {
            val target = GdouHttpClientFactory.lastTargetHint()
            val targetSuffix = if (target.isNotBlank()) " @ $target" else ""
            CasLoginResult.Failure(
                message = "登录请求失败：${e.message ?: "请检查网络连接"}（${e.javaClass.simpleName}$targetSuffix）",
                isNetworkError = true
            )
        } catch (e: Exception) {
            val target = GdouHttpClientFactory.lastTargetHint()
            val targetSuffix = if (target.isNotBlank()) " @ $target" else ""
            CasLoginResult.Failure(
                message = "登录请求失败：${e.message ?: "请检查网络连接"}（${e.javaClass.simpleName}$targetSuffix）",
                isNetworkError = false
            )
        }
    }

    internal fun isMfaChallengePage(finalUrl: String, html: String): Boolean =
        Companion.isMfaChallengePage(finalUrl, html)

    internal fun isAlreadyInJwSystem(finalUrl: String, html: String): Boolean =
        Companion.isAlreadyInJwSystem(finalUrl, html)

    internal fun parseCasForm(html: String): CasLoginFormState =
        Companion.parseCasForm(html)

    internal fun extractCasErrorMessage(html: String): String =
        Companion.extractCasErrorMessage(html)

    companion object {
        const val JW_BASE_URL = "https://jw.gdou.edu.cn"
        const val JW_SSO_URL = "https://jw.gdou.edu.cn/sso/jziotlogin"
        const val JW_HOME_URL = "https://jw.gdou.edu.cn/xtgl/index_initMenu.html"
        const val JW_LOGOUT_URL = "https://jw.gdou.edu.cn/logout"
        const val CAS_BASE_URL = "https://authserver.gdou.edu.cn/authserver"
        const val CAS_LOGIN_URL =
            "https://authserver.gdou.edu.cn/authserver/login?service=https%3A%2F%2Fjw.gdou.edu.cn%2Fsso%2Fjziotlogin"
        const val CAS_LOGOUT_URL = "https://authserver.gdou.edu.cn/authserver/logout"
        const val CAS_CHECK_CAPTCHA_URL = "https://authserver.gdou.edu.cn/authserver/checkNeedCaptcha.htl"
        const val CAS_CAPTCHA_IMG_URL = "https://authserver.gdou.edu.cn/authserver/getCaptcha.htl"

        internal fun extractCasBaseUrl(loginPageUrl: String, viaWebVpn: Boolean): String {
            val clean = loginPageUrl.substringBefore("?").substringBefore("#").trimEnd('/')
            val idx = clean.indexOf("/authserver", ignoreCase = true)
            if (idx > 0) {
                return clean.substring(0, idx + "/authserver".length)
            }
            return if (viaWebVpn) WengineWebVpnCodec.PROXIED_CAS_BASE else CAS_BASE_URL
        }

        internal fun isMfaChallengePage(finalUrl: String, html: String): Boolean {
            val urlLower = finalUrl.lowercase()
            if (urlLower.contains("reauth") ||
                urlLower.contains("/mfa") ||
                urlLower.contains("multifactor") ||
                urlLower.contains("secondauth") ||
                urlLower.contains("safeauth")
            ) {
                return true
            }
            return (html.contains("多因子认证") || html.contains("二次认证") || html.contains("reAuth")) &&
                !html.contains("pwdEncryptSalt")
        }

        internal fun isAlreadyInJwSystem(finalUrl: String, html: String): Boolean {
            val lower = finalUrl.lowercase()
            if (WengineWebVpnCodec.isWebVpnLoginUrl(finalUrl) ||
                WengineWebVpnCodec.isWebVpnPortalUrl(finalUrl) ||
                WengineWebVpnCodec.isAnyAuthServerUrl(finalUrl)
            ) {
                return false
            }
            val isJwHost = WengineWebVpnCodec.isAnyJwUrl(finalUrl)
            val isJwContentUrl = isJwHost &&
                !lower.contains("login_slogin") &&
                !lower.contains("login_") &&
                !lower.contains("/sso/") &&
                !lower.contains("logout") &&
                !lower.contains("authserver")
            if (isJwContentUrl && !html.contains("pwdEncryptSalt") && !html.contains("login_slogin")) {
                return true
            }
            return (html.contains("index_initMenu") || html.contains("教学管理信息服务平台")) &&
                !html.contains("pwdEncryptSalt") &&
                !lower.contains("login_slogin") &&
                !lower.contains("logout")
        }

        internal fun parseCasForm(html: String): CasLoginFormState {
            val doc = Jsoup.parse(html)
            // Always target the password login form (#pwdFromId on PC, #pwdLoginDiv form on mobile)
            // and NEVER pick #phoneLoginDiv's dynamicLogin form!
            val pwdForm = doc.selectFirst("#pwdFromId")
                ?: doc.selectFirst("#pwdLoginDiv form")
                ?: doc.select("form.loginFromClass").firstOrNull { f ->
                    f.selectFirst("input[name=cllt]")?.attr("value") == "userNameLogin" ||
                        f.selectFirst("#pwdEncryptSalt") != null
                }
                ?: doc
            val lt = pwdForm.selectFirst("input[name=lt]")?.attr("value").orEmpty()
            val execution = pwdForm.selectFirst("input[name=execution]")?.attr("value")
                ?: doc.selectFirst("input[name=execution]")?.attr("value").orEmpty()
            val eventId = pwdForm.selectFirst("input[name=_eventId]")?.attr("value").orEmpty()
                .ifBlank { "submit" }
            val dllt = pwdForm.selectFirst("input[name=dllt]")?.attr("value").orEmpty()
                .ifBlank { "generalLogin" }
            val salt = pwdForm.selectFirst("#pwdEncryptSalt")?.attr("value")
                ?: doc.selectFirst("#pwdEncryptSalt")?.attr("value").orEmpty()

            val needCaptchaScript = Regex("""var\s+needCaptcha\s*=\s*"([^"]*)"""")
                .find(html)?.groupValues?.getOrNull(1)
            val needCaptcha = needCaptchaScript.equals("true", ignoreCase = true)

            return CasLoginFormState(
                lt = lt,
                execution = execution,
                eventId = eventId,
                cllt = "userNameLogin",
                dllt = dllt,
                pwdEncryptSalt = salt,
                needCaptcha = needCaptcha
            )
        }

        internal fun extractCasErrorMessage(html: String): String {
            val doc = Jsoup.parse(html)
            val candidates = listOf(
                doc.selectFirst("#pwdFromId #showErrorTip")?.text(),
                doc.selectFirst("#showErrorTip")?.text(),
                doc.selectFirst("#formErrorTip2")?.text(),
                doc.selectFirst(".form-error")?.text(),
                doc.selectFirst("#msg")?.text()
            )
            return candidates.firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()
        }
    }
}
