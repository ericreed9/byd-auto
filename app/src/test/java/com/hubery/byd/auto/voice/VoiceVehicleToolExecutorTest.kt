package com.hubery.byd.auto.voice

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceVehicleToolExecutorTest {

    private class FakeBackend(
        private val opResult: VehicleOpResult = VehicleOpResult(true, "执行成功"),
        private val mediaResultOverride: ((MediaAction, Int?, Int?) -> VehicleOpResult)? = null,
        private val playMusicResultOverride: ((MusicPlayRequest) -> VehicleOpResult)? = null,
        private val systemUiResultOverride: ((SystemUiAction, String?, String?) -> VehicleOpResult)? = null
    ) : VehicleControlBackend {
        var lastWindow: Pair<WindowTarget, WindowAction>? = null
        var lastSunroof: Pair<SunroofPart, SunroofAction>? = null
        var lastAc: AcControlRequest? = null
        var lastSystemUi: Triple<SystemUiAction, String?, String?>? = null
        var lastNav: NavPreset? = null
        var lastNavTo: Pair<NavAction, String?>? = null
        var lastOpenApp: String? = null
        var lastPlayMusic: MusicPlayRequest? = null
        var lastMedia: Triple<MediaAction, Int?, Int?>? = null
        var lastScope: StatusScope? = null
        var lastSelectedIndex: Int? = null

        override fun controlWindow(target: WindowTarget, action: WindowAction): VehicleOpResult {
            lastWindow = target to action
            return opResult
        }

        override fun controlSunroof(part: SunroofPart, action: SunroofAction): VehicleOpResult {
            lastSunroof = part to action
            return opResult
        }

        override fun controlAc(request: AcControlRequest): VehicleOpResult {
            lastAc = request
            return opResult
        }

        override fun controlSystemUi(
            action: SystemUiAction,
            firstApp: String?,
            secondApp: String?
        ): VehicleOpResult {
            lastSystemUi = Triple(action, firstApp, secondApp)
            return systemUiResultOverride?.invoke(action, firstApp, secondApp) ?: opResult
        }

        override fun navigatePreset(destination: NavPreset): VehicleOpResult {
            lastNav = destination
            return opResult
        }

        override fun navigateTo(action: NavAction, destination: String?): VehicleOpResult {
            lastNavTo = action to destination
            return opResult
        }

        override fun selectSearchResult(index: Int): VehicleOpResult {
            lastSelectedIndex = index
            return opResult
        }

        override fun openApp(appName: String): VehicleOpResult {
            lastOpenApp = appName
            return opResult
        }

        override fun playMusic(request: MusicPlayRequest): VehicleOpResult {
            lastPlayMusic = request
            return playMusicResultOverride?.invoke(request) ?: opResult
        }

        override fun controlMedia(
            action: MediaAction,
            volumePercent: Int?,
            step: Int?
        ): VehicleOpResult {
            lastMedia = Triple(action, volumePercent, step)
            return mediaResultOverride?.invoke(action, volumePercent, step) ?: opResult
        }

        override fun queryVehicleStatus(scope: StatusScope): VehicleOpResult {
            lastScope = scope
            return opResult
        }

    }

    @Test
    fun `executes window, sunroof, ac, nav, and status tools`() {
        val backend = FakeBackend(VehicleOpResult(true, "操作完成"))
        val executor = VoiceVehicleToolExecutor(backend)

        val winOutcome = executor.execute(
            VoiceToolCallRequest("c1", "control_window", """{"target":"rear_left","action":"open_full","confirmed":true}""")
        )
        assertTrue(winOutcome.ok)
        assertEquals("c1", winOutcome.output.callId)
        assertEquals(WindowTarget.REAR_LEFT to WindowAction.OPEN_FULL, backend.lastWindow)

        val roofOutcome = executor.execute(
            VoiceToolCallRequest("c2", "control_sunroof", """{"part":"moonroof","action":"open_half","confirmed":true}""")
        )
        assertTrue(roofOutcome.ok)
        assertEquals(SunroofPart.MOONROOF to SunroofAction.OPEN_HALF, backend.lastSunroof)

        val sunshadeOutcome = executor.execute(
            VoiceToolCallRequest("c2b", "control_sunroof", """{"part":"sunshade","action":"open_half","confirmed":true}""")
        )
        assertFalse(sunshadeOutcome.ok)
        assertEquals(SunroofPart.MOONROOF to SunroofAction.OPEN_HALF, backend.lastSunroof)

        val acOutcome = executor.execute(
            VoiceToolCallRequest("c3", "control_ac", """{"driver_temp":23,"wind_level":3,"cycle_mode":"inner"}""")
        )
        assertTrue(acOutcome.ok)
        assertEquals(23, backend.lastAc?.driverTemp)
        assertEquals(3, backend.lastAc?.windLevel)
        assertEquals("inner", backend.lastAc?.cycleMode)

        val seatOutcome = executor.execute(
            VoiceToolCallRequest("c4", "control_seat", """{"seat":"driver","feature":"massage","level":2}""")
        )
        assertFalse(seatOutcome.ok)

        val navOutcome = executor.execute(
            VoiceToolCallRequest("c5", "navigate_preset", """{"destination":"home"}""")
        )
        assertTrue(navOutcome.ok)
        assertEquals(NavPreset.HOME, backend.lastNav)

        val statusOutcome = executor.execute(
            VoiceToolCallRequest("c6", "query_vehicle_status", """{"scope":"ac"}""")
        )
        assertTrue(statusOutcome.ok)
        assertEquals(StatusScope.AC, backend.lastScope)
    }

    @Test
    fun `window and sunroof require explicit confirmation`() {
        val backend = FakeBackend(VehicleOpResult(true, "操作完成"))
        val executor = VoiceVehicleToolExecutor(backend)

        val windowPending = executor.execute(
            VoiceToolCallRequest("w1", "control_window", """{"target":"all","action":"open_full"}""")
        )
        assertFalse(windowPending.ok)
        assertEquals(null, backend.lastWindow)
        assertTrue(JSONObject(windowPending.output.resultText).getBoolean("needs_confirmation"))
        assertTrue(JSONObject(windowPending.output.resultText).getString("detail").contains("打开全部车窗"))

        val windowConfirmed = executor.execute(
            VoiceToolCallRequest("w2", "control_window", """{"target":"all","action":"open_full","confirmed":true}""")
        )
        assertTrue(windowConfirmed.ok)
        assertEquals(WindowTarget.ALL to WindowAction.OPEN_FULL, backend.lastWindow)

        val sunroofPending = executor.execute(
            VoiceToolCallRequest("s1", "control_sunroof", """{"part":"moonroof","action":"open"}""")
        )
        assertFalse(sunroofPending.ok)
        assertEquals(null, backend.lastSunroof)
        assertTrue(JSONObject(sunroofPending.output.resultText).getBoolean("needs_confirmation"))
        assertTrue(JSONObject(sunroofPending.output.resultText).getString("detail").contains("打开天窗"))

        val sunroofConfirmed = executor.execute(
            VoiceToolCallRequest("s2", "control_sunroof", """{"part":"moonroof","action":"open","confirmed":true}""")
        )
        assertTrue(sunroofConfirmed.ok)
        assertEquals(SunroofPart.MOONROOF to SunroofAction.OPEN, backend.lastSunroof)
    }

    @Test
    fun `end_voice_session marks shouldCloseSessionAfterReply`() {
        val executor = VoiceVehicleToolExecutor(FakeBackend())
        val outcome = executor.execute(
            VoiceToolCallRequest("c9", "end_voice_session", """{"reason":"用户说拜拜"}""")
        )
        assertTrue(outcome.ok)
        assertTrue(outcome.shouldCloseSessionAfterReply)
    }

    @Test
    fun `handles invalid json, empty ac args, unknown tool, and backend failure`() {
        val failingBackend = FakeBackend(VehicleOpResult(false, "车控接口不可用"))
        val executor = VoiceVehicleToolExecutor(failingBackend)

        val badJson = executor.execute(
            VoiceToolCallRequest("c1", "control_window", "{bad")
        )
        assertFalse(badJson.ok)

        val emptyAc = executor.execute(
            VoiceToolCallRequest("c2", "control_ac", "{}")
        )
        assertFalse(emptyAc.ok)

        val unknown = executor.execute(
            VoiceToolCallRequest("c3", "unknown_tool", "{}")
        )
        assertFalse(unknown.ok)

        val unavailable = executor.execute(
            VoiceToolCallRequest("c4", "control_window", """{"target":"driver","action":"open_full","confirmed":true}""")
        )
        assertFalse(unavailable.ok)
        assertTrue(unavailable.output.resultText.contains("车控接口不可用"))
    }

    @Test
    fun `executes open_app and validates missing app_name`() {
        val backend = FakeBackend(VehicleOpResult(true, "已打开汽水音乐"))
        val executor = VoiceVehicleToolExecutor(backend)

        val okOutcome = executor.execute(
            VoiceToolCallRequest("c1", "open_app", """{"app_name":"汽水音乐"}""")
        )
        assertTrue(okOutcome.ok)
        assertEquals("汽水音乐", backend.lastOpenApp)

        val missing = executor.execute(
            VoiceToolCallRequest("c2", "open_app", """{"app_name":"   "}""")
        )
        assertFalse(missing.ok)
    }

    @Test
    fun `executes control_media with postReplyAction passthrough and validates set_volume`() {
        var postReplyInvoked = false
        val postReply = { postReplyInvoked = true }
        val backend = FakeBackend(
            mediaResultOverride = { action, _, _ ->
                if (action == MediaAction.NEXT || action == MediaAction.PLAY || action == MediaAction.PREVIOUS) {
                    VehicleOpResult(
                        ok = true,
                        message = "即将为您${action.displayName}",
                        closeSessionAfterReply = false,
                        releaseAudioFocusAfterReply = true,
                        postReplyAction = postReply
                    )
                } else {
                    VehicleOpResult(ok = true, message = "已${action.displayName}")
                }
            }
        )
        val executor = VoiceVehicleToolExecutor(backend)

        val nextOutcome = executor.execute(
            VoiceToolCallRequest("c1", "control_media", """{"action":"next"}""")
        )
        assertTrue(nextOutcome.ok)
        assertFalse(nextOutcome.shouldCloseSessionAfterReply)
        assertTrue(nextOutcome.shouldReleaseAudioFocusAfterReply)
        nextOutcome.postReplyAction?.invoke()
        assertTrue(postReplyInvoked)

        val pauseOutcome = executor.execute(
            VoiceToolCallRequest("c2", "control_media", """{"action":"pause"}""")
        )
        assertTrue(pauseOutcome.ok)
        assertFalse(pauseOutcome.shouldCloseSessionAfterReply)
        assertFalse(pauseOutcome.shouldReleaseAudioFocusAfterReply)
        assertEquals(null, pauseOutcome.postReplyAction)

        val volMissing = executor.execute(
            VoiceToolCallRequest("c3", "control_media", """{"action":"set_volume"}""")
        )
        assertFalse(volMissing.ok)

        val volOk = executor.execute(
            VoiceToolCallRequest("c4", "control_media", """{"action":"set_volume","volume_percent":40}""")
        )
        assertTrue(volOk.ok)
        assertEquals(Triple(MediaAction.SET_VOLUME, 40, null), backend.lastMedia)

        val volDown = executor.execute(
            VoiceToolCallRequest("c5", "control_media", """{"action":"volume_down","step":2}""")
        )
        assertTrue(volDown.ok)
        assertEquals(Triple(MediaAction.VOLUME_DOWN, null, 2), backend.lastMedia)
    }

    @Test
    fun `executes navigate_to for keyword, nearby search, exit, and validates missing destination`() {
        val backend = FakeBackend(VehicleOpResult(true, "已发起导航"))
        val executor = VoiceVehicleToolExecutor(backend)

        val navOk = executor.execute(
            VoiceToolCallRequest("c1", "navigate_to", """{"action":"navigate","destination":"深圳北站"}""")
        )
        assertTrue(navOk.ok)
        assertEquals(NavAction.NAVIGATE to "深圳北站", backend.lastNavTo)

        val nearbyOk = executor.execute(
            VoiceToolCallRequest("c2", "navigate_to", """{"action":"search_nearby","destination":"充电桩"}""")
        )
        assertTrue(nearbyOk.ok)
        assertEquals(NavAction.SEARCH_NEARBY to "充电桩", backend.lastNavTo)

        val exitOk = executor.execute(
            VoiceToolCallRequest("c3", "navigate_to", """{"action":"exit"}""")
        )
        assertTrue(exitOk.ok)
        assertEquals(NavAction.EXIT to null, backend.lastNavTo)

        val missingDest = executor.execute(
            VoiceToolCallRequest("c4", "navigate_to", """{"action":"navigate"}""")
        )
        assertFalse(missingDest.ok)

        val defaultAction = executor.execute(
            VoiceToolCallRequest("c5", "navigate_to", """{"destination":"世界之窗"}""")
        )
        assertTrue(defaultAction.ok)
        assertEquals(NavAction.NAVIGATE to "世界之窗", backend.lastNavTo)
    }

    @Test
    fun `executes select_search_result and validates index`() {
        val backend = FakeBackend(VehicleOpResult(true, "已选择第 1 个结果"))
        val executor = VoiceVehicleToolExecutor(backend)

        val ok = executor.execute(
            VoiceToolCallRequest("s1", "select_search_result", """{"index":1}""")
        )
        assertTrue(ok.ok)
        assertEquals(1, backend.lastSelectedIndex)

        val second = executor.execute(
            VoiceToolCallRequest("s2", "select_search_result", """{"index":3}""")
        )
        assertTrue(second.ok)
        assertEquals(3, backend.lastSelectedIndex)

        val missing = executor.execute(
            VoiceToolCallRequest("s3", "select_search_result", "{}")
        )
        assertFalse(missing.ok)

        val zero = executor.execute(
            VoiceToolCallRequest("s4", "select_search_result", """{"index":0}""")
        )
        assertFalse(zero.ok)
    }

    @Test
    fun `executes play_music modes, validates missing params, and passes postReplyAction`() {
        var postReplyInvoked = false
        val backend = FakeBackend(
            playMusicResultOverride = { req ->
                VehicleOpResult(
                    ok = true,
                    message = "即将在汽水音乐播放(${req.mode.id})",
                    closeSessionAfterReply = false,
                    releaseAudioFocusAfterReply = true,
                    postReplyAction = { postReplyInvoked = true }
                )
            }
        )
        val executor = VoiceVehicleToolExecutor(backend)

        val songAndArtist = executor.execute(
            VoiceToolCallRequest("m1", "play_music", """{"song":"晴天","artist":"周杰伦","app":"汽水音乐"}""")
        )
        assertTrue(songAndArtist.ok)
        assertFalse(songAndArtist.shouldCloseSessionAfterReply)
        assertTrue(songAndArtist.shouldReleaseAudioFocusAfterReply)
        assertEquals(MusicPlayMode.SEARCH, backend.lastPlayMusic?.mode)
        assertEquals("晴天", backend.lastPlayMusic?.song)
        assertEquals("周杰伦", backend.lastPlayMusic?.artist)
        assertEquals("汽水音乐", backend.lastPlayMusic?.app)
        songAndArtist.postReplyAction?.invoke()
        assertTrue(postReplyInvoked)

        val artistOnly = executor.execute(
            VoiceToolCallRequest("m2", "play_music", """{"mode":"search","artist":"林俊杰"}""")
        )
        assertTrue(artistOnly.ok)
        assertEquals("林俊杰", backend.lastPlayMusic?.artist)

        val keywordOnly = executor.execute(
            VoiceToolCallRequest("m3", "play_music", """{"keyword":"轻音乐"}""")
        )
        assertTrue(keywordOnly.ok)
        assertEquals("轻音乐", backend.lastPlayMusic?.keyword)

        val recommend = executor.execute(
            VoiceToolCallRequest("m4", "play_music", """{"mode":"recommend"}""")
        )
        assertTrue(recommend.ok)
        assertEquals(MusicPlayMode.RECOMMEND, backend.lastPlayMusic?.mode)

        val favorite = executor.execute(
            VoiceToolCallRequest("m5", "play_music", """{"mode":"favorite"}""")
        )
        assertTrue(favorite.ok)
        assertEquals(MusicPlayMode.FAVORITE, backend.lastPlayMusic?.mode)

        val recent = executor.execute(
            VoiceToolCallRequest("m6", "play_music", """{"mode":"recent"}""")
        )
        assertTrue(recent.ok)
        assertEquals(MusicPlayMode.RECENT, backend.lastPlayMusic?.mode)

        val playlistOk = executor.execute(
            VoiceToolCallRequest("m7", "play_music", """{"mode":"playlist","playlist":"通勤歌单"}""")
        )
        assertTrue(playlistOk.ok)
        assertEquals(MusicPlayMode.PLAYLIST, backend.lastPlayMusic?.mode)
        assertEquals("通勤歌单", backend.lastPlayMusic?.playlist)

        val missingSearch = executor.execute(
            VoiceToolCallRequest("m8", "play_music", """{"mode":"search"}""")
        )
        assertFalse(missingSearch.ok)

        val missingPlaylist = executor.execute(
            VoiceToolCallRequest("m9", "play_music", """{"mode":"playlist"}""")
        )
        assertFalse(missingPlaylist.ok)

        val invalidMode = executor.execute(
            VoiceToolCallRequest("m10", "play_music", """{"mode":"radio"}""")
        )
        assertFalse(invalidMode.ok)
    }

    @Test
    fun `executes favorite and play pattern control_media actions`() {
        val backend = FakeBackend(VehicleOpResult(true, "执行成功"))
        val executor = VoiceVehicleToolExecutor(backend)

        val actions = listOf(
            "favorite" to MediaAction.FAVORITE,
            "unfavorite" to MediaAction.UNFAVORITE,
            "mode_single" to MediaAction.MODE_SINGLE,
            "mode_random" to MediaAction.MODE_RANDOM,
            "mode_loop" to MediaAction.MODE_LOOP
        )
        actions.forEachIndexed { idx, (raw, expected) ->
            val outcome = executor.execute(
                VoiceToolCallRequest("cm$idx", "control_media", """{"action":"$raw"}""")
            )
            assertTrue(outcome.ok)
            assertFalse(outcome.shouldCloseSessionAfterReply)
            assertEquals(expected, backend.lastMedia?.first)
        }
    }

    @Test
    fun `executes control_system_ui including split screen apps, home, lock screen, and validates invalid action`() {
        var lockPostCloseInvoked = false
        val backend = FakeBackend(
            systemUiResultOverride = { action, _, _ ->
                if (action == SystemUiAction.LOCK_SCREEN) {
                    VehicleOpResult(
                        ok = true,
                        message = "即将为您息屏",
                        closeSessionAfterReply = true,
                        postCloseAction = { lockPostCloseInvoked = true }
                    )
                } else {
                    VehicleOpResult(true, "已${action.displayName}")
                }
            }
        )
        val executor = VoiceVehicleToolExecutor(backend)

        val splitApps = executor.execute(
            VoiceToolCallRequest("s1", "control_system_ui", """{"action":"split_screen","first_app":"高德地图","second_app":"汽水音乐"}""")
        )
        assertTrue(splitApps.ok)
        assertEquals(Triple(SystemUiAction.SPLIT_SCREEN, "高德地图", "汽水音乐"), backend.lastSystemUi)

        val home = executor.execute(
            VoiceToolCallRequest("s2", "control_system_ui", """{"action":"home"}""")
        )
        assertTrue(home.ok)
        assertEquals(SystemUiAction.HOME, backend.lastSystemUi?.first)

        val back = executor.execute(
            VoiceToolCallRequest("s3", "control_system_ui", """{"action":"back"}""")
        )
        assertTrue(back.ok)
        assertEquals(SystemUiAction.BACK, backend.lastSystemUi?.first)

        val lock = executor.execute(
            VoiceToolCallRequest("s4", "control_system_ui", """{"action":"lock_screen"}""")
        )
        assertTrue(lock.ok)
        assertTrue(lock.shouldCloseSessionAfterReply)
        lock.postCloseAction?.invoke()
        assertTrue(lockPostCloseInvoked)

        val acPanel = executor.execute(
            VoiceToolCallRequest("s5", "control_system_ui", """{"action":"open_ac_panel"}""")
        )
        assertTrue(acPanel.ok)
        assertEquals(SystemUiAction.OPEN_AC_PANEL, backend.lastSystemUi?.first)

        val acClimate = executor.execute(
            VoiceToolCallRequest("s5a", "control_system_ui", """{"action":"open_ac_climate"}""")
        )
        assertTrue(acClimate.ok)
        assertEquals(SystemUiAction.OPEN_AC_CLIMATE, backend.lastSystemUi?.first)

        val acSettings = executor.execute(
            VoiceToolCallRequest("s5b", "control_system_ui", """{"action":"open_ac_settings"}""")
        )
        assertTrue(acSettings.ok)
        assertEquals(SystemUiAction.OPEN_AC_SETTINGS, backend.lastSystemUi?.first)

        val forceLand = executor.execute(
            VoiceToolCallRequest("s6", "control_system_ui", """{"action":"force_landscape_on"}""")
        )
        assertTrue(forceLand.ok)
        assertEquals(SystemUiAction.FORCE_LANDSCAPE_ON, backend.lastSystemUi?.first)

        val invalid = executor.execute(
            VoiceToolCallRequest("s7", "control_system_ui", """{"action":"reboot"}""")
        )
        assertFalse(invalid.ok)
    }

    @Test
    fun `rejects removed control_vehicle_feature tool`() {
        val backend = FakeBackend(VehicleOpResult(true, "执行成功"))
        val executor = VoiceVehicleToolExecutor(backend)

        val removed = executor.execute(
            VoiceToolCallRequest("f0", "control_vehicle_feature", """{"energy_feedback":"large"}""")
        )
        assertFalse(removed.ok)
    }

    @Test
    fun `executes ac deltas and new status scopes`() {
        val backend = FakeBackend(VehicleOpResult(true, "执行成功"))
        val executor = VoiceVehicleToolExecutor(backend)

        val unsupportedMassage = executor.execute(
            VoiceToolCallRequest("sr1", "control_seat", """{"seat":"driver","feature":"massage","level":1}""")
        )
        assertFalse(unsupportedMassage.ok)

        val acExt = executor.execute(
            VoiceToolCallRequest(
                "ac1",
                "control_ac",
                """{"driver_temp_delta":-2,"wind_level_delta":1,"compressor":true,"max_cooling":false,"dual_zone_sync":true,"quick_clean":true,"anion":true,"rear_wind_level":3,"steering_wheel_heating":true,"daytime_light":true}"""
            )
        )
        assertTrue(acExt.ok)
        assertEquals(-2, backend.lastAc?.driverTempDelta)
        assertEquals(1, backend.lastAc?.windLevelDelta)
        assertEquals(true, backend.lastAc?.compressor)
        assertEquals(false, backend.lastAc?.maxCooling)
        assertEquals(true, backend.lastAc?.dualZoneSync)

        listOf(
            "bodywork" to StatusScope.BODYWORK,
            "lock" to StatusScope.LOCK,
            "window" to StatusScope.WINDOW,
            "sunroof" to StatusScope.SUNROOF,
            "battery" to StatusScope.BATTERY,
            "tyre" to StatusScope.TYRE,
            "settings" to StatusScope.SETTINGS
        ).forEachIndexed { idx, (raw, expected) ->
                val st = executor.execute(
                    VoiceToolCallRequest("qs$idx", "query_vehicle_status", """{"scope":"$raw"}""")
                )
                assertTrue(st.ok)
                assertEquals(expected, backend.lastScope)
            }
    }
}
