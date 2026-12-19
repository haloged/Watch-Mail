package com.wm.wearmail.ui.screen.settings

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.SwitchButton
import androidx.wear.compose.material3.Text
import com.wm.wearmail.BuildConfig
import com.wm.wearmail.core.AppContainer
import com.wm.wearmail.core.ConfigExporter
import com.wm.wearmail.core.ConfigImporter
import com.wm.wearmail.ui.kit.CompactOptionGroupOf
import com.wm.wearmail.core.RotaryBus
import com.wm.wearmail.data.prefs.SyncFrequency
import com.wm.wearmail.ui.kit.CircularItem
import com.wm.wearmail.ui.kit.CircularSafeLazyColumn
import com.wm.wearmail.ui.kit.CircularScreen
import com.wm.wearmail.ui.kit.ConfirmDialog
import com.wm.wearmail.ui.kit.LoadingIndicator
import com.wm.wearmail.ui.kit.PrimaryActionButton
import com.wm.wearmail.ui.kit.SectionHeader
import com.wm.wearmail.ui.kit.SecondaryActionButton
import com.wm.wearmail.ui.kit.SettingsActionRow
import com.wm.wearmail.ui.kit.ToastHost
import com.wm.wearmail.ui.kit.WearIcons
import com.wm.wearmail.ui.kit.rememberHaptics
import kotlinx.coroutines.launch

/**
 * 设置页（一级页面，位于横向分页的第一页 —— 主界面右滑进入）。
 *
 * 分组：同步 / 通知 / Outlook OAuth2 / 存储 / 关于。
 * 全部操作都写回 [com.wm.wearmail.data.prefs.SettingsStore]，并在需要时
 * 联动后台任务（同步频率 → WorkManager）与账户表（账户级通知开关）。
 *
 * Outlook OAuth2 的输入框已独立到子页面（[OAuth2ConfigScreen]），本页只保留
 * 入口按钮；「关于」分组提供手动「检查更新」（启动时也会自动检查一次）。
 */
@Composable
fun SettingsScreen(
    container: AppContainer,
    active: Boolean,
    rotaryBus: RotaryBus,
    onOpenOAuth2Config: () -> Unit,
    onOpenFeedback: () -> Unit,
) {
    val vm: SettingsViewModel = viewModel(factory = SettingsViewModel.factory(container))
    val state by vm.uiState.collectAsStateWithLifecycle()
    val haptics = rememberHaptics()
    val listState = rememberLazyListState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // 一次性提示（由页面末尾的 ToastHost 以浮层展示：
    // 设置页很长，提示若跟随滚动位置会出现「看不到回应」的情况）
    var message by remember { mutableStateOf<String?>(null) }
    // 清理缓存二次确认
    var confirmClear by remember { mutableStateOf(false) }
    // 手机云通知：同步二维码 / 下载手机版二维码
    var showSyncToPhone by remember { mutableStateOf(false) }
    var showDownloadPhone by remember { mutableStateOf(false) }

    // 回到本页时刷新缓存统计（缓存会随同步变化）
    LaunchedEffect(active) {
        if (active) vm.refreshCacheStats()
    }

    LaunchedEffect(vm) {
        vm.events.collect { event ->
            when (event) {
                is SettingsEvent.Message -> {
                    message = event.text
                    if (event.success) haptics.success() else haptics.error()
                }
            }
        }
    }

    CircularScreen {
        CircularSafeLazyColumn(
            state = listState,
            active = active,
            rotaryBus = rotaryBus,
        ) {
            var index = 0

            // ---------------- 标题 ----------------
            settingsSlot(index++, listState) { modifier ->
                Column(modifier = modifier.fillMaxWidth()) {
                    Text(
                        text = "设置",
                        modifier = Modifier.fillMaxWidth(),
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                    )
                }
            }

            // ---------------- 同步 ----------------
            settingsSlot(index++, listState) { modifier ->
                SectionHeader(text = "同步", modifier = modifier)
            }

            // 4 个频率档位放在同一个列表项里自适应换行。
            // 原来是「一档一条整行 52dp 大按钮」，4 条就占掉半屏且视觉笨重。
            // 4 个频率档位放在同一个列表项里自适应换行。
            // 原来是「一档一条整行 52dp 大按钮」，4 条就占掉半屏且视觉笨重。
            settingsSlot(index++, listState, key = "freq-group") { modifier ->
                CompactOptionGroupOf(
                    labels = SyncFrequency.entries.map { it.label },
                    selectedIndex = SyncFrequency.entries.indexOfFirst {
                        it.minutes == state.settings.foregroundSyncMinutes
                    },
                    onSelect = { position ->
                        val frequency = SyncFrequency.entries[position]
                        haptics.tick()
                        vm.setSyncFrequency(frequency)
                    },
                    modifier = modifier,
                )
            }

            settingsSlot(index++, listState) { modifier ->
                Column(
                    modifier = modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    PrimaryActionButton(
                        text = if (state.syncing) "同步中…" else "立即同步",
                        onClick = {
                            haptics.tick()
                            vm.syncNow()
                        },
                        modifier = Modifier.fillMaxWidth(),
                        icon = WearIcons.Refresh,
                        enabled = !state.syncing,
                    )
                    if (state.syncing) {
                        Spacer(modifier = Modifier.height(4.dp))
                        LoadingIndicator()
                    }
                    state.syncMessage?.let { text ->
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = text,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    state.lastSyncError?.let { errorText ->
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = errorText,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                            textAlign = TextAlign.Center,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            settingsSlot(index++, listState) { modifier ->
                SwitchButton(
                    checked = state.settings.wifiOnlySync,
                    onCheckedChange = { vm.setWifiOnly(it) },
                    modifier = modifier.fillMaxWidth(),
                    secondaryLabel = { Text(text = "省电、省流量", maxLines = 1) },
                    label = { Text(text = "仅 Wi-Fi 同步", maxLines = 1) },
                )
            }

            // ---------------- 通知 ----------------
            settingsSlot(index++, listState) { modifier ->
                SectionHeader(text = "通知", modifier = modifier)
            }

            settingsSlot(index++, listState) { modifier ->
                SwitchButton(
                    checked = state.settings.notificationsEnabled,
                    onCheckedChange = { vm.setNotificationsEnabled(it) },
                    modifier = modifier.fillMaxWidth(),
                    secondaryLabel = { Text(text = "关闭后不再提醒新邮件", maxLines = 1) },
                    label = { Text(text = "新邮件通知", maxLines = 1) },
                )
            }

            // 通知自检 + 测试通知。
            // 收不到通知的原因可能在三层：应用内总开关 / 系统权限与渠道 / 账户级开关，
            // 用户只能看到"没通知"。这里先给出结论，再提供一键测试（与真实邮件同一投递路径）。
            settingsSlot(index++, listState, key = "notify-test") { modifier ->
                Column(
                    modifier = modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    state.notifyDiagnostics?.let { diagnostics ->
                        Text(
                            text = diagnostics.advice(),
                            modifier = Modifier.fillMaxWidth(),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (diagnostics.allGood) {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                MaterialTheme.colorScheme.error
                            },
                            textAlign = TextAlign.Center,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                    }
                    SecondaryActionButton(
                        text = "测试通知",
                        icon = WearIcons.Notifications,
                        onClick = {
                            haptics.tick()
                            vm.testNotification()
                        },
                    )
                }
            }

            if (state.accountNotifications.isEmpty()) {
                settingsSlot(index++, listState) { modifier ->
                    Text(
                        text = "还没有邮箱账户",
                        modifier = modifier.fillMaxWidth(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                    )
                }
            } else {
                state.accountNotifications.forEach { item ->
                    settingsSlot(index++, listState, key = "notify-${item.account.id}") { modifier ->
                        SwitchButton(
                            checked = item.enabled,
                            onCheckedChange = { vm.setAccountNotifications(item.account.id, it) },
                            modifier = modifier.fillMaxWidth(),
                            secondaryLabel = {
                                Text(
                                    text = item.account.email,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            label = {
                                Text(
                                    text = "${item.account.displayLabel} 的通知",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                        )
                    }
                }
            }

            // ---------------- Outlook OAuth2 ----------------
            // Outlook 已停用 IMAP/SMTP 基础认证，必须用 OAuth2；客户端 ID 需要用户
            // 自己在 Azure 门户注册应用后填入（设备码流不需要客户端密码）。
            // 客户端 ID / 租户是低频一次性配置，输入框已独立到子页面
            // （OAuth2ConfigScreen），这里只保留一个入口按钮。
            settingsSlot(index++, listState) { modifier ->
                SectionHeader(text = "Outlook OAuth2", modifier = modifier)
            }

            settingsSlot(index++, listState) { modifier ->
                Column(
                    modifier = modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    SecondaryActionButton(
                        text = "OAuth2 客户端 ID 配置",
                        icon = WearIcons.Settings,
                        onClick = {
                            haptics.tick()
                            onOpenOAuth2Config()
                        },
                    )
                }
            }

            // ---------------- 邮件正文 ----------------
            // HTML 渲染**默认开启**（开箱即有排版）；渲染只在详情页发生（WebView 按需创建），
            // 缓存里会多存一份原始 HTML —— 低配手表可在设置里关掉退回纯文本
            settingsSlot(index++, listState) { modifier ->
                SectionHeader(text = "邮件正文", modifier = modifier)
            }

            settingsSlot(index++, listState) { modifier ->
                SwitchButton(
                    checked = state.settings.htmlRenderingEnabled,
                    onCheckedChange = { vm.setHtmlRendering(it) },
                    modifier = modifier.fillMaxWidth(),
                    secondaryLabel = { Text(text = "更耗内存与存储", maxLines = 1) },
                    label = { Text(text = "渲染 HTML 邮件", maxLines = 1) },
                )
            }

            settingsSlot(index++, listState) { modifier ->
                Text(
                    text = if (state.settings.htmlRenderingEnabled) {
                        "邮件详情里可切换「HTML / 纯文本」；已缓存的纯文本会因缺少 HTML 而重新下载一次。"
                    } else {
                        "关闭时正文为剥离后的纯文本（最省内存与存储）；HTML 邮件也能照常阅读。"
                    },
                    modifier = modifier.fillMaxWidth(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            // 仅当 HTML 渲染开启时才出现：远程图片常被当作追踪像素，默认屏蔽
            if (state.settings.htmlRenderingEnabled) {
                // 白色背景（默认开启）：多数邮件按白底深色字排版，黑底会让正文难以辨认
                settingsSlot(index++, listState) { modifier ->
                    SwitchButton(
                        checked = state.settings.htmlWhiteBackgroundEnabled,
                        onCheckedChange = { vm.setHtmlWhiteBackground(it) },
                        modifier = modifier.fillMaxWidth(),
                        secondaryLabel = { Text(text = "白底深色字，更易读", maxLines = 1) },
                        label = { Text(text = "白色背景", maxLines = 1) },
                    )
                }

                settingsSlot(index++, listState) { modifier ->
                    SwitchButton(
                        checked = state.settings.remoteImagesEnabled,
                        onCheckedChange = { vm.setRemoteImages(it) },
                        modifier = modifier.fillMaxWidth(),
                        secondaryLabel = { Text(text = "可能被用于追踪已读", maxLines = 1) },
                        label = { Text(text = "显示远程图片", maxLines = 1) },
                    )
                }

                // 链接默认不可点击（手表上跳出应用是重操作，且链接指向站外内容）；
                // 开启后点击邮件内 http/https 链接会交给默认浏览器
                settingsSlot(index++, listState) { modifier ->
                    SwitchButton(
                        checked = state.settings.openLinksInBrowser,
                        onCheckedChange = { vm.setOpenLinksInBrowser(it) },
                        modifier = modifier.fillMaxWidth(),
                        secondaryLabel = { Text(text = "跳转到默认浏览器", maxLines = 1) },
                        label = { Text(text = "打开邮件内链接", maxLines = 1) },
                    )
                }
            }

            // 垃圾邮件默认屏蔽图片与链接（防钓鱼/追踪），独立于 HTML 渲染开关；
            // 打开后仍受「显示远程图片 / 打开邮件内链接」两个全局开关约束
            settingsSlot(index++, listState) { modifier ->
                SwitchButton(
                    checked = state.settings.junkMailMediaEnabled,
                    onCheckedChange = { vm.setJunkMailMedia(it) },
                    modifier = modifier.fillMaxWidth(),
                    secondaryLabel = { Text(text = "默认关闭（防钓鱼）", maxLines = 1) },
                    label = { Text(text = "垃圾邮件加载图片与链接", maxLines = 2) },
                )
            }

            // ---------------- 手机云通知 ----------------
            // OPPO 等手表系统限制手表端通知，但会自动同步手机通知：
            // 手机版扫码同步账户 → 手机收信 → 发手机通知 → 通知同步到手表
            settingsSlot(index++, listState) { modifier ->
                SectionHeader(text = "手机云通知", modifier = modifier)
            }

            settingsSlot(index++, listState) { modifier ->
                Column(modifier = modifier.fillMaxWidth()) {
                    SecondaryActionButton(
                        text = "连接手机云通知",
                        onClick = {
                            haptics.tick()
                            showSyncToPhone = true
                        },
                        modifier = Modifier.fillMaxWidth(),
                        icon = WearIcons.Phone,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "手机与手表连同一 Wi-Fi，用 WearMail 手机版扫码同步账户；" +
                            "由手机收信并发出手机通知，通知会自动同步到手表" +
                            "（适用于本机通知被系统限制的手表）。",
                        modifier = Modifier.fillMaxWidth(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        maxLines = 6,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            settingsSlot(index++, listState) { modifier ->
                SecondaryActionButton(
                    text = "下载手机版",
                    onClick = {
                        haptics.tick()
                        showDownloadPhone = true
                    },
                    modifier = modifier.fillMaxWidth(),
                    icon = WearIcons.Download,
                )
            }

            // ---------------- 存储 ----------------
            settingsSlot(index++, listState) { modifier ->
                SectionHeader(text = "存储", modifier = modifier)
            }

            settingsSlot(index++, listState) { modifier ->
                Column(modifier = modifier.fillMaxWidth()) {
                    InfoLine(text = "邮件缓存：${state.headerCount} 条")
                    InfoLine(text = "正文缓存：${state.bodyCount} 条")
                    Spacer(modifier = Modifier.height(2.dp))
                    PrimaryActionButton(
                        text = if (state.cacheBusy) "清理中…" else "清理缓存",
                        onClick = {
                            haptics.tick()
                            confirmClear = true
                        },
                        // 与历史版本一致：裸 Modifier.fillMaxWidth()（不要用列表项的 modifier，
                        // 它已含圆形表盘的横向 padding，再叠加会把宽度扣两次导致缩窄）
                        modifier = Modifier.fillMaxWidth(),
                        icon = WearIcons.Delete,
                        enabled = !state.cacheBusy,
                    )
                }
            }

            // ---------------- 反馈 ----------------
            // 三种反馈方式：GitHub（快但可能网络不通）/ 表单（慢但稳定）/ 上传日志（附日志号）
            settingsSlot(index++, listState) { modifier ->
                SectionHeader(text = "反馈", modifier = modifier)
            }

            settingsSlot(index++, listState) { modifier ->
                Column(modifier = modifier.fillMaxWidth()) {
                    SecondaryActionButton(
                        text = "反馈中心",
                        onClick = {
                            haptics.tick()
                            onOpenFeedback()
                        },
                        modifier = Modifier.fillMaxWidth(),
                        icon = WearIcons.Info,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "上传日志后把日志号填进反馈，定位更快",
                        modifier = Modifier.fillMaxWidth(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // ---------------- 关于 ----------------
            settingsSlot(index++, listState) { modifier ->
                SectionHeader(text = "关于", modifier = modifier)
            }

            settingsSlot(index++, listState) { modifier ->
                Column(
                    modifier = modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    // 长按「腕邮 WearMail」= 开发测试用的「一键导出当前配置」入口
                    Row(
                        modifier = Modifier.combinedClickable(
                            onClick = {},
                            onLongClick = {
                                haptics.tick()
                                scope.launch {
                                    val exported = ConfigExporter.export(
                                        context = container.app,
                                        accounts = container.accounts.load(),
                                        settings = state.settings,
                                    )
                                    message = exported.fold(
                                        onSuccess = { file -> "已导出到 文档/exports/${file.name}" },
                                        onFailure = { error -> "导出失败：${error.message ?: "未知错误"}" },
                                    )
                                }
                            },
                            // 双击：读取文档目录里最新的配置文件并自动导入
                            onDoubleClick = {
                                haptics.tick()
                                scope.launch {
                                    val imported = ConfigImporter.import(context = container.app, container = container)
                                    message = imported.fold(
                                        onSuccess = { summary ->
                                            "已导入：新增 ${summary.accountsAdded} 个账户、更新 ${summary.accountsUpdated} 个" +
                                                if (summary.settingsApplied) "，设置已恢复" else ""
                                        },
                                        onFailure = { error -> "导入失败：${error.message ?: "无配置文件"}" },
                                    )
                                }
                            },
                        ),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = WearIcons.Mail,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "腕邮 WearMail",
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                        )
                    }
                    Spacer(modifier = Modifier.height(2.dp))
                    InfoLine(text = "版本 ${BuildConfig.VERSION_NAME}")
                    Spacer(modifier = Modifier.height(4.dp))
                    // 手动检查更新：启动时也会自动检查一次（见 WearMailNav），
                    // 这里是随时可用的入口；结果：发现新版本 → 弹窗，否则顶部提示
                    SecondaryActionButton(
                        text = if (state.checkingUpdate) "检查中…" else "检查更新",
                        icon = WearIcons.Refresh,
                        enabled = !state.checkingUpdate,
                        onClick = {
                            haptics.tick()
                            vm.checkForUpdates()
                        },
                    )
                }
            }
        }

        // 交互反馈浮层：任何操作（同步、清理缓存、检查更新）的回应都浮在最上层，
        // 与按钮位置无关 —— 例如「检查更新」在列表底部，旧的标题下提示根本看不到
        ToastHost(message = message, onDismiss = { message = null })
    }

    ConfirmDialog(
        visible = confirmClear,
        title = "清理本地缓存？",
        message = "将删除已下载的邮件与正文缓存（云端邮件不受影响），下次打开时需重新下载。",
        confirmText = "清理",
        dismissText = "取消",
        onConfirm = {
            confirmClear = false
            vm.clearCache()
        },
        onDismiss = { confirmClear = false },
    )

    // 「连接手机云通知」：局域网一次性会话二维码（手机扫码拉取全部账户配置）
    if (showSyncToPhone) {
        SyncToPhoneDialog(
            pairing = container.pairing,
            onDismiss = { showSyncToPhone = false },
        )
    }

    // 「下载手机版」：二维码指向 GitHub Releases 下载页（手机扫码用浏览器打开）
    if (showDownloadPhone) {
        PhoneAppDownloadDialog(onDismiss = { showDownloadPhone = false })
    }
}

/** 说明性文字行（居中、次要色，正文不小于 14sp 由 labelSmall/bodySmall 保证） */
@Composable
private fun InfoLine(text: String) {
    Text(
        text = text,
        modifier = Modifier.fillMaxWidth(),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
}

/**
 * 圆形安全列表项注册器（[index] 必须等于该项在 LazyColumn 中的真实索引）。
 */
private fun LazyListScope.settingsSlot(
    index: Int,
    listState: LazyListState,
    key: Any? = null,
    content: @Composable (Modifier) -> Unit,
) {
    item(key = key) {
        CircularItem(index = index, state = listState) { rowModifier ->
            content(rowModifier)
        }
    }
}
