#!/usr/bin/env python3
"""墨刷 (EinkFlash) 极简构建脚本：只用本机 JDK + Android SDK 命令行工具出包，无 Gradle、无构建期下载。

用法（Windows Git Bash / PowerShell / Linux 均可）：
    python build.py
可选环境变量：
    JAVA_HOME      指向 JDK 17+（默认自动探测本机 JBR/JDK）
    ANDROID_HOME   指向 Android SDK（默认 %LOCALAPPDATA%/Android/Sdk 或 ~/Android/Sdk）
"""
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import zipfile
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parent
ANDROID_NS = "{http://schemas.android.com/apk/res/android}"


def find_java_home():
    candidates = []
    if os.environ.get("JAVA_HOME"):
        candidates.append(Path(os.environ["JAVA_HOME"]))
    home = Path.home()
    candidates += [
        home / ".jdks" / "jbr-21.0.11",
        Path("C:/Program Files/Android/Android Studio/jbr"),
        Path("C:/Program Files/Java/jdk-17"),
        Path("/usr/lib/jvm/default-java"),
    ]
    candidates += sorted(home.glob(".jdks/*"), reverse=True)
    for c in candidates:
        if (c / "bin" / ("javac.exe" if os.name == "nt" else "javac")).exists():
            return c
    raise SystemExit("找不到 JDK 17+，请设置 JAVA_HOME")


def find_sdk():
    candidates = []
    if os.environ.get("ANDROID_HOME"):
        candidates.append(Path(os.environ["ANDROID_HOME"]))
    if os.environ.get("ANDROID_SDK_ROOT"):
        candidates.append(Path(os.environ["ANDROID_SDK_ROOT"]))
    local = os.environ.get("LOCALAPPDATA")
    if local:
        candidates.append(Path(local) / "Android" / "Sdk")
    candidates.append(Path.home() / "Android" / "Sdk")
    candidates.append(Path("C:/Android/Sdk"))
    for c in candidates:
        if (c / "platforms").is_dir():
            return c
    raise SystemExit("找不到 Android SDK，请设置 ANDROID_HOME")


def exe(directory: Path, name: str) -> Path:
    for suffix in (".bat", ".exe", "") if os.name == "nt" else ("",):
        path = directory / (name + suffix)
        if path.exists():
            return path
    raise SystemExit("找不到工具: %s/%s" % (directory, name))


def main():
    jdk = find_java_home()
    sdk = find_sdk()
    bt_root = sdk / "build-tools"
    bt = None
    for version in ("36.0.0", "35.0.0"):
        if (bt_root / version).is_dir():
            bt = bt_root / version
            break
    if bt is None:
        bt = sorted(bt_root.iterdir())[-1]
    platforms = sdk / "platforms"
    android = None
    for api in ("android-36", "android-35", "android-34"):
        if (platforms / api / "android.jar").exists():
            android = platforms / api / "android.jar"
            break
    if android is None:
        raise SystemExit("找不到 android-34+ 的 android.jar")

    build_root = ROOT / "build"
    build_root.mkdir(parents=True, exist_ok=True)
    build = Path(tempfile.mkdtemp(prefix="einkflash-", dir=build_root))
    dist = ROOT / "dist"
    for d in (build / "classes", build / "dex", dist):
        d.mkdir(parents=True, exist_ok=True)
    env = dict(os.environ, JAVA_HOME=str(jdk), PATH=str(jdk / "bin") + os.pathsep + os.environ.get("PATH", ""))

    def run(*args):
        print("  >", " ".join(str(a) for a in args))
        subprocess.run([str(a) for a in args], cwd=ROOT, env=env, check=True)

    print("[1/6] aapt package + generate R.java")
    (build / "gen").mkdir(parents=True, exist_ok=True)
    run(exe(bt, "aapt"), "package", "-f", "-M", ROOT / "AndroidManifest.xml", "-S", ROOT / "res",
        "-A", ROOT / "assets", "-I", android, "-J", build / "gen", "-F", build / "unsigned.apk")

    # libs/*.aar（Shizuku api/provider/aidl/shared 13.1.5）→ 提取 classes.jar 参与编译与 dex
    lib_jars = []
    libs_dir = ROOT / "libs"
    if libs_dir.is_dir() and any(libs_dir.glob("*.aar")):
        (build / "libs").mkdir(parents=True, exist_ok=True)
        for aar in sorted(libs_dir.glob("*.aar")):
            with zipfile.ZipFile(aar) as zf:
                jar = build / "libs" / (aar.stem + ".jar")
                jar.write_bytes(zf.read("classes.jar"))
                lib_jars.append(jar)
    classpath = os.pathsep.join([str(android)] + [str(j) for j in lib_jars])

    sources = sorted((ROOT / "src").rglob("*.java")) + sorted((build / "gen").rglob("*.java"))
    print("[2/6] javac  (%d files, %d lib jars)" % (len(sources), len(lib_jars)))
    run(exe(jdk / "bin", "javac"), "-encoding", "UTF-8", "--release", "11", "-Xlint:-options",
        "-classpath", classpath, "-d", build / "classes", *sources)

    print("[3/6] jar + d8")
    run(exe(jdk / "bin", "jar"), "cf", build / "classes.jar", "-C", build / "classes", ".")
    run(exe(bt, "d8"), "--min-api", "26", "--lib", android, "--output", build / "dex",
        build / "classes.jar", *lib_jars)
    with zipfile.ZipFile(build / "unsigned.apk", "a", zipfile.ZIP_DEFLATED) as archive:
        archive.write(build / "dex" / "classes.dex", "classes.dex")

    print("[4/6] zipalign")
    run(exe(bt, "zipalign"), "-f", "4", build / "unsigned.apk", build / "aligned.apk")

    print("[5/6] sign")
    key = build_root / "debug.keystore"
    if not key.exists():
        run(exe(jdk / "bin", "keytool"), "-genkeypair", "-keystore", key, "-storepass", "android",
            "-keypass", "android", "-alias", "einkflash", "-keyalg", "RSA", "-keysize", "2048",
            "-validity", "10000", "-dname", "CN=EinkFlash Debug", "-noprompt")
    version = ET.parse(ROOT / "AndroidManifest.xml").getroot().attrib[ANDROID_NS + "versionName"]
    apk = dist / ("EinkFlash-" + version + ".apk")
    run(exe(bt, "apksigner"), "sign", "--ks", key, "--ks-key-alias", "einkflash",
        "--ks-pass", "pass:android", "--key-pass", "pass:android", "--out", apk, build / "aligned.apk")

    print("[6/6] verify")
    run(exe(bt, "apksigner"), "verify", "--verbose", apk)
    digest = hashlib.sha256(apk.read_bytes()).hexdigest()
    (dist / (apk.name + ".sha256")).write_text(digest + "  " + apk.name + "\n", encoding="utf-8")
    print("APK   :", apk)
    print("SIZE  : %.1f KB" % (apk.stat().st_size / 1024))
    print("SHA256:", digest)


if __name__ == "__main__":
    main()
