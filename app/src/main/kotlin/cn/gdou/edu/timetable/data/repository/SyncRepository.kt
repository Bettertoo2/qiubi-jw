package cn.gdou.edu.timetable.data.repository

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebStorage
import androidx.room.withTransaction
import cn.gdou.edu.timetable.data.local.AppSettings
import cn.gdou.edu.timetable.data.local.AppSettingsStore
import cn.gdou.edu.timetable.data.local.SavedSessionInfo
import cn.gdou.edu.timetable.data.local.SecureCredentialStore
import cn.gdou.edu.timetable.data.local.db.CourseEntity
import cn.gdou.edu.timetable.data.local.db.CustomScheduleEventEntity
import cn.gdou.edu.timetable.data.local.db.ExamEntity
import cn.gdou.edu.timetable.data.local.db.GdouDatabase
import cn.gdou.edu.timetable.data.local.db.GradeEntity
import cn.gdou.edu.timetable.data.local.db.StudentProfileEntity
import cn.gdou.edu.timetable.data.local.db.SyncLogEntity
import cn.gdou.edu.timetable.data.remote.CasLoginFormState
import cn.gdou.edu.timetable.data.remote.CasLoginResult
import cn.gdou.edu.timetable.data.remote.GdouCasAuthClient
import cn.gdou.edu.timetable.data.remote.GdouHttpClientFactory
import cn.gdou.edu.timetable.data.remote.GdouJwApiService
import cn.gdou.edu.timetable.data.remote.GdouParsers
import cn.gdou.edu.timetable.data.remote.GradeScoreComponent
import cn.gdou.edu.timetable.data.remote.PersistentCookieJar
import cn.gdou.edu.timetable.data.remote.RemoteStudentBundle
import cn.gdou.edu.timetable.data.remote.SessionExpiredException
import cn.gdou.edu.timetable.data.remote.WengineWebVpnCodec
import cn.gdou.edu.timetable.domain.DataDiffEngine
import cn.gdou.edu.timetable.domain.DemoDataGenerator
import cn.gdou.edu.timetable.domain.SyncDiffResult
import cn.gdou.edu.timetable.worker.SyncNotificationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import kotlin.coroutines.resume

sealed interface RefreshOutcome {
    data class Success(val diff: SyncDiffResult) : RefreshOutcome
    data class Failure(
        val message: String,
        val requiresRelogin: Boolean = false,
        val isNetworkError: Boolean = false
    ) : RefreshOutcome
}

/**
 * Single Source of Truth repository coordinating:
 * 1. CAS authentication & WebView cookie login (Direct campus & off-campus WebVPN channel)
 * 2. Fetching latest student data from JW (direct or proxied via Wengine WebVPN)
 * 3. Computing diffs against cached Room records
 * 4. Atomically replacing old local data with new data in a single Room transaction
 */
class SyncRepository(
    private val appContext: Context,
    private val database: GdouDatabase,
    private val credentialStore: SecureCredentialStore,
    private val settingsStore: AppSettingsStore,
    private val cookieJar: PersistentCookieJar,
    private val authClient: GdouCasAuthClient,
    private val jwApiService: GdouJwApiService,
    private val onScheduleDataChanged: () -> Unit = {},
    private val onLoggedOut: () -> Unit = {}
) {
    private val syncMutex = Mutex()
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var demoRevisionCounter = 0

    private val _isSyncing = MutableStateFlow(false)
    val isSyncing: StateFlow<Boolean> = _isSyncing.asStateFlow()

    val sessionState: StateFlow<SavedSessionInfo> = credentialStore.sessionState
    val settingsState: StateFlow<AppSettings> = settingsStore.settings

    fun observeProfile(): Flow<StudentProfileEntity?> = database.profileDao().observeProfile()
    fun observeCoursesForTerm(xnm: String, xqm: String): Flow<List<CourseEntity>> =
        database.courseDao().observeCoursesForTerm(xnm, xqm)
    fun observeExamsForTerm(xnm: String, xqm: String): Flow<List<ExamEntity>> =
        database.examDao().observeExamsForTerm(xnm, xqm)
    fun observeAllGrades(): Flow<List<GradeEntity>> = database.gradeDao().observeAllGrades()
    fun observeCustomEvents(): Flow<List<CustomScheduleEventEntity>> = database.customEventDao().observeAll()
    fun observeSyncLogs(): Flow<List<SyncLogEntity>> = database.syncLogDao().observeRecentLogs()

    fun getSavedUsername(): String = credentialStore.getUsername()
    fun getSavedPassword(): String = credentialStore.getSavedPassword()
    fun hasSavedPassword(): Boolean = credentialStore.hasSavedPassword()
    fun clearSavedPasswordOnly() = credentialStore.clearSavedPasswordOnly()

    /**
     * Returns true when the device is currently on cellular data only (no Wi-Fi, Ethernet, or system VPN),
     * where direct `jw.gdou.edu.cn` is blocked by campus firewall and WebVPN should be preferred immediately.
     */
    fun isCellularOnlyNetwork(): Boolean = runCatching {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return@runCatching false
        val network = cm.activeNetwork ?: return@runCatching false
        val caps = cm.getNetworkCapabilities(network) ?: return@runCatching false
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }.getOrDefault(false)

    fun shouldPreferWebVpnForInteractiveLogin(isReauth: Boolean = false): Boolean {
        val s = settingsStore.settings.value
        return when (s.networkAccessMode) {
            AppSettings.ACCESS_MODE_WEBVPN -> true
            AppSettings.ACCESS_MODE_DIRECT -> false
            else -> isCellularOnlyNetwork() || (isReauth && s.isActiveChannelWebVpn)
        }
    }

    private fun resolveLoginChannelOrder(existingForm: CasLoginFormState?): List<Boolean> {
        val s = settingsStore.settings.value
        return when (s.networkAccessMode) {
            AppSettings.ACCESS_MODE_DIRECT -> listOf(false)
            AppSettings.ACCESS_MODE_WEBVPN -> listOf(true)
            else -> {
                val firstWebVpn = existingForm?.viaWebVpn
                    ?: (isCellularOnlyNetwork() || s.isActiveChannelWebVpn)
                listOf(firstWebVpn, !firstWebVpn)
            }
        }
    }

    private fun resolvePreferredJwBaseUrl(): String {
        val s = settingsStore.settings.value
        val webVpnBase = if (s.isActiveChannelWebVpn) {
            s.activeJwBaseUrl
        } else {
            WengineWebVpnCodec.PROXIED_JW_HTTPS_BASE
        }
        return when (s.networkAccessMode) {
            AppSettings.ACCESS_MODE_DIRECT -> GdouJwApiService.BASE_URL
            AppSettings.ACCESS_MODE_WEBVPN -> webVpnBase
            else -> {
                if (isCellularOnlyNetwork()) webVpnBase else s.activeJwBaseUrl.ifBlank { GdouJwApiService.BASE_URL }
            }
        }
    }

    suspend fun prepareCasLogin(useWebVpn: Boolean = shouldPreferWebVpnForInteractiveLogin()): Result<CasLoginFormState> =
        authClient.prepareLoginPage(useWebVpn = useWebVpn)

    suspend fun checkNeedCaptcha(
        username: String,
        useWebVpn: Boolean = shouldPreferWebVpnForInteractiveLogin(),
        formState: CasLoginFormState? = null
    ): Boolean = authClient.checkNeedCaptcha(
        username = username,
        useWebVpn = formState?.viaWebVpn ?: useWebVpn,
        casBaseUrlOverride = formState?.casBaseUrl,
        refererOverride = formState?.loginPageUrl
    )

    suspend fun fetchCaptchaImage(
        useWebVpn: Boolean = shouldPreferWebVpnForInteractiveLogin(),
        formState: CasLoginFormState? = null
    ): Result<ByteArray> = authClient.fetchCaptchaImage(
        useWebVpn = formState?.viaWebVpn ?: useWebVpn,
        casBaseUrlOverride = formState?.casBaseUrl,
        refererOverride = formState?.loginPageUrl
    )

    suspend fun loginWithCredentials(
        username: String,
        password: String,
        captcha: String,
        rememberPassword: Boolean,
        existingForm: CasLoginFormState?
    ): CasLoginResult {
        val channels = resolveLoginChannelOrder(existingForm)
        var lastFailure: CasLoginResult.Failure? = null

        for ((index, useWebVpn) in channels.withIndex()) {
            val isFallbackAttempt = index > 0
            val formForAttempt = if (!isFallbackAttempt && existingForm?.viaWebVpn == useWebVpn) {
                existingForm
            } else {
                null
            }
            val captchaForAttempt = if (isFallbackAttempt) "" else captcha

            runCatching {
                Log.d("GdouAuth", "loginWithCredentials attempt #${index + 1} useWebVpn=$useWebVpn fallback=$isFallbackAttempt")
            }

            val result = authClient.login(
                username = username,
                password = password,
                captcha = captchaForAttempt,
                existingForm = formForAttempt,
                clearOldCookies = formForAttempt == null,
                useWebVpn = useWebVpn
            )

            when (result) {
                is CasLoginResult.Success -> {
                    val outcome = refreshAllDataInternal(
                        triggerType = "LOGIN",
                        autoDetectCurrentTerm = true,
                        allowPendingLogin = true,
                        pendingUsername = username.trim(),
                        overrideJwBaseUrl = result.jwBaseUrl
                    )
                    when (outcome) {
                        is RefreshOutcome.Success -> {
                            settingsStore.updateActiveJwBaseUrl(result.jwBaseUrl)
                            credentialStore.saveCredentials(username, password, rememberPassword)
                            return result
                        }
                        is RefreshOutcome.Failure -> {
                            if (outcome.requiresRelogin) {
                                cookieJar.clearSessionCookies(preserveMfaFingerprint = true)
                            }
                            lastFailure = CasLoginResult.Failure(
                                message = outcome.message,
                                isNetworkError = outcome.isNetworkError
                            )
                            if (outcome.isNetworkError && index + 1 < channels.size) {
                                continue
                            }
                            return lastFailure
                        }
                    }
                }

                is CasLoginResult.Failure -> {
                    lastFailure = result
                    // In AUTO mode, automatically fall back to the alternate channel (e.g. Direct -> WebVPN)
                    // ONLY when the failure is a network/SSL connectivity error (never on wrong password).
                    if (result.isNetworkError && index + 1 < channels.size) {
                        continue
                    }
                    return result
                }

                is CasLoginResult.CaptchaRequired,
                is CasLoginResult.MfaRequired -> {
                    return result
                }
            }
        }
        return lastFailure ?: CasLoginResult.Failure("登录失败，请检查网络连接后重试", isNetworkError = true)
    }

    fun exportCookiesForWebView(): List<Pair<String, String>> =
        cookieJar.exportForWebView("gdou.edu.cn")

    suspend fun completeWebViewLogin(
        jwCookieHeader: String?,
        authRootCookieHeader: String?,
        authPathCookieHeader: String? = null,
        ssoTicketUrl: String? = null,
        webvpnCookieHeader: String? = null,
        viaWebVpn: Boolean = false,
        resolvedJwBaseUrl: String? = null,
        capturedUsername: String = "",
        capturedPassword: String = "",
        rememberPassword: Boolean = true
    ): RefreshOutcome {
        val wasAlreadyLoggedIn = credentialStore.sessionState.value.isLoggedIn
        // Clear any leftover OkHttp session cookies so fresh WebView cookies never collide with stale ones
        cookieJar.clearSessionCookies(preserveMfaFingerprint = true)
        cookieJar.importWebViewCookieHeader(GdouCasAuthClient.JW_BASE_URL, jwCookieHeader, "/")
        cookieJar.importWebViewCookieHeader("https://authserver.gdou.edu.cn", authRootCookieHeader, "/")
        cookieJar.importWebViewCookieHeader(
            hostUrl = "https://authserver.gdou.edu.cn",
            cookieHeader = authPathCookieHeader,
            pathOverride = "/authserver",
            skipExactPairs = parseCookiePairs(authRootCookieHeader)
        )
        cookieJar.importWebViewCookieHeader(WengineWebVpnCodec.WEBVPN_BASE_URL, webvpnCookieHeader, "/")

        var targetJwBaseUrl = when {
            !resolvedJwBaseUrl.isNullOrBlank() -> resolvedJwBaseUrl
            viaWebVpn -> WengineWebVpnCodec.PROXIED_JW_HTTPS_BASE
            else -> GdouJwApiService.BASE_URL
        }

        if (viaWebVpn) {
            if (!ssoTicketUrl.isNullOrBlank()) {
                val exchangeRes = authClient.exchangeSsoTicket(ssoTicketUrl)
                exchangeRes.getOrNull()?.let { landed ->
                    WengineWebVpnCodec.extractJwBaseUrl(landed)?.let { targetJwBaseUrl = it }
                }
            } else if (resolvedJwBaseUrl.isNullOrBlank()) {
                // Captured on WebVPN portal right after CAS/WeCom auth: trigger JW SSO via WebVPN in OkHttp
                when (val jwEnter = authClient.enterJwViaWebVpn()) {
                    is CasLoginResult.Success -> {
                        targetJwBaseUrl = jwEnter.jwBaseUrl
                    }
                    is CasLoginResult.MfaRequired -> {
                        if (!wasAlreadyLoggedIn) {
                            cookieJar.clearSessionCookies(preserveMfaFingerprint = true)
                        }
                        return RefreshOutcome.Failure(jwEnter.message, requiresRelogin = true)
                    }
                    is CasLoginResult.Failure -> {
                        if (!wasAlreadyLoggedIn) {
                            cookieJar.clearSessionCookies(preserveMfaFingerprint = true)
                        }
                        return RefreshOutcome.Failure(
                            message = jwEnter.message,
                            requiresRelogin = true,
                            isNetworkError = jwEnter.isNetworkError
                        )
                    }
                    is CasLoginResult.CaptchaRequired -> {
                        return RefreshOutcome.Failure(jwEnter.message, requiresRelogin = true)
                    }
                }
            }
        } else if (!ssoTicketUrl.isNullOrBlank()) {
            val exchangeRes = authClient.exchangeSsoTicket(ssoTicketUrl)
            if (exchangeRes.isFailure && jwCookieHeader.isNullOrBlank()) {
                val err = exchangeRes.exceptionOrNull()
                val target = GdouHttpClientFactory.lastTargetHint()
                val targetSuffix = if (target.isNotBlank()) " @ $target" else ""
                val errDetail = if (err != null) {
                    "${err.message ?: "连接异常"}（${err.javaClass.simpleName}$targetSuffix）"
                } else {
                    "请检查网络后重试"
                }
                val msg = "校园直连换票失败：$errDetail；如当前使用手机流量或校外网络，请切换为「校外 WebVPN」通道登录"
                if (!wasAlreadyLoggedIn) {
                    cookieJar.clearSessionCookies(preserveMfaFingerprint = true)
                }
                return RefreshOutcome.Failure(msg, requiresRelogin = true, isNetworkError = err is IOException)
            }
        }

        val outcome = refreshAllDataInternal(
            triggerType = "LOGIN",
            autoDetectCurrentTerm = true,
            allowPendingLogin = true,
            pendingUsername = capturedUsername.trim().ifBlank { credentialStore.getUsername() },
            overrideJwBaseUrl = targetJwBaseUrl
        )
        when (outcome) {
            is RefreshOutcome.Success -> {
                settingsStore.updateActiveJwBaseUrl(targetJwBaseUrl)
                val detectedStudentId = database.profileDao().getProfileOnce()?.studentId.orEmpty()
                val usernameHint = detectedStudentId
                    .ifBlank { capturedUsername.trim() }
                    .ifBlank { credentialStore.getUsername() }
                credentialStore.markWebLoginSuccess(
                    usernameHint = usernameHint,
                    passwordToSave = capturedPassword,
                    rememberPassword = rememberPassword
                )
            }
            is RefreshOutcome.Failure -> {
                if (!wasAlreadyLoggedIn && outcome.requiresRelogin) {
                    cookieJar.clearSessionCookies(preserveMfaFingerprint = true)
                }
            }
        }
        return outcome
    }

    private fun parseCookiePairs(cookieHeader: String?): Set<Pair<String, String>> {
        if (cookieHeader.isNullOrBlank()) return emptySet()
        return cookieHeader.split(";").mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx <= 0) null
            else pair.substring(0, idx).trim() to pair.substring(idx + 1).trim()
        }.filter { it.first.isNotEmpty() }.toSet()
    }

    suspend fun startDemoMode(): RefreshOutcome {
        demoRevisionCounter = 0
        credentialStore.markDemoModeLoggedIn("202411701208")
        return refreshAllData(triggerType = "LOGIN", autoDetectCurrentTerm = true)
    }

    /**
     * Refreshes all student information from JW, computes diffs against cached Room records,
     * and atomically replaces old local data with the fresh data.
     */
    suspend fun refreshAllData(
        triggerType: String = "MANUAL",
        overrideXnm: String? = null,
        overrideXqm: String? = null,
        autoDetectCurrentTerm: Boolean = false,
        notifyIfChanged: Boolean = false
    ): RefreshOutcome = refreshAllDataInternal(
        triggerType = triggerType,
        overrideXnm = overrideXnm,
        overrideXqm = overrideXqm,
        autoDetectCurrentTerm = autoDetectCurrentTerm,
        notifyIfChanged = notifyIfChanged,
        allowPendingLogin = false,
        pendingUsername = "",
        overrideJwBaseUrl = null
    )

    private suspend fun refreshAllDataInternal(
        triggerType: String,
        overrideXnm: String? = null,
        overrideXqm: String? = null,
        autoDetectCurrentTerm: Boolean = false,
        notifyIfChanged: Boolean = false,
        allowPendingLogin: Boolean = false,
        pendingUsername: String = "",
        overrideJwBaseUrl: String? = null
    ): RefreshOutcome = syncMutex.withLock {
        val session = credentialStore.sessionState.value
        if (!session.isLoggedIn && !allowPendingLogin) {
            return RefreshOutcome.Failure("尚未登录教务系统", requiresRelogin = true)
        }

        _isSyncing.value = true
        try {
            val settings = settingsStore.settings.value
            val targetXnm = overrideXnm ?: settings.selectedXnm
            val targetXqm = overrideXqm ?: settings.selectedXqm

            val bundle: RemoteStudentBundle = if (session.isDemoMode && !allowPendingLogin) {
                val rev = if (triggerType == "LOGIN") 0 else ++demoRevisionCounter
                DemoDataGenerator.buildBundle(rev)
            } else if (allowPendingLogin) {
                val baseUrl = overrideJwBaseUrl ?: resolvePreferredJwBaseUrl()
                jwApiService.fetchAllStudentData(
                    requestedXnm = targetXnm,
                    requestedXqm = targetXqm,
                    fallbackStudentId = pendingUsername.ifBlank { credentialStore.getUsername() },
                    autoDetectCurrentTerm = autoDetectCurrentTerm,
                    baseUrl = baseUrl
                )
            } else {
                fetchRemoteWithAutoRelogin(
                    xnm = targetXnm,
                    xqm = targetXqm,
                    autoDetectCurrentTerm = autoDetectCurrentTerm
                )
            }

            if (bundle.termMetadata.availableTerms.isNotEmpty()) {
                settingsStore.updateAvailableTerms(bundle.termMetadata.availableTerms)
            }
            if (autoDetectCurrentTerm || overrideXnm != null || overrideXqm != null) {
                settingsStore.updateSelectedTerm(bundle.effectiveXnm, bundle.effectiveXqm)
            }

            // Read existing local cache for diff comparison (only synced exams so custom exams never trigger false diffs)
            val oldProfile = database.profileDao().getProfileOnce()
            val oldCourses = database.courseDao().getCoursesForTermOnce(bundle.effectiveXnm, bundle.effectiveXqm)
            val oldExams = database.examDao().getSyncedExamsForTermOnce(bundle.effectiveXnm, bundle.effectiveXqm)
            val oldGrades = database.gradeDao().getAllGradesOnce()

            val diff = DataDiffEngine.computeDiff(
                oldProfile = oldProfile,
                newProfile = bundle.profile,
                oldCourses = oldCourses,
                newCourses = bundle.courses,
                oldExams = oldExams,
                newExams = bundle.exams,
                oldGrades = oldGrades,
                newGrades = bundle.grades
            )

            val oldGradeByKey = oldGrades.associateBy { it.diffKey() }
            val mergedGrades = bundle.grades.map { fresh ->
                if (fresh.breakdownJson.isNotBlank()) {
                    fresh
                } else {
                    val prev = oldGradeByKey[fresh.diffKey()]
                    if (prev != null && prev.diffSignature() == fresh.diffSignature() && prev.breakdownJson.isNotBlank()) {
                        fresh.copy(breakdownJson = prev.breakdownJson)
                    } else {
                        fresh
                    }
                }
            }

            val now = System.currentTimeMillis()
            // Atomic full replacement: new data completely replaces old local data in one transaction
            database.withTransaction {
                database.profileDao().replaceProfile(bundle.profile)
                database.courseDao().replaceCoursesForTerm(
                    bundle.effectiveXnm,
                    bundle.effectiveXqm,
                    bundle.courses
                )
                database.examDao().replaceExamsForTerm(
                    bundle.effectiveXnm,
                    bundle.effectiveXqm,
                    bundle.exams
                )
                database.gradeDao().replaceAllGrades(mergedGrades)
                database.syncLogDao().insert(
                    SyncLogEntity(
                        timestamp = now,
                        triggerType = triggerType,
                        success = true,
                        hasChanges = diff.hasChanges,
                        summary = diff.summary,
                        details = diff.details.joinToString("\n")
                    )
                )
                database.syncLogDao().trimOldLogs()
            }

            if (!allowPendingLogin && bundle.profile.studentId.isNotBlank() && credentialStore.getUsername().isBlank()) {
                credentialStore.markWebLoginSuccess(bundle.profile.studentId)
            }

            val channelTag = if (settingsStore.settings.value.isActiveChannelWebVpn) "WebVPN" else "校园直连"
            settingsStore.recordSyncMeta(
                timestamp = now,
                status = if (diff.hasChanges) "已更新并替换本地数据（$channelTag）" else "同步成功（无变动 · $channelTag）",
                changeSummary = diff.summary
            )

            if (notifyIfChanged && diff.hasChanges && settingsStore.settings.value.notifyOnChange && triggerType != "LOGIN") {
                SyncNotificationHelper.notifyChanges(appContext, diff)
            }

            onScheduleDataChanged()
            RefreshOutcome.Success(diff)
        } catch (expired: SessionExpiredException) {
            val msg = expired.message ?: "登录会话已过期，请重新登录"
            recordFailureLog(triggerType, msg)
            RefreshOutcome.Failure(msg, requiresRelogin = true)
        } catch (io: IOException) {
            val msg = io.message?.takeIf { it.isNotBlank() } ?: "网络连接失败，请检查网络或切换校外 WebVPN 通道"
            recordFailureLog(triggerType, msg)
            RefreshOutcome.Failure(msg, requiresRelogin = false, isNetworkError = true)
        } catch (e: Exception) {
            val msg = e.message?.takeIf { it.isNotBlank() } ?: "同步失败，请检查网络连接"
            recordFailureLog(triggerType, msg)
            RefreshOutcome.Failure(msg, requiresRelogin = false, isNetworkError = false)
        } finally {
            _isSyncing.value = false
        }
    }

    /**
     * Fetches and caches the detailed score breakdown (平时/实验/期中/期末/总评) for a single course grade.
     */
    suspend fun fetchGradeBreakdown(
        grade: GradeEntity,
        forceRefresh: Boolean = false
    ): Result<List<GradeScoreComponent>> {
        if (!forceRefresh && grade.breakdownJson.isNotBlank()) {
            val cached = GdouParsers.decodeBreakdown(grade.breakdownJson)
            if (cached.isNotEmpty()) return Result.success(cached)
        }

        val session = credentialStore.sessionState.value
        if (!session.isLoggedIn) {
            return Result.failure(SessionExpiredException("尚未登录教务系统"))
        }
        if (session.isDemoMode) {
            return Result.success(GdouParsers.decodeBreakdown(grade.breakdownJson))
        }

        var effectiveGrade = grade
        if (effectiveGrade.jxbId.isBlank()) {
            when (val refreshRes = refreshAllData(triggerType = "MANUAL")) {
                is RefreshOutcome.Failure -> {
                    val ex = if (refreshRes.requiresRelogin) {
                        SessionExpiredException(refreshRes.message)
                    } else {
                        IllegalStateException(refreshRes.message)
                    }
                    return Result.failure(ex)
                }
                is RefreshOutcome.Success -> {
                    val latestGrades = database.gradeDao().getAllGradesOnce()
                    effectiveGrade = latestGrades.find { it.diffKey() == grade.diffKey() }
                        ?: latestGrades.find {
                            it.xnm == grade.xnm && it.xqm == grade.xqm && it.courseName == grade.courseName
                        }
                        ?: effectiveGrade
                    if (!forceRefresh && effectiveGrade.breakdownJson.isNotBlank()) {
                        val inline = GdouParsers.decodeBreakdown(effectiveGrade.breakdownJson)
                        if (inline.isNotEmpty()) return Result.success(inline)
                    }
                }
            }
        }

        return try {
            val components = executeWithAutoRelogin { studentId, baseUrl ->
                jwApiService.fetchGradeBreakdown(effectiveGrade, studentId, baseUrl)
            }
            if (components.isNotEmpty()) {
                val targetId = database.gradeDao().getAllGradesOnce()
                    .find { it.diffKey() == effectiveGrade.diffKey() }?.id
                    ?: effectiveGrade.id
                if (targetId > 0L) {
                    database.gradeDao().updateBreakdown(targetId, GdouParsers.encodeBreakdown(components))
                }
            }
            Result.success(components)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private suspend fun fetchRemoteWithAutoRelogin(
        xnm: String,
        xqm: String,
        autoDetectCurrentTerm: Boolean
    ): RemoteStudentBundle = executeWithAutoRelogin { studentId, baseUrl ->
        jwApiService.fetchAllStudentData(
            requestedXnm = xnm,
            requestedXqm = xqm,
            fallbackStudentId = studentId,
            autoDetectCurrentTerm = autoDetectCurrentTerm,
            baseUrl = baseUrl
        )
    }

    private suspend fun <T> executeWithAutoRelogin(
        block: suspend (studentId: String, jwBaseUrl: String) -> T
    ): T {
        val studentId = credentialStore.getUsername()
        val initialBaseUrl = resolvePreferredJwBaseUrl()
        val initialIsWebVpn = WengineWebVpnCodec.isWebVpnUrl(initialBaseUrl)
        val accessMode = settingsStore.settings.value.networkAccessMode

        try {
            val result = block(studentId, initialBaseUrl)
            if (settingsStore.settings.value.activeJwBaseUrl != initialBaseUrl) {
                settingsStore.updateActiveJwBaseUrl(initialBaseUrl)
            }
            return result
        } catch (io: IOException) {
            if (accessMode == AppSettings.ACCESS_MODE_AUTO) {
                val savedPwd = credentialStore.getSavedPassword()
                if (!initialIsWebVpn) {
                    // Direct failed (e.g. cellular / off-campus Wi-Fi): try active WebVPN ticket, then auto-relogin via WebVPN
                    if (cookieJar.hasCookieForHost(WengineWebVpnCodec.WEBVPN_HOST)) {
                        val enterRes = authClient.enterJwViaWebVpn()
                        if (enterRes is CasLoginResult.Success) {
                            try {
                                settingsStore.updateActiveJwBaseUrl(enterRes.jwBaseUrl)
                                return block(studentId, enterRes.jwBaseUrl)
                            } catch (_: SessionExpiredException) {
                                // Fall through to silent credential re-login below
                            }
                        }
                    }
                    if (studentId.isNotBlank() && savedPwd.isNotBlank()) {
                        val relogin = reloginWithChannels(studentId, savedPwd, listOf(true))
                        settingsStore.updateActiveJwBaseUrl(relogin.jwBaseUrl)
                        return block(studentId, relogin.jwBaseUrl)
                    }
                    throw SessionExpiredException("校园直连不可用（可能处于流量/校外网络），请保存账号密码或使用校外 WebVPN 登录")
                } else {
                    // WebVPN encountered network error: try Direct campus channel before giving up
                    try {
                        val directRes = block(studentId, GdouJwApiService.BASE_URL)
                        settingsStore.updateActiveJwBaseUrl(GdouJwApiService.BASE_URL)
                        return directRes
                    } catch (_: Exception) {
                        if (studentId.isNotBlank() && savedPwd.isNotBlank()) {
                            val relogin = reloginWithChannels(studentId, savedPwd, listOf(false, true))
                            settingsStore.updateActiveJwBaseUrl(relogin.jwBaseUrl)
                            return block(studentId, relogin.jwBaseUrl)
                        }
                    }
                }
            }
            throw io
        } catch (expired: SessionExpiredException) {
            // If WebVPN cookie exists and we just switched channel without JW JSESSIONID, try quick JW SSO first
            if (initialIsWebVpn && cookieJar.hasCookieForHost(WengineWebVpnCodec.WEBVPN_HOST)) {
                val quickEnter = authClient.enterJwViaWebVpn()
                if (quickEnter is CasLoginResult.Success) {
                    try {
                        settingsStore.updateActiveJwBaseUrl(quickEnter.jwBaseUrl)
                        return block(studentId, quickEnter.jwBaseUrl)
                    } catch (_: SessionExpiredException) {
                        // Ticket expired too; fall through to silent credential re-login
                    }
                }
            }

            // Attempt seamless background CAS re-login using locally encrypted password if available
            val savedPwd = credentialStore.getSavedPassword()
            if (studentId.isBlank() || savedPwd.isBlank()) {
                val hint = if (initialIsWebVpn) {
                    "校外 WebVPN 登录态已失效，请在「我的」保存账号密码以启用自动登录与同步"
                } else {
                    "登录态已失效，请在「我的」保存账号密码以启用自动登录与同步"
                }
                throw SessionExpiredException(hint)
            }

            val channels = resolveLoginChannelOrder(existingForm = null)
            val relogin = reloginWithChannels(studentId, savedPwd, channels)
            settingsStore.updateActiveJwBaseUrl(relogin.jwBaseUrl)
            return block(studentId, relogin.jwBaseUrl)
        }
    }

    private suspend fun reloginWithChannels(
        username: String,
        password: String,
        channels: List<Boolean>
    ): CasLoginResult.Success {
        var lastError = "自动重登失败"
        for ((index, useWebVpn) in channels.withIndex()) {
            when (val relogin = authClient.login(
                username = username,
                password = password,
                captcha = "",
                existingForm = null,
                clearOldCookies = true,
                useWebVpn = useWebVpn
            )) {
                is CasLoginResult.Success -> return relogin
                is CasLoginResult.CaptchaRequired -> {
                    throw SessionExpiredException("教务系统要求输入验证码，请打开应用手动验证登录")
                }
                is CasLoginResult.MfaRequired -> {
                    throw SessionExpiredException("教务系统要求多因子认证，请打开应用使用网页认证")
                }
                is CasLoginResult.Failure -> {
                    lastError = "自动重登失败：${relogin.message}"
                    if (relogin.isNetworkError && index + 1 < channels.size) {
                        continue
                    }
                    throw SessionExpiredException(lastError)
                }
            }
        }
        throw SessionExpiredException(lastError)
    }

    private suspend fun recordFailureLog(triggerType: String, message: String) {
        val now = System.currentTimeMillis()
        runCatching {
            database.syncLogDao().insert(
                SyncLogEntity(
                    timestamp = now,
                    triggerType = triggerType,
                    success = false,
                    hasChanges = false,
                    summary = "同步失败",
                    details = message
                )
            )
            database.syncLogDao().trimOldLogs()
            settingsStore.recordSyncMeta(
                timestamp = settingsStore.settings.value.lastSyncTimestamp,
                status = "上次同步失败：$message",
                changeSummary = settingsStore.settings.value.lastChangeSummary
            )
        }
    }

    suspend fun saveCustomExam(exam: ExamEntity): Long =
        database.examDao().insert(exam.copy(isCustom = true)).also { onScheduleDataChanged() }

    suspend fun deleteCustomExam(examId: Long) {
        database.examDao().deleteById(examId)
        onScheduleDataChanged()
    }

    suspend fun saveCustomEvent(event: CustomScheduleEventEntity): Long =
        database.customEventDao().insert(event).also { onScheduleDataChanged() }

    suspend fun deleteCustomEvent(eventId: Long) {
        database.customEventDao().deleteById(eventId)
        onScheduleDataChanged()
    }

    suspend fun clearLocalCacheOnly(clearCustomData: Boolean = false) {
        syncMutex.withLock {
            database.withTransaction {
                database.profileDao().deleteAll()
                database.courseDao().deleteAll()
                if (clearCustomData) {
                    database.examDao().deleteAll()
                    database.customEventDao().deleteAll()
                } else {
                    database.examDao().deleteAllSynced()
                }
                database.gradeDao().deleteAll()
                database.syncLogDao().deleteAll()
            }
            settingsStore.resetSyncMeta()
        }
    }

    suspend fun logout() {
        val wasDemo = credentialStore.sessionState.value.isDemoMode
        val oldCookies = if (!wasDemo) cookieJar.snapshotAll() else emptyList()
        clearLocalCacheOnly(clearCustomData = true)
        settingsStore.updateActiveJwBaseUrl(AppSettings.DIRECT_JW_BASE_URL)
        cookieJar.clearAll()
        clearWebViewCookiesAndStorage()
        credentialStore.clearSession(keepUsername = !wasDemo)
        onLoggedOut()
        if (oldCookies.isNotEmpty()) {
            // Invalidate old CAS/JW/WebVPN server session asynchronously using the frozen cookie snapshot
            // so logout UI is instant and never blocks or mutates cookies of a subsequent login.
            backgroundScope.launch {
                withTimeoutOrNull(3_000L) {
                    authClient.serverLogout(oldCookies)
                }
            }
        }
    }

    private suspend fun clearWebViewCookiesAndStorage() {
        withTimeoutOrNull(3_000L) {
            withContext(Dispatchers.Main.immediate) {
                runCatching {
                    val cm = CookieManager.getInstance()
                    suspendCancellableCoroutine<Unit> { cont ->
                        cm.removeAllCookies {
                            runCatching { cm.flush() }
                            if (cont.isActive) cont.resume(Unit)
                        }
                    }
                }
                runCatching {
                    WebStorage.getInstance().deleteAllData()
                }
            }
        }
    }
}
