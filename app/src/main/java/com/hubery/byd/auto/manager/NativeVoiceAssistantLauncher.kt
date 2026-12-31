package com.hubery.byd.auto.manager

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import com.hubery.byd.auto.util.FileLogger

/**
 * 原车小迪（原生语音助手）的停止与唤醒广播诊断。
 *
 * 原生语音键已被本应用的无障碍按键过滤吞掉，无法靠“透传按键”唤起原车语音。
 * 反编译真车语音包 BydAutoVoice（com.byd.autovoice）确认的唤醒机制：
 *  - 原生录音/唤醒引擎 RecorderPresenterImpl 动态注册了广播接收器，监听：
 *      android.media.AudioRecordControl.START_AUTO_VOICE_ACTION（车机框架在语音键/界面
 *      按钮触发时发出的广播，即“界面唤醒”的原生路径）
 *      com.notifyservice.START_AUTO_VOICE_ACTION（语音应用内的启动广播）
 *    收到后执行 restartAutoVoice：ACC=1 且麦克风未禁用时 setOneShot 并拉起语音 UI。
 *  - 该应用没有注册 android.intent.action.VOICE_COMMAND 等标准语音入口（真车实测
 *    `am start -a android.intent.action.VOICE_COMMAND` 报 unable to resolve）。
 *
 * 唤起原车语音走框架广播路径即可（唤醒词/车机界面按钮均可用），本模块负责：
 *  - 发 STOP 广播关闭前台运行的小迪（语音键单击）；
 *  - WakeMonitor 记录 START/STOP 广播时间线（诊断唤醒词恢复等场景）。
 */
object NativeVoiceAssistantLauncher {
    private const val TAG = "NativeVoiceLauncher"

    /** 车机框架语音启动广播（语音键/界面按钮的原生唤醒路径）。 */
    const val ACTION_FRAMEWORK_VOICE_START = "android.media.AudioRecordControl.START_AUTO_VOICE_ACTION"
    const val ACTION_FRAMEWORK_VOICE_STOP = "android.media.AudioRecordControl.STOP_AUTO_VOICE_ACTION"
    internal const val ACTION_AUTOVOICE_START = "com.notifyservice.START_AUTO_VOICE_ACTION"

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
