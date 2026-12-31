package com.hubery.byd.auto.manager

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.hubery.byd.auto.util.FileLogger
import java.net.URLEncoder

/**
 * Sends navigation commands (presets, keyword destinations, nearby search, exit)
 * to supported AMap variants.
 *
 * The BYD/DiLink integrated AMap (package may be com.baidu.mapauto while the UI
 * label still reads "高德地图") embeds the standard AMap Auto voice protocol
 * under the [androidauto] scheme. Its SchemeDataHandle only parses androidauto://
 * URIs when the incoming VIEW intent carries a non-null extras bundle (and
 * `key_caller` is not "value_caller_push"), otherwise it falls through to the
 * geo: handler and drops the command. So every protocol intent must include an
 * identifying extra and CATEGORY_DEFAULT, matching the map's own v2.e() sender.
 *
 * Reference (from the integrated APK's voice adapter v2 / SchemeDataHandle bc0):
 * - navi2SpecialDest?dest=home|crop         -> go home / go company
 * - keywordNavi?keywords=...                -> keyword destination search
 * - arroundpoi?keywords=...&dev=0           -> nearby POI search
 * - naviExit                                -> cancel navigation
 * - voiceOper?operType=1..13                -> voice operations listed below
 * - route?slat=&slon=&dlat=&dlon=&dname=    -> navigate to coordinates
 * - settingHomeOrCompany?settingtype=1|2    -> set home / company address
 */
object MapNavigationManager {
    private const val TAG = "MapNavigationManager"
    private const val SOURCE_APP = "hubery_byd_auto"
    internal const val SCHEME_ANDROID_AUTO = "androidauto"
    internal const val KEY_CALLER = "key_caller"

    /** 高德车机版标准广播入口（整合包 manifest 中 AmapAutoBroadcastReceiver，exported）。 */
    const val ACTION_AUTONAVI_BROADCAST = "AUTONAVI_STANDARD_BROADCAST_RECV"
    const val PROTOCOL_SEARCH_RESULT_OPERATE = 12201

    // 10040（pp(Intent)）：DEST 0=家 1=公司；IS_START_NAVI=0 直接规划并开始导航（同小迪 JSON 30400 directNavi=0）。
    // 注意：URI navi2SpecialDest 在 pp(Uri) 里硬编码 directNavi=1 且带页面码 5008/5009，必落“15 秒倒计时”确认页；
    // 广播/JSON 路径不带页面码，directNavi=0 即“规划后直接导航”。IS_START_NAVI 合法值只有 0/1（2 会被拒）。
    private const val DEST_TYPE_HOME = 0
    private const val DEST_TYPE_COMPANY = 1
    private const val START_NAVI_DIRECT = 0

    private val mapTargets = listOf(
        // 比亚迪车机整合版高德地图（部分版本包名为 com.baidu.mapauto、标签仍显示“高德地图”），
        // 内嵌标准 androidauto:// 语音协议，见类注释。
        MapTarget(
            packageName = "com.baidu.mapauto",
            scheme = SCHEME_ANDROID_AUTO,
            homeUri = "androidauto://navi2SpecialDest?sourceApplication=$SOURCE_APP&dest=home",
            companyUri = "androidauto://navi2SpecialDest?sourceApplication=$SOURCE_APP&dest=crop"
        ),
        MapTarget(
            packageName = "com.byd.automap",
            scheme = "bydautomap",
            homeUri = "bydautomap://launch_go_home",
            companyUri = "bydautomap://launch_go_company"
        ),
        MapTarget(
            packageName = "com.byd.launchermap",
            scheme = "bydautomap",
            homeUri = "bydautomap://launch_go_home",
            companyUri = "bydautomap://launch_go_company"
        ),
        MapTarget(
            packageName = "com.byd.naviauto",
            scheme = "bydautomap",
            homeUri = "bydautomap://launch_go_home",
            companyUri = "bydautomap://launch_go_company"
        ),
        MapTarget(
            packageName = "com.autonavi.amapauto",
            scheme = SCHEME_ANDROID_AUTO,
            homeUri = "androidauto://navi2SpecialDest?sourceApplication=$SOURCE_APP&dest=home",
            companyUri = "androidauto://navi2SpecialDest?sourceApplication=$SOURCE_APP&dest=crop"
        ),
        MapTarget(
            packageName = "com.autonavi.minimap",
            scheme = "androidamap",
            homeUri = "amapuri://navi2SpecialDest?dest=home",
            companyUri = "amapuri://navi2SpecialDest?dest=crop"
        )
    )

    internal fun encodeQueryParam(value: String): String {
        return URLEncoder.encode(value.trim(), "UTF-8").replace("+", "%20")
    }

    internal fun isChargingKeyword(keyword: String): Boolean {
        return keyword.trim().contains("充电")
    }

    internal fun buildKeywordNaviUri(scheme: String, destination: String): String {
        val encoded = encodeQueryParam(destination)
        // style=1：搜索完成后停留在位置选择（搜索结果）界面，由用户确认后再开始导航；
        // style=2 会跳过选择直接导航。语音“导航去XX”按安全惯例先让用户确认目的地。
        return when (scheme) {
            "bydautomap" -> "bydautomap://searchBase?sourceApplication=$SOURCE_APP&keyword=$encoded"
            "androidamap" -> "androidamap://keywordNavi?sourceApplication=$SOURCE_APP&keyword=$encoded&style=1"
            // 标准车机高德 SchemeDataHandle(ru) 读取 keywords 参数
            SCHEME_ANDROID_AUTO -> "androidauto://keywordNavi?sourceApplication=$SOURCE_APP&keywords=$encoded&style=1"
            else -> "$scheme://keywordNavi?sourceApplication=$SOURCE_APP&keyword=$encoded&keywords=$encoded&style=1"
        }
    }

    /** voiceOper 标准语音操作：operType 1..13，extraQuery 为附加查询串（不含前导 &）。 */
    internal fun buildVoiceOperUri(operType: Int, extraQuery: String = ""): String {
        val suffix = if (extraQuery.isBlank()) "" else "&$extraQuery"
        return "androidauto://voiceOper?sourceApplication=$SOURCE_APP&operType=$operType$suffix"
    }

    /** 按经纬度直接规划路线（标准 route 协议，对应 ib0 解析）。 */
    internal fun buildRouteUri(dlat: Double, dlon: Double, dname: String): String {
        val name = encodeQueryParam(dname)
        return "androidauto://route?sourceApplication=$SOURCE_APP" +
            "&slat=&slon=&sname=${encodeQueryParam("我的位置")}" +
            "&dlat=$dlat&dlon=$dlon&dname=$name&dev=0&m=0"
    }

    /** 设置家/公司地址：settingtype=1 家，2 公司。 */
    internal fun buildSettingHomeOrCompanyUri(settingType: Int): String {
        return "androidauto://settingHomeOrCompany?sourceApplication=$SOURCE_APP&settingtype=$settingType"
    }

    internal fun buildSearchNearbyUri(scheme: String, keyword: String): String {
        val trimmed = keyword.trim()
        if (scheme == "bydautomap") {
            return if (isChargingKeyword(trimmed)) {
                "bydautomap://launch_go_charge"
            } else {
                val effectiveQuery = if (trimmed.contains("附近")) trimmed else "附近$trimmed"
                "bydautomap://searchBase?sourceApplication=$SOURCE_APP&keyword=${encodeQueryParam(effectiveQuery)}"
            }
        }
        val encoded = encodeQueryParam(trimmed)
        return "$scheme://arroundpoi?sourceApplication=$SOURCE_APP&keywords=$encoded&dev=0"
    }

    internal fun buildExitNaviUri(scheme: String): String {
        return "$scheme://naviExit?sourceApplication=$SOURCE_APP"
    }

    fun isBydAutoMapTarget(context: Context): Boolean {
        val scheme = findInstalledTarget(context)?.scheme ?: return false
        // 车机版高德（bydautomap 与内嵌标准协议的 androidauto）关键字导航均进入搜索页选点
        return scheme == "bydautomap" || scheme == SCHEME_ANDROID_AUTO
    }

    internal fun homeUriForPackage(packageName: String): String? {
        return mapTargets.firstOrNull { it.packageName == packageName }?.homeUri
    }

    /** 10040 = 回家/去公司语音导航广播（高德 BroadcastDataHandle -> pp(Intent)）。 */
    const val PROTOCOL_SPECIAL_POI_NAVI = 10040
    const val EXTRA_DEST = "DEST"
    const val EXTRA_IS_START_NAVI = "IS_START_NAVI"

    fun navigateHome(context: Context): Boolean {
        return navigatePreset(context, Destination.HOME, DEST_TYPE_HOME)
    }

    fun navigateToCompany(context: Context): Boolean {
        return navigatePreset(context, Destination.COMPANY, DEST_TYPE_COMPANY)
    }

    /** 10040 广播的 extras：DEST 0=家 1=公司；IS_START_NAVI=0 规划后直接导航（无倒计时）。 */
    internal fun buildSpecialPoiBroadcastExtras(destType: Int, isStartNavi: Int): Map<String, Any> =
        mapOf(
            "KEY_TYPE" to PROTOCOL_SPECIAL_POI_NAVI,
            EXTRA_DEST to destType,
            EXTRA_IS_START_NAVI to isStartNavi
        )

    fun navigateToKeyword(context: Context, destination: String): Boolean {
        val dest = destination.trim()
        if (dest.isEmpty()) return false
        val target = findInstalledTarget(context) ?: run {
            FileLogger.w(TAG, "No supported AMap package is installed for keyword navigation")
            return false
        }
        val uri = buildKeywordNaviUri(target.scheme, dest)
        return launchUri(context, target, uri, logLabel = "keyword_navi:$dest", fallbackToApp = true)
    }

    fun searchNearby(context: Context, keyword: String): Boolean {
        val query = keyword.trim()
        if (query.isEmpty()) return false
        val target = findInstalledTarget(context) ?: run {
            FileLogger.w(TAG, "No supported AMap package is installed for nearby search")
            return false
        }
        val uri = buildSearchNearbyUri(target.scheme, query)
        return launchUri(context, target, uri, logLabel = "search_nearby:$query", fallbackToApp = true)
    }

    fun exitNavigation(context: Context): Boolean {
        val target = findInstalledTarget(context) ?: run {
            FileLogger.w(TAG, "No supported AMap package is installed for exit navigation")
            return false
        }
        val uri = buildExitNaviUri(target.scheme)
        return launchUri(context, target, uri, logLabel = "exit_navi", fallbackToApp = false)
    }

    /** 发送标准 androidauto://voiceOper 语音操作（operType 1..13）。 */
    fun sendVoiceOperation(context: Context, operType: Int, extraQuery: String = ""): Boolean {
        val target = findAndroidAutoTarget(context) ?: run {
            FileLogger.w(TAG, "No androidauto AMap target for voiceOper=$operType")
            return false
        }
        val uri = buildVoiceOperUri(operType, extraQuery)
        return launchUri(context, target, uri, logLabel = "voiceOper:$operType", fallbackToApp = false)
    }

    /**
     * 选中当前搜索结果列表中的第 poiIndex+1 个结果并规划路线。
     *
     * 反编译整合包确认：AmapAutoBroadcastReceiver（exported）监听
     * AUTONAVI_STANDARD_BROADCAST_RECV，按 KEY_TYPE 分发到 NewProtocol BroadcastDataHandle，
     * 12201 = ReqSearchResultOperateModel（operateType 0=选择 poiIndex 并规划路线，1=翻页；
     * poiIndex 取值 0..10，从 0 开始）。原车小迪语音即通过该协议实现“搜索→问选第几个→选中导航”。
     */
    fun selectSearchResult(context: Context, poiIndex: Int): Boolean {
        val target = findAndroidAutoTarget(context) ?: run {
            FileLogger.w(TAG, "No androidauto AMap target for search result selection")
            return false
        }
        if (poiIndex !in 0..10) {
            FileLogger.w(TAG, "Reject invalid poiIndex=$poiIndex")
            return false
        }
        return try {
            val intent = Intent(ACTION_AUTONAVI_BROADCAST)
                .setPackage(target.packageName)
                .putExtra("KEY_TYPE", PROTOCOL_SEARCH_RESULT_OPERATE)
                .putExtra("EXTRA_PAGE_OPERATETYPE", 0)
                .putExtra("EXTRA_CHOICE", poiIndex)
                // 模型约束 pageTurning/screenTurning ∈[0,1]，-1 属越界可能被拒；选择操作置 0。
                .putExtra("EXTRA_PAGE_TURNING", 0)
                .putExtra("EXTRA_SCREEN_TURNING", 0)
            context.sendBroadcast(intent)
            FileLogger.i(TAG, "Search result select broadcast sent poiIndex=$poiIndex to=${target.packageName}")
            true
        } catch (e: Exception) {
            FileLogger.e(TAG, "Failed to send search result select broadcast poiIndex=$poiIndex", e)
            false
        }
    }

    /** 按经纬度直接发起导航（标准 route 协议）。 */
    fun navigateToCoordinates(
        context: Context,
        dlat: Double,
        dlon: Double,
        dname: String
    ): Boolean {
        val target = findAndroidAutoTarget(context) ?: run {
            FileLogger.w(TAG, "No androidauto AMap target for coordinate navigation")
            return false
        }
        val uri = buildRouteUri(dlat, dlon, dname)
        return launchUri(context, target, uri, logLabel = "route:$dname", fallbackToApp = true)
    }

    private fun findAndroidAutoTarget(context: Context): MapTarget? {
        return mapTargets.firstOrNull {
            it.scheme == SCHEME_ANDROID_AUTO &&
                context.packageManager.getLaunchIntentForPackage(it.packageName) != null
        }
    }

    private fun findInstalledTarget(context: Context): MapTarget? {
        return mapTargets.firstOrNull {
            context.packageManager.getLaunchIntentForPackage(it.packageName) != null
        }
    }

    /**
     * 回家/去公司导航。
     *
     * 只发标准广播 10040（IS_START_NAVI=0，DEST 0=家/1=公司），与原生小迪语音的 JSON 30400
     * directNavi=0 等价：不带页面码，规划后直接开始导航，无“15 秒倒计时”。
     * 不再发 androidauto://navi2SpecialDest URI —— 那条路径在 pp(Uri) 里硬编码 directNavi=1
     * 且带页面码 5008/5009，必然落倒计时确认页。仅当广播发送异常时才回退 URI 保底。
     */
    private fun navigatePreset(context: Context, destination: Destination, destType: Int): Boolean {
        val target = findInstalledTarget(context) ?: run {
            FileLogger.w(TAG, "No supported AMap package is installed")
            return false
        }
        if (sendSpecialPoiBroadcast(context, target, destType, START_NAVI_DIRECT)) {
            return true
        }
        return navigateViaUri(context, target, destination)
    }

    private fun sendSpecialPoiBroadcast(
        context: Context,
        target: MapTarget,
        destType: Int,
        isStartNavi: Int
    ): Boolean {
        return try {
            val intent = Intent(ACTION_AUTONAVI_BROADCAST)
                .setPackage(target.packageName)
            buildSpecialPoiBroadcastExtras(destType, isStartNavi).forEach { (key, value) ->
                when (value) {
                    is Int -> intent.putExtra(key, value)
                    else -> intent.putExtra(key, value.toString())
                }
            }
            context.sendBroadcast(intent)
            FileLogger.i(
                TAG,
                "SpecialPoi broadcast sent destType=$destType isStartNavi=$isStartNavi to=${target.packageName}"
            )
            true
        } catch (e: Exception) {
            FileLogger.e(TAG, "Failed to send special poi broadcast", e)
            false
        }
    }

    private fun navigateViaUri(context: Context, target: MapTarget, destination: Destination): Boolean {
        val uri = when (destination) {
            Destination.HOME -> target.homeUri
            Destination.COMPANY -> target.companyUri
        }
        return launchUri(context, target, uri, logLabel = destination.logName, fallbackToApp = true)
    }

    private fun launchUri(
        context: Context,
        target: MapTarget,
        uri: String,
        logLabel: String,
        fallbackToApp: Boolean
    ): Boolean {
        val navigationIntent = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).apply {
            setPackage(target.packageName)
            addCategory(Intent.CATEGORY_DEFAULT)
            // 车机高德 SchemeDataHandle 仅在 extras 非空、且 key_caller != "value_caller_push" 时
            // 才按 host 分发 androidauto://；无 extra 会落入 geo: 兜底被丢弃。
            putExtra(KEY_CALLER, SOURCE_APP)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }

        return try {
            context.startActivity(navigationIntent)
            FileLogger.i(TAG, "Sent $logLabel navigation command to ${target.packageName} uri=$uri")
            true
        } catch (error: Exception) {
            if (fallbackToApp) {
                FileLogger.e(
                    TAG,
                    "Navigation command ($logLabel) failed for ${target.packageName}; opening map instead",
                    error
                )
                launchMapFallback(context, target.packageName)
            } else {
                FileLogger.w(TAG, "Navigation command ($logLabel) unsupported on ${target.packageName}: ${error.message}")
                false
            }
        }
    }

    private fun launchMapFallback(context: Context, packageName: String): Boolean {
        val launchIntent = context.packageManager
            .getLaunchIntentForPackage(packageName)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            ?: return false

        return try {
            context.startActivity(launchIntent)
            true
        } catch (error: Exception) {
            FileLogger.e(TAG, "Unable to open fallback map: $packageName", error)
            false
        }
    }

    private enum class Destination(val logName: String) {
        HOME("home"),
        COMPANY("company")
    }

    private data class MapTarget(
        val packageName: String,
        val scheme: String,
        val homeUri: String,
        val companyUri: String
    )
}
