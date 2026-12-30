package com.hubery.byd.auto.bridge;

import android.content.ContentResolver;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Looper;
import android.os.Process;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 以 shell（uid 2000）身份运行的 BYD SDK 桥接进程。
 *
 * BYD 的 libbydautoservice.so 对调用方 UID 做了限制：uid <= 9999（root/system/shell）
 * 直接放行，普通三方 App（u0_aXXX）必须持有 signature 级的 BYD 权限才允许调用。
 * 因此由 App 通过本地 ADB 以 shell 身份启动本进程，由这里完成 BYD SDK 反射调用，
 * 主 App 通过 127.0.0.1 的本地文本协议转发请求。
 *
 * 本类只使用 framework API 与反射，避免依赖 App 内的 Kotlin/AndroidX 类，便于 app_process 直接加载。
 */
public final class BridgeMain {
    private static final String TAG = "BridgeMain";
    private static final String[] LISTENER_INTERFACES = new String[]{
            "android.hardware.IBYDAutoListener",
            "bydservice.android.hardware.IBYDAutoListener"
    };

    private static FakeContext sFakeContext;
    private static String sToken = "";
    private static final Map<String, Object> sDevices = new HashMap<>();
    private static final Map<String, Object> sDeviceListeners = new HashMap<>();
    private static final Object sWriteLock = new Object();
    private static final Object sClientLock = new Object();
    private static Socket sClientSocket;
    private static Writer sClientWriter;
    private static volatile long sLastClientClosedAt = 0L;

    private BridgeMain() {}

    public static void main(String[] args) {
        int port = BridgeProtocol.DEFAULT_PORT;
        String token = "";
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if ("--port".equals(arg) && i + 1 < args.length) {
                port = BridgeProtocol.parseInt(args[++i], BridgeProtocol.DEFAULT_PORT);
            } else if ("--token".equals(arg) && i + 1 < args.length) {
                token = args[++i];
            }
        }
        if (token.isEmpty()) {
            log("missing --token, abort");
            System.exit(2);
            return;
        }
        sToken = token;

        try {
            // BYD SDK 内部会创建 Handler(getMainLooper())，必须先在主线程准备好 Looper。
            Looper.prepareMainLooper();
            sFakeContext = new FakeContext();
            ServerSocket server = createServer(port);
            log("started uid=" + Process.myUid() + " pid=" + Process.myPid() + " port=" + port);
            startAcceptThread(server);
            Looper.loop();
        } catch (Throwable t) {
            log("fatal: " + describe(t));
            System.exit(1);
        }
    }

    private static ServerSocket createServer(int port) throws IOException {
        ServerSocket server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(InetAddress.getByName(BridgeProtocol.HOST), port), 4);
        return server;
    }

    private static void startAcceptThread(final ServerSocket server) {
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                while (true) {
                    try {
                        final Socket socket = server.accept();
                        log("accept from " + socket.getRemoteSocketAddress());
                        Thread client = new Thread(new Runnable() {
                            @Override
                            public void run() {
                                handleClient(socket);
                            }
                        }, "BridgeClient");
                        client.setDaemon(true);
                        client.start();
                    } catch (Throwable t) {
                        log("accept error: " + describe(t));
                        if (server.isClosed()) return;
                    }
                }
            }
        }, "BridgeAccept");
        thread.setDaemon(false);
        thread.start();
    }

    private static void handleClient(Socket socket) {
        BufferedReader reader = null;
        try {
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(5000);
            reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            Writer out = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));

            String hello = reader.readLine();
            if (hello == null || !hello.equals(BridgeProtocol.HELLO_PREFIX + sToken)) {
                log("reject client: bad hello");
                sendDirect(out, "HELLO_REJECT\n");
                closeQuietly(socket);
                return;
            }

            Socket oldSocket;
            synchronized (sClientLock) {
                oldSocket = sClientSocket;
                sClientSocket = socket;
                sClientWriter = out;
            }
            closeQuietly(oldSocket);
            sendDirect(out, BridgeProtocol.HELLO_OK + "\n");
            socket.setSoTimeout(0);
            log("client authenticated");

            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty()) continue;
                try {
                    handleCommand(line);
                } catch (Throwable t) {
                    log("command error: " + line + " -> " + describe(t));
                }
            }
        } catch (Throwable t) {
            String message = describe(t);
            if (message != null && !message.contains("Socket closed")) {
                log("client loop ended: " + message);
            }
        } finally {
            boolean current;
            synchronized (sClientLock) {
                current = sClientSocket == socket;
                if (current) {
                    sClientSocket = null;
                    sClientWriter = null;
                }
            }
            closeQuietly(socket);
            if (current) {
                scheduleExitWhenIdle();
            }
        }
    }

    private static void scheduleExitWhenIdle() {
        sLastClientClosedAt = System.currentTimeMillis();
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Thread.sleep(3000L);
                } catch (InterruptedException ignored) {
                }
                synchronized (sClientLock) {
                    if (sClientSocket == null && System.currentTimeMillis() - sLastClientClosedAt >= 2900L) {
                        log("no client, exit");
                        System.exit(0);
                    }
                }
            }
        }, "BridgeIdleExit");
        thread.setDaemon(false);
        thread.start();
    }

    private static void handleCommand(String line) {
        String[] parts = line.split(" ", -1);
        String command = parts[0];
        if ("PING".equals(command)) {
            int id = parseIntPart(parts, 1, -1);
            respondOk(id, null);
        } else if ("STATUS".equals(command)) {
            int id = parseIntPart(parts, 1, -1);
            respondOk(id, BridgeProtocol.b64(status()));
        } else if ("DEVICE".equals(command)) {
            int id = parseIntPart(parts, 1, -1);
            String className = parts.length > 2 ? parts[2] : "";
            try {
                getDevice(className);
                respondOk(id, null);
            } catch (Throwable t) {
                respondErr(id, describe(t));
            }
        } else if ("CALL".equals(command)) {
            int id = parseIntPart(parts, 1, -1);
            handleCall(id, parts);
        } else if ("VOID".equals(command)) {
            int id = parseIntPart(parts, 1, -1);
            String className = parts.length > 2 ? parts[2] : "";
            String method = parts.length > 3 ? parts[3] : "";
            try {
                Object device = getDevice(className);
                invokeVoid(device, method);
                respondOk(id, null);
            } catch (Throwable t) {
                respondErr(id, describe(t));
            }
        } else if ("VOIDARGS".equals(command)) {
            int id = parseIntPart(parts, 1, -1);
            handleVoidArgs(id, parts);
        } else if ("OBJ".equals(command)) {
            int id = parseIntPart(parts, 1, -1);
            String className = parts.length > 2 ? parts[2] : "";
            String method = parts.length > 3 ? parts[3] : "";
            try {
                Object device = getDevice(className);
                Object value = invokeObject(device, method);
                if (value == null) {
                    respondOk(id, "NULL");
                } else {
                    respondOk(id, BridgeProtocol.b64(String.valueOf(value)));
                }
            } catch (Throwable t) {
                respondErr(id, describe(t));
            }
        } else if ("LISTEN".equals(command)) {
            int id = parseIntPart(parts, 1, -1);
            String className = parts.length > 2 ? parts[2] : "";
            try {
                registerListener(className);
                respondOk(id, null);
            } catch (Throwable t) {
                respondErr(id, describe(t));
            }
        } else {
            log("unknown command: " + line);
        }
    }

    private static void handleCall(int id, String[] parts) {
        String className = parts.length > 2 ? parts[2] : "";
        String method = parts.length > 3 ? parts[3] : "";
        int argc = parseIntPart(parts, 4, 0);
        if (argc < 0 || argc > 8 || parts.length < 5 + argc) {
            respondErr(id, "bad argc: " + argc);
            return;
        }
        int[] args = new int[argc];
        for (int i = 0; i < argc; i++) {
            args[i] = BridgeProtocol.parseInt(parts[5 + i], 0);
        }
        try {
            Object device = getDevice(className);
            int value = invokeInt(device, method, args);
            respondOk(id, String.valueOf(value));
        } catch (Throwable t) {
            respondErr(id, describe(t));
        }
    }

    private static void handleVoidArgs(int id, String[] parts) {
        String className = parts.length > 2 ? parts[2] : "";
        String method = parts.length > 3 ? parts[3] : "";
        int argc = parseIntPart(parts, 4, -1);
        int tailObject = parseIntPart(parts, 5, 0);
        if (argc < 0 || argc > 8 || parts.length < 6 + argc) {
            respondErr(id, "bad argc: " + argc);
            return;
        }
        int[] args = new int[argc];
        for (int i = 0; i < argc; i++) {
            args[i] = BridgeProtocol.parseInt(parts[6 + i], 0);
        }
        try {
            Object device = getDevice(className);
            invokeVoidWithArgs(device, method, args, tailObject != 0);
            respondOk(id, null);
        } catch (Throwable t) {
            respondErr(id, describe(t));
        }
    }

    private static String status() {
        StringBuilder sb = new StringBuilder();
        sb.append("version=").append(BridgeProtocol.PROTOCOL_VERSION);
        sb.append(";uid=").append(Process.myUid());
        sb.append(";pid=").append(Process.myPid());
        try {
            Object auto = sFakeContext.getSystemService("auto");
            sb.append(";auto=").append(auto != null ? auto.getClass().getName() : "null");
        } catch (Throwable t) {
            sb.append(";auto=ERR:").append(describe(t));
        }
        return sb.toString();
    }

    private static int parseIntPart(String[] parts, int index, int fallback) {
        if (parts == null || index >= parts.length) return fallback;
        return BridgeProtocol.parseInt(parts[index], fallback);
    }

    private static Object getDevice(String className) throws Exception {
        if (className == null || className.isEmpty()) {
            throw new IllegalArgumentException("empty class name");
        }
        synchronized (sDevices) {
            if (sDevices.containsKey(className)) {
                return sDevices.get(className);
            }
        }
        Object device = createDevice(className);
        synchronized (sDevices) {
            if (!sDevices.containsKey(className)) {
                sDevices.put(className, device);
            }
            return sDevices.get(className);
        }
    }

    private static Object createDevice(String className) throws Exception {
        String alt = alternateClassName(className);
        List<String> candidates = new ArrayList<>();
        candidates.add(className);
        if (alt != null && !alt.equals(className)) candidates.add(alt);

        Throwable notFoundOrSetupError = null;
        Throwable invokeError = null;
        for (String name : candidates) {
            try {
                Class<?> clazz = Class.forName(name);
                Method getInstance = clazz.getDeclaredMethod("getInstance", Context.class);
                getInstance.setAccessible(true);
                Object device = getInstance.invoke(null, sFakeContext);
                if (device == null) {
                    invokeError = new IllegalStateException("getInstance returned null: " + name);
                    log("device null: " + name);
                    continue;
                }
                log("device ready: " + name);
                return device;
            } catch (ClassNotFoundException e) {
                notFoundOrSetupError = e;
            } catch (NoSuchMethodException e) {
                notFoundOrSetupError = e;
            } catch (InvocationTargetException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                invokeError = cause;
                log("device create failed: " + name + " -> " + describe(cause));
            } catch (Throwable t) {
                invokeError = t;
                log("device create failed: " + name + " -> " + describe(t));
            }
        }
        Throwable finalError = invokeError != null ? invokeError : notFoundOrSetupError;
        throw new Exception(describe(finalError != null ? finalError : new ClassNotFoundException(className)));
    }

    private static String alternateClassName(String className) {
        if (className.startsWith("bydservice.android.hardware.bydauto.")) {
            return "android.hardware.bydauto." + className.substring("bydservice.android.hardware.bydauto.".length());
        }
        if (className.startsWith("android.hardware.bydauto.")) {
            return "bydservice.android.hardware.bydauto." + className.substring("android.hardware.bydauto.".length());
        }
        return null;
    }

    private static int invokeInt(Object device, String methodName, int[] args) throws Exception {
        Class<?>[] types = new Class<?>[args.length];
        for (int i = 0; i < types.length; i++) types[i] = int.class;
        Method method = device.getClass().getMethod(methodName, types);
        Object[] boxed = new Object[args.length];
        for (int i = 0; i < args.length; i++) boxed[i] = args[i];
        try {
            Object result = method.invoke(device, boxed);
            if (result instanceof Number) return ((Number) result).intValue();
            return -1;
        } catch (InvocationTargetException e) {
            throw asException(e.getCause() != null ? e.getCause() : e);
        }
    }

    private static void invokeVoid(Object device, String methodName) throws Exception {
        Method method = device.getClass().getMethod(methodName);
        try {
            method.invoke(device);
        } catch (InvocationTargetException e) {
            throw asException(e.getCause() != null ? e.getCause() : e);
        }
    }

    /**
     * 调用带 int 参数的 void 方法。trailingObject=true 时末尾追加一个 null 的 Object 参数，
     * 用于 BYD SDK 的 postEvent(int, int, int, Object) 这类签名。
     */
    private static void invokeVoidWithArgs(Object device, String methodName, int[] args, boolean trailingObject)
            throws Exception {
        int length = args.length + (trailingObject ? 1 : 0);
        Class<?>[] types = new Class<?>[length];
        for (int i = 0; i < args.length; i++) types[i] = int.class;
        if (trailingObject) types[args.length] = Object.class;
        Method method = device.getClass().getMethod(methodName, types);
        Object[] boxed = new Object[length];
        for (int i = 0; i < args.length; i++) boxed[i] = args[i];
        if (trailingObject) boxed[args.length] = null;
        try {
            method.invoke(device, boxed);
        } catch (InvocationTargetException e) {
            throw asException(e.getCause() != null ? e.getCause() : e);
        }
    }

    private static Object invokeObject(Object device, String methodName) throws Exception {
        Method method = device.getClass().getMethod(methodName);
        try {
            return method.invoke(device);
        } catch (InvocationTargetException e) {
            throw asException(e.getCause() != null ? e.getCause() : e);
        }
    }

    private static Exception asException(Throwable t) {
        if (t instanceof Exception) return (Exception) t;
        return new RuntimeException(t);
    }

    private static void registerListener(String className) throws Exception {
        Object device = getDevice(className);
        Class<?> listenerInterface = null;
        for (String name : LISTENER_INTERFACES) {
            try {
                listenerInterface = Class.forName(name);
                break;
            } catch (ClassNotFoundException ignored) {
            }
        }
        if (listenerInterface == null) {
            throw new ClassNotFoundException("IBYDAutoListener not found");
        }
        if (!listenerInterface.isInterface()) {
            throw new IllegalStateException("listener is not an interface: " + listenerInterface.getName());
        }
        Object proxy = Proxy.newProxyInstance(
                listenerInterface.getClassLoader(),
                new Class<?>[]{listenerInterface},
                new ListenerHandler(className));
        Method register = device.getClass().getMethod("registerListener", listenerInterface);
        try {
            register.invoke(device, proxy);
        } catch (InvocationTargetException e) {
            throw asException(e.getCause() != null ? e.getCause() : e);
        }
        synchronized (sDeviceListeners) {
            sDeviceListeners.put(className, proxy);
        }
        log("listener registered: " + className + " via " + listenerInterface.getName());
    }

    private static final class ListenerHandler implements InvocationHandler {
        private final String mClassName;

        ListenerHandler(String className) {
            mClassName = className;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            String name = method.getName();
            // BYD SDK 使用 ArraySet / ConcurrentHashMap 保存监听器，需要正确的 hashCode/equals/toString
            if ("hashCode".equals(name)) {
                return System.identityHashCode(proxy);
            }
            if ("equals".equals(name)) {
                return args != null && args.length >= 1 && proxy == args[0];
            }
            if ("toString".equals(name)) {
                return "BydBridgeListener@" + Integer.toHexString(System.identityHashCode(proxy));
            }
            try {
                if ("onDataChanged".equals(name) && args != null && args.length >= 1 && args[0] != null) {
                    Object event = args[0];
                    int deviceType = readInt(event, "getDeviceType");
                    int eventType = readInt(event, "getEventType");
                    int value = readInt(event, "getValue");
                    double doubleValue = readDouble(event, "getDoubleValue");
                    byte[] buffer = readBytes(event, "getBufferData");
                    String line = "EVENT " + BridgeProtocol.b64(mClassName)
                            + " " + deviceType
                            + " " + eventType
                            + " " + value
                            + " " + Double.doubleToRawLongBits(doubleValue)
                            + " " + BridgeProtocol.b64Bytes(buffer) + "\n";
                    sendRaw(line);
                } else if ("onError".equals(name) && args != null && args.length >= 2) {
                    int code = args[0] instanceof Number ? ((Number) args[0]).intValue() : -1;
                    String msg = args[1] == null ? "" : String.valueOf(args[1]);
                    String line = "ERROR " + BridgeProtocol.b64(mClassName)
                            + " " + code
                            + " " + BridgeProtocol.b64(msg) + "\n";
                    sendRaw(line);
                }
            } catch (Throwable t) {
                log("listener invoke error: " + describe(t));
            }
            return null;
        }
    }

    private static int readInt(Object target, String methodName) {
        try {
            Object v = target.getClass().getMethod(methodName).invoke(target);
            return v instanceof Number ? ((Number) v).intValue() : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    private static double readDouble(Object target, String methodName) {
        try {
            Object v = target.getClass().getMethod(methodName).invoke(target);
            return v instanceof Number ? ((Number) v).doubleValue() : 0.0;
        } catch (Throwable t) {
            return 0.0;
        }
    }

    private static byte[] readBytes(Object target, String methodName) {
        try {
            Object v = target.getClass().getMethod(methodName).invoke(target);
            return v instanceof byte[] ? (byte[]) v : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void respondOk(int id, String payload) {
        StringBuilder sb = new StringBuilder();
        sb.append("R ").append(id).append(" OK");
        if (payload != null) sb.append(' ').append(payload);
        sb.append('\n');
        sendRaw(sb.toString());
    }

    private static void respondErr(int id, String message) {
        sendRaw("R " + id + " ERR " + BridgeProtocol.b64(message == null ? "unknown" : message) + "\n");
    }

    private static void sendRaw(String line) {
        Writer writer;
        synchronized (sClientLock) {
            writer = sClientWriter;
        }
        if (writer == null) return;
        synchronized (sWriteLock) {
            try {
                writer.write(line);
                writer.flush();
            } catch (IOException e) {
                log("write failed: " + e);
            }
        }
    }

    private static void sendDirect(Writer writer, String text) {
        try {
            writer.write(text);
            writer.flush();
        } catch (IOException ignored) {
        }
    }

    private static void closeQuietly(Socket socket) {
        if (socket == null) return;
        try {
            socket.close();
        } catch (Throwable ignored) {
        }
    }

    private static String describe(Throwable t) {
        if (t == null) return "unknown";
        String message = t.getMessage();
        return t.getClass().getName() + (message != null ? ": " + message : "");
    }

    private static void log(String message) {
        System.out.println(TAG + ": " + message);
        System.out.flush();
    }

    /**
     * 自包含的 Context 包装器，绕过 SDK 客户端的 enforceCallingOrSelfPermission，
     * 并为 BYD SDK 提供其依赖的 "auto"/"strategy" 系统服务实例。
     */
    private static final class FakeContext extends ContextWrapper {
        private Object mAutoManager;
        private Object mStrategyManager;

        FakeContext() {
            super(null);
        }

        @Override
        public String getPackageName() {
            return "android";
        }

        @Override
        public Context getApplicationContext() {
            return this;
        }

        @Override
        public Looper getMainLooper() {
            return Looper.getMainLooper();
        }

        @Override
        public ClassLoader getClassLoader() {
            return BridgeMain.class.getClassLoader();
        }

        @Override
        public Object getSystemService(String name) {
            if ("auto".equals(name)) {
                if (mAutoManager == null) {
                    try {
                        Class<?> clazz = Class.forName("android.hardware.BYDAutoManager");
                        Constructor<?> ctor = clazz.getConstructor(Context.class);
                        mAutoManager = ctor.newInstance(this);
                    } catch (Throwable t) {
                        throw new RuntimeException("create BYDAutoManager failed: " + describe(t), t);
                    }
                }
                return mAutoManager;
            }
            if ("strategy".equals(name)) {
                if (mStrategyManager == null) {
                    try {
                        Class<?> clazz = Class.forName("android.strategyservice.StrategyManager");
                        Constructor<?> ctor = clazz.getConstructor(Context.class);
                        mStrategyManager = ctor.newInstance(this);
                    } catch (Throwable t) {
                        throw new RuntimeException("create StrategyManager failed: " + describe(t), t);
                    }
                }
                return mStrategyManager;
            }
            return null;
        }

        @Override
        public void enforceCallingOrSelfPermission(String permission, String message) {
        }

        @Override
        public void enforceCallingPermission(String permission, String message) {
        }

        @Override
        public void enforcePermission(String permission, int pid, int uid, String message) {
        }

        @Override
        public int checkCallingOrSelfPermission(String permission) {
            return PackageManager.PERMISSION_GRANTED;
        }

        @Override
        public int checkCallingPermission(String permission) {
            return PackageManager.PERMISSION_GRANTED;
        }

        @Override
        public int checkPermission(String permission, int pid, int uid) {
            return PackageManager.PERMISSION_GRANTED;
        }

        @Override
        public int checkSelfPermission(String permission) {
            return PackageManager.PERMISSION_GRANTED;
        }

        @Override
        public ContentResolver getContentResolver() {
            return null;
        }

        @Override
        public void sendBroadcast(Intent intent) {
        }
    }
}
