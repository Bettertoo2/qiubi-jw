package cn.gdou.edu.timetable.ui.profile

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Alarm
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import cn.gdou.edu.timetable.data.local.AppSettings
import cn.gdou.edu.timetable.domain.LiveIslandEventKind
import cn.gdou.edu.timetable.domain.LiveIslandPhase
import cn.gdou.edu.timetable.worker.LiveIslandNotificationManager
import kotlin.math.roundToInt

private enum class LeadTimeEditTarget {
    COURSE,
    EXAM
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LiveIslandSettingsCard(
    settings: AppSettings,
    isPreviewActive: Boolean,
    onSetLiveIslandEnabled: (Boolean) -> Unit,
    onSetCourseEnabled: (Boolean) -> Unit,
    onSetExamEnabled: (Boolean) -> Unit,
    onSetEventEnabled: (Boolean) -> Unit,
    onSetCourseLeadMinutes: (Int) -> Unit,
    onSetExamLeadMinutes: (Int) -> Unit,
    onSetOverlayEnabled: (Boolean) -> Unit = {},
    onSetOverlayYOffsetDp: (Int) -> Unit = {},
    onPreviewLiveIsland: (LiveIslandEventKind, LiveIslandPhase) -> Unit,
    onDismissPreview: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var capability by remember { mutableStateOf(LiveIslandNotificationManager.inspectCapabilities(context)) }
    var editingLeadTarget by remember { mutableStateOf<LeadTimeEditTarget?>(null) }
    var pendingPreviewAction by remember { mutableStateOf<Pair<LiveIslandEventKind, LiveIslandPhase>?>(null) }

    // Automatically refresh permission / promoted-notification status when user returns from system settings
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                capability = LiveIslandNotificationManager.inspectCapabilities(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val notificationPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        capability = LiveIslandNotificationManager.inspectCapabilities(context)
        val pendingPreview = pendingPreviewAction
        pendingPreviewAction = null
        if (pendingPreview != null) {
            if (granted) {
                onPreviewLiveIsland(pendingPreview.first, pendingPreview.second)
            }
        } else {
            onSetLiveIslandEnabled(granted)
        }
    }

    fun ensurePermissionThenPreview(kind: LiveIslandEventKind, phase: LiveIslandPhase) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !LiveIslandNotificationManager.hasNotificationPermission(context)
        ) {
            pendingPreviewAction = kind to phase
            notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            onPreviewLiveIsland(kind, phase)
        }
    }

    val (badgeText, badgeBg, badgeFg) = when {
        !settings.liveIslandEnabled -> Triple(
            "已关闭",
            MaterialTheme.colorScheme.surfaceContainerHigh,
            MaterialTheme.colorScheme.onSurfaceVariant
        )
        settings.liveIslandOverlayEnabled && capability.canDrawOverlays -> Triple(
            "悬浮灵动岛已就绪",
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer
        )
        !capability.hasNotificationPermission -> Triple(
            "需开启通知权限",
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer
        )
        capability.hyperOs.isXiaomiHyperOs && capability.hyperOs.canShowFocus -> Triple(
            "超级岛已就绪",
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer
        )
        capability.hyperOs.isXiaomiHyperOs -> Triple(
            "推荐开启悬浮胶囊",
            MaterialTheme.colorScheme.tertiaryContainer,
            MaterialTheme.colorScheme.onTertiaryContainer
        )
        capability.supportsNativeLiveUpdates && capability.canPostPromotedNotifications -> Triple(
            "原生实况岛就绪",
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer
        )
        capability.supportsNativeLiveUpdates && !capability.canPostPromotedNotifications -> Triple(
            "需开启实况权限",
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer
        )
        else -> Triple(
            "锁屏倒计时模式",
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer
        )
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLowest
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.AutoAwesome,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "实况灵动岛提醒",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Surface(
                    onClick = {
                        if (capability.supportsNativeLiveUpdates && !capability.canPostPromotedNotifications) {
                            LiveIslandNotificationManager.openPromotedNotificationSettings(context)
                        }
                    },
                    color = badgeBg,
                    shape = RoundedCornerShape(999.dp)
                ) {
                    Text(
                        text = badgeText,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = badgeFg,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                    )
                }
            }

            // Device capability & permission guide banner
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val statusDesc = when {
                        settings.liveIslandOverlayEnabled && capability.canDrawOverlays ->
                            "已开启「顶部挖孔悬浮灵动胶囊」：不受国行系统白名单限制，课前/考前将在顶部摄像头挖孔处弹出实时倒计时胶囊，点击展开详情、上滑关闭。"
                        capability.hyperOs.isXiaomiHyperOs && capability.hyperOs.canShowFocus ->
                            "已检测到小米 HyperOS（${capability.hyperOs.hyperOsVersion}）且已获焦点/超级岛授权，已启用小米超级岛协议（param_island）与高优先级实时倒计时通道。"
                        capability.hyperOs.isXiaomiHyperOs ->
                            "检测到小米 HyperOS（${capability.hyperOs.hyperOsVersion}，Android ${Build.VERSION.RELEASE}）：系统焦点白名单未向本地应用开放，建议开启下方「顶部挖孔悬浮灵动胶囊」直接体验挖孔灵动岛！"
                        capability.supportsNativeLiveUpdates && capability.canPostPromotedNotifications && capability.hasNotificationPermission ->
                            "已适配 Android 16 原生实况通知（流体云 / 超级岛 / 原子岛 / 锁屏胶囊），课前、考前将自动上岛展示实时倒计时与进度条。"
                        capability.supportsNativeLiveUpdates ->
                            "当前系统支持 Android 16 原生灵动岛，请开启系统「实时动态 / 实况通知」权限，或启用下方「顶部挖孔悬浮灵动胶囊」。"
                        else ->
                            "当前系统为 Android ${Build.VERSION.RELEASE}，支持锁屏置顶倒计时卡片，也可开启下方「顶部挖孔悬浮灵动胶囊」在挖孔处展示。"
                    }
                    Text(
                        text = statusDesc,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    if (capability.hyperOs.isXiaomiHyperOs) {
                        val promotedText = if (!capability.supportsNativeLiveUpdates) {
                            "系统 < Android 16"
                        } else if (capability.canPostPromotedNotifications) {
                            "已开启"
                        } else {
                            "未开启"
                        }
                        val focusText = if (capability.hyperOs.canShowFocus) "已授权" else "未授权"
                        val islandFeatureText = if (capability.hyperOs.supportsIslandFeature) "支持" else "未检测到"
                        Text(
                            text = "诊断：超级岛特性 $islandFeatureText · 焦点权限(canShowFocus) $focusText · A16实况权限 $promotedText",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }

                    val needNotif = !capability.hasNotificationPermission
                    val needPromoted = capability.supportsNativeLiveUpdates && !capability.canPostPromotedNotifications
                    val needExact = !capability.canScheduleExactAlarms
                    val showHyperOsNotifBtn = capability.hyperOs.isXiaomiHyperOs && !capability.hyperOs.canShowFocus

                    if (needNotif || needPromoted || needExact || showHyperOsNotifBtn) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            if (needNotif) {
                                Button(
                                    onClick = {
                                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                            notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                        } else {
                                            LiveIslandNotificationManager.openPromotedNotificationSettings(context)
                                        }
                                    },
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    Icon(Icons.Outlined.NotificationsActive, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("开启通知权限")
                                }
                            }
                            if (needPromoted) {
                                Button(
                                    onClick = { LiveIslandNotificationManager.openPromotedNotificationSettings(context) },
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("开启系统实况权限")
                                }
                            }
                            if (showHyperOsNotifBtn) {
                                OutlinedButton(
                                    onClick = { LiveIslandNotificationManager.openAppNotificationSettings(context) },
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("通知与悬浮管理")
                                }
                            }
                            if (needExact) {
                                OutlinedButton(
                                    onClick = { LiveIslandNotificationManager.openExactAlarmSettings(context) },
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    Icon(Icons.Outlined.Alarm, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("允许准点定时")
                                }
                            }
                        }
                    }
                }
            }

            // Master switch
            LiveIslandToggleRow(
                title = "开启实况灵动岛提醒",
                subtitle = "上课、考试与日程开始前自动上岛，结束后自动收起",
                checked = settings.liveIslandEnabled,
                onCheckedChange = { wantEnable ->
                    if (wantEnable && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        !LiveIslandNotificationManager.hasNotificationPermission(context)
                    ) {
                        pendingPreviewAction = null
                        notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        onSetLiveIslandEnabled(wantEnable)
                    }
                }
            )

            if (settings.liveIslandEnabled) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                // Optional Punch-Hole Floating Dynamic Island Capsule (works on ALL ROMs including CN HyperOS!)
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        LiveIslandToggleRow(
                            title = "顶部挖孔悬浮灵动胶囊",
                            subtitle = "贴合摄像头挖孔绘制实时倒计时胶囊，点击展开大岛、上滑收起（无视厂商白名单）",
                            checked = settings.liveIslandOverlayEnabled && capability.canDrawOverlays,
                            onCheckedChange = { wantEnable ->
                                if (wantEnable && !LiveIslandNotificationManager.hasOverlayPermission(context)) {
                                    onSetOverlayEnabled(true)
                                    LiveIslandNotificationManager.openOverlayPermissionSettings(context)
                                } else {
                                    onSetOverlayEnabled(wantEnable)
                                }
                            }
                        )

                        if (!capability.canDrawOverlays) {
                            Button(
                                onClick = {
                                    onSetOverlayEnabled(true)
                                    LiveIslandNotificationManager.openOverlayPermissionSettings(context)
                                },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Icon(Icons.Outlined.Layers, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("授予「显示在其他应用上层」悬浮窗权限")
                            }
                        } else if (settings.liveIslandOverlayEnabled) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "挖孔纵向位置微调",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = "${if (settings.liveIslandOverlayYOffsetDp > 0) "+" else ""}${settings.liveIslandOverlayYOffsetDp} dp",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    if (settings.liveIslandOverlayYOffsetDp != 0) {
                                        TextButton(onClick = { onSetOverlayYOffsetDp(0) }) {
                                            Text("归零")
                                        }
                                    }
                                }
                            }
                            Slider(
                                value = settings.liveIslandOverlayYOffsetDp.toFloat(),
                                onValueChange = { raw ->
                                    val snapped = raw.roundToInt().coerceIn(
                                        AppSettings.MIN_OVERLAY_Y_OFFSET_DP,
                                        AppSettings.MAX_OVERLAY_Y_OFFSET_DP
                                    )
                                    if (snapped != settings.liveIslandOverlayYOffsetDp) {
                                        onSetOverlayYOffsetDp(snapped)
                                    }
                                },
                                valueRange = AppSettings.MIN_OVERLAY_Y_OFFSET_DP.toFloat()..AppSettings.MAX_OVERLAY_Y_OFFSET_DP.toFloat()
                            )
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                LiveIslandToggleRow(
                    title = "上课实况提醒",
                    subtitle = "课前显示教室与倒计时，上课后切换课堂进度条",
                    checked = settings.liveIslandCourseEnabled,
                    onCheckedChange = onSetCourseEnabled
                )
                LiveIslandToggleRow(
                    title = "考试实况提醒",
                    subtitle = "考前显示考场、座位号与开考倒计时，开考后切换进度",
                    checked = settings.liveIslandExamEnabled,
                    onCheckedChange = onSetExamEnabled
                )
                LiveIslandToggleRow(
                    title = "自定义便签日程实况",
                    subtitle = "日程开始前自动上岛提醒，与课程冲突时优先展示课程",
                    checked = settings.liveIslandEventEnabled,
                    onCheckedChange = onSetEventEnabled
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                // Custom Lead Time: Course & Custom Schedule Events
                LeadTimeSelectorSection(
                    title = "上课 / 日程提前弹出时间",
                    currentMinutes = settings.liveIslandCourseLeadMinutes,
                    minMinutes = AppSettings.MIN_COURSE_LEAD_MINUTES,
                    maxMinutes = AppSettings.MAX_COURSE_LEAD_MINUTES,
                    quickPresets = listOf(10, 15, 20, 30, 45, 60),
                    sliderStep = 5,
                    onSelectMinutes = onSetCourseLeadMinutes,
                    onOpenCustomInput = { editingLeadTarget = LeadTimeEditTarget.COURSE }
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

                // Custom Lead Time: Exams
                LeadTimeSelectorSection(
                    title = "考试提前弹出时间",
                    currentMinutes = settings.liveIslandExamLeadMinutes,
                    minMinutes = AppSettings.MIN_EXAM_LEAD_MINUTES,
                    maxMinutes = AppSettings.MAX_EXAM_LEAD_MINUTES,
                    quickPresets = listOf(30, 60, 90, 120, 180),
                    sliderStep = 10,
                    onSelectMinutes = onSetExamLeadMinutes,
                    onOpenCustomInput = { editingLeadTarget = LeadTimeEditTarget.EXAM }
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                Text(
                    text = "实况上岛效果测试（实时预览）",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Medium
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = { ensurePermissionThenPreview(LiveIslandEventKind.COURSE, LiveIslandPhase.UPCOMING) },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("预览上课")
                    }
                    OutlinedButton(
                        onClick = { ensurePermissionThenPreview(LiveIslandEventKind.EXAM, LiveIslandPhase.UPCOMING) },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("预览考试")
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = { ensurePermissionThenPreview(LiveIslandEventKind.COURSE, LiveIslandPhase.IN_PROGRESS) },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("预览课中进度")
                    }
                    if (isPreviewActive) {
                        OutlinedButton(
                            onClick = onDismissPreview,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Outlined.Close, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("收起预览")
                        }
                    }
                }

                if (capability.hyperOs.isXiaomiHyperOs && !settings.liveIslandOverlayEnabled) {
                    Text(
                        text = "提示：小米超级岛在当前应用内会自动隐藏，点击预览后上滑返回桌面即可看到顶部超级岛（含课室与实时进度条）。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }

    // Exact custom lead-time input dialog
    val activeTarget = editingLeadTarget
    if (activeTarget != null) {
        val isExam = activeTarget == LeadTimeEditTarget.EXAM
        val minVal = if (isExam) AppSettings.MIN_EXAM_LEAD_MINUTES else AppSettings.MIN_COURSE_LEAD_MINUTES
        val maxVal = if (isExam) AppSettings.MAX_EXAM_LEAD_MINUTES else AppSettings.MAX_COURSE_LEAD_MINUTES
        val initialVal = if (isExam) settings.liveIslandExamLeadMinutes else settings.liveIslandCourseLeadMinutes

        var rawText by remember(activeTarget, initialVal) { mutableStateOf(initialVal.toString()) }
        var errorHint by remember(activeTarget) { mutableStateOf<String?>(null) }

        AlertDialog(
            onDismissRequest = { editingLeadTarget = null },
            title = { Text(if (isExam) "自定义考试提前时间" else "自定义上课 / 日程提前时间") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "请输入提前弹出实况提醒的分钟数（范围 $minVal ~ $maxVal 分钟）：",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = rawText,
                        onValueChange = { input ->
                            rawText = input.filter { it.isDigit() }.take(3)
                            errorHint = null
                        },
                        label = { Text("提前分钟数") },
                        suffix = { Text("分钟") },
                        singleLine = true,
                        isError = errorHint != null,
                        supportingText = errorHint?.let { err -> { Text(err) } },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val parsed = rawText.toIntOrNull()
                    if (parsed == null || parsed !in minVal..maxVal) {
                        errorHint = "请输入 $minVal 到 $maxVal 之间的整数"
                    } else {
                        if (isExam) onSetExamLeadMinutes(parsed) else onSetCourseLeadMinutes(parsed)
                        editingLeadTarget = null
                    }
                }) {
                    Text("确定")
                }
            },
            dismissButton = {
                TextButton(onClick = { editingLeadTarget = null }) {
                    Text("取消")
                }
            }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LeadTimeSelectorSection(
    title: String,
    currentMinutes: Int,
    minMinutes: Int,
    maxMinutes: Int,
    quickPresets: List<Int>,
    sliderStep: Int,
    onSelectMinutes: (Int) -> Unit,
    onOpenCustomInput: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = "当前：提前 ${formatLeadMinutesLabel(currentMinutes)} 自动上岛",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            TextButton(onClick = onOpenCustomInput) {
                Icon(Icons.Outlined.Edit, contentDescription = null, modifier = Modifier.size(15.dp))
                Spacer(modifier = Modifier.width(4.dp))
                Text("自定义")
            }
        }

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            quickPresets.forEach { preset ->
                FilterChip(
                    selected = currentMinutes == preset,
                    onClick = { onSelectMinutes(preset) },
                    label = { Text(formatLeadMinutesShort(preset)) }
                )
            }
        }

        Slider(
            value = currentMinutes.toFloat().coerceIn(minMinutes.toFloat(), maxMinutes.toFloat()),
            onValueChange = { raw ->
                val snapped = (((raw - minMinutes) / sliderStep).roundToInt() * sliderStep + minMinutes)
                    .coerceIn(minMinutes, maxMinutes)
                if (snapped != currentMinutes) {
                    onSelectMinutes(snapped)
                }
            },
            valueRange = minMinutes.toFloat()..maxMinutes.toFloat()
        )
    }
}

@Composable
private fun LiveIslandToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

private fun formatLeadMinutesLabel(minutes: Int): String = when {
    minutes < 60 -> "$minutes 分钟"
    minutes % 60 == 0 -> "${minutes / 60} 小时（$minutes 分钟）"
    else -> "${minutes / 60} 小时 ${minutes % 60} 分钟"
}

private fun formatLeadMinutesShort(minutes: Int): String = when {
    minutes < 60 -> "${minutes}分"
    minutes % 60 == 0 -> "${minutes / 60}小时"
    else -> "${minutes}分"
}
