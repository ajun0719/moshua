import com.ajun.einkflash.ReinkRaster;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;

/**
 * 离线对照用：把一张已经是 552×768 的 PNG 用指定风格/参数出四色图并保存（不参与 App 打包）。
 * 用法：java RenderPhoto <in.png(552x768)> <out.png> [mode]
 */
public final class RenderPhoto {
    public static void main(String[] args) throws Exception {
        BufferedImage src = ImageIO.read(new File(args[0]));
        int w = src.getWidth(), h = src.getHeight();
        if (w != 552 || h != 768) throw new IllegalArgumentException("需要 552x768 输入");
        int[] px = new int[w * h];
        src.getRGB(0, 0, w, h, px, 0, w);
        int mode = args.length > 2 ? Integer.parseInt(args[2]) : ReinkRaster.MODE_TEXTURE;
        byte[] codes = ReinkRaster.quantize(px, w, h, mode);
        int[] pal = {0x000000, 0xffffff, 0xf5cd00, 0xc80000};
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) out.setRGB(x, y, pal[codes[y * w + x] & 255]);
        ImageIO.write(out, "png", new File(args[1]));
        int lit = 0;
        for (byte c : codes) if ((c & 3) != 1) lit++;
        System.out.printf("mode=%d nonWhite=%.1f%%%n", mode, 100.0 * lit / codes.length);
    }
}
