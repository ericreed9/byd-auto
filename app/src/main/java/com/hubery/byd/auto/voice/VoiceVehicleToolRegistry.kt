package com.hubery.byd.auto.voice

import org.json.JSONArray
import org.json.JSONObject

object VoiceVehicleToolRegistry {
    const val TOOL_CONTROL_WINDOW = "control_window"
    const val TOOL_CONTROL_SUNROOF = "control_sunroof"
    const val TOOL_CONTROL_AC = "control_ac"
    const val TOOL_CONTROL_SYSTEM_UI = "control_system_ui"
    const val TOOL_NAVIGATE_PRESET = "navigate_preset"
    const val TOOL_NAVIGATE_TO = "navigate_to"
    const val TOOL_SELECT_SEARCH_RESULT = "select_search_result"
    const val TOOL_OPEN_APP = "open_app"
    const val TOOL_PLAY_MUSIC = "play_music"
    const val TOOL_CONTROL_MEDIA = "control_media"
    const val TOOL_QUERY_STATUS = "query_vehicle_status"
    const val TOOL_END_SESSION = "end_voice_session"

    fun buildToolsJsonArray(): JSONArray {
        val tools = JSONArray()
        tools.put(controlWindowTool())
        tools.put(controlSunroofTool())
        tools.put(controlAcTool())
        tools.put(controlSystemUiTool())
        tools.put(navigatePresetTool())
        tools.put(navigateToTool())
        tools.put(selectSearchResultTool())
        tools.put(openAppTool())
        tools.put(playMusicTool())
        tools.put(controlMediaTool())
        tools.put(queryStatusTool())
        tools.put(endSessionTool())
        return tools
    }

    private fun controlWindowTool(): JSONObject {
        val properties = JSONObject()
            .put(
                "target",
                JSONObject()
                    .put("type", "string")
                    .put(
                        "enum",
                        JSONArray(listOf("driver", "passenger", "rear_left", "rear_right", "left_side", "right_side", "all"))
                    )
                    .put(
                        "description",
                        "目标车窗：driver=主驾(左前)，passenger=副驾(右前)，rear_left=左后，rear_right=右后，left_side=左侧两扇，right_side=右侧两扇，all=全部。"
                    )
            )
            .put(
                "action",
                JSONObject()
                    .put("type", "string")
                    .put("enum", JSONArray(listOf("open_full", "open_half", "ventilate", "close", "stop")))
                    .put("description", "动作：open_full=全开/打开，open_half=半开，ventilate=透气/留缝，close=关闭，stop=停止。")
            )
            .put(
                "confirmed",
                JSONObject()
                    .put("type", "boolean")
                    .put("description", "二次确认标记。首次收到指令时必须为 false 或省略；必须先向用户复述目标车窗和动作并询问确认，仅在用户明确回答确认/是/执行后才能传 true。")
            )

        return functionTool(
            name = TOOL_CONTROL_WINDOW,
            description = "控制比亚迪车窗开合（安全操作，必须二次确认）。重要：当用户只说“打开左边车窗”/“关闭左边车窗”/“打开右边车窗”而没有明确是前窗、后窗还是两扇一起时，禁止调用此工具，必须先追问确认（左前主驾、左后，还是左侧两个）。即使位置明确，首次收到指令也禁止直接执行：先简短复述目标车窗和动作并问“确认要……吗？”，用户明确同意后才调用本工具并传 confirmed=true。",
            properties = properties,
            required = listOf("target", "action")
        )
    }

    private fun controlSunroofTool(): JSONObject {
        val properties = JSONObject()
            .put(
                "part",
                JSONObject()
                    .put("type", "string")
                    .put("enum", JSONArray(listOf("moonroof")))
                    .put("description", "部件：moonroof=天窗。")
            )
            .put(
                "action",
                JSONObject()
                    .put("type", "string")
                    .put("enum", JSONArray(listOf("open", "open_half", "ventilate", "close", "stop")))
                    .put("description", "动作：open=打开，open_half=半开，ventilate=透气/起翘，close=关闭，stop=停止。")
            )
            .put(
                "confirmed",
                JSONObject()
                    .put("type", "boolean")
                    .put("description", "二次确认标记。首次收到指令时必须为 false 或省略；必须先向用户复述部件和动作并询问确认，仅在用户明确回答确认/是/执行后才能传 true。")
            )

        return functionTool(
            name = TOOL_CONTROL_SUNROOF,
            description = "控制天窗（安全操作，必须二次确认）。首次收到指令禁止直接调用：先简短复述要执行的动作并询问“确认要……吗？”，用户明确同意后才调用本工具并传 confirmed=true。",
            properties = properties,
            required = listOf("part", "action")
        )
    }

    private fun controlAcTool(): JSONObject {
        val properties = JSONObject()
            .put("power", JSONObject().put("type", "boolean").put("description", "空调开关，true=开，false=关。"))
            .put("driver_temp", JSONObject().put("type", "integer").put("description", "主副驾同步目标温度，范围 17~33（主驾与副驾始终一致，无需分别设置）。"))
            .put("driver_temp_delta", JSONObject().put("type", "integer").put("description", "主副驾同步相对调温（如 +1=升高1度，-2=降低2度）。"))
            .put("wind_level", JSONObject().put("type", "integer").put("description", "风量档位，范围 1~7。"))
            .put("wind_level_delta", JSONObject().put("type", "integer").put("description", "相对风量调节（如 +1=风大一点，-1=风小一点）。"))
            .put(
                "cycle_mode",
                JSONObject()
                    .put("type", "string")
                    .put("enum", JSONArray(listOf("inner", "outer")))
                    .put("description", "循环模式：inner=内循环，outer=外循环。")
            )
            .put(
                "wind_mode",
                JSONObject()
                    .put("type", "string")
                    .put(
                        "enum",
                        JSONArray(
                            listOf(
                                "face",
                                "foot",
                                "face_foot",
                                "defrost",
                                "foot_defrost",
                                "face_foot_defrost",
                                "face_defrost"
                            )
                        )
                    )
                    .put("description", "出风模式：face=吹面，foot=吹脚，face_foot=吹面吹脚，defrost=除霜除雾，foot_defrost=吹脚除霜，face_foot_defrost=全面除霜，face_defrost=吹面除霜。")
            )
            .put("auto_mode", JSONObject().put("type", "boolean").put("description", "true=自动空调，false=手动空调。"))
            .put("defrost_front", JSONObject().put("type", "boolean").put("description", "前挡除霜开关。"))
            .put("defrost_rear", JSONObject().put("type", "boolean").put("description", "后挡除霜开关（与车外后视镜加热/除霜联动，同一按键）。"))
            .put("ventilation", JSONObject().put("type", "boolean").put("description", "空调通风开关。"))
            .put("compressor", JSONObject().put("type", "boolean").put("description", "A/C 压缩机制冷开关。"))
            .put("max_cooling", JSONObject().put("type", "boolean").put("description", "最大制冷开关。"))

        return functionTool(
            name = TOOL_CONTROL_AC,
            description = "控制车辆空调（开关、主副驾同步温度及相对调温、风量及相对调风、内外循环、出风模式、自动/手动、前后除霜、通风、A/C压缩机、最大制冷）。主副驾温度始终同步，不单独设置；至少传一个需要调整的字段。",
            properties = properties,
            required = emptyList()
        )
    }

    private fun controlSystemUiTool(): JSONObject {
        val properties = JSONObject()
            .put(
                "action",
                JSONObject()
                    .put("type", "string")
                    .put(
                        "enum",
                        JSONArray(
                            listOf(
                                "home",
                                "back",
                                "recents",
                                "split_screen",
                                "lock_screen",
                                "open_ac_panel",
                                "close_ac_panel",
                                "open_ac_climate",
                                "open_ac_settings",
                                "open_minimal_ac_panel",
                                "close_minimal_ac_panel",
                                "force_landscape_on",
                                "force_landscape_off"
                            )
                        )
                    )
                    .put(
                        "description",
                        "动作：home=回到桌面，back=返回上一页，recents=打开最近任务，split_screen=切换分屏（可配合 first_app/second_app），lock_screen=息屏/锁屏，open_ac_panel=打开空调面板，close_ac_panel=关闭空调面板，open_ac_climate=打开空调操作界面，open_ac_settings=打开空调设置页，open_minimal_ac_panel=打开极简空调浮窗，close_minimal_ac_panel=关闭极简空调浮窗，force_landscape_on=开启强制横屏，force_landscape_off=关闭强制横屏。"
                    )
            )
            .put(
                "first_app",
                JSONObject()
                    .put("type", "string")
                    .put("description", "可选，分屏时的第一个应用名称（如“高德地图”）。仅 action=split_screen 时有效。")
            )
            .put(
                "second_app",
                JSONObject()
                    .put("type", "string")
                    .put("description", "可选，分屏时的第二个应用名称（如“汽水音乐”）。仅 action=split_screen 时有效。")
            )

        return functionTool(
            name = TOOL_CONTROL_SYSTEM_UI,
            description = "执行车机系统与界面操作：回到桌面、返回、最近任务、分屏（支持指定双应用如高德+汽水音乐分屏）、息屏/锁屏、打开或关闭空调面板/极简空调浮窗、开启或关闭强制横屏。禁止用 open_app 去找“分屏”或“桌面”。",
            properties = properties,
            required = listOf("action")
        )
    }

    private fun navigatePresetTool(): JSONObject {
        val properties = JSONObject()
            .put(
                "destination",
                JSONObject()
                    .put("type", "string")
                    .put("enum", JSONArray(listOf("home", "company")))
                    .put("description", "预设目的地：home=回家，company=去公司。")
            )

        return functionTool(
            name = TOOL_NAVIGATE_PRESET,
            description = "使用车机高德地图发起回家或去公司导航。",
            properties = properties,
            required = listOf("destination")
        )
    }

    private fun navigateToTool(): JSONObject {
        val properties = JSONObject()
            .put(
                "action",
                JSONObject()
                    .put("type", "string")
                    .put("enum", JSONArray(listOf("navigate", "search_nearby", "exit")))
                    .put("description", "动作：navigate=导航到目的地（默认），search_nearby=搜索附近地点，exit=退出当前导航。")
            )
            .put(
                "destination",
                JSONObject()
                    .put("type", "string")
                    .put("description", "目的地或附近搜索关键词（如“深圳北站”、“充电桩”、“加油站”、“停车场”）。当 action 为 navigate 或 search_nearby 时必填。")
            )

        return functionTool(
            name = TOOL_NAVIGATE_TO,
            description = "使用车机高德地图搜索任意目的地、搜索附近地点（如充电站/加油站/停车场），或退出当前导航。不要把“重新规划路线”等操作语句当作地点名。",
            properties = properties,
            required = listOf("action")
        )
    }

    private fun selectSearchResultTool(): JSONObject {
        val properties = JSONObject()
            .put(
                "index",
                JSONObject()
                    .put("type", "integer")
                    .put(
                        "description",
                        "用户选择的结果序号（从 1 开始）：第一个=1、第二个=2、第三个=3……以此类推。"
                    )
            )

        return functionTool(
            name = TOOL_SELECT_SEARCH_RESULT,
            description = "选择地图上已显示的目的地搜索结果并发起导航。仅当刚执行过 navigate_to 搜索且已向用户询问“要选择第几个结果”、用户以序号回答（如“第一个”“第二个”）时调用；index 直接使用用户回答的序号。",
            properties = properties,
            required = listOf("index")
        )
    }

    private fun openAppTool(): JSONObject {
        val properties = JSONObject()
            .put(
                "app_name",
                JSONObject()
                    .put("type", "string")
                    .put("description", "要打开的车机应用名称或别名（如“汽水音乐”、“高德地图”、“微信”、“B站”、“酷我音乐”、“设置”）。")
            )

        return functionTool(
            name = TOOL_OPEN_APP,
            description = "打开车机上已安装的任意应用。",
            properties = properties,
            required = listOf("app_name")
        )
    }

    private fun playMusicTool(): JSONObject {
        val properties = JSONObject()
            .put(
                "mode",
                JSONObject()
                    .put("type", "string")
                    .put("enum", JSONArray(listOf("search", "recommend", "favorite", "recent", "playlist")))
                    .put(
                        "description",
                        "点歌模式：search=搜索并播放指定歌曲/歌手/风格（默认），recommend=每日推荐，favorite=我喜欢的/收藏歌曲，recent=最近播放，playlist=播放我的指定歌单。"
                    )
            )
            .put("song", JSONObject().put("type", "string").put("description", "歌曲名，如“晴天”。"))
            .put("artist", JSONObject().put("type", "string").put("description", "歌手名，如“周杰伦”。"))
            .put("keyword", JSONObject().put("type", "string").put("description", "音乐风格/场景或模糊搜索关键词，如“轻音乐”、“摇滚”。"))
            .put("playlist", JSONObject().put("type", "string").put("description", "歌单名称，仅在 mode=playlist 时必填。"))
            .put("app", JSONObject().put("type", "string").put("description", "目标音乐应用名称，默认“汽水音乐”。"))

        return functionTool(
            name = TOOL_PLAY_MUSIC,
            description = "通过汽水音乐车机版直接搜索并播放指定歌曲、歌手、风格，或播放每日推荐、我喜欢的歌、最近播放、指定歌单。当用户说“打开汽水音乐并播放xxx”时直接调用此工具即可（会自动拉起汽水音乐），无需再单独调用 open_app。",
            properties = properties,
            required = emptyList()
        )
    }

    private fun controlMediaTool(): JSONObject {
        val properties = JSONObject()
            .put(
                "action",
                JSONObject()
                    .put("type", "string")
                    .put(
                        "enum",
                        JSONArray(
                            listOf(
                                "play",
                                "pause",
                                "toggle",
                                "next",
                                "previous",
                                "volume_up",
                                "volume_down",
                                "set_volume",
                                "mute",
                                "unmute",
                                "favorite",
                                "unfavorite",
                                "mode_single",
                                "mode_random",
                                "mode_loop"
                            )
                        )
                    )
                    .put(
                        "description",
                        "媒体控制动作：play=播放/继续播放，pause=暂停，toggle=播放或暂停切换，next=下一首，previous=上一首，volume_up=调大音量，volume_down=调小音量，set_volume=设置音量百分比，mute=静音，unmute=取消静音，favorite=收藏当前歌曲，unfavorite=取消收藏当前歌曲，mode_single=单曲循环，mode_random=随机播放，mode_loop=列表循环。"
                    )
            )
            .put(
                "volume_percent",
                JSONObject()
                    .put("type", "integer")
                    .put("description", "目标媒体音量百分比，范围 0~100。仅在 action=set_volume 时必填。")
            )
            .put(
                "step",
                JSONObject()
                    .put("type", "integer")
                    .put("description", "可选的音量调节步数，范围 1~10；不传则按约 10% 幅度调节。")
            )

        return functionTool(
            name = TOOL_CONTROL_MEDIA,
            description = "控制当前车机媒体播放、音量、收藏与播放模式（播放、暂停、上一首、下一首、调大/调小/设置媒体音量、静音/取消静音、收藏/取消收藏、单曲循环/随机播放/列表循环）。",
            properties = properties,
            required = listOf("action")
        )
    }

    private fun queryStatusTool(): JSONObject {
        val properties = JSONObject()
            .put(
                "scope",
                JSONObject()
                    .put("type", "string")
                    .put(
                        "enum",
                        JSONArray(
                            listOf(
                                "all",
                                "ac",
                                "bodywork",
                                "lock",
                                "window",
                                "sunroof",
                                "battery",
                                "tyre",
                                "settings"
                            )
                        )
                    )
                    .put("description", "查询范围：all=综合，ac=空调（含车外温度、出风模式、除霜、通风、控制模式等），bodywork=四门/后备箱/引擎盖开合及报警/电源档/系统状态/低电，lock=四门锁状态，window=四门车窗开合，sunroof=天窗开合及天窗配置，battery=电量/电压/能源类型，tyre=四轮胎压，settings=蓝牙降风/自动空调模式/自动风量/驻车自动内循环/隧道自动内循环/充电口/SOC目标/双温区在线。")
            )

        return functionTool(
            name = TOOL_QUERY_STATUS,
            description = "查询当前车辆状态：空调及车外温度、车门/后备箱/引擎盖、门锁、车窗、天窗、电量、胎压、车辆设置。回答车门/车窗/天窗/胎压/车外温度/设置项等问题前必须先调用本工具读取真实状态，禁止猜测。",
            properties = properties,
            required = emptyList()
        )
    }

    private fun endSessionTool(): JSONObject {
        val properties = JSONObject()
            .put(
                "reason",
                JSONObject()
                    .put("type", "string")
                    .put("description", "用户表达结束对话的原因。")
            )

        return functionTool(
            name = TOOL_END_SESSION,
            description = "仅在用户明确表示退出、再见、拜拜、不聊了、关闭语音助手时调用，以在回复后自动结束通话。",
            properties = properties,
            required = listOf("reason")
        )
    }

    private fun functionTool(
        name: String,
        description: String,
        properties: JSONObject,
        required: List<String>
    ): JSONObject {
        val params = JSONObject()
            .put("type", "object")
            .put("properties", properties)
        if (required.isNotEmpty()) {
            params.put("required", JSONArray(required))
        }
        return JSONObject()
            .put("type", "function")
            .put("name", name)
            .put("description", description)
            .put("parameters", params)
    }
}
