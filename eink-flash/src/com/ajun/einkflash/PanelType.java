package com.ajun.einkflash;

/**
 * 华为 JD79665AA 面板实物行序变体：A1（直排，nova 15 Pro/Ultra 原配）、A0（奇偶行交错）、
 * A0X（A0 且左右半屏互换）。D1 读不出实物行序，只能由用户按画面现象选择。
 * 实现参考 yhl88890/qpoll-lite（PolyForm Noncommercial 1.0.0）。
 */
public enum PanelType {
    A0, A1, A0X;

    public static PanelType parse(String value) {
        if (value == null) throw new IllegalArgumentException("请先选择屏幕类型 A1、A0 或 A0X");
        switch (value.trim()) {
            case "A0": return A0;
            case "A1": return A1;
            case "A0X": return A0X;
            default: throw new IllegalArgumentException("请先选择屏幕类型 A1、A0 或 A0X");
        }
    }

    public byte[] pack(byte[] codes) {
        byte[] linear = PanelProtocol.packCodes(codes, PanelProtocol.WIDTH, PanelProtocol.HEIGHT);
        if (this == A1) return linear;
        return PanelProtocol.mapA0Rows(this == A0X ? swapHalves(linear) : linear);
    }

    private static byte[] swapHalves(byte[] linear) {
        int half = linear.length / 2;
        byte[] out = new byte[linear.length];
        System.arraycopy(linear, half, out, 0, half);
        System.arraycopy(linear, 0, out, half, half);
        return out;
    }

    private byte[] unpack(byte[] packed) {
        if (packed.length != PanelProtocol.IMAGE_BYTES) throw new IllegalArgumentException("屏幕数据长度错误");
        if (this == A1) return packed;
        byte[] linear = new byte[packed.length];
        final int rows = PanelProtocol.WIDTH, stride = PanelProtocol.HEIGHT / 4;
        for (int row = 0; row < rows; row++) {
            int source = row < rows / 2 ? 2 * row : 2 * rows - 1 - 2 * row;
            System.arraycopy(packed, source * stride, linear, row * stride, stride);
        }
        return this == A0X ? swapHalves(linear) : linear;
    }

    public int[] preview(byte[] packed) {
        return ImageRaster.preview(unpack(packed), PanelProtocol.WIDTH, PanelProtocol.HEIGHT);
    }

    /** 按板内扫描方向转换：01（从上到下）需要把每列的 4 像素组顺序翻转；00 原样。 */
    public static byte[] forScan(byte[] packed, boolean topDown) {
        if (packed.length != PanelProtocol.IMAGE_BYTES) throw new IllegalArgumentException("屏幕数据长度错误");
        if (!topDown) return packed.clone();
        int stride = PanelProtocol.HEIGHT / 4;
        byte[] out = new byte[packed.length];
        for (int row = 0; row < PanelProtocol.WIDTH; row++) {
            for (int i = 0; i < stride; i++) {
                int b = packed[row * stride + stride - 1 - i] & 255;
                out[row * stride + i] = (byte) (((b & 3) << 6) | ((b & 12) << 2) | ((b & 48) >> 2) | ((b & 192) >> 6));
            }
        }
        return out;
    }
}
