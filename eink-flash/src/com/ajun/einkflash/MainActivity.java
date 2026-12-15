package com.ajun.einkflash;

import android.app.Activity;
import android.app.Dialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.nfc.NfcAdapter;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import rikka.shizuku.Shizuku;

/**
 * 墨刷 · 主界面：顶栏(设置) → 设备与权限 → 画面(预览/选图/修图/风格/画幅) → 刷写 → 可折叠日志。
 * 「设置」对话框：屏幕行序、D4 刷新模式、发送前充能；「画质微调」对话框：7 个实时滑块。
 */
public final class MainActivity extends Activity {
    /** v2.1 起换用新偏好文件名：避免沿用 v2.0 保存的「杂色抑制 100%」等参数，首次启动即为 v1 经典观感。 */
    private static final String PREFS = "einkflash2";
    private static final int REQ_PICK = 1001;
    private static final int REQ_CROP = 1002;
    private static final int REQ_BOARD = 1003;
    private static final int REQ_SHIZUKU_PERMISSION = 2001;
    private static final int[] CHARGE_OPTIONS = {0, 5, 10, 20};
    /** 运行日志保留 12 小时：满 12 小时整表清空，平时按时间滚动淘汰过期条目。 */
    private static final long LOG_TTL_MS = 12L * 60 * 60 * 1000L;
    private static final String KEY_LOG_PURGED = "logPurgedAt";
    private static final String[] TUNE_KEYS = {"bright", "contrast", "sat", "sharp", "smooth", "dither", "clean"};
    /** 默认值 = v1 经典观感（亮度/对比度/饱和度/锐化 0，降噪 0，抖动 100%，杂色抑制 0%）。 */
    private static final int[] TUNE_DEFAULTS = {30, 30, 30, 30, 0, 100, 0};
    /** 画质预设（顺序同 TUNE_KEYS）：经典默认 / 清透少点 / 锐利清晰 / 细节增强。 */
    private static final String[] PRESET_NAMES = {"经典默认", "清透少点", "锐利清晰", "细节增强"};
    private static final String[] PRESET_DESC = {
            "v1 经典配方：不降噪、不锐化、不抑制彩点",
            "轻降噪 + 对比 +5 + 抖动 86% + 杂色抑制 60%：斑点多时用",
            "锐化 +8 + 对比 +5 + 轻降噪 + 抖动 93%：轮廓发糊时用",
            "锐化 +12（细锐化 + 大核局部对比）+ 对比 +6 + 降噪 4 + 抖动 94%：想更清晰时用"
    };
    private static final int[][] PRESETS = {
            {30, 30, 30, 30, 0, 100, 0},
            {30, 35, 30, 30, 8, 86, 60},
            {30, 35, 31, 38, 5, 93, 0},
            {30, 36, 31, 42, 4, 94, 0}
    };

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final ArrayDeque<LogItem> logLines = new ArrayDeque<>();
    private final Runnable logPurgeRunnable = new Runnable() {
        @Override public void run() {
            expireLogs(System.currentTimeMillis(), true);
            long wait = LOG_TTL_MS - (System.currentTimeMillis() - prefs.getLong(KEY_LOG_PURGED, 0L));
            main.removeCallbacks(this);
            main.postDelayed(this, Math.max(1000L, wait));
        }
    };

    private static final class LogItem {
        final long at;
        final String text;
        LogItem(long at, String text) { this.at = at; this.text = text; }
    }

    // 顶栏与状态
    private TextView statusMain, statusSub;
    private Button btnPrepare, btnSettings;
    // 画面
    private ImageView previewImage;
    private TextView previewHint, previewInfo;
    private Button btnPick, btnTest, btnCrop, btnRotate, btnFlipH, btnFlipV, btnTune, btnFit, btnBoard;
    private Button[] styleChips;
    // 刷写
    private Button btnIdentity, btnFlash, btnStop;
    private ProgressBar progress;
    private TextView stageText;
    // 日志
    private ScrollView logScroll;
    private TextView logText;
    private Button btnLogToggle;
    private boolean logExpanded = false;
    // 对话框
    private Dialog settingsDialog, tuneDialog;
    private ImageView tunePreview;
    private TextView tuneInfo;
    private SeekBar[] tuneBars;
    private TextView[] tuneValues;
    private Button[] setPanelChips, setModeChips, setChargeChips, setRealChips;
    private boolean bindingTune = false;

    // 偏好 / 参数
    private SharedPreferences prefs;
    private int styleMode = ReinkRaster.MODE_TEXTURE;
    private PanelType panelType = PanelType.A1;
    private boolean officialCheck = true;
    private int chargeSec = 0;
    private boolean cover = true;
    /** true = 实物观感模拟预览（接近真机打印）；false = 理想四色预览（逐像素粒子原色）。不影响发送给屏幕的数据。 */
    private boolean realPreview = true;
    private int sBright = 30, sContrast = 30, sSat = 30, sSharp = 30, sSmooth = 0, sDither = 100, sClean = 100;

    // 图片与渲染状态
    private Bitmap sourceBitmap;
    private int rotation = 0;
    private boolean flipH = false, flipV = false;
    private double cropCx = 0.5, cropCy = 0.5, cropZoom = 1.0;
    private PanelImage.Prepared prepared;
    private Bitmap origPreview;
    private boolean showOriginal = false;
    private int renderGeneration = 0;
    private FlashSession session;
    private boolean busy = false;

    private final Runnable pendingRender = () -> renderNow();

    /** Shizuku 授权结果 / 服务上下线回调。 */
    private final Shizuku.OnRequestPermissionResultListener shizukuPermissionListener = (requestCode, grantResult) -> {
        if (requestCode != REQ_SHIZUKU_PERMISSION) return;
        main.post(() -> {
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                log("Shizuku 授权已允许，继续准备 Shell 桥接…");
                prepareViaShizuku();
            } else {
                log("Shizuku 授权被拒绝：请在 Shizuku 应用里重新授权，或改用 Root。");
                refreshStatus();
                updateActionButtons();
            }
        });
    };
    private final Shizuku.OnBinderReceivedListener shizukuReceivedListener = () -> main.post(() -> {
        if (!busy) refreshStatus();
    });
    private final Shizuku.OnBinderDeadListener shizukuDeadListener = () -> main.post(() -> {
        if (!busy) refreshStatus();
    });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Build.VERSION.SDK_INT >= 27) {
            // 息屏/锁屏时（尤其是电脑远程控制场景）也能直接唤醒并显示本页，保证前台 ReaderMode 可用
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        }
        setContentView(R.layout.activity_main);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        loadPrefs();
        bindViews();
        initLogRetention();
        try {
            Shizuku.addRequestPermissionResultListener(shizukuPermissionListener);
            Shizuku.addBinderReceivedListenerSticky(shizukuReceivedListener);
            Shizuku.addBinderDeadListener(shizukuDeadListener);
        } catch (Throwable ignored) { }
        updateStyleChips();
        updateFitButton();
        updateActionButtons();
        refreshStatus();
        log("就绪。权限通道自动选择：Root > Shizuku（免 Root）> 直连。顺序：一键准备 → 选图/测试图 → 贴壳 → 刷写。");
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!busy) refreshStatus();
    }

    @Override
    protected void onDestroy() {
        if (session != null) session.cancel();
        try {
            Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener);
            Shizuku.removeBinderReceivedListener(shizukuReceivedListener);
            Shizuku.removeBinderDeadListener(shizukuDeadListener);
        } catch (Throwable ignored) { }
        ShizukuHelper.unbind();
        FlashSession.teardown(this);
        main.removeCallbacks(logPurgeRunnable);
        io.shutdownNow();
        super.onDestroy();
    }

    private void loadPrefs() {
        styleMode = clamp(prefs.getInt("style", ReinkRaster.MODE_TEXTURE), 0, ReinkRaster.MODES.length - 1);
        try {
            panelType = PanelType.parse(prefs.getString("panel", "A1"));
        } catch (Exception e) {
            panelType = PanelType.A1;
        }
        officialCheck = prefs.getBoolean("official", true);
        chargeSec = prefs.getInt("chargeSec", 0);
        cover = prefs.getBoolean("cover", true);
        realPreview = prefs.getBoolean("realPreview", true);
        sBright = prefs.getInt("bright", TUNE_DEFAULTS[0]);
        sContrast = prefs.getInt("contrast", TUNE_DEFAULTS[1]);
        sSat = prefs.getInt("sat", TUNE_DEFAULTS[2]);
        sSharp = prefs.getInt("sharp", TUNE_DEFAULTS[3]);
        sSmooth = prefs.getInt("smooth", TUNE_DEFAULTS[4]);
        sDither = prefs.getInt("dither", TUNE_DEFAULTS[5]);
        sClean = prefs.getInt("clean", TUNE_DEFAULTS[6]);
    }

    private ReinkRaster.Params buildParams() {
        ReinkRaster.Params p = new ReinkRaster.Params();
        p.mode = styleMode;
        p.brightness = (sBright - 30) / 30.0;
        p.contrast = (sContrast - 30) / 30.0;
        p.saturation = (sSat - 30) / 30.0;
        p.sharpen = (sSharp - 30) / 30.0;
        p.smooth = sSmooth / 30.0;
        p.dither = sDither / 100.0;
        p.clean = sClean / 100.0;
        return p;
    }

    // ─────────────────────────── 视图绑定 ───────────────────────────

    private <T extends View> T find(int id) {
        return findViewById(id);
    }

    private void bindViews() {
        statusMain = find(R.id.statusMain);
        statusSub = find(R.id.statusSub);
        btnPrepare = find(R.id.btnPrepare);
        btnSettings = find(R.id.btnSettings);
        previewImage = find(R.id.previewImage);
        previewHint = find(R.id.previewHint);
        previewInfo = find(R.id.previewInfo);
        btnPick = find(R.id.btnPick);
        btnTest = find(R.id.btnTest);
        btnCrop = find(R.id.btnCrop);
        btnRotate = find(R.id.btnRotate);
        btnFlipH = find(R.id.btnFlipH);
        btnFlipV = find(R.id.btnFlipV);
        btnTune = find(R.id.btnTune);
        btnFit = find(R.id.btnFit);
        btnBoard = find(R.id.btnBoard);
        styleChips = new Button[]{find(R.id.chipStyle0), find(R.id.chipStyle1), find(R.id.chipStyle2),
                find(R.id.chipStyle3), find(R.id.chipStyle4), find(R.id.chipStyle5), find(R.id.chipStyle6)};
        btnIdentity = find(R.id.btnIdentity);
        btnFlash = find(R.id.btnFlash);
        btnStop = find(R.id.btnStop);
        progress = find(R.id.progress);
        stageText = find(R.id.stageText);
        logScroll = find(R.id.logScroll);
        logText = find(R.id.logText);
        btnLogToggle = find(R.id.btnLogToggle);

        btnSettings.setOnClickListener(v -> showSettingsDialog());
        btnPrepare.setOnClickListener(v -> onPrepare());
        btnPick.setOnClickListener(v -> onPick());
        btnTest.setOnClickListener(v -> onTestPattern());
        btnCrop.setOnClickListener(v -> onCrop());
        btnRotate.setOnClickListener(v -> onRotate());
        btnFlipH.setOnClickListener(v -> toggleFlip(true));
        btnFlipV.setOnClickListener(v -> toggleFlip(false));
        btnTune.setOnClickListener(v -> showTuneDialog());
        btnFit.setOnClickListener(v -> toggleFit());
        btnBoard.setOnClickListener(v -> onBoard());
        btnIdentity.setOnClickListener(v -> startSession(false));
        btnFlash.setOnClickListener(v -> startSession(true));
        btnStop.setOnClickListener(v -> {
            if (session != null) {
                btnStop.setEnabled(false);
                log("已请求停止，等待当前通信结束…");
                session.cancel();
            }
        });
        btnLogToggle.setOnClickListener(v -> setLogExpanded(!logExpanded));
        for (int i = 0; i < styleChips.length; i++) {
            final int mode = i;
            styleChips[i].setOnClickListener(v -> onStyleChip(mode));
        }
        previewImage.setOnLongClickListener(v -> {
            if (prepared == null) return false;
            showOriginal = !showOriginal;
            applyPreviewImage();
            updatePreviewInfo();
            toast(showOriginal ? "显示原图（裁切后、出图前）；点一下预览恢复" : "回到四色预览");
            return true;
        });
        previewImage.setOnClickListener(v -> {
            if (showOriginal && prepared != null) {
                showOriginal = false;
                applyPreviewImage();
                updatePreviewInfo();
            }
        });
    }

    // ─────────────────────────── 设备与权限 ───────────────────────────

    private void refreshStatus() {
        final NfcAdapter adapter = NfcAdapter.getDefaultAdapter(this);
        final boolean nfcOn = adapter != null && adapter.isEnabled();
        io.execute(() -> {
            String probe = RootHelper.rootProbe();
            boolean root = probe.contains("uid=0");
            boolean secure = RootHelper.hasSecureSettings(MainActivity.this);
            String chip = ChipInfo.inspect();
            int cut = chip.indexOf('（');
            if (cut > 0) chip = chip.substring(0, cut);
            else if (chip.startsWith("未找到")) chip = "NFC 芯片未知";
            final String dev = Build.MANUFACTURER + " " + Build.MODEL + " · Android " + Build.VERSION.RELEASE + " · " + chip;
            final boolean shAlive = ShizukuHelper.isBinderAlive();
            final boolean shGranted = shAlive && ShizukuHelper.hasPermission();
            final String nfc = "NFC " + (adapter == null ? "无硬件 ✗" : (nfcOn ? "已开启 ✓" : "未开启 ✗"));
            final String sub;
            if (root) {
                sub = nfc + " · Root 已授权 ✓ · 特权 " + (secure ? "已授予 ✓" : "未授予 ✗");
            } else if (shAlive) {
                sub = nfc + " · Shizuku " + (shGranted ? "已授权 ✓" : "待授权（点「一键准备」）")
                        + (secure ? " · 特权已授予 ✓" : " · 免 Root 通道");
            } else {
                sub = nfc + " · 直连模式（无 Root / Shizuku）";
            }
            main.post(() -> {
                if (isFinishing()) return;
                statusMain.setText(dev);
                statusSub.setText(colorize(sub));
            });
        });
    }

    private CharSequence colorize(String s) {
        SpannableString sp = new SpannableString(s);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '✓') sp.setSpan(new ForegroundColorSpan(getColor(R.color.accent)), i, i + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            else if (c == '✗') sp.setSpan(new ForegroundColorSpan(getColor(R.color.danger)), i, i + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return sp;
    }

    private void onPrepare() {
        if (busy) return;
        setEnabledAlpha(btnPrepare, false);
        log("───── 一键准备：自动选择权限通道（Root / Shizuku / 直连） ─────");
        io.execute(() -> {
            // ① Root：授予特权 + HAL 兼容层 + 租约预检
            if (RootHelper.rootProbe().contains("uid=0")) {
                boolean hook = RootHelper.prepareForSession(this, msg -> main.post(() -> log(msg)));
                // 预检完立刻撤租约：避免兼容层在空闲时把普通 NFC-A 寻卡改写成 Q-Poll，影响日常刷卡/门禁。
                RootHelper.releaseLease();
                main.post(() -> {
                    log(hook ? "准备完成（Root）：HAL 兼容层已就绪；租约已释放（刷写时会自动续租，完成后自动断开）"
                            : "准备结束（Root）：兼容层未就绪（见日志）。部分 SN220 机型原生支持 Q-Poll，仍可直接试刷。");
                    if (hook) log("提示：首次注入后若寻卡仍失败，可开关一次 NFC 或重启手机再点准备。");
                    refreshStatus();
                    updateActionButtons();
                });
                return;
            }
            // ② Shizuku：未授权则申请授权（回调里继续）；已授权则连接桥接并代授 WRITE_SECURE_SETTINGS
            boolean shAlive = ShizukuHelper.isBinderAlive();
            if (shAlive && !ShizukuHelper.hasPermission()) {
                main.post(() -> {
                    log("检测到 Shizuku 正在运行：正在申请授权，请在弹出的 Shizuku 窗口点「允许」。");
                    ShizukuHelper.requestPermission(REQ_SHIZUKU_PERMISSION);
                    updateActionButtons();
                    refreshStatus();
                });
                return;
            }
            if (shAlive) {
                main.post(() -> log("检测到 Shizuku 已授权：正在连接 Shell 桥接服务…"));
                for (String line : ShizukuHelper.prepareSession(this)) main.post(() -> log(line));
                main.post(() -> {
                    log(ShizukuHelper.isBridgeAvailable()
                            ? "准备完成（Shizuku，免 Root）：可点「只读检查」或「刷写墨水屏」。"
                            : "Shizuku 通道未就绪：请确认 Shizuku 正在运行且已授权，或改用 Root。");
                    refreshStatus();
                    updateActionButtons();
                });
                return;
            }
            // ③ 直连：没有任何工具
            main.post(() -> {
                log("未检测到 Root 或 Shizuku：当前为直连模式（普通应用身份）。");
                log("· Android 15 及以下或未封禁隐藏接口的系统：可直接点「只读检查 / 刷写墨水屏」尝试。");
                log("· Android 16+（如小米 17 Pro Max / HyperOS 3）：普通应用无权发送厂商私有 NFC 指令；"
                        + "请安装 Shizuku 并用无线调试启动（免 Root、无需电脑），或授予 Root。");
                refreshStatus();
                updateActionButtons();
            });
        });
    }

    /** Shizuku 授权通过后继续准备（主线程调用 → 后台连接桥接）。 */
    private void prepareViaShizuku() {
        io.execute(() -> {
            for (String line : ShizukuHelper.prepareSession(this)) main.post(() -> log(line));
            main.post(() -> {
                log(ShizukuHelper.isBridgeAvailable()
                        ? "准备完成（Shizuku，免 Root）：可点「只读检查」或「刷写墨水屏」。"
                        : "Shizuku 通道未就绪：请确认 Shizuku 正在运行且已授权，或改用 Root。");
                refreshStatus();
                updateActionButtons();
            });
        });
    }

    // ─────────────────────────── 图片与出图 ───────────────────────────

    private void onPick() {
        if (busy) return;
        Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
        intent.setType("image/*");
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        try {
            startActivityForResult(Intent.createChooser(intent, "选择图片"), REQ_PICK);
        } catch (Throwable e) {
            log("打不开图片选择器：" + e);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_CROP) {
            CropActivity.pendingBitmap = null;
            if (resultCode == RESULT_OK && CropActivity.resultOk) {
                cropCx = CropActivity.resultCx;
                cropCy = CropActivity.resultCy;
                cropZoom = CropActivity.resultZoom;
                log(String.format(Locale.US, "构图已调整：缩放 ×%.2f，中心 (%.2f, %.2f)", cropZoom, cropCx, cropCy));
                renderNow();
            }
            return;
        }
        if (requestCode == REQ_BOARD) {
            EditorActivity.pendingBackground = null;
            if (resultCode == RESULT_OK && EditorActivity.resultOk && EditorActivity.resultBitmap != null) {
                // 画板结果已是 552×768 的成品图：直接作为新底图，清掉旋转/翻转/构图偏移（尺寸已 1:1 对应面板）
                sourceBitmap = EditorActivity.resultBitmap;
                rotation = 0;
                flipH = false;
                flipV = false;
                cover = true;
                resetCrop();
                showOriginal = false;
                updateFitButton();
                log("画板内容已合成到图片（552×768，含手绘与文案），正在重新出图…");
                renderNow();
            } else {
                log("画板：未保存，图片保持不变");
            }
            return;
        }
        if (requestCode != REQ_PICK || resultCode != RESULT_OK || data == null || data.getData() == null) return;
        final Uri uri = data.getData();
        log("正在载入图片…");
        io.execute(() -> {
            try {
                final Bitmap bmp = PanelImage.load(getContentResolver(), uri);
                main.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    sourceBitmap = bmp;
                    rotation = 0;
                    flipH = false;
                    flipV = false;
                    showOriginal = false;
                    resetCrop();
                    log("图片已载入（" + bmp.getWidth() + "×" + bmp.getHeight() + "），正在出图…（可点「构图」拖动/缩放）");
                    renderNow();
                });
            } catch (Throwable e) {
                main.post(() -> log("载入图片失败：" + e.getMessage()));
            }
        });
    }

    private void onTestPattern() {
        if (busy) return;
        sourceBitmap = buildTestPattern();
        rotation = 0;
        flipH = false;
        flipV = false;
        showOriginal = false;
        resetCrop();
        log("已载入内置测试图（顶=上 / 底=下，含黑/白/黄/红四色块），用于确认方向、颜色与屏型");
        renderNow();
    }

    private void onRotate() {
        if (busy || requireSource()) return;
        rotation = (rotation + 90) % 360;
        resetCrop();
        log("旋转 → " + rotation + "°（再点继续转）");
        renderNow();
    }

    private void toggleFlip(boolean horizontal) {
        if (busy || requireSource()) return;
        if (horizontal) flipH = !flipH;
        else flipV = !flipV;
        resetCrop();
        log(horizontal ? ("水平翻转：" + (flipH ? "开" : "关")) : ("垂直翻转：" + (flipV ? "开" : "关")));
        renderNow();
    }

    private void toggleFit() {
        if (busy || requireSource()) return;
        cover = !cover;
        prefs.edit().putBoolean("cover", cover).apply();
        resetCrop();
        updateFitButton();
        log(cover ? "画幅：铺满裁切（可点「构图」拖动/缩放）" : "画幅：完整显示（留白，不裁切）");
        renderNow();
    }

    private void updateFitButton() {
        btnFit.setText(cover ? "画幅：铺满裁切" : "画幅：完整显示（留白）");
    }

    private void onCrop() {
        if (busy || requireSource()) return;
        if (!cover) {
            toast("先用「画幅」切到铺满裁切，再调整构图");
            return;
        }
        CropActivity.pendingBitmap = PanelImage.transform(sourceBitmap, rotation, flipH, flipV);
        CropActivity.pendingCx = (float) cropCx;
        CropActivity.pendingCy = (float) cropCy;
        CropActivity.pendingZoom = (float) cropZoom;
        try {
            startActivityForResult(new Intent(this, CropActivity.class), REQ_CROP);
        } catch (Throwable e) {
            log("打不开构图页：" + e);
        }
    }

    /** 进入画板/加字页：把当前取景结果（旋转翻转 + 构图裁切后、出图前）作为背景，552×768。 */
    private void onBoard() {
        if (busy || requireSource()) return;
        final Bitmap src = sourceBitmap;
        final int rot = rotation;
        final boolean fh = flipH, fv = flipV;
        final boolean cov = cover;
        final double cx = cropCx, cy = cropCy, zm = cropZoom;
        io.execute(() -> {
            try {
                Bitmap working = PanelImage.transform(src, rot, fh, fv);
                int[] pixels = PanelImage.fittedPixels(working, cov, cx, cy, zm);
                final Bitmap bg = Bitmap.createBitmap(pixels, PanelProtocol.WIDTH, PanelProtocol.HEIGHT, Bitmap.Config.ARGB_8888);
                main.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    EditorActivity.pendingBackground = bg;
                    EditorActivity.resultBitmap = null;
                    EditorActivity.resultOk = false;
                    try {
                        startActivityForResult(new Intent(this, EditorActivity.class), REQ_BOARD);
                    } catch (Throwable e) {
                        log("打不开画板页：" + e);
                    }
                });
            } catch (Throwable e) {
                main.post(() -> log("准备画板背景失败：" + e));
            }
        });
    }

    private boolean requireSource() {
        if (sourceBitmap == null) {
            toast("请先选择图片或载入测试图");
            return true;
        }
        return false;
    }

    private void resetCrop() {
        cropCx = 0.5;
        cropCy = 0.5;
        cropZoom = 1.0;
    }

    private void onStyleChip(int mode) {
        if (busy || styleMode == mode) return;
        styleMode = mode;
        prefs.edit().putInt("style", mode).apply();
        updateStyleChips();
        log("画质风格：" + ReinkRaster.MODES[mode] + " — " + ReinkRaster.HINTS[mode]);
        if (mode == ReinkRaster.MODE_CARD) {
            log("色彩参数（四粒子：白/黑/红/黄，格式：颜色名 RGB 粒子配比 抖动策略）");
            for (String line : ReinkRaster.colorSpecHighlights()) log("  " + line);
            log("  其余命名色见 README「色卡参数」；蓝/青/绿不生成粒子，自动映射为中性灰或卡其。");
        }
        if (sourceBitmap != null) renderNow();
    }

    private void updateStyleChips() {
        for (int i = 0; i < styleChips.length; i++) styleChips[i].setSelected(i == styleMode);
    }

    /** 后台线程出图；代数号丢弃过期结果，避免快速切换风格/拖滑块时旧图覆盖新图。 */
    private void renderNow() {
        final Bitmap src = sourceBitmap;
        if (src == null) return;
        final int gen = ++renderGeneration;
        final int rot = rotation;
        final boolean fh = flipH, fv = flipV;
        final boolean cov = cover;
        final double cx = cropCx, cy = cropCy, zm = cropZoom;
        final PanelType type = panelType;
        final ReinkRaster.Params params = buildParams();
        previewInfo.setText("正在出图…");
        io.execute(() -> {
            try {
                Bitmap working = PanelImage.transform(src, rot, fh, fv);
                int[] pixels = PanelImage.fittedPixels(working, cov, cx, cy, zm);
                final PanelImage.Prepared result = PanelImage.prepare(pixels, type.name(), params);
                final Bitmap original = Bitmap.createBitmap(pixels, PanelProtocol.WIDTH, PanelProtocol.HEIGHT, Bitmap.Config.ARGB_8888);
                main.post(() -> {
                    if (gen != renderGeneration || isFinishing()) return;
                    prepared = result;
                    origPreview = original;
                    previewHint.setVisibility(View.GONE);
                    applyPreviewImage();
                    updatePreviewInfo();
                    if (tuneDialog != null && tuneDialog.isShowing() && tunePreview != null) {
                        tunePreview.setImageBitmap(previewBitmap(result));
                        tuneInfo.setText(result.settings + extraTuneSummary());
                    }
                    updateActionButtons();
                });
            } catch (Throwable e) {
                main.post(() -> {
                    if (gen != renderGeneration) return;
                    previewInfo.setText("出图失败");
                    log("出图失败：" + e);
                });
            }
        });
    }

    private Bitmap previewBitmap(PanelImage.Prepared p) {
        return realPreview && p.physical != null ? p.physical : p.preview;
    }

    private void applyPreviewImage() {
        if (prepared == null) return;
        previewImage.setImageBitmap(showOriginal && origPreview != null ? origPreview : previewBitmap(prepared));
    }

    private void updatePreviewInfo() {
        if (prepared == null) return;
        String suffix;
        if (showOriginal) suffix = " · 当前显示原图（点一下恢复）";
        else if (!buildParams().isNeutral()) suffix = " · 已微调 · 长按看原图";
        else suffix = " · 长按预览看原图";
        String modeTag = showOriginal ? "" : (realPreview ? " · 实物模拟预览" : " · 理想四色预览");
        previewInfo.setText(prepared.settings + " · " + prepared.packed.length + " 字节" + modeTag + suffix);
    }

    /** 内置 552×768 测试图：确认方向（上/下）、颜色（黑/白/黄/红）和屏型（A1/A0/A0X）。 */
    private Bitmap buildTestPattern() {
        final int w = PanelProtocol.WIDTH, h = PanelProtocol.HEIGHT;
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setTextAlign(Paint.Align.CENTER);
        c.drawColor(Color.WHITE);
        p.setColor(0xFFF5CD00);
        c.drawRect(0, 0, w, 90, p);
        p.setColor(Color.BLACK);
        p.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        p.setTextSize(44);
        c.drawText("TOP · 上", w / 2f, 62, p);
        p.setColor(0xFFC80000);
        c.drawRect(0, 688, w, h, p);
        p.setColor(Color.WHITE);
        c.drawText("BOTTOM · 下", w / 2f, 742, p);
        p.setColor(Color.BLACK);
        c.drawRect(0, 90, 36, 688, p);
        p.setColor(0xFFF5CD00);
        c.drawRect(w - 36, 90, w, 688, p);
        p.setColor(Color.BLACK);
        p.setTextSize(200);
        c.drawText("墨", w / 2f, 372, p);
        p.setTextSize(34);
        p.setColor(0xFFC80000);
        c.drawText("nova 15 · 552×768", w / 2f, 432, p);
        p.setColor(Color.BLACK);
        p.setTextSize(26);
        c.drawText("字反了→旋转或换行序；左右半屏对调→A0X", w / 2f, 486, p);
        final int[] colors = {Color.BLACK, Color.WHITE, 0xFFF5CD00, 0xFFC80000};
        final String[] names = {"黑", "白", "黄", "红"};
        final int bw = 92, gap = 22, total = 4 * bw + 3 * gap, x0 = (w - total) / 2, y0 = 520, bh = 88;
        p.setTextSize(30);
        for (int i = 0; i < 4; i++) {
            int left = x0 + i * (bw + gap);
            p.setStyle(Paint.Style.FILL);
            p.setColor(colors[i]);
            c.drawRect(left, y0, left + bw, y0 + bh, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(3);
            p.setColor(i == 1 ? Color.BLACK : 0xFF999999);
            c.drawRect(left, y0, left + bw, y0 + bh, p);
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.BLACK);
            c.drawText(names[i], left + bw / 2f, y0 + bh + 36, p);
        }
        return bmp;
    }

    // ─────────────────────────── 设置对话框 ───────────────────────────

    private void showSettingsDialog() {
        if (busy) {
            toast("刷写中，结束再改设置");
            return;
        }
        if (settingsDialog != null && settingsDialog.isShowing()) return;
        final Dialog d = new Dialog(this);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        d.setContentView(R.layout.dialog_settings);
        setPanelChips = new Button[]{d.findViewById(R.id.setA1), d.findViewById(R.id.setA0), d.findViewById(R.id.setA0X)};
        setModeChips = new Button[]{d.findViewById(R.id.setOfficial), d.findViewById(R.id.setQuick)};
        setChargeChips = new Button[]{d.findViewById(R.id.setCharge0), d.findViewById(R.id.setCharge5), d.findViewById(R.id.setCharge10), d.findViewById(R.id.setCharge20)};
        setRealChips = new Button[]{d.findViewById(R.id.setReal0), d.findViewById(R.id.setReal1)};
        setPanelChips[0].setOnClickListener(v -> onPanelChip(d, PanelType.A1));
        setPanelChips[1].setOnClickListener(v -> onPanelChip(d, PanelType.A0));
        setPanelChips[2].setOnClickListener(v -> onPanelChip(d, PanelType.A0X));
        setModeChips[0].setOnClickListener(v -> onModeChip(d, true));
        setModeChips[1].setOnClickListener(v -> onModeChip(d, false));
        for (int i = 0; i < CHARGE_OPTIONS.length; i++) {
            final int sec = CHARGE_OPTIONS[i];
            setChargeChips[i].setOnClickListener(v -> onChargeChip(d, sec));
        }
        final Button darkChip = d.findViewById(R.id.setDarkMode);
        darkChip.setSelected(true);
        darkChip.setOnClickListener(v -> {
            darkChip.setSelected(true);
            boolean night = (getResources().getConfiguration().uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                    == android.content.res.Configuration.UI_MODE_NIGHT_YES;
            toast("深色模式：跟随系统（当前系统为" + (night ? "深色" : "浅色") + "，切换系统主题后自动生效）");
        });
        setRealChips[0].setOnClickListener(v -> onRealChip(d, true));
        setRealChips[1].setOnClickListener(v -> onRealChip(d, false));
        d.findViewById(R.id.btnSetDone).setOnClickListener(v -> d.dismiss());
        d.setOnDismissListener(di -> {
            settingsDialog = null;
            setPanelChips = null;
            setModeChips = null;
            setChargeChips = null;
            setRealChips = null;
        });
        styleDialogWindow(d);
        refreshSettingsDialog(d);
        settingsDialog = d;
        d.show();
    }

    private void styleDialogWindow(Dialog d) {
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(0));
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    private void refreshSettingsDialog(Dialog d) {
        if (setPanelChips == null) return;
        setPanelChips[0].setSelected(panelType == PanelType.A1);
        setPanelChips[1].setSelected(panelType == PanelType.A0);
        setPanelChips[2].setSelected(panelType == PanelType.A0X);
        setModeChips[0].setSelected(officialCheck);
        setModeChips[1].setSelected(!officialCheck);
        for (int i = 0; i < CHARGE_OPTIONS.length; i++) setChargeChips[i].setSelected(chargeSec == CHARGE_OPTIONS[i]);
        setRealChips[0].setSelected(realPreview);
        setRealChips[1].setSelected(!realPreview);
        TextView hint = d.findViewById(R.id.setPanelHint);
        hint.setText(panelHintText());
    }

    private String panelHintText() {
        switch (panelType) {
            case A0:
                return "当前 A0（奇偶行交错）。只有刷出「隔列错乱 / 半边倒序」才需要它；正常画面请用 A1。";
            case A0X:
                return "当前 A0X（A0 且左右半屏互换）。只有画面左右两半对调时才用它；正常画面请用 A1。";
            case A1:
            default:
                return "当前 A1（直排，nova 15 Pro/Ultra 原配）。D1 读不出实物行序，刷出错位/镜像再换 A0 或 A0X。";
        }
    }

    private void onPanelChip(Dialog d, PanelType type) {
        if (panelType == type) return;
        panelType = type;
        prefs.edit().putString("panel", type.name()).apply();
        refreshSettingsDialog(d);
        log("屏幕行序 → " + type + (type == PanelType.A1 ? "（nova 15 原配直排）" : "（错位/镜像才需要）") + "；按新行序重新出图");
        if (sourceBitmap != null) renderNow();
    }

    private void onModeChip(Dialog d, boolean official) {
        if (officialCheck == official) return;
        officialCheck = official;
        prefs.edit().putBoolean("official", official).apply();
        refreshSettingsDialog(d);
        log(official ? "D4 模式：官方查电 0x00（屏刷完才回 9000，推荐）"
                : "D4 模式：快速返回 0x80（收到即回，之后静默供能 20 秒；官方查电报 68CA 时可试）");
    }

    /** 切换预览模式：只改预览观感，发送给屏幕的打包数据不变。 */
    private void onRealChip(Dialog d, boolean real) {
        if (realPreview == real) return;
        realPreview = real;
        prefs.edit().putBoolean("realPreview", real).apply();
        refreshSettingsDialog(d);
        applyPreviewImage();
        updatePreviewInfo();
        log(real ? "预览模式：实物模拟（按实拍标定的粒子观感色 + 光学混合，接近真机打印效果）"
                : "预览模式：理想四色（逐像素粒子原色，较鲜艳；发送数据不变）");
    }

    private void onChargeChip(Dialog d, int sec) {
        if (chargeSec == sec) return;
        chargeSec = sec;
        prefs.edit().putInt("chargeSec", sec).apply();
        refreshSettingsDialog(d);
        log("发送前充能：" + sec + " 秒" + (sec == 0 ? "（默认）" : "（连接后先保持贴合充能再读屏传图）"));
    }

    // ─────────────────────────── 画质微调对话框 ───────────────────────────

    private void showTuneDialog() {
        if (busy) {
            toast("刷写中，结束再调画质");
            return;
        }
        if (tuneDialog != null && tuneDialog.isShowing()) return;
        if (sourceBitmap == null) {
            toast("请先选择图片或测试图，再微调画质");
            return;
        }
        final Dialog d = new Dialog(this);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        d.setContentView(R.layout.dialog_tune);
        tunePreview = d.findViewById(R.id.tunePreview);
        tuneInfo = d.findViewById(R.id.tuneInfo);
        tuneBars = new SeekBar[]{d.findViewById(R.id.seekBright), d.findViewById(R.id.seekContrast), d.findViewById(R.id.seekSat),
                d.findViewById(R.id.seekSharp), d.findViewById(R.id.seekSmooth), d.findViewById(R.id.seekDither), d.findViewById(R.id.seekClean)};
        tuneValues = new TextView[]{d.findViewById(R.id.valBright), d.findViewById(R.id.valContrast), d.findViewById(R.id.valSat),
                d.findViewById(R.id.valSharp), d.findViewById(R.id.valSmooth), d.findViewById(R.id.valDither), d.findViewById(R.id.valClean)};
        int[] values = {sBright, sContrast, sSat, sSharp, sSmooth, sDither, sClean};
        bindingTune = true;
        for (int i = 0; i < tuneBars.length; i++) tuneBars[i].setProgress(values[i]);
        bindingTune = false;
        refreshTuneLabels();
        for (int i = 0; i < tuneBars.length; i++) {
            final int idx = i;
            tuneBars[i].setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                    if (bindingTune || !fromUser) return;
                    onTuneValueChanged(idx, value);
                }
                @Override public void onStartTrackingTouch(SeekBar bar) { }
                @Override public void onStopTrackingTouch(SeekBar bar) { scheduleRender(); }
            });
        }
        d.findViewById(R.id.btnPreset0).setOnClickListener(v -> applyTunePreset(0));
        d.findViewById(R.id.btnPreset1).setOnClickListener(v -> applyTunePreset(1));
        d.findViewById(R.id.btnPreset2).setOnClickListener(v -> applyTunePreset(2));
        d.findViewById(R.id.btnPreset3).setOnClickListener(v -> applyTunePreset(3));
        d.findViewById(R.id.btnTuneReset).setOnClickListener(v -> applyTunePreset(0));
        d.findViewById(R.id.btnTuneDone).setOnClickListener(v -> d.dismiss());
        d.setOnDismissListener(di -> {
            main.removeCallbacks(pendingRender);
            if (sourceBitmap != null) renderNow();
            tuneDialog = null;
            tuneBars = null;
            tuneValues = null;
            tunePreview = null;
            tuneInfo = null;
        });
        styleDialogWindow(d);
        tuneDialog = d;
        if (prepared != null) {
            tunePreview.setImageBitmap(previewBitmap(prepared));
            tuneInfo.setText(prepared.settings + extraTuneSummary());
        }
        d.show();
    }

    private void onTuneValueChanged(int idx, int value) {
        switch (idx) {
            case 0: sBright = value; break;
            case 1: sContrast = value; break;
            case 2: sSat = value; break;
            case 3: sSharp = value; break;
            case 4: sSmooth = value; break;
            case 5: sDither = value; break;
            case 6: sClean = value; break;
            default: break;
        }
        prefs.edit().putInt(TUNE_KEYS[idx], value).apply();
        if (tuneValues != null && idx < tuneValues.length) tuneValues[idx].setText(formatTuneValue(idx, value));
        scheduleRender();
    }

    private void scheduleRender() {
        main.removeCallbacks(pendingRender);
        main.postDelayed(pendingRender, 140);
    }

    /** 应用一个画质预设：同步字段、偏好、滑块与数值标签，并重出预览。 */
    private void applyTunePreset(int idx) {
        int[] v = PRESETS[idx];
        sBright = v[0];
        sContrast = v[1];
        sSat = v[2];
        sSharp = v[3];
        sSmooth = v[4];
        sDither = v[5];
        sClean = v[6];
        persistTune();
        if (tuneBars != null) {
            bindingTune = true;
            for (int i = 0; i < tuneBars.length; i++) tuneBars[i].setProgress(v[i]);
            bindingTune = false;
        }
        refreshTuneLabels();
        log("画质预设 → " + PRESET_NAMES[idx] + "：" + PRESET_DESC[idx]);
        scheduleRender();
    }

    private void persistTune() {
        SharedPreferences.Editor ed = prefs.edit();
        int[] values = {sBright, sContrast, sSat, sSharp, sSmooth, sDither, sClean};
        for (int i = 0; i < TUNE_KEYS.length; i++) ed.putInt(TUNE_KEYS[i], values[i]);
        ed.apply();
    }

    private void refreshTuneLabels() {
        if (tuneValues == null) return;
        int[] values = {sBright, sContrast, sSat, sSharp, sSmooth, sDither, sClean};
        for (int i = 0; i < tuneValues.length; i++) tuneValues[i].setText(formatTuneValue(i, values[i]));
    }

    private static String formatTuneValue(int idx, int value) {
        if (idx <= 3) {
            int delta = value - 30;
            return delta > 0 ? "+" + delta : String.valueOf(delta);
        }
        if (idx == 4) return String.valueOf(value);
        return value + "%";
    }

    /** 非默认参数摘要，显示在微调对话框标题下方。 */
    private String extraTuneSummary() {
        StringBuilder sb = new StringBuilder();
        if (sBright != 30) sb.append(" 亮度").append(sBright - 30 > 0 ? "+" : "").append(sBright - 30);
        if (sContrast != 30) sb.append(" 对比").append(sContrast - 30 > 0 ? "+" : "").append(sContrast - 30);
        if (sSat != 30) sb.append(" 饱和").append(sSat - 30 > 0 ? "+" : "").append(sSat - 30);
        if (sSharp != 30) sb.append(" 锐化").append(sSharp - 30 > 0 ? "+" : "").append(sSharp - 30);
        if (sSmooth != 0) sb.append(" 降噪").append(sSmooth);
        if (sDither != 100) sb.append(" 抖动").append(sDither).append("%");
        if (sClean != 100) sb.append(" 抑制").append(sClean).append("%");
        return sb.length() == 0 ? " · 默认参数" : " ·" + sb;
    }

    // ─────────────────────────── 刷写会话 ───────────────────────────

    private void startSession(boolean refresh) {
        if (busy) return;
        if (refresh) {
            final PanelImage.Prepared snapshot = prepared;
            if (snapshot == null) {
                toast("请先选择图片或载入测试图");
                return;
            }
            if (!snapshot.panelType.equals(panelType.name())) {
                renderNow();
                toast("正在按新行序重新出图，稍候再点");
                return;
            }
            setBusy(true);
            progress.setIndeterminate(false);
            progress.setMax(100);
            progress.setProgress(0);
            stageText.setText("准备中…");
            log("===== 开始刷写：" + snapshot.settings + " · " + ReinkRaster.MODES[styleMode]
                    + (chargeSec > 0 ? " · 充能 " + chargeSec + " 秒" : "")
                    + " · " + (officialCheck ? "官方查电 0x00" : "快速返回 0x80 + 供能 20 秒") + " =====");
            log("建议：摘掉手机壳（含磁吸环/卡包），把墨水屏壳紧贴手机背面 NFC 区域并全程压稳。");
            session = FlashSession.start(this, true, snapshot.packed.clone(), officialCheck, chargeSec * 1000,
                    PanelProtocol.DEFAULT_HOLD_SECONDS, this::onSessionEvent, () -> {
                        session = null;
                        setBusy(false);
                    });
        } else {
            setBusy(true);
            progress.setIndeterminate(true);
            progress.setMax(100);
            stageText.setText("准备中…");
            log("===== 只读检查屏幕（D1，不写任何图像） =====");
            session = FlashSession.start(this, false, null, officialCheck, 0, 0,
                    this::onSessionEvent, () -> {
                        session = null;
                        setBusy(false);
                    });
        }
    }

    /** FlashSession 的所有事件都在主线程回调。 */
    private void onSessionEvent(String kind, String message) {
        switch (kind) {
            case "PROGRESS": {
                String[] parts = message.split("\\|");
                if (parts.length >= 2) {
                    try {
                        int done = Integer.parseInt(parts[0].trim());
                        int total = Integer.parseInt(parts[1].trim());
                        progress.setIndeterminate(false);
                        progress.setMax(total);
                        progress.setProgress(done);
                        stageText.setText("正在传输图片 " + done + " / " + total + " · 保持贴合别动");
                    } catch (NumberFormatException ignored) { }
                }
                return; // D3 进度不逐条写日志，避免刷屏
            }
            case "HOLD":
                stageText.setText(message);
                return;
            default:
                break;
        }
        log(kind + " · " + message);
        switch (kind) {
            case "STAGE": {
                String[] parts = message.split("\\|", 2);
                String phase = parts[0];
                String title = parts.length > 1 ? parts[1] : message;
                if ("refreshing".equals(phase)) {
                    progress.setIndeterminate(false);
                    progress.setProgress(progress.getMax());
                } else if ("uploading".equals(phase) || "charging".equals(phase)) {
                    progress.setIndeterminate(false);
                    progress.setProgress(0);
                }
                stageText.setText(title);
                break;
            }
            case "PREPARE":
            case "QTAG_ON":
            case "QTAG_INFO":
            case "DISCOVERY":
            case "DISCOVERY_SKIP":
            case "APDU":
            case "TIMING":
            case "SCAN":
            case "IDENTITY":
            case "BUSY":
            case "WAIT":
            case "WAIT_DONE":
            case "POLLING_RESUME":
            case "REARM":
            case "CONNECT_FAILED":
            case "RECONNECT":
            case "APDU_FAILED":
            case "HOLD_DONE":
            case "REFRESH_UNCONFIRMED":
            case "READER_OFF":
            case "END":
                break;
            case "TAG":
                stageText.setText("已感应到墨水屏，正在建立 ISO-DEP 连接…");
                break;
            case "CONNECTED":
                stageText.setText("NFC 已连接，开始通信…");
                break;
            case "READER_ON":
                stageText.setText("请把墨水屏壳紧贴手机背面 NFC 区域并压稳（正在等待感应）");
                break;
            case "REFRESH_DONE":
                progress.setIndeterminate(false);
                progress.setMax(100);
                progress.setProgress(100);
                stageText.setText("刷新完成 ✓ 请目视确认屏幕画面");
                toast("刷新完成，请看屏幕");
                break;
            case "RESULT":
                progress.setIndeterminate(false);
                progress.setProgress(100);
                stageText.setText(message);
                toast("检查通过：屏幕通信正常");
                break;
            case "ERROR":
                progress.setIndeterminate(false);
                stageText.setText("失败：" + message);
                setLogExpanded(true);
                toast("未完成，日志已展开");
                break;
            case "CANCELLED":
                progress.setIndeterminate(false);
                stageText.setText("已停止：" + message);
                setLogExpanded(true);
                break;
            default:
                break;
        }
    }

    private void setBusy(boolean value) {
        busy = value;
        btnStop.setVisibility(value ? View.VISIBLE : View.GONE);
        btnStop.setEnabled(true);
        btnStop.setAlpha(1f);
        if (settingsDialog != null && settingsDialog.isShowing()) settingsDialog.dismiss();
        if (tuneDialog != null && tuneDialog.isShowing()) tuneDialog.dismiss();
        Window window = getWindow();
        if (value) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        updateActionButtons();
    }

    private void updateActionButtons() {
        boolean hasSource = sourceBitmap != null;
        boolean hasFreshImage = prepared != null && prepared.panelType.equals(panelType.name());
        setEnabledAlpha(btnPrepare, !busy);
        setEnabledAlpha(btnSettings, !busy);
        setEnabledAlpha(btnPick, !busy);
        setEnabledAlpha(btnTest, !busy);
        setEnabledAlpha(btnCrop, !busy && hasSource && cover);
        setEnabledAlpha(btnRotate, !busy && hasSource);
        setEnabledAlpha(btnFlipH, !busy && hasSource);
        setEnabledAlpha(btnFlipV, !busy && hasSource);
        setEnabledAlpha(btnTune, !busy && hasSource);
        setEnabledAlpha(btnFit, !busy && hasSource);
        setEnabledAlpha(btnBoard, !busy && hasSource);
        setEnabledAlpha(btnIdentity, !busy);
        setEnabledAlpha(btnFlash, !busy && hasFreshImage);
        for (Button chip : styleChips) chip.setEnabled(!busy);
    }

    private static void setEnabledAlpha(Button button, boolean enabled) {
        button.setEnabled(enabled);
        button.setAlpha(enabled ? 1f : 0.45f);
    }

    // ─────────────────────────── 日志与小工具 ───────────────────────────

    private void setLogExpanded(boolean expand) {
        logExpanded = expand;
        logScroll.setVisibility(expand ? View.VISIBLE : View.GONE);
        btnLogToggle.setText(expand ? "收起" : "展开");
        if (expand) logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
    }

    /** 启动时对齐 12 小时清理周期：距上次清理已满 12 小时则清空，并安排下一次定时清理。 */
    private void initLogRetention() {
        long now = System.currentTimeMillis();
        long last = prefs.getLong(KEY_LOG_PURGED, 0L);
        if (last <= 0L || now - last >= LOG_TTL_MS) {
            logLines.clear();
            prefs.edit().putLong(KEY_LOG_PURGED, now).apply();
            last = now;
        }
        main.removeCallbacks(logPurgeRunnable);
        main.postDelayed(logPurgeRunnable, Math.max(1000L, last + LOG_TTL_MS - now));
    }

    /**
     * 日志清理：① 距上次清理满 12 小时 → 整表清空并重置计时（appendNotice 时留一行说明）；
     * ② 平时淘汰超过 12 小时的旧条目。由 log()/定时任务/启动时调用。
     */
    private void expireLogs(long now, boolean appendNotice) {
        long last = prefs.getLong(KEY_LOG_PURGED, 0L);
        boolean changed = false;
        if (last <= 0L || now - last >= LOG_TTL_MS) {
            if (!logLines.isEmpty()) changed = true;
            logLines.clear();
            prefs.edit().putLong(KEY_LOG_PURGED, now).apply();
            if (appendNotice && changed) {
                logLines.addLast(new LogItem(now, stamp(now) + "  （日志已按 12 小时周期自动清空）"));
                changed = true;
            }
        }
        while (!logLines.isEmpty() && now - logLines.peekFirst().at >= LOG_TTL_MS) {
            logLines.removeFirst();
            changed = true;
        }
        if (changed) refreshLogText();
    }

    private static String stamp(long time) {
        return new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date(time));
    }

    private void refreshLogText() {
        if (logText == null) return;
        StringBuilder sb = new StringBuilder();
        for (LogItem item : logLines) sb.append(item.text).append('\n');
        logText.setText(sb);
        if (logExpanded) logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
    }

    private void log(String line) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post(() -> log(line));
            return;
        }
        long now = System.currentTimeMillis();
        expireLogs(now, false);
        logLines.addLast(new LogItem(now, stamp(now) + "  " + line));
        while (logLines.size() > 300) logLines.removeFirst();
        refreshLogText();
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
