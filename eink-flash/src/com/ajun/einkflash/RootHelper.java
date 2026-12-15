package com.ajun.einkflash;

import android.content.Context;
import android.content.pm.PackageManager;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Root 侧准备工作（需要 KernelSU / Magisk 等已授权本 App）：
 *
 * <ol>
 *   <li>探测 root；</li>
 *   <li>用 root 执行 {@code pm grant}，给本 App 授予 WRITE_SECURE_SETTINGS
 *       —— Android 16+ 上公开接口 {@code NfcAdapter.sendVendorNciMessage}（Q-Poll 开关）需要它；</li>
 *   <li>把 HAL 兼容层（libqpollhook.so + qpoll-inject）部署到 /data/vendor/nfc/qpolllab 并注入 NFC HAL：
 *       只在 6 分钟租约文件 /data/vendor/nfc/qpolllab/enable 新鲜时，把出站 RF_DISCOVER 的 NFC-A
 *       发现类型 0x00 改写成华为壳认的 Q-Poll 0x71，并把回包里的 0x71 改写回 0x00；</li>
 *   <li>刷完即删除租约，让 NFC 立刻恢复普通寻卡。</li>
 * </ol>
 *
 * <p>兼容层二进制与其部署/注入思路来自 yhl88890/qpoll-lite（PolyForm Noncommercial 1.0.0，
 * 上游 HBWuChang 在 ZhaoGY-N/huawei-nfc-eink-android-app Issue #3 公开的 SN220 HAL 改写方案）。
 * 本 App 不修改系统分区文件、不写屏幕驱动 DB/DA。
 */
public final class RootHelper {
    private static final String DIR = "/data/vendor/nfc/qpolllab";
    private static final String LIB_NAME = "libqpollhook.so";
    private static final String INJECT_NAME = "qpoll-inject";
    private static final String LEASE = DIR + "/enable";
    private static final String ASSET_DIR = "native/arm64-v8a/";
    private static final String[] SU_BINARIES = {
            "/system/bin/su", "/system/xbin/su", "/debug_ramdisk/su", "/sbin/su", "su"
    };

    public interface Sink {
        void report(String line);
    }

    /** 本轮实际使用的绝对路径（文件名带内容哈希，内容变化时就是新文件，避免覆盖已映射的 .so）。 */
    private static volatile String deployedLibPath = DIR + "/" + LIB_NAME;
    private static volatile String deployedInjectPath = DIR + "/" + INJECT_NAME;

    private RootHelper() { }

    public static boolean hasRoot() {
        return rootProbe().contains("uid=0");
    }

    public static String rootProbe() {
        return exec("id").trim();
    }

    public static boolean hasSecureSettings(Context context) {
        return context.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS")
                == PackageManager.PERMISSION_GRANTED;
    }

    public static String grantSecureSettings(Context context) {
        if (hasSecureSettings(context)) return "已授予";
        String probe = rootProbe();
        if (!probe.contains("uid=0")) return "无 Root 权限（" + firstLine(probe) + "）";
        String out = exec("pm grant " + context.getPackageName() + " android.permission.WRITE_SECURE_SETTINGS 2>&1");
        return hasSecureSettings(context) ? "授权成功" : "授权失败：" + firstLine(out);
    }

    /**
     * 刷写/检查前调用：授权 → 部署并注入 HAL 兼容层 → 续租约。返回是否兼容层就绪。
     * 兼容层不就绪不代表一定失败：部分 SN220 机型系统原生支持 Q-Poll。
     */
    public static boolean prepareForSession(Context context, Sink sink) {
        String probe = rootProbe();
        if (!probe.contains("uid=0")) {
            sink.report("Root 未授权（" + firstLine(probe) + "）：跳过兼容层，按系统原生 Q-Poll 尝试");
            return false;
        }
        sink.report("Root 已授权（" + firstLine(probe).replace("\n", " ") + "）");
        if (!hasSecureSettings(context)) {
            sink.report("WRITE_SECURE_SETTINGS：" + grantSecureSettings(context));
        } else {
            sink.report("WRITE_SECURE_SETTINGS：已授予");
        }
        boolean hook = ensureReady(context, sink);
        if (!hook) sink.report("HAL 兼容层未就绪：继续按系统原生 Q-Poll 尝试");
        return hook;
    }

    private static boolean ensureReady(Context context, Sink sink) {
        if (!deploy(context, sink)) return false;
        String mapped = null;
        for (String candidate : new String[]{deployedLibPath, DIR + "/" + LIB_NAME}) {
            if (exec(deployedInjectPath + " " + candidate + " --status").contains("stable=")) {
                mapped = candidate;
                break;
            }
        }
        if (mapped == null) {
            String injected = exec(deployedInjectPath + " " + deployedLibPath);
            if (!injected.contains("HAL adapter verified")) {
                sink.report("HAL 兼容层注入失败：" + firstLine(injected));
                return false;
            }
            sink.report("HAL 兼容层已注入 NFC HAL");
        } else {
            deployedLibPath = mapped;
            sink.report("HAL 兼容层已在 HAL 内，直接复用");
        }
        if (!renewLease()) {
            sink.report("HAL 兼容层租约续期失败（请开关一次 NFC 后重试）");
            return false;
        }
        sink.report("HAL 兼容层就绪（租约已激活）");
        return true;
    }

    /** 部署二进制：文件名带内容哈希，不存在才拷贝，并修属主 / 权限 / SELinux 标签。 */
    private static boolean deploy(Context context, Sink sink) {
        File staging = new File(context.getCacheDir(), "hook");
        if (!staging.isDirectory() && !staging.mkdirs()) {
            sink.report("兼容层：临时目录创建失败");
            return false;
        }
        String libName = stage(context, "libqpollhook.so", staging);
        String injectName = stage(context, "qpoll-inject", staging);
        if (libName == null || injectName == null) {
            sink.report("兼容层：从安装包解出二进制失败");
            return false;
        }
        deployedLibPath = DIR + "/" + libName;
        deployedInjectPath = DIR + "/" + injectName;
        String libTmp = new File(staging, libName).getAbsolutePath();
        String injectTmp = new File(staging, injectName).getAbsolutePath();
        String cmd = "mkdir -p " + DIR
                + " ; chcon u:object_r:vendor_file:s0 " + DIR + " 2>/dev/null"
                + " ; if [ ! -f " + deployedLibPath + " ] ; then cp " + libTmp + " " + deployedLibPath
                + " && chown root:root " + deployedLibPath + " && chmod 0755 " + deployedLibPath
                + " && chcon u:object_r:vendor_file:s0 " + deployedLibPath + " 2>/dev/null ; fi"
                + " ; if [ ! -f " + deployedInjectPath + " ] ; then cp " + injectTmp + " " + deployedInjectPath
                + " && chown root:root " + deployedInjectPath + " && chmod 0755 " + deployedInjectPath
                + " && chcon u:object_r:vendor_file:s0 " + deployedInjectPath + " 2>/dev/null ; fi"
                + " ; ls " + deployedLibPath + " " + deployedInjectPath;
        String out = exec(cmd);
        if (out.contains("denied") || out.contains("No such file")) {
            sink.report("兼容层：放不进系统目录，权限被拒绝（" + firstLine(out) + "）");
            return false;
        }
        return true;
    }

    private static String stage(Context context, String asset, File staging) {
        try (InputStream in = context.getAssets().open(ASSET_DIR + asset)) {
            byte[] data = readAll(in);
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            StringBuilder hex = new StringBuilder();
            for (byte b : digest.digest(data)) hex.append(String.format("%02x", b));
            String name = hex + "-" + asset;
            File target = new File(staging, name);
            if (!target.exists() || target.length() != data.length) {
                try (FileOutputStream out = new FileOutputStream(target)) {
                    out.write(data);
                }
            }
            return name;
        } catch (Exception e) {
            return null;
        }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
        return out.toByteArray();
    }

    /** 续租约：hook 只在租约文件 6 分钟内新鲜时生效。 */
    public static boolean renewLease() {
        String out = exec("touch " + LEASE + " ; chown root:root " + LEASE + " ; chmod 0644 " + LEASE
                + " ; test -f " + LEASE + " && echo LEASE_OK");
        return out.contains("LEASE_OK");
    }

    /** 撤租约：让 NFC 立刻恢复普通寻卡（公交卡、门禁卡不受影响）。 */
    public static void releaseLease() {
        exec("rm -f " + LEASE);
    }

    private static String firstLine(String text) {
        String trimmed = text == null ? "" : text.trim();
        if (trimmed.isEmpty()) return "无输出";
        int end = trimmed.indexOf('\n');
        return end < 0 ? trimmed : trimmed.substring(0, end);
    }

    private static String exec(String command) {
        boolean ranAny = false;
        for (String binary : SU_BINARIES) {
            String out = execOnce(binary, command);
            if (out == null) continue;
            ranAny = true;
            if (!out.trim().isEmpty()) return out;
        }
        return ranAny ? "" : "No such file or directory（su 对所有路径都不可见，可能 root 管理器隐藏了 root）";
    }

    private static String execOnce(String binary, String command) {
        StringBuilder out = new StringBuilder();
        Process process = null;
        try {
            process = new ProcessBuilder(binary, "-c", command).redirectErrorStream(true).start();
            try (BufferedReader in = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) out.append(line).append('\n');
            }
            process.waitFor();
            return out.toString();
        } catch (Exception e) {
            return null;
        } finally {
            if (process != null) process.destroy();
        }
    }
}
