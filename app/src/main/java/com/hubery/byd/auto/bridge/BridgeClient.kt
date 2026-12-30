package com.hubery.byd.auto.bridge

import android.content.Context
import android.os.SystemClock
import com.hubery.byd.auto.adb.LocalAdbClient
import com.hubery.byd.auto.sdk.BYDEventListener
import com.hubery.byd.auto.util.FileLogger
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 主 App 侧的 shell 桥接客户端。
 *
 * 负责通过本地 ADB 启动 `app_process` 辅助进程（[BridgeMain]，以 uid=2000 运行），
 * 并与其建立 127.0.0.1 文本协议连接，将 BYD SDK 的反射调用转发过去。
 * 本地 ADB 不可用或桥接启动失败时调用直接返回失败（BYD 服务端会拒绝本进程普通 UID 的反射调用）。
 */
object BridgeClient {
    private const val TAG = "BridgeClient"

    private const val STATE_UNKNOWN = 0
    private const val STATE_STARTING = 1
    private const val STATE_READY = 2
    private const val STATE_UNAVAILABLE = 3

    private const val BRIDGE_LOG_FILE = "/data/local/tmp/hubery_bridge.log"
    private const val START_OUTPUT_TIMEOUT_MS = 4000
    private const val CONNECT_WINDOW_MS = 3000L
    private const val RETRY_INTERVAL_MS = 30_000L
    private const val REFRESH_WAIT_MS = 800L
    private const val CALL_TIMEOUT_MS = 2500L
    private const val CONTROL_TIMEOUT_MS = 1500L

    private val stateLock = Object()
    private val writeLock = Any()
    private val pending = ConcurrentHashMap<Int, ArrayBlockingQueue<Reply>>()
    private val requestIds = AtomicInteger(1)
    private val listeners = ConcurrentHashMap<String, CopyOnWriteArrayList<BYDEventListener.OnBYDEventCallback>>()
    private val reportedFailures = ConcurrentHashMap.newKeySet<String>()
    private val controlExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "BydBridgeControl").apply { isDaemon = true }
    }
    private val ioExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "BydBridgeIo").apply { isDaemon = true }
    }
    private val token: String = buildToken()
    private val port: Int = 29400 + java.security.SecureRandom().nextInt(500)

    @Volatile
    private var state = STATE_UNKNOWN

    @Volatile
    private var lastAttemptAt = 0L

    /** 桥接进程内 BYD SDK 是否可用：null 表示尚未确认（STATUS 未返回）。 */
    @Volatile
    private var sdkReady: Boolean? = null

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var socket: Socket? = null

    @Volatile
    private var writer: BufferedWriter? = null

    private data class Reply(val ok: Boolean, val payload: String?, val message: String?)

    /** 应用启动时调用，异步预热桥接进程。 */
    fun warmUp(context: Context) {
        val ctx = context.applicationContext ?: context
        appContext = ctx
        synchronized(stateLock) {
            if (state == STATE_READY || state == STATE_STARTING) return
            state = STATE_STARTING
            lastAttemptAt = SystemClock.elapsedRealtime()
        }
        FileLogger.i(TAG, "shell bridge starting port=$port")
        Thread({ runStart(ctx) }, "BydBridgeStart").apply { isDaemon = true }.start()
    }

    /** 桥接连接状态，供界面展示。 */
    enum class State { UNKNOWN, STARTING, READY, UNAVAILABLE }

    /** 当前是否已经建立了可用的 shell 桥接连接。 */
    fun isReady(): Boolean = state == STATE_READY

    /** 桥接进程内 BYDAutoManager 是否创建成功。 */
    fun isSdkReady(): Boolean? = sdkReady

    fun currentState(): State = when (state) {
        STATE_READY -> State.READY
        STATE_STARTING -> State.STARTING
        STATE_UNAVAILABLE -> State.UNAVAILABLE
        else -> State.UNKNOWN
    }

    /** 手动立即重试启动桥接（忽略失败后的 30 秒退避）。 */
    fun retryNow(context: Context) {
        val ctx = context.applicationContext ?: context
        synchronized(stateLock) {
            if (state == STATE_STARTING || state == STATE_READY) return
            state = STATE_UNKNOWN
            lastAttemptAt = 0L
        }
        warmUp(ctx)
    }

    /**
     * 新建设备实例时准备桥接：
     * - 未尝试或距上次失败超过间隔：触发后台重试
     * - 已就绪/正在启动：直接返回（启动期返回待就绪句柄，首次调用会等待就绪）
     * 始终返回 true：BYD SDK 调用只允许走桥接，不再回退本进程反射。
     */
    fun shouldUseBridge(context: Context): Boolean {
        val ctx = context.applicationContext ?: context
        appContext = ctx
        when (state) {
            STATE_READY, STATE_STARTING -> {}
            STATE_UNKNOWN -> warmUp(ctx)
            else -> {
                if (SystemClock.elapsedRealtime() - lastAttemptAt >= RETRY_INTERVAL_MS) {
                    warmUp(ctx)
                }
            }
        }
        return true
    }

    /** 确保桥接可用，最多等待 waitMs。 */
    fun ensureReady(waitMs: Long): Boolean {
        if (state == STATE_READY) return true
        val now = SystemClock.elapsedRealtime()
        if (state == STATE_UNKNOWN) {
            val ctx = appContext
            if (ctx != null) warmUp(ctx)
        } else if (state == STATE_UNAVAILABLE && now - lastAttemptAt >= RETRY_INTERVAL_MS) {
            val ctx = appContext
            if (ctx != null) warmUp(ctx)
        }
        if (state == STATE_STARTING) {
            return awaitReady(waitMs)
        }
        return state == STATE_READY
    }

    fun registerDevice(device: BridgeDevice, timeoutMs: Long = CONTROL_TIMEOUT_MS): Boolean {
        val reply = request(timeoutMs) { id -> "DEVICE $id ${device.className}" } ?: return false
        if (!reply.ok) {
            FileLogger.e(TAG, "bridge device failed: ${device.className}: ${reply.message}")
            return false
        }
        return true
    }

    fun callInt(device: BridgeDevice, method: String, vararg args: Int): Int {
        if (ensureReady(REFRESH_WAIT_MS)) {
            val reply = request(CALL_TIMEOUT_MS) { id ->
                buildString {
                    append("CALL ").append(id).append(' ').append(device.className).append(' ')
                    append(method).append(' ').append(args.size)
                    for (arg in args) append(' ').append(arg)
                }
            }
            if (reply != null) {
                if (reply.ok) return reply.payload?.toIntOrNull() ?: -1
                logMethodFailure(device.className, method, reply.message)
                return -1
            }
        }
        logMethodFailure(device.className, method, "shell bridge not ready")
        return -1
    }

    fun callVoid(device: BridgeDevice, method: String) {
        if (ensureReady(REFRESH_WAIT_MS)) {
            val reply = request(CALL_TIMEOUT_MS) { id -> "VOID $id ${device.className} $method" }
            if (reply != null) {
                if (!reply.ok) logMethodFailure(device.className, method, reply.message)
                return
            }
        }
        logMethodFailure(device.className, method, "shell bridge not ready")
    }

    /**
     * 调用带 int 参数的 void 方法（可选末尾追加 null Object 参数）。
     * 返回 true 表示桥接进程执行成功。
     */
    fun callVoidArgs(
        device: BridgeDevice,
        method: String,
        trailingNullObject: Boolean,
        vararg args: Int
    ): Boolean {
        if (!ensureReady(REFRESH_WAIT_MS)) {
            logMethodFailure(device.className, method, "shell bridge not ready")
            return false
        }
        val reply = request(CALL_TIMEOUT_MS) { id ->
            buildString {
                append("VOIDARGS ").append(id).append(' ').append(device.className).append(' ')
                append(method).append(' ').append(args.size).append(' ')
                append(if (trailingNullObject) 1 else 0)
                for (arg in args) append(' ').append(arg)
            }
        } ?: run {
            logMethodFailure(device.className, method, "timeout")
            return false
        }
        if (!reply.ok) {
            logMethodFailure(device.className, method, reply.message)
            return false
        }
        return true
    }

    fun callObject(device: BridgeDevice, method: String): Any? {
        if (ensureReady(REFRESH_WAIT_MS)) {
            val reply = request(CALL_TIMEOUT_MS) { id -> "OBJ $id ${device.className} $method" }
            if (reply != null) {
                if (!reply.ok) {
                    logMethodFailure(device.className, method, reply.message)
                    return null
                }
                val payload = reply.payload
                if (payload == null || payload == "NULL") return null
                return BridgeProtocol.unb64(payload)
            }
        }
        logMethodFailure(device.className, method, "shell bridge not ready")
        return null
    }

    /**
     * 注册 SDK 事件监听。先登记回调，桥接就绪后自动下发 LISTEN；
     * 桥接不可用时也保留登记，待后台重连成功后由 flushListeners 补发。
     */
    fun registerListener(device: BridgeDevice, callback: BYDEventListener.OnBYDEventCallback): Boolean {
        val list = listeners.computeIfAbsent(device.className) { CopyOnWriteArrayList() }
        if (!list.contains(callback)) list.add(callback)
        when (state) {
            STATE_UNKNOWN -> {
                val ctx = appContext
                if (ctx != null) warmUp(ctx)
            }
            STATE_UNAVAILABLE -> {
                val ctx = appContext
                if (ctx != null &&
                    SystemClock.elapsedRealtime() - lastAttemptAt >= RETRY_INTERVAL_MS
                ) {
                    warmUp(ctx)
                }
            }
            STATE_READY -> controlExecutor.execute { sendListenNow(device.className) }
            else -> {}
        }
        return true
    }

    private fun logMethodFailure(className: String, method: String, message: String?) {
        val key = "$className.$method"
        if (reportedFailures.add(key)) {
            FileLogger.e(TAG, "BYD method failed via shell bridge: $key: $message")
        }
    }

    private fun awaitReady(waitMs: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + waitMs
        synchronized(stateLock) {
            while (state == STATE_STARTING) {
                val remain = deadline - SystemClock.elapsedRealtime()
                if (remain <= 0) break
                try {
                    stateLock.wait(remain)
                } catch (_: InterruptedException) {
                    break
                }
            }
            return state == STATE_READY
        }
    }

    private fun runStart(ctx: Context) {
        sdkReady = null
        val ok = startBridge(ctx)
        val connected: Boolean
        synchronized(stateLock) {
            connected = ok && socket != null
            state = if (connected) STATE_READY else STATE_UNAVAILABLE
            lastAttemptAt = SystemClock.elapsedRealtime()
            stateLock.notifyAll()
        }
        if (connected) {
            FileLogger.i(TAG, "shell bridge ready")
            logReadyStatus()
            flushListeners()
        } else {
            FileLogger.w(TAG, "shell bridge unavailable, BYD SDK calls disabled until bridge reconnects")
        }
    }

    private fun startBridge(ctx: Context): Boolean {
        val startedAt = SystemClock.elapsedRealtime()
        val command = buildStartCommand(ctx, token)
        val output = try {
            LocalAdbClient.getInstance(ctx).exec(command, START_OUTPUT_TIMEOUT_MS)
        } catch (e: Exception) {
            FileLogger.w(TAG, "local adb exec failed: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
        FileLogger.d(
            TAG,
            "bridge start command sent output=${output?.trim()?.take(80)}"
        )

        val deadline = SystemClock.elapsedRealtime() + CONNECT_WINDOW_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            if (tryConnect()) {
                FileLogger.i(TAG, "bridge connected in ${SystemClock.elapsedRealtime() - startedAt}ms")
                return true
            }
            try {
                Thread.sleep(150L)
            } catch (_: InterruptedException) {
                break
            }
        }
        FileLogger.e(TAG, "bridge connect timeout after ${SystemClock.elapsedRealtime() - startedAt}ms")
        return false
    }

    private fun buildStartCommand(ctx: Context, token: String): String {
        val apk = ctx.applicationInfo.sourceDir
        val quotedApk = "'" + apk.replace("'", "'\\''") + "'"
        return buildString {
            append("trap '' HUP; ")
            append("for p in \$(ps -A -o PID,ARGS 2>/dev/null | grep -F '")
            append(BridgeProtocol.MAIN_CLASS)
            append("' | grep -v grep | sed 's/^ *//' | cut -d' ' -f1); do kill \$p 2>/dev/null; done; ")
            append("export CLASSPATH=").append(quotedApk).append("; ")
            append("[ -f /system/framework/bydservice.jar ] && export CLASSPATH=\"\$CLASSPATH:/system/framework/bydservice.jar\"; ")
            append("app_process /system/bin ").append(BridgeProtocol.MAIN_CLASS)
            append(" --port ").append(port).append(" --token ").append(token)
            append(" </dev/null >>").append(BRIDGE_LOG_FILE).append(" 2>&1 &")
        }
    }

    private fun tryConnect(): Boolean {
        var candidate: Socket? = null
        try {
            val s = Socket()
            candidate = s
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(BridgeProtocol.HOST, port), 300)
            s.soTimeout = 1000
            val out = BufferedWriter(OutputStreamWriter(s.getOutputStream(), Charsets.UTF_8))
            out.write(BridgeProtocol.HELLO_PREFIX + token)
            out.newLine()
            out.flush()
            val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
            val response = reader.readLine()
            if (response != BridgeProtocol.HELLO_OK) {
                FileLogger.w(TAG, "bridge handshake rejected: $response")
                try {
                    s.close()
                } catch (_: IOException) {
                }
                return false
            }
            s.soTimeout = 0
            socket = s
            writer = out
            startReader(s, reader)
            return true
        } catch (e: Exception) {
            try {
                candidate?.close()
            } catch (_: IOException) {
            }
            return false
        }
    }

    private fun startReader(sock: Socket, reader: BufferedReader) {
        Thread({
            try {
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isNotEmpty()) handleLine(line)
                }
            } catch (e: Exception) {
                if (socket === sock) {
                    FileLogger.w(TAG, "bridge reader ended: ${e.javaClass.simpleName}: ${e.message}")
                }
            } finally {
                markDisconnected(sock, "reader ended")
            }
        }, "BydBridgeReader").apply { isDaemon = true }.start()
    }

    private fun handleLine(line: String) {
        when {
            line.startsWith("R ") -> handleResponse(line)
            line.startsWith("EVENT ") -> dispatchEvent(line.split(" ", limit = 7))
            line.startsWith("ERROR ") -> dispatchError(line.split(" ", limit = 4))
            else -> FileLogger.d(TAG, "bridge line: ${line.take(120)}")
        }
    }

    private fun handleResponse(line: String) {
        val parts = line.split(" ", limit = 4)
        if (parts.size < 3) return
        val id = parts[1].toIntOrNull() ?: return
        val queue = pending.remove(id) ?: return
        val ok = parts[2] == "OK"
        if (ok) {
            queue.offer(Reply(true, if (parts.size >= 4) parts[3] else null, null))
        } else {
            queue.offer(Reply(false, null, BridgeProtocol.unb64(if (parts.size >= 4) parts[3] else "")))
        }
    }

    private fun dispatchEvent(parts: List<String>) {
        if (parts.size < 7) return
        val className = BridgeProtocol.unb64(parts[1])
        val deviceType = BridgeProtocol.parseInt(parts[2], 0)
        val eventType = BridgeProtocol.parseInt(parts[3], 0)
        val value = BridgeProtocol.parseInt(parts[4], 0)
        val doubleValue = Double.fromBits(BridgeProtocol.parseLong(parts[5], 0L))
        val buffer = BridgeProtocol.unb64Bytes(parts[6])
        val callbacks = listeners[className] ?: return
        for (callback in callbacks) {
            try {
                callback.onDataChanged(deviceType, eventType, value, doubleValue, buffer, null)
            } catch (e: Exception) {
                FileLogger.w(TAG, "bridge event callback error: ${e.message}")
            }
        }
    }

    private fun dispatchError(parts: List<String>) {
        if (parts.size < 4) return
        val className = BridgeProtocol.unb64(parts[1])
        val code = BridgeProtocol.parseInt(parts[2], -1)
        val message = BridgeProtocol.unb64(parts[3])
        val callbacks = listeners[className] ?: return
        for (callback in callbacks) {
            try {
                callback.onError(code, message)
            } catch (e: Exception) {
                FileLogger.w(TAG, "bridge error callback error: ${e.message}")
            }
        }
    }

    private fun request(timeoutMs: Long, build: (Int) -> String): Reply? {
        val sock = socket ?: return null
        val out = writer ?: return null
        val id = requestIds.getAndIncrement()
        val line = build(id)
        val queue = ArrayBlockingQueue<Reply>(1)
        pending[id] = queue
        // 写 socket 统一放到专用 I/O 线程，避免在主线程调用 SDK 时抛出
        // NetworkOnMainThreadException 导致桥接被误判断开。
        ioExecutor.execute {
            try {
                synchronized(writeLock) {
                    val current = writer
                    if (current == null || socket !== sock) {
                        pending.remove(id)?.offer(Reply(false, null, "bridge disconnected"))
                        return@execute
                    }
                    current.write(line)
                    current.newLine()
                    current.flush()
                }
            } catch (e: Exception) {
                pending.remove(id)?.offer(Reply(false, null, "bridge write failed"))
                markDisconnected(sock, "write failed: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
        return try {
            queue.poll(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            null
        } finally {
            pending.remove(id)
        }
    }

    private fun markDisconnected(sock: Socket, reason: String) {
        synchronized(stateLock) {
            if (socket !== sock) return
            socket = null
            writer = null
            sdkReady = null
            if (state == STATE_READY || state == STATE_STARTING) {
                state = STATE_UNAVAILABLE
                lastAttemptAt = SystemClock.elapsedRealtime()
            }
        }
        val queues = pending.values.toList()
        pending.clear()
        for (queue in queues) {
            queue.offer(Reply(false, null, "bridge disconnected"))
        }
        try {
            sock.close()
        } catch (_: IOException) {
        }
        FileLogger.w(TAG, "bridge disconnected: $reason")
    }

    private fun logReadyStatus() {
        val reply = request(CONTROL_TIMEOUT_MS) { id -> "STATUS $id" }
        if (reply != null && reply.ok) {
            val status = BridgeProtocol.unb64(reply.payload ?: "")
            FileLogger.i(TAG, "bridge status: $status")
            sdkReady = !(status.contains("auto=ERR") || status.contains("auto=null"))
            if (sdkReady == false) {
                FileLogger.e(TAG, "bridge SDK unavailable: BYDAutoManager not created")
            }
        }
    }

    private fun flushListeners() {
        if (listeners.isEmpty()) return
        for (className in listeners.keys) {
            controlExecutor.execute { sendListenNow(className) }
        }
    }

    private fun sendListenNow(className: String) {
        if (state != STATE_READY) return
        val reply = request(CONTROL_TIMEOUT_MS) { id -> "LISTEN $id $className" } ?: return
        if (reply.ok) {
            FileLogger.i(TAG, "bridge listener registered: $className")
        } else {
            FileLogger.e(TAG, "bridge listener failed: $className: ${reply.message}")
        }
    }

    private fun buildToken(): String {
        val random = java.security.SecureRandom()
        val bytes = ByteArray(12)
        random.nextBytes(bytes)
        return bytes.joinToString("") { String.format("%02x", it) }
    }
}
