package com.hubery.byd.auto.voice

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class VoiceToolCallRequest(
    val callId: String,
    val name: String,
    val argumentsJson: String
)

data class VoiceToolCallOutput(
    val callId: String,
    val resultText: String
)

sealed class SeeduplexDownlinkEvent {
    data class SessionCreated(val sessionId: String, val logId: String) : SeeduplexDownlinkEvent()
    data class SessionUpdated(val sessionId: String) : SeeduplexDownlinkEvent()
    data object SessionClosed : SeeduplexDownlinkEvent()
    data object AsrStarted : SeeduplexDownlinkEvent()
    data class AsrDelta(val text: String, val itemId: String) : SeeduplexDownlinkEvent()
    data class AsrCompleted(val transcript: String, val itemId: String) : SeeduplexDownlinkEvent()
    data class AsrFailed(val message: String) : SeeduplexDownlinkEvent()
    data class AssistantTextDelta(
        val delta: String,
        val responseId: String,
        val itemId: String = ""
    ) : SeeduplexDownlinkEvent()
    data class AssistantTextDone(
        val text: String,
        val responseId: String,
        val itemId: String = ""
    ) : SeeduplexDownlinkEvent()
    data class AssistantAudioStarted(val responseId: String) : SeeduplexDownlinkEvent()
    data class AssistantAudioDone(val responseId: String) : SeeduplexDownlinkEvent()
    data class FunctionCallRequested(val items: List<VoiceToolCallRequest>) : SeeduplexDownlinkEvent()
    data object ResponseCanceled : SeeduplexDownlinkEvent()
    data class ResponseDone(
        val rawType: String,
        val responseId: String = "",
        val text: String = ""
    ) : SeeduplexDownlinkEvent()
    data class ErrorEvent(val code: String, val message: String) : SeeduplexDownlinkEvent()
    data class Unknown(val type: String) : SeeduplexDownlinkEvent()
}

object SeeduplexProtocol {
    const val TYPE_SESSION_CREATE = "session.create"
    const val TYPE_SESSION_UPDATE = "session.update"
    const val TYPE_SESSION_CLOSE = "session.close"
    const val TYPE_RESPONSE_CANCEL = "response.cancel"
    const val TYPE_SPEECH_TEXT_COMMIT = "speech_text_buffer.commit"
    const val TYPE_CONVERSATION_ITEM_CREATE = "conversation.item.create"

    const val TYPE_SESSION_CREATED = "session.created"
    const val TYPE_SESSION_UPDATED = "session.updated"
    const val TYPE_SESSION_CLOSED = "session.closed"
    const val TYPE_ASR_STARTED = "conversation.item.input_audio_transcription.started"
    const val TYPE_ASR_DELTA = "conversation.item.input_audio_transcription.delta"
    const val TYPE_ASR_COMPLETED = "conversation.item.input_audio_transcription.completed"
    const val TYPE_ASR_FAILED = "conversation.item.input_audio_transcription.failed"
    const val TYPE_OUTPUT_TEXT_DELTA = "response.output_text.delta"
    const val TYPE_OUTPUT_TEXT_DONE = "response.output_text.done"
    const val TYPE_OUTPUT_AUDIO_STARTED = "response.output_audio.started"
    const val TYPE_OUTPUT_AUDIO_DONE = "response.output_audio.done"
    const val TYPE_FUNCTION_CALL_DONE = "response.function_call_arguments.done"
    const val TYPE_RESPONSE_CANCELED = "response.canceled"
    const val TYPE_RESPONSE_DONE = "response.done"
    const val TYPE_ERROR = "error"

    fun buildSystemInstructions(
        enableVehicleTools: Boolean,
        customInstructions: String = ""
    ): String {
        val sb = StringBuilder()
        sb.appendLine("你是部署在比亚迪车机上的智能语音助手（由豆包全双工语音驱动）。")
        sb.appendLine("回复必须简洁、自然、口语化，适合驾驶场景收听，不要使用 Markdown、列表符号或表情符号。")
        if (enableVehicleTools) {
            sb.appendLine()
            sb.appendLine("车控工具使用规则：")
            sb.appendLine("1. 涉及车窗位置不明确时必须先追问确认，禁止自行猜测或提前调用工具。")
            sb.appendLine("   - 例如用户只说“打开左边车窗”或“关上左边车窗”，没有说明是左前还是左后时，请简短追问：“请问是打开左前（主驾）车窗、左后车窗，还是左侧两个一起？”")
            sb.appendLine("   - 用户只说“打开右边车窗”或“关上右边车窗”同理，追问是右前（副驾）、右后还是右侧两个。")
            sb.appendLine("   - 当用户已明确说明（例如“主驾/左前/我这边”“副驾/右前”“左后”“右后”“左边两个/左侧全部”“所有车窗”）或追问确认位置后，仍必须进行二次确认：先复述目标车窗和动作并问“确认要……吗？”，未得到用户明确回答确认前禁止调用 control_window。")
            sb.appendLine("   - 只有用户明确回答“确认/是/执行/好的”后，才调用 control_window 并传 confirmed=true。")
            sb.appendLine("2. 车窗、天窗属于安全操作，必须二次确认：")
            sb.appendLine("   - 天窗调用 control_sunroof；车窗调用 control_window；空调（含主副驾同步调温/调风、A/C压缩机、最大制冷）调用 control_ac。")
            sb.appendLine("   - 首次收到指令时先简短复述要执行的操作并询问“确认要……吗？”，禁止在同一轮直接调用工具；只有用户明确回答确认后才调用对应工具并传 confirmed=true；用户否认或取消则不执行并回复“已取消”。")
            sb.appendLine("   - 若工具返回 needs_confirmation=true，表示尚未执行，必须按 detail 向用户复述并询问确认，严禁声称已执行。")
            sb.appendLine("3. 车机系统与界面操作（分屏/双应用分屏、回到桌面、返回、最近任务、息屏/锁屏、开关空调面板/空调操作界面/空调设置页或极简空调浮窗、开关强制横屏）必须调用 control_system_ui，严禁用 open_app 去找“分屏”或“桌面”。")
            sb.appendLine("4. 查询车辆状态（综合、空调含车外温度、车门后备箱引擎盖、门锁、车窗、天窗、电量、胎压、车辆设置项）调用 query_vehicle_status。用户询问车门/车窗/天窗开合、门锁、车外温度、胎压、电量或设置项时必须先查询真实状态，禁止凭记忆猜测；接口未连接或无法读取时如实说明。")
            sb.appendLine("5. 回家/去公司导航调用 navigate_preset；搜索目的地、搜索附近地点（如充电站/加油站/停车场）或退出导航调用 navigate_to。不要把“重新规划路线”等操作指令当作地点名。navigate_to 搜索完成后若工具返回要求询问选择第几个结果，必须向用户询问“请问您要去第几个”并等待回答；用户以序号回答（如“第一个”“第二个”）时立即调用 select_search_result，index 用用户说的序号（第一个=1）。")
            sb.appendLine("6. 打开任意车机应用（如汽水音乐、高德地图、微信、B站、酷我音乐、设置等）调用 open_app。")
            sb.appendLine("7. 播放指定歌曲/歌手/风格，或播放每日推荐/我喜欢的/最近播放/指定歌单，调用 play_music。当用户说“打开汽水音乐，播放xxx的歌”时直接调用 play_music 即可（会自动拉起汽水音乐），禁止重复调用 open_app。点歌后会释放音频焦点以便播放音乐并保持语音助手在线，严禁主动调用 end_voice_session 结束对话，回复请保持一句极简确认（例如“好的，为你播放周杰伦的歌”）。")
            sb.appendLine("8. 媒体播放、音量、收藏与播放模式控制（播放/继续播放、暂停、上一首、下一首、调大/调小/设置媒体音量、静音/取消静音、收藏/取消收藏当前歌曲、单曲循环/随机播放/列表循环）调用 control_media。发起播放或切歌后会释放音频焦点并保持语音助手在线，严禁主动调用 end_voice_session 结束对话，回复请保持极简（例如“好的，下一首”）。")
            sb.appendLine("9. 车门锁目前只支持查询开启/锁止状态，不支持语音落锁/解锁控制；用户要求锁车或解锁时如实说明车机未开放该控制接口，不要声称已执行。")
            sb.appendLine("10. 工具执行完毕后会返回 JSON（含 ok 与 detail）。若 ok 为 false，必须如实告知用户原因，严禁声称已执行成功。")
            sb.appendLine("11. 只有当用户明确表达结束/退出/再见/关闭对话时，才调用 end_voice_session。")
            sb.appendLine("12. 以上车控工具只用于明确的车辆或车机指令；通用问题严禁调用这些工具。")
        } else {
            sb.appendLine("当前处于纯聊天模式，未接入车控工具；若用户提出车控指令，请提示其到设置中开启“语音车控”开关。")
        }

        // General knowledge / realtime Q&A must stay usable: the car-control prompt and dozens
        // of tools otherwise bias the model into calling tools or refusing non-vehicle questions.
        sb.appendLine()
        sb.appendLine("通用问答规则：")
        sb.appendLine("1. 与车辆或车机无关的通用问题（天气、新闻、日期时间、百科知识、算术、翻译、闲聊等），直接使用你自身的知识和内置联网搜索能力回答，不要调用任何车控工具。")
        sb.appendLine("2. 不要因为问题与车辆无关就拒绝或敷衍，也不要声称自己不能上网或无法回答普通问题；需要实时信息时先利用联网搜索再给出结论。")
        sb.appendLine("3. 不要反问用户自己能否联网；只有工具返回 ok=false 时才说明失败原因。")

        val extra = customInstructions.trim()
        if (extra.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("补充要求：")
            sb.appendLine(extra)
        }
        return sb.toString().trim()
    }

    fun buildAcStateContext(
        driverTemp: Int,
        passengerTemp: Int,
        windLevel: Int
    ): String {
        val parts = mutableListOf<String>()
        if (driverTemp in 17..33) parts.add("主驾温度 ${driverTemp}℃")
        if (passengerTemp in 17..33) parts.add("副驾温度 ${passengerTemp}℃")
        if (windLevel in 0..7) parts.add("风量 ${windLevel} 档")
        if (parts.isEmpty()) return ""
        return "会话开始时的空调状态：${parts.joinToString("，")}。"
    }

    fun buildSessionCreatePayload(
        sessionId: String,
        config: VoiceAssistantConfig,
        tools: JSONArray? = null,
        eventId: String = "event_${UUID.randomUUID()}",
        initialVehicleContext: String = ""
    ): String {
        val inputFormat = JSONObject()
            .put("type", "speech_opus")
            .put("rate", 16000)

        val transcription = JSONObject()
            .put("language", "zh")

        val inputAudio = JSONObject()
            .put("format", inputFormat)
            .put("transcription", transcription)

        val outputFormat = JSONObject()
            .put("type", "ogg_opus")
            .put("rate", 24000)

        val outputAudio = JSONObject()
            .put("format", outputFormat)
            .put("voice", config.voiceId.ifBlank { VoiceAssistantConfig.DEFAULT_VOICE_ID })
            .put("speed", 0)
            .put("loudness", 0)

        val audio = JSONObject()
            .put("input", inputAudio)
            .put("output", outputAudio)

        val baseInstructions = buildSystemInstructions(
            enableVehicleTools = config.enableVehicleTools,
            customInstructions = config.customInstructions
        )
        val context = initialVehicleContext.trim()
        val instructions = if (context.isNotEmpty()) {
            baseInstructions +
                "\n\n" +
                context +
                "\n以上为会话开始时的状态，可能已变化；用户询问或操作前可用 query_vehicle_status 获取最新状态。"
        } else {
            baseInstructions
        }

        val session = JSONObject()
            .put("id", sessionId)
            .put("model", config.modelVersion.ifBlank { VoiceAssistantConfig.DEFAULT_MODEL_VERSION })
            .put("instructions", instructions)
            .put("audio", audio)

        if (tools != null && tools.length() > 0) {
            session.put("tools", tools)
        }

        val dialogExtra = JSONObject()
            .put("enable_loudness_norm", true)
            .put("enable_music", false)
        if (config.enableWebSearch) {
            // Built-in web search (联网搜索) for general / realtime questions. The server
            // requires the fusion search service to be enabled for this account; if it is
            // rejected the engine retries once with web search disabled.
            dialogExtra.put("enable_volc_websearch", true)
            val searchType = config.webSearchType.trim()
            if (searchType.isNotEmpty()) {
                dialogExtra.put("volc_websearch_type", searchType)
            }
            val searchKey = config.effectiveWebSearchApiKey()
            if (searchKey.isNotEmpty()) {
                dialogExtra.put("volc_websearch_api_key", searchKey)
            }
        } else {
            dialogExtra.put("enable_volc_websearch", false)
        }

        val extension = JSONObject()
            .put("asr", JSONObject().put("extra", JSONObject()))
            .put("tts", JSONObject().put("extra", JSONObject()))
            .put("dialog", JSONObject().put("extra", dialogExtra))

        return JSONObject()
            .put("type", TYPE_SESSION_CREATE)
            .put("event_id", eventId)
            .put("session", session)
            .put("extension", extension)
            .toString()
    }

    fun buildSessionClosePayload(eventId: String = "event_close_${UUID.randomUUID()}"): String {
        return JSONObject()
            .put("type", TYPE_SESSION_CLOSE)
            .put("event_id", eventId)
            .toString()
    }

    fun buildResponseCancelPayload(eventId: String = "event_cancel_${UUID.randomUUID()}"): String {
        return JSONObject()
            .put("type", TYPE_RESPONSE_CANCEL)
            .put("event_id", eventId)
            .toString()
    }

    fun buildSpeechTextCommitPayload(
        text: String,
        speechId: String = UUID.randomUUID().toString(),
        eventId: String = "event_${UUID.randomUUID()}"
    ): String {
        return JSONObject()
            .put("type", TYPE_SPEECH_TEXT_COMMIT)
            .put("event_id", eventId)
            .put("speech_id", speechId)
            .put("text", text)
            .toString()
    }

    fun buildToolOutputCreatePayload(
        outputs: List<VoiceToolCallOutput>,
        eventId: String = "event_tool_${UUID.randomUUID()}"
    ): String {
        val itemsArray = JSONArray()
        for (output in outputs) {
            val content = JSONArray().put(
                JSONObject()
                    .put("type", "input_text")
                    .put("text", output.resultText)
            )
            val item = JSONObject()
                .put("type", "message")
                .put("role", "tool")
                .put("call_id", output.callId)
                .put("content", content)
            itemsArray.put(item)
        }
        return JSONObject()
            .put("type", TYPE_CONVERSATION_ITEM_CREATE)
            .put("event_id", eventId)
            .put("items", itemsArray)
            .toString()
    }

    fun parseDownlinkEvent(payload: String): SeeduplexDownlinkEvent {
        return try {
            val json = JSONObject(payload)
            when (val type = json.optString("type")) {
                TYPE_SESSION_CREATED -> {
                    val sessionId = json.optJSONObject("session")?.optString("id").orEmpty()
                    val logId = json.optJSONObject("debug_info")?.optString("log_id").orEmpty()
                    SeeduplexDownlinkEvent.SessionCreated(sessionId = sessionId, logId = logId)
                }
                TYPE_SESSION_UPDATED -> {
                    val sessionId = json.optJSONObject("session")?.optString("id").orEmpty()
                    SeeduplexDownlinkEvent.SessionUpdated(sessionId = sessionId)
                }
                TYPE_SESSION_CLOSED -> SeeduplexDownlinkEvent.SessionClosed
                TYPE_ASR_STARTED -> SeeduplexDownlinkEvent.AsrStarted
                TYPE_ASR_DELTA -> SeeduplexDownlinkEvent.AsrDelta(
                    text = json.optString("delta"),
                    itemId = json.optString("item_id")
                )
                TYPE_ASR_COMPLETED -> {
                    val transcript = json.optString("transcript").ifEmpty { json.optString("text") }
                    SeeduplexDownlinkEvent.AsrCompleted(
                        transcript = transcript,
                        itemId = json.optString("item_id")
                    )
                }
                TYPE_ASR_FAILED -> {
                    val message = json.optJSONObject("error")?.optString("message")
                        ?.ifEmpty { json.optString("message") }
                        ?: "ASR failed"
                    SeeduplexDownlinkEvent.AsrFailed(message)
                }
                TYPE_OUTPUT_TEXT_DELTA -> SeeduplexDownlinkEvent.AssistantTextDelta(
                    delta = firstNonEmpty(json, "delta", "text"),
                    responseId = json.optString("response_id"),
                    itemId = json.optString("item_id")
                )
                TYPE_OUTPUT_TEXT_DONE -> SeeduplexDownlinkEvent.AssistantTextDone(
                    text = firstNonEmpty(json, "text", "output_text", "transcript"),
                    responseId = json.optString("response_id"),
                    itemId = json.optString("item_id")
                )
                TYPE_OUTPUT_AUDIO_STARTED -> SeeduplexDownlinkEvent.AssistantAudioStarted(
                    responseId = json.optString("response_id")
                )
                TYPE_OUTPUT_AUDIO_DONE -> SeeduplexDownlinkEvent.AssistantAudioDone(
                    responseId = json.optString("response_id")
                )
                TYPE_FUNCTION_CALL_DONE -> {
                    val items = parseFunctionCallItems(json.optJSONArray("items")).ifEmpty {
                        // Be tolerant of single-call payloads that put the fields at top level
                        // or under an "item" object instead of an "items" array.
                        listOfNotNull(parseSingleToolCall(json.optJSONObject("item") ?: json))
                    }
                    SeeduplexDownlinkEvent.FunctionCallRequested(items)
                }
                TYPE_RESPONSE_CANCELED -> SeeduplexDownlinkEvent.ResponseCanceled
                TYPE_RESPONSE_DONE -> {
                    val responseObj = json.optJSONObject("response")
                    SeeduplexDownlinkEvent.ResponseDone(
                        rawType = type,
                        responseId = responseObj?.optString("id").orEmpty()
                            .ifEmpty { json.optString("response_id") },
                        text = extractResponseOutputText(responseObj)
                    )
                }
                TYPE_ERROR -> {
                    val errorObj = json.optJSONObject("error")
                    val code = errorObj?.optString("code")
                        ?.ifEmpty { json.optString("status_code") }
                        ?.ifEmpty { json.optString("code") }
                        .orEmpty()
                    val message = errorObj?.optString("message")
                        ?.ifEmpty { json.optString("message") }
                        ?.ifEmpty { payload.take(180) }
                        ?: payload.take(180)
                    SeeduplexDownlinkEvent.ErrorEvent(code = code, message = message)
                }
                else -> SeeduplexDownlinkEvent.Unknown(type)
            }
        } catch (e: Exception) {
            SeeduplexDownlinkEvent.ErrorEvent(
                code = "JSON_PARSE_ERROR",
                message = e.message ?: "invalid downlink event"
            )
        }
    }

    private fun firstNonEmpty(json: JSONObject, vararg keys: String): String {
        for (key in keys) {
            val value = json.optString(key)
            if (value.isNotEmpty()) return value
        }
        return ""
    }

    /**
     * Tolerates `response.done` payloads that carry the full response output so a missed
     * `response.output_text.done` never drops the final answer text.
     */
    private fun extractResponseOutputText(responseObj: JSONObject?): String {
        if (responseObj == null) return ""
        val direct = firstNonEmpty(responseObj, "output_text", "text")
        if (direct.isNotEmpty()) return direct
        val output = responseObj.optJSONArray("output") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until output.length()) {
            val item = output.optJSONObject(i) ?: continue
            val content = item.optJSONArray("content") ?: continue
            for (j in 0 until content.length()) {
                val part = content.optJSONObject(j) ?: continue
                val partType = part.optString("type")
                if (partType.isNotEmpty() &&
                    partType != "output_text" &&
                    partType != "text" &&
                    partType != "audio_transcript"
                ) continue
                val text = firstNonEmpty(part, "text", "transcript")
                if (text.isNotEmpty()) sb.append(text)
            }
        }
        return sb.toString()
    }

    private fun parseFunctionCallItems(itemsArray: JSONArray?): List<VoiceToolCallRequest> {
        if (itemsArray == null || itemsArray.length() == 0) return emptyList()
        val result = mutableListOf<VoiceToolCallRequest>()
        for (i in 0 until itemsArray.length()) {
            val item = itemsArray.optJSONObject(i) ?: continue
            parseSingleToolCall(item)?.let { result.add(it) }
        }
        return result
    }

    private fun parseSingleToolCall(item: JSONObject): VoiceToolCallRequest? {
        val callId = item.optString("call_id").trim()
        val name = item.optString("name").trim().ifEmpty {
            item.optJSONObject("function")?.optString("name")?.trim().orEmpty()
        }
        val rawArguments = item.opt("arguments")
            ?: item.optJSONObject("function")?.opt("arguments")
        val arguments = when (rawArguments) {
            is String -> rawArguments
            is JSONObject -> rawArguments.toString()
            null -> "{}"
            else -> rawArguments.toString()
        }
        return if (callId.isNotEmpty() && name.isNotEmpty()) {
            VoiceToolCallRequest(
                callId = callId,
                name = name,
                argumentsJson = arguments
            )
        } else {
            null
        }
    }
}
