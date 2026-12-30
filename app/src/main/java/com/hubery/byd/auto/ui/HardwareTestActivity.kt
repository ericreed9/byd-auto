package com.hubery.byd.auto.ui

import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.hubery.byd.auto.sdk.BYDAutoAcDevice
import com.hubery.byd.auto.sdk.BYDAutoDoorLockDevice
import com.hubery.byd.auto.sdk.BYDAutoSettingDevice
import com.hubery.byd.auto.sdk.BYDAutoTyreDevice
import com.hubery.byd.auto.util.FileLogger

class HardwareTestActivity : AppCompatActivity() {
    private lateinit var ac: BYDAutoAcDevice
    private lateinit var door: BYDAutoDoorLockDevice
    private lateinit var setting: BYDAutoSettingDevice
    private lateinit var tyre: BYDAutoTyreDevice
    private lateinit var statusText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        ac = BYDAutoAcDevice(this)
        door = BYDAutoDoorLockDevice(this)
        setting = BYDAutoSettingDevice(this)
        tyre = BYDAutoTyreDevice(this)

        val scroll = ScrollView(this)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
        }
        scroll.addView(layout)
        setContentView(scroll)

        statusText = TextView(this).apply {
            textSize = 14f
            setPadding(0, 0, 0, 32)
        }
        layout.addView(statusText)

        status("初始化完成。API是否可用:\nAC=${ac.isAvailable}\nDoor=${door.isAvailable}\nSetting=${setting.isAvailable}\nTyre=${tyre.isAvailable}")

        addButton(layout, "【空调】打开空调") {
            val ret = ac.start()
            status("空调打开结果: $ret")
        }
        addButton(layout, "【空调】关闭空调") {
            val ret = ac.stop()
            status("空调关闭结果: $ret")
        }

        addButton(layout, "【车门】读取门锁状态") {
            val main = door.getDoorLockStatus(BYDAutoDoorLockDevice.AREA_MAIN)
            val passenger = door.getDoorLockStatus(BYDAutoDoorLockDevice.AREA_PASSENGER)
            val rearLeft = door.getDoorLockStatus(BYDAutoDoorLockDevice.AREA_REAR_LEFT)
            val rearRight = door.getDoorLockStatus(BYDAutoDoorLockDevice.AREA_REAR_RIGHT)
            status("门锁状态(主/副/左后/右后): $main/$passenger/$rearLeft/$rearRight\nBYD SDK 未开放落锁/解锁控制接口")
        }

        addButton(layout, "【胎压】读取左前轮(0)胎压") {
            val p = tyre.getTyrePressureValue(0)
            status("左前轮胎压: $p")
        }

    }

    private fun status(msg: String) {
        statusText.text = msg
        FileLogger.i("HardwareTest", "[用户操作] $msg")
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun addButton(layout: LinearLayout, text: String, action: Runnable) {
        val btn = Button(this).apply {
            this.text = text
            setOnClickListener { action.run() }
        }
        layout.addView(btn)
    }
}
