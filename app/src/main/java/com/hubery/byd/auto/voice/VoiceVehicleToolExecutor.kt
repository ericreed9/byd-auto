package com.hubery.byd.auto.voice

import org.json.JSONObject

data class VoiceToolExecutionOutcome(
    val output: VoiceToolCallOutput,
    val ok: Boolean,
    val badgeText: String,
    val shouldCloseSessionAfterReply: Boolean = false,
    val postCloseAction: (() -> Unit)? = null,
    val shouldReleaseAudioFocusAfterReply: Boolean = false,
    val postReplyAction: (() -> Unit)? = null
)

class VoiceVehicleToolExecutor(
    private val backend: VehicleControlBackend
) {
    fun execute(call: VoiceToolCallRequest): VoiceToolExecutionOutcome {
        val args = try {
            if (call.argumentsJson.isBlank()) JSONObject() else JSONObject(call.argumentsJson)
        } catch (e: Exception) {
            return outcome(
                callId = call.callId,
                ok = false,
                detail = "工具参数不是有效 JSON",
                badgeText = "参数解析失败"
            )
        }

        return when (call.name) {
            VoiceVehicleToolRegistry.TOOL_CONTROL_WINDOW -> executeWindow(call.callId, args)
            VoiceVehicleToolRegistry.TOOL_CONTROL_SUNROOF -> executeSunroof(call.callId, args)
            VoiceVehicleToolRegistry.TOOL_CONTROL_AC -> executeAc(call.callId, args)
            VoiceVehicleToolRegistry.TOOL_CONTROL_SYSTEM_UI -> executeSystemUi(call.callId, args)
            VoiceVehicleToolRegistry.TOOL_NAVIGATE_PRESET -> executeNavigate(call.callId, args)
            VoiceVehicleToolRegistry.TOOL_NAVIGATE_TO -> executeNavigateTo(call.callId, args)
            VoiceVehicleToolRegistry.TOOL_SELECT_SEARCH_RESULT -> executeSelectSearchResult(call.callId, args)
            VoiceVehicleToolRegistry.TOOL_OPEN_APP -> executeOpenApp(call.callId, args)
            VoiceVehicleToolRegistry.TOOL_PLAY_MUSIC -> executePlayMusic(call.callId, args)
            VoiceVehicleToolRegistry.TOOL_CONTROL_MEDIA -> executeControlMedia(call.callId, args)
            VoiceVehicleToolRegistry.TOOL_QUERY_STATUS -> executeQueryStatus(call.callId, args)
            VoiceVehicleToolRegistry.TOOL_END_SESSION -> outcome(
                callId = call.callId,
                ok = true,
                detail = "即将结束语音对话",
                badgeText = "对话即将结束",
                shouldCloseSessionAfterReply = true
            )
            else -> outcome(
                callId = call.callId,
                ok = false,
                detail = "未注册的工具：${call.name}",
                badgeText = "未知指令"
            )
        }
    }

    private fun executeWindow(callId: String, args: JSONObject): VoiceToolExecutionOutcome {
        val target = WindowTarget.fromId(args.optString("target"))
            ?: return outcome(callId, false, "缺少或不支持的车窗目标参数 target", "车窗参数无效")
        val action = WindowAction.fromId(args.optString("action"))
            ?: return outcome(callId, false, "缺少或不支持的车窗动作参数 action", "车窗参数无效")
        if (!isConfirmed(args)) {
            return needsConfirmation(callId, "${action.verb}${target.displayName}")
        }

        val op = backend.controlWindow(target, action)
        return outcome(callId, op.ok, op.message, op.message)
    }

    private fun executeSunroof(callId: String, args: JSONObject): VoiceToolExecutionOutcome {
        val part = SunroofPart.fromId(args.optString("part"))
            ?: return outcome(callId, false, "缺少或不支持的部件参数 part", "天窗参数无效")
        val action = SunroofAction.fromId(args.optString("action"))
            ?: return outcome(callId, false, "缺少或不支持的动作参数 action", "天窗参数无效")
        if (!isConfirmed(args)) {
            return needsConfirmation(callId, "${action.verb}${part.displayName}")
        }

        val op = backend.controlSunroof(part, action)
        return outcome(callId, op.ok, op.message, op.message)
    }

    private fun isConfirmed(args: JSONObject): Boolean = args.optBooleanOrNull("confirmed") == true

    private fun needsConfirmation(callId: String, summary: String): VoiceToolExecutionOutcome {
        val payload = JSONObject()
            .put("ok", false)
            .put("needs_confirmation", true)
            .put("detail", "尚未执行：$summary。请先向用户复述该操作并询问是否确认；用户明确回答确认后，再调用本工具并传入 confirmed=true。")
            .toString()
        return VoiceToolExecutionOutcome(
            output = VoiceToolCallOutput(callId = callId, resultText = payload),
            ok = false,
            badgeText = "等待确认"
        )
    }

    private fun executeAc(callId: String, args: JSONObject): VoiceToolExecutionOutcome {
        val request = AcControlRequest(
            power = args.optBooleanOrNull("power"),
            driverTemp = args.optIntOrNull("driver_temp"),
            passengerTemp = args.optIntOrNull("passenger_temp"),
            driverTempDelta = args.optIntOrNull("driver_temp_delta"),
            passengerTempDelta = args.optIntOrNull("passenger_temp_delta"),
            windLevel = args.optIntOrNull("wind_level"),
            windLevelDelta = args.optIntOrNull("wind_level_delta"),
            cycleMode = args.optNonBlankString("cycle_mode"),
            windMode = args.optNonBlankString("wind_mode"),
            autoMode = args.optBooleanOrNull("auto_mode"),
            defrostFront = args.optBooleanOrNull("defrost_front"),
            defrostRear = args.optBooleanOrNull("defrost_rear"),
            ventilation = args.optBooleanOrNull("ventilation"),
            compressor = args.optBooleanOrNull("compressor"),
            maxCooling = args.optBooleanOrNull("max_cooling"),
            dualZoneSync = args.optBooleanOrNull("dual_zone_sync")
        )
        if (!request.hasAnyField()) {
            return outcome(callId, false, "请至少指定一个空调控制参数", "空调参数为空")
        }
        val op = backend.controlAc(request)
        return outcome(callId, op.ok, op.message, op.message)
    }

    private fun executeSystemUi(callId: String, args: JSONObject): VoiceToolExecutionOutcome {
        val rawAction = args.optNonBlankString("action")
            ?: return outcome(callId, false, "缺少系统界面动作 action", "系统动作缺失")
        val action = SystemUiAction.fromId(rawAction)
            ?: return outcome(callId, false, "不支持的系统界面动作 action：$rawAction", "系统动作无效")
        val firstApp = args.optNonBlankString("first_app")
        val secondApp = args.optNonBlankString("second_app")
        val op = backend.controlSystemUi(action, firstApp, secondApp)
        return outcome(
            callId,
            op.ok,
            op.message,
            op.message,
            op.closeSessionAfterReply,
            op.postCloseAction,
            op.releaseAudioFocusAfterReply,
            op.postReplyAction
        )
    }

    private fun executeNavigate(callId: String, args: JSONObject): VoiceToolExecutionOutcome {
        val destination = NavPreset.fromId(args.optString("destination"))
            ?: return outcome(callId, false, "缺少或不支持的目的地 destination", "导航参数无效")
        val op = backend.navigatePreset(destination)
        return outcome(callId, op.ok, op.message, op.message)
    }

    private fun executeNavigateTo(callId: String, args: JSONObject): VoiceToolExecutionOutcome {
        val rawAction = args.optNonBlankString("action") ?: "navigate"
        val action = NavAction.fromId(rawAction)
            ?: return outcome(callId, false, "不支持的导航动作 action：$rawAction", "导航参数无效")
        val destination = args.optNonBlankString("destination")
        if ((action == NavAction.NAVIGATE || action == NavAction.SEARCH_NEARBY) && destination == null) {
            return outcome(callId, false, "缺少目的地或搜索关键词 destination", "导航目的地缺失")
        }
        val op = backend.navigateTo(action, destination)
        return outcome(
            callId,
            op.ok,
            op.message,
            op.message,
            op.closeSessionAfterReply,
            op.postCloseAction,
            op.releaseAudioFocusAfterReply,
            op.postReplyAction
        )
    }

    private fun executeSelectSearchResult(callId: String, args: JSONObject): VoiceToolExecutionOutcome {
        val index = if (args.has("index") && !args.isNull("index")) args.optInt("index", -1) else -1
        if (index < 1) {
            return outcome(callId, false, "缺少或无效的结果序号 index（应为 1 起始的整数）", "搜索结果序号无效")
        }
        val op = backend.selectSearchResult(index)
        return outcome(
            callId,
            op.ok,
            op.message,
            op.message,
            op.closeSessionAfterReply,
            op.postCloseAction,
            op.releaseAudioFocusAfterReply,
            op.postReplyAction
        )
    }

    private fun executeOpenApp(callId: String, args: JSONObject): VoiceToolExecutionOutcome {
        val appName = args.optNonBlankString("app_name")
            ?: return outcome(callId, false, "缺少应用名称参数 app_name", "应用名称缺失")
        val op = backend.openApp(appName)
        return outcome(
            callId,
            op.ok,
            op.message,
            op.message,
            op.closeSessionAfterReply,
            op.postCloseAction,
            op.releaseAudioFocusAfterReply,
            op.postReplyAction
        )
    }

    private fun executePlayMusic(callId: String, args: JSONObject): VoiceToolExecutionOutcome {
        val rawMode = args.optNonBlankString("mode") ?: "search"
        val mode = MusicPlayMode.fromId(rawMode)
            ?: return outcome(callId, false, "不支持的点歌模式 mode：$rawMode", "点歌参数无效")
        val song = args.optNonBlankString("song")
        val artist = args.optNonBlankString("artist")
        val keyword = args.optNonBlankString("keyword")
        val playlist = args.optNonBlankString("playlist")
        val app = args.optNonBlankString("app")

        if (mode == MusicPlayMode.SEARCH && song == null && artist == null && keyword == null) {
            return outcome(callId, false, "搜索点歌时请至少提供歌名 song、歌手 artist 或关键词 keyword", "点歌参数缺失")
        }
        if (mode == MusicPlayMode.PLAYLIST && playlist == null) {
            return outcome(callId, false, "播放歌单时缺少歌单名称 playlist", "歌单名称缺失")
        }

        val op = backend.playMusic(
            MusicPlayRequest(
                mode = mode,
                song = song,
                artist = artist,
                keyword = keyword,
                playlist = playlist,
                app = app
            )
        )
        return outcome(
            callId,
            op.ok,
            op.message,
            op.message,
            op.closeSessionAfterReply,
            op.postCloseAction,
            op.releaseAudioFocusAfterReply,
            op.postReplyAction
        )
    }

    private fun executeControlMedia(callId: String, args: JSONObject): VoiceToolExecutionOutcome {
        val rawAction = args.optNonBlankString("action")
            ?: return outcome(callId, false, "缺少媒体控制动作 action", "媒体参数无效")
        val action = MediaAction.fromId(rawAction)
            ?: return outcome(callId, false, "不支持的媒体控制动作 action：$rawAction", "媒体参数无效")
        val volumePercent = args.optIntOrNull("volume_percent")
        if (action == MediaAction.SET_VOLUME && volumePercent == null) {
            return outcome(callId, false, "设置音量时缺少 volume_percent 参数（0~100）", "音量参数缺失")
        }
        val step = args.optIntOrNull("step")
        val op = backend.controlMedia(action, volumePercent, step)
        return outcome(
            callId,
            op.ok,
            op.message,
            op.message,
            op.closeSessionAfterReply,
            op.postCloseAction,
            op.releaseAudioFocusAfterReply,
            op.postReplyAction
        )
    }

    private fun executeQueryStatus(callId: String, args: JSONObject): VoiceToolExecutionOutcome {
        val scope = StatusScope.fromId(args.optString("scope", "all"))
        val op = backend.queryVehicleStatus(scope)
        return outcome(callId, op.ok, op.message, "已查询车辆状态")
    }

    private fun outcome(
        callId: String,
        ok: Boolean,
        detail: String,
        badgeText: String,
        shouldCloseSessionAfterReply: Boolean = false,
        postCloseAction: (() -> Unit)? = null,
        shouldReleaseAudioFocusAfterReply: Boolean = false,
        postReplyAction: (() -> Unit)? = null
    ): VoiceToolExecutionOutcome {
        val payload = JSONObject()
            .put("ok", ok)
            .put("detail", detail)
            .toString()
        return VoiceToolExecutionOutcome(
            output = VoiceToolCallOutput(callId = callId, resultText = payload),
            ok = ok,
            badgeText = badgeText,
            shouldCloseSessionAfterReply = shouldCloseSessionAfterReply,
            postCloseAction = postCloseAction,
            shouldReleaseAudioFocusAfterReply = shouldReleaseAudioFocusAfterReply,
            postReplyAction = postReplyAction
        )
    }

    private fun JSONObject.optBooleanOrNull(key: String): Boolean? {
        if (!has(key) || isNull(key)) return null
        val value = opt(key)
        return when (value) {
            is Boolean -> value
            is String -> when (value.trim().lowercase()) {
                "true" -> true
                "false" -> false
                else -> null
            }
            else -> null
        }
    }

    private fun JSONObject.optIntOrNull(key: String): Int? {
        if (!has(key) || isNull(key)) return null
        val value = opt(key)
        return when (value) {
            is Number -> value.toInt()
            is String -> value.trim().toIntOrNull()
            else -> null
        }
    }

    private fun JSONObject.optNonBlankString(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key).trim().takeIf { it.isNotEmpty() }
    }
}
