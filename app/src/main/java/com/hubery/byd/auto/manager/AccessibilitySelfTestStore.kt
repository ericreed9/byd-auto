package com.hubery.byd.auto.manager

import android.content.Context

/**
 * 无障碍自愈自测的跨进程标记。
 *
 * 自测会触发 `am force-stop` 杀掉本进程再重新拉起，内存状态无法保留，
 * 因此用 SharedPreferences 记录「已发起一次自测」，由重启后的 MainActivity
 * 消费该标记并观察无障碍服务是否自动重新绑定，最后在界面给出明确结论。
 */
internal object AccessibilitySelfTestStore {
    private const val PREFS_NAME = "byd_accessibility_selftest"
    private const val KEY_PENDING_STARTED_AT = "pending_started_at"
    private const val PENDING_MAX_AGE_MS = 120_000L

    fun markStarted(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_PENDING_STARTED_AT, System.currentTimeMillis())
            .apply()
    }

    /**
     * 消费待判定的自测标记；仅当标记仍新鲜（未超时的残留）时返回 true。
     * 无论是否新鲜都会清除，避免影响后续正常启动。
     */
    fun consumePending(context: Context): Boolean {
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val startedAt = prefs.getLong(KEY_PENDING_STARTED_AT, 0L)
        if (startedAt <= 0L) return false
        prefs.edit().remove(KEY_PENDING_STARTED_AT).apply()
        return isFreshPending(startedAt, System.currentTimeMillis(), PENDING_MAX_AGE_MS)
    }

    fun clear(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_PENDING_STARTED_AT)
            .apply()
    }

    /** 纯逻辑：判断自测标记是否仍在有效时间窗内。 */
    fun isFreshPending(startedAt: Long, now: Long, maxAgeMs: Long = PENDING_MAX_AGE_MS): Boolean {
        return startedAt > 0L && now >= startedAt && now - startedAt <= maxAgeMs
    }
}
