#!/bin/bash
# Build the LSPosed module APK that keeps OCar's connect engine alive.
set -e
export MSYS_NO_PATHCONV=1
SDK="C:/Users/Mr-DCP/AppData/Local/Android/Sdk"
BT="$SDK/build-tools/37.0.0"
AJ="$SDK/platforms/android-37.0/android.jar"
ROOT="G:/CarPlay/xposed"
OUT="$ROOT/build"
rm -rf "$OUT"
mkdir -p "$OUT/stubs" "$OUT/classes" "$OUT/dex"

echo "[1/5] compile stubs"
javac -encoding UTF-8 -d "$OUT/stubs" $(find "$ROOT/stubs" -name '*.java')

echo "[2/5] compile module"
javac -encoding UTF-8 -source 11 -target 11 -nowarn -cp "$OUT/stubs;$AJ" -d "$OUT/classes" $(find "$ROOT/src" -name '*.java')

echo "[3/5] dex"
"$BT/d8.bat" --lib "$AJ" --min-api 29 --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')

echo "[4/5] aapt2 link"
"$BT/aapt2.exe" compile --dir "$ROOT/res" -o "$OUT/res.zip"
"$BT/aapt2.exe" link -o "$OUT/base.apk" -I "$AJ" \
  --manifest "$ROOT/AndroidManifest.xml" -A "$ROOT/assets" "$OUT/res.zip" \
  --min-sdk-version 29 --target-sdk-version 34

echo "[5/5] add dex + zipalign + sign"
python - "$OUT/base.apk" "$OUT/dex/classes.dex" "$OUT/unaligned.apk" <<'PY'
import sys, zipfile
base, dex, out = sys.argv[1], sys.argv[2], sys.argv[3]
with zipfile.ZipFile(base) as zin, zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as zout:
    for item in zin.infolist():
        zout.writestr(item, zin.read(item.filename))
    zout.write(dex, "classes.dex")
PY
"$BT/zipalign.exe" -f -p 4 "$OUT/unaligned.apk" "$OUT/aligned.apk"
"$BT/apksigner.bat" sign --ks "C:/Users/Mr-DCP/.android/debug.keystore" \
  --ks-pass pass:android --key-pass pass:android --ks-key-alias androiddebugkey \
  --out "$ROOT/ocarhook.apk" "$OUT/aligned.apk"
"$BT/apksigner.bat" verify --verbose "$ROOT/ocarhook.apk" | head -5
ls -la "$ROOT/ocarhook.apk"
