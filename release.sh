#!/usr/bin/env bash
# Publishes a version on GitHub, with the signed APK to download.
#   ./release.sh 0.2.0 [notes.md]    tests, builds, signs, tags and publishes
#   ./release.sh --build             tests, builds and signs only: nothing is published
# Needs the signing/ folder, which is not in git: without that key, updates no longer install over the app.
set -euo pipefail
cd "$(dirname "$0")"
die() { echo "release: $*" >&2; exit 1; }
gradle=app/build.gradle.kts; out=build/release; apk=$out/AutoDroid.apk
now=$(sed -n 's/.*versionName = "\(.*\)"/\1/p' $gradle); code=$(sed -n 's/.*versionCode = \([0-9]*\)/\1/p' $gradle)
export JAVA_HOME="$PWD/.toolchain/jdk"; bt=$(ls -d .toolchain/sdk/build-tools/* | sort -V | tail -1)
[ -f signing/keystore.properties ] || die "signing/ is missing"

[ $# -ge 1 ] || die "usage: ./release.sh <version> [notes.md] | --build"
v=$1; notes=${2:-}; publish=true
if [ "$v" = --build ]; then publish=false; v=$now; else
  [[ $v =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || die "the version must look like 1.2.3"
  [ -z "$notes" ] || [ -f "$notes" ] || die "$notes does not exist"
  [ "$(git branch --show-current)" = main ] || die "switch to main first"
  [ -z "$(git status --porcelain)" ] || die "there are uncommitted changes"
  git fetch -q --tags origin; [ "$(git rev-parse HEAD)" = "$(git rev-parse origin/main)" ] || die "main and GitHub differ: pull or push first"
  ! git rev-parse -q --verify "refs/tags/v$v" >/dev/null || die "v$v already exists"
  gh auth status >/dev/null 2>&1 || die "gh is not signed in"
  if [ "$v" != "$now" ]; then
    [ "$(printf '%s\n' "$now" "$v" | sort -V | tail -1)" = "$v" ] || die "$v is older than $now"
    code=$((code + 1)); trap 'git checkout -q -- $gradle' EXIT
    sed -i "s/versionName = \".*\"/versionName = \"$v\"/; s/versionCode = [0-9]*/versionCode = $code/" $gradle
  fi
fi

echo "AutoDroid $v ($code): tests and build"
./build.sh --parallel :app:testDebugUnitTest :app:assembleRelease
mkdir -p $out; rm -f $out/*
# The lineage lets copies signed with the previous key update without losing data.
KEY_PASS=$(sed -n 's/^password=//p' signing/keystore.properties); export KEY_PASS
"$bt/apksigner" sign --v1-signing-enabled false --v2-signing-enabled false --rotation-min-sdk-version 28 --lineage signing/release.lineage \
  --ks signing/previous.keystore --ks-key-alias androiddebugkey --ks-pass pass:android \
  --next-signer --ks signing/release.keystore --ks-key-alias autodroid --ks-pass env:KEY_PASS \
  --out $apk app/build/outputs/apk/release/app-release.apk 2>/dev/null
unset KEY_PASS; rm -f $apk.idsig
"$bt/apksigner" verify --print-certs $apk 2>/dev/null | grep -q 'CN=AutoDroid' || die "the APK is not signed with the release key"
info=$("$bt/aapt2" dump badging $apk)
grep -q "versionCode='$code' versionName='$v'" <<< "$info" || die "wrong version inside the APK"
! grep -q application-debuggable <<< "$info" || die "the APK is a debug build"
(cd $out && sha256sum AutoDroid.apk > AutoDroid.apk.sha256)
$publish || { echo "Ready, not published: $apk"; exit 0; }

if [ -z "$notes" ]; then
  notes=$out/notes.md; prev=$(git describe --tags --abbrev=0 2>/dev/null || true)
  git log --no-merges --format='- %s' ${prev:+"$prev.."}HEAD > $notes
fi
[ -z "$(git status --porcelain $gradle)" ] || git commit -q -m "Release $v" $gradle
trap - EXIT
git tag -a "v$v" -m "AutoDroid $v"
git push -q --atomic origin main "v$v"
gh release create "v$v" $apk $apk.sha256 --verify-tag --title "AutoDroid $v" --notes-file "$notes"
