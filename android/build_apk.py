# -*- coding: utf-8 -*-
"""
AlterDrop - Android APK Build & Sign Script (zero-Gradle, SDK 34 + JDK 21)
"""
import os
import shutil
import subprocess
import zipfile

ROOT_DIR = r"C:\Users\Mahmud\.gemini\antigravity\scratch\alterdrop"
ANDROID_DIR = os.path.join(ROOT_DIR, "android")
APP_DIR = os.path.join(ANDROID_DIR, "app")
SRC_DIR = os.path.join(APP_DIR, "src", "main")
JAVA_SRC = os.path.join(SRC_DIR, "java")
RES_DIR = os.path.join(SRC_DIR, "res")
ASSETS_DIR = os.path.join(SRC_DIR, "assets")
MANIFEST = os.path.join(SRC_DIR, "AndroidManifest.xml")

BUILD_DIR = os.path.join(ANDROID_DIR, "build_tmp")
OUT_DIR = os.path.join(ROOT_DIR, "dist", "android")
os.makedirs(BUILD_DIR, exist_ok=True)
os.makedirs(OUT_DIR, exist_ok=True)

JAVA_HOME = r"C:\Users\Mahmud\.vscode\extensions\redhat.java-1.56.0-win32-x64\jre\21.0.12.1-win32-x86_64"
SDK_DIR = r"C:\Users\Mahmud\AndroidSdk"
BUILD_TOOLS = os.path.join(SDK_DIR, "build-tools", "34.0.0")

AAPT2 = os.path.join(BUILD_TOOLS, "aapt2.exe")
D8 = os.path.join(BUILD_TOOLS, "d8.bat")
ZIPALIGN = os.path.join(BUILD_TOOLS, "zipalign.exe")
APKSIGNER = os.path.join(BUILD_TOOLS, "apksigner.bat")
ANDROID_JAR = os.path.join(SDK_DIR, "platforms", "android-34", "android.jar")
JAVAC = os.path.join(JAVA_HOME, "bin", "javac.exe")
JAR = os.path.join(JAVA_HOME, "bin", "jar.exe")
JARSIGNER = os.path.join(JAVA_HOME, "bin", "jarsigner.exe")
KEYTOOL = os.path.join(JAVA_HOME, "bin", "keytool.exe")

ENV = os.environ.copy()
ENV["JAVA_HOME"] = JAVA_HOME
ENV["ANDROID_HOME"] = SDK_DIR
ENV["PATH"] = os.path.join(JAVA_HOME, "bin") + ";" + ENV.get("PATH", "")

# Sync shared UI HTML before packaging
shared_ui = os.path.join(ROOT_DIR, "shared", "index.html")
os.makedirs(ASSETS_DIR, exist_ok=True)
shutil.copyfile(shared_ui, os.path.join(ASSETS_DIR, "index.html"))

KEYSTORE = os.path.join(ANDROID_DIR, "alterdrop-release.jks")
ALIAS = "alterdrop"
STOREPASS = "alterdrop2026"
KEYPASS = "alterdrop2026"

if not os.path.exists(KEYSTORE):
    subprocess.run([
        KEYTOOL, "-genkeypair", "-v",
        "-keystore", KEYSTORE,
        "-alias", ALIAS,
        "-keyalg", "RSA",
        "-keysize", "2048",
        "-validity", "10000",
        "-storepass", STOREPASS,
        "-keypass", KEYPASS,
        "-dname", "CN=AlterDrop, OU=App, O=AlterDrop, L=Dhaka, ST=Dhaka, C=BD"
    ], check=True, env=ENV)

RES_ZIP = os.path.join(BUILD_DIR, "resources.zip")
if os.path.exists(RES_ZIP):
    os.remove(RES_ZIP)
subprocess.run([AAPT2, "compile", "--dir", RES_DIR, "-o", RES_ZIP], check=True, env=ENV)

GEN_DIR = os.path.join(BUILD_DIR, "gen")
shutil.rmtree(GEN_DIR, ignore_errors=True)
os.makedirs(GEN_DIR, exist_ok=True)

UNALIGNED_APK = os.path.join(BUILD_DIR, "unaligned.apk")
if os.path.exists(UNALIGNED_APK):
    os.remove(UNALIGNED_APK)

subprocess.run([
    AAPT2, "link",
    "-I", ANDROID_JAR,
    "-A", ASSETS_DIR,
    "--manifest", MANIFEST,
    "--java", GEN_DIR,
    "-o", UNALIGNED_APK,
    RES_ZIP,
    "--auto-add-overlay"
], check=True, env=ENV)

CLASSES_DIR = os.path.join(BUILD_DIR, "classes")
shutil.rmtree(CLASSES_DIR, ignore_errors=True)
os.makedirs(CLASSES_DIR, exist_ok=True)

java_files = []
for base in (JAVA_SRC, GEN_DIR):
    for root, _, files in os.walk(base):
        for f in files:
            if f.endswith(".java"):
                java_files.append(os.path.join(root, f))

subprocess.run([
    JAVAC,
    "-Xlint:-options",
    "-parameters",
    "-source", "8",
    "-target", "8",
    "-bootclasspath", ANDROID_JAR,
    "-d", CLASSES_DIR
] + java_files, check=True, env=ENV)
print(f"Compiled {len(java_files)} Java files.")

DEX_DIR = os.path.join(BUILD_DIR, "dex")
shutil.rmtree(DEX_DIR, ignore_errors=True)
os.makedirs(DEX_DIR, exist_ok=True)

CLASSES_JAR = os.path.join(BUILD_DIR, "classes.jar")
if os.path.exists(CLASSES_JAR):
    os.remove(CLASSES_JAR)
subprocess.run([JAR, "cf", CLASSES_JAR, "-C", CLASSES_DIR, "."], check=True, env=ENV)

subprocess.run([
    D8,
    "--min-api", "24",
    "--lib", ANDROID_JAR,
    "--output", DEX_DIR,
    CLASSES_JAR
], check=True, env=ENV, shell=True)

with zipfile.ZipFile(UNALIGNED_APK, "a") as apk_zip:
    apk_zip.write(os.path.join(DEX_DIR, "classes.dex"), "classes.dex", compress_type=zipfile.ZIP_STORED)

ALIGNED_APK = os.path.join(BUILD_DIR, "aligned.apk")
if os.path.exists(ALIGNED_APK):
    os.remove(ALIGNED_APK)
subprocess.run([ZIPALIGN, "-p", "-f", "4", UNALIGNED_APK, ALIGNED_APK], check=True, env=ENV)

FINAL_APK = os.path.join(OUT_DIR, "AlterDrop.apk")
if os.path.exists(FINAL_APK):
    os.remove(FINAL_APK)

subprocess.run([
    APKSIGNER, "sign",
    "--ks", KEYSTORE,
    "--ks-pass", f"pass:{STOREPASS}",
    "--key-pass", f"pass:{KEYPASS}",
    "--ks-key-alias", ALIAS,
    "--min-sdk-version", "24",
    "--v1-signing-enabled", "true",
    "--v2-signing-enabled", "true",
    "--v3-signing-enabled", "true",
    "--out", FINAL_APK,
    ALIGNED_APK
], check=True, env=ENV, shell=True)

subprocess.run([ZIPALIGN, "-c", "-v", "4", FINAL_APK], check=True, env=ENV)

verify = subprocess.run([
    APKSIGNER, "verify", "--verbose", "--min-sdk-version", "24", FINAL_APK
], capture_output=True, text=True, env=ENV, shell=True)
print(verify.stdout)
if verify.returncode != 0:
    print(verify.stderr)
    raise SystemExit(verify.returncode)

print(f"SUCCESS: {FINAL_APK} ({os.path.getsize(FINAL_APK)} bytes)")
