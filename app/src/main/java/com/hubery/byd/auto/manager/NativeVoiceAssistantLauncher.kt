package com.hubery.byd.auto.manager

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.hubery.byd.auto.adb.LocalAdbClient
import com.hubery.byd.auto.util.FileLogger

/**
 * 拉起车机原生语音助手（原车小迪）。
 *
 * 原生语音键已被本应用的无障碍按键过滤吞掉，无法靠“透传按键”唤起原车语音。
 * 通过反编译真车语音包 BydAutoVoice（com.byd.autovoice）确认的唤醒机制：
 *  - 原生录音/唤醒引擎 RecorderPresenterImpl 动态注册了广播接收器，监听：
 *      android.media.AudioRecordControl.START_AUTO_VOICE_ACTION（车机框架在语音键/界面
 *      按钮触发时发出的广播，即“界面唤醒”的原生路径）
 *      com.notifyservice.START_AUTO_VOICE_ACTION（语音应用内的启动广播）
 *    收到后执行 restartAutoVoice：ACC=1 且麦克风未禁用时 setOneShot 并拉起语音 UI；
 *  - 该应用没有注册 android.intent.action.VOICE_COMMAND 等标准语音入口（真车实测
 *    `am start -a android.intent.action.VOICE_COMMAND` 报 unable to resolve）。
 *
 * 因此拉起顺序：
 *  1. 标准语音入口（兼容其他车机/通用场景）；
 *  2. 模拟车机框架发 AudioRecordControl.START_AUTO_VOICE_ACTION 广播（真车主路径）；
 *  3. com.notifyservice.START_AUTO_VOICE_ACTION 广播兜底；
 *  4. 本地 ADB shell `am broadcast` / `am start` 再兜底；
 *  5. 全部失败 Toast 提示，等待日志进一步定位。
 */
object NativeVoiceAssistantLauncher {
    private const val TAG = "NativeVoiceLauncher"

    /** 车机框架语音启动广播（语音键/界面按钮的原生唤醒路径）。 */
    const val ACTION_FRAMEWORK_VOICE_START = "android.media.AudioRecordControl.START_AUTO_VOICE_ACTION"
    const val ACTION_FRAMEWORK_VOICE_STOP = "android.media.AudioRecordControl.STOP_AUTO_VOICE_ACTION"
    private const val ACTION_AUTOVOICE_START = "com.notifyservice.START_AUTO_VOICE_ACTION"

    private val VOICE_ACTIONS = listOf(
        Intent.ACTION_VOICE_COMMAND,
        "android.speech.action.VOICE_SEARCH_HANDS_FREE",
        Intent.ACTION_ASSIST
    )

    fun launch(context: Context, sourceKeyCode: Int = -1) {
        val appContext = context.applicationContext
        Thread {
            val launched = launchInternal(appContext, sourceKeyCode)
            FileLogger.i(
                TAG,
                "Native voice assistant launch finished result=$launched sourceKey=$sourceKeyCode"
            )
            if (!launched) {
                Handler(Looper.getMainLooper()).post {
                    try {
                        Toast.makeText(appContext, "未能唤起原车语音，请上传日志排查", Toast.LENGTH_SHORT).show()
                    } catch (_: Exception) {
                    }
                }
            }
        }.start()
    }

    private fun launchInternal(appContext: Context, sourceKeyCode: Int): Boolean {
        for (action in VOICE_ACTIONS) {
            val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val target = resolveExternalActivity(appContext, intent) ?: continue
            if (startTarget(appContext, intent, target, action)) {
                return true
            }
        }
        // 真车（DiLink）主路径：模拟车机框架的语音启动广播
        if (sendWakeBroadcast(appContext, ACTION_FRAMEWORK_VOICE_START, sourceKeyCode)) {
            return true
        }
        if (sendWakeBroadcast(appContext, ACTION_AUTOVOICE_START, sourceKeyCode)) {
            return true
        }
        return launchViaLocalAdb(appContext, sourceKeyCode)
    }

    /** 选第一个注册了该 action 且不是本应用的可导出活动。 */
    private fun resolveExternalActivity(context: Context, intent: Intent): String? {
        return try {
            val pm = context.packageManager
            pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
                .asSequence()
                .mapNotNull { it.activityInfo }
                .filter { it.packageName != context.packageName }
                .filter { it.exported }
                .map { "${it.packageName}/${it.name}" }
                .firstOrNull()
        } catch (e: Exception) {
            FileLogger.e(TAG, "Resolve voice action ${intent.action} failed", e)
            null
        }
    }

    private fun startTarget(
        context: Context,
        intent: Intent,
        component: String,
        action: String
    ): Boolean {
        return try {
            val cn = android.content.ComponentName.unflattenFromString(component) ?: return false
            context.startActivity(intent.setComponent(cn))
            FileLogger.i(TAG, "Launched native voice via action=$action target=$component")
            true
        } catch (e: Exception) {
            FileLogger.e(TAG, "Start native voice $component failed", e)
            false
        }
    }

    /**
     * 发送语音唤醒广播。sendBroadcast 是 fire-and-forget，无法确认对端已处理；
     * 只要广播正常发出即视为已走通该路径，真车效果靠 [registerWakeMonitor] 的日志观察。
     */
    private fun sendWakeBroadcast(context: Context, action: String, sourceKeyCode: Int): Boolean {
        return try {
            context.sendBroadcast(Intent(action))
            FileLogger.i(TAG, "Sent native voice wake broadcast action=$action sourceKey=$sourceKeyCode")
            true
        } catch (e: Exception) {
            FileLogger.e(TAG, "Send wake broadcast $action failed", e)
            false
        }
    }

    private fun launchViaLocalAdb(context: Context, sourceKeyCode: Int): Boolean {
        return try {
            val adb = LocalAdbClient.getInstance(context)
            if (!adb.generateConnection()) {
                FileLogger.w(TAG, "Local adb not ready for native voice shell fallback")
                return false
            }
            val broadcastCmd = "am broadcast -a $ACTION_AUTOVOICE_START"
            val output = adb.exec(broadcastCmd)
            val broadcastOk = !PermissionAutoGrantShell.isCommandOutputFailure(output)
            FileLogger.i(
                TAG,
                "Shell am broadcast action=$ACTION_AUTOVOICE_START sourceKey=$sourceKeyCode" +
                    " -> ${output?.trim().orEmpty().lineSequence().firstOrNull().orEmpty()}"
            )
            if (broadcastOk) {
                return true
            }
            val startOutput = adb.exec("am start -a ${Intent.ACTION_VOICE_COMMAND}")
            val ok = !PermissionAutoGrantShell.isCommandOutputFailure(startOutput)
            FileLogger.i(
                TAG,
                "Shell am start native voice -> ${startOutput?.trim().orEmpty().lineSequence().firstOrNull().orEmpty()} ok=$ok"
            )
            ok
        } catch (e: Exception) {
            FileLogger.e(TAG, "Shell fallback for native voice failed", e)
            false
        }
    }

    /**
     * 关闭前台正在运行的原车小迪（模拟车机框架的停止广播）。
     * 反编译确认 RecorderPresenterImpl 与 START 一起注册了 STOP_AUTO_VOICE_ACTION。
     */
    fun stopNativeVoice(context: Context, source: String) {
        val appContext = context.applicationContext
        try {
            // 显式发给原车语音包；再补一条隐式兜底（动态接收器不限制发送方包名）
            appContext.sendBroadcast(
                Intent(ACTION_FRAMEWORK_VOICE_STOP).setPackage(NativeVoiceSessionTracker.NATIVE_VOICE_PACKAGE)
            )
            appContext.sendBroadcast(Intent(ACTION_FRAMEWORK_VOICE_STOP))
            NativeVoiceSessionTracker.onVoiceBroadcast(ACTION_FRAMEWORK_VOICE_STOP)
            FileLogger.i(TAG, "Sent native voice stop broadcast source=$source")
        } catch (e: Exception) {
            FileLogger.e(TAG, "Send native voice stop broadcast failed", e)
        }
    }

    /**
     * 监听并记录车机语音启动/停止广播，用于排查：
     *  - 双击语音键后框架/语音应用是否真的收到唤醒广播；
     *  - “界面按钮唤醒”走的是哪条广播路径；
     *  - 豆包会话结束（麦克风释放）后，框架是否重新下发 START 让原车唤醒词恢复。
     * 在无障碍服务连接时注册，随服务生命周期存活。
     */
    /** 进程级防重：无障碍服务反复断连重连时避免重复注册 receiver。 */
    @Volatile
    private var wakeMonitorRegistered = false

    fun registerWakeMonitor(context: Context) {
        if (wakeMonitorRegistered) return
        val appContext = context.applicationContext
        try {
            val filter = IntentFilter().apply {
                addAction(ACTION_FRAMEWORK_VOICE_START)
                addAction(ACTION_FRAMEWORK_VOICE_STOP)
                addAction(ACTION_AUTOVOICE_START)
                addAction("action_autovoice_wakeup_mictest")
            }
            androidx.core.content.ContextCompat.registerReceiver(
                appContext,
                object : android.content.BroadcastReceiver() {
                    override fun onReceive(ctx: Context, intent: Intent) {
                        FileLogger.i(
                            TAG,
                            "WakeMonitor action=${intent.action} pkg=${intent.`package`.orEmpty()}"
                        )
                        NativeVoiceSessionTracker.onVoiceBroadcast(intent.action)
                    }
                },
                filter,
                androidx.core.content.ContextCompat.RECEIVER_EXPORTED
            )
            wakeMonitorRegistered = true
            FileLogger.i(TAG, "Wake monitor registered")
        } catch (e: Exception) {
            FileLogger.e(TAG, "Register wake monitor failed", e)
        }
    }
}
