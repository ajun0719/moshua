package com.ajun.einkflash;

import android.content.ContentResolver;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorSpace;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.media.ExifInterface;
import android.net.Uri;

import java.io.InputStream;
import java.util.Arrays;

/**
 * 图片落到 552×768 四色屏的完整管线：
 * 解码（EXIF 摆正）→ 旋转/翻转 → 按任意构图中心与缩放做面积平均采样 → 选风格出图
 * → 按屏型打包 → 从打包字节回读成预览（所见即所发）。
 * 面积平均采样与整体流程改编自 yhl88890/qpoll-lite / lykwzzwzss/InkPaper（PolyForm Noncommercial 1.0.0）。
 */
public final class PanelImage {
    public static final String[] STYLES = ReinkRaster.MODES;

    public static final class Prepared {
        /** 理想四色预览：逐像素显示发送给屏幕的粒子码原色。 */
        public final Bitmap preview;
        /** 实物观感模拟预览：按实拍标定的粒子观感色 + 轻微光学混合，接近真机打印效果。 */
        public final Bitmap physical;
        public final byte[] packed;
        public final String settings;
        public final String panelType;
        public final int nonWhitePercent;

        Prepared(Bitmap preview, Bitmap physical, byte[] packed, String settings, String panelType, int nonWhitePercent) {
            this.preview = preview;
            this.physical = physical;
            this.packed = packed;
            this.settings = settings;
            this.panelType = panelType;
            this.nonWhitePercent = nonWhitePercent;
        }
    }

    /** 解码相册图片：先读尺寸定采样率，再按 EXIF 摆正。 */
    public static Bitmap load(ContentResolver resolver, Uri uri) throws Exception {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        try (InputStream in = resolver.openInputStream(uri)) {
            BitmapFactory.decodeStream(in, null, options);
        }
        if (options.outWidth < 1 || options.outHeight < 1) throw new IllegalArgumentException("无法识别图片");
        int sample = 1;
        while (Math.max(options.outWidth, options.outHeight) / sample > 2048) sample *= 2;
        options.inJustDecodeBounds = false;
        options.inSampleSize = sample;
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        options.inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB);
        Bitmap decoded;
        try (InputStream in = resolver.openInputStream(uri)) {
            decoded = BitmapFactory.decodeStream(in, null, options);
        }
        if (decoded == null) throw new IllegalArgumentException("图片解码失败");
        int orientation = ExifInterface.ORIENTATION_NORMAL;
        try (InputStream in = resolver.openInputStream(uri)) {
            orientation = new ExifInterface(in).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
        } catch (Exception ignored) { }
        Matrix matrix = new Matrix();
        switch (orientation) {
            case 2: matrix.setScale(-1, 1); break;
            case 3: matrix.setRotate(180); break;
            case 4: matrix.setScale(1, -1); break;
            case 5: matrix.setRotate(90); matrix.postScale(-1, 1); break;
            case 6: matrix.setRotate(90); break;
            case 7: matrix.setRotate(270); matrix.postScale(-1, 1); break;
            case 8: matrix.setRotate(270); break;
            default: break;
        }
        return matrix.isIdentity() ? decoded
                : Bitmap.createBitmap(decoded, 0, 0, decoded.getWidth(), decoded.getHeight(), matrix, true);
    }

    /** 顺时针旋转 rotation°，再按显示方向做水平/垂直翻转。 */
    public static Bitmap transform(Bitmap source, int rotation, boolean flipH, boolean flipV) {
        int rot = ((rotation % 360) + 360) % 360;
        if (rot == 0 && !flipH && !flipV) return source;
        Matrix m = new Matrix();
        m.postRotate(rot);
        m.postScale(flipH ? -1f : 1f, flipV ? -1f : 1f);
        return Bitmap.createBitmap(source, 0, 0, source.getWidth(), source.getHeight(), m, true);
    }

    /**
     * 实物粒子观感色（由用户实拍的 7 档风格×WKRY 40 色卡照片标定，RGB 0–255，白归一化到 233）：
     * 屏上纯粒子色：黑≈(58,50,57)，白≈(233,233,226)，黄≈(254,181,14)（金琥珀黄），红≈(182,36,38)（深砖红）。
     * 按粒子码索引：0 黑 / 1 白 / 2 黄 / 3 红。
     */
    static final double[][] REAL_PARTICLE = {
            {58, 50, 57},
            {233, 233, 226},
            {254, 181, 14},
            {182, 36, 38},
    };
    /**
     * 白底基底放大系数：实拍色卡显示「白粒子与深色/彩色粒子混合抖动」时，白色基底占比远高于面积占比
     * （白粒子/底材会把孤立深色点衬淡）。拟合 24 个色块得 γ≈2.4：把局部的白占比按 γ 放大后再归一混色，
     * 于是纯色块保持真色（黄=金琥珀、红=深砖红），细密混点像实机一样发白发淡，成簇网点保留浓度。
     */
    private static final double WHITE_BOOST = 2.4;
    /** 理想粒子色（与 ImageRaster.COLORS 一致），用于把理想预览像素归类回粒子码。 */
    private static final int[] IDEAL_PARTICLE = {0xff000000, 0xffffffff, 0xfff5cd00, 0xffc80000};
    /** 高斯核 σ≈0.85px（半径 2）：模拟光学/人眼对相邻粒子的混合。 */
    private static final double[] OPTICAL_KERNEL = {0.0295, 0.2352, 0.4704, 0.2352, 0.0295};
    /** 玻璃面与底材反光造成的整体提亮（约 4% 白）。 */
    private static final double VEIL = 0.04;

    /**
     * 实物观感模拟：输入理想四色预览像素（552×768），输出模拟实拍观感的像素。
     * 步骤：粒子码 → 实物粒子观感色 → 5 抽头可分离高斯（σ≈0.85px）得局部粒子占比 →
     * 白色基底放大（γ=2.4 的白占比参与归一混色）→ 混入 4% 白底反光。
     */
    public static int[] simulateReal(int[] ideal, int width, int height) {
        final int n = width * height;
        double[] r = new double[n], g = new double[n], b = new double[n], w = new double[n];
        for (int i = 0; i < n; i++) {
            int code = nearestIdealCode(ideal[i]);
            r[i] = REAL_PARTICLE[code][0];
            g[i] = REAL_PARTICLE[code][1];
            b[i] = REAL_PARTICLE[code][2];
            w[i] = code == 1 ? 1.0 : 0.0;
        }
        double[] tmp = new double[n];
        r = blur(r, tmp, width, height);
        g = blur(g, tmp, width, height);
        b = blur(b, tmp, width, height);
        w = blur(w, tmp, width, height);
        final double wr = REAL_PARTICLE[1][0], wg = REAL_PARTICLE[1][1], wb = REAL_PARTICLE[1][2];
        final double boost = WHITE_BOOST - 1.0;
        int[] out = new int[n];
        for (int i = 0; i < n; i++) {
            double fw = Math.max(0.0, Math.min(1.0, w[i]));
            double denom = 1.0 + boost * fw;
            double rr = (r[i] + boost * fw * wr) / denom;
            double gg = (g[i] + boost * fw * wg) / denom;
            double bb = (b[i] + boost * fw * wb) / denom;
            rr = (1 - VEIL) * rr + VEIL * 255.0;
            gg = (1 - VEIL) * gg + VEIL * 255.0;
            bb = (1 - VEIL) * bb + VEIL * 255.0;
            out[i] = 0xff000000 | (clamp255((int) Math.round(rr)) << 16)
                    | (clamp255((int) Math.round(gg)) << 8) | clamp255((int) Math.round(bb));
        }
        return out;
    }

    /** 可分离 5 抽头高斯，边界夹取；返回新数组，tmp 作为中间缓冲复用。 */
    private static double[] blur(double[] src, double[] tmp, int width, int height) {
        for (int y = 0; y < height; y++) {
            int row = y * width;
            for (int x = 0; x < width; x++) {
                double sum = 0;
                for (int k = -2; k <= 2; k++) {
                    int xx = Math.max(0, Math.min(width - 1, x + k));
                    sum += OPTICAL_KERNEL[k + 2] * src[row + xx];
                }
                tmp[row + x] = sum;
            }
        }
        double[] out = new double[src.length];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                double sum = 0;
                for (int k = -2; k <= 2; k++) {
                    int yy = Math.max(0, Math.min(height - 1, y + k));
                    sum += OPTICAL_KERNEL[k + 2] * tmp[yy * width + x];
                }
                out[y * width + x] = sum;
            }
        }
        return out;
    }

    private static int nearestIdealCode(int pixel) {
        int best = 0;
        long bestDist = Long.MAX_VALUE;
        for (int code = 0; code < 4; code++) {
            int c = IDEAL_PARTICLE[code];
            int dr = ((pixel >>> 16) & 255) - ((c >>> 16) & 255);
            int dg = ((pixel >>> 8) & 255) - ((c >>> 8) & 255);
            int db = (pixel & 255) - (c & 255);
            long dist = (long) dr * dr + (long) dg * dg + (long) db * db;
            if (dist < bestDist) {
                bestDist = dist;
                best = code;
            }
        }
        return best;
    }

    private static int clamp255(int v) {
        return v < 0 ? 0 : Math.min(v, 255);
    }

    /**
     * 把工作位图采样到 552×768。
     *
     * @param cover true = 铺满输出框（可裁切），false = 完整显示（留白）
     * @param cx,cy 构图中心（0–1，图片坐标；0.5 为居中）
     * @param zoom  相对基准比例的放大倍数，1 = 基准
     *
     * <p>缩小（s ≤ 1，输出/源 比例）走面积平均：每个目标像素覆盖到的源像素按重叠面积加权，噪点被平均掉；
     * 放大（s &gt; 1）才交给 Canvas 双线性。s ≤ 1 时超出源图的范围按白色留白处理。
     */
    public static int[] fittedPixels(Bitmap working, boolean cover, double cx, double cy, double zoom) {
        final int W = PanelProtocol.WIDTH, H = PanelProtocol.HEIGHT;
        final int sw = working.getWidth(), sh = working.getHeight();
        final double base = cover ? Math.max(W / (double) sw, H / (double) sh) : Math.min(W / (double) sw, H / (double) sh);
        final double s = base * Math.max(0.05, zoom);
        // 限制中心，使画面尽量覆盖输出框；画面本身比框小时居中
        final double halfW = (W / 2.0) / (sw * s), halfH = (H / 2.0) / (sh * s);
        final double ccx = halfW >= 0.5 ? 0.5 : clamp(cx, halfW, 1.0 - halfW);
        final double ccy = halfH >= 0.5 ? 0.5 : clamp(cy, halfH, 1.0 - halfH);

        if (s > 1.0) {
            Bitmap out = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(out);
            canvas.drawColor(Color.WHITE);
            Matrix m = new Matrix();
            m.postScale((float) s, (float) s);
            m.postTranslate((float) (W / 2.0 - ccx * sw * s), (float) (H / 2.0 - ccy * sh * s));
            canvas.drawBitmap(working, m, new Paint(Paint.FILTER_BITMAP_FLAG));
            int[] pixels = new int[W * H];
            out.getPixels(pixels, 0, W, 0, 0, W, H);
            return pixels;
        }

        int[] src = new int[sw * sh];
        working.getPixels(src, 0, sw, 0, 0, sw, sh);
        int[] out = new int[W * H];
        Arrays.fill(out, 0xffffffff);
        for (int y = 0; y < H; y++) {
            double top = ccy * sh + (y - H / 2.0) / s, bottom = ccy * sh + (y + 1 - H / 2.0) / s;
            if (bottom <= 0 || top >= sh) continue;
            top = Math.max(0, top);
            bottom = Math.min(sh, bottom);
            int firstRow = (int) Math.floor(top), lastRow = (int) Math.ceil(bottom);
            for (int x = 0; x < W; x++) {
                double left = ccx * sw + (x - W / 2.0) / s, right = ccx * sw + (x + 1 - W / 2.0) / s;
                if (right <= 0 || left >= sw) continue;
                left = Math.max(0, left);
                right = Math.min(sw, right);
                int firstColumn = (int) Math.floor(left), lastColumn = (int) Math.ceil(right);
                double sumRed = 0, sumGreen = 0, sumBlue = 0, weight = 0;
                for (int sy = firstRow; sy < lastRow; sy++) {
                    double overlapY = Math.min(bottom, sy + 1) - Math.max(top, sy);
                    if (overlapY <= 0) continue;
                    int syBase = sy * sw;
                    for (int sx = firstColumn; sx < lastColumn; sx++) {
                        double overlapX = Math.min(right, sx + 1) - Math.max(left, sx);
                        if (overlapX <= 0) continue;
                        double area = overlapX * overlapY;
                        int pixel = src[syBase + sx];
                        double alpha = ((pixel >>> 24) / 255.0) * area, blank = area - alpha;
                        sumRed += (((pixel >>> 16) & 255) * alpha + 255 * blank);
                        sumGreen += (((pixel >>> 8) & 255) * alpha + 255 * blank);
                        sumBlue += ((pixel & 255) * alpha + 255 * blank);
                        weight += area;
                    }
                }
                if (weight <= 0) continue;
                out[y * W + x] = 0xff000000 | ((int) Math.round(sumRed / weight) << 16)
                        | ((int) Math.round(sumGreen / weight) << 8) | (int) Math.round(sumBlue / weight);
            }
        }
        return out;
    }

    public static Prepared prepare(int[] pixels, String panelType, ReinkRaster.Params params) {
        if (pixels == null || pixels.length != PanelProtocol.WIDTH * PanelProtocol.HEIGHT)
            throw new IllegalArgumentException("像素尺寸错误");
        byte[] codes = ReinkRaster.quantize(pixels, PanelProtocol.WIDTH, PanelProtocol.HEIGHT, params);
        PanelType type = panelType == null || panelType.isEmpty() ? PanelType.A1 : PanelType.parse(panelType);
        byte[] packed = type.pack(codes);
        int[] idealPixels = type.preview(packed);
        Bitmap image = Bitmap.createBitmap(idealPixels, PanelProtocol.WIDTH,
                PanelProtocol.HEIGHT, Bitmap.Config.ARGB_8888);
        int[] realPixels = simulateReal(idealPixels, PanelProtocol.WIDTH, PanelProtocol.HEIGHT);
        Bitmap physical = Bitmap.createBitmap(realPixels, PanelProtocol.WIDTH,
                PanelProtocol.HEIGHT, Bitmap.Config.ARGB_8888);
        int percent = density(codes);
        String settings = ReinkRaster.MODES[params.mode] + " · 非白占比 " + percent + "% · 屏型 " + type;
        return new Prepared(image, physical, packed, settings, panelType, percent);
    }

    /** 非白占比（%）：黑/黄/红都算要翻转、要上电的像素，只有纯白不计。 */
    static int density(byte[] codes) {
        int lit = 0;
        for (byte code : codes) if ((code & 3) != 1) lit++;
        return Math.round(100f * lit / codes.length);
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
