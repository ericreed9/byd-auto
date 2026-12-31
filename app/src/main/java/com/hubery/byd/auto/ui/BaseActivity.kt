package com.hubery.byd.auto.ui

import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import com.hubery.byd.auto.R

open class BaseActivity : AppCompatActivity() {

    private val railStatusHandler = Handler(Looper.getMainLooper())
    private val railStatusTicker = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            CockpitNavRailHelper.renderRailStatus(this@BaseActivity)
            railStatusHandler.postDelayed(this, RAIL_STATUS_REFRESH_MS)
        }
    }

    override fun onResume() {
        super.onResume()
        // 仅含常驻状态胶囊的页面（横屏 rail）启动秒级刷新
        if (findViewById<View>(R.id.rail_status_core) != null) {
            railStatusHandler.removeCallbacks(railStatusTicker)
            railStatusHandler.post(railStatusTicker)
        }
    }

    override fun onPause() {
        railStatusHandler.removeCallbacks(railStatusTicker)
        super.onPause()
    }

    protected fun isCarMode(): Boolean {
        return packageManager.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE) ||
                (resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_CAR
    }

    private companion object {
        const val RAIL_STATUS_REFRESH_MS = 1000L
    }
}
