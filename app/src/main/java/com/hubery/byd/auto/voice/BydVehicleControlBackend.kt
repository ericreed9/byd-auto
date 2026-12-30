package com.hubery.byd.auto.voice

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import com.hubery.byd.auto.manager.CarAppLauncher
import com.hubery.byd.auto.manager.CarMediaController
import com.hubery.byd.auto.manager.FloatAcWindowManager
import com.hubery.byd.auto.manager.FloatMinimalAcWindowManager
import com.hubery.byd.auto.manager.LockScreenManager
import com.hubery.byd.auto.manager.MapNavigationManager
import com.hubery.byd.auto.manager.RotationManager
import com.hubery.byd.auto.manager.SodaMusicVoiceController
import com.hubery.byd.auto.manager.VehicleStateManager
import com.hubery.byd.auto.sdk.BYDAutoAcDevice
import com.hubery.byd.auto.sdk.BYDAutoBodyworkDevice
import com.hubery.byd.auto.sdk.BYDAutoDoorLockDevice
import com.hubery.byd.auto.sdk.BYDAutoSettingDevice
import com.hubery.byd.auto.sdk.BYDAutoTyreDevice
import com.hubery.byd.auto.service.BYDCoreService
import com.hubery.byd.auto.service.NavBarAccessibilityService
import com.hubery.byd.auto.util.FileLogger

class BydVehicleControlBackend(context: Context) : VehicleControlBackend {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun controlWindow(target: WindowTarget, action: WindowAction): VehicleOpResult {
        val device = BYDCoreService.bodyworkDevice ?: BYDAutoBodyworkDevice(appContext)
        if (!device.isAvailable) {
            return VehicleOpResult(false, "当前设备未检测到比亚迪车身控制接口")
        }

        val state = when (action) {
            WindowAction.OPEN_FULL -> BYDAutoBodyworkDevice.WINDOW_OPEN_FULL
            WindowAction.OPEN_HALF -> BYDAutoBodyworkDevice.WINDOW_OPEN_HALF
            WindowAction.VENTILATE -> BYDAutoBodyworkDevice.WINDOW_VENTILATE
            WindowAction.CLOSE -> BYDAutoBodyworkDevice.WINDOW_CLOSE
            WindowAction.STOP -> BYDAutoBodyworkDevice.WINDOW_STOP
        }

        val ret = when (target) {
            WindowTarget.DRIVER -> device.setWindowState(BYDAutoBodyworkDevice.WINDOW_DRIVER, state)
            WindowTarget.PASSENGER -> device.setWindowState(BYDAutoBodyworkDevice.WINDOW_PASSENGER, state)
            WindowTarget.REAR_LEFT -> device.setWindowState(BYDAutoBodyworkDevice.WINDOW_REAR_LEFT, state)
            WindowTarget.REAR_RIGHT -> device.setWindowState(BYDAutoBodyworkDevice.WINDOW_REAR_RIGHT, state)
            WindowTarget.LEFT_SIDE -> combineResults(
                device.setWindowState(BYDAutoBodyworkDevice.WINDOW_DRIVER, state),
                device.setWindowState(BYDAutoBodyworkDevice.WINDOW_REAR_LEFT, state)
            )
            WindowTarget.RIGHT_SIDE -> combineResults(
                device.setWindowState(BYDAutoBodyworkDevice.WINDOW_PASSENGER, state),
                device.setWindowState(BYDAutoBodyworkDevice.WINDOW_REAR_RIGHT, state)
            )
            WindowTarget.ALL -> device.setAllWindowState(state, state, state, state)
        }

        FileLogger.i(TAG, "controlWindow target=${target.id} action=${action.id} ret=$ret")
        return if (ret >= 0) {
            VehicleOpResult(true, "已${action.verb}${target.displayName}")
        } else {
            VehicleOpResult(false, "${target.displayName}${action.verb}失败（错误码 $ret）")
        }
    }

    override fun controlSunroof(part: SunroofPart, action: SunroofAction): VehicleOpResult {
        val device = BYDCoreService.bodyworkDevice ?: BYDAutoBodyworkDevice(appContext)
        if (!device.isAvailable) {
            return VehicleOpResult(false, "当前设备未检测到比亚迪车身控制接口")
        }

        val ret = when (part) {
            SunroofPart.MOONROOF -> {
                val cmd = when (action) {
                    SunroofAction.OPEN -> BYDAutoBodyworkDevice.MOON_ROOF_OPEN
                    SunroofAction.OPEN_HALF -> BYDAutoBodyworkDevice.MOON_ROOF_OPEN_HALF
                    SunroofAction.VENTILATE -> BYDAutoBodyworkDevice.MOON_ROOF_VENTILATE
                    SunroofAction.CLOSE -> BYDAutoBodyworkDevice.MOON_ROOF_CLOSE
                    SunroofAction.STOP -> BYDAutoBodyworkDevice.MOON_ROOF_STOP
                }
                device.controlMoonRoof(cmd)
            }
        }

        FileLogger.i(TAG, "controlSunroof part=${part.id} action=${action.id} ret=$ret")
        return if (ret >= 0) {
            VehicleOpResult(true, "已${action.verb}${part.displayName}")
        } else {
            VehicleOpResult(false, "${part.displayName}${action.verb}失败（错误码 $ret）")
        }
    }

    override fun controlAc(request: AcControlRequest): VehicleOpResult {
        if (!request.hasAnyField()) {
            return VehicleOpResult(false, "未指定有效的空调控制参数")
        }
        val ac = BYDCoreService.acDevice ?: BYDAutoAcDevice(appContext)
        if (!ac.isAvailable) {
            return VehicleOpResult(false, "当前设备未检测到比亚迪空调控制接口")
        }

        val stateManager = VehicleStateManager.getInstance()
        val done = mutableListOf<String>()
        val failed = mutableListOf<String>()

        fun record(label: String, ret: Int, onSuccess: (() -> Unit)? = null) {
            if (ret >= 0) {
                onSuccess?.invoke()
                done.add(label)
            } else {
                failed.add("$label(码$ret)")
            }
        }

        request.power?.let { on ->
            record(if (on) "开启空调" else "关闭空调", if (on) ac.start() else ac.stop()) {
                stateManager.acStartState = if (on) BYDAutoAcDevice.AC_POWER_ON else BYDAutoAcDevice.AC_POWER_OFF
            }
        }

        // 主副驾温度固定同步：absolute 优先 driverTemp，delta 优先 driverTempDelta（兼容旧 passenger 字段）
        val requestedTemp = request.driverTemp ?: request.passengerTemp
        requestedTemp?.let { raw ->
            val temp = raw.coerceIn(BYDAutoAcDevice.TEMP_MIN_C, BYDAutoAcDevice.TEMP_MAX_C)
            record(
                "主副驾温度设为${temp}度",
                ac.setSyncTemperature(temp)
            ) {
                stateManager.acDriverTemp = temp
                stateManager.acPassengerTemp = temp
            }
        }

        val requestedDelta = request.driverTempDelta ?: request.passengerTempDelta
        if (requestedTemp == null && requestedDelta != null && requestedDelta != 0) {
            val base = resolveCurrentTemp(ac, BYDAutoAcDevice.AREA_DRIVER, stateManager.acDriverTemp)
            val target = (base + requestedDelta).coerceIn(BYDAutoAcDevice.TEMP_MIN_C, BYDAutoAcDevice.TEMP_MAX_C)
            record(
                "主副驾温度调至${target}度",
                ac.setSyncTemperature(target)
            ) {
                stateManager.acDriverTemp = target
                stateManager.acPassengerTemp = target
            }
        }

        request.windLevel?.let { raw ->
            val level = raw.coerceIn(1, 7)
            record("风量设为${level}档", ac.setAcWindLevel(level)) {
                stateManager.acWindLevel = level
            }
        }

        request.windLevelDelta?.let { delta ->
            if (request.windLevel == null && delta != 0) {
                val rawCur = ac.getAcWindLevel()
                val base = when {
                    rawCur in 1..7 -> rawCur
                    stateManager.acWindLevel in 1..7 -> stateManager.acWindLevel
                    else -> 3
                }
                val target = (base + delta).coerceIn(1, 7)
                record("风量调至${target}档", ac.setAcWindLevel(target)) {
                    stateManager.acWindLevel = target
                }
            }
        }

        request.cycleMode?.let { mode ->
            val target = when (mode.trim().lowercase()) {
                "inner", "in", "inloop" -> BYDAutoAcDevice.AC_CYCLEMODE_INLOOP to "内循环"
                "outer", "out", "outloop" -> BYDAutoAcDevice.AC_CYCLEMODE_OUTLOOP to "外循环"
                else -> null
            }
            if (target != null) {
                record("切换为${target.second}", ac.setAcCycleMode(target.first)) {
                    stateManager.acCycleMode = target.first
                }
            } else {
                failed.add("不支持的循环模式($mode)")
            }
        }

        request.windMode?.let { mode ->
            val target = when (mode.trim().lowercase()) {
                "face" -> BYDAutoAcDevice.AC_WINDMODE_FACE to "吹面"
                "foot" -> BYDAutoAcDevice.AC_WINDMODE_FOOT to "吹脚"
                "face_foot", "facefoot" -> BYDAutoAcDevice.AC_WINDMODE_FACEFOOT to "吹面吹脚"
                "defrost" -> BYDAutoAcDevice.AC_WINDMODE_DEFROST to "除雾吹风"
                "foot_defrost", "footdefrost" -> BYDAutoAcDevice.AC_WINDMODE_FOOTDEFROST to "吹脚除霜"
                "face_foot_defrost", "facefootdefrost" -> BYDAutoAcDevice.AC_WINDMODE_FACEFOOTDEFROST to "全面除霜"
                "face_defrost", "facedefrost" -> BYDAutoAcDevice.AC_WINDMODE_FACEDEFROST to "吹面除霜"
                else -> null
            }
            if (target != null) {
                record("出风设为${target.second}", ac.setAcWindMode(target.first)) {
                    stateManager.acWindMode = target.first
                }
            } else {
                failed.add("不支持的出风模式($mode)")
            }
        }

        request.autoMode?.let { auto ->
            val mode = if (auto) BYDAutoAcDevice.AC_CTRLMODE_AUTO else BYDAutoAcDevice.AC_CTRLMODE_MANUAL
            record(if (auto) "设为自动模式" else "设为手动模式", ac.setAcControlMode(mode)) {
                stateManager.acControlMode = mode
            }
        }

        request.defrostFront?.let { on ->
            val state = if (on) 1 else 0
            record(
                if (on) "开启前挡除霜" else "关闭前挡除霜",
                ac.setAcDefrostState(BYDAutoAcDevice.AC_DEFROST_FRONT, state)
            ) {
                stateManager.acDefrostFront = state
            }
        }

        request.defrostRear?.let { on ->
            val state = if (on) 1 else 0
            record(
                if (on) "开启后挡除霜" else "关闭后挡除霜",
                ac.setAcDefrostState(BYDAutoAcDevice.AC_DEFROST_REAR, state)
            ) {
                stateManager.acDefrostRear = state
            }
        }

        request.ventilation?.let { on ->
            val state = if (on) BYDAutoAcDevice.AC_VENTILATION_ON else BYDAutoAcDevice.AC_VENTILATION_OFF
            record(if (on) "开启空调通风" else "关闭空调通风", ac.setAcVentilationState(state)) {
                stateManager.acVentilationState = state
            }
        }

        request.compressor?.let { on ->
            val state = if (on) BYDAutoAcDevice.AC_COMPRESSOR_ON else BYDAutoAcDevice.AC_COMPRESSOR_OFF
            record(if (on) "开启压缩机制冷" else "关闭压缩机制冷", ac.setAcCompressorMode(state)) {
                stateManager.acCompressorMode = state
            }
        }

        request.maxCooling?.let { on ->
            val state = if (on) BYDAutoAcDevice.AC_MAX_COOLING_ON else BYDAutoAcDevice.AC_MAX_COOLING_OFF
            record(if (on) "开启最大制冷" else "关闭最大制冷", ac.setAcMaxCoolingState(state)) {
                stateManager.acMaxCooling = state
            }
        }

        request.dualZoneSync?.let { sync ->
            if (sync) {
                val base = resolveCurrentTemp(ac, BYDAutoAcDevice.AREA_DRIVER, stateManager.acDriverTemp)
                record("同步主副驾温度", ac.setSyncTemperature(base)) {
                    stateManager.acTempControlMode = BYDAutoAcDevice.AC_TEMPCTRL_SEPARATE_OFF
                    stateManager.acDriverTemp = base
                    stateManager.acPassengerTemp = base
                }
            } else {
                failed.add("主副驾温度固定同步，不支持双区独立")
            }
        }

        val summary = buildString {
            if (done.isNotEmpty()) append("已").append(done.joinToString("，"))
            if (failed.isNotEmpty()) {
                if (isNotEmpty()) append("；")
                append("失败：").append(failed.joinToString("，"))
            }
        }.ifEmpty { "未执行任何空调操作" }

        FileLogger.i(TAG, "controlAc summary=$summary")
        return VehicleOpResult(ok = failed.isEmpty() && done.isNotEmpty(), message = summary)
    }

    override fun controlSystemUi(
        action: SystemUiAction,
        firstApp: String?,
        secondApp: String?
    ): VehicleOpResult {
        FileLogger.i(TAG, "controlSystemUi action=${action.id} firstApp=$firstApp secondApp=$secondApp")
        return when (action) {
            SystemUiAction.HOME -> {
                if (NavBarAccessibilityService.isRunning) {
                    sendNavAccessibilityBroadcast(NavBarAccessibilityService.ACTION_PERFORM_HOME)
                    VehicleOpResult(true, "已回到桌面")
                } else {
                    val ok = runCatching {
                        val intent = Intent(Intent.ACTION_MAIN).apply {
                            addCategory(Intent.CATEGORY_HOME)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        appContext.startActivity(intent)
                    }.isSuccess
                    VehicleOpResult(ok, if (ok) "已回到桌面" else "回到桌面失败")
                }
            }
            SystemUiAction.BACK -> {
                if (!NavBarAccessibilityService.isRunning) {
                    return VehicleOpResult(false, "无障碍服务未运行，无法执行返回操作")
                }
                sendNavAccessibilityBroadcast(NavBarAccessibilityService.ACTION_PERFORM_BACK)
                VehicleOpResult(true, "已返回上一页")
            }
            SystemUiAction.RECENTS -> {
                if (!NavBarAccessibilityService.isRunning) {
                    return VehicleOpResult(false, "无障碍服务未运行，无法打开最近任务")
                }
                sendNavAccessibilityBroadcast(NavBarAccessibilityService.ACTION_PERFORM_RECENTS)
                VehicleOpResult(true, "已打开最近任务")
            }
            SystemUiAction.SPLIT_SCREEN -> handleSplitScreen(firstApp, secondApp)
            SystemUiAction.LOCK_SCREEN -> {
                VehicleOpResult(
                    ok = true,
                    message = "即将为您息屏",
                    closeSessionAfterReply = true,
                    postCloseAction = { LockScreenManager.performLockScreen(appContext) }
                )
            }
            SystemUiAction.OPEN_AC_PANEL -> {
                FloatAcWindowManager.show(appContext)
                VehicleOpResult(true, "已打开空调面板")
            }
            SystemUiAction.CLOSE_AC_PANEL -> {
                FloatAcWindowManager.hide()
                VehicleOpResult(true, "已关闭空调面板")
            }
            SystemUiAction.OPEN_AC_CLIMATE -> {
                FloatAcWindowManager.showClimate(appContext)
                VehicleOpResult(true, "已打开空调操作界面")
            }
            SystemUiAction.OPEN_AC_SETTINGS -> {
                FloatAcWindowManager.showSettings(appContext)
                VehicleOpResult(true, "已打开空调设置页")
            }
            SystemUiAction.OPEN_MINIMAL_AC_PANEL -> {
                FloatMinimalAcWindowManager.show(appContext)
                VehicleOpResult(true, "已打开极简空调浮窗")
            }
            SystemUiAction.CLOSE_MINIMAL_AC_PANEL -> {
                FloatMinimalAcWindowManager.hide()
                VehicleOpResult(true, "已关闭极简空调浮窗")
            }
            SystemUiAction.FORCE_LANDSCAPE_ON -> {
                RotationManager.forceLandscape(appContext)
                VehicleOpResult(true, "已开启强制横屏")
            }
            SystemUiAction.FORCE_LANDSCAPE_OFF -> {
                RotationManager.removeForceLandscape(appContext)
                VehicleOpResult(true, "已关闭强制横屏")
            }
        }
    }

    private fun handleSplitScreen(firstApp: String?, secondApp: String?): VehicleOpResult {
        if (!NavBarAccessibilityService.isRunning) {
            return VehicleOpResult(false, "无障碍服务未运行，无法执行分屏操作")
        }
        val first = firstApp?.trim()?.takeIf { it.isNotEmpty() }
        val second = secondApp?.trim()?.takeIf { it.isNotEmpty() }

        return when {
            first != null && second != null -> {
                val r1 = CarAppLauncher.launchAppByName(appContext, first)
                if (!r1.ok) {
                    return VehicleOpResult(false, r1.message)
                }
                mainHandler.postDelayed({
                    sendNavAccessibilityBroadcast(NavBarAccessibilityService.ACTION_PERFORM_SPLIT_SCREEN)
                    mainHandler.postDelayed({
                        CarAppLauncher.launchAppByName(appContext, second)
                    }, 550L)
                }, 450L)
                VehicleOpResult(true, "正在为您将「$first」和「$second」分屏显示")
            }
            first != null || second != null -> {
                val target = second ?: first!!
                sendNavAccessibilityBroadcast(NavBarAccessibilityService.ACTION_PERFORM_SPLIT_SCREEN)
                mainHandler.postDelayed({
                    CarAppLauncher.launchAppByName(appContext, target)
                }, 550L)
                VehicleOpResult(true, "正在切换分屏并打开「$target」")
            }
            else -> {
                sendNavAccessibilityBroadcast(NavBarAccessibilityService.ACTION_PERFORM_SPLIT_SCREEN)
                VehicleOpResult(true, "已切换分屏模式")
            }
        }
    }

    private fun sendNavAccessibilityBroadcast(actionStr: String): Boolean {
        return runCatching {
            val intent = Intent(actionStr).apply {
                setPackage(appContext.packageName)
            }
            appContext.sendBroadcast(intent)
        }.onFailure { error ->
            FileLogger.e(TAG, "Failed to send accessibility broadcast action=$actionStr", error)
        }.isSuccess
    }

    override fun navigatePreset(destination: NavPreset): VehicleOpResult {
        val ok = when (destination) {
            NavPreset.HOME -> MapNavigationManager.navigateHome(appContext)
            NavPreset.COMPANY -> MapNavigationManager.navigateToCompany(appContext)
        }
        FileLogger.i(TAG, "navigatePreset dest=${destination.id} ok=$ok")
        return if (ok) {
            VehicleOpResult(true, "已发起${destination.displayName}导航")
        } else {
            VehicleOpResult(false, "未找到可用的高德地图应用，无法发起${destination.displayName}导航")
        }
    }

    override fun navigateTo(action: NavAction, destination: String?): VehicleOpResult {
        val dest = destination?.trim().orEmpty()
        return when (action) {
            NavAction.NAVIGATE -> {
                if (dest.isEmpty()) {
                    return VehicleOpResult(false, "请告诉我需要导航的目的地")
                }
                val norm = dest.replace(Regex("\\s+"), "")
                when {
                    norm in setOf("家", "回家", "我的家") -> return navigatePreset(NavPreset.HOME)
                    norm in setOf("公司", "去公司", "单位") -> return navigatePreset(NavPreset.COMPANY)
                    norm.contains("附近") && norm.contains("充电") -> return navigateTo(NavAction.SEARCH_NEARBY, dest)
                }
                val isBydMap = MapNavigationManager.isBydAutoMapTarget(appContext)
                val ok = MapNavigationManager.navigateToKeyword(appContext, dest)
                FileLogger.i(TAG, "navigateTo action=navigate dest=$dest isBydMap=$isBydMap ok=$ok")
                if (ok) {
                    if (isBydMap) {
                        VehicleOpResult(
                            true,
                            "已在高德地图搜索「$dest」，搜索结果列表已显示。请语音询问用户要选择第几个结果（例如：找到了几个结果，请问您要去第几个），" +
                                "用户回答序号后立即调用 select_search_result 工具（第一个=1、第二个=2）完成导航。"
                        )
                    } else {
                        VehicleOpResult(true, "已发起前往「$dest」的导航")
                    }
                } else {
                    VehicleOpResult(false, "未找到可用的高德地图应用，无法导航到「$dest」")
                }
            }
            NavAction.SEARCH_NEARBY -> {
                if (dest.isEmpty()) {
                    return VehicleOpResult(false, "请告诉我要搜索的附近地点")
                }
                val isBydMap = MapNavigationManager.isBydAutoMapTarget(appContext)
                val isCharging = MapNavigationManager.isChargingKeyword(dest)
                val ok = MapNavigationManager.searchNearby(appContext, dest)
                FileLogger.i(TAG, "navigateTo action=search_nearby keyword=$dest isBydMap=$isBydMap isCharging=$isCharging ok=$ok")
                if (ok) {
                    if (isBydMap && isCharging) {
                        VehicleOpResult(true, "已在高德地图打开附近充电站搜索")
                    } else {
                        VehicleOpResult(true, "已在高德地图搜索附近的「$dest」")
                    }
                } else {
                    VehicleOpResult(false, "未找到可用的高德地图应用，无法搜索附近的「$dest」")
                }
            }
            NavAction.EXIT -> {
                val ok = MapNavigationManager.exitNavigation(appContext)
                FileLogger.i(TAG, "navigateTo action=exit ok=$ok")
                if (ok) {
                    VehicleOpResult(true, "已发送退出导航指令")
                } else {
                    VehicleOpResult(false, "当前高德地图版本不支持退出导航指令或未安装")
                }
            }
        }
    }

    override fun selectSearchResult(index: Int): VehicleOpResult {
        if (index < 1 || index > 11) {
            return VehicleOpResult(false, "序号超出范围，请说第 1 到第 11 个结果")
        }
        val poiIndex = index - 1
        val ok = MapNavigationManager.selectSearchResult(appContext, poiIndex)
        FileLogger.i(TAG, "selectSearchResult index=$index poiIndex=$poiIndex ok=$ok")
        return if (ok) {
            VehicleOpResult(true, "已选择第 $index 个结果，开始规划路线")
        } else {
            VehicleOpResult(
                false,
                "未找到可用的高德车机地图，无法选择搜索结果"
            )
        }
    }

    override fun openApp(appName: String): VehicleOpResult {
        val result = CarAppLauncher.launchAppByName(appContext, appName)
        return VehicleOpResult(ok = result.ok, message = result.message)
    }

    override fun playMusic(request: MusicPlayRequest): VehicleOpResult {
        if (!SodaMusicVoiceController.isSupportedMusicAppQuery(request.app)) {
            val targetApp = request.app?.trim().orEmpty()
            return VehicleOpResult(
                ok = false,
                message = "目前仅支持通过汽水音乐车机版直接点歌播放，暂不支持「$targetApp」直达点歌"
            )
        }
        if (!SodaMusicVoiceController.isInstalled(appContext)) {
            return VehicleOpResult(ok = false, message = "车机上未安装汽水音乐车机版")
        }

        val commandSpec: Triple<String, String, String> = when (request.mode) {
            MusicPlayMode.SEARCH -> {
                val param = SodaMusicVoiceController.buildSearchMusicParamJson(
                    song = request.song,
                    artist = request.artist,
                    keyword = request.keyword
                ) ?: return VehicleOpResult(false, "请告诉我歌名、歌手或想听的音乐类型")
                val label = SodaMusicVoiceController.formatSearchLabel(
                    song = request.song,
                    artist = request.artist,
                    keyword = request.keyword
                )
                Triple(
                    SodaMusicVoiceController.METHOD_SEARCH_MUSIC,
                    param,
                    "即将在汽水音乐为您播放$label"
                )
            }
            MusicPlayMode.RECOMMEND -> Triple(
                SodaMusicVoiceController.METHOD_PLAY_RECOMMEND,
                "{}",
                "即将在汽水音乐为您播放推荐歌曲"
            )
            MusicPlayMode.FAVORITE -> Triple(
                SodaMusicVoiceController.METHOD_PLAY_FAVORITE,
                "{}",
                "即将在汽水音乐为您播放我喜欢的歌曲"
            )
            MusicPlayMode.RECENT -> Triple(
                SodaMusicVoiceController.METHOD_PLAY_LATELY,
                "{}",
                "即将在汽水音乐为您播放最近听过的歌曲"
            )
            MusicPlayMode.PLAYLIST -> {
                val param = SodaMusicVoiceController.buildPlaylistParamJson(request.playlist)
                    ?: return VehicleOpResult(false, "请告诉我要播放的歌单名称")
                Triple(
                    SodaMusicVoiceController.METHOD_PLAY_MY_SONG_LIST,
                    param,
                    "即将在汽水音乐为您播放歌单「${request.playlist?.trim()}」"
                )
            }
        }

        val (method, paramJson, summary) = commandSpec
        val launched = SodaMusicVoiceController.launchToForeground(appContext)
        val launchedAtMs = if (launched) SystemClock.elapsedRealtime() else 0L
        FileLogger.i(TAG, "playMusic mode=${request.mode.id} method=$method launched=$launched param=$paramJson")

        return VehicleOpResult(
            ok = true,
            message = summary,
            closeSessionAfterReply = false,
            releaseAudioFocusAfterReply = true,
            postReplyAction = {
                SodaMusicVoiceController.scheduleOperationAfterWarmup(
                    context = appContext,
                    launchedAtMs = launchedAtMs,
                    method = method,
                    paramJson = paramJson
                )
            }
        )
    }

    override fun controlMedia(
        action: MediaAction,
        volumePercent: Int?,
        step: Int?
    ): VehicleOpResult {
        return when (action) {
            MediaAction.PLAY,
            MediaAction.NEXT,
            MediaAction.PREVIOUS -> {
                val keyCode = when (action) {
                    MediaAction.PLAY -> KeyEvent.KEYCODE_MEDIA_PLAY
                    MediaAction.NEXT -> KeyEvent.KEYCODE_MEDIA_NEXT
                    MediaAction.PREVIOUS -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                    else -> KeyEvent.KEYCODE_MEDIA_PLAY
                }
                FileLogger.i(TAG, "controlMedia action=${action.id} deferred after audio focus release")
                VehicleOpResult(
                    ok = true,
                    message = "即将为您${action.displayName}",
                    closeSessionAfterReply = false,
                    releaseAudioFocusAfterReply = true,
                    postReplyAction = {
                        CarMediaController.dispatchMediaKey(appContext, keyCode)
                    }
                )
            }
            MediaAction.PAUSE -> {
                val ok = CarMediaController.dispatchMediaKey(appContext, KeyEvent.KEYCODE_MEDIA_PAUSE)
                VehicleOpResult(ok, if (ok) "已暂停播放" else "发送暂停指令失败")
            }
            MediaAction.TOGGLE -> {
                val ok = CarMediaController.dispatchMediaKey(appContext, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                VehicleOpResult(ok, if (ok) "已切换播放状态" else "发送播放/暂停指令失败")
            }
            MediaAction.VOLUME_UP -> {
                val (ok, msg) = CarMediaController.adjustMediaVolume(appContext, isIncrease = true, step = step)
                VehicleOpResult(ok, msg)
            }
            MediaAction.VOLUME_DOWN -> {
                val (ok, msg) = CarMediaController.adjustMediaVolume(appContext, isIncrease = false, step = step)
                VehicleOpResult(ok, msg)
            }
            MediaAction.SET_VOLUME -> {
                if (volumePercent == null) {
                    return VehicleOpResult(false, "请指定要设置的音量百分比（0~100）")
                }
                val (ok, msg) = CarMediaController.setMediaVolumePercent(appContext, volumePercent)
                VehicleOpResult(ok, msg)
            }
            MediaAction.MUTE -> {
                val (ok, msg) = CarMediaController.setMediaMute(appContext, mute = true)
                VehicleOpResult(ok, msg)
            }
            MediaAction.UNMUTE -> {
                val (ok, msg) = CarMediaController.setMediaMute(appContext, mute = false)
                VehicleOpResult(ok, msg)
            }
            MediaAction.FAVORITE -> sendSodaControl(
                method = SodaMusicVoiceController.METHOD_COLLECT,
                successMsg = "已收藏当前歌曲",
                failMsg = "收藏当前歌曲失败"
            )
            MediaAction.UNFAVORITE -> sendSodaControl(
                method = SodaMusicVoiceController.METHOD_UNCOLLECT,
                successMsg = "已取消收藏当前歌曲",
                failMsg = "取消收藏失败"
            )
            MediaAction.MODE_SINGLE -> sendSodaControl(
                method = SodaMusicVoiceController.METHOD_SET_PLAY_PATTERN,
                paramJson = SodaMusicVoiceController.buildPlayPatternParamJson(
                    SodaMusicVoiceController.PATTERN_SINGLE
                ),
                successMsg = "已切换为单曲循环",
                failMsg = "切换单曲循环失败"
            )
            MediaAction.MODE_RANDOM -> sendSodaControl(
                method = SodaMusicVoiceController.METHOD_SET_PLAY_PATTERN,
                paramJson = SodaMusicVoiceController.buildPlayPatternParamJson(
                    SodaMusicVoiceController.PATTERN_RANDOM
                ),
                successMsg = "已切换为随机播放",
                failMsg = "切换随机播放失败"
            )
            MediaAction.MODE_LOOP -> sendSodaControl(
                method = SodaMusicVoiceController.METHOD_SET_PLAY_PATTERN,
                paramJson = SodaMusicVoiceController.buildPlayPatternParamJson(
                    SodaMusicVoiceController.PATTERN_LOOP
                ),
                successMsg = "已切换为列表循环",
                failMsg = "切换列表循环失败"
            )
        }
    }

    private fun sendSodaControl(
        method: String,
        paramJson: String = "{}",
        successMsg: String,
        failMsg: String
    ): VehicleOpResult {
        if (!SodaMusicVoiceController.isInstalled(appContext)) {
            return VehicleOpResult(false, "车机上未安装汽水音乐车机版")
        }
        val ok = SodaMusicVoiceController.sendControlBroadcast(appContext, method, paramJson)
        return VehicleOpResult(ok, if (ok) successMsg else failMsg)
    }

    override fun queryVehicleStatus(scope: StatusScope): VehicleOpResult {
        val state = VehicleStateManager.getInstance()
        val ac = BYDCoreService.acDevice ?: BYDAutoAcDevice(appContext)
        val body = BYDCoreService.bodyworkDevice ?: BYDAutoBodyworkDevice(appContext)
        val setting = BYDCoreService.settingDevice ?: BYDAutoSettingDevice(appContext)
        val doorLock = BYDCoreService.doorLockDevice ?: BYDAutoDoorLockDevice(appContext)
        val parts = mutableListOf<String>()

        if (scope == StatusScope.ALL || scope == StatusScope.AC) {
            if (!ac.isAvailable) {
                parts.add("空调：接口未连接")
            } else {
                val power = state.acStartState
                val driverTemp = if (state.acDriverTemp > 0) "${state.acDriverTemp}度" else "未知"
                val passengerTemp = if (state.acPassengerTemp > 0) "${state.acPassengerTemp}度" else "未知"
                val wind = if (state.acWindLevel > 0) "${state.acWindLevel}档" else "未知"
                val powerText = when (power) {
                    BYDAutoAcDevice.AC_POWER_ON -> "开启"
                    BYDAutoAcDevice.AC_POWER_OFF -> "关闭"
                    else -> "未知"
                }
                val cycleText = when (state.acCycleMode) {
                    BYDAutoAcDevice.AC_CYCLEMODE_INLOOP -> "内循环"
                    BYDAutoAcDevice.AC_CYCLEMODE_OUTLOOP -> "外循环"
                    else -> "未知"
                }
                val outsideRaw = ac.getTemprature(BYDAutoAcDevice.AREA_OUT)
                val outsideTemp = if (outsideRaw in -40..85) "${outsideRaw}度" else "未知"
                val acParts = mutableListOf(
                    "空调：$powerText",
                    "主驾$driverTemp，副驾$passengerTemp",
                    "车外$outsideTemp",
                    "风量$wind",
                    "出风${formatWindMode(ac.getAcWindMode())}",
                    cycleText,
                    "控制模式${formatAcControlMode(ac.getAcControlMode())}",
                    "温区${formatTempCtrlMode(ac.getAcTemperatureControlMode())}",
                    "压缩机${formatOnOff(ac.getAcCompressorMode())}",
                    "前除霜${formatOnOff(ac.getAcDefrostState(BYDAutoAcDevice.AC_DEFROST_FRONT))}",
                    "后除霜${formatOnOff(ac.getAcDefrostState(BYDAutoAcDevice.AC_DEFROST_REAR))}",
                    "通风${formatOnOff(ac.getAcVentilationState())}",
                    "最大制冷${formatOnOff(ac.getAcMaxCoolingState())}",
                    "远程时长${formatRemoteTime(ac.getAcRemoteCtrlTime())}"
                )
                parts.add(acParts.joinToString("，"))
            }
        }

        if (scope == StatusScope.ALL || scope == StatusScope.BATTERY) {
            if (!body.isAvailable) {
                if (scope == StatusScope.BATTERY) parts.add("电量：暂不可读取")
            } else {
                val battery = body.getBatteryCapacity()
                val extra = mutableListOf<String>()
                val powerValue = body.getBatteryPowerValue()
                if (powerValue >= 0) extra.add("电量值$powerValue")
                val voltage = formatVoltageLevel(body.getBatteryVoltageLevel())
                if (voltage != "未知") extra.add("电压等级$voltage")
                val energy = formatEnergyType(body.getEnergyType())
                if (energy != "未知") extra.add("能源类型$energy")
                if (battery in 0..100) {
                    val text = "电量：${battery}%" + if (extra.isEmpty()) "" else "，${extra.joinToString("，")}"
                    parts.add(text)
                } else if (scope == StatusScope.BATTERY) {
                    parts.add("电量：暂不可读取")
                }
            }
        }

        if (scope == StatusScope.ALL || scope == StatusScope.BODYWORK) {
            if (body.isAvailable) {
                val driverDoor = formatDoor(body.getDoorState(BYDAutoBodyworkDevice.DRIVER_DOOR))
                val passengerDoor = formatDoor(body.getDoorState(BYDAutoBodyworkDevice.PASSENGER_DOOR))
                val rearLeftDoor = formatDoor(body.getDoorState(BYDAutoBodyworkDevice.REAR_LEFT))
                val rearRightDoor = formatDoor(body.getDoorState(BYDAutoBodyworkDevice.REAR_RIGHT))
                val trunk = formatDoor(body.getDoorState(BYDAutoBodyworkDevice.TRUNK))
                val hood = formatDoor(body.getDoorState(BYDAutoBodyworkDevice.HOOD))
                parts.add(
                    "车身：主驾门$driverDoor，副驾门$passengerDoor，左后门$rearLeftDoor，右后门$rearRightDoor，" +
                        "后备箱$trunk，引擎盖$hood，报警${formatAlarm(body.getAlarmState())}，" +
                        "电源档${formatPowerLevel(body.getPowerLevel())}，系统${formatAutoSystem(body.getAutoSystemState())}，" +
                        "低电${formatLowPower(body.getFuelElecLowPower())}，" +
                        "雨感关窗${formatRainCloseWindow(body.getRainCloseWindow())}"
                )
            } else if (scope == StatusScope.BODYWORK) {
                parts.add("车身状态：接口未连接")
            }
        }

        if (scope == StatusScope.ALL || scope == StatusScope.LOCK) {
            if (doorLock.isAvailable) {
                parts.add(
                    "门锁：主驾${formatLock(doorLock.getDoorLockStatus(BYDAutoDoorLockDevice.AREA_MAIN))}，" +
                        "副驾${formatLock(doorLock.getDoorLockStatus(BYDAutoDoorLockDevice.AREA_PASSENGER))}，" +
                        "左后${formatLock(doorLock.getDoorLockStatus(BYDAutoDoorLockDevice.AREA_REAR_LEFT))}，" +
                        "右后${formatLock(doorLock.getDoorLockStatus(BYDAutoDoorLockDevice.AREA_REAR_RIGHT))}"
                )
            } else if (scope == StatusScope.LOCK) {
                parts.add("门锁：接口未连接")
            }
        }

        if (scope == StatusScope.ALL || scope == StatusScope.WINDOW) {
            if (body.isAvailable) {
                parts.add(
                    "车窗：主驾${readWindowText(body, BYDAutoBodyworkDevice.WINDOW_DRIVER)}，" +
                        "副驾${readWindowText(body, BYDAutoBodyworkDevice.WINDOW_PASSENGER)}，" +
                        "左后${readWindowText(body, BYDAutoBodyworkDevice.WINDOW_REAR_LEFT)}，" +
                        "右后${readWindowText(body, BYDAutoBodyworkDevice.WINDOW_REAR_RIGHT)}"
                )
            } else if (scope == StatusScope.WINDOW) {
                parts.add("车窗：接口未连接")
            }
        }

        if (scope == StatusScope.ALL || scope == StatusScope.SUNROOF) {
            if (body.isAvailable) {
                parts.add(
                    "天窗：开合${readSunroofText(body)}，" +
                        "配置${formatMoonRoofConfig(body.getMoonRoofConfig())}"
                )
            } else if (scope == StatusScope.SUNROOF) {
                parts.add("天窗：接口未连接")
            }
        }

        if (scope == StatusScope.ALL || scope == StatusScope.TYRE) {
            val tyre = BYDAutoTyreDevice(appContext)
            if (tyre.isAvailable) {
                val lf = tyre.getTyrePressureValue(BYDAutoTyreDevice.TYRE_LEFT_FRONT)
                val rf = tyre.getTyrePressureValue(BYDAutoTyreDevice.TYRE_RIGHT_FRONT)
                val lr = tyre.getTyrePressureValue(BYDAutoTyreDevice.TYRE_LEFT_REAR)
                val rr = tyre.getTyrePressureValue(BYDAutoTyreDevice.TYRE_RIGHT_REAR)
                val items = buildList {
                    if (lf > 0) add("左前$lf")
                    if (rf > 0) add("右前$rf")
                    if (lr > 0) add("左后$lr")
                    if (rr > 0) add("右后$rr")
                }
                if (items.isNotEmpty()) {
                    parts.add("胎压：${items.joinToString("，")}")
                } else if (scope == StatusScope.TYRE) {
                    parts.add("胎压：暂不可读取")
                }
            } else if (scope == StatusScope.TYRE) {
                parts.add("胎压：接口未连接")
            }
        }

        if (scope == StatusScope.ALL || scope == StatusScope.SETTINGS) {
            if (setting.isAvailable) {
                val settingParts = mutableListOf(
                    "蓝牙降风${formatOnOff(setting.getACBTWind())}",
                    "自动空调模式${formatAutoAir(setting.getACAutoAir())}",
                    "自动风量${formatAutoWind(setting.getACAutoWindLevel())}",
                    "驻车自动内循环${formatOnOff(setting.getACPauseCycle())}",
                    "隧道自动内循环${formatOnOff(setting.getACTunnelCycle())}",
                    "充电口${formatOnOff(setting.getChargingPort())}",
                    "双温区在线${formatOnline(setting.getDualTempAreaAcOnlineState())}"
                )
                val soc = setting.getSOCTarget()
                if (soc > 0) settingParts.add("SOC目标${soc}%")
                parts.add("车辆设置：${settingParts.joinToString("，")}")
            } else if (scope == StatusScope.SETTINGS) {
                parts.add("车辆设置：接口未连接")
            }
        }

        val ok = parts.isNotEmpty() && !(parts.size == 1 && parts[0].contains("接口未连接"))
        val message = if (parts.isNotEmpty()) parts.joinToString("；") else "当前未检测到可用的车辆状态接口"
        return VehicleOpResult(ok = ok, message = message)
    }

    private fun resolveCurrentTemp(ac: BYDAutoAcDevice, area: Int, cached: Int): Int {
        val raw = ac.getTemprature(area)
        return when {
            raw in BYDAutoAcDevice.TEMP_MIN_C..BYDAutoAcDevice.TEMP_MAX_C -> raw
            cached in BYDAutoAcDevice.TEMP_MIN_C..BYDAutoAcDevice.TEMP_MAX_C -> cached
            else -> 24
        }
    }

    private fun combineResults(first: Int, second: Int): Int {
        return when {
            first >= 0 && second >= 0 -> 0
            first < 0 -> first
            else -> second
        }
    }

    private fun formatOnOff(raw: Int): String = when (raw) {
        1 -> "开启"
        0 -> "关闭"
        else -> "未知"
    }

    private fun formatWindMode(raw: Int): String = when (raw) {
        BYDAutoAcDevice.AC_WINDMODE_FACE -> "吹面"
        BYDAutoAcDevice.AC_WINDMODE_FACEFOOT -> "吹面吹脚"
        BYDAutoAcDevice.AC_WINDMODE_FOOT -> "吹脚"
        BYDAutoAcDevice.AC_WINDMODE_FOOTDEFROST -> "吹脚除霜"
        BYDAutoAcDevice.AC_WINDMODE_DEFROST -> "除霜"
        BYDAutoAcDevice.AC_WINDMODE_FACEFOOTDEFROST -> "全面除霜"
        BYDAutoAcDevice.AC_WINDMODE_FACEDEFROST -> "吹面除霜"
        else -> "未知"
    }

    private fun formatAcControlMode(raw: Int): String = when (raw) {
        BYDAutoAcDevice.AC_CTRLMODE_AUTO -> "自动"
        BYDAutoAcDevice.AC_CTRLMODE_MANUAL -> "手动"
        else -> "未知"
    }

    private fun formatTempCtrlMode(raw: Int): String = when (raw) {
        BYDAutoAcDevice.AC_TEMPCTRL_SEPARATE_OFF -> "主副驾同步"
        BYDAutoAcDevice.AC_TEMPCTRL_SEPARATE_ON -> "双区独立"
        else -> "未知"
    }

    private fun formatRemoteTime(raw: Int): String = when (raw) {
        1 -> "10分钟"
        2 -> "15分钟"
        3 -> "20分钟"
        4 -> "25分钟"
        5 -> "30分钟"
        else -> "未知"
    }

    private fun formatLock(raw: Int): String = when (raw) {
        1 -> "已解锁"
        2 -> "已上锁"
        else -> "未知"
    }

    private fun formatAlarm(raw: Int): String = when (raw) {
        0 -> "关闭"
        1 -> "开启"
        else -> "未知"
    }

    private fun formatPowerLevel(raw: Int): String = when (raw) {
        0 -> "OFF"
        1 -> "ACC"
        2 -> "ON"
        3 -> "OK"
        4 -> "FAKE_OK"
        else -> "未知"
    }

    private fun formatAutoSystem(raw: Int): String = when (raw) {
        0 -> "正常"
        1 -> "设防"
        2 -> "启动设防"
        else -> "未知"
    }

    private fun formatLowPower(raw: Int): String = when (raw) {
        0 -> "正常"
        1 -> "燃油低"
        2 -> "电量低"
        3 -> "油电均低"
        else -> "未知"
    }

    private fun formatRainCloseWindow(raw: Int): String = when (raw) {
        1 -> "开启"
        2 -> "关闭"
        else -> "未知"
    }

    private fun formatEnergyType(raw: Int): String = when (raw) {
        1 -> "纯电"
        2 -> "混动"
        3 -> "燃油"
        else -> "未知"
    }

    private fun formatVoltageLevel(raw: Int): String = when (raw) {
        0 -> "低"
        1 -> "正常"
        else -> "未知"
    }

    private fun formatAutoAir(raw: Int): String = when (raw) {
        BYDAutoSettingDevice.AC_AUTO_AIR_ECONOMY -> "经济"
        BYDAutoSettingDevice.AC_AUTO_AIR_COMFORT -> "舒适"
        else -> "未知"
    }

    private fun formatAutoWind(raw: Int): String = when (raw) {
        BYDAutoSettingDevice.AC_AUTO_WIND_SMALL -> "小"
        BYDAutoSettingDevice.AC_AUTO_WIND_MEDIUM -> "中"
        BYDAutoSettingDevice.AC_AUTO_WIND_LARGE -> "大"
        else -> "未知"
    }

    private fun formatOnline(raw: Int): String = when (raw) {
        1 -> "在线"
        0 -> "未在线"
        else -> "未知"
    }

    private fun formatMoonRoofConfig(raw: Int): String = when (raw) {
        BYDAutoBodyworkDevice.MOON_ROOF_CONFIG_NONE -> "无"
        BYDAutoBodyworkDevice.MOON_ROOF_CONFIG_SUNSHADE -> "天窗带遮阳帘"
        BYDAutoBodyworkDevice.MOON_ROOF_CONFIG_SUNSHADE_PANEL -> "遮阳帘"
        BYDAutoBodyworkDevice.MOON_ROOF_CONFIG_ANTI_PINCH -> "防夹天窗"
        BYDAutoBodyworkDevice.MOON_ROOF_CONFIG_ELECTRIC -> "电动天窗"
        BYDAutoBodyworkDevice.MOON_ROOF_CONFIG_NO_SKYLIGHT -> "无天窗"
        BYDAutoBodyworkDevice.MOON_ROOF_CONFIG_OUTWARD_SUNSHADE -> "外掀天窗带遮阳帘"
        BYDAutoBodyworkDevice.MOON_ROOF_CONFIG_OUTWARD_SUNSHADE_REAR -> "外掀天窗带遮阳帘和后遮阳帘"
        else -> "未知"
    }

    private fun readWindowText(body: BYDAutoBodyworkDevice, area: Int): String {
        val percent = body.getWindowOpenPercent(area)
        if (percent in 0..100) {
            return when (percent) {
                0 -> "已关闭"
                100 -> "全开"
                else -> "打开${percent}%"
            }
        }
        return when (body.getWindowState(area)) {
            BYDAutoBodyworkDevice.WINDOW_STATE_CLOSE -> "已关闭"
            BYDAutoBodyworkDevice.WINDOW_STATE_OPEN_FULL -> "全开"
            BYDAutoBodyworkDevice.WINDOW_STATE_OPEN_HALF -> "半开"
            BYDAutoBodyworkDevice.WINDOW_STATE_VENTILATE -> "透气"
            BYDAutoBodyworkDevice.WINDOW_STATE_STOP -> "停止"
            else -> "未知"
        }
    }

    private fun readSunroofText(body: BYDAutoBodyworkDevice): String {
        return when (body.getSunroofPosition()) {
            BYDAutoBodyworkDevice.SUNROOF_POSITION_FULL_CLOSE -> "已关闭"
            BYDAutoBodyworkDevice.SUNROOF_POSITION_FULL_OPEN -> "全开"
            BYDAutoBodyworkDevice.SUNROOF_POSITION_HALF_OPEN -> "半开"
            BYDAutoBodyworkDevice.SUNROOF_POSITION_TILT_UP -> "起翘"
            BYDAutoBodyworkDevice.SUNROOF_POSITION_COMFORTABLE -> "舒适位"
            BYDAutoBodyworkDevice.SUNROOF_POSITION_STOP -> "停止"
            else -> when (body.getSunroofState()) {
                BYDAutoBodyworkDevice.SUNROOF_STATE_CLOSE -> "已关闭"
                BYDAutoBodyworkDevice.SUNROOF_STATE_OPEN -> "打开"
                BYDAutoBodyworkDevice.SUNROOF_STATE_TILT_UP -> "起翘"
                BYDAutoBodyworkDevice.SUNROOF_STATE_STOP -> "停止"
                else -> "未知"
            }
        }
    }

    private fun formatDoor(state: Int): String = when (state) {
        0 -> "已关"
        1 -> "未关"
        else -> "未知"
    }

    companion object {
        private const val TAG = "BydVehicleBackend"
    }
}
