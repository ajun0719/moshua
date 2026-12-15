package com.ajun.einkflash;

import android.app.Activity;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import android.nfc.tech.IsoDep;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.WindowManager;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 一轮前台 NFC 会话：准备 Root/HAL 兼容层 → 开 Q-Poll（QTag）→ 前台 ReaderMode 等标签 →
 * ISO-DEP 直连 → 跑 {@link PanelProtocol}（只读检查或整图刷写）→ 收尾断场、撤租约。
 *
 * <p>针对 Android 16+ / HyperOS 3.x / NXP SN220U（小米 17 Pro Max、Redmi K90 Pro Max 一族）的定案：
 * <ul>
 *   <li>先发 qtag(1) 再把前台 ReaderMode 拉起来（顺序反了 Q-Poll 场起不来）；</li>
 *   <li>presence 延时 90 秒，避免在场检查把刷新波形打断；</li>
 *   <li>D4 之后不喂 DE，保持静默供能或由官方查电模式阻塞到刷完；</li>
 *   <li>结束后 disableReaderMode + qtag(0) 把场彻底断掉，给无源墨水屏壳留出充电复位窗口；</li>
 *   <li>租约文件刷完即删，NFC 立刻恢复普通寻卡。</li>
 * </ul>
 *
 * <p>会话结构参考 yhl88890/qpoll-lite 的 FrontSession / PanelSession 与 lykwzzwzss/InkPaper 的
 * NfcFlashSession（均为 PolyForm Noncommercial 1.0.0）。
 */
public final class FlashSession {
    public interface Events {
        void emit(String kind, String message);
    }

    private static final boolean DEAD_SCREEN_AFTER_REFRESH = Build.VERSION.SDK_INT >= 36;
    private static final int PRESENCE_DELAY_MS = 90_000;
    private static final int SCAN_SECONDS = 45;
    /** 寻卡自愈重挂周期：等不到标签时每 5 秒重登记 ReaderMode 并重发 qtag(1)（等价于锁屏再解锁的复位）。 */
    private static final int REARM_INTERVAL_MS = 5_000;
    private static final int READER_FLAGS = NfcAdapter.FLAG_READER_NFC_A | NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK;

    private final Activity activity;
    private final NfcAdapter adapter;
    private final boolean refresh;
    private final byte[] packed;
    private final boolean officialCheck;
    private final int chargeMs;
    private final int holdSeconds;
    private final Events events;
    private final Runnable onDone;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicBoolean finished = new AtomicBoolean();
    private final AtomicBoolean cancelled = new AtomicBoolean();

    private volatile boolean readerOn, awaitingTag;
    private volatile Thread runner;
    private volatile IsoDep currentIso;
    private volatile long lastSignal = SystemClock.elapsedRealtime();
    private volatile String lastPhase = "";
    private volatile long scanDeadline;
    private PowerManager.WakeLock wakeLock;
    private int rearmCount;

    private FlashSession(Activity activity, NfcAdapter adapter, boolean refresh, byte[] packed,
                         boolean officialCheck, int chargeMs, int holdSeconds, Events events, Runnable onDone) {
        this.activity = activity;
        this.adapter = adapter;
        this.refresh = refresh;
        this.packed = packed;
        this.officialCheck = officialCheck;
        this.chargeMs = chargeMs;
        this.holdSeconds = holdSeconds;
        this.events = events;
        this.onDone = onDone;
    }

    /** 必须从主线程调用。返回的会话对象可用于 cancel()。 */
    public static FlashSession start(Activity activity, boolean refresh, byte[] packed, boolean officialCheck,
                                     int chargeMs, int holdSeconds, Events events, Runnable onDone) {
        NfcAdapter adapter = NfcAdapter.getDefaultAdapter(activity);
        if (adapter == null) {
            events.emit("ERROR", "这台手机没有 NFC 硬件");
            if (onDone != null) onDone.run();
            return null;
        }
        if (!adapter.isEnabled()) {
            events.emit("ERROR", "NFC 关着，请先在系统设置或控制中心打开 NFC，再回来点一次");
            if (onDone != null) onDone.run();
            return null;
        }
        FlashSession session = new FlashSession(activity, adapter, refresh, packed, officialCheck,
                chargeMs, holdSeconds, events, onDone);
        session.prepareThenBegin();
        return session;
    }

    /** 后台线程做 root / 授权 / 兼容层准备（su 可能弹授权框、注入要一两秒），完成后回主线程开寻卡。 */
    private void prepareThenBegin() {
        Thread prepare = new Thread(() -> {
            if (cancelled.get()) {
                main.post(() -> finish("已取消"));
                return;
            }
            signal("STAGE", "prepare|正在准备权限通道（Root / Shizuku / 直连）");
            boolean hookReady = Privilege.prepareForSession(activity, message -> signal("PREPARE", message));
            if (cancelled.get()) {
                main.post(() -> finish("已取消"));
                return;
            }
            main.post(() -> begin(hookReady));
        }, "eink-prepare");
        prepare.start();
    }

    private void begin(boolean hookReady) {
        if (finished.get() || cancelled.get()) {
            finish("已取消");
            return;
        }
        readerOn = true;
        lastPhase = "scanning";
        lastSignal = SystemClock.elapsedRealtime();
        keepScreenAwake();
        if (DEAD_SCREEN_AFTER_REFRESH) {
            // Android 16+：先开 QTag 再开 ReaderMode，控制器从第一帧就用 Q-Poll 发现。
            int code = qtag(0x01);
            signal("QTAG_ON", "Q-Poll 开关 qtag(1) 返回 " + code
                    + (code == 0 ? "（系统已接受）" : (hookReady ? "（未接受，将依靠 HAL 兼容层寻卡）" : "（未接受）")));
            if (code != 0 && !hookReady) {
                signal("ERROR", qtagFailureMessage(code));
                finish("没开始");
                return;
            }
            try {
                adapter.enableReaderMode(activity, tag -> main.post(() -> onTag(tag)), READER_FLAGS, readerOptions());
            } catch (Throwable e) {
                signal("ERROR", "开启前台寻卡失败：" + describe(e));
                finish("没开始");
                return;
            }
            // HyperOS 3 在注册 ReaderMode 后可能暂停 NFC 轮询：经 Shizuku 桥接请求系统恢复。
            if (code == 0 && ShizukuHelper.isBridgeAvailable()) requestPollingResume();
        } else {
            try {
                adapter.disableReaderMode(activity);
                adapter.enableReaderMode(activity, tag -> main.post(() -> onTag(tag)), READER_FLAGS, readerOptions());
            } catch (Throwable e) {
                signal("ERROR", "开启前台寻卡失败：" + describe(e));
                finish("没开始");
                return;
            }
            int code = qtag(0x01);
            signal("QTAG_ON", "Q-Poll 开关 qtag(1) 返回 " + code + (code == 0 ? "（系统已接受）" : "（未接受）"));
            if (code != 0 && !hookReady) {
                signal("ERROR", qtagFailureMessage(code));
                finish("没开始");
                return;
            }
            narrowDiscoveryToQPoll();
        }
        awaitingTag = true;
        rearmCount = 0;
        scanDeadline = SystemClock.elapsedRealtime() + SCAN_SECONDS * 1000L;
        main.postDelayed(scanTimeout, SCAN_SECONDS * 1000L);
        main.postDelayed(rearmTask, REARM_INTERVAL_MS);
        signal("READER_ON", "前台寻卡已开启" + (hookReady ? "（HAL 兼容层生效中）" : "")
                + "：请把墨水屏壳紧贴手机背面 NFC 区域并压稳，等待 " + SCAN_SECONDS + " 秒");
    }

    /**
     * 会话期间唤醒并保持屏幕点亮：远程控制（小米智能互联等）或正常使用时若中途息屏/进锁屏，
     * 前台 ReaderMode 会失效、NFC 停止轮询，导致「识别不到屏」。锁屏再解锁能恢复正是这个原因。
     */
    private void keepScreenAwake() {
        try {
            activity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } catch (Throwable ignored) { }
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) activity.getSystemService(Activity.POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                            | PowerManager.ACQUIRE_CAUSES_WAKEUP | PowerManager.ON_AFTER_RELEASE, "einkflash:flash");
                    wakeLock.setReferenceCounted(false);
                }
            }
            if (wakeLock != null) wakeLock.acquire(600_000L);
        } catch (Throwable ignored) { }
    }

    private void releaseScreenAwake() {
        try {
            activity.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } catch (Throwable ignored) { }
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Throwable ignored) { }
    }

    /**
     * 寻卡自愈重挂：45 秒等待期内每 5 秒把 ReaderMode 注销再登记，并按平台顺序重发 qtag(0)/qtag(1)
     * （Android 16+ 先 qtag(1) 再 enableReaderMode；旧平台相反），Shizuku 桥接可用时再请求恢复轮询。
     * 这与「锁屏再解锁后立刻能识别」对 NFC 控制器做的复位等价，但不用用户手动锁屏。
     */
    private final Runnable rearmTask = new Runnable() {
        @Override
        public void run() {
            if (finished.get() || !awaitingTag || cancelled.get()) return;
            rearmCount++;
            try {
                adapter.disableReaderMode(activity);
                if (DEAD_SCREEN_AFTER_REFRESH) {
                    qtag(0x00);
                    int code = qtag(0x01);
                    adapter.enableReaderMode(activity, tag -> main.post(() -> onTag(tag)), READER_FLAGS, readerOptions());
                    if (code == 0 && ShizukuHelper.isBridgeAvailable()) requestPollingResume();
                } else {
                    adapter.enableReaderMode(activity, tag -> main.post(() -> onTag(tag)), READER_FLAGS, readerOptions());
                    qtag(0x01);
                    narrowDiscoveryToQPoll();
                }
                signal("REARM", "寻卡自愈重挂 #" + rearmCount + "：已重新登记 ReaderMode 并重发 Q-Poll 开关（等价锁屏再解锁复位）");
            } catch (Throwable e) {
                signal("REARM", "寻卡重挂 #" + rearmCount + " 失败（继续等待）：" + describe(e));
            }
            if (!finished.get() && awaitingTag) main.postDelayed(this, REARM_INTERVAL_MS);
        }
    };

    private final Runnable scanTimeout = () -> {
        if (finished.get() || !awaitingTag) return;
        awaitingTag = false;
        signal("ERROR", SCAN_SECONDS + " 秒内没感应到墨水屏。请检查：壳贴在手机背面 NFC 区域（通常在摄像头附近）；"
                + "NFC 已开启；已点「一键准备」（Root 或 Shizuku 授权）；摘掉过厚的手机壳再试。");
        finish("没找到屏幕");
    };

    /** HyperOS 在注册 ReaderMode 后可能暂停 NFC 轮询：经 Shizuku 桥接请求系统恢复（后台线程，不阻塞寻卡）。 */
    private void requestPollingResume() {
        Thread t = new Thread(() -> {
            int status = ShizukuHelper.resumePolling();
            if (status == 1 || status == 2) {
                signal("POLLING_RESUME", status == 1 ? "已请求系统恢复 NFC 轮询（系统接受）" : "系统 NFC 轮询已处于开启状态");
            } else {
                signal("POLLING_RESUME", "恢复 NFC 轮询请求返回 " + status + "（继续等待寻卡）");
            }
        }, "polling-resume");
        t.start();
    }

    /** qtag(1) 未成功且没有 HAL 兼容层兜底时的可操作提示。 */
    private String qtagFailureMessage(int code) {
        String advice;
        if (ShizukuHelper.isBinderAlive()) {
            advice = ShizukuHelper.hasPermission()
                    ? "Shizuku 已授权但发送 Q-Poll 被系统拒绝：请开关一次 NFC 或重启 Shizuku 服务后重试。"
                    : "检测到 Shizuku 但尚未授权：请点「一键准备」并在 Shizuku 弹窗选「允许」。";
        } else {
            advice = "当前为直连模式（无 Root / Shizuku）：Android 16+ 普通应用无权发送厂商私有 NFC 指令，"
                    + "请安装 Shizuku 并用无线调试启动（免 Root、无需电脑），或授予 Root。";
        }
        return "无法开启 Q-Poll 寻卡（qtag(1) 返回 " + code + "）：" + advice;
    }

    private final Runnable watchdog = new Runnable() {
        @Override
        public void run() {
            if (finished.get()) return;
            long quiet = SystemClock.elapsedRealtime() - lastSignal;
            long limit = "refreshing".equals(lastPhase) ? 50_000L : 12_000L;
            if (quiet > limit) {
                signal("ERROR", "通信卡住了（" + (quiet / 1000) + " 秒没有任何回应）。通常是贴合松了或屏被挪动，"
                        + "已强制结束本轮；把壳贴稳后重新点一次即可。");
                closeIsoQuietly();
                finish("通信超时");
                return;
            }
            main.postDelayed(this, 2000);
        }
    };

    /** ReaderMode 回调（主线程）：只做搬运，长耗时通信放到工作线程。 */
    private void onTag(Tag tag) {
        if (finished.get() || runner != null || !awaitingTag) return;
        awaitingTag = false;
        main.removeCallbacks(scanTimeout);
        main.removeCallbacks(rearmTask);
        String uid = PanelProtocol.toHex(tag.getId());
        signal("TAG", "已感应到墨水屏标签 UID=" + uid + "，正在建立 ISO-DEP 连接…");
        Thread thread = new Thread(() -> {
            try {
                execute(tag);
                if (!refresh) signal("RESULT", "D1 只读检查通过：屏幕规格与原厂扫描配置一致，未写入任何图像");
            } catch (InterruptedException e) {
                signal("CANCELLED", e.getMessage() == null ? "已停止" : e.getMessage());
            } catch (Throwable e) {
                if (cancelled.get()) signal("CANCELLED", "已停止；屏幕画面请目视确认");
                else signal("ERROR", describe(e));
            } finally {
                finish("本轮结束");
            }
        }, "eink-flash");
        runner = thread;
        thread.start();
        main.postDelayed(watchdog, 3000);
    }

    /** 连接阶段失败（尚未发出任何 APDU）允许重连最多 3 次；协议一旦开始就不自动重试写入。 */
    private void execute(Tag tag) throws Exception {
        final byte[] uid = tag.getId().clone();
        BeforeApdu last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            if (cancelled.get()) throw new InterruptedException("已停止");
            try {
                runSession(tag);
                return;
            } catch (BeforeApdu e) {
                last = e;
                if (attempt >= 3 || cancelled.get()) break;
                if (!Arrays.equals(uid, tag.getId())) throw new IOException("重新感应到不同的标签 UID，已停止");
                signal("RECONNECT", "连接失败（尚未发送指令），重试 " + (attempt + 1) + " / 3");
                Thread.sleep(200);
            }
        }
        if (last != null) throw last.cause;
    }

    private void runSession(Tag tag) throws Exception {
        long extraHold = officialCheck ? 0 : 1000L * Math.max(0, holdSeconds - PanelProtocol.DEFAULT_HOLD_SECONDS);
        final long deadline = SystemClock.elapsedRealtime() + (refresh ? 240_000L + chargeMs + extraHold : 20_000L);
        PanelProtocol.Control control = new PanelProtocol.Control() {
            @Override public long now() { return SystemClock.elapsedRealtime(); }

            @Override public void sleep(long ms) throws Exception { Thread.sleep(ms); }

            @Override public void check() throws Exception {
                if (cancelled.get()) throw new InterruptedException("已停止；屏幕画面请目视确认");
                if (now() > deadline) throw new IllegalStateException("本轮通信超过总预算，已停止，不自动重试写入");
            }

            @Override public void event(String kind, String message) {
                if ("STAGE".equals(kind)) {
                    int bar = message.indexOf('|');
                    if (bar > 0) lastPhase = message.substring(0, bar);
                } else if ("HOLD".equals(kind)) {
                    lastPhase = "refreshing";
                } else if ("PROGRESS".equals(kind)) {
                    lastPhase = "uploading";
                }
                signal(kind, message);
            }
        };
        control.check();
        IsoDep iso = IsoDep.get(tag);
        if (iso == null) throw new IllegalArgumentException("目标未提供 ISO-DEP，未发送 APDU");
        currentIso = iso;
        try {
            long started = SystemClock.elapsedRealtime();
            signal("STAGE", "connecting|建立 ISO-DEP 连接");
            try {
                iso.connect();
            } catch (IOException e) {
                signal("CONNECT_FAILED", "耗时 " + (SystemClock.elapsedRealtime() - started) + " ms：" + e);
                throw new BeforeApdu(e);
            }
            int max = iso.getMaxTransceiveLength();
            signal("CONNECTED", "ISO-DEP 已连接（" + (SystemClock.elapsedRealtime() - started) + " ms，单包上限 " + max + " 字节）");
            if (max < 257) throw new IllegalArgumentException("平台单次 APDU 上限不足 257 字节");
            PanelProtocol protocol = new PanelProtocol((command, timeout) -> {
                control.check();
                int remaining = (int) Math.max(1, deadline - control.now());
                iso.setTimeout(Math.min(timeout, remaining));
                try {
                    return iso.transceive(command);
                } catch (IOException e) {
                    signal("APDU_FAILED", "INS=" + String.format("%02X", command[1] & 255) + "；" + e);
                    throw e;
                }
            }, control);
            if (refresh) protocol.write(packed, officialCheck, chargeMs, holdSeconds);
            else protocol.identify();
        } finally {
            currentIso = null;
            try {
                iso.close();
            } catch (Exception ignored) { }
        }
    }

    /** 用户点「停止」：置取消标记并关闭 ISO-DEP，让阻塞中的 transceive 立刻返回。 */
    public void cancel() {
        if (!cancelled.compareAndSet(false, true)) return;
        closeIsoQuietly();
        if (runner == null) main.post(() -> finish("已取消"));
    }

    private void closeIsoQuietly() {
        IsoDep iso = currentIso;
        if (iso != null) {
            try {
                iso.close();
            } catch (Exception ignored) { }
        }
    }

    /** 收尾（幂等）：关 ReaderMode → qtag(0) 断场 → 删租约 → 通知界面。 */
    private void finish(String reason) {
        if (!finished.compareAndSet(false, true)) return;
        awaitingTag = false;
        main.post(() -> {
            main.removeCallbacks(scanTimeout);
            main.removeCallbacks(rearmTask);
            main.removeCallbacks(watchdog);
            releaseScreenAwake();
            if (readerOn) {
                try {
                    adapter.disableReaderMode(activity);
                } catch (Throwable ignored) { }
                int off = qtag(0x00);
                readerOn = false;
                signal("READER_OFF", DEAD_SCREEN_AFTER_REFRESH
                        ? "已关闭寻卡并断开 Q-Poll 场（qtag(0)=" + off + "），屏幕进入充电复位"
                        : "已关闭本轮寻卡（qtag(0)=" + off + "）");
            }
            // 无论 reader 是否打开过（例如在准备阶段就被取消），都撤掉租约，避免兼容层残留生效。
            Thread release = new Thread(RootHelper::releaseLease, "lease-release");
            release.start();
            signal("END", reason);
            if (onDone != null) onDone.run();
        });
    }

    private void signal(String kind, String message) {
        lastSignal = SystemClock.elapsedRealtime();
        if (Looper.myLooper() == Looper.getMainLooper()) {
            events.emit(kind, message);
        } else {
            main.post(() -> events.emit(kind, message));
        }
    }

    private Bundle readerOptions() {
        Bundle options = new Bundle();
        options.putInt(NfcAdapter.EXTRA_READER_PRESENCE_CHECK_DELAY, PRESENCE_DELAY_MS);
        return options;
    }

    /** 页面销毁时的兜底清理。 */
    public static void teardown(Activity activity) {
        try {
            NfcAdapter adapter = NfcAdapter.getDefaultAdapter(activity);
            if (adapter != null) {
                try {
                    adapter.disableReaderMode(activity);
                } catch (Throwable ignored) { }
                try {
                    Method open = NfcAdapter.class.getMethod("sendVendorNciMessage",
                            int.class, int.class, int.class, byte[].class);
                    open.invoke(adapter, 1, 15, 112, new byte[]{0x31, 0x00});
                } catch (Throwable ignored) { }
            }
        } catch (Throwable ignored) { }
        new Thread(RootHelper::releaseLease, "lease-teardown").start();
    }

    // ─────────────────────────── Q-Poll 开关（NXP 私有 NCI：QTag） ───────────────────────────

    /**
     * 发 Q-Poll 开关：优先 Android 16+ 公开接口 {@code NfcAdapter.sendVendorNciMessage}
     * （需要 root 授予的 WRITE_SECURE_SETTINGS），失败再试隐藏的 INfcAdapter 反射（Android 15 及以下）。
     * 返回 NFC 服务原始返回值，0 = 接受。
     */
    private int qtag(int action) {
        // 1) App 自身身份 · Android 16+ 公开接口（需 WRITE_SECURE_SETTINGS：Root 或 Shizuku 代授后可用）
        try {
            Method open = NfcAdapter.class.getMethod("sendVendorNciMessage",
                    int.class, int.class, int.class, byte[].class);
            Object code = open.invoke(adapter, 1, 15, 112, new byte[]{0x31, (byte) action});
            if (code instanceof Integer) {
                int value = (Integer) code;
                if (value == 0 || action == 0) return value;
                signal("QTAG_INFO", "公开接口 sendVendorNciMessage 返回 " + value);
            }
        } catch (NoSuchMethodException e) {
            signal("QTAG_INFO", "系统没有公开 sendVendorNciMessage（Android < 16），改走隐藏接口");
        } catch (Throwable e) {
            signal("QTAG_INFO", "公开接口调用失败：" + describe(e));
        }
        // 2) App 自身身份 · 隐藏 INfcAdapter 反射（Android 15 及以下 / 未封禁隐藏接口的 ROM 免权限可用）
        try {
            Class<?> manager = Class.forName("android.os.ServiceManager");
            IBinder binder = (IBinder) manager.getMethod("getService", String.class).invoke(null, "nfc");
            if (binder != null) {
                Object service = Class.forName("android.nfc.INfcAdapter$Stub")
                        .getMethod("asInterface", IBinder.class).invoke(null, binder);
                for (Method m : service.getClass().getMethods()) {
                    if (m.getName().equals("sendVendorNciMessage") && m.getParameterTypes().length == 4) {
                        m.setAccessible(true);
                        Object code = m.invoke(service, 1, 15, 112, new byte[]{0x31, (byte) action});
                        int value = code instanceof Integer ? (Integer) code : -1;
                        if (value == 0 || action == 0) return value;
                        signal("QTAG_INFO", "隐藏接口 sendVendorNciMessage 返回 " + value);
                        break;
                    }
                }
            }
        } catch (Throwable e) {
            signal("QTAG_INFO", "隐藏接口调用失败：" + describe(e));
        }
        // 3) Shizuku 桥接：由 Shell 身份的 UserService 代发（免 Root）
        if (ShizukuHelper.isBridgeAvailable()) {
            int viaBridge = ShizukuHelper.sendQtag(action);
            if (viaBridge != ShizukuHelper.UNAVAILABLE) {
                signal("QTAG_INFO", "Q-Poll 开关经 Shizuku 桥接（Shell 身份）发送，返回 " + viaBridge);
                return viaBridge;
            }
            signal("QTAG_INFO", "Shizuku 桥接发送 Q-Poll 失败");
        }
        return -1;
    }

    /** Android 15 及以下：把系统发现配置收窄成「单项 0x71」；失败不影响流程。 */
    private void narrowDiscoveryToQPoll() {
        try {
            Class<?> manager = Class.forName("android.os.ServiceManager");
            IBinder binder = (IBinder) manager.getMethod("getService", String.class).invoke(null, "nfc");
            if (binder == null) return;
            Object service = Class.forName("android.nfc.INfcAdapter$Stub")
                    .getMethod("asInterface", IBinder.class).invoke(null, binder);
            Method update = null;
            for (Method m : service.getClass().getMethods()) {
                if (m.getName().equals("updateDiscoveryTechnology")) {
                    update = m;
                    break;
                }
            }
            if (update == null) return;
            IBinder token = new android.os.Binder();
            int count = update.getParameterCount();
            Object result;
            if (count >= 3) result = update.invoke(service, Arrays.copyOfRange(new Object[]{token, 0x71, 0, null}, 0, count));
            else result = update.invoke(service, token, 0x71);
            signal("DISCOVERY", "发现配置已请求收窄到单项 Q-Poll（0x71），返回=" + result);
        } catch (Throwable e) {
            signal("DISCOVERY_SKIP", "收窄发现被系统拒绝（按默认配置继续）：" + describe(e));
        }
    }

    private static String describe(Throwable e) {
        Throwable t = e;
        while (t instanceof InvocationTargetException && t.getCause() != null) t = t.getCause();
        String message = t.getMessage();
        return t.getClass().getSimpleName() + (message == null || message.isEmpty() ? "" : ": " + message);
    }

    private static final class BeforeApdu extends Exception {
        final IOException cause;

        BeforeApdu(IOException cause) {
            super(cause);
            this.cause = cause;
        }
    }
}
