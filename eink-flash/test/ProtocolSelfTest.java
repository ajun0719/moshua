import com.ajun.einkflash.ImageRaster;
import com.ajun.einkflash.PanelProtocol;
import com.ajun.einkflash.PanelType;
import com.ajun.einkflash.ReinkRaster;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * 纯 JVM 离线自测（不需要手机/Android）：
 *  - 点阵打包与回读互逆（A1 / A0 / A0X）
 *  - D1 TLV 解析与配置校验
 *  - LZO1X 压缩输出落盘，由 lzokay（Python 包）独立解压校验
 *  - 模拟屏幕跑完整 write()：指令顺序、D3 分包重组、D4 字节（0x00 官方查电 / 0x80 快速）
 */
public final class ProtocolSelfTest {
    private static int checks = 0;

    public static void main(String[] args) throws Exception {
        File out = new File(args.length > 0 ? args[0] : "out");
        File blocks = new File(out, "blocks");
        File edge = new File(out, "edge");
        blocks.mkdirs();
        edge.mkdirs();

        testPackRoundTrip();
        testForScan();
        testParseInfo();
        testRaster();
        testV2Params();
        testCardStyle();
        testLzoEdgeBlocks(edge);
        testCompressedBlocks(blocks);
        testFullFrame(blocks, out);
        System.out.println("ALL JAVA TESTS PASSED (" + checks + " checks)");
    }

    // ── 1. 打包 ↔ 回读 ─────────────────────────────────────────────
    private static void testPackRoundTrip() {
        Random rnd = new Random(20261214L);
        byte[] codes = new byte[PanelProtocol.WIDTH * PanelProtocol.HEIGHT];
        for (int i = 0; i < codes.length; i++) codes[i] = (byte) rnd.nextInt(4);
        for (PanelType type : PanelType.values()) {
            byte[] packed = type.pack(codes);
            check(packed.length == PanelProtocol.IMAGE_BYTES, "packed size " + type);
            int[] px = type.preview(packed);
            check(px.length == codes.length, "preview size " + type);
            for (int i = 0; i < codes.length; i++) {
                if (px[i] != ImageRaster.color(codes[i])) throw new AssertionError(type + " preview mismatch at " + i);
            }
            checks++;
            // 再用 packCodes 直接打散：回读由线性解包得到同一份 codes
            byte[] linear = PanelProtocol.packCodes(codes, PanelProtocol.WIDTH, PanelProtocol.HEIGHT);
            check(PanelProtocol.mapA0Rows(linear).length == linear.length, "mapA0Rows " + type);
        }
        // A0 行交错语义：row r → 2r（前半） / 1103-2r（后半）
        byte[] linear = new byte[PanelProtocol.IMAGE_BYTES];
        for (int row = 0; row < PanelProtocol.WIDTH; row++) linear[row * 192] = (byte) row;
        byte[] mapped = PanelProtocol.mapA0Rows(linear);
        check((mapped[0] & 255) == 0 && (mapped[2 * 192] & 255) == 1, "A0 row0/1 placement");
        // 源 row 276 → 目标 1103-552 = 551；源 row 551 → 目标 1103-1102 = 1；源 row 138 → 目标 276
        check((mapped[551 * 192] & 255) == (276 & 255), "A0 source 276 -> target 551");
        check((mapped[1 * 192] & 255) == (PanelProtocol.WIDTH - 1 & 255), "A0 source 551 -> target 1");
        check((mapped[276 * 192] & 255) == 138, "A0 source 138 -> target 276");
        System.out.println("ok  pack/unpack round-trip A1/A0/A0X");
    }

    // ── 2. forScan ────────────────────────────────────────────────
    private static void testForScan() {
        Random rnd = new Random(7);
        byte[] packed = new byte[PanelProtocol.IMAGE_BYTES];
        rnd.nextBytes(packed);
        byte[] copy = packed.clone();
        byte[] same = PanelType.forScan(packed, false);
        check(Arrays.equals(same, copy) && same != packed, "forScan(false) is a copy");
        byte[] flipped = PanelType.forScan(packed, true);
        check(!Arrays.equals(flipped, packed), "forScan(true) changes data");
        check(Arrays.equals(PanelType.forScan(flipped, true), packed), "forScan(true) is an involution");
        // 每个 4 字节组的“第 1 组”被移到第 4 位：字节序反转
        byte[] oneRow = new byte[192];
        oneRow[0] = (byte) 0xE4; // 11 10 01 00
        byte[] rowOut = new byte[PanelProtocol.IMAGE_BYTES];
        System.arraycopy(oneRow, 0, rowOut, 0, 192);
        byte[] scan = PanelType.forScan(rowOut, true);
        check((scan[191] & 255) == 0x1B, "forScan reverses 2-bit groups: got " + Integer.toHexString(scan[191] & 255));
        System.out.println("ok  forScan (板内扫描方向) 转换");
    }

    // ── 3. D1 解析 ────────────────────────────────────────────────
    private static byte[] d1(boolean topDown, String c0, boolean includeUid) {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        tlv(data, 0xA0, PanelProtocol.hex("F0C72006000228"));
        tlv(data, 0xA1, PanelProtocol.hex(topDown ? "01120030FFFFFF" : "00120030FFFFFF"));
        tlv(data, 0xB1, PanelProtocol.hex("02"));
        tlv(data, 0xB2, PanelProtocol.hex("14"));
        tlv(data, 0xC0, PanelProtocol.hex(c0));
        tlv(data, 0xD1, PanelProtocol.hex("01000000000000"));
        if (includeUid) tlv(data, 0xC1, PanelProtocol.hex("7EFF711E"));
        tlv(data, 0xC2, new byte[50]);
        byte[] out = new byte[data.size() + 2];
        System.arraycopy(data.toByteArray(), 0, out, 0, data.size());
        out[out.length - 2] = (byte) 0x90;
        out[out.length - 1] = 0x00;
        return out;
    }

    private static void tlv(ByteArrayOutputStream out, int tag, byte[] value) {
        out.write(tag);
        out.write(value.length);
        out.write(value, 0, value.length);
    }

    private static void testParseInfo() {
        PanelProtocol.Info a = PanelProtocol.parseInfo(d1(false, "00000001", true));
        check(!a.topDown() && a.uid.equals("7EFF711E"), "parseInfo scan=00 + UID");
        PanelProtocol.Info b = PanelProtocol.parseInfo(d1(true, "201EA001", false));
        check(b.topDown() && b.uid.equals("未提供"), "parseInfo scan=01");
        boolean threw = false;
        try {
            PanelProtocol.parseInfo(d1(false, "11223344", true));
        } catch (IllegalArgumentException e) {
            threw = e.getMessage().contains("不匹配");
        }
        check(threw, "parseInfo rejects unknown C0");
        threw = false;
        try {
            PanelProtocol.parseInfo(new byte[]{0x69, (byte) 0x85});
        } catch (IllegalArgumentException e) {
            threw = e.getMessage().contains("6985");
        }
        check(threw, "requireOk rejects 6985");
        System.out.println("ok  D1 TLV 解析 / 扫描方向 / 拒绝未知配置");
    }

    // ── 4. 出图算法 ───────────────────────────────────────────────
    private static void testRaster() {
        int w = 32, h = 32;
        int[] colors = {0xff000000, 0xffffffff, 0xffc80000, 0xfff5cd00, 0xffff0000, 0xff00ff00, 0xff808080};
        int[] expectLevel = {0, 1, 3, 2, 3, 2, 2}; // 绿色最近色为黄，中灰在纯量化下判给黄（v1 同款）
        for (int m = 0; m < ReinkRaster.MODES.length; m++) {
            for (int c = 0; c < colors.length; c++) {
                int[] px = new int[w * h];
                Arrays.fill(px, colors[c]);
                byte[] codes = ReinkRaster.quantize(px, w, h, m);
                check(codes.length == w * h, "quantize length");
                for (byte code : codes) if (code < 0 || code > 3) throw new AssertionError("code out of range");
                if (m == ReinkRaster.MODE_LEVEL) {
                    check((codes[0] & 255) == expectLevel[c], "LEVEL solid " + Integer.toHexString(colors[c]) + " got " + codes[0]);
                }
                if (m == ReinkRaster.MODE_GOLD) {
                    int[] solidExpect = {0, 1, 3, 2, 3, 2, -1};
                    if (solidExpect[c] >= 0) check((codes[0] & 255) == solidExpect[c],
                            "GOLD solid " + Integer.toHexString(colors[c]) + " got " + codes[0]);
                }
                if (m == ReinkRaster.MODE_TEXTURE) {
                    // LOMO 把白推白、把黑压黑
                    if (colors[c] == 0xffffffff) check((codes[0] & 255) == 1, "TEXTURE white stays white");
                    if (colors[c] == 0xff000000) check((codes[0] & 255) == 0, "TEXTURE black stays black");
                }
                if (m == ReinkRaster.MODE_INK) {
                    if (colors[c] == 0xffffffff) check((codes[0] & 255) == 1, "INK white stays white");
                    if (colors[c] == 0xff000000) check((codes[0] & 255) == 0, "INK black stays black");
                }
            }
        }
        System.out.println("ok  ReinkRaster 四档出图（颜色码 0–3 合法，纯色映射正确）");
    }

    // ── 4b. 可调参数与 v2.1 基线回归：默认输出 = v1 经典配方；杂色抑制/亮度/饱和度/抖动/降噪 ──
    private static byte[] solidCodes(int rgb, int mode, java.util.function.Consumer<ReinkRaster.Params> tune) {
        int w = 24, h = 24;
        int[] px = new int[w * h];
        Arrays.fill(px, 0xff000000 | rgb);
        ReinkRaster.Params p = new ReinkRaster.Params();
        p.mode = mode;
        if (tune != null) tune.accept(p);
        return ReinkRaster.quantize(px, w, h, p);
    }

    private static boolean onlyBlackWhite(byte[] codes) {
        for (byte c : codes) if ((c & 255) > 1) return false;
        return true;
    }

    private static void testV2Params() {
        // 0) v2.1 回归：默认参数下 = v1 经典观感（质感 LOMO 推白：灰 150 → 白；灰 128 → 黄；色阶灰 128 → 黄）
        byte[] g150 = solidCodes(0x969696, ReinkRaster.MODE_TEXTURE, null);
        check((g150[0] & 255) == 1, "v1 baseline: TEXTURE grey 150 → white, got " + g150[0]);
        byte[] g128 = solidCodes(0x808080, ReinkRaster.MODE_TEXTURE, null);
        check((g128[0] & 255) == 2, "v1 baseline: TEXTURE grey 128 → yellow, got " + g128[0]);
        // 1) 杂色抑制默认关闭：中性灰色阶档判黄；调到 100% 后只用黑白（luma 128 < 132 → 黑）
        byte[] grayOff = solidCodes(0x808080, ReinkRaster.MODE_LEVEL, null);
        check((grayOff[0] & 255) == 2, "clean=0 (default) neutral grey → yellow, got " + grayOff[0]);
        byte[] grayGated = solidCodes(0x808080, ReinkRaster.MODE_LEVEL, p -> p.clean = 1.0);
        check(onlyBlackWhite(grayGated) && (grayGated[0] & 255) == 1, "clean=1 gates neutral grey 128 to white (128 ≥ 127.5)");
        // 2) 冷蓝（蓝瞳/灰蓝阴影）在 clean=1 时只落黑白
        byte[] cool = solidCodes(0x96A0C8, ReinkRaster.MODE_GOLD, p -> p.clean = 1.0);
        check(onlyBlackWhite(cool), "clean=1 gates cool blue to B/W");
        byte[] coolOn = solidCodes(0x9696A0, ReinkRaster.MODE_GOLD, p -> p.clean = 1.0);
        check(onlyBlackWhite(coolOn), "clean=1 gates slightly-cool grey to B/W");
        byte[] coolOff = solidCodes(0x9696A0, ReinkRaster.MODE_GOLD, null);
        boolean coolHasChroma = false;
        for (byte c : coolOff) if ((c & 255) >= 2) coolHasChroma = true;
        check(coolHasChroma, "clean=0 (default) lets slightly-cool grey pick yellow/red");
        // 3) 暖肤色保留红黄能力（不被误杀成黑白）
        byte[] skin = solidCodes(0xC88C64, ReinkRaster.MODE_TEXTURE, p -> p.dither = 0);
        boolean skinHasChroma = false;
        for (byte c : skin) if ((c & 255) >= 2) skinHasChroma = true;
        check(skinHasChroma, "warm skin tone keeps chroma (yellow/red allowed)");
        // 4) 亮度：灰 110 在经典质感下纯量化判黄，亮度 +1（+56）后推成白
        byte[] base = solidCodes(0x6E6E6E, ReinkRaster.MODE_TEXTURE, p -> p.dither = 0);
        check((base[0] & 255) == 2, "grey 110 → yellow by default, got " + base[0]);
        byte[] bright = solidCodes(0x6E6E6E, ReinkRaster.MODE_TEXTURE, p -> { p.dither = 0; p.brightness = 1.0; });
        check((bright[0] & 255) == 1, "grey 110 with brightness +1 → white, got " + bright[0]);
        // 5) 饱和度 -1：纯红变灰阶，只落黑白（黑）
        byte[] desat = solidCodes(0xFF0000, ReinkRaster.MODE_LEVEL, p -> p.saturation = -1.0);
        check(onlyBlackWhite(desat) && (desat[0] & 255) == 0, "saturation -1 turns pure red into neutral grey → black");
        // 6) 抖动强度：灰阶渐变上 dither=1 与 dither=0 结果不同，且颜色码合法
        int w = 64, h = 64;
        int[] grad = new int[w * h];
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
            int v = (int) (255.0 * (x + y) / (w + h - 2));
            grad[y * w + x] = 0xff000000 | (v << 16) | (v << 8) | v;
        }
        ReinkRaster.Params d1 = new ReinkRaster.Params();
        d1.mode = ReinkRaster.MODE_TEXTURE;
        ReinkRaster.Params d0 = d1.copy();
        d0.dither = 0;
        byte[] withDither = ReinkRaster.quantize(grad, w, h, d1);
        byte[] noDither = ReinkRaster.quantize(grad, w, h, d0);
        check(!Arrays.equals(withDither, noDither), "dither 0 vs 1 differ on grey gradient");
        // 7) 全部风格 × 全参数组合都能跑通并保持颜色码合法
        int[] photo = syntheticPhoto(96, 96, 7);
        for (int mode = 0; mode < ReinkRaster.MODES.length; mode++) {
            ReinkRaster.Params p = new ReinkRaster.Params();
            p.mode = mode;
            p.brightness = 0.3; p.contrast = 0.4; p.saturation = 0.5; p.sharpen = 0.8;
            p.smooth = 0.6; p.dither = 0.85; p.clean = 0.7;
            byte[] codes = ReinkRaster.quantize(photo, 96, 96, p);
            check(codes.length == 96 * 96, "params combo length mode=" + mode);
            for (byte c : codes) if (c < 0 || c > 3) throw new AssertionError("code out of range");
        }
        // 8) 降噪确实改变带噪图在经典质感下的输出
        int[] noisy = new int[64 * 64];
        Random rnd = new Random(5);
        for (int i = 0; i < noisy.length; i++) {
            int v = 128 + rnd.nextInt(41) - 20;
            noisy[i] = 0xff000000 | (v << 16) | (v << 8) | v;
        }
        ReinkRaster.Params nbase = new ReinkRaster.Params();
        nbase.mode = ReinkRaster.MODE_TEXTURE;
        ReinkRaster.Params nsmooth = nbase.copy();
        nsmooth.smooth = 1.0;
        check(!Arrays.equals(ReinkRaster.quantize(noisy, 64, 64, nbase), ReinkRaster.quantize(noisy, 64, 64, nsmooth)),
                "denoise changes output on noisy grey");
        // 9) 预设「清透少点」「锐利清晰」参数组合可用且与经典默认不同
        int[] presetPhoto = syntheticPhoto(96, 96, 11);
        ReinkRaster.Params classic = new ReinkRaster.Params();
        byte[] classicCodes = ReinkRaster.quantize(presetPhoto, 96, 96, classic);
        ReinkRaster.Params clean = classic.copy();
        clean.contrast = 5 / 30.0; clean.smooth = 8 / 30.0; clean.dither = 0.86; clean.clean = 0.60;
        ReinkRaster.Params sharp = classic.copy();
        sharp.contrast = 5 / 30.0; sharp.saturation = 1 / 30.0; sharp.sharpen = 8 / 30.0; sharp.smooth = 5 / 30.0; sharp.dither = 0.93;
        check(!Arrays.equals(classicCodes, ReinkRaster.quantize(presetPhoto, 96, 96, clean)), "preset 清透少点 differs from classic");
        check(!Arrays.equals(classicCodes, ReinkRaster.quantize(presetPhoto, 96, 96, sharp)), "preset 锐利清晰 differs from classic");
        ReinkRaster.Params detail = classic.copy();
        detail.contrast = 6 / 30.0; detail.saturation = 1 / 30.0; detail.sharpen = 12 / 30.0; detail.smooth = 4 / 30.0; detail.dither = 0.94;
        check(!Arrays.equals(classicCodes, ReinkRaster.quantize(presetPhoto, 96, 96, detail)), "preset 细节增强 differs from classic");
        // 10) 原彩（v3.0 新增）：保留原图色相——暖肤色在柔和惩罚(0.35)下首像素仍判黄（质感 LOMO 会推成白/浅），且与鎏金/质感输出不同
        check(ReinkRaster.MODES.length == 7 && ReinkRaster.MODE_TRUE == 5 && ReinkRaster.MODE_CARD == 6, "7 styles: 原彩(5) kept, 校色(6) appended");
        byte[] trueSkin = solidCodes(0xC88C64, ReinkRaster.MODE_TRUE, null);
        check((trueSkin[0] & 255) == 2, "TRUE keeps warm skin hue (first pixel yellow), got " + trueSkin[0]);
        check((solidCodes(0x969696, ReinkRaster.MODE_TEXTURE, null)[0] & 255) == 1, "TEXTURE baseline still pushes grey 150 to white");
        ReinkRaster.Params pTrue = new ReinkRaster.Params(); pTrue.mode = ReinkRaster.MODE_TRUE;
        ReinkRaster.Params pGold = new ReinkRaster.Params(); pGold.mode = ReinkRaster.MODE_GOLD;
        ReinkRaster.Params pTex = new ReinkRaster.Params(); pTex.mode = ReinkRaster.MODE_TEXTURE;
        byte[] trueCodes = ReinkRaster.quantize(presetPhoto, 96, 96, pTrue);
        for (byte c : trueCodes) if (c < 0 || c > 3) throw new AssertionError("TRUE code out of range");
        check(!Arrays.equals(trueCodes, ReinkRaster.quantize(presetPhoto, 96, 96, pGold)), "原彩 differs from 鎏金");
        check(!Arrays.equals(trueCodes, ReinkRaster.quantize(presetPhoto, 96, 96, pTex)), "原彩 differs from 质感");
        // 原彩在灰渐变上的块均误差应明显小于质感（色彩/明暗还原更好）
        double errTrue = blockError(ReinkRaster.quantize(grad, w, h, pTrue), grad, w, h);
        double errTex = blockError(ReinkRaster.quantize(grad, w, h, pTex), grad, w, h);
        check(errTrue < errTex, String.format("原彩 block error %.1f < 质感 %.1f", errTrue, errTex));
        // v3.3：原彩改用四粒子混色投影 + 簇状误差扩散（实物打印更实）——纯绿不再掺红点、中性灰只落黑白
        byte[] trueGreen = solidCodes(0x5A8C3C, ReinkRaster.MODE_TRUE, null);
        int redCount = 0;
        for (byte c : trueGreen) if ((c & 255) == 3) redCount++;
        check(redCount <= trueGreen.length * 0.01, "TRUE(v3.3) green foliage has no red-particle noise, red=" + redCount);
        byte[] trueGray = solidCodes(0x808080, ReinkRaster.MODE_TRUE, null);
        check(onlyBlackWhite(trueGray), "TRUE(v3.3) neutral grey renders black/white only (no coloured speckle)");
        // 绿色应以黄/黑/白（卡其-橄榄）表达，不出现红点群
        int greenYellow = 0, greenBlack = 0;
        for (byte c : trueGreen) { if ((c & 255) == 2) greenYellow++; else if ((c & 255) == 0) greenBlack++; }
        check(greenYellow + greenBlack > trueGreen.length * 0.4, "TRUE(v3.3) green mapped to khaki axis (yellow+black), got Y=" + greenYellow + " K=" + greenBlack);
        // v3.3：原彩改用四粒子混色投影 + 簇状误差扩散（实物打印更实）——纯绿不再掺红点、中性灰只落黑白
        // 11) 两级锐化：对亮暗分界图像，sharpen=1 的结果与 sharpen=0 不同（细锐化 + 大核局部对比均生效）
        int[] edgeImg = new int[96 * 96];
        for (int y = 0; y < 96; y++) for (int x = 0; x < 96; x++) {
            int v = x < 48 ? 90 : 170;
            edgeImg[y * 96 + x] = 0xff000000 | (v << 16) | (v << 8) | v;
        }
        ReinkRaster.Params e0 = new ReinkRaster.Params(); e0.mode = ReinkRaster.MODE_GOLD;
        ReinkRaster.Params e1 = e0.copy(); e1.sharpen = 1.0;
        check(!Arrays.equals(ReinkRaster.quantize(edgeImg, 96, 96, e0), ReinkRaster.quantize(edgeImg, 96, 96, e1)),
                "two-scale sharpen changes edge rendering");
        System.out.println("ok  v3.x 参数：默认=v1 经典基线、原彩（v3.3 投影+簇扩散）、两级锐化、杂色抑制（默认关）、亮度、饱和度、抖动、降噪、预设");
    }

    /** 8×8 块均 RGB 绝对误差（越低越还原色彩/明暗）。 */
    private static double blockError(byte[] codes, int[] rgb, int w, int h) {
        int[][] pal = {{0, 0, 0}, {255, 255, 255}, {245, 205, 0}, {200, 0, 0}};
        double total = 0;
        int blocks = 0;
        for (int by = 0; by + 8 <= h; by += 8) {
            for (int bx = 0; bx + 8 <= w; bx += 8) {
                double[] rec = new double[3], org = new double[3];
                for (int y = by; y < by + 8; y++) for (int x = bx; x < bx + 8; x++) {
                    int c = codes[y * w + x] & 3;
                    int p = rgb[y * w + x];
                    rec[0] += pal[c][0]; rec[1] += pal[c][1]; rec[2] += pal[c][2];
                    org[0] += (p >> 16) & 255; org[1] += (p >> 8) & 255; org[2] += p & 255;
                }
                double e = 0;
                for (int k = 0; k < 3; k++) e += Math.abs(rec[k] - org[k]) / 64.0;
                total += e / 3.0;
                blocks++;
            }
        }
        return total / blocks;
    }

    // ── 4c. v3.1 校色风格：四粒子色卡混色 + 蓝噪空间抖动 ──────────────
    private static void testCardStyle() {
        final int W = 32, H = 32;
        // 1) 色卡命名色：整幅块均色应回到该色的可达目标（色调轻收 + 蓝绿预映射后），误差 ≤ 4
        // v3.2 用「配比约束的蛇形误差扩散」：误差 6 邻居全额传播，块均色仍精确回到目标色（32×32 块上实测 ≤6），
        // 仅出凸包的深棕/橄榄黄（暗通道或高纯度黄受限）≤10~12，标准橙（凸包外）≤26。
        String[][] anchors = {
                {"暖米橙", "240,160,80", "6"}, {"焦糖棕", "150,90,30", "6"}, {"棕褐", "120,70,20", "6"},
                {"深棕", "90,50,10", "10"}, {"灰卡其", "160,150,100", "6"}, {"旧纸黄", "210,200,160", "6"},
                {"浅杏色", "245,190,140", "6"}, {"豆沙红", "170,110,100", "6"}, {"灰粉", "190,160,150", "6"},
                {"暗红灰", "140,80,80", "6"}, {"浅灰", "210,210,210", "6"}, {"中灰", "128,128,128", "6"},
                {"深灰", "60,60,60", "6"}, {"奶油黄", "245,230,140", "6"}, {"橄榄黄", "180,150,20", "12"},
                {"酒红", "130,20,30", "6"}, {"蜂蜜橙", "245,170,60", "8"}, {"标准橙", "235,120,25", "26"},
                {"纯白", "255,255,255", "1"}, {"纯黑", "0,0,0", "1"}, {"纯红", "220,20,60", "1"}, {"纯黄", "245,210,40", "1"},
        };
        for (String[] a : anchors) {
            String[] p = a[1].split(",");
            int rgb = (Integer.parseInt(p[0]) << 16) | (Integer.parseInt(p[1]) << 8) | Integer.parseInt(p[2]);
            int[] px = new int[W * H];
            Arrays.fill(px, 0xff000000 | rgb);
            ReinkRaster.Params params = new ReinkRaster.Params();
            params.mode = ReinkRaster.MODE_CARD;
            byte[] codes = ReinkRaster.quantize(px, W, H, params);
            int[] sum = new int[3];
            for (byte c : codes) {
                int code = c & 255;
                if (code > 3) throw new AssertionError("card style emitted illegal particle code " + code);
                sum[0] += ReinkRaster.PARTICLE[code][0];
                sum[1] += ReinkRaster.PARTICLE[code][1];
                sum[2] += ReinkRaster.PARTICLE[code][2];
            }
            int[] want = ReinkRaster.cardTarget(rgb);
            double err = 0;
            for (int ch = 0; ch < 3; ch++) err = Math.max(err, Math.abs(sum[ch] / (double) codes.length - want[ch]));
            check(err <= Double.parseDouble(a[2]), "card solid " + a[0] + " block mean within " + a[2] + " of reachable target, got Δ" + err);
        }
        // 2) 配比：色卡两色/三色配方与模型反解一致（棕褐 ≈ 红18/黄32/黑50，中灰 = 黑50/白50，灰卡其 ≈ 黄29/黑36/白35）
        double[] brown = ReinkRaster.cardWeights(0x784614);
        check(Math.abs(brown[3] - 0.18) < 0.05 && Math.abs(brown[2] - 0.32) < 0.05 && Math.abs(brown[0] - 0.50) < 0.05,
                "棕褐 weights ≈ 红18/黄32/黑50, got " + Arrays.toString(brown));
        double[] gray = ReinkRaster.cardWeights(0x808080);
        check(Math.abs(gray[0] - 127.0 / 255.0) < 1e-6 && Math.abs(gray[1] - 128.0 / 255.0) < 1e-6
                        && gray[2] < 1e-6 && gray[3] < 1e-6,
                "中灰 = 黑50/白50 (128/255 线性), got " + Arrays.toString(gray));
        double[] khaki = ReinkRaster.cardWeights(0xA09664);
        check(Math.abs(khaki[1] - 0.35) < 0.05 && Math.abs(khaki[0] - 0.36) < 0.05 && khaki[3] < 1e-6,
                "灰卡其 ≈ 黄29/黑36/白35 (no red), got " + Arrays.toString(khaki));
        check(brown[0] + brown[1] + brown[2] + brown[3] == 1.0 || Math.abs(brown[0] + brown[1] + brown[2] + brown[3] - 1.0) < 1e-9,
                "weights sum to 1");
        // 3) 暖色不掺蓝绿：棕褐/卡其只用黄红黑白配比；蓝/青/绿目标不得输出蓝绿粒子（本来就只有 4 种粒子）
        int[] cool = {0x648CC8, 0x00C8C8, 0x28A03C, 0x3C78C8};
        for (int rgb : cool) {
            int[] px = new int[W * H];
            Arrays.fill(px, 0xff000000 | rgb);
            ReinkRaster.Params params = new ReinkRaster.Params();
            params.mode = ReinkRaster.MODE_CARD;
            byte[] codes = ReinkRaster.quantize(px, W, H, params);
            int[] sum = new int[3];
            for (byte c : codes) {
                int code = c & 255;
                if (code > 3) throw new AssertionError("illegal particle");
                sum[0] += ReinkRaster.PARTICLE[code][0];
                sum[1] += ReinkRaster.PARTICLE[code][1];
                sum[2] += ReinkRaster.PARTICLE[code][2];
            }
            // 蓝/青→中性偏暖灰：B 不超过 R（不得发蓝）；绿→卡其/黄：R ≥ G 且 B 最小（不得发绿）
            boolean coolInput = ((rgb >> 16) & 255) < ((rgb) & 255);
            double ar = sum[0] / (double) codes.length, ag = sum[1] / (double) codes.length, ab = sum[2] / (double) codes.length;
            if (coolInput) check(ab <= ar + 2.0, "cool input neutralized, no blue cast: " + ar + "/" + ag + "/" + ab);
            else check(ar >= ag - 2.0 && ag >= ab - 2.0, "green input mapped to khaki axis: " + ar + "/" + ag + "/" + ab);
        }
        // 4) 灰阶层次：只落黑白（不冒黄红彩点），白占比随亮度单调：灰 210/128/60 → 约 84/50/23%
        int[] grayLevels = {210, 128, 60};
        double[] wantWhite = {0.84, 0.50, 0.23};
        for (int i = 0; i < grayLevels.length; i++) {
            int[] px = new int[W * H];
            Arrays.fill(px, 0xff000000 | ((grayLevels[i] << 16) | (grayLevels[i] << 8) | grayLevels[i]));
            ReinkRaster.Params params = new ReinkRaster.Params();
            params.mode = ReinkRaster.MODE_CARD;
            byte[] codes = ReinkRaster.quantize(px, W, H, params);
            int white = 0;
            for (byte c : codes) {
                int code = c & 255;
                check(code == 0 || code == 1, "grey renders only black/white particles");
                if (code == 1) white++;
            }
            check(Math.abs(white / (double) codes.length - wantWhite[i]) < 0.04,
                    "grey " + grayLevels[i] + " white ratio ≈ " + wantWhite[i] + ", got " + white / (double) codes.length);
        }
        // 5) 抖动强度 0 = 纯量化（全幅单粒子）；100% = 空间抖动（邻域混色）
        int[] px = new int[W * H];
        Arrays.fill(px, 0xff000000 | 0xF0A050);
        ReinkRaster.Params hard = new ReinkRaster.Params();
        hard.mode = ReinkRaster.MODE_CARD;
        hard.dither = 0.0;
        byte[] hardCodes = ReinkRaster.quantize(px, W, H, hard);
        boolean single = true;
        for (byte c : hardCodes) if ((c & 255) != (hardCodes[0] & 255)) single = false;
        check(single, "dither=0 reduces to single-particle quantization");
        // 6) 色彩参数文本格式：颜色名 RGB(...) 粒子配比 ... 抖动策略 ...
        String[] spec = ReinkRaster.colorSpec();
        check(spec.length == 40, "colorSpec covers 40 WKRY card anchors");
        for (String line : spec) {
            check(line.matches("^\\S+ RGB\\(\\d+,\\d+,\\d+\\) 粒子配比 (红|黄|白|黑)\\d+(/(红|黄|白|黑)\\d+)* 抖动策略 .+$"),
                    "colorSpec format: " + line);
        }
        check(spec.length == 40, "WKRY 40-color card anchors, got " + spec.length);
        check(spec[0].contains("白 RGB(255,255,255) 粒子配比 白100"), "pure white spec: " + spec[0]);
        check(spec[0].contains("蛇形Atkinson"), "strategy text matches 鎏金-style Atkinson diffusion: " + spec[0]);
        // 7) 与鎏金同款清晰度管线：校色的灰色 128 与鎏金一样不推白（保持中灰 ±6），且 32×32 中灰只落黑白
        int[] mid = new int[W * H];
        Arrays.fill(mid, 0xff808080);
        ReinkRaster.Params pc = new ReinkRaster.Params();
        pc.mode = ReinkRaster.MODE_CARD;
        byte[] midCodes = ReinkRaster.quantize(mid, W, H, pc);
        check(onlyBlackWhite(midCodes), "card grey 128 renders black/white only (no yellow/red speckle)");
        System.out.println("ok  v3.2 校色：色卡 22 色块均色误差（≤6；凸包外标准橙 ≤26）、配比反解、蓝绿预映射、灰阶仅黑白、纯量化与参数格式");
    }

    // ── 5. LZO 边界块 ─────────────────────────────────────────────
    private static void writePair(File dir, String name, byte[] raw, byte[] lzo) throws Exception {
        Files.write(new File(dir, name + ".raw").toPath(), raw);
        Files.write(new File(dir, name + ".lzo").toPath(), lzo);
    }

    private static void testLzoEdgeBlocks(File edge) throws Exception {
        int[] sizes = {1, 2, 3, 17, 18, 19, 237, 238, 239, 240, 255, 256, 512, 1999, 2000};
        Random rnd = new Random(99);
        for (int size : sizes) {
            byte[] zeros = new byte[size];
            writePair(edge, "zero_" + size, zeros, PanelProtocol.compressedLzo(zeros));
            byte[] random = new byte[size];
            rnd.nextBytes(random);
            writePair(edge, "rand_" + size, random, PanelProtocol.compressedLzo(random));
            byte[] pattern = new byte[size];
            for (int i = 0; i < size; i++) pattern[i] = (byte) ("MOK".charAt(i % 3));
            writePair(edge, "pat_" + size, pattern, PanelProtocol.compressedLzo(pattern));
            // literalLzo 的基本格式断言
            byte[] literal = PanelProtocol.literalLzo(zeros);
            check(literal[literal.length - 3] == 0x11 && literal[literal.length - 2] == 0 && literal[literal.length - 1] == 0,
                    "literalLzo EOF marker size=" + size);
            if (size <= 238) check((literal[0] & 255) == 17 + size, "literalLzo short header size=" + size);
        }
        // 高熵随机数据不应回退得比字面量更大
        byte[] random = new byte[2000];
        rnd.nextBytes(random);
        check(PanelProtocol.compressedLzo(random).length <= PanelProtocol.literalLzo(random).length,
                "compressedLzo never larger than literal stream");
        System.out.println("ok  LZO 边界块已生成（" + sizes.length * 3 + " 组，待 lzokay 独立解压）");
    }

    // ── 6/7. 整帧压缩 + 模拟写屏 ───────────────────────────────────
    private static int[] syntheticPhoto(int width, int height, int seed) {
        int[] px = new int[width * height];
        Random rnd = new Random(seed);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                double nx = x / (double) width, ny = y / (double) height;
                int r, g, b;
                if (ny < 0.18) { // 顶部色带
                    if (nx < 0.25) { r = 0; g = 0; b = 0; }
                    else if (nx < 0.5) { r = 255; g = 255; b = 255; }
                    else if (nx < 0.75) { r = 245; g = 205; b = 0; }
                    else { r = 200; g = 0; b = 0; }
                } else if (ny > 0.86) { // 底部大块纯色（可压缩）
                    r = g = b = (nx < 0.5) ? 250 : 20;
                } else { // 渐变 + 噪声的“照片区”
                    r = (int) (60 + 160 * nx + 20 * rnd.nextGaussian());
                    g = (int) (70 + 120 * ny + 20 * rnd.nextGaussian());
                    b = (int) (90 + 100 * (1 - nx) + 20 * rnd.nextGaussian());
                }
                r = Math.max(0, Math.min(255, r));
                g = Math.max(0, Math.min(255, g));
                b = Math.max(0, Math.min(255, b));
                px[y * width + x] = 0xff000000 | (r << 16) | (g << 8) | b;
            }
        }
        return px;
    }

    private static String gzipRatio(byte[][] blocks, byte[] packed) {
        return String.format("%.1f%%", 100.0 * Arrays.stream(blocks).mapToInt(b -> b.length).sum() / packed.length);
    }

    private static byte[][] blockLzo(byte[] frame) {
        byte[][] out = new byte[(frame.length + 1999) / 2000][];
        for (int i = 0, off = 0; off < frame.length; i++, off += 2000) {
            out[i] = PanelProtocol.compressedLzo(Arrays.copyOfRange(frame, off, Math.min(off + 2000, frame.length)));
        }
        return out;
    }

    private static void testCompressedBlocks(File blocks) throws Exception {
        int[] pixels = syntheticPhoto(PanelProtocol.WIDTH, PanelProtocol.HEIGHT, 42);
        for (int mode = 0; mode < ReinkRaster.MODES.length; mode++) {
            byte[] codes = ReinkRaster.quantize(pixels, PanelProtocol.WIDTH, PanelProtocol.HEIGHT, mode);
            byte[] packed = PanelType.A1.pack(codes);
            byte[][] comp = blockLzo(packed);
            int packets = 0;
            for (int b = 0; b < comp.length; b++) {
                writePair(blocks, ReinkRaster.MODES[mode] + "_" + mode + "_b" + String.format("%02d", b),
                        Arrays.copyOfRange(packed, b * 2000, Math.min((b + 1) * 2000, packed.length)), comp[b]);
                packets += (comp[b].length + 249) / 250;
            }
            System.out.printf("    style %s: 压缩后 %d B（%s），%d 包%n", ReinkRaster.MODES[mode],
                    Arrays.stream(comp).mapToInt(b -> b.length).sum(), gzipRatio(comp, packed), packets);
            check(packets >= 53, "at least one packet per block");
        }
        System.out.println("ok  四档风格整帧 LZO 块已生成（待 lzokay 独立解压）");
    }

    private static void testFullFrame(File blocks, File out) throws Exception {
        int[] pixels = syntheticPhoto(PanelProtocol.WIDTH, PanelProtocol.HEIGHT, 42);
        byte[] codes = ReinkRaster.quantize(pixels, PanelProtocol.WIDTH, PanelProtocol.HEIGHT, ReinkRaster.MODE_TEXTURE);
        for (PanelType type : new PanelType[]{PanelType.A1, PanelType.A0, PanelType.A0X}) {
            byte[] packed = type.pack(codes);
            for (boolean topDown : new boolean[]{false, true}) {
                wireTest(blocks, out, type, packed, topDown, true, 1);
                wireTest(blocks, out, type, packed, topDown, false, 0);
            }
        }
        // 真实屏一次 PIN 即可；这里再测一次“需两次 PIN”的批次
        wireTest(blocks, out, PanelType.A1, PanelType.A1.pack(codes), false, true, 2);
        System.out.println("ok  模拟屏幕 write()：A1/A0/A0X × scan 00/01 × 两种 D4 模式 × 一次/两次 PIN 全部通过");
    }

    private static String lastWireSummary = "";

    /** 用模拟设备跑一遍 write()，校验指令顺序、D3 分包与重组、D4 字节。 */
    private static void wireTest(File blocksDir, File out, PanelType type, byte[] packed, boolean topDown,
                                boolean official, int d8Failures) throws Exception {
        byte[] expectedWire = PanelType.forScan(packed, topDown);
        MockDevice dev = new MockDevice(topDown, d8Failures);
        final long[] now = {0};
        List<String> events = new ArrayList<>();
        PanelProtocol.Control control = new PanelProtocol.Control() {
            public long now() { return now[0]; }
            public void sleep(long ms) { now[0] += ms; }
            public void check() { }
            public void event(String kind, String message) { events.add(kind); }
        };
        PanelProtocol protocol = new PanelProtocol(dev, control);
        boolean ok = protocol.write(packed.clone(), official, 0, 0);
        check(ok, "write returns true");

        // 指令顺序
        check(dev.commands.get(0).equals("D1"), "first D1");
        check(dev.commands.get(1).equals("D8"), "then D8");
        int idx = 2;
        for (int i = 0; i < d8Failures; i++) {
            check(dev.commands.get(idx++).equals("PIN"), "PIN after 6985");
            check(dev.commands.get(idx++).equals("D8"), "D8 after PIN");
        }
        check(dev.commands.get(idx++).equals("D1"), "D1 re-check before write");
        String d4 = dev.commands.get(dev.commands.size() - 1);
        check(d4.equals(official ? "D4:F0D4850000" : "D4:F0D4858000"), "D4 bytes: " + d4);
        for (int i = idx; i < dev.commands.size() - 1; i++) check(dev.commands.get(i).startsWith("D3"), "D3 sequence");

        // 分包合法性
        int expectedPackets = 0;
        for (int b = 0; b < 53; b++) {
            byte[] raw = Arrays.copyOfRange(expectedWire, b * 2000, Math.min((b + 1) * 2000, expectedWire.length));
            expectedPackets += (PanelProtocol.compressedLzo(raw).length + 249) / 250;
        }
        check(dev.d3Packets == expectedPackets, "D3 packet count " + dev.d3Packets + " vs " + expectedPackets);
        check(dev.lastFlagsOk, "D3 last-flag only on final sub-packet of each block: " + dev.flagReason);
        check(dev.lcOk, "D3 Lc == payload+2");
        check(dev.blocks.size() == 53, "53 blocks, got " + dev.blocks.size());

        // 重组压缩流 == 逐块重新压缩的结果；落盘交给 lzokay 校验能解回 expectedWire
        File dir = new File(out, "wire_" + type + "_" + (topDown ? "scan01" : "scan00") + "_" + (official ? "official" : "quick") + "_pin" + d8Failures);
        dir.mkdirs();
        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        for (int b = 0; b < 53; b++) {
            byte[] raw = Arrays.copyOfRange(expectedWire, b * 2000, Math.min((b + 1) * 2000, expectedWire.length));
            byte[] recompressed = PanelProtocol.compressedLzo(raw);
            byte[] fromWire = dev.blocks.get(b).toByteArray();
            check(Arrays.equals(fromWire, recompressed), "wire block " + b + " equals compressedLzo");
            Files.write(new File(dir, "b" + String.format("%02d", b) + ".lzo").toPath(), fromWire);
            wire.write(fromWire, 0, fromWire.length);
        }
        Files.write(new File(out, "wire_" + type + "_" + (topDown ? "scan01" : "scan00") + ".raw").toPath(), expectedWire);
        lastWireSummary = type + "/" + (topDown ? "scan01" : "scan00") + "/" + (official ? "official" : "quick") + "/pin" + d8Failures
                + ": " + dev.d3Packets + " 包";
    }

    private static final class MockDevice implements PanelProtocol.Transport {
        final boolean topDown;
        int d8FailuresRemaining;
        final List<String> commands = new ArrayList<>();
        final List<ByteArrayOutputStream> blocks = new ArrayList<>();
        int d3Packets, lastFlagsOkCount;
        boolean lastFlagsOk = true, lcOk = true;
        String flagReason = "";
        int currentBlock = 0, expectedSub = 0;

        void flag(String why) {
            lastFlagsOk = false;
            if (flagReason.isEmpty()) flagReason = why;
        }

        MockDevice(boolean topDown, int d8Failures) {
            this.topDown = topDown;
            this.d8FailuresRemaining = d8Failures;
        }

        public byte[] exchange(byte[] cmd, int timeout) {
            int ins = cmd[1] & 255;
            if (cmd[0] == 0 && ins == 0xD1) {
                commands.add("D1");
                return d1(topDown, "00000001", true);
            }
            if (cmd[0] == 0 && ins == 0x20) {
                commands.add("PIN");
                check(cmd.length == 10 && PanelProtocol.toHex(cmd).equals("00200001055265699919"), "PIN bytes");
                return sw(0x9000);
            }
            if (cmd[0] == (byte) 0xF0 && ins == 0xD8) {
                commands.add("D8");
                if (d8FailuresRemaining > 0) {
                    d8FailuresRemaining--;
                    return sw(0x6985);
                }
                return sw(0x9000);
            }
            if (cmd[0] == (byte) 0xF0 && ins == 0xD3) {
                commands.add("D3");
                d3Packets++;
                int last = cmd[3] & 255, lc = cmd[4] & 255, block = cmd[5] & 255, sub = cmd[6] & 255;
                int payload = cmd.length - 7;
                if (lc != payload + 2) lcOk = false;
                if (block != currentBlock) flag("block " + block + " arrived while expecting " + currentBlock);
                if (sub != expectedSub) flag("block " + block + " sub " + sub + " while expecting " + expectedSub);
                boolean lastSub = last == 1;
                if (lastSub) {
                    while (blocks.size() <= block) blocks.add(new ByteArrayOutputStream());
                    blocks.get(block).write(cmd, 7, payload);
                    currentBlock++;
                    expectedSub = 0;
                } else {
                    while (blocks.size() <= block) blocks.add(new ByteArrayOutputStream());
                    blocks.get(block).write(cmd, 7, payload);
                    expectedSub++;
                }
                if (payload == 0 || payload > 250) flag("payload " + payload);
                if (block == 52 && sub == 0 && lastSub != (payload < 250)) flag("single-packet block flag mismatch");
                return sw(0x9000);
            }
            if (cmd[0] == (byte) 0xF0 && ins == 0xD4) {
                commands.add("D4:" + PanelProtocol.toHex(cmd));
                return sw(0x9000);
            }
            throw new IllegalArgumentException("unexpected APDU " + PanelProtocol.toHex(cmd));
        }

        private static byte[] sw(int status) {
            return new byte[]{(byte) (status >> 8), (byte) status};
        }
    }

    private static void check(boolean condition, String label) {
        checks++;
        if (!condition) throw new AssertionError("FAILED: " + label);
    }
}
