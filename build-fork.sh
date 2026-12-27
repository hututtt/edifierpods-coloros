#!/bin/bash
set -e
cd "$(dirname "$0")"
# 本地工具链路径按需修改；签名密钥通过环境变量传入，切勿把密钥/口令提交进仓库
export JAVA_HOME=${JAVA_HOME:-$HOME/workspace/edifier-hyperos/toolchain/jdk21}
SDK=${ANDROID_SDK:-$HOME/workspace/edifier-hyperos/toolchain/sdk}
BT=$SDK/build-tools/36.0.0
ANDROID_JAR=$(ls $SDK/platforms/*/android.jar | head -1)
echo "android.jar: $ANDROID_JAR"
rm -rf build && mkdir -p build/stubs build/gen build/classes build/dex out
find compile-stubs -name '*.java' > build/stub-sources.txt
$JAVA_HOME/bin/javac -encoding UTF-8 -source 11 -target 11 -Xlint:-options -cp "$ANDROID_JAR" -d build/stubs @build/stub-sources.txt
$BT/aapt2 compile --dir app/src/main/res -o build/res.zip
$BT/aapt2 link -I "$ANDROID_JAR" --manifest app/src/main/AndroidManifest.xml --java build/gen --auto-add-overlay -o build/unsigned.apk build/res.zip
find app/src/main/java build/gen -name '*.java' > build/sources.txt
$JAVA_HOME/bin/javac -encoding UTF-8 -source 11 -target 11 -Xlint:-options -cp "$ANDROID_JAR:build/stubs" -d build/classes @build/sources.txt
$JAVA_HOME/bin/jar cf build/app-classes.jar -C build/classes .
$JAVA_HOME/bin/java -cp $BT/lib/d8.jar com.android.tools.r8.D8 --release --min-api 26 --lib "$ANDROID_JAR" --classpath build/stubs --output build/dex build/app-classes.jar
python3 - <<'PY'
import zipfile, os
apk="build/unsigned.apk"; tmp=apk+".tmp"; res="app/src/main/resources"
with zipfile.ZipFile(apk) as zin, zipfile.ZipFile(tmp,"w") as zout:
    for info in zin.infolist():
        if info.filename=="classes.dex" or info.filename.startswith("META-INF/xposed/") or info.filename.startswith("oss_assets/"):
            continue
        data=zin.read(info.filename)
        ct=zipfile.ZIP_STORED if info.filename=="resources.arsc" else info.compress_type
        zi=zipfile.ZipInfo(info.filename); zi.compress_type=ct
        zout.writestr(zi,data,compress_type=ct)
    zout.writestr("classes.dex",open("build/dex/classes.dex","rb").read(),compress_type=zipfile.ZIP_STORED)
    for n in ("edifier_official_catalog.json","edifier_series_catalog.json"):
        p=os.path.join(res,n)
        if os.path.isfile(p): zout.writestr(n,open(p,"rb").read(),compress_type=zipfile.ZIP_DEFLATED)
    oss=os.path.join(res,"oss_assets")
    if os.path.isdir(oss):
        for fn in sorted(os.listdir(oss)):
            zout.writestr("oss_assets/"+fn,open(os.path.join(oss,fn),"rb").read(),compress_type=zipfile.ZIP_STORED)
    xd=os.path.join(res,"META-INF","xposed")
    for fn in sorted(os.listdir(xd)):
        zout.writestr("META-INF/xposed/"+fn,open(os.path.join(xd,fn),"rb").read(),compress_type=zipfile.ZIP_DEFLATED)
os.replace(tmp,apk)
print("packaged")
PY
$BT/zipalign -f -p 4 build/unsigned.apk build/aligned.apk
OUT=${OUT:-out/EdifierPods-ColorOS-fork-v1.0.5-fork4.apk}
: "${KS_PATH:?请设置 KS_PATH 为签名 keystore 路径}"; : "${KS_PASS:?请设置 KS_PASS 为 keystore 口令}"
$JAVA_HOME/bin/java -jar $BT/lib/apksigner.jar sign --ks "$KS_PATH" --ks-key-alias "${KS_ALIAS:-edifierpods}" --ks-pass "pass:$KS_PASS" --key-pass "pass:${KEY_PASS:-$KS_PASS}" --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true --out "$OUT" build/aligned.apk
$JAVA_HOME/bin/java -jar $BT/lib/apksigner.jar verify --print-certs "$OUT" | head -5
ls -lh "$OUT"; sha256sum "$OUT"
