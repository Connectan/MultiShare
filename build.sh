#!/bin/sh
# Gradle不要のビルド
set -e
cd "$(dirname "$0")"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
BT="$SDK/build-tools/35.0.0"
JAR="$SDK/platforms/android-35/android.jar"
rm -rf build && mkdir -p build/classes build/dex
"$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -o build/base.apk -I "$JAR" --manifest AndroidManifest.xml --rename-manifest-package com.connectan.multishare --java build/gen build/res.zip
javac -nowarn -encoding utf-8 --release 8 -cp "$JAR" -d build/classes src/app/multishare/*.java build/gen/app/multishare/R.java
"$BT/d8" --min-api 26 --lib "$JAR" --output build/dex $(find build/classes -name '*.class')
(cd build/dex && zip -q ../base.apk classes.dex)
"$BT/zipalign" -f 4 build/base.apk build/aligned.apk
# 署名鍵は初回に生成(更新インストールには同じ鍵が必要なので削除しないこと)
[ -f debug.keystore ] || keytool -genkeypair -keystore debug.keystore -storepass android -keypass android \
  -alias key -keyalg RSA -validity 10000 -dname CN=MultiShare
"$BT/apksigner" sign --ks debug.keystore --ks-pass pass:android --out MultiShare.apk build/aligned.apk
"$BT/apksigner" verify MultiShare.apk && ls -l MultiShare.apk
