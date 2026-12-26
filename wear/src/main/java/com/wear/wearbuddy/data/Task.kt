package com.wear.wearbuddy.data

/** 任务在腕上的状态（由云端会话状态派生）。 */
enum class TaskStatus { WORKING, BLOCKED, DONE, FAILED, STOPPED }

/** 执行环境：云端沙箱，或已授权连接的远端电脑（本机模式）。 */
enum class ExecEnv { CLOUD, LOCAL }

/**
 * 官方「连接电脑」设备列表中的一台设备（`/v2/as/conversation-sync/devices/online`）。
 * `deviceType == "local"` 表示桌面端 WorkBuddy；`cloud` 表示手机等其他移动端。
 */
data class RemoteDevice(
    val id: String,
    val displayName: String,
    val deviceType: String = "local",
    val online: Boolean = false,
    val lastSeenAtMs: Long = 0L,
    val appVersion: String? = null,
    val remoteViewFlag: Int = 0
) {
    val isComputer: Boolean get() = deviceType == "local"
    val label: String get() = displayName.ifBlank { id.take(8) }
}

/** 当前会话的执行目标。LOCAL 时必须带有已选电脑的 deviceId。 */
data class ExecContext(
    val env: ExecEnv = ExecEnv.CLOUD,
    val deviceId: String? = null,
    val deviceName: String? = null
) {
    /** 本机模式下即为服务端 `clientContext.hostId` / `sourceDeviceId`。 */
    val hostId: String? get() = if (env == ExecEnv.LOCAL) deviceId else null

    val isLocal: Boolean get() = env == ExecEnv.LOCAL && !deviceId.isNullOrBlank()
}

/** 云端产物文件引用。 */
data class Artifact(
    val name: String,
    val uri: String,
    val mimeType: String? = null,
    val localPath: String? = null,
    val downloadUrl: String? = null
)

data class TaskResult(
    val points: List<String>,
    val files: List<Artifact> = emptyList()
)

data class Task(
    val id: String,
    val title: String,
    val status: TaskStatus,
    val env: ExecEnv,
    val doneSteps: Int,
    val totalSteps: Int,
    val result: TaskResult? = null,
    val error: String? = null,
    val unread: Boolean = false,
    /** 云端等待用户补充信息时的问题；非空即表示该任务被 askuser 阻塞。 */
    val ask: AskQuestion? = null,
    val messages: List<ChatMessage> = emptyList()
)

/** 会话里的一条消息。THOUGHT 为模型的思考过程分片。 */
enum class ChatRole { USER, ASSISTANT, THOUGHT, TOOL }

data class ChatMessage(
    val role: ChatRole,
    val text: String,
    val attachments: List<Artifact> = emptyList()
)

/** 云端可选模型。 */
data class RemoteModel(
    val id: String,
    val name: String,
    val isDefault: Boolean = false,
    val description: String? = null,
    val credits: String? = null
)

/** 账号已获授权的云端 Agent（只读总览）。 */
data class RemoteAgent(
    val id: String,
    val name: String,
    val description: String? = null,
    val enabled: Boolean = true
)

/** 每日签到状态。 */
data class CheckinInfo(
    val active: Boolean = true,
    val todayCheckedIn: Boolean = false,
    val streakDays: Int = 0,
    val dailyCredit: Int = 0,
    val todayCredit: Int = 0
)
