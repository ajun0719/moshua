package com.ajun.einkflash;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 华为 552×768 四色无源墨水屏壳（JD79665AA）NFC 私有协议：D1 读规格 / D8 查权限 / PIN 认证 /
 * D3 分块写图（LZO1X 压缩）/ D4 启动刷新 / DE 查询状态。
 *
 * <p>协议与工厂扫描打包改编自 kur0neko/huawei-epd-pn532，并经 ZhaoGY-N/huawei-nfc-eink-android-app、
 * yhl88890/qpoll-lite 的 Java 实现与真机验证演进而来。
 * Required Notice: Copyright (c) 2026 kur0neko
 * PolyForm Noncommercial 1.0.0; see assets/licenses/PolyForm-Noncommercial-1.0.0.txt.
 *
 * <p>本类只保留原厂驱动与扫描配置：不写 DB/DA 配置，不改写屏幕驱动。
 */
public final class PanelProtocol {
    public static final int WIDTH = 552, HEIGHT = 768, IMAGE_BYTES = 105984;
    public static final int MAX_CHARGE_MS = 30000;
    /** 快速模式下 D4 之后继续供能的默认秒数。 */
    public static final int DEFAULT_HOLD_SECONDS = 20;
    static final int MAX_HOLD_SECONDS = 60;
    /** 上电等待：官方值 500 ms。 */
    public static final int POWER_MS = 500;

    public static final byte[] D1 = hex("00D1000000");
    public static final byte[] D8 = hex("F0D8000005000000000E");
    public static final byte[] DE = hex("F0DE000001");
    /** 默认 PIN：0020000105 5265699919。 */
    private static final byte[] PIN = hex("00200001055265699919");
    private static final byte[] GEOMETRY = hex("F0C72006000228");
    private static final byte[] SCAN = hex("00120030FFFFFF");

    public interface Transport {
        byte[] exchange(byte[] command, int timeoutMs) throws Exception;
    }

    public interface Control {
        long now();
        void sleep(long ms) throws Exception;
        void check() throws Exception;
        void event(String kind, String message);
    }

    public static final class Info {
        public final Map<Integer, byte[]> fields;
        public final String uid;

        Info(Map<Integer, byte[]> fields) {
            this.fields = fields;
            byte[] id = fields.get(0xC1);
            this.uid = id == null ? "未提供" : toHex(id);
        }

        /** 板内扫描方向：A1 首字节 01 = 从上到下，00 = 从下到上（由 D1 返回，不猜）。 */
        public boolean topDown() {
            return fields.get(0xA1)[0] == 1;
        }

        public String description() {
            return "UID=" + uid + " · 552×768 四色 · 保留原厂驱动与扫描配置";
        }
    }

    public static byte[] hex(String s) {
        if ((s.length() & 1) != 0) throw new IllegalArgumentException("Odd hex length");
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        return out;
    }

    public static String toHex(byte[] data) {
        StringBuilder s = new StringBuilder();
        for (byte b : data) s.append(String.format("%02X", b & 255));
        return s.toString();
    }

    public static int status(byte[] response) {
        if (response == null || response.length < 2) throw new IllegalArgumentException("回包没有状态字");
        return ((response[response.length - 2] & 255) << 8) | (response[response.length - 1] & 255);
    }

    public static String meaning(int sw) {
        switch (sw) {
            case 0x6502:
            case 0x68CA:
            case 0x698A:
                return "低电压或供能不足（贴合/耦合不够）";
            case 0x68CB:
                return "屏幕刷新超时";
            case 0x6992:
                return "数据解压失败";
            case 0x6993:
                return "解压后的数据长度错误";
            case 0x6995:
                return "图像分包序号错误";
            case 0x6982:
                return "安全状态不满足（需先认证）";
            case 0x6985:
                return "访问条件不满足";
            case 0x6986:
            case 0x68C6:
                return "屏幕正在刷新中";
            default:
                return "设备返回错误";
        }
    }

    public static byte[] requireOk(byte[] response, String label) {
        int sw = status(response);
        if (sw != 0x9000) throw new IllegalArgumentException(label + "：SW=" + String.format("%04X", sw)
                + "（" + meaning(sw) + "），已停止，不重发");
        return Arrays.copyOf(response, response.length - 2);
    }

    /** 解析 D1 的 TLV 并核对原厂扫描配置；不匹配就不传图（避免写坏屏幕）。 */
    public static Info parseInfo(byte[] response) {
        byte[] data = requireOk(response, "D1 身份读取");
        Map<Integer, byte[]> fields = new LinkedHashMap<>();
        for (int i = 0; i < data.length; ) {
            if (i + 2 > data.length) throw new IllegalArgumentException("D1 TLV 头截断");
            int tag = data[i++] & 255, n = data[i++] & 255;
            if (fields.containsKey(tag) || i + n > data.length) throw new IllegalArgumentException("D1 TLV 重复或截断");
            fields.put(tag, Arrays.copyOfRange(data, i, i + n));
            i += n;
        }
        StringBuilder mismatch = new StringBuilder();
        for (int[] f : new int[][]{{0xA0, 7}, {0xA1, 7}, {0xB1, 1}, {0xB2, 1}, {0xC0, 4}, {0xD1, 7}}) {
            byte[] actual = fields.get(f[0]);
            if (actual == null || actual.length != f[1])
                mismatch.append(String.format("\n%02X 长度：期望=%d，实际=%s", f[0], f[1],
                        actual == null ? "缺失" : actual.length + " (" + toHex(actual) + ")"));
        }
        int[] tags = {0xA0, 0xA1, 0xC0, 0xB1, 0xD1};
        byte[][] expected = {GEOMETRY, SCAN, hex("201EA001"), hex("02"), hex("01")};
        for (int i = 0; i < tags.length; i++) {
            byte[] actual = fields.get(tags[i]);
            if (actual == null || actual.length == 0) continue;
            boolean matches = tags[i] == 0xD1 ? actual[0] == 1 : Arrays.equals(actual, expected[i]);
            if (tags[i] == 0xA1 && Arrays.equals(actual, hex("01120030FFFFFF"))) matches = true;
            if (tags[i] == 0xC0 && Arrays.equals(actual, hex("00000001"))) matches = true;
            if (!matches)
                mismatch.append(String.format("\n%02X%s：期望=%s，实际=%s", tags[i], tags[i] == 0xD1 ? " 首字节" : "",
                        tags[i] == 0xC0 ? "201EA001 或 00000001" : toHex(expected[i]), toHex(actual)));
        }
        if (mismatch.length() > 0)
            throw new IllegalArgumentException("目标配置与已验证的原厂扫描配置不匹配；不会改写 DB/DA" + mismatch);
        return new Info(fields);
    }

    /** 四色点阵打包：每字节 4 个竖向像素、从右到左、从下到上、高位在前。 */
    public static byte[] packCodes(byte[] codes, int width, int height) {
        if (width <= 0 || height <= 0 || height % 4 != 0 || codes.length != width * height)
            throw new IllegalArgumentException("像素尺寸错误");
        byte[] packed = new byte[width * height / 4];
        int out = 0;
        for (int x = width - 1; x >= 0; x--) {
            for (int y = height - 1; y >= 0; y -= 4) {
                int value = 0;
                for (int n = 0; n < 4; n++) {
                    int code = codes[(y - n) * width + x] & 255;
                    if (code > 3) throw new IllegalArgumentException("颜色码错误");
                    value |= code << (6 - 2 * n);
                }
                packed[out++] = (byte) value;
            }
        }
        return packed;
    }

    /**
     * A0 实物屏的控制器行交错映射（A1 不做映射）：
     * 前半 276 行放偶数行位（row r → 2r），后半 276 行倒序放奇数行位（row r → 1103-2r）。
     */
    public static byte[] mapA0Rows(byte[] packed) {
        if (packed.length != IMAGE_BYTES) throw new IllegalArgumentException("图像必须为 105984 字节");
        byte[] out = new byte[packed.length];
        final int stride = HEIGHT / 4;
        for (int row = 0; row < WIDTH; row++) {
            int target = row < WIDTH / 2 ? 2 * row : 2 * WIDTH - 1 - 2 * row;
            System.arraycopy(packed, row * stride, out, target * stride, stride);
        }
        return out;
    }

    /** 合法的 LZO1X 纯字面量流（不依赖任何原生库，末块不填充）。每块最多 2000 字节。 */
    public static byte[] literalLzo(byte[] raw) {
        if (raw.length < 1 || raw.length > 2000) throw new IllegalArgumentException("LZO 块尺寸错误");
        ByteArrayOutputStream stream = new ByteArrayOutputStream(raw.length + 16);
        if (raw.length <= 238) stream.write(17 + raw.length);
        else {
            stream.write(0);
            int rest = raw.length - 18;
            while (rest > 255) {
                stream.write(0);
                rest -= 255;
            }
            stream.write(rest);
        }
        stream.write(raw, 0, raw.length);
        stream.write(0x11);
        stream.write(0);
        stream.write(0);
        return stream.toByteArray();
    }

    /**
     * 真压缩 LZO1X 编码器（贪心 + 哈希链匹配），兼容屏端解码器（lzokay 风格标准流）。
     * 大片纯色（文字/图表/测试图）压缩率极高；压不小自动回退纯字面量流，绝不比字面量更大。
     */
    public static byte[] compressedLzo(byte[] raw) {
        if (raw.length < 1 || raw.length > 2000) throw new IllegalArgumentException("LZO 块尺寸错误");
        LzoWriter writer = new LzoWriter(raw.length + raw.length / 8 + 80);
        int[] head = new int[1 << 14], prev = new int[raw.length];
        Arrays.fill(head, -1);
        Arrays.fill(prev, -1);
        int literalStart = 0, pos = 0, lastMatch = -1;
        while (pos + 2 < raw.length) {
            int bestPos = -1, bestLength = 0;
            if (pos > 0) {
                int key = hash(raw, pos), candidate = head[key], visited = 0;
                while (candidate >= 0 && pos - candidate <= 0x4000 && visited++ < 64) {
                    int max = raw.length - pos, length = 0;
                    while (length < max && raw[candidate + length] == raw[pos + length]) length++;
                    if (length > bestLength || (length == bestLength && length >= 3 && pos - candidate < pos - bestPos)) {
                        bestLength = length;
                        bestPos = candidate;
                    }
                    if (bestLength == max) break;
                    candidate = prev[candidate];
                }
            }
            int current = pos;
            int key = hash(raw, current);
            prev[current] = head[key];
            head[key] = current;
            if (bestLength >= 3) {
                writer.literal(raw, literalStart, current - literalStart, lastMatch);
                int offset = current - bestPos;
                lastMatch = writer.match(bestLength, offset);
                for (int insert = current + 1; insert < current + bestLength && insert + 2 < raw.length; insert++) {
                    key = hash(raw, insert);
                    prev[insert] = head[key];
                    head[key] = insert;
                }
                pos = current + bestLength;
                literalStart = pos;
            } else {
                pos++;
            }
        }
        writer.literal(raw, literalStart, raw.length - literalStart, lastMatch);
        writer.write(0x11);
        writer.write(0);
        writer.write(0);
        byte[] literal = literalLzo(raw);
        return writer.size < literal.length ? writer.toByteArray() : literal;
    }

    private static int hash(byte[] data, int pos) {
        int value = ((data[pos] & 255) << 16) | ((data[pos + 1] & 255) << 8) | (data[pos + 2] & 255);
        return ((value * 0x9E3779B1) >>> 18) & ((1 << 14) - 1);
    }

    private static final class LzoWriter {
        private final byte[] buffer;
        private int size;

        LzoWriter(int capacity) {
            buffer = new byte[capacity];
        }

        void write(int value) {
            buffer[size++] = (byte) value;
        }

        void append(byte[] raw, int offset, int length) {
            System.arraycopy(raw, offset, buffer, size, length);
            size += length;
        }

        void literal(byte[] raw, int offset, int length, int lastMatch) {
            if (length <= 0) return;
            if (length <= 3 && lastMatch >= 0) {
                buffer[lastMatch] |= (byte) length;
            } else if (size == 0 && length <= 238) {
                write(17 + length);
            } else if (length <= 18) {
                write(length - 3);
            } else {
                write(0);
                zeroLength(length - 18);
            }
            append(raw, offset, length);
        }

        int match(int length, int offset) {
            if (offset < 1) throw new IllegalArgumentException("LZO 偏移错误");
            if (length <= 8 && offset <= 0x0800) {
                offset--;
                write(((length - 1) << 5) | ((offset & 7) << 2));
                write(offset >> 3);
            } else {
                offset--;
                if (length <= 33) write(0x20 | (length - 2));
                else {
                    write(0x20);
                    zeroLength(length - 33);
                }
                write(offset << 2);
                write(offset >> 6);
            }
            // LZO 把紧随其后的 1–3 字节字面量长度塞在最后一个距离字节（或 2 字节 M2 匹配的 opcode）低两位。
            return size - 2;
        }

        private void zeroLength(int length) {
            while (length > 255) {
                write(0);
                length -= 255;
            }
            write(length);
        }

        byte[] toByteArray() {
            return Arrays.copyOf(buffer, size);
        }
    }

    /** 构造一个 D3 分包：F0 D3 00 <末包标志> <Lc=count+2> <块号> <子包号> <≤250 字节压缩数据>。 */
    public static byte[] d3(byte[] compressed, int block, int sub) {
        if (block < 0 || block > 255 || sub < 0 || sub > 255 || sub * 250 >= compressed.length)
            throw new IllegalArgumentException("D3 编号错误");
        int offset = sub * 250, count = Math.min(250, compressed.length - offset);
        byte[] packet = new byte[count + 7];
        packet[0] = (byte) 0xF0;
        packet[1] = (byte) 0xD3;
        packet[2] = 0;
        packet[3] = (byte) (offset + count == compressed.length ? 1 : 0);
        packet[4] = (byte) (count + 2);
        packet[5] = (byte) block;
        packet[6] = (byte) sub;
        System.arraycopy(compressed, offset, packet, 7, count);
        return packet;
    }

    /**
     * 启动刷新（D4）：F0 D4 <0x80|上电等待/100> <查电模式> 00。
     * 第 4 字节 0x00 = 官方查电：屏真查供电、刷完才回 9000（阻塞约 17–25 秒）；
     * 0x80 = 快速返回：收到即回 9000，之后需要自己静默供能 holdSeconds 秒。
     */
    public static byte[] d4(int powerMs, boolean officialCheck) {
        if (powerMs < 100 || powerMs > 12700 || powerMs % 100 != 0) throw new IllegalArgumentException("上电等待参数错误");
        return new byte[]{(byte) 0xF0, (byte) 0xD4, (byte) (0x80 | powerMs / 100), (byte) (officialCheck ? 0x00 : 0x80), 0};
    }

    private final Transport transport;
    private final Control control;

    public PanelProtocol(Transport transport, Control control) {
        this.transport = transport;
        this.control = control;
    }

    private byte[] exchange(byte[] cmd, String label, int timeout, boolean checkStatus) throws Exception {
        control.check();
        byte[] response = transport.exchange(cmd, timeout);
        int sw = status(response);
        // 日志里不打印认证载荷与图像内容
        if (cmd[1] != (byte) 0xD3 && cmd[1] != (byte) 0xDE) control.event("APDU", label + "：SW=" + String.format("%04X", sw));
        if (checkStatus) requireOk(response, label);
        return response;
    }

    private void pause(long ms) throws Exception {
        long until = control.now() + ms;
        while (control.now() < until) {
            control.check();
            control.sleep(Math.min(100, until - control.now()));
        }
        control.check();
    }

    /** 只读检查：D1 读规格并校验，不写任何图像。 */
    public Info identify() throws Exception {
        control.event("STAGE", "checking|读取并校验屏幕规格");
        pause(1000);
        Info info = parseInfo(exchange(D1, "D1 身份读取", 5000, true));
        control.event("IDENTITY", info.description());
        return info;
    }

    public boolean write(byte[] packed, boolean officialCheck, int chargeMs, int holdSeconds) throws Exception {
        if (packed.length != IMAGE_BYTES) throw new IllegalArgumentException("图像必须为 105984 字节");
        if (chargeMs < 0 || chargeMs > MAX_CHARGE_MS) throw new IllegalArgumentException("发送前充能时间必须为 0–30 秒");
        validateHoldSeconds(holdSeconds);
        byte[] refresh = d4(POWER_MS, officialCheck);
        control.event("TIMING", "上电等待=" + POWER_MS + " ms（官方值）；查电模式="
                + (officialCheck ? "官方（屏查电，刷完才回）" : "快速（收到即回，刷新后静默供能 " + holdSeconds + " 秒）"));
        if (chargeMs > 0) {
            control.event("STAGE", "charging|发送前充能，请保持贴合");
            control.event("WAIT", "charging|" + control.now() + "|" + chargeMs);
            pause(chargeMs);
            control.event("WAIT_DONE", "charging|" + chargeMs);
        }
        Info initial = identify();
        packed = PanelType.forScan(packed, initial.topDown());
        control.event("SCAN", "采用板内扫描方向=" + (initial.topDown() ? "01（从上到下）" : "00（从下到上）") + "；不改写驱动配置");
        control.event("STAGE", "authenticating|检查图像区访问权限");
        byte[] access = exchange(D8, "D8 权限查询", 5000, false);
        // 多数屏一次 PIN 即可；部分 SN220 批次需要第二次 PIN，这里只在 D8 仍报 6985 时补发，最多 3 次。
        for (int pinTry = 1; pinTry <= 3 && status(access) == 0x6985; pinTry++) {
            exchange(PIN, "验证默认 PIN（第 " + pinTry + " 次）", 5000, true);
            access = exchange(D8, "D8 再次检查", 5000, false);
        }
        requireOk(access, "D8 权限查询");
        Info rechecked = parseInfo(exchange(D1, "D1 写入前复核", 5000, true));
        if (initial.topDown() != rechecked.topDown())
            throw new IllegalArgumentException("扫描配置在会话中发生变化，未传图");
        control.event("STAGE", "uploading|正在传输图片，请保持贴合不要移动");
        byte[][] blocks = new byte[(packed.length + 1999) / 2000][];
        int total = 0;
        for (int block = 0, offset = 0; offset < packed.length; block++, offset += 2000) {
            blocks[block] = compressedLzo(Arrays.copyOfRange(packed, offset, Math.min(offset + 2000, packed.length)));
            total += (blocks[block].length + 249) / 250;
        }
        control.event("TIMING", "传输负载 " + total + " 包（纯字面量方案恒为 476 包）");
        int confirmed = 0;
        for (int block = 0; block < blocks.length; block++) {
            byte[] compressed = blocks[block];
            for (int sub = 0; sub * 250 < compressed.length; sub++) {
                exchange(d3(compressed, block, sub), "D3 块 " + block + " / 包 " + sub, 5000, true);
                confirmed++;
                if (confirmed % 4 == 0 || confirmed == total) control.event("PROGRESS", confirmed + "|" + total + "|图片传输");
            }
        }
        control.event("STAGE", "refreshing|正在刷新屏幕，保持贴合别动（最长约 30 秒）");
        control.check();
        int attempt = 0, finalStatus = 0;
        while (attempt < 3) {
            attempt++;
            byte[] response = exchange(refresh, "D4 刷新（上电等待 " + POWER_MS + " ms）", 30000, false);
            finalStatus = status(response);
            if (finalStatus == 0x9000 || finalStatus == 0x68CA) break;
            if (finalStatus == 0x6986) {
                control.event("BUSY", "屏幕报告正在刷新，重发启动命令（第 " + (attempt + 1) + " 次）");
                pause(1000);
                continue;
            }
            break;
        }
        if (finalStatus == 0x9000) {
            if (officialCheck) {
                control.event("REFRESH_DONE", "屏报告刷新完成（官方查电模式）；请目视确认画面");
                return true;
            }
            // 快速模式：9000 只代表刷新命令受理，还要静默供能，期间一条 APDU 都不发（避免打断波形）。
            holdAfterRefresh(holdSeconds);
            control.event("REFRESH_DONE", "已供能 " + holdSeconds + " 秒；请目视确认画面");
            return true;
        }
        control.event("REFRESH_UNCONFIRMED", "刷新命令没有启动：SW=" + String.format("%04X", finalStatus)
                + "（" + meaning(finalStatus) + "）。图已全部传完，卡在最后上电这一步。");
        throw new IllegalArgumentException("D4 刷新：SW=" + String.format("%04X", finalStatus)
                + "（" + meaning(finalStatus) + "），已停止，不重发");
    }

    private void holdAfterRefresh(int seconds) throws Exception {
        long deadline = control.now() + seconds * 1000L;
        try {
            for (long remaining = deadline - control.now(); remaining > 0; remaining = deadline - control.now()) {
                control.check();
                control.event("HOLD", "刷新中 · 供能还剩 " + ((remaining + 999) / 1000) + " 秒 · 保持贴合");
                pause(Math.min(1000, Math.max(0, deadline - control.now())));
            }
            control.check();
        } catch (InterruptedException stopped) {
            throw new InterruptedException("已停止刷新后供能；刷新结果待目视确认");
        }
        control.event("HOLD_DONE", "刷新后静默供能结束；请目视确认画面");
    }

    static void validateHoldSeconds(int holdSeconds) {
        if (holdSeconds < 0 || holdSeconds > MAX_HOLD_SECONDS)
            throw new IllegalArgumentException("刷新后供能时间必须为 0–" + MAX_HOLD_SECONDS + " 秒");
    }
}
