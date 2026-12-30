package com.hubery.byd.auto.manager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MapNavigationUriTest {

    @Test
    fun `builds encoded keyword navigation URIs for each scheme`() {
        val byd = MapNavigationManager.buildKeywordNaviUri("bydautomap", "深圳北站 东广场")
        assertEquals(
            "bydautomap://searchBase?sourceApplication=hubery_byd_auto&keyword=%E6%B7%B1%E5%9C%B3%E5%8C%97%E7%AB%99%20%E4%B8%9C%E5%B9%BF%E5%9C%BA",
            byd
        )

        val auto = MapNavigationManager.buildKeywordNaviUri("androidauto", "天安门")
        assertTrue(auto.startsWith("androidauto://keywordNavi?"))
        assertTrue(auto.contains("keywords=%E5%A4%A9%E5%AE%89%E9%97%A8"))

        val phone = MapNavigationManager.buildKeywordNaviUri("androidamap", "天安门")
        assertTrue(phone.startsWith("androidamap://keywordNavi?"))
        assertTrue(phone.contains("keyword=%E5%A4%A9%E5%AE%89%E9%97%A8"))
        assertFalse(phone.contains("keywords="))
    }

    @Test
    fun `builds nearby search and exit navigation URIs`() {
        assertEquals("bydautomap://launch_go_charge", MapNavigationManager.buildSearchNearbyUri("bydautomap", "充电站"))
        assertEquals("bydautomap://launch_go_charge", MapNavigationManager.buildSearchNearbyUri("bydautomap", "附近充电桩"))

        val gas = MapNavigationManager.buildSearchNearbyUri("bydautomap", "加油站")
        assertEquals(
            "bydautomap://searchBase?sourceApplication=hubery_byd_auto&keyword=%E9%99%84%E8%BF%91%E5%8A%A0%E6%B2%B9%E7%AB%99",
            gas
        )

        val gasWithPrefix = MapNavigationManager.buildSearchNearbyUri("bydautomap", "附近的加油站")
        assertEquals(
            "bydautomap://searchBase?sourceApplication=hubery_byd_auto&keyword=%E9%99%84%E8%BF%91%E7%9A%84%E5%8A%A0%E6%B2%B9%E7%AB%99",
            gasWithPrefix
        )

        val autoNearby = MapNavigationManager.buildSearchNearbyUri("androidauto", "加油站")
        assertEquals(
            "androidauto://arroundpoi?sourceApplication=hubery_byd_auto&keywords=%E5%8A%A0%E6%B2%B9%E7%AB%99&dev=0",
            autoNearby
        )

        val exit = MapNavigationManager.buildExitNaviUri("bydautomap")
        assertEquals("bydautomap://naviExit?sourceApplication=hubery_byd_auto", exit)
    }

    @Test
    fun `supports integrated map package labeled as AMap`() {
        assertEquals(
            "androidauto://navi2SpecialDest?sourceApplication=hubery_byd_auto&dest=home",
            MapNavigationManager.homeUriForPackage("com.baidu.mapauto")
        )
        assertTrue(MapNavigationManager.buildKeywordNaviUri("androidauto", "深圳北站").startsWith("androidauto://keywordNavi?"))
        assertTrue(MapNavigationManager.buildKeywordNaviUri("androidauto", "深圳北站").contains("keywords="))
    }

    @Test
    fun `builds standard androidauto voice oper and coordinate route URIs`() {
        assertEquals(
            "androidauto://voiceOper?sourceApplication=hubery_byd_auto&operType=3",
            MapNavigationManager.buildVoiceOperUri(3)
        )
        assertEquals(
            "androidauto://voiceOper?sourceApplication=hubery_byd_auto&operType=7&keyword=%E5%85%85%E7%94%B5%E7%AB%99",
            MapNavigationManager.buildVoiceOperUri(7, "keyword=${MapNavigationManager.encodeQueryParam("充电站")}")
        )
        assertEquals(
            "androidauto://voiceOper?sourceApplication=hubery_byd_auto&operType=13&poiname=%E5%A4%A9%E5%AE%89%E9%97%A8",
            MapNavigationManager.buildVoiceOperUri(13, "poiname=${MapNavigationManager.encodeQueryParam("天安门")}")
        )
        assertEquals(
            "androidauto://route?sourceApplication=hubery_byd_auto" +
                "&slat=&slon=&sname=%E6%88%91%E7%9A%84%E4%BD%8D%E7%BD%AE" +
                "&dlat=22.5431&dlon=114.0579&dname=%E6%B7%B1%E5%9C%B3%E5%8C%97%E7%AB%99&dev=0&m=0",
            MapNavigationManager.buildRouteUri(22.5431, 114.0579, "深圳北站")
        )
        assertEquals(
            "androidauto://settingHomeOrCompany?sourceApplication=hubery_byd_auto&settingtype=1",
            MapNavigationManager.buildSettingHomeOrCompanyUri(1)
        )
        assertEquals("key_caller", MapNavigationManager.KEY_CALLER)
    }
}
