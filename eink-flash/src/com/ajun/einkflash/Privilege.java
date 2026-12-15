package com.ajun.einkflash;

import android.content.Context;

/**
 * 三级权限通道选择（每条都要求手机支持 NFC）：
 * <ol>
 *   <li><b>Root</b>：最高优先。可部署 HAL 兼容层 + 授予 WRITE_SECURE_SETTINGS，兼容性最好；</li>
 *   <li><b>Shizuku</b>：免 Root。经 Shizuku 的 Shell 身份（无线调试启动，无需电脑）发 Q-Poll、恢复轮询，
 *       并尝试 pm grant WRITE_SECURE_SETTINGS；依赖系统原生支持 Q-Poll（如 SN220U 新机型）；</li>
 *   <li><b>直连</b>：不借助任何工具。普通应用身份尝试公开接口（已授权时）与隐藏接口反射——
 *       Android 15 及以下或未封禁隐藏接口的系统可直接成功；Android 16+ 通常会被系统拒绝。</li>
 * </ol>
 */
public final class Privilege {
    private Privilege() { }

    /**
     * 刷写/只读检查前调用（后台线程）。返回 HAL 兼容层是否就绪（仅 Root 通道可能为 true）。
     */
    public static boolean prepareForSession(Context context, RootHelper.Sink sink) {
        String probe = RootHelper.rootProbe();
        if (probe.contains("uid=0")) {
            sink.report("权限通道：Root（可用 HAL 兼容层）");
            return RootHelper.prepareForSession(context, sink);
        }
        if (ShizukuHelper.isBinderAlive()) {
            if (!ShizukuHelper.hasPermission()) {
                sink.report("权限通道：Shizuku 待授权 —— 请点「一键准备」并在 Shizuku 弹窗中选「允许」，同一轮会继续尝试直连。");
                return false;
            }
            sink.report("权限通道：Shizuku（Shell 身份，免 Root）");
            for (String line : ShizukuHelper.prepareSession(context)) sink.report(line);
            return false;
        }
        sink.report("权限通道：直连模式（未检测到 Root 或 Shizuku）");
        sink.report("直连说明：Android 15 及以下或未封禁隐藏接口的系统可由本 App 直接发起 Q-Poll；"
                + "Android 16+（如小米 17 Pro Max / HyperOS 3）普通应用无权发送厂商私有 NFC 指令，"
                + "请安装 Shizuku 并用无线调试启动（免 Root、无需电脑），或授予 Root。");
        return false;
    }
}
