package com.ajun.einkflash;

/**
 * 屏的四种颜色码（0 黑 / 1 白 / 2 黄 / 3 红）与「打包字节 → 像素」的回读。
 * 出图算法在 {@link ReinkRaster}；来源 yhl88890/qpoll-lite（PolyForm Noncommercial 1.0.0）。
 */
public final class ImageRaster {
    private static final int[] COLORS = {0xff000000, 0xffffffff, 0xfff5cd00, 0xffc80000};

    private ImageRaster() { }

    public static int color(int code) {
        if (code < 0 || code > 3) throw new IllegalArgumentException("颜色码错误");
        return COLORS[code];
    }

    /** 把屏上真实的打包字节还原成位图（与 packCodes 互逆），预览与实屏方向一致：所见即所发。 */
    public static int[] preview(byte[] packed, int width, int height) {
        if (width <= 0 || height <= 0 || height % 4 != 0 || (long) width * height / 4 != packed.length)
            throw new IllegalArgumentException("预览尺寸错误");
        int[] pixels = new int[width * height];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int fromBottom = height - 1 - y;
                int index = (width - 1 - x) * (height / 4) + fromBottom / 4;
                pixels[y * width + x] = COLORS[((packed[index] & 255) >> (6 - 2 * (fromBottom % 4))) & 3];
            }
        }
        return pixels;
    }
}
