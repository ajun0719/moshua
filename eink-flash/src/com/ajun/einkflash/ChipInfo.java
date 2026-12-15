package com.ajun.einkflash;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从系统 NFC 配置文件（NXP_FW_NAME，例如 libsn220u_fw.so）读控制器型号，仅作诊断参考，
 * 不作兼容性判决；最终以实际能否收到标签为准。来源 yhl88890/qpoll-lite（PolyForm NC 1.0.0）。
 */
public final class ChipInfo {
    private static final String[] DIRS = {
            "/odm/etc", "/vendor/etc", "/system/etc", "/product/etc", "/odm/etc/nfc", "/vendor/etc/nfc"
    };
    private static final Pattern FW_NAME = Pattern.compile("^\\s*NXP_FW_NAME\\s*=\\s*\"([^\"]+)\"");
    private static final Pattern CHIP = Pattern.compile("lib([a-zA-Z0-9]+)_fw\\.so");

    private ChipInfo() { }

    public static String inspect() {
        for (String dir : DIRS) {
            File[] files = new File(dir).listFiles();
            if (files == null) continue;
            for (File file : files) {
                String name = file.getName().toLowerCase(Locale.ROOT);
                if (!name.contains(".conf") || !name.contains("nfc")) continue;
                String firmware = firmwareOf(file);
                if (firmware == null) continue;
                Matcher chip = CHIP.matcher(firmware);
                String model = chip.find() ? chip.group(1).toUpperCase(Locale.ROOT) : firmware;
                return "NXP " + model + "（" + firmware + "）";
            }
        }
        return "未找到 NXP NFC 固件配置（可能不是 NXP 控制器）";
    }

    private static String firmwareOf(File file) {
        try (BufferedReader in = new BufferedReader(new FileReader(file))) {
            String line;
            while ((line = in.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.startsWith("#")) continue;
                Matcher match = FW_NAME.matcher(trimmed);
                if (match.find()) return match.group(1);
            }
        } catch (Exception ignored) { }
        return null;
    }
}
