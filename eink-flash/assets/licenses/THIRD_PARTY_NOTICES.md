# 第三方组件、协议引用与许可声明

「墨刷」（`com.ajun.einkflash`）是非商业的个人折腾项目，整体按 **PolyForm Noncommercial License 1.0.0** 发布
（全文见同目录 `PolyForm-Noncommercial-1.0.0.txt`）。协议、出图算法与 HAL 兼容层均站在以下公开研究之上：

| 来源 | 本项目使用的内容 | 许可 |
|---|---|---|
| [kur0neko/huawei-epd-pn532](https://gitee.com/kur0neko/huawei-epd-pn532) | 华为 552×768 四色墨水屏壳的 NFC 私有协议（D1/D8/PIN/D3/D4/DE）、2bpp 扫行打包、LZO1X 分块流规范。**Required Notice: Copyright (c) 2026 kur0neko** | PolyForm Noncommercial 1.0.0 |
| [yhl88890/qpoll-lite](https://github.com/yhl88890/qpoll-lite)（墨小七） | `PanelProtocol` / `PanelType` / `ReinkRaster` / `ImageRaster` / `PanelImage` / `ChipInfo` 的 Java 实现与真机验证；Root HAL 兼容层部署流程；`assets/native/arm64-v8a/` 下的 `libqpollhook.so`、`qpoll-inject` 二进制**原样取自该仓库** | PolyForm Noncommercial 1.0.0 |
| [ZhaoGY-N/huawei-nfc-eink-android-app](https://github.com/ZhaoGY-N/huawei-nfc-eink-android-app)（QPollLab）及贡献者 HBWuChang / linckr / CLF184 / luzamm | 工程基底；[Issue #3](https://github.com/ZhaoGY-N/huawei-nfc-eink-android-app/issues/3) 公开的 SN220 HAL 兼容层思路（RF_DISCOVER 0x00→0x71、回包 0x71→0x00、租约文件门控）；A0/A0X 行序映射；`setReaderMode` 4 参兼容与 `sendVendorNciMessage` API 33+ 边界 | PolyForm Noncommercial 1.0.0 |
| [lykwzzwzss/InkPaper](https://github.com/lykwzzwzss/InkPaper)（墨纸）v2.0.0 | 默认官方查电（D4 第 4 字节 `0x00`）、Root 路径「授予 WRITE_SECURE_SETTINGS + HAL 兼容层」流程、Android 16+ / HyperOS 3.x / SN220U 收尾断场策略参考；v3.0 的免 Root Shizuku 通道（`ShizukuChannel.kt` 授权/绑定流程、`ShizukuBridgeService.kt` 的裸 Binder UserService：发送 QTag、`resumePolling`、恢复轮询时机）按其思路改写为 Java。其 `ReinkRaster.kt` 中的 **Bayer 8×8 网点风格**与**冷灰/冷蓝抑制门控**（`suppressCoolChroma` + `nearestWeighted` 色度惩罚，本项目仅在「杂色抑制」滑块 > 0 时启用）被保留；v2.0.0 的 S 曲线/色阶/水墨 LUT、Sierra Lite、自动对比与单色 Atkinson 曾于墨刷 v2.0 采用，因真机反馈画质下降已在 v2.1 移除，恢复 v1 经典配方 | PolyForm Noncommercial 1.0.0 |
| 「墨小佳 / Reink Case」官方 App | 四档出图风格（鎏金 / 质感 / 色阶 / 水墨）的算法思路（经 qpoll-lite 移植；v2.1 已恢复为 qpoll-lite 原始配方：LOMO + Atkinson、原图 + Atkinson、纯量化、灰阶 + Atkinson）；本项目仅作互操作研究，不包含其代码与资源 | 算法归原作者 |
| [RikkaApps/Shizuku-API](https://github.com/RikkaApps/Shizuku-API) 13.1.5 | 免 Root 通道依赖：`libs/` 下 `api/provider/aidl/shared-13.1.5.aar` 取自 Maven Central（`dev.rikka.shizuku:*:13.1.5`），在构建时提取 `classes.jar` 参与编译与 dex；`ShizukuHelper` / `ShizukuBridgeService` 的连接、授权与 UserService 裸 Binder 模式参考 InkPaper 的 `ShizukuChannel.kt` / `ShizukuBridgeService.kt`（PolyForm NC 1.0.0）改写为 Java | MIT License（见 `assets/licenses/Shizuku-LICENSE.txt`） |

## 随包分发的二进制（逐字节取自 qpoll-lite）

| 文件 | 大小 | SHA-256 |
|---|---|---|
| `assets/native/arm64-v8a/libqpollhook.so` | 17,496 B | `7ac2dec0f12136b141c8fa1385b0f645e77a386d189a7bcc7cb7828d15dd2b3c` |
| `assets/native/arm64-v8a/qpoll-inject` | 22,168 B | `409224aacbe741808033a9b8a190fcb6c8f4b89074ead54b10f64a90832de156` |

## 本项目自己写的部分

- Android 界面与交互：`MainActivity`、`CropActivity`、`CropView`（构图拖动/捏合缩放）、设置对话框（屏幕行序 / D4 模式 / 发送前充能）、画质微调对话框（7 个实时滑块）、可折叠日志、长按预览看原图
- 合并精简的前台 NFC 会话 `FlashSession`（仅保留 Root 路径：公共 `sendVendorNciMessage` + 隐藏接口回退；去掉 Shizuku 依赖）
- `RootHelper` 的会话级准备/状态整理
- `ReinkRaster` v3.0：默认仍是 qpoll-lite 的 v1 四档配方（仅 Atkinson 改蛇形扫描）；新增第 6 档「原彩」（Floyd–Steinberg 蛇形满额扩散 + 0.35 软色度惩罚 + 轻锐化，颜色/明暗最贴近原图）；锐化升级为「3×3 细锐化 + 半径 5px 大核局部对比」两级；7 个可选参数与 4 个一键预设（经典默认 / 清透少点 / 锐利清晰 / 细节增强）
- v3.0 三级权限通道：`Privilege`（Root > Shizuku > 直连）、`ShizukuHelper`、`ShizukuBridgeService`（UserService：TRANSACT_QTAG / RESUME_POLLING / GRANT_SECURE_SETTINGS / UID），以及 `FlashSession` 中的 Shizuku 发送回退、轮询恢复与直连模式的快速失败诊断
- `PanelImage` 的任意构图中心 + 缩放采样（面积平均）、旋转/翻转变换、`CropView` 取景状态回传
- `ReinkRaster` v3.1/v3.2 第 7 档「校色」：自研四粒子混色投影（`MixSolver`：白/黑/红/黄四粒子 sRGB 线性配比凸包投影）、蓝绿可达域预映射（`cardMap`）、配比约束的蛇形误差扩散（`ditherCard`：邻居形状同 Atkinson 6 邻域，误差 6/6 全额传播，落子限制在配比 >1.5% 的粒子内）与色彩参数导出（`colorSpec`）；依据用户提供的「华为 nova15 墨水屏四色基础色卡 / 双色·三色合成校准卡 / 综合测试卡」的粒子纯色与命名色 RGB，未拷贝第三方代码；运行日志增加 12 小时自动清空
- v3.2 画板 / 文案编辑页：`EditorView`（四色墨色、画笔/马克笔/蜡笔/橡皮/直线/矩形/文字、撤销重做、合成 552×768）与 `EditorActivity`（文字对话框：内容/字号/粗体/墨色/删除），自研实现
- v3.4 实物观感重标定：`PanelImage.REAL_PARTICLE` 改为由用户提供的 WKRY 四色合成色卡实拍照片标定的粒子真色（黑 58,50,57 / 白 233,233,226 / 黄 254,181,14 / 红 182,36,38），并加入白底基底放大系数 `WHITE_BOOST=2.4`（拟合实拍 24 色块：白粒子与深色/彩色粒子混合抖动时白色基底占比显著高于面积占比）；`ReinkRaster.CARD_ANCHORS` 换成同一色卡的 40 个命名色；新增 `res/values-night/` 深色主题配色与样式（跟随系统）、按钮/芯片语义色
- v3.4 实物观感重标定：`PanelImage.REAL_PARTICLE` 改为由用户提供的 WKRY 四色合成色卡实拍照片标定的粒子真色（黑 58,50,57 / 白 233,233,226 / 黄 254,181,14 / 红 182,36,38），并加入白底基底放大系数 `WHITE_BOOST=2.4`（拟合实拍 24 色块：白粒子与深色/彩色粒子混合抖动时白色基底占比显著高于面积占比）；`ReinkRaster.CARD_ANCHORS` 换成同一色卡的 40 个命名色；新增 `res/values-night/` 深色主题配色与样式（跟随系统）、按钮/芯片语义色
- v3.3 实物观感：`PanelImage.REAL_PARTICLE`/`simulateReal` 的粒子观感色与 σ0.85px 光学混合 + 6% 反光模型，由用户实拍的原彩打印/鎏金打印照片统计估算；「原彩」改为四粒子混色投影 + 簇状误差扩散（与校色共用 `MixSolver`/`ditherCard`），不再使用 Floyd–Steinberg；预览模式新增「实物模拟 / 理想四色」开关
- v3.3 实物观感：`PanelImage.REAL_PARTICLE`/`simulateReal` 的粒子观感色与 σ0.85px 光学混合 + 6% 反光模型，由用户实拍的原彩打印/鎏金打印照片统计估算；「原彩」改为四粒子混色投影 + 簇状误差扩散（与校色共用 `MixSolver`/`ditherCard`），不再使用 Floyd–Steinberg；预览模式新增「实物模拟 / 理想四色」开关
- v3.2 寻卡自愈：`FlashSession` 会话期间亮屏保活（`KEEP_SCREEN_ON` + 唤醒锁）与 5 秒周期重挂（重登记 ReaderMode、重发 QTag、请求恢复轮询），`MainActivity` 设置 `showWhenLocked/turnScreenOn`，用于修复远程控制/息屏锁屏下识别不到屏幕的问题
- `ReinkRaster` v3.1/v3.2 第 7 档「校色」：自研四粒子混色投影（`MixSolver`：白/黑/红/黄四粒子 sRGB 线性配比凸包投影）、蓝绿可达域预映射（`cardMap`）、配比约束的蛇形误差扩散（`ditherCard`：邻居形状同 Atkinson 6 邻域，误差 6/6 全额传播，落子限制在配比 >1.5% 的粒子内）与色彩参数导出（`colorSpec`）；依据用户提供的「华为 nova15 墨水屏四色基础色卡 / 双色·三色合成校准卡 / 综合测试卡」的粒子纯色与命名色 RGB，未拷贝第三方代码；运行日志增加 12 小时自动清空
- v3.2 画板 / 文案编辑页：`EditorView`（四色墨色、画笔/马克笔/蜡笔/橡皮/直线/矩形/文字、撤销重做、合成 552×768）与 `EditorActivity`（文字对话框：内容/字号/粗体/墨色/删除），自研实现
- v3.2 寻卡自愈：`FlashSession` 会话期间亮屏保活（`KEEP_SCREEN_ON` + 唤醒锁）与 5 秒周期重挂（重登记 ReaderMode、重发 QTag、请求恢复轮询），`MainActivity` 设置 `showWhenLocked/turnScreenOn`，用于修复远程控制/息屏锁屏下识别不到屏幕的问题
- 协议细节增强：D8 仍报 `6985` 时最多补发 3 次 PIN（兼容个别需要两次 PIN 的 SN220 批次）
- 无 Gradle 构建脚本 `build.py` 与 JVM 离线自测 `test/`

本项目不包含任何屏幕驱动配置（DB/DA）的写入代码，不修改系统分区文件。
