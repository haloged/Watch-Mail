package com.wm.wearmail.data.prefs

import kotlinx.coroutines.flow.StateFlow

/**
 * 同步频率档位。
 *
 * @param minutes 间隔分钟数，-1 表示不自动同步（仅手动）
 */
enum class SyncFrequency(val minutes: Int, val label: String) {
    FIVE(5, "每 5 分钟"),
    FIFTEEN(15, "每 15 分钟"),
    THIRTY(30, "每 30 分钟"),
    MANUAL(-1, "仅手动刷新"),
    ;

    companion object {
        fun fromMinutes(minutes: Int): SyncFrequency =
            entries.firstOrNull { it.minutes == minutes } ?: FIFTEEN
    }
}

/**
 * 应用设置（全局，非账户级）。
 *
 * 缓存上限对应需求：元数据最多 500 封、正文最多 50 封，超出按 LRU 淘汰。
 */
data class AppSettings(
    /** 前台自动同步间隔（分钟） */
    val foregroundSyncMinutes: Int = 5,
    /** 后台自动同步间隔（分钟），需 >= 15 以符合系统功耗限制 */
    val backgroundSyncMinutes: Int = 15,
    /** 全局通知开关 */
    val notificationsEnabled: Boolean = true,
    /** 仅在 Wi-Fi 下同步（省电/省流量） */
    val wifiOnlySync: Boolean = false,
    /** 邮件元数据缓存上限 */
    val maxCachedHeaders: Int = 500,
    /** 正文缓存上限 */
    val maxCachedBodies: Int = 50,
    /** 默认签名，追加在正文末尾 */
    val signature: String = "",
    /**
     * Microsoft (Outlook / Office 365) OAuth2 客户端 ID。
     *
     * 必须由使用者自己在 Azure 门户注册应用后获得（没人能替你注册），
     * 因此做成可运行时填写：设置页填的值优先于构建期注入的默认值。
     */
    val microsoftOAuthClientId: String = "",
    /** Microsoft OAuth2 租户：默认 `common`（同时支持个人账号与企业账号） */
    val microsoftOAuthTenant: String = "common",
    /**
     * 是否在邮件详情里渲染 HTML（**默认开启**）。
     *
     * 默认开启：HTML 排版（表格、链接样式、图片占位）对阅读体验提升明显，
     * 开箱即用；渲染只在详情页发生（WebView 按需创建、离开即销毁），
     * 列表与同步链路不受影响。低配手表可在设置里关掉退回纯文本 ——
     * 纯文本是零成本基线，HTML 邮件也能照常阅读。
     * 远程图片仍**默认屏蔽**（追踪像素），需要时单独开启。
     */
    val htmlRenderingEnabled: Boolean = true,
    /**
     * HTML 渲染时使用**白色背景**（默认开启）。
     *
     * 多数邮件按「白底 + 深色字」排版，手表默认的黑色底会让深色正文难以辨认；
     * 开启后详情页 HTML 正文采用浅色配色（白底深色字），关闭则维持黑底浅色字。
     * 仅在「渲染 HTML 邮件」开启时生效。
     */
    val htmlWhiteBackgroundEnabled: Boolean = true,
    /**
     * HTML 渲染时是否允许加载**远程图片**（**默认关闭**）。
     *
     * 远程图片经常被用作追踪像素（打开邮件即向发件人回传"已读 + IP"），
     * 手表上默认屏蔽；确实需要看图时再由用户显式打开。
     */
    val remoteImagesEnabled: Boolean = false,
    /**
     * 点击邮件内的超链接时**用默认浏览器打开**（**默认关闭**）。
     *
     * 默认关闭的原因：手表上跳出应用是重操作，且邮件链接指向站外内容
     * （不可信）；只有用户显式打开后，http/https 链接才会交给浏览器，
     * 其余协议（mailto:、tel: 等）一律忽略，WebView 自身也绝不导航。
     */
    val openLinksInBrowser: Boolean = false,
    /**
     * 垃圾邮件箱是否允许加载远程图片与打开链接（**默认关闭**）。
     *
     * 垃圾邮件的图片/链接是钓鱼与追踪的主要载体，默认一律屏蔽；
     * 只有用户显式打开后，垃圾邮件详情才按普通邮件的规则处理（仍受上面两个全局开关约束）。
     */
    val junkMailMediaEnabled: Boolean = false,
) {
    /** 后台间隔必须落在系统允许的 15 分钟以上 */
    val normalizedBackgroundMinutes: Int
        get() = backgroundSyncMinutes.coerceAtLeast(15)
}

/**
 * 设置读写门面。
 *
 * 实现基于 SharedPreferences（同步读 + 内存 StateFlow 缓存），
 * 保证 UI 首帧即可拿到设置值，避免冷启动阻塞。
 */
interface SettingsStore {

    /** 当前设置（可观察，UI 用 collectAsStateWithLifecycle 订阅） */
    val settings: StateFlow<AppSettings>

    /** 原子更新设置，返回更新后的值 */
    suspend fun update(transform: (AppSettings) -> AppSettings): AppSettings

    /** 查询某账户的通知开关（默认开启） */
    fun accountNotifications(accountId: Long): Boolean

    /** 设置某账户的通知开关 */
    suspend fun setAccountNotifications(accountId: Long, enabled: Boolean)
}
