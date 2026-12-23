#!/bin/bash
# Rebuild boost-foryou from foryou-source onto the stock-Boost smali base.
# Verified working state: Dec 23, For You hot feed + 48-pattern filter, no crash.
# Usage: ./build.sh [output.apk]   (default: boost-foryou-build.apk)
#
# Pipeline: javac (stub signatures must match the PLATFORM classes exactly —
# d8/ART links against android's real org.json, okhttp comes from the app)
# -> d8 -> replace classes3.dex inside the checked-in base apk -> sign -> verify.
set -euo pipefail
cd "$(dirname "$0")"

export JAVA_HOME=${JAVA_HOME:-/opt/homebrew/opt/openjdk}
export ANDROID_HOME=${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}
BT="$ANDROID_HOME/build-tools/35.0.0"
AJ="$ANDROID_HOME/platforms/android-34/android.jar"
KS=foryou.keystore                      # cert SHA256 C1:BB:4D:1B:… = all installed builds; needed for adb install -r
OUT=${1:-boost-foryou-build.apk}

test -x "$BT/d8" || { echo "build-tools 35.0.0 missing: sdkmanager --sdk_root=\$ANDROID_HOME 'build-tools;35.0.0' 'platforms;android-34'"; exit 1; }
test -f "$AJ"   || { echo "platforms;android-34 missing"; exit 1; }

# The base apk is the 1.14.5 smali-patched Boost carrying classes.dex/classes2.dex;
# classes3.dex (this project) is replaced wholesale on every build.
BASE=boost-foryou-1.14.5-parallel.apk

rm -rf out dexout
mkdir -p out dexout
# -source/-target 8 with -bootclasspath android.jar (JDK 27 javac rejects --release with bootclasspath)
"$JAVA_HOME/bin/javac" -source 8 -target 8 -nowarn -bootclasspath "$AJ" -d out \
    $(find foryou-source -name '*.java')
# Assert, don't assume: a partial javac run once shipped a dex missing the
# interceptor while every downstream step still passed.
test -f out/com/rubenmayayo/reddit/foryou/ForYouInterceptor.class || { echo "COMPILE FAILED"; exit 1; }

# Only the foryou package belongs in classes3.dex. The stub trees (android/*,
# okhttp3/*, org/json, reddit/MyApplication, reddit/ui/activities) are
# compile-time scaffolding: ART would ignore their duplicate definitions, but
# the Morphe patcher binds method lookups to whichever copy it indexes first
# and dies on the stubs ("Missing Boost adapter method: MyApplication.
# attachBaseContext").
D8IN=$(find out -name '*.class' -path '*reddit/foryou/*')
test -n "$D8IN" || { echo "no foryou classes for d8"; exit 1; }
"$BT/d8" --release --min-api 21 --lib "$AJ" --output dexout $D8IN
mv dexout/classes.dex dexout/classes3.dex

cp "$BASE" "$OUT.tmp"
(cd dexout && zip -q "../$OUT.tmp" classes3.dex)
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --ks-key-alias boostforyou \
    --out "$OUT" "$OUT.tmp"
rm -f "$OUT.tmp"
"$BT/apksigner" verify "$OUT"

python3 - "$OUT" <<'EOF'
import sys, zipfile
z = zipfile.ZipFile(sys.argv[1])
d = z.read('classes3.dex')
for s in (b'user-logged-in', b'interest-home-feed', b'/api/info.json', b'webClient', b'session probe: '):
    assert s in d, f"missing {s!r} in classes3.dex"
print("DEX-VERIFIED", len(d), "bytes")
EOF
echo "OK: $OUT"
# sha256: $(shasum -a 256 "$OUT")
