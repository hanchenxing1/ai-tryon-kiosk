#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""AI 智能试衣台（开源版）APK 构建脚本

只依赖 JDK + Android SDK（build-tools + platform）+ android/kotlindeps 里的 Kotlin 1.9.24 编译器，
不需要 Gradle。用法：
    python android/build.py
产物输出到 apk/AI-Tryon-Kiosk-v3.12.1-oss.apk
"""
import os
import shutil
import subprocess
import sys
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
MAIN = os.path.join(HERE, "app", "src", "main")
SRC = os.path.join(MAIN, "java", "com", "xingxing", "tryon")
LIBS = os.path.join(HERE, "kotlindeps")
BUILD = os.path.join(HERE, "build")
KS = os.path.join(HERE, "kiosk-oss-release.jks")
KS_PASS = os.environ.get("KS_PASS", "tryon123456")
KS_ALIAS = os.environ.get("KS_ALIAS", "kiosk")

KT_FILES = [
    "ServerConfig.kt", "MainActivity.kt", "VoiceBridge.kt", "RemoteControl.kt",
    "UpdateManager.kt", "BootReceiver.kt", "WatchdogReceiver.kt", "Tls.kt",
]


def find_sdk():
    for k in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        v = os.environ.get(k)
        if v and os.path.isdir(v):
            return v
    cand = os.path.join(os.environ.get("LOCALAPPDATA", ""), "Android", "Sdk")
    if os.path.isdir(cand):
        return cand
    sys.exit("找不到 Android SDK，请设置环境变量 ANDROID_HOME")


def run(cmd, cwd=None, check=True):
    print(">>", " ".join(os.path.basename(str(c)) if i == 0 else str(c) for i, c in enumerate(cmd)), flush=True)
    p = subprocess.run(cmd, cwd=cwd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    out = p.stdout.decode("utf-8", "replace")
    if out.strip():
        print(out[-4000:], flush=True)
    if check and p.returncode != 0:
        sys.exit("命令失败 (%d): %s" % (p.returncode, cmd[0]))
    return out


def pick(dirs, prefer):
    for p in prefer:
        if p in dirs:
            return p
    return sorted(dirs)[-1] if dirs else None


def main():
    sdk = find_sdk()
    bt_root = os.path.join(sdk, "build-tools")
    plat_root = os.path.join(sdk, "platforms")
    bt_ver = pick(os.listdir(bt_root), ["36.0.0", "35.0.0", "34.0.0"])
    plat = pick(os.listdir(plat_root), ["android-34", "android-35"])
    bt = os.path.join(bt_root, bt_ver)
    ajar = os.path.join(plat_root, plat, "android.jar")
    print("SDK=%s\nbuild-tools=%s\nplatform=%s" % (sdk, bt_ver, plat))

    if os.path.isdir(BUILD):
        shutil.rmtree(BUILD)
    for d in ("res", "classes", "dex", "gen"):
        os.makedirs(os.path.join(BUILD, d), exist_ok=True)

    # 1. aapt2 compile / link
    res_zip = os.path.join(BUILD, "res", "res.zip")
    run([os.path.join(bt, "aapt2.exe"), "compile", "--dir", os.path.join(MAIN, "res"), "-o", res_zip])
    base_apk = os.path.join(BUILD, "base.apk")
    run([os.path.join(bt, "aapt2.exe"), "link", "-o", base_apk, "-I", ajar,
         "--manifest", os.path.join(MAIN, "AndroidManifest.xml"), "-R", res_zip,
         "--java", os.path.join(BUILD, "gen"), "--auto-add-overlay"])

    # 2. kotlinc
    cp = ";".join(os.path.join(LIBS, f) for f in [
        "kotlin-compiler-embeddable-1.9.24.jar", "kotlin-stdlib-1.9.24.jar",
        "kotlin-reflect-1.9.24.jar", "kotlin-script-runtime-1.9.24.jar",
        "trove4j.jar", "annotations-13.0.jar"])
    classes = os.path.join(BUILD, "classes")
    cmd = ["java", "-Xmx1g", "-cp", cp, "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-reflect",
           "-jvm-target", "1.8", "-classpath", "%s;%s" % (ajar, os.path.join(LIBS, "kotlin-stdlib-1.9.24.jar")),
           "-d", classes] + [os.path.join(SRC, f) for f in KT_FILES]
    out = run(cmd, check=False)
    if "error:" in out or not os.path.isfile(os.path.join(classes, "com", "xingxing", "tryon", "MainActivity.class")):
        sys.exit("Kotlin 编译失败")
    print("kotlinc ok")

    # 3. jar -> d8
    classes_jar = os.path.join(BUILD, "classes.jar")
    with zipfile.ZipFile(classes_jar, "w", zipfile.ZIP_DEFLATED) as z:
        for dp, _, fns in os.walk(classes):
            for f in fns:
                p = os.path.join(dp, f)
                z.write(p, os.path.relpath(p, classes).replace(os.sep, "/"))
    dex_dir = os.path.join(BUILD, "dex")
    run([os.path.join(bt, "d8.bat"), "--min-api", "19", "--lib", ajar, "--output", dex_dir,
         classes_jar, os.path.join(LIBS, "kotlin-stdlib-1.9.24.jar")])

    # 4. 打包（base.apk + classes.dex + assets）
    unsigned = os.path.join(BUILD, "unsigned.apk")
    assets_dir = os.path.join(MAIN, "assets")
    with zipfile.ZipFile(base_apk) as zb:
        entries = [(n, zb.read(n)) for n in zb.namelist() if n != "classes.dex"]
    with zipfile.ZipFile(unsigned, "w", zipfile.ZIP_DEFLATED) as zn:
        for n, data in entries:
            zn.writestr(n, data)
        zn.write(os.path.join(dex_dir, "classes.dex"), "classes.dex")
        for dp, _, fns in os.walk(assets_dir):
            for f in fns:
                p = os.path.join(dp, f)
                zn.write(p, "assets/" + os.path.relpath(p, assets_dir).replace(os.sep, "/"))

    # 5. zipalign + 签名
    aligned = os.path.join(BUILD, "aligned.apk")
    run([os.path.join(bt, "zipalign.exe"), "-f", "-p", "4", unsigned, aligned])
    if not os.path.isfile(KS):
        run(["keytool", "-genkeypair", "-keystore", KS, "-alias", KS_ALIAS, "-keyalg", "RSA",
             "-keysize", "2048", "-validity", "10000", "-storepass", KS_PASS, "-keypass", KS_PASS,
             "-dname", "CN=AI Tryon Kiosk OSS, OU=OSS, O=OpenSource, C=CN"])
    signed = os.path.join(BUILD, "AI-Tryon-Kiosk-v3.12.1-oss.apk")
    run([os.path.join(bt, "apksigner.bat"), "sign", "--ks", KS, "--ks-key-alias", KS_ALIAS,
         "--ks-pass", "pass:" + KS_PASS, "--key-pass", "pass:" + KS_PASS, "--out", signed, aligned])
    run([os.path.join(bt, "apksigner.bat"), "verify", "--verbose", signed])

    out_dir = os.path.join(os.path.dirname(HERE), "apk")
    os.makedirs(out_dir, exist_ok=True)
    final = os.path.join(out_dir, os.path.basename(signed))
    shutil.copyfile(signed, final)
    print("BUILD OK ->", final, os.path.getsize(final), "bytes")


if __name__ == "__main__":
    main()
