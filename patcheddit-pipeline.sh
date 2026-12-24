#!/bin/bash
# Option-2 pipeline: apply the patcheddit (Morphe) patch bundle to the ForYou fork,
# keeping it a separate app under com.rubenmayayo.reddit.foryou.
#
# Why the dance: patcheddit's patches only match package com.rubenmayayo.reddit exactly,
# but at RUNTIME their settings menu and helpers compare context.packageName against that
# literal — a renamed app gets the generic settings variant and loses some Boost-specific
# UI polish (accepted tradeoff, decided 2026-12-23).
#
# Steps: (1) fork apk -> stock-pkg copy (apktool manifest edit, dex pass-through)
#        (2) morphe-desktop CLI patch (signed with our keystore)
#        (3) rename back to .foryou with the STRICT whitelist transform below, re-sign, install.
#
# Manifest transform rules (each learned the hard way — a crash per violation):
#  RENAME: package=, targetPackage=, android:authorities (KEEP suffixes — dropping
#          ".firebaseinitprovider" collides providers and kills Firebase init),
#          permission/uses-permission names (the *_PERMISSION pattern).
#  KEEP STOCK: every android:name (components AND boost theme metadata keys),
#          android:value — ActiveAndroid's model list lives here ("com.rubenmayayo.reddit.aa.User,…"
#          → renaming NPEs ModelInfo.scanForModelClasses at provider attach),
#          parentActivityName, targetActivity (rename → INSTALL_PARSE_FAILED or ClassNotFound).
set -euo pipefail
cd "$(dirname "$0")"
export JAVA_HOME=${JAVA_HOME:-/opt/homebrew/opt/openjdk}
export ANDROID_HOME=${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}
BT="$ANDROID_HOME/build-tools/35.0.0"
MORPHE_CLI=${MORPHE_CLI:-/tmp/morphe-desktop-all.jar}          # github MorpheApp/morphe-desktop v2.8.0
BUNDLE=${BUNDLE:-/tmp/patches.mpp}                              # wchill/patcheddit release v2.7.0 patches-2.7.0.mpp
KS=foryou.keystore
IN=${1:-boost-foryou-1.14.5-parallel.apk}                       # base must be current ./build.sh output
OUT=$(pwd)/boost-foryou-1.14.5-morphe.apk
T=/tmp/patcheddit-work; rm -rf $T; mkdir $T

# 1) stock-package copy (sed strips .foryou ONLY from pkg-derived strings; dex untouched)
apktool d -f --no-src -o $T/forkpkg "$IN" >/dev/null
sed -i '' 's/com\.rubenmayayo\.reddit\.foryou/com.rubenmayayo.reddit/g' $T/forkpkg/AndroidManifest.xml
apktool b -o $T/fork-stock.apk $T/forkpkg >/dev/null
python3 -c "
import zipfile;z=zipfile.ZipFile('$T/fork-stock.apk')
assert b'user-logged-in' in z.read('classes3.dex')" || { echo 'base missing ForYou dex'; exit 1; }

# 2) patch (default-on set, 44 Boost fixes; -e/-d flags can tune; --exclusive + -e for a curated set)
"$JAVA_HOME/bin/java" -jar "$MORPHE_CLI" patch -p "$BUNDLE" \
  --keystore "$KS" --keystore-password android --keystore-entry-alias boostforyou --keystore-entry-password android \
  -o $T/fork-morphe.apk $T/fork-stock.apk

# 3) rename back under strict whitelist, sign, install
apktool d -f --no-src -o $T/mfor $T/fork-morphe.apk >/dev/null
# 3b) resource intents: the Patcheddit entry preference XMLs carry
# <intent android:targetPackage="com.rubenmayayo.reddit"> — under the renamed
# package these launch into STORE BOOST (ActivityNotFoundException on menu tap;
# pref_headers_v2 is a latent pre-morphe case of the same bug). Rename them too.
find $T/mfor/res/xml -name '*.xml' -exec sed -i '' 's/targetPackage="com\.rubenmayayo\.reddit"/targetPackage="com.rubenmayayo.reddit.foryou"/g' {} +
python3 - <<'EOF'
import re
PKG='com.rubenmayayo.reddit'; NEW=PKG+'.foryou'
p='/tmp/patcheddit-work/mfor/AndroidManifest.xml'; s=open(p).read()
s=s.replace('package="%s"'%PKG,'package="%s"'%NEW)
s=s.replace('android:targetPackage="%s"'%PKG,'android:targetPackage="%s"'%NEW)
def fixauth(m):
    out=[]
    for t in m.group(1).split(','):
        t=t.strip()
        if t==PKG: out.append(NEW)
        elif t.startswith(PKG+'.'): out.append(NEW+t[len(PKG):])
        else: out.append(t)
    return 'android:authorities="%s"'%','.join(out)
s=re.sub(r'android:authorities="([^"]+)"', fixauth, s)
s=re.sub(r'android:name="(com\.rubenmayayo\.reddit[^"]*)"',
         lambda m: 'android:name="%s"'%(NEW+m.group(1)[len(PKG):])
           if (m.group(1).endswith('_PERMISSION') or '.permission' in m.group(1) or '.DYNAMIC_' in m.group(1))
           else m.group(0), s)
assert 'foryou.foryou' not in s
open(p,'w').write(s)
EOF
apktool b -o $T/foryou-morphe.apk $T/mfor >/dev/null
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --ks-key-alias boostforyou \
    --out "$OUT" "$T/foryou-morphe.apk"

# 4) constants fix: the extension dex hard-codes the stock package at five
# sites — the Patcheddit menu picks its generic info-sheet variant without
# this, and resource-ID lookups silently no-op (renamed-package handling).
# Rewrite the stock-package literal to .foryou in EVERY dex holding Morphe
# extension classes (the extension dexes hard-code the package at resource/
# activity lookups; renamed package without this = generic menu + silent
# no-ops). The app's own dexes must NOT get this: their string pool doubles
# as class descriptors. Morphe splits the extension across dexes, so scan
# them all. Only dexes that actually contain app/morphe classes are touched;
# the app's own dexes are skipped entirely.
SMALIJ="tools/smali-asm.jar:tools/smali-dexlib2.jar:tools/smali-util.jar:tools/jcommander.jar:tools/guava.jar:tools/antlr-runtime-3.5.2.jar:tools/ST4-4.0.8.jar"
TOTAL_FIXED=0
for DEX in $(unzip -Z1 "$OUT" | grep -E '^classes[0-9]*\.dex$'); do
  [ "$DEX" = "classes.dex" ] && continue
  rm -rf $T/dex && mkdir $T/dex && (cd $T/dex && unzip -qo "$OUT" "$DEX")
  "$JAVA_HOME/bin/java" -cp "tools/smali-baksmali.jar:tools/smali-dexlib2.jar:tools/smali-util.jar:tools/jcommander.jar:tools/guava.jar" com.android.tools.smali.baksmali.Main d $T/dex/$DEX -o $T/dex/sm
  # extension dex = contains app/morphe classes
  if ! grep -rlq 'app/morphe' $T/dex/sm --include='*.smali'; then continue; fi
  N=$(grep -rn '"com\.rubenmayayo\.reddit"' $T/dex/sm --include='*.smali' | wc -l | tr -d ' ')
  echo "  $DEX: extension dex, $N literal site(s) to fix"
  if [ "$N" -gt 0 ]; then
    grep -rl '"com\.rubenmayayo\.reddit"' $T/dex/sm --include='*.smali' | xargs sed -i '' 's/"com\.rubenmayayo\.reddit"/"com.rubenmayayo.reddit.foryou"/'
    "$JAVA_HOME/bin/java" -cp "$SMALIJ" com.android.tools.smali.smali.Main a $T/dex/sm -o $T/dex/$DEX
    (cd $T/dex && zip -q "$OUT" "$DEX")   # entry-replace: keeps other entries' compression (stored .so!)
    TOTAL_FIXED=$((TOTAL_FIXED + N))
  fi
done
test "$TOTAL_FIXED" -gt 0 || { echo "no extension literals were fixed — dex layout changed, review by hand"; exit 1; }
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --ks-key-alias boostforyou \
    --out "$OUT" "$OUT"
python3 -c "
import zipfile;z=zipfile.ZipFile('$OUT')
ds=[n for n in z.namelist() if n.startswith('classes')]
print('OK:', sorted(ds))
"
"$BT/apksigner" verify "$OUT"
python3 -c "
import zipfile;z=zipfile.ZipFile('$OUT')
ds=[n for n in z.namelist() if n.startswith('classes')]
assert any(b'user-logged-in' in z.read(n) for n in ds), 'ForYou dex lost in patch output!'
print('OK:', sorted(ds))"
echo "Now: adb install -r $OUT   (then: first-launch onboarding; log in to rearm For You)"
# sha256: $(shasum -a 256 "$OUT")
