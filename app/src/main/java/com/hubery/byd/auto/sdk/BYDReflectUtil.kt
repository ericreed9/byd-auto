package com.hubery.byd.auto.sdk

import android.content.Context
import android.os.Build
import com.hubery.byd.auto.bridge.BridgeClient
import com.hubery.byd.auto.bridge.BridgeDevice
import com.hubery.byd.auto.util.FileLogger
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/**
 * BYD SDK 反射工具类。
 *
 * 热路径只做一次 Map 查找，不为每次调用构造缓存键或日志字符串；缺失方法按类缓存，
 * 避免不同 DiLink 版本反复抛出相同异常。
 */
object BYDReflectUtil {
    private const val TAG = "BYDReflectUtil"
    private const val BYDSERVICE_PREFIX = "bydservice.android.hardware.bydauto."
    private const val ANDROID_PREFIX = "android.hardware.bydauto."
    private const val BYDSERVICE_JAR = "/system/framework/bydservice.jar"

    private data class MethodKey(
        val clazz: Class<*>,
        val name: String,
        val paramCount: Int
    )

    private class MethodCache {
        val zeroArg = ConcurrentHashMap<String, Method>()
        val int1 = ConcurrentHashMap<String, Method>()
        val int2 = ConcurrentHashMap<String, Method>()
        val int3 = ConcurrentHashMap<String, Method>()
        val int4 = ConcurrentHashMap<String, Method>()
    }

    private val methodCaches = ConcurrentHashMap<Class<*>, MethodCache>()
    private val missingMethods = ConcurrentHashMap.newKeySet<MethodKey>()
    private val listenerClasses = ConcurrentHashMap<String, Class<*>>()
    private val missingListenerClasses = ConcurrentHashMap.newKeySet<String>()
    private val listenerMethods = ConcurrentHashMap<Class<*>, ConcurrentHashMap<Class<*>, Method>>()
    private val reportedMethodFailures = ConcurrentHashMap.newKeySet<Method>()
    private val listenerClassNames = arrayOf(
        "bydservice.android.hardware.bydauto.ac.AbsBYDAutoAcListener",
        "bydservice.android.hardware.IBYDAutoListener",
        "android.hardware.bydauto.AbsBYDAutoListener",
        "bydservice.android.hardware.bydauto.AbsBYDAutoListener"
    )

    private fun cacheFor(clazz: Class<*>): MethodCache {
        methodCaches[clazz]?.let { return it }
        val created = MethodCache()
        return methodCaches.putIfAbsent(clazz, created) ?: created
    }

    private fun methodsFor(cache: MethodCache, paramCount: Int): ConcurrentHashMap<String, Method> {
        return when (paramCount) {
            0 -> cache.zeroArg
            1 -> cache.int1
            2 -> cache.int2
            3 -> cache.int3
            4 -> cache.int4
            else -> error("Unsupported BYD method arity: $paramCount")
        }
    }

    private fun resolveMethod(clazz: Class<*>, methodName: String, paramCount: Int): Method? {
        val cache = cacheFor(clazz)
        val methods = methodsFor(cache, paramCount)
        methods[methodName]?.let { return it }

        synchronized(cache) {
            methods[methodName]?.let { return it }
            val key = MethodKey(clazz, methodName, paramCount)
            if (missingMethods.contains(key)) return null

            return try {
                val method = if (paramCount == 0) {
                    clazz.getMethod(methodName)
                } else {
                    val intType = Int::class.javaPrimitiveType!!
                    val paramTypes = Array(paramCount) { intType }
                    clazz.getMethod(methodName, *paramTypes)
                }
                methods.putIfAbsent(methodName, method) ?: method
            } catch (_: NoSuchMethodException) {
                missingMethods.add(key)
                FileLogger.e(
                    TAG,
                    "Method not found: ${clazz.name}.$methodName(int x $paramCount)"
                )
                null
            } catch (error: Exception) {
                missingMethods.add(key)
                FileLogger.e(
                    TAG,
                    "Method lookup failed: ${clazz.name}.$methodName(int x $paramCount)",
                    error
                )
                null
            }
        }
    }

    /**
     * 获取 BYDAutoDevice 实例。
     *
     * BYD SDK 设备只允许通过 shell（uid 2000）桥接进程创建和访问，绕过 BYD 原生服务
     * 对本 App UID 的权限校验。桥接尚未就绪时返回待就绪句柄，后续调用会等待桥接；
     * 不再回退到本进程反射（BYD 服务端会直接拒绝普通 App UID）。
     */
    @JvmStatic
    fun getDeviceInstance(context: Context, className: String): Any? {
        if (!hasBydClass(className)) {
            FileLogger.e(TAG, "BYD device unavailable (no BYD SDK): $className")
            return null
        }
        val appCtx = context.applicationContext ?: context
        BridgeClient.shouldUseBridge(appCtx)
        val device = BridgeDevice(className, appCtx)
        if (BridgeClient.isReady()) {
            if (BridgeClient.registerDevice(device)) {
                FileLogger.i(TAG, "BYD device ready via shell bridge: $className")
            } else {
                FileLogger.e(TAG, "BYD device shell bridge init failed: $className")
            }
        } else {
            FileLogger.i(TAG, "BYD device pending shell bridge: $className")
        }
        return device
    }

    private fun alternateClassName(className: String): String? = when {
        className.startsWith(BYDSERVICE_PREFIX) ->
            ANDROID_PREFIX + className.removePrefix(BYDSERVICE_PREFIX)
        className.startsWith(ANDROID_PREFIX) ->
            BYDSERVICE_PREFIX + className.removePrefix(ANDROID_PREFIX)
        else -> null
    }

    private fun classLoadable(className: String): Boolean = try {
        Class.forName(className)
        true
    } catch (_: Throwable) {
        false
    }

    /** 当前环境是否存在 BYD SDK（框架类或 bydservice.jar），模拟器上返回 false。 */
    @JvmStatic
    fun hasBydSdk(): Boolean = hasBydClass("android.hardware.bydauto.ac.BYDAutoAcDevice")

    /**
     * 是否运行在 Waydroid 测试环境。
     *
     * Waydroid 镜像默认开启 adbd（seccomp 放行的本地 5555 端口），可用于验证
     * 本地 ADB / 一键授权 / 无障碍修复链路，因此允许它绕过 hasBydSdk 限制；
     * 普通手机模拟器仍保持禁用，避免误触发 USB 调试授权弹窗。
     */
    @JvmStatic
    fun isWaydroidEnv(): Boolean {
        val brand = Build.BRAND.orEmpty().lowercase()
        val manufacturer = Build.MANUFACTURER.orEmpty().lowercase()
        val model = Build.MODEL.orEmpty().lowercase()
        val product = Build.PRODUCT.orEmpty().lowercase()
        return brand.contains("waydroid") ||
            manufacturer.contains("waydroid") ||
            model.contains("waydroid") ||
            product.contains("waydroid")
    }

    /** 判断当前车机是否存在 BYD SDK 类；不存在时（如模拟器）直接走原有不可用逻辑。 */
    private fun hasBydClass(className: String): Boolean {
        if (classLoadable(className)) return true
        val alt = alternateClassName(className)
        if (alt != null && classLoadable(alt)) return true
        return try {
            File(BYDSERVICE_JAR).exists()
        } catch (_: Throwable) {
            false
        }
    }

    @JvmStatic
    fun callIntMethod(target: Any?, methodName: String): Int {
        if (target is BridgeDevice) return BridgeClient.callInt(target, methodName)
        return invokeIntLocal(target, methodName, IntArray(0))
    }

    @JvmStatic
    fun callIntMethod(target: Any?, methodName: String, arg1: Int): Int {
        if (target is BridgeDevice) return BridgeClient.callInt(target, methodName, arg1)
        return invokeIntLocal(target, methodName, intArrayOf(arg1))
    }

    @JvmStatic
    fun callIntMethod(target: Any?, methodName: String, arg1: Int, arg2: Int): Int {
        if (target is BridgeDevice) return BridgeClient.callInt(target, methodName, arg1, arg2)
        return invokeIntLocal(target, methodName, intArrayOf(arg1, arg2))
    }

    @JvmStatic
    fun callIntMethod(target: Any?, methodName: String, arg1: Int, arg2: Int, arg3: Int): Int {
        if (target is BridgeDevice) return BridgeClient.callInt(target, methodName, arg1, arg2, arg3)
        return invokeIntLocal(target, methodName, intArrayOf(arg1, arg2, arg3))
    }

    @JvmStatic
    fun callIntMethod(target: Any?, methodName: String, arg1: Int, arg2: Int, arg3: Int, arg4: Int): Int {
        if (target is BridgeDevice) return BridgeClient.callInt(target, methodName, arg1, arg2, arg3, arg4)
        return invokeIntLocal(target, methodName, intArrayOf(arg1, arg2, arg3, arg4))
    }

    private fun invokeIntLocal(target: Any?, methodName: String, args: IntArray): Int {
        if (target == null) return -1
        val method = resolveMethod(target.javaClass, methodName, args.size) ?: return -1
        return try {
            val boxed = arrayOfNulls<Any?>(args.size)
            for (i in args.indices) boxed[i] = args[i]
            method.invoke(target, *boxed) as Int
        } catch (error: Exception) {
            reportMethodFailure(method, error)
        }
    }

    private fun reportMethodFailure(method: Method, error: Exception): Int {
        if (reportedMethodFailures.add(method)) {
            val cause = if (error is InvocationTargetException) error.cause ?: error else error
            FileLogger.e(TAG, "BYD method failed: ${method.declaringClass.name}.${method.name}", cause)
        }
        return -1
    }

    /** 注册监听器，返回是否确实注册成功。 */
    @JvmStatic
    fun registerListener(target: Any?, listener: Any?): Boolean {
        if (target is BridgeDevice) return false
        if (target == null || listener == null) return false
        for (listenerClassName in listenerClassNames) {
            if (registerListener(target, listener, listenerClassName)) return true
        }
        FileLogger.e(TAG, "Listener registration failed for ${target.javaClass.name}")
        return false
    }

    /** 使用与动态代理一致的监听器类型注册，避免注册到错误的方法签名。 */
    @JvmStatic
    fun registerListener(target: Any?, listener: Any?, listenerClassName: String): Boolean {
        if (target is BridgeDevice) return false
        if (target == null || listener == null) return false
        return try {
            val listenerClass = resolveListenerClass(listenerClassName) ?: return false
            val methods = listenerMethods[target.javaClass]
                ?: ConcurrentHashMap<Class<*>, Method>().also {
                    listenerMethods.putIfAbsent(target.javaClass, it)
                }
            val method = methods[listenerClass] ?: target.javaClass
                .getMethod("registerListener", listenerClass)
                .also { methods.putIfAbsent(listenerClass, it) }
            method.invoke(target, listener)
            true
        } catch (error: Exception) {
            FileLogger.d(TAG, "Listener registration rejected: $listenerClassName (${error.javaClass.simpleName})")
            false
        }
    }

    private fun resolveListenerClass(className: String): Class<*>? {
        listenerClasses[className]?.let { return it }
        synchronized(missingListenerClasses) {
            listenerClasses[className]?.let { return it }
            if (missingListenerClasses.contains(className)) return null
            return try {
                Class.forName(className).also { listenerClasses[className] = it }
            } catch (_: ClassNotFoundException) {
                missingListenerClasses.add(className)
                null
            }
        }
    }

    /**
     * 调用带 int 参数的 void 方法。trailingNullObject=true 时末尾追加 null Object 参数，
     * 用于 postEvent(int, int, int, Object) 这类签名。返回是否执行成功。
     */
    @JvmStatic
    fun callVoidMethodWithIntArgs(
        target: Any?,
        methodName: String,
        trailingNullObject: Boolean,
        vararg args: Int
    ): Boolean {
        if (target is BridgeDevice) {
            return BridgeClient.callVoidArgs(target, methodName, trailingNullObject, *args)
        }
        return invokeVoidLocalWithArgs(target, methodName, trailingNullObject, args)
    }

    private fun invokeVoidLocalWithArgs(
        target: Any?,
        methodName: String,
        trailingNullObject: Boolean,
        args: IntArray
    ): Boolean {
        if (target == null) return false
        val length = args.size + if (trailingNullObject) 1 else 0
        val types = Array<Class<*>>(length) { index ->
            if (index < args.size) Int::class.javaPrimitiveType!! else Any::class.java
        }
        return try {
            val method = target.javaClass.getMethod(methodName, *types)
            val params = arrayOfNulls<Any?>(length)
            for (i in args.indices) params[i] = args[i]
            method.invoke(target, *params)
            true
        } catch (error: Exception) {
            FileLogger.e(TAG, "BYD void method failed: $methodName", error)
            false
        }
    }

    @JvmStatic
    fun callVoidMethod(target: Any?, methodName: String) {
        if (target is BridgeDevice) {
            BridgeClient.callVoid(target, methodName)
            return
        }
        invokeVoidLocal(target, methodName)
    }

    private fun invokeVoidLocal(target: Any?, methodName: String) {
        if (target == null) return
        val method = resolveMethod(target.javaClass, methodName, 0) ?: return
        try {
            method.invoke(target)
        } catch (error: Exception) {
            reportMethodFailure(method, error)
        }
    }

    @JvmStatic
    fun callObjectMethod(target: Any?, methodName: String): Any? {
        if (target is BridgeDevice) return BridgeClient.callObject(target, methodName)
        return invokeObjectLocal(target, methodName)
    }

    private fun invokeObjectLocal(target: Any?, methodName: String): Any? {
        if (target == null) return null
        val method = resolveMethod(target.javaClass, methodName, 0) ?: return null
        return try {
            method.invoke(target)
        } catch (error: Exception) {
            reportMethodFailure(method, error)
            null
        }
    }

    @JvmStatic
    fun checkClassExists(className: String): String {
        return try {
            val clazz = Class.forName(className)
            "EXISTS:${clazz.name}"
        } catch (_: ClassNotFoundException) {
            "NOT_FOUND"
        } catch (error: Exception) {
            "ERROR:${error.javaClass.simpleName}:${error.message}"
        }
    }
}
