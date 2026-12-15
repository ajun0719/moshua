#!/usr/bin/env python3
"""离线自测：编译纯 Java 核心类 → 跑 ProtocolSelfTest → 用 lzokay 独立解压校验所有 LZO 流。

依赖：JDK 17+；Python 包 lzokay（`pip install lzokay==2.1.0`）。
用法：python test/run_tests.py
"""
import os
import shutil
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))
from build import exe, find_java_home  # noqa: E402


def main():
    jdk = find_java_home()
    build = ROOT / "build"
    out = build / "selftest"
    classes = build / "testclasses"
    if out.exists():
        shutil.rmtree(out)
    if classes.exists():
        shutil.rmtree(classes)
    out.mkdir(parents=True)
    classes.mkdir(parents=True)

    pkg = ROOT / "src" / "com" / "ajun" / "einkflash"
    sources = [pkg / n for n in ("PanelProtocol.java", "PanelType.java", "ImageRaster.java", "ReinkRaster.java")]
    sources.append(ROOT / "test" / "ProtocolSelfTest.java")
    env = dict(os.environ, JAVA_HOME=str(jdk), PATH=str(jdk / "bin") + os.pathsep + os.environ.get("PATH", ""))

    subprocess.run([str(exe(jdk / "bin", "javac")), "-encoding", "UTF-8", "--release", "11", "-d", str(classes),
                    *[str(s) for s in sources]], check=True, env=env)
    subprocess.run([str(exe(jdk / "bin", "java")), "-Dfile.encoding=UTF-8", "-cp", str(classes),
                    "ProtocolSelfTest", str(out)], check=True, env=env)

    try:
        import lzokay
    except ImportError:
        print("!! 未安装 lzokay，跳过独立解压校验（pip install lzokay==2.1.0）")
        return

    total = 0
    # 1) 边界块 + 四档整帧块
    for sub in ("edge", "blocks"):
        for lzo_path in sorted((out / sub).glob("*.lzo")):
            raw = lzo_path.with_suffix(".raw").read_bytes()
            dec = lzokay.decompress(lzo_path.read_bytes(), len(raw))
            if dec != raw:
                raise SystemExit("LZO 解压不一致: %s" % lzo_path.name)
            total += 1
    print("ok  lzokay 独立解压一致：edge + blocks 共 %d 个 LZO 块" % total)

    # 2) 模拟 write() 的线上分包重组 → 整帧
    wire_checked = 0
    for d in sorted(out.glob("wire_*")):
        if not d.is_dir():
            continue
        chunks = []
        for i, lzo_path in enumerate(sorted(d.glob("b*.lzo"))):
            raw_len = min(2000, 105984 - i * 2000)
            chunks.append(lzokay.decompress(lzo_path.read_bytes(), raw_len))
        frame = b"".join(chunks)
        if len(frame) != 105984:
            raise SystemExit("重组长度错误 %s: %d" % (d.name, len(frame)))
        # wire_A1_scan00_official_pin1 → wire_A1_scan00.raw
        parts = d.name.split("_")
        expected = (out / ("wire_%s_%s.raw" % (parts[1], parts[2]))).read_bytes()
        if frame != expected:
            raise SystemExit("重组帧与期望不一致: %s" % d.name)
        wire_checked += 1
    print("ok  模拟 write() 线上分包重组后与 forScan 期望帧逐字节一致：%d 组" % wire_checked)


if __name__ == "__main__":
    main()
