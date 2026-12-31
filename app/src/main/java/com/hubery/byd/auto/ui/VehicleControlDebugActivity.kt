package com.hubery.byd.auto.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Bundle
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.ColorRes
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.hubery.byd.auto.R
import com.hubery.byd.auto.util.FileLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 控车命令调试页：
 * - 列出秦 PLUS DM-i 支持的 BYD SDK 控车 setter，按设备分组；
 * - 每条命令直接下发并展示返回码、耗时和状态回读校验；
 * - 顶部展示设备可用性与完整状态回读，可复制测试报告。
 */
class VehicleControlDebugActivity : BaseActivity() {

    private enum class TestStatus(
        val label: String,
        val bgRes: Int,
        @ColorRes val fgRes: Int
    ) {
        NOT_TESTED("未测试", R.drawable.bg_cockpit_pill_neutral, R.color.cockpit_text_secondary),
        RUNNING("执行中", R.drawable.bg_cockpit_pill_blue, R.color.cockpit_blue_text),
        PASS("通过", R.drawable.bg_cockpit_pill_mint, R.color.cockpit_mint_text),
        SENT("已发送", R.drawable.bg_cockpit_pill_blue, R.color.cockpit_blue_text),
        MISMATCH("回读不一致", R.drawable.bg_cockpit_pill_amber, R.color.cockpit_amber_text),
        FAIL("失败", R.drawable.bg_cockpit_pill_coral, R.color.cockpit_coral_text),
        UNAVAILABLE("接口不可用", R.drawable.bg_cockpit_pill_coral, R.color.cockpit_coral_text)
    }

    private class CommandState(val params: IntArray) {
        var status: TestStatus = TestStatus.NOT_TESTED
        var detail: String = ""
    }

    private class RowViews(
        val statusView: TextView,
        val detailView: TextView
    )

    private data class CommandOutcome(
        val status: TestStatus,
        val detail: String
    )

    private lateinit var devices: DebugDevices
    private val states = LinkedHashMap<String, CommandState>()
    private val rowViews = HashMap<String, RowViews>()
    private var currentFilter: DebugGroup? = null
    private var refreshJob: Job? = null
    private var lastSnapshotLines: List<String> = emptyList()

    private lateinit var summaryView: TextView
    private lateinit var deviceContainer: LinearLayout
    private lateinit var statusContainer: LinearLayout
    private lateinit var filterRow: LinearLayout
    private lateinit var commandContainer: LinearLayout

    private val colorPrimary: Int
        get() = ContextCompat.getColor(this, R.color.cockpit_text_primary)
    private val colorSecondary: Int
        get() = ContextCompat.getColor(this, R.color.cockpit_text_secondary)
    private val colorMuted: Int
        get() = ContextCompat.getColor(this, R.color.cockpit_text_muted)
    private val colorAccentText: Int
        get() = ContextCompat.getColor(this, R.color.cockpit_blue_text)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        FileLogger.init(this)
        devices = DebugDevices(this)
        VehicleDebugCatalog.commands.forEach { spec ->
            states[spec.id] = CommandState(VehicleDebugCatalog.defaultParams(spec.params))
        }

        setContentView(buildRootView())
        rebuildFilterButtons()
        rebuildCommandList()
        updateSummary()
        scheduleStatusRefresh(0L)
    }

    override fun onResume() {
        super.onResume()
        if (::devices.isInitialized) {
            scheduleStatusRefresh(150L)
        }
    }

    // ==================== 页面构建 ====================

    private fun buildRootView(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_car_home)
            fitsSystemWindows = true
        }

        root.addView(buildHeader(), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(4), dp(14), dp(20))
        }
        scroll.addView(content, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            0,
            1f
        ))

        content.addView(buildStatusCard(), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        val filterScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        filterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        filterScroll.addView(filterRow, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        content.addView(filterScroll)

        commandContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        content.addView(commandContainer)
        return root
    }

    private fun buildHeader(): View {
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(6))
        }
        val backButton = makeButton("← 返回")
        backButton.setOnClickListener { finish() }
        header.addView(backButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            dp(34)
        ))

        val titleColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        titleColumn.addView(TextView(this).apply {
            text = "控车命令调试"
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(colorPrimary)
        })
        titleColumn.addView(TextView(this).apply {
            text = "全部 ${VehicleDebugCatalog.commands.size} 条 BYD SDK 控车命令 · 逐条下发 + 状态回读校验"
            textSize = 11.5f
            setTextColor(colorSecondary)
        })
        header.addView(titleColumn, LinearLayout.LayoutParams(
            0,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            1f
        ).apply { marginStart = dp(10) })
        return header
    }

    private fun buildStatusCard(): View {
        val card = MaterialCardView(this).apply {
            setCardBackgroundColor(ContextCompat.getColor(context, R.color.cockpit_bg_card))
            setStrokeColor(ContextCompat.getColor(context, R.color.cockpit_border_subtle))
            strokeWidth = dp(1)
            radius = dp(16).toFloat()
            cardElevation = 0f
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(11), dp(12), dp(11))
        }
        card.addView(body)

        body.addView(TextView(this).apply {
            text = "车辆状态与测试汇总"
            textSize = 15.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(colorPrimary)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) }
        })
        summaryView = TextView(this).apply {
            textSize = 12f
            setTextColor(colorSecondary)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        body.addView(summaryView)

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val refreshButton = makeButton("刷新状态", primary = true)
        refreshButton.setOnClickListener { scheduleStatusRefresh(0L) }
        val copyButton = makeButton("复制报告")
        copyButton.setOnClickListener { copyReport() }
        val clearButton = makeButton("清空结果")
        clearButton.setOnClickListener { clearResults() }
        actions.addView(refreshButton, weightedButtonParams(0, 10))
        actions.addView(copyButton, weightedButtonParams(6, 10))
        actions.addView(clearButton, weightedButtonParams(6, 10))
        body.addView(actions)

        deviceContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        deviceContainer.addView(TextView(this).apply {
            text = "正在检测设备接口…"
            textSize = 11.5f
            setTextColor(colorSecondary)
        })
        body.addView(deviceContainer)

        body.addView(TextView(this).apply {
            text = "点击命令或参数直接下发；返回码 >= 0 视为 SDK 已接受，带回读校验的命令等待约 300ms 后比对期望状态。请务必在驻车安全状态下测试。"
            textSize = 11.5f
            setTextColor(colorMuted)
            setLineSpacing(dp(1).toFloat(), 1f)
            setLayoutParams(LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) })
        })

        statusContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        statusContainer.addView(TextView(this).apply {
            text = "正在读取当前车辆状态…"
            textSize = 11.5f
            setTextColor(colorSecondary)
        })
        body.addView(statusContainer)
        return card
    }

    // ==================== 过滤与命令列表 ====================

    private fun rebuildFilterButtons() {
        filterRow.removeAllViews()
        val entries = mutableListOf<Pair<String, DebugGroup?>>("全部" to null)
        DebugGroup.values().forEach { group ->
            if (VehicleDebugCatalog.commands.any { it.group == group }) {
                entries += shortGroupLabel(group) to group
            }
        }
        entries.forEachIndexed { index, (label, group) ->
            val button = makeButton(label)
            button.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(32)
            ).apply { marginEnd = if (index == entries.lastIndex) 0 else dp(6) }
            val active = currentFilter == group
            button.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(
                    this,
                    if (active) R.color.cockpit_blue_fill else R.color.cockpit_bg_card_elevated
                )
            )
            button.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (active) R.color.cockpit_text_on_accent else R.color.cockpit_text_secondary
                )
            )
            button.setOnClickListener {
                if (currentFilter != group) {
                    currentFilter = group
                    rebuildFilterButtons()
                    rebuildCommandList()
                }
            }
            filterRow.addView(button)
        }
    }

    private fun shortGroupLabel(group: DebugGroup): String = when (group) {
        DebugGroup.AC -> "空调"
        DebugGroup.BODYWORK -> "车身"
        DebugGroup.DOOR_LOCK -> "门锁"
        DebugGroup.SETTING -> "设置"
    }

    private fun rebuildCommandList() {
        commandContainer.removeAllViews()
        rowViews.clear()
        val groups = currentFilter?.let { listOf(it) } ?: DebugGroup.values().toList()
        groups.forEach { group ->
            val specs = VehicleDebugCatalog.commands.filter { it.group == group }
            if (specs.isEmpty()) return@forEach
            commandContainer.addView(TextView(this).apply {
                text = "${group.label} · ${specs.size} 条"
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setTextColor(colorAccentText)
                setPadding(dp(2), dp(12), dp(2), dp(2))
            })
            specs.forEach { spec ->
                commandContainer.addView(buildCommandRow(spec))
            }
        }
    }

    private fun buildCommandRow(spec: DebugCommand): View {
        val state = states.getValue(spec.id)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_cockpit_inset_box)
            setPadding(dp(11), dp(9), dp(11), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        titleColumn.addView(TextView(this).apply {
            text = spec.title
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(colorPrimary)
        })
        titleColumn.addView(TextView(this).apply {
            text = spec.signature
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(colorMuted)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) }
        })
        topRow.addView(titleColumn, LinearLayout.LayoutParams(
            0,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            1f
        ))

        val statusView = TextView(this).apply {
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(9), 0, dp(9), 0)
            includeFontPadding = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(24)
            ).apply { marginStart = dp(8) }
        }
        topRow.addView(statusView)
        row.addView(topRow)

        if (spec.note.isNotBlank()) {
            row.addView(TextView(this).apply {
                text = spec.note
                textSize = 11.5f
                setTextColor(colorMuted)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(3) }
            })
        }

        val singleChoice = spec.params.size == 1 && spec.params[0] is DebugParam.Choice
        if (singleChoice) {
            val param = spec.params[0] as DebugParam.Choice
            val optionScroll = HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
            }
            val optionRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            param.options.forEachIndexed { index, option ->
                val optionButton = makeButton(option.label)
                optionButton.layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(32)
                ).apply { marginEnd = if (index == param.options.lastIndex) 0 else dp(6) }
                optionButton.setOnClickListener {
                    state.params[0] = option.value
                    executeCommand(spec)
                }
                optionRow.addView(optionButton)
            }
            optionScroll.addView(optionRow)
            row.addView(optionScroll)
        } else {
            spec.params.forEachIndexed { index, param ->
                row.addView(createParamControl(param, state.params.getOrElse(index) { 0 }) { newValue ->
                    state.params[index] = newValue
                })
            }
            val actionRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
            }
            val executeButton = makeButton("执行命令", primary = true)
            executeButton.setOnClickListener { executeCommand(spec) }
            actionRow.addView(executeButton, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(34)
            ))
            row.addView(actionRow)
        }

        val detailView = TextView(this).apply {
            textSize = 11.5f
            setTextColor(colorSecondary)
            setLineSpacing(dp(1).toFloat(), 1f)
            setLayoutParams(LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(5) })
        }
        row.addView(detailView)

        rowViews[spec.id] = RowViews(statusView, detailView)
        updateRowView(spec.id)
        return row
    }

    private fun createParamControl(
        param: DebugParam,
        initialValue: Int,
        onValueChanged: (Int) -> Unit
    ): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(5) }
        }
        row.addView(TextView(this).apply {
            text = param.label
            textSize = 11.5f
            setTextColor(colorSecondary)
            layoutParams = LinearLayout.LayoutParams(dp(58), ViewGroup.LayoutParams.WRAP_CONTENT)
        })
        when (param) {
            is DebugParam.Choice -> {
                var current = initialValue
                val selector = makeButton("")
                selector.layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(34)
                )
                fun render() {
                    selector.text = "${VehicleDebugCatalog.describeParamValue(param, current)}  ▾"
                    onValueChanged(current)
                }
                selector.setOnClickListener {
                    val currentIndex = param.options.indexOfFirst { it.value == current }
                    val nextIndex = if (currentIndex < 0) 0 else (currentIndex + 1) % param.options.size
                    current = param.options[nextIndex].value
                    render()
                }
                render()
                row.addView(selector)
            }
            is DebugParam.Number -> {
                var current = initialValue.coerceIn(param.minValue, param.maxValue)
                val valueView = TextView(this).apply {
                    textSize = 12f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(colorPrimary)
                    gravity = Gravity.CENTER
                }
                fun render() {
                    valueView.text = "${current}${param.unit}"
                    onValueChanged(current)
                }
                val minusButton = makeButton("−")
                minusButton.setOnClickListener {
                    current = (current - 1).coerceAtLeast(param.minValue)
                    render()
                }
                val plusButton = makeButton("+")
                plusButton.setOnClickListener {
                    current = (current + 1).coerceAtMost(param.maxValue)
                    render()
                }
                row.addView(minusButton, LinearLayout.LayoutParams(dp(36), dp(32)))
                row.addView(valueView, LinearLayout.LayoutParams(dp(64), ViewGroup.LayoutParams.WRAP_CONTENT))
                row.addView(plusButton, LinearLayout.LayoutParams(dp(36), dp(32)))
                render()
            }
        }
        return row
    }

    // ==================== 命令执行与校验 ====================

    private fun executeCommand(spec: DebugCommand) {
        val state = states[spec.id] ?: return
        if (state.status == TestStatus.RUNNING) return
        val values = state.params.copyOf()
        state.status = TestStatus.RUNNING
        state.detail = "正在下发…"
        updateRowView(spec.id)
        updateSummary()

        lifecycleScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCommand(spec, values)
            }
            state.status = outcome.status
            state.detail = outcome.detail
            updateRowView(spec.id)
            updateSummary()
            scheduleStatusRefresh(120L)
        }
    }

    private fun runCommand(spec: DebugCommand, values: IntArray): CommandOutcome {
        val startedAt = SystemClock.elapsedRealtime()
        fun finish(status: TestStatus, detail: String): CommandOutcome {
            val elapsed = SystemClock.elapsedRealtime() - startedAt
            return CommandOutcome(status, "$detail · 耗时 ${elapsed}ms")
        }

        if (!devices.isAvailable(spec.device)) {
            return finish(TestStatus.UNAVAILABLE, "接口不可用：${spec.device.label}设备未连接")
        }

        val execResult = try {
            spec.execute(devices, values)
        } catch (t: Throwable) {
            FileLogger.e(TAG, "[${spec.id}] execute exception", t)
            return finish(TestStatus.FAIL, "异常：${t.javaClass.simpleName}: ${t.message ?: ""}")
        }

        val parts = mutableListOf<String>()
        val paramText = VehicleDebugCatalog.describeParams(spec, values)
        if (paramText.isNotBlank()) parts += paramText

        val ret = execResult.returnCode
        if (ret != null && ret < 0) {
            parts += "ret=$ret"
            if (execResult.note.isNotBlank()) parts += execResult.note
            val detail = parts.joinToString(" · ")
            logResult(spec, "FAIL", detail)
            return finish(TestStatus.FAIL, "$detail · 指令被拒绝或方法未实现（详见日志）")
        }
        parts += if (ret == null) "无返回值" else "ret=$ret"
        if (execResult.note.isNotBlank()) parts += execResult.note

        var matched: Boolean? = null
        val verify = spec.verify
        if (verify != null) {
            if (spec.verifyDelayMs > 0 && spec.verifyDelayMs <= 2000L) {
                try {
                    Thread.sleep(spec.verifyDelayMs)
                } catch (_: InterruptedException) {
                }
            }
            try {
                val verifyResult = verify(devices, values)
                matched = verifyResult.matched
                if (verifyResult.detail.isNotBlank()) parts += verifyResult.detail
            } catch (t: Throwable) {
                FileLogger.e(TAG, "[${spec.id}] verify exception", t)
                parts += "回读异常：${t.javaClass.simpleName}"
                matched = false
            }
        }

        val status = when {
            matched == true -> TestStatus.PASS
            matched == false -> TestStatus.MISMATCH
            else -> TestStatus.SENT
        }
        val detail = parts.joinToString(" · ")
        logResult(spec, status.name, detail)
        return finish(status, detail)
    }

    private fun logResult(spec: DebugCommand, status: String, detail: String) {
        FileLogger.i(
            TAG,
            "[${spec.id}] ${spec.signature} => $status | $detail"
        )
    }

    private fun updateRowView(id: String) {
        val state = states[id] ?: return
        val views = rowViews[id] ?: return
        views.statusView.text = state.status.label
        views.statusView.setBackgroundResource(state.status.bgRes)
        views.statusView.setTextColor(ContextCompat.getColor(this, state.status.fgRes))
        if (state.detail.isBlank()) {
            views.detailView.visibility = View.GONE
        } else {
            views.detailView.visibility = View.VISIBLE
            views.detailView.text = state.detail
            views.detailView.setTextColor(
                when (state.status) {
                    TestStatus.FAIL, TestStatus.MISMATCH, TestStatus.UNAVAILABLE ->
                        ContextCompat.getColor(this, R.color.cockpit_amber_text)
                    TestStatus.PASS -> ContextCompat.getColor(this, R.color.cockpit_text_secondary)
                    else -> colorSecondary
                }
            )
        }
    }

    private fun clearResults() {
        states.values.forEach {
            it.status = TestStatus.NOT_TESTED
            it.detail = ""
        }
        rowViews.keys.toList().forEach { updateRowView(it) }
        updateSummary()
        Toast.makeText(this, "测试结果已清空", Toast.LENGTH_SHORT).show()
    }

    // ==================== 状态回读 ====================

    private fun scheduleStatusRefresh(delayMs: Long) {
        refreshJob?.cancel()
        refreshJob = lifecycleScope.launch {
            if (delayMs > 0) delay(delayMs)
            if (!::devices.isInitialized) return@launch
            val snapshot = withContext(Dispatchers.IO) {
                VehicleDebugCatalog.statusSnapshot(devices)
            }
            renderSnapshot(snapshot)
        }
    }

    private fun renderSnapshot(snapshot: DebugStatusSnapshot) {
        lastSnapshotLines = snapshot.lines
        renderDeviceChips(snapshot.availability)
        statusContainer.removeAllViews()
        snapshot.lines.forEachIndexed { index, line ->
            statusContainer.addView(TextView(this).apply {
                text = line
                textSize = 11.5f
                setTextColor(colorSecondary)
                setLineSpacing(dp(1).toFloat(), 1f)
                setLayoutParams(LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = if (index == 0) 0 else dp(3) })
            })
        }
    }

    private fun renderDeviceChips(availability: List<Pair<DebugDevice, Boolean>>) {
        deviceContainer.removeAllViews()
        availability.chunked(4).forEach { rowItems ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4) }
            }
            rowItems.forEachIndexed { index, (device, available) ->
                val chip = TextView(this).apply {
                    text = "${device.label} ${if (available) "✓" else "✗"}"
                    textSize = 11.5f
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(ContextCompat.getColor(context, if (available) R.color.cockpit_mint_text else R.color.cockpit_coral_text))
                    setBackgroundResource(
                        if (available) R.drawable.bg_cockpit_pill_mint
                        else R.drawable.bg_cockpit_pill_coral
                    )
                }
                row.addView(chip, LinearLayout.LayoutParams(0, dp(26), 1f).apply {
                    marginStart = if (index == 0) 0 else dp(5)
                })
            }
            deviceContainer.addView(row)
        }
    }

    // ==================== 汇总与报告 ====================

    private fun updateSummary() {
        if (!::summaryView.isInitialized) return
        summaryView.text = buildSummaryText()
    }

    private fun buildSummaryText(): String {
        val all = states.values
        val running = all.count { it.status == TestStatus.RUNNING }
        val pass = all.count { it.status == TestStatus.PASS }
        val sent = all.count { it.status == TestStatus.SENT }
        val abnormal = all.count {
            it.status == TestStatus.FAIL ||
                it.status == TestStatus.MISMATCH ||
                it.status == TestStatus.UNAVAILABLE
        }
        val untested = all.count { it.status == TestStatus.NOT_TESTED }
        val tested = all.size - untested - running
        return buildString {
            append("共 ").append(all.size).append(" 条")
            append(" · 已测 ").append(tested)
            append(" · 通过 ").append(pass)
            append(" · 已发送 ").append(sent)
            append(" · 异常 ").append(abnormal)
            append(" · 未测 ").append(untested)
            if (running > 0) append(" · 执行中 ").append(running)
        }
    }

    private fun copyReport() {
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date())
        val report = buildString {
            appendLine("控车命令调试报告")
            appendLine("时间：$now")
            appendLine("汇总：${buildSummaryText()}")
            appendLine()
            appendLine("== 命令结果 ==")
            VehicleDebugCatalog.commands.forEach { spec ->
                val state = states.getValue(spec.id)
                val params = VehicleDebugCatalog.describeParams(spec, state.params)
                appendLine("${state.status.label} | ${spec.title} [${spec.id}]")
                appendLine("  ${spec.signature}" + if (params.isNotBlank()) " | $params" else "")
                if (state.detail.isNotBlank()) appendLine("  ${state.detail}")
            }
            appendLine()
            appendLine("== 当前车辆状态 ==")
            if (lastSnapshotLines.isEmpty()) {
                appendLine("（状态尚未读取）")
            } else {
                lastSnapshotLines.forEach { appendLine(it) }
            }
        }
        val clipboard = getSystemService(ClipboardManager::class.java)
        clipboard?.setPrimaryClip(ClipData.newPlainText("vehicle-control-debug", report))
        Toast.makeText(this, "调试报告已复制到剪贴板", Toast.LENGTH_SHORT).show()
        FileLogger.i(TAG, "调试报告已复制，${buildSummaryText()}")
    }

    // ==================== 小工具 ====================

    private fun makeButton(text: String, primary: Boolean = false): MaterialButton {
        return MaterialButton(this).apply {
            this.text = text
            isAllCaps = false
            textSize = 11.5f
            setTextColor(
                ContextCompat.getColor(
                    this@VehicleControlDebugActivity,
                    if (primary) R.color.cockpit_text_on_accent else R.color.cockpit_text_primary
                )
            )
            backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(
                    this@VehicleControlDebugActivity,
                    if (primary) R.color.cockpit_blue_fill else R.color.cockpit_bg_card_elevated
                )
            )
            setStrokeColor(
                ColorStateList.valueOf(
                    ContextCompat.getColor(
                        this@VehicleControlDebugActivity,
                        if (primary) R.color.cockpit_blue_fill else R.color.cockpit_border_strong
                    )
                )
            )
            strokeWidth = dp(1)
            cornerRadius = dp(10)
            insetTop = 0
            insetBottom = 0
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setPadding(dp(10), 0, dp(10), 0)
            elevation = 0f
            stateListAnimator = null
        }
    }

    private fun weightedButtonParams(startMarginDp: Int, endMarginDp: Int): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(0, dp(36), 1f).apply {
            marginStart = dp(startMarginDp)
            marginEnd = dp(endMarginDp)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val TAG = "VehicleDebug"
    }
}
