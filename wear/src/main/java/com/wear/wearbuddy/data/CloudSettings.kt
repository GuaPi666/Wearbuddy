package com.wear.wearbuddy.data

import android.content.Context
import java.net.URLEncoder

/**
 * 云端登录态与本机偏好。手表独立运行，状态保存在本机（[Context.MODE_PRIVATE]）。
 *
 * 登录凭据（网关 `session` + Keycloak SSO 等一整套 cookie）由原生登录 [NativeLogin]
 * 收进 [cookies]，后续请求按路径手动下发 `Cookie` 头，不依赖 WebView / 系统 CookieManager。
 */
class CloudSettings(context: Context, val profileId: String = AccountStore.activeId(context)) {

    private val prefs = context.applicationContext
        .getSharedPreferences(if (profileId == "legacy") "wearbuddy" else "wearbuddy_account_$profileId", Context.MODE_PRIVATE)

    /** 浏览器式 cookie 罐：登录与云端接口共用，登录后长期存续。 */
    val cookies = CookieStore(context, if (profileId == "legacy") "wearbuddy" else "wearbuddy_account_$profileId")

    /** WorkBuddy 云上模式站点；登录页与 console 接口同在此域下。 */
    var baseUrl: String
        get() = prefs.getString(KEY_BASE_URL, DEFAULT_BASE_URL).orEmpty()
        set(value) = prefs.edit().putString(KEY_BASE_URL, value.trim()).apply()

    /** 是否已完成登录。 */
    var loggedIn: Boolean
        get() = prefs.getBoolean(KEY_LOGGED_IN, false)
        set(value) = prefs.edit().putBoolean(KEY_LOGGED_IN, value).apply()

    /** 当前执行环境：默认云上模式；用户连接电脑后切为 [ExecEnv.LOCAL]。 */
    var execEnv: ExecEnv
        get() = runCatching { ExecEnv.valueOf(prefs.getString(KEY_EXEC_ENV, ExecEnv.CLOUD.name).orEmpty()) }
            .getOrDefault(ExecEnv.CLOUD)
        set(value) = prefs.edit().putString(KEY_EXEC_ENV, value.name).apply()

    /** 已选电脑的官方 deviceId（与桌面端 `~/.workbuddy/device-id` 一致）。 */
    var selectedDeviceId: String
        get() = prefs.getString(KEY_DEVICE_ID, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_DEVICE_ID, value.trim()).apply()

    /** 已选电脑的显示名，仅用于界面展示。 */
    var selectedDeviceName: String
        get() = prefs.getString(KEY_DEVICE_NAME, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_DEVICE_NAME, value.trim()).apply()

    /**
     * 手表自身在官方设备通道里的 deviceId。凭证签名与 `senderDeviceId` 都用它，
     * 首次读取时生成并持久化，保证同一账号同一手表始终用同一个身份。
     */
    val channelDeviceId: String
        get() = prefs.getString(KEY_CHANNEL_DEVICE_ID, "").orEmpty().ifBlank {
            java.util.UUID.randomUUID().toString().also { prefs.edit().putString(KEY_CHANNEL_DEVICE_ID, it).apply() }
        }

    /** 手表在设备列表里显示的名字，仅用于凭证签发。 */
    val channelDeviceName: String get() = "Wearbuddy"

    /** 当前执行目标；本地模式缺少 deviceId 时安全回落到云端。 */
    fun execContext(): ExecContext = if (execEnv == ExecEnv.LOCAL && selectedDeviceId.isNotBlank()) {
        ExecContext(ExecEnv.LOCAL, selectedDeviceId, selectedDeviceName)
    } else {
        ExecContext(ExecEnv.CLOUD)
    }

    /** 选中一台在线电脑作为本机模式的执行目标。 */
    fun selectLocalDevice(device: RemoteDevice) {
        selectedDeviceId = device.id
        selectedDeviceName = device.label
        execEnv = ExecEnv.LOCAL
    }

    /** 切回云上模式；保留上次选中的设备以便重新连接。 */
    fun useCloud() {
        execEnv = ExecEnv.CLOUD
    }

    /** 偏好作用域：云上模式保持旧 key 兼容，本机模式按设备隔离。 */
    private fun scopeKey(prefix: String): String = scopeKey(prefix, baseUrl, accountHint, execContext())

    /** 登录账号提示（手机号），仅用于界面展示。 */
    var accountHint: String
        get() = prefs.getString(KEY_ACCOUNT, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_ACCOUNT, value.trim()).apply()

    /** 登录时云端返回的昵称；界面资料卡展示用。 */
    var nickname: String
        get() = prefs.getString(KEY_NICKNAME, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_NICKNAME, value.trim()).apply()

    /** 已登录且本机确实还留着凭据，才算真正可用。 */
    val isLoggedIn: Boolean get() = loggedIn && cookies.hasAny()

    /** 置顶按站点、账号、执行环境隔离，仅保存在手表上。 */
    var pinnedSessions: Set<String>
        get() = prefs.getStringSet(scopeKey("session_pins"), emptySet()).orEmpty().toSet()
        set(value) = prefs.edit().putStringSet(scopeKey("session_pins"), value).apply()

    /** Keep explicit stops across process restarts, scoped to the current account, site and env. */
    var stoppedSessions: Set<String>
        get() = prefs.getStringSet(scopeKey("session_stops"), emptySet()).orEmpty().toSet()
        set(value) = prefs.edit().putStringSet(scopeKey("session_stops"), value.toSet()).apply()

    var hasDraftChat: Boolean
        get() = prefs.getBoolean(scopeKey("empty_chat"), false)
        set(value) = prefs.edit().putBoolean(scopeKey("empty_chat"), value).apply()

    /** 当前选用的模型 ID（空表示用云端默认）。 */
    var selectedModel: String
        get() = prefs.getString(KEY_MODEL, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_MODEL, value.trim()).apply()

    /** 账号所属企业 ID；个人账号为 "personal"。用于模型列表接口。 */
    var enterpriseId: String
        get() = prefs.getString(KEY_ENTERPRISE, ENTERPRISE_PERSONAL).orEmpty().ifBlank { ENTERPRISE_PERSONAL }
        set(value) = prefs.edit().putString(KEY_ENTERPRISE, value.trim()).apply()

    /** 息屏时是否停止轮询（极致省流）。 */
    var extremeSaver: Boolean
        get() = prefs.getBoolean(KEY_EXTREME_SAVER, false)
        set(value) = prefs.edit().putBoolean(KEY_EXTREME_SAVER, value).apply()

    /** 主题色（blue / green / purple / amber）。 */
    var themeColor: String
        get() = prefs.getString(KEY_THEME_COLOR, THEME_BLUE).orEmpty().ifBlank { THEME_BLUE }
        set(value) = prefs.edit().putString(KEY_THEME_COLOR, value).apply()

    /** 界面语言（zh / en）。 */
    var language: String
        get() = prefs.getString(KEY_LANGUAGE, LANG_ZH).orEmpty().ifBlank { LANG_ZH }
        set(value) = prefs.edit().putString(KEY_LANGUAGE, value).apply()

    /** 字体大小（small / standard / large）。 */
    var fontScale: String
        get() = prefs.getString(KEY_FONT_SCALE, FONT_STANDARD).orEmpty().ifBlank { FONT_STANDARD }
        set(value) = prefs.edit().putString(KEY_FONT_SCALE, value).apply()

    /** 朗读设置：任务完成后朗读结果。 */
    var ttsEnabled: Boolean
        get() = prefs.getBoolean(KEY_TTS, false)
        set(value) = prefs.edit().putBoolean(KEY_TTS, value).apply()

    /** 触感反馈。 */
    var hapticsEnabled: Boolean
        get() = prefs.getBoolean(KEY_HAPTICS, true)
        set(value) = prefs.edit().putBoolean(KEY_HAPTICS, value).apply()

    /** 退出后同一个本机档案可能换手机号登录，自动签到只对主动开启的账号生效。 */
    var autoCheckin: Boolean
        get() = prefs.getBoolean(scopeKey("auto_checkin"), false)
        set(value) = prefs.edit().putBoolean(scopeKey("auto_checkin"), value).apply()

    /** 官方登录页地址（auth-v2 链路，实测能收到短信的就是这一个）。 */
    fun loginPageUrl(): String {
        val root = baseUrl.trimEnd('/').ifBlank { DEFAULT_BASE_URL }
        return root + LOGIN_PATH + "?platform=" + LOGIN_PLATFORM +
            "&state=0&redirect_uri=" + URLEncoder.encode(root + LOGIN_REDIRECT_PATH, "UTF-8")
    }

    /** 原生登录成功后落盘：cookie 已由 [CookieStore] 逐条收集。 */
    fun saveSession(account: String = "", nickname: String = "") {
        prefs.edit()
            .putBoolean(KEY_LOGGED_IN, true)
            .putString(KEY_ACCOUNT, account.trim())
            .apply()
        if (nickname.isNotBlank()) this.nickname = nickname
    }

    fun signOut() {
        cookies.clear()
        prefs.edit()
            .putBoolean(KEY_LOGGED_IN, false)
            .putString(KEY_ACCOUNT, "")
            .putString(KEY_NICKNAME, "")
            .putString(KEY_EXEC_ENV, ExecEnv.CLOUD.name)
            .putString(KEY_DEVICE_ID, "")
            .putString(KEY_DEVICE_NAME, "")
            .apply()
    }

    /**
     * 登录态已被网关判定失效：清掉登录标记，只丢掉失效的网关会话，
     **保留** Keycloak SSO cookie，SSO 仍有效时重新登录不必再收一次验证码。
     */
    fun markSessionExpired() {
        cookies.dropGatewaySession()
        prefs.edit().putBoolean(KEY_LOGGED_IN, false).apply()
    }

    /**
     * 请求网关 / Keycloak 统一使用的 User-Agent。
     * 网关签发的 `session` 会跟签发时的 User-Agent 绑定，登录与业务请求必须共用这一个值。
     */
    var userAgent: String
        get() = prefs.getString(KEY_USER_AGENT, "").orEmpty().ifBlank { DEFAULT_USER_AGENT }
        private set(value) = prefs.edit().putString(KEY_USER_AGENT, value.trim()).apply()

    companion object {
        /** console 接口与登录页所在域。 */
        const val DEFAULT_BASE_URL = "https://www.workbuddy.cn"

        /** 官方登录页路径。 */
        const val LOGIN_PATH = "/login/"

        /** 官方登录页的 `platform` 查询参数（能收到短信的官方地址用的就是 `agents`）。 */
        const val LOGIN_PLATFORM = "agents"

        /** 登录完成后回跳的地址。 */
        const val LOGIN_REDIRECT_PATH = "/app"

        /** 没有网页登录 UA 时使用的兜底 UA。 */
        const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7 Build/TQ3A.230805.001) " +
                "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

        /** 个人账号的企业 ID（模型列表接口的兜底取值，与 web 端一致）。 */
        const val ENTERPRISE_PERSONAL = "personal"

        const val THEME_BLUE = "blue"
        const val THEME_GREEN = "green"
        const val THEME_PURPLE = "purple"
        const val THEME_AMBER = "amber"
        const val THEME_ROSE = "rose"
        const val THEME_CORAL = "coral"
        const val THEME_CYAN = "cyan"
        const val THEME_ORANGE = "orange"
        const val THEME_MINT = "mint"
        const val THEME_INDIGO = "indigo"

        private const val PREFS_ONBOARDING = "wearbuddy_onboarding"
        private const val KEY_ONBOARDING_DONE = "onboarding_v1_done"

        /** 本次版本首次打开欢迎与协议引导是否已完成（应用级，仅需确认一次）。 */
        fun isOnboardingCompleted(context: Context): Boolean =
            context.applicationContext
                .getSharedPreferences(PREFS_ONBOARDING, Context.MODE_PRIVATE)
                .getBoolean(KEY_ONBOARDING_DONE, false)

        fun setOnboardingCompleted(context: Context, completed: Boolean = true) {
            context.applicationContext
                .getSharedPreferences(PREFS_ONBOARDING, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_ONBOARDING_DONE, completed)
                .apply()
        }

        const val LANG_ZH = "zh"
        const val LANG_EN = "en"

        const val FONT_SMALL = "small"
        const val FONT_STANDARD = "standard"
        const val FONT_LARGE = "large"

        private const val KEY_BASE_URL = "base_url"
        private const val KEY_EXEC_ENV = "exec_env"
        private const val KEY_DEVICE_ID = "selected_device_id"
        private const val KEY_DEVICE_NAME = "selected_device_name"
        private const val KEY_CHANNEL_DEVICE_ID = "channel_device_id"
        private const val KEY_LOGGED_IN = "logged_in"
        private const val KEY_ACCOUNT = "account_hint"
        private const val KEY_NICKNAME = "nickname"
        private const val KEY_USER_AGENT = "user_agent"
        private const val KEY_MODEL = "selected_model"
        private const val KEY_ENTERPRISE = "enterprise_id"
        private const val KEY_EXTREME_SAVER = "extreme_saver"
        private const val KEY_THEME_COLOR = "theme_color"
        private const val KEY_LANGUAGE = "language"
        private const val KEY_FONT_SCALE = "font_scale"
        private const val KEY_TTS = "tts_enabled"
        private const val KEY_HAPTICS = "haptics_enabled"

        /** 纯函数形式，便于 JVM 单测验证云上旧 key 兼容与本机设备隔离。 */
        internal fun scopeKey(
            prefix: String,
            baseUrl: String,
            accountHint: String,
            ctx: ExecContext
        ): String = if (!ctx.isLocal) "$prefix:${baseUrl}:${accountHint}"
        else "$prefix:${baseUrl}:${accountHint}:local:${ctx.deviceId}"
    }
}
