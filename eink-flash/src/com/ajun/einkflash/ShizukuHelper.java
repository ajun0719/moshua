package com.ajun.einkflash;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;

import java.util.ArrayList;
import java.util.List;

import rikka.shizuku.Shizuku;

/**
 * Shizuku 免 Root 通道（参考 lykwzzwzss/InkPaper 的 ShizukuChannel，PolyForm Noncommercial 1.0.0）：
 * <ul>
 *   <li>检测 Shizuku 服务是否在线、本 App 是否已获授权（Shizuku 应用里点「允许」）；</li>
 *   <li>绑定 {@link ShizukuBridgeService}（Shell 身份），接管 Q-Poll 开关、恢复轮询、pm grant；</li>
 *   <li>Shizuku 需由用户自行启动：无线调试（免 Root，无需电脑）或 Root 启动均可。</li>
 * </ul>
 * 所有方法都吞掉异常并返回安全值：没装 Shizuku、服务没启动、授权被拒时 App 仍可走 Root 或直连模式。
 */
public final class ShizukuHelper {
    public static final int UNAVAILABLE = Integer.MIN_VALUE;
    /** 桥接服务版本号：桥接类改动时 +1，Shizuku 会据此重启旧服务。 */
    private static final int SERVICE_VERSION = 1;

    private static volatile IBinder bridgeBinder;
    private static volatile boolean binding;
    private static volatile Shizuku.UserServiceArgs serviceArgs;

    private static final ServiceConnection CONNECTION = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder service) {
            binding = false;
            bridgeBinder = service;
        }

        @Override public void onServiceDisconnected(ComponentName name) {
            binding = false;
            bridgeBinder = null;
        }
    };

    private ShizukuHelper() { }

    /** Shizuku 服务在线（v11 及以上）。 */
    public static boolean isBinderAlive() {
        try {
            return Shizuku.pingBinder() && !Shizuku.isPreV11();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 本 App 是否已获 Shizuku 授权。 */
    public static boolean hasPermission() {
        try {
            return isBinderAlive() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 弹出 Shizuku 授权请求（用户需在 Shizuku 窗口点「允许」）。 */
    public static void requestPermission(int requestCode) {
        try {
            if (isBinderAlive() && !hasPermission()) Shizuku.requestPermission(requestCode);
        } catch (Throwable ignored) { }
    }

    public static boolean isBridgeAvailable() {
        IBinder binder = bridgeBinder;
        return binder != null && binder.isBinderAlive();
    }

    public static void bind(Context context) {
        if (isBridgeAvailable() || binding || !hasPermission()) return;
        try {
            Shizuku.UserServiceArgs args = serviceArgs;
            if (args == null) {
                args = new Shizuku.UserServiceArgs(new ComponentName(context.getPackageName(), ShizukuBridgeService.class.getName()))
                        .daemon(false)
                        .processNameSuffix("nfc_bridge")
                        .debuggable(false)
                        .version(SERVICE_VERSION);
                serviceArgs = args;
            }
            binding = true;
            Shizuku.bindUserService(args, CONNECTION);
        } catch (Throwable t) {
            binding = false;
        }
    }

    public static void unbind() {
        Shizuku.UserServiceArgs args = serviceArgs;
        bridgeBinder = null;
        binding = false;
        if (args == null) return;
        try {
            Shizuku.unbindUserService(args, CONNECTION, false);
        } catch (Throwable ignored) { }
    }

    /** 在后台线程调用：最多等 timeoutMs 让桥接服务连上。 */
    public static boolean ensureConnected(Context context, long timeoutMs) {
        if (isBridgeAvailable()) return true;
        if (!hasPermission()) return false;
        bind(context);
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!isBridgeAvailable() && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(80);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return isBridgeAvailable();
    }

    public static int sendQtag(int action) {
        return transact(ShizukuBridgeService.TRANSACT_QTAG, action);
    }

    public static int resumePolling() {
        return transact(ShizukuBridgeService.TRANSACT_RESUME_POLLING);
    }

    public static int grantSecureSettings() {
        return transact(ShizukuBridgeService.TRANSACT_GRANT_SECURE_SETTINGS);
    }

    public static int bridgeUid() {
        return transact(ShizukuBridgeService.TRANSACT_UID);
    }

    /**
     * 准备 Shizuku 通道（在后台线程调用）：连接桥接服务 → 尝试用 shell 身份给本 App 授予
     * WRITE_SECURE_SETTINGS（失败不影响桥接本身发 Q-Poll）。返回逐步说明。
     */
    public static List<String> prepareSession(Context context) {
        List<String> lines = new ArrayList<>();
        if (!isBinderAlive()) {
            lines.add("Shizuku 服务不在线：请先打开 Shizuku 应用并用无线调试（或 Root）启动服务。");
            return lines;
        }
        if (!hasPermission()) {
            lines.add("Shizuku 正在运行，但本 App 尚未获得授权：请在 Shizuku 弹窗中选择「允许」。");
            return lines;
        }
        lines.add("Shizuku 已授权，正在连接 Shell 桥接服务…");
        boolean connected = ensureConnected(context, 4500);
        if (!connected) {
            lines.add("Shizuku 桥接服务未连上：仍会先尝试 App 自身接口（需已授予 WRITE_SECURE_SETTINGS）。");
            return lines;
        }
        int uid = bridgeUid();
        lines.add("Shizuku 桥接服务已连接（身份 " + (uid == 0 ? "Root" : uid == 2000 ? "Shell/ADB" : "UID " + uid) + "）");
        if (!RootHelper.hasSecureSettings(context)) {
            int code = grantSecureSettings();
            boolean granted = RootHelper.hasSecureSettings(context);
            lines.add(granted ? "WRITE_SECURE_SETTINGS：已通过 Shizuku 授予"
                    : "WRITE_SECURE_SETTINGS：授予未成功（退出码 " + code + "）；不影响 Shell 桥接直接发 Q-Poll");
        } else {
            lines.add("WRITE_SECURE_SETTINGS：已授予");
        }
        return lines;
    }

    private static int transact(int code, int... args) {
        IBinder binder = bridgeBinder;
        if (binder == null || !binder.isBinderAlive()) return UNAVAILABLE;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(ShizukuBridgeService.INTERFACE_DESCRIPTOR);
            for (int arg : args) data.writeInt(arg);
            if (!binder.transact(code, data, reply, 0)) return UNAVAILABLE;
            reply.readException();
            return reply.readInt();
        } catch (RemoteException | RuntimeException e) {
            return UNAVAILABLE;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }
}
