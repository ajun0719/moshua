package com.ajun.einkflash;

import java.util.Locale;

/**
 * 四色出图（黑/白/黄/红）v3.2。
 *
 * <p><b>默认仍是 v1 经典配方（v2.1 起保持不变），新能力全部是「新增风格 / 可选参数」：</b>
 * <ul>
 *   <li>鎏金：原图 + 蛇形 Atkinson（细节最全）</li>
 *   <li>质感：LOMO 推白矩阵 + 蛇形 Atkinson（默认）</li>
 *   <li>色阶：纯量化不抖动</li>
 *   <li>水墨：BT.601 灰阶 + 蛇形 Atkinson</li>
 *   <li>网点：Bayer 8×8 有序抖动</li>
 *   <li><b>原彩（v3.0 新增）</b>：原图色相/明暗 + 蛇形 Floyd–Steinberg 满额误差扩散（7/16·3/16·5/16·1/16），
 *       叠加 0.35 的软色度惩罚（低饱和灰与冷蓝上的黄红点略微收敛，但不做黑白硬门控）。
 *       离线对照（5 张真实照片）：8×8 块均 RGB 误差约 3.5，而鎏金 13–16、质感 27–39——色彩与明暗最接近原图；
 *       代价是扩散点更细密（印刷网点感），因此只作为可选风格，不替换默认。</li>
 *   <li><b>校色（v3.1 新增，v3.2 调整）</b>：四粒子（白/黑/红/黄）照色卡配比混色——配比投影（MixSolver）+ 可达域预映射
 *       （蓝绿→中性灰/卡其）+ 配比约束的蛇形误差扩散（清晰度与鎏金同管线：不改原图明暗、不推白）。</li>
 *   <li><b>校色（v3.1 新增，v3.2 调整）</b>：四粒子（白/黑/红/黄）照色卡配比混色——配比投影（MixSolver）+ 可达域预映射
 *       （蓝绿→中性灰/卡其）+ 配比约束的蛇形误差扩散（清晰度与鎏金同管线：不改原图明暗、不推白）。</li>
 * </ul>
 *
 * <p>可选参数（默认全部不生效）：亮度、对比度、饱和度、锐化、平滑降噪、抖动强度、杂色抑制。
 * 锐化为「两级」：3×3 细锐化 + 半径约 5px 的局部对比（大核反锐化），在不太放大噪点的前提下提升清晰感。
 * 杂色抑制 &gt; 0 时才启用冷灰/冷蓝门控（InkPaper v2 的 suppressCoolChroma + 色度惩罚）。
 *
 * <p>Required Notice: Copyright (c) 2026 kur0neko（协议上游）；v1 配方来自 qpoll-lite（墨小佳风格移植），
 * 可选门控/网点与 FS 思路参考 InkPaper v2.0.0，见 THIRD_PARTY_NOTICES。
 */
public final class ReinkRaster {
    public static final String[] MODES = {"鎏金", "质感", "色阶", "水墨", "网点", "原彩", "校色"};
    public static final String[] HINTS = {
            "原图 + 蛇形 Atkinson · 细节最全、渐变自然",
            "LOMO 推白 + 蛇形 Atkinson · 大片留白、只留深部（推荐，经典配方）",
            "纯量化不抖动 · 色块最大，最省电也最糊",
            "灰阶 + 蛇形 Atkinson · 素描感，人脸最柔和",
            "Bayer 8×8 有序网点 · 漫画、印刷质感",
            "原图明暗 + 四粒子混色投影 + 簇状误差扩散 · 实物打印更实（绿→卡其、蓝→暖灰；v3.3 起不再用细密 FS）",
            "鎏金同款蛇形 Atkinson + 四色粒子照色卡配色 · 色彩更准、清晰度与鎏金一致（蓝绿自动转灰/卡其）"
    };
    public static final int MODE_GOLD = 0;
    public static final int MODE_TEXTURE = 1;
    public static final int MODE_LEVEL = 2;
    public static final int MODE_INK = 3;
    public static final int MODE_HALFTONE = 4;
    public static final int MODE_TRUE = 5;
    public static final int MODE_CARD = 6;

    /** 画质参数；默认值全部「无附加效果」，出图结果 = v1 经典配方（仅抖动扫描改为蛇形）。 */
    public static final class Params {
        public int mode = MODE_TEXTURE;
        /** 亮度 [-1,1] → 偏移 ±56 */
        public double brightness = 0;
        /** 对比度 [-1,1] → 系数 0.4–1.6 */
        public double contrast = 0;
        /** 饱和度 [-1,1] → 系数 0–2（-1 即纯灰阶） */
        public double saturation = 0;
        /** 锐化 [-1,1] → 细锐化增量 ±0.35，并按 0.45 倍联动大核局部对比 */
        public double sharpen = 0;
        /** 平滑降噪 [0,1]：与 3×3 高斯模糊结果混合的比例 */
        public double smooth = 0;
        /** 抖动强度 [0,1]：0 = 不抖动（纯量化） */
        public double dither = 1;
        /** 杂色抑制 [0,1]：0 = 关闭（v1 观感）；>0 时逐步启用冷灰/冷蓝门控 + 黄红色度惩罚 */
        public double clean = 0;

        public Params copy() {
            Params p = new Params();
            p.mode = mode; p.brightness = brightness; p.contrast = contrast; p.saturation = saturation;
            p.sharpen = sharpen; p.smooth = smooth; p.dither = dither; p.clean = clean;
            return p;
        }

        public boolean isNeutral() {
            return Math.abs(brightness) < 1e-6 && Math.abs(contrast) < 1e-6 && Math.abs(saturation) < 1e-6
                    && Math.abs(sharpen) < 1e-6 && smooth < 1e-6 && dither > 0.999 && clean < 1e-6;
        }
    }

    private static final int[] PALETTE = {0xff000000, 0xffffffff, 0xfff5cd00, 0xffc80000};
    /** Atkinson：右 1 / 右 2 / 左下 / 下 / 右下 / 下 2，每个 1/8，合计只传 6/8（故意丢 2/8，网点稀疏不粘连）。 */
    private static final int[][] ATKINSON = {{1, 0}, {2, 0}, {-1, 1}, {0, 1}, {1, 1}, {0, 2}};
    /** Floyd–Steinberg（蛇形方向由行号翻转）：右 7/16、左下 3/16、下 5/16、右下 1/16，合计 16/16（色彩最还原）。 */
    private static final double[][] FLOYD_STEINBERG = {{1, 0, 7.0 / 16}, {-1, 1, 3.0 / 16}, {0, 1, 5.0 / 16}, {1, 1, 1.0 / 16}};
    private static final int[][] BAYER_8X8 = {
            {0, 48, 12, 60, 3, 51, 15, 63},
            {32, 16, 44, 28, 35, 19, 47, 31},
            {8, 56, 4, 52, 11, 59, 7, 55},
            {40, 24, 36, 20, 43, 27, 39, 23},
            {2, 50, 14, 62, 1, 49, 13, 61},
            {34, 18, 46, 30, 33, 17, 45, 29},
            {10, 58, 6, 54, 9, 57, 5, 53},
            {42, 26, 38, 22, 41, 25, 37, 21},
    };
    /** 质感档 LOMO 矩阵（4×5，0–255 sRGB）：1.7×通道 − 73.1，中间调整体推向高光端（v1 经典）。 */
    static final double[] LOMO = {
            1.7, 0.1, 0.1, 0, -73.1,
            0.0, 1.7, 0.1, 0, -73.1,
            0.0, 0.1, 1.6, 0, -73.1,
            0.0, 0.0, 0.0, 1, 0.0
    };
    /** 原彩风格自带的基础锐化与最低软色度惩罚。 */
    private static final double TRUE_BASE_SHARPEN = 0.10;
    private static final double TRUE_MIN_CLEAN = 0.35;

    private ReinkRaster() { }

    /** 便捷重载：只指定风格、其余参数默认。 */
    public static byte[] quantize(int[] pixels, int width, int height, int mode) {
        Params params = new Params();
        params.mode = mode;
        return quantize(pixels, width, height, params);
    }

    public static byte[] quantize(int[] pixels, int width, int height, Params params) {
        if (pixels == null || width < 1 || height < 1 || (long) width * height != pixels.length
                || params == null || params.mode < 0 || params.mode >= MODES.length)
            throw new IllegalArgumentException("无效的出图参数");
        final int count = pixels.length;
        double[] red = new double[count], green = new double[count], blue = new double[count];
        for (int i = 0; i < count; i++) {
            int pixel = pixels[i];
            double alpha = (pixel >>> 24) / 255.0;
            double white = 255.0 * (1.0 - alpha);
            red[i] = ((pixel >>> 16) & 255) * alpha + white;
            green[i] = ((pixel >>> 8) & 255) * alpha + white;
            blue[i] = (pixel & 255) * alpha + white;
        }
        // 可选微调：饱和度 → 对比度 → 亮度
        adjust(red, green, blue, params);
        // 可选降噪：与 3×3 高斯结果混合
        if (params.smooth > 0.001) {
            smooth(red, width, height, params.smooth);
            smooth(green, width, height, params.smooth);
            smooth(blue, width, height, params.smooth);
        }
        final double sharpDelta = Math.max(0.0, params.sharpen * 0.35);
        final double dither = clamp01(params.dither);
        final double clean = clamp01(params.clean);
        switch (params.mode) {
            case MODE_TEXTURE:
                if (sharpDelta > 0.0001) unsharp(red, green, blue, width, height, sharpDelta);
                transformLomo(red, green, blue);
                return ditherColor(red, green, blue, width, height, false, dither, clean);
            case MODE_GOLD:
                if (sharpDelta > 0.0001) unsharp(red, green, blue, width, height, sharpDelta);
                return ditherColor(red, green, blue, width, height, false, dither, clean);
            case MODE_LEVEL:
                if (sharpDelta > 0.0001) unsharp(red, green, blue, width, height, sharpDelta);
                return quantizePlain(red, green, blue, clean);
            case MODE_INK:
                grayscale601(red, green, blue);
                if (sharpDelta > 0.0001) unsharp(red, green, blue, width, height, sharpDelta);
                return ditherColor(red, green, blue, width, height, false, dither, clean);
            case MODE_HALFTONE:
                // 新增风格，无 v1 基线可回退：保留轻微反锐化让网点边缘更利
                unsharp(red, green, blue, width, height, 0.15 + sharpDelta);
                return ditherColorBayer(red, green, blue, width, height, clean, dither);
            case MODE_TRUE:
            default:
                // 原彩（v3.3）：明暗保持原图 + 轻锐化；用四粒子混色投影把原色落到可达凸包（绿自动→卡其、蓝→暖灰），
                // 再用与校色相同的簇状误差扩散。替代 v3.0 的细密 Floyd–Steinberg：细密分散点在实物屏上被白底稀释、
                // 发虚偏淡，簇状网点才能印出实打实的黑/黄/红（与鎏金观感一致的物理原因）。
                unsharp(red, green, blue, width, height, TRUE_BASE_SHARPEN + sharpDelta);
                return ditherCard(red, green, blue, width, height, dither);
            case MODE_CARD:
                // 校色（v3.2）：清晰度走「鎏金同款」——原图明暗、不推白；锐化与鎏金同一套两级锐化；
                // 蛇形 Atkinson 误差扩散（与鎏金同精度观感）；配色按四粒子色卡（白/黑/红/黄）计算误差，
                // 蓝/青/绿先预映射到可达域（中性灰微暖 / 卡其-橄榄黄轴）。不改动任何旧风格。
                if (sharpDelta > 0.0001) unsharp(red, green, blue, width, height, sharpDelta);
                cardPrepare(red, green, blue);
                return ditherCard(red, green, blue, width, height, dither);
        }
    }

    // ─────────────────────────── 预处理 ───────────────────────────

    private static void adjust(double[] red, double[] green, double[] blue, Params p) {
        final double off = p.brightness * 56.0;
        final double cf = 1.0 + p.contrast * 0.6;
        final double sf = 1.0 + p.saturation;
        final boolean hasSat = Math.abs(sf - 1.0) > 0.001;
        final boolean hasCon = Math.abs(cf - 1.0) > 0.001;
        final boolean hasOff = Math.abs(off) > 0.01;
        if (!hasSat && !hasCon && !hasOff) return;
        for (int i = 0; i < red.length; i++) {
            double r = red[i], g = green[i], b = blue[i];
            if (hasSat) {
                double l = 0.2126 * r + 0.7152 * g + 0.0722 * b;
                r = l + (r - l) * sf;
                g = l + (g - l) * sf;
                b = l + (b - l) * sf;
            }
            if (hasCon) {
                r = (r - 127.5) * cf + 127.5;
                g = (g - 127.5) * cf + 127.5;
                b = (b - 127.5) * cf + 127.5;
            }
            if (hasOff) {
                r += off; g += off; b += off;
            }
            red[i] = clamp(r);
            green[i] = clamp(g);
            blue[i] = clamp(b);
        }
    }

    /** 3×3 高斯（1-2-1 核）与自身按 k 混合：压掉高频噪点，减少抖动出的细碎斑点。 */
    private static void smooth(double[] ch, int width, int height, double k) {
        if (width < 3 || height < 3 || k <= 0.001) return;
        double[] copy = ch.clone();
        for (int y = 1; y < height - 1; y++) {
            int row = y * width;
            for (int x = 1; x < width - 1; x++) {
                int idx = row + x;
                double blur = (copy[idx] * 4.0
                        + copy[idx - 1] * 2.0 + copy[idx + 1] * 2.0
                        + copy[idx - width] * 2.0 + copy[idx + width] * 2.0
                        + copy[idx - width - 1] + copy[idx - width + 1]
                        + copy[idx + width - 1] + copy[idx + width + 1]) / 16.0;
                ch[idx] = clamp(copy[idx] * (1.0 - k) + blur * k);
            }
        }
    }

    /**
     * 两级锐化（可选）：
     * ① 细锐化：3×3 近似高斯反锐化，amount 直接给；
     * ② 大核局部对比：半径 5px（11×11 均值模糊）反锐化，强度 0.45×amount，让轮廓/纹理更「立」，
     *    且不像单纯加大细锐化那样把噪点放大得厉害。
     */
    private static void unsharp(double[] red, double[] green, double[] blue, int width, int height, double amount) {
        if (width < 3 || height < 3 || amount <= 0.0) return;
        unsharpSingle(red, width, height, amount);
        unsharpSingle(green, width, height, amount);
        unsharpSingle(blue, width, height, amount);
        double coarse = amount * 0.45;
        if (width > 11 && height > 11 && coarse > 0.001) {
            unsharpCoarse(red, width, height, coarse);
            unsharpCoarse(green, width, height, coarse);
            unsharpCoarse(blue, width, height, coarse);
        }
    }

    private static void unsharpSingle(double[] ch, int width, int height, double amount) {
        double[] copy = ch.clone();
        for (int y = 1; y < height - 1; y++) {
            int row = y * width;
            for (int x = 1; x < width - 1; x++) {
                int idx = row + x;
                double blur = (copy[idx] * 4.0
                        + copy[idx - 1] * 2.0 + copy[idx + 1] * 2.0
                        + copy[idx - width] * 2.0 + copy[idx + width] * 2.0
                        + copy[idx - width - 1] + copy[idx - width + 1]
                        + copy[idx + width - 1] + copy[idx + width + 1]) / 16.0;
                ch[idx] = clamp(copy[idx] + (copy[idx] - blur) * amount);
            }
        }
    }

    private static void unsharpCoarse(double[] ch, int width, int height, double amount) {
        double[] copy = ch.clone();
        double[] blur = boxBlur(copy, width, height, 5);
        for (int i = 0; i < ch.length; i++) ch[i] = clamp(copy[i] + (copy[i] - blur[i]) * amount);
    }

    /** 可分离滑动窗口均值模糊（O(N)，边缘按窗口内有效像素数归一）。 */
    private static double[] boxBlur(double[] src, int w, int h, int r) {
        double[] tmp = new double[src.length];
        for (int y = 0; y < h; y++) {
            int row = y * w;
            double sum = 0;
            int cnt = 0;
            for (int x = 0; x <= r && x < w; x++) {
                sum += src[row + x];
                cnt++;
            }
            for (int x = 0; x < w; x++) {
                tmp[row + x] = sum / cnt;
                int out = x - r, in = x + r + 1;
                if (out >= 0) {
                    sum -= src[row + out];
                    cnt--;
                }
                if (in < w) {
                    sum += src[row + in];
                    cnt++;
                }
            }
        }
        double[] out = new double[src.length];
        for (int x = 0; x < w; x++) {
            double sum = 0;
            int cnt = 0;
            for (int y = 0; y <= r && y < h; y++) {
                sum += tmp[y * w + x];
                cnt++;
            }
            for (int y = 0; y < h; y++) {
                out[y * w + x] = sum / cnt;
                int outY = y - r, inY = y + r + 1;
                if (outY >= 0) {
                    sum -= tmp[outY * w + x];
                    cnt--;
                }
                if (inY < h) {
                    sum += tmp[inY * w + x];
                    cnt++;
                }
            }
        }
        return out;
    }

    /** 质感档 LOMO 色彩矩阵（原地）。 */
    private static void transformLomo(double[] red, double[] green, double[] blue) {
        for (int i = 0; i < red.length; i++) {
            double sr = red[i], sg = green[i], sb = blue[i];
            red[i] = clamp(LOMO[0] * sr + LOMO[1] * sg + LOMO[2] * sb + LOMO[4]);
            green[i] = clamp(LOMO[5] * sr + LOMO[6] * sg + LOMO[7] * sb + LOMO[9]);
            blue[i] = clamp(LOMO[10] * sr + LOMO[11] * sg + LOMO[12] * sb + LOMO[14]);
        }
    }

    /** 水墨灰阶：ITU-R BT.601 权重（v1 同款）。 */
    private static void grayscale601(double[] red, double[] green, double[] blue) {
        for (int i = 0; i < red.length; i++) {
            double l = 0.299 * red[i] + 0.587 * green[i] + 0.114 * blue[i];
            red[i] = l;
            green[i] = l;
            blue[i] = l;
        }
    }

    // ─────────────────────────── 量化与抖动 ───────────────────────────

    /**
     * 冷灰/冷蓝抑制（仅当 clean &gt; 0 时生效）：低饱和灰与青蓝色平滑收敛到中性灰，只走黑/白两色；暖色保留色度。
     * 返回 {r', g', b', weight}。clean=0 时 weight 恒为 1（完全关闭）。
     */
    private static double[] suppressCoolChroma(double r, double g, double b, double clean) {
        double maxC = Math.max(r, Math.max(g, b));
        double minC = Math.min(r, Math.min(g, b));
        double chroma = maxC - minC;
        double coolness = smooth(0.0, 36.0, b - r - 6.0) * smooth(-16.0, 24.0, b - g * 0.65);
        double baseWeight = smooth(10.0, 44.0, chroma) * (1.0 - coolness);
        double weight = 1.0 - (1.0 - baseWeight) * clean;
        double luma = 0.2126 * r + 0.7152 * g + 0.0722 * b;
        return new double[]{
                clamp(luma + (r - luma) * weight),
                clamp(luma + (g - luma) * weight),
                clamp(luma + (b - luma) * weight),
                weight
        };
    }

    /**
     * Redmean 加权最近色（v1 同款）；当 clean &gt; 0 且 weight &lt; 0.001（被门控成中性）时只选黑/白，
     * 其余像素在黄/红候选上加 (1−weight)×chromaPenaltyScale×clean 的惩罚。clean=0 时退化为纯 Redmean。
     */
    private static int nearestWeighted(double red, double green, double blue, double colorWeight,
                                       double neutralThreshold, double chromaPenaltyScale, double clean) {
        if (colorWeight < 0.001) {
            double luma = 0.2126 * red + 0.7152 * green + 0.0722 * blue;
            return luma >= neutralThreshold ? 1 : 0;
        }
        int sr = (int) Math.round(clamp(red)), sg = (int) Math.round(clamp(green)), sb = (int) Math.round(clamp(blue));
        int best = 0;
        double bestDistance = Double.MAX_VALUE;
        double chromaPenalty = (1.0 - colorWeight) * chromaPenaltyScale * clean;
        for (int index = 0; index < PALETTE.length; index++) {
            int c = PALETTE[index];
            int pr = (c >>> 16) & 0xFF, pg = (c >>> 8) & 0xFF, pb = c & 0xFF;
            int dr = sr - pr, dg = sg - pg, db = sb - pb;
            int meanR = (sr + pr) / 2;
            double baseDist = (((512L + meanR) * dr * dr) >>> 8) + 4L * dg * dg + (((767L - meanR) * db * db) >>> 8);
            double total = baseDist + (index >= 2 ? chromaPenalty : 0.0);
            if (total < bestDistance) {
                bestDistance = total;
                best = index;
            }
        }
        return best;
    }

    /** 色阶：纯量化，不抖动、不扩散误差。 */
    private static byte[] quantizePlain(double[] red, double[] green, double[] blue, double clean) {
        byte[] codes = new byte[red.length];
        if (clean < 0.001) {
            for (int i = 0; i < codes.length; i++)
                codes[i] = (byte) nearestWeighted(red[i], green[i], blue[i], 1.0, 127.5, 45000.0, 0.0);
            return codes;
        }
        for (int i = 0; i < codes.length; i++) {
            double[] adj = suppressCoolChroma(red[i], green[i], blue[i], clean);
            codes[i] = (byte) nearestWeighted(adj[0], adj[1], adj[2], adj[3], 127.5, 45000.0, clean);
        }
        return codes;
    }

    /**
     * 彩色蛇形误差扩散：质感/鎏金/水墨用 Atkinson（每邻居 strength/8，合计 6/8）；
     * 原彩用 Floyd–Steinberg（7/16·3/16·5/16·1/16，合计 16/16，色彩最还原）。
     * clean=0 时最近色为纯 Redmean；clean&gt;0 时叠加冷灰门控与色度惩罚。
     */
    private static byte[] ditherColor(double[] red, double[] green, double[] blue, int width, int height,
                                      boolean floydSteinberg, double strength, double clean) {
        final int count = red.length;
        double[] baseR, baseG, baseB, weights;
        if (clean < 0.001) {
            baseR = red;
            baseG = green;
            baseB = blue;
            weights = null;
        } else {
            baseR = new double[count];
            baseG = new double[count];
            baseB = new double[count];
            weights = new double[count];
            for (int i = 0; i < count; i++) {
                double[] adj = suppressCoolChroma(red[i], green[i], blue[i], clean);
                baseR[i] = adj[0];
                baseG[i] = adj[1];
                baseB[i] = adj[2];
                weights[i] = adj[3];
            }
        }
        float[] errR = new float[count], errG = new float[count], errB = new float[count];
        byte[] codes = new byte[count];
        final float scale = floydSteinberg ? (float) strength : (float) (strength / 8.0);
        for (int row = 0; row < height; row++) {
            if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
            int dir = (row & 1) == 0 ? 1 : -1;
            int col = dir == 1 ? 0 : width - 1;
            int rowBase = row * width;
            while (col >= 0 && col < width) {
                int idx = rowBase + col;
                double sr = clamp(baseR[idx] + errR[idx]);
                double sg = clamp(baseG[idx] + errG[idx]);
                double sb = clamp(baseB[idx] + errB[idx]);
                int code = weights == null
                        ? nearestWeighted(sr, sg, sb, 1.0, 127.5, 45000.0, 0.0)
                        : nearestWeighted(sr, sg, sb, weights[idx], 127.5, 45000.0, clean);
                codes[idx] = (byte) code;
                if (strength > 0.0001) {
                    int chosen = PALETTE[code];
                    float dr = (float) (sr - ((chosen >>> 16) & 0xFF));
                    float dg = (float) (sg - ((chosen >>> 8) & 0xFF));
                    float db = (float) (sb - (chosen & 0xFF));
                    if (floydSteinberg) {
                        for (double[] step : FLOYD_STEINBERG) {
                            int nr = row + (int) step[1], nc = col + (int) step[0] * dir;
                            if (nr >= height || nc < 0 || nc >= width) continue;
                            int t = nr * width + nc;
                            float f = (float) step[2] * scale;
                            errR[t] += dr * f;
                            errG[t] += dg * f;
                            errB[t] += db * f;
                        }
                    } else {
                        for (int[] step : ATKINSON) {
                            int nr = row + step[1], nc = col + step[0] * dir;
                            if (nr >= height || nc < 0 || nc >= width) continue;
                            int t = nr * width + nc;
                            errR[t] += dr * scale;
                            errG[t] += dg * scale;
                            errB[t] += db * scale;
                        }
                    }
                }
                col += dir;
            }
        }
        return codes;
    }

    /** 网点：8×8 Bayer 有序抖动；中性灰/冷色在 clean&gt;0 时走纯黑白有序点，其余走 Redmean + 色度惩罚。 */
    private static byte[] ditherColorBayer(double[] red, double[] green, double[] blue, int width, int height,
                                           double clean, double strength) {
        byte[] codes = new byte[red.length];
        final double spreadLuma = 224.0 * strength;
        final double spreadChroma = 164.0 * strength;
        for (int row = 0; row < height; row++) {
            if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
            int rowBase = row * width;
            int[] bayerRow = BAYER_8X8[row & 7];
            for (int col = 0; col < width; col++) {
                int idx = rowBase + col;
                double bias = (bayerRow[col & 7] + 0.5) / 64.0 - 0.5;
                if (clean < 0.001) {
                    double delta = bias * spreadChroma;
                    codes[idx] = (byte) nearestWeighted(clamp(red[idx] + delta), clamp(green[idx] + delta),
                            clamp(blue[idx] + delta), 1.0, 127.5, 45000.0, 0.0);
                } else {
                    double[] adj = suppressCoolChroma(red[idx], green[idx], blue[idx], clean);
                    double weight = adj[3];
                    if (weight < 0.001) {
                        double luma = 0.2126 * adj[0] + 0.7152 * adj[1] + 0.0722 * adj[2] + bias * spreadLuma;
                        codes[idx] = (byte) (luma >= 127.5 ? 1 : 0);
                    } else {
                        double delta = bias * spreadChroma;
                        codes[idx] = (byte) nearestWeighted(clamp(adj[0] + delta), clamp(adj[1] + delta),
                                clamp(adj[2] + delta), weight, 127.5, 45000.0, clean);
                    }
                }
            }
        }
        return codes;
    }

    // ─────────────────────────── 校色引擎（v3.1）：四粒子色卡混色 + 蓝噪空间抖动 ───────────────────────────

    /**
     * 色卡纯粒子色（索引 = 粒子码：0 黑 / 1 白 / 2 黄 / 3 红），取自「华为 nova15 墨水屏四色基础色卡」：
     * 白(255,255,255)、黑(0,0,0)、红(220,20,60)、黄(245,210,40)。
     * 混色模型：sRGB 线性配比平均（白黑 50:50 → 128，与色卡中灰一致）。
     */
    public static final int[][] PARTICLE = {{0, 0, 0}, {255, 255, 255}, {245, 210, 40}, {220, 20, 60}};
    static final String[] PARTICLE_NAME = {"黑", "白", "黄", "红"};
    /** 输出色彩参数时使用的抖动策略名。 */
    public static final String CARD_STRATEGY = "蛇形Atkinson空间抖动（2–4粒子按配比）";

    /**
     * 色卡命名色（名称 → RGB），用于输出「颜色名 RGB 粒子配比 抖动策略」。
     * v3.4 起采用用户提供的「WKRY 四色合成色卡」40 色（白/灰 8 + 红/粉 8 + 黄 8 + 橙 8 + 棕/卡其 8），
     * 比旧 28 色多覆盖玫红/浅红/淡粉、金黄/橙黄/浅橙、赭石/可可棕/卡其棕等，打印配色表更全。
     */
    private static final String[][] CARD_ANCHORS = {
            {"白", "255,255,255"}, {"黑", "0,0,0"}, {"深灰", "60,60,60"}, {"中灰", "128,128,128"},
            {"浅灰", "200,200,200"}, {"亮灰", "230,230,230"}, {"灰黑", "40,40,40"}, {"灰白", "245,245,245"},
            {"纯红", "220,20,60"}, {"暗红", "120,20,30"}, {"砖红", "180,50,40"}, {"酒红", "140,20,40"},
            {"玫红", "200,40,90"}, {"粉红", "255,150,170"}, {"浅红", "255,200,200"}, {"淡粉", "255,220,230"},
            {"纯黄", "245,210,40"}, {"浅黄", "255,240,180"}, {"亮黄", "255,220,60"}, {"金黄", "255,190,20"},
            {"橙黄", "255,160,40"}, {"蜂蜜橙", "255,170,90"}, {"浅橙", "255,190,110"}, {"奶油黄", "250,230,150"},
            {"橙色", "255,130,20"}, {"橙红", "255,90,30"}, {"砖橙", "220,80,30"}, {"暗橙", "180,70,20"},
            {"红棕", "160,60,30"}, {"棕红", "150,50,20"}, {"铁锈红", "170,60,40"}, {"赭石", "180,90,50"},
            {"深棕", "100,55,10"}, {"棕褐", "120,70,20"}, {"可可棕", "130,70,10"}, {"焦糖棕", "140,80,20"},
            {"卡其棕", "160,120,60"}, {"黄棕", "150,100,30"}, {"橄榄黄", "170,140,20"}, {"暗黄", "160,130,30"},
    };
    /** 日志里展示的代表色（名称需存在于 CARD_ANCHORS）。 */
    private static final String[] CARD_HIGHLIGHT = {"白", "黑", "纯红", "砖红", "粉红", "纯黄",
            "金黄", "橙黄", "橙色", "蜂蜜橙", "棕褐", "焦糖棕", "卡其棕", "橄榄黄", "中灰", "深灰"};

    /**
     * 四粒子混色投影器：对每个目标色求 w ≥ 0（Σw = 1），使 ||Σ wᵢ·粒子ᵢ − 目标|| 在感知加权下最小。
     * 枚举 15 个非空粒子子集（1–4 粒子），每个子集的仿射约束最小二乘解在线性空间里可直接算，
     * 预计算常数矩阵后单像素只需几十次浮点运算；结果为该像素的「粒子配比」。
     */
    private static final class MixSolver {
        /** sRGB 空间感知权重（R²·2 + G²·4 + B²·3，近似人眼对绿/红/蓝的敏感度）。 */
        private static final double[] METRIC = {2.0, 4.0, 3.0};
        static final MixSolver INSTANCE = new MixSolver();
        private final int[][] cols = new int[15][];
        private final double[][] w0 = new double[15][];
        private final double[][][] z = new double[15][][];   // k × (k−1) 零和子空间基
        private final double[][][] q = new double[15][][];   // 3 × (k−1)
        private final double[][][] a = new double[15][][];   // k × 3（缩放后的粒子色）

        private MixSolver() {
            double[] sq = {Math.sqrt(METRIC[0]), Math.sqrt(METRIC[1]), Math.sqrt(METRIC[2])};
            for (int mask = 1; mask < 16; mask++) {
                int s = mask - 1;
                int k = 0;
                int[] c = new int[Integer.bitCount(mask)];
                for (int i = 0; i < 4; i++) if ((mask & (1 << i)) != 0) c[k++] = i;
                cols[s] = c;
                double[] base = new double[k];
                double[][] aa = new double[k][3];
                for (int j = 0; j < k; j++) {
                    base[j] = 1.0 / k;
                    for (int ch = 0; ch < 3; ch++) aa[j][ch] = PARTICLE[c[j]][ch] * sq[ch];
                }
                w0[s] = base;
                a[s] = aa;
                if (k == 1) continue;
                double[][] zz = new double[k][k - 1];
                for (int j = 0; j < k - 1; j++) {
                    zz[j][j] = 1.0;
                    zz[k - 1][j] = -1.0;
                }
                z[s] = zz;
                // B = Zᵀ·A（(k−1)×3），Q = Bᵀ·(B·Bᵀ)⁻¹（3×(k−1)）
                double[][] b = new double[k - 1][3];
                for (int r = 0; r < k - 1; r++)
                    for (int ch = 0; ch < 3; ch++) {
                        double sum = 0;
                        for (int j = 0; j < k; j++) sum += zz[j][r] * aa[j][ch];
                        b[r][ch] = sum;
                    }
                double[][] bbt = new double[k - 1][k - 1];
                for (int r = 0; r < k - 1; r++)
                    for (int t = 0; t < k - 1; t++) {
                        double sum = 0;
                        for (int ch = 0; ch < 3; ch++) sum += b[r][ch] * b[t][ch];
                        bbt[r][t] = sum;
                    }
                double[][] inv = invert(bbt);
                double[][] qq = new double[3][k - 1];
                for (int ch = 0; ch < 3; ch++)
                    for (int t = 0; t < k - 1; t++) {
                        double sum = 0;
                        for (int r = 0; r < k - 1; r++) sum += b[r][ch] * inv[r][t];
                        qq[ch][t] = sum;
                    }
                q[s] = qq;
            }
        }

        /** 高斯-若尔当求逆（最大 3×3）；奇异时返回 null（跳过该子集）。 */
        private static double[][] invert(double[][] m) {
            int n = m.length;
            double[][] x = new double[n][2 * n];
            for (int i = 0; i < n; i++) {
                for (int j = 0; j < n; j++) x[i][j] = m[i][j];
                x[i][n + i] = 1.0;
            }
            for (int col = 0; col < n; col++) {
                int pivot = col;
                for (int r = col + 1; r < n; r++) if (Math.abs(x[r][col]) > Math.abs(x[pivot][col])) pivot = r;
                if (Math.abs(x[pivot][col]) < 1e-12) return null;
                double[] tmp = x[col]; x[col] = x[pivot]; x[pivot] = tmp;
                double div = x[col][col];
                for (int j = 0; j < 2 * n; j++) x[col][j] /= div;
                for (int r = 0; r < n; r++) {
                    if (r == col) continue;
                    double f = x[r][col];
                    if (f == 0) continue;
                    for (int j = 0; j < 2 * n; j++) x[r][j] -= f * x[col][j];
                }
            }
            double[][] out = new double[n][n];
            for (int i = 0; i < n; i++) for (int j = 0; j < n; j++) out[i][j] = x[i][n + j];
            return out;
        }

        /**
         * 求配比：out[0..3] 对应粒子码 黑/白/黄/红，和为 1；返回感知加权残差（越小越接近目标）。
         * rgb 为 0–255 的 sRGB 目标色。
         */
        double solve(double r, double g, double b, double[] out) {
            final double sr = Math.sqrt(METRIC[0]), sg = Math.sqrt(METRIC[1]), sb = Math.sqrt(METRIC[2]);
            final double tr = r * sr, tg = g * sg, tb = b * sb;
            double best = Double.MAX_VALUE;
            out[0] = 1; out[1] = 0; out[2] = 0; out[3] = 0;
            for (int s = 0; s < 15; s++) {
                int[] c = cols[s];
                int k = c.length;
                double[][] af = a[s];
                if (k == 1) {
                    double res = sq(tr - af[0][0]) + sq(tg - af[0][1]) + sq(tb - af[0][2]);
                    if (res < best) {
                        best = res;
                        out[0] = out[1] = out[2] = out[3] = 0;
                        out[c[0]] = 1;
                    }
                    continue;
                }
                double[][] zz = z[s];
                double[][] qq = q[s];
                if (qq == null) continue;
                // r0 = t − w0·A
                double r0r = tr, r0g = tg, r0b = tb;
                double[] base = w0[s];
                for (int j = 0; j < k; j++) {
                    r0r -= base[j] * af[j][0];
                    r0g -= base[j] * af[j][1];
                    r0b -= base[j] * af[j][2];
                }
                // u = r0 · Q（k−1 个）
                double[] u = new double[k - 1];
                for (int t = 0; t < k - 1; t++) u[t] = r0r * qq[0][t] + r0g * qq[1][t] + r0b * qq[2][t];
                // w = w0 + u · Zᵀ
                double[] w = new double[k];
                boolean ok = true;
                for (int j = 0; j < k; j++) {
                    double v = base[j];
                    for (int t = 0; t < k - 1; t++) v += u[t] * zz[j][t];
                    if (v < -1e-7) { ok = false; break; }
                    w[j] = v < 0 ? 0 : v;
                }
                if (!ok) continue;
                double sum = 0;
                for (int j = 0; j < k; j++) sum += w[j];
                if (sum < 1e-9) continue;
                double pr = 0, pg = 0, pb = 0;
                for (int j = 0; j < k; j++) {
                    double wn = w[j] / sum;
                    pr += wn * af[j][0];
                    pg += wn * af[j][1];
                    pb += wn * af[j][2];
                }
                double res = sq(tr - pr) + sq(tg - pg) + sq(tb - pb);
                if (res < best - 1e-9) {
                    best = res;
                    out[0] = out[1] = out[2] = out[3] = 0;
                    for (int j = 0; j < k; j++) out[c[j]] = w[j] / sum;
                }
            }
            return best;
        }

        private static double sq(double v) { return v * v; }
    }

    /**
     * 校色风格预处理（原地）：只做可达域预映射，不改明暗（与鎏金一样保留原图对比，不推白）。
     * 蓝/青/蓝紫 → 中性灰并带一丝旧纸暖调（屏幕没有蓝粒子，不出蓝绿）；
     * 绿/黄绿 → 卡其-橄榄黄轴（黄+黑可混出）；暖橙、棕褐、卡其、肤色、灰阶原样保留。
     */
    private static void cardPrepare(double[] red, double[] green, double[] blue) {
        double[] t = new double[3];
        for (int i = 0; i < red.length; i++) {
            cardMap(red[i], green[i], blue[i], t);
            red[i] = t[0];
            green[i] = t[1];
            blue[i] = t[2];
        }
    }

    /** 校色风格对单个颜色的可达域映射，结果写入 out[0..2]。 */
    private static void cardMap(double r, double g, double b, double[] out) {
        double l = 0.2126 * r + 0.7152 * g + 0.0722 * b;
        double mx = Math.max(r, Math.max(g, b));
        double mn = Math.min(r, Math.min(g, b));
        double c = mx - mn;
        if (b > r + 4.0) {
            double t = 0.045 * c;
            r = l + t * 0.45;
            g = l + t * 0.30;
            b = l - t * 0.75;
        } else if (g > r + 4.0) {
            r = l + 0.36 * c;
            g = l + 0.30 * c;
            b = l - 0.52 * c;
        }
        out[0] = clamp(r);
        out[1] = clamp(g);
        out[2] = clamp(b);
    }

    /** 校色风格对单个颜色的预处理结果（可达域映射），供自测核对块均色。 */
    public static int[] cardTarget(int rgb) {
        double[] t = new double[3];
        cardMap((rgb >> 16) & 255, (rgb >> 8) & 255, rgb & 255, t);
        return new int[]{(int) Math.round(t[0]), (int) Math.round(t[1]), (int) Math.round(t[2])};
    }

    /**
     * 校色空间抖动（v3.2）：蛇形误差扩散，邻居形状与鎏金同款 Atkinson（右 1/右 2/左下/下/右下/下 2 共 6 个）；
     * 区别在于误差按「四粒子配比」约束传播：
     * ① 先用配比投影（{@link MixSolver}）求当前（带误差的）目标色由哪些粒子组成；
     * ② 只在配比 &gt; 1.5% 的候选粒子里取最近的落子（所以中性灰只会落黑/白，棕褐只会落红/黄/黑，不会乱冒彩点）；
     * ③ 把量化误差按 6 邻居均分（合计 6/6 全额保留），邻域均色仍等于色卡目标色，同时得到接近鎏金的扩散网点观感。
     * 抖动强度 &lt; 1 时按比例保留误差（0 = 纯量化不抖动）。
     */
    private static byte[] ditherCard(double[] red, double[] green, double[] blue, int width, int height, double strength) {
        final int count = red.length;
        byte[] codes = new byte[count];
        final float[] errR = new float[count], errG = new float[count], errB = new float[count];
        final double d = clamp01(strength);
        final float scale = (float) (d / 6.0);
        final boolean diffuse = d > 0.0001;
        final MixSolver solver = MixSolver.INSTANCE;
        final double[] w = new double[4];
        for (int row = 0; row < height; row++) {
            if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
            int dir = (row & 1) == 0 ? 1 : -1;
            int col = dir == 1 ? 0 : width - 1;
            int rowBase = row * width;
            while (col >= 0 && col < width) {
                int idx = rowBase + col;
                double sr = clamp(red[idx] + errR[idx]);
                double sg = clamp(green[idx] + errG[idx]);
                double sb = clamp(blue[idx] + errB[idx]);
                solver.solve(sr, sg, sb, w);
                int code = nearestCardParticle(sr, sg, sb, w);
                codes[idx] = (byte) code;
                if (diffuse) {
                    int[] chosen = PARTICLE[code];
                    float dr = (float) (sr - chosen[0]);
                    float dg = (float) (sg - chosen[1]);
                    float db = (float) (sb - chosen[2]);
                    for (int[] step : ATKINSON) {
                        int nr = row + step[1], nc = col + step[0] * dir;
                        if (nr >= height || nc < 0 || nc >= width) continue;
                        int t = nr * width + nc;
                        errR[t] += dr * scale;
                        errG[t] += dg * scale;
                        errB[t] += db * scale;
                    }
                }
                col += dir;
            }
        }
        return codes;
    }

    /** 四粒子色卡最近色（Redmean 加权距离），只在配比 &gt; 1.5% 的候选粒子（及主粒子）里选。 */
    private static int nearestCardParticle(double red, double green, double blue, double[] weights) {
        int sr = (int) Math.round(clamp(red)), sg = (int) Math.round(clamp(green)), sb = (int) Math.round(clamp(blue));
        int dom = 0;
        for (int i = 1; i < 4; i++) if (weights[i] > weights[dom]) dom = i;
        int best = -1;
        double bestDistance = Double.MAX_VALUE;
        for (int index = 0; index < PARTICLE.length; index++) {
            if (index != dom && weights[index] < 0.015) continue;
            int[] c = PARTICLE[index];
            int dr = sr - c[0], dg = sg - c[1], db = sb - c[2];
            int meanR = (sr + c[0]) / 2;
            double dist = (((512L + meanR) * dr * dr) >>> 8) + 4L * dg * dg + (((767L - meanR) * db * db) >>> 8);
            if (dist < bestDistance) {
                bestDistance = dist;
                best = index;
            }
        }
        return best >= 0 ? best : dom;
    }

    /** 计算某目标色的四粒子配比（粒子码 黑/白/黄/红 顺序返回，和为 1），供自测与色彩参数输出。 */
    public static double[] cardWeights(int rgb) {
        double[] w = new double[4];
        MixSolver.INSTANCE.solve((rgb >> 16) & 255, (rgb >> 8) & 255, rgb & 255, w);
        return w;
    }

    /** 把配比格式化为「红18/黄32/黑50」这类文本（按 红黄白黑 顺序，仅列 ≥0.5%，四舍五入后总和校正为 100）。 */
    private static String ratioText(double[] w) {
        int[] order = {3, 2, 1, 0};
        int[] pct = new int[4];
        int total = 0, top = 0;
        for (int code : order) {
            pct[code] = (int) Math.round(w[code] * 100.0);
            total += pct[code];
            if (pct[code] > pct[top]) top = code;
        }
        pct[top] += 100 - total;
        StringBuilder sb = new StringBuilder();
        for (int code : order) {
            if (w[code] <= 0.004 && code != top) continue;
            if (sb.length() > 0) sb.append('/');
            sb.append(PARTICLE_NAME[code]).append(pct[code]);
        }
        return sb.toString();
    }

    /** 全部色卡命名色的色彩参数，格式统一为：颜色名 RGB(r,g,b) 粒子配比 … 抖动策略 …。 */
    public static String[] colorSpec() {
        String[] lines = new String[CARD_ANCHORS.length];
        for (int i = 0; i < CARD_ANCHORS.length; i++) {
            String[] parts = CARD_ANCHORS[i][1].split(",");
            int rgb = (Integer.parseInt(parts[0]) << 16) | (Integer.parseInt(parts[1]) << 8) | Integer.parseInt(parts[2]);
            lines[i] = String.format(Locale.US, "%s RGB(%s) 粒子配比 %s 抖动策略 %s",
                    CARD_ANCHORS[i][0], CARD_ANCHORS[i][1], ratioText(cardWeights(rgb)), CARD_STRATEGY);
        }
        return lines;
    }

    /** 代表色的色彩参数（选到「校色」时写进日志，避免刷屏）。 */
    public static String[] colorSpecHighlights() {
        String[] all = colorSpec();
        String[] out = new String[CARD_HIGHLIGHT.length];
        for (int i = 0; i < CARD_HIGHLIGHT.length; i++) {
            out[i] = "";
            for (int j = 0; j < CARD_ANCHORS.length; j++) {
                if (CARD_ANCHORS[j][0].equals(CARD_HIGHLIGHT[i])) { out[i] = all[j]; break; }
            }
        }
        return out;
    }

    private static double smooth(double low, double high, double value) {
        double pos = clamp01((value - low) / (high - low));
        return pos * pos * (3.0 - 2.0 * pos);
    }

    private static double clamp01(double v) {
        return Math.max(0.0, Math.min(1.0, v));
    }

    private static double clamp(double v) {
        return Math.max(0.0, Math.min(255.0, v));
    }
}
