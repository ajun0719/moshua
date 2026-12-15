package com.ajun.einkflash;

import android.content.pm.ApplicationInfo;
import android.os.Binder;
import android.os.Parcel;
import android.os.Process;
import android.os.RemoteException;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;

/**
 * Shizuku UserService：由 Shizuku 以 Shell（UID 2000，无线调试启动时连 Root 都不需要）或 Root 身份拉起，
 * 以裸 Binder 暴露三个能力：
 * <ul>
 *   <li>TRANSACT_QTAG(5)：调用 {@code INfcAdapter.sendVendorNciMessage(1, 15, 112, {0x31, action})} 收发 Q-Poll 开关；</li>
 *   <li>TRANSACT_RESUME_POLLING(6)：调用 {@code INfcAdapter.resumePolling()}，恢复 HyperOS 在注册 ReaderMode 后暂停的 NFC 轮询；</li>
 *   <li>TRANSACT_GRANT_SECURE_SETTINGS(7)：以 Shell 身份执行 {@code pm grant <pkg> android.permission.WRITE_SECURE_SETTINGS}，
 *       让 App 自身也能走公开的 {@code NfcAdapter.sendVendorNciMessage}。</li>
 * </ul>
 * 仅接受本 App UID 的调用；Shizuku 销毁服务（16777115）时退出进程。
 * 结构参考 lykwzzwzss/InkPaper 的 ShizukuBridgeService.kt（PolyForm Noncommercial 1.0.0）。
 */
public final class ShizukuBridgeService extends Binder {
    public static final String INTERFACE_DESCRIPTOR = "com.ajun.einkflash.NfcSession";
    public static final int TRANSACT_UID = 4;
    public static final int TRANSACT_QTAG = 5;
    public static final int TRANSACT_RESUME_POLLING = 6;
    public static final int TRANSACT_GRANT_SECURE_SETTINGS = 7;
    private static final int TRANSACT_SHIZUKU_DESTROY = 16777115;
    private static final String PACKAGE = "com.ajun.einkflash";

    private final int appUid;
    private final String appPackage;
    private Class<?> nfcType;
    private Object nfcService;

    public ShizukuBridgeService() {
        int uid = Process.myUid();
        if (uid != 0 && uid != 2000) throw new SecurityException("Shell/root privilege required (uid=" + uid + ")");
        ApplicationInfo info = resolveAppInfo();
        appUid = info.uid;
        appPackage = info.packageName != null ? info.packageName : PACKAGE;
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        if (code == TRANSACT_SHIZUKU_DESTROY) {
            System.exit(0);
            return true;
        }
        if (code < TRANSACT_UID || code > TRANSACT_GRANT_SECURE_SETTINGS) return super.onTransact(code, data, reply, flags);
        if (getCallingUid() != appUid) throw new SecurityException("Unauthorized caller");
        data.enforceInterface(INTERFACE_DESCRIPTOR);
        switch (code) {
            case TRANSACT_UID:
                if (reply != null) {
                    reply.writeNoException();
                    reply.writeInt(Process.myUid());
                }
                return true;
            case TRANSACT_QTAG: {
                int action = data.readInt();
                int result;
                try {
                    result = sendVendorQtag(action);
                } catch (Throwable t) {
                    result = -1;
                }
                if (reply != null) {
                    reply.writeNoException();
                    reply.writeInt(result);
                }
                return true;
            }
            case TRANSACT_RESUME_POLLING: {
                int status;
                try {
                    status = resumePolling();
                } catch (Throwable t) {
                    status = -1;
                }
                if (reply != null) {
                    reply.writeNoException();
                    reply.writeInt(status);
                }
                return true;
            }
            case TRANSACT_GRANT_SECURE_SETTINGS: {
                int result = grantSecureSettings();
                if (reply != null) {
                    reply.writeNoException();
                    reply.writeInt(result);
                }
                return true;
            }
            default:
                return false;
        }
    }

    private void ensureNfc() throws Exception {
        if (nfcType != null && nfcService != null) return;
        Object binder = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "nfc");
        if (binder == null) throw new IllegalStateException("NFC service unavailable");
        nfcType = Class.forName("android.nfc.INfcAdapter");
        nfcService = Class.forName("android.nfc.INfcAdapter$Stub")
                .getMethod("asInterface", Class.forName("android.os.IBinder"))
                .invoke(null, binder);
    }

    private int sendVendorQtag(int action) throws Exception {
        ensureNfc();
        Method method = nfcType.getMethod("sendVendorNciMessage", int.class, int.class, int.class, byte[].class);
        Object result = method.invoke(nfcService, 1, 15, 112, new byte[]{0x31, (byte) action});
        return result instanceof Integer ? (Integer) result : -1;
    }

    private int resumePolling() throws Exception {
        ensureNfc();
        Object result = nfcType.getMethod("resumePolling").invoke(nfcService);
        return result instanceof Integer ? (Integer) result : 1;
    }

    private int grantSecureSettings() {
        java.lang.Process process = null;
        try {
            process = new ProcessBuilder("sh", "-c",
                    "pm grant " + appPackage + " android.permission.WRITE_SECURE_SETTINGS")
                    .redirectErrorStream(true).start();
            BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()));
            while (reader.readLine() != null) { /* 丢弃输出，只看退出码 */ }
            return process.waitFor();
        } catch (Throwable t) {
            return -1;
        } finally {
            if (process != null) process.destroy();
        }
    }

    /** 在 Shizuku 的 shell/root 进程里通过 IPackageManager 查本 App 的 uid 与包名。 */
    private static ApplicationInfo resolveAppInfo() {
        try {
            Object pm = Class.forName("android.app.ActivityThread").getMethod("getPackageManager").invoke(null);
            Class<?> ipm = Class.forName("android.content.pm.IPackageManager");
            ApplicationInfo info;
            try {
                info = (ApplicationInfo) ipm.getMethod("getApplicationInfo", String.class, long.class, int.class)
                        .invoke(pm, PACKAGE, 0L, 0);
            } catch (NoSuchMethodException e) {
                info = (ApplicationInfo) ipm.getMethod("getApplicationInfo", String.class, int.class, int.class)
                        .invoke(pm, PACKAGE, 0, 0);
            }
            if (info == null) throw new IllegalStateException("Package " + PACKAGE + " not found");
            return info;
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("resolve app info failed: " + e);
        }
    }
}
