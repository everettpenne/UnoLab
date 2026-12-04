#!/bin/sh
# Fetches what dictation needs and the repository does not hold: sherpa-onnx's prebuilt Android libraries (arm64-v8a only), the Moonshine
# English speech models (tiny and base; app/build.gradle.kts picks which goes in the APK) and the Silero voice-activity model. Every file comes
# from sherpa-onnx's own GitHub releases, pinned by name, size and SHA-256 and checked before anything is unpacked. Nothing downloaded is ever
# run: the archives are only unpacked, and only data and .so files are copied out.
#
# Everything lands under third_party/speech/ (git-ignored):
#   downloads/          the archives as fetched
#   unpacked/           the archives unpacked (scratch)
#   jniLibs/arm64-v8a/  libsherpa-onnx-jni.so, libonnxruntime.so
#   assets-tiny/speech/ and assets-base/speech/   one Moonshine model each, with silero_vad.onnx
#
# Run from anywhere: scripts/fetch-speech.sh. Safe to run again; files already fetched and correct are kept.
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
OUT="$ROOT/third_party/speech"
DL="$OUT/downloads"
RELEASES="https://github.com/k2-fsa/sherpa-onnx/releases/download"

# name | url | size in bytes | sha256
FILES="
sherpa-onnx-v2.0.3-android.tar.bz2|$RELEASES/v2.0.3/sherpa-onnx-v2.0.3-android.tar.bz2|47988767|2a30b222abae6d5cf544df4a1c27944279449c25dbb9c755097189cb45db1df0
sherpa-onnx-moonshine-base-en-quantized-2026-02-27.tar.bz2|$RELEASES/asr-models/sherpa-onnx-moonshine-base-en-quantized-2026-02-27.tar.bz2|111266225|43232c1d13013d37317163baec3135bd771a186a4356f28c889bab453bb0e891
sherpa-onnx-moonshine-tiny-en-quantized-2026-02-27.tar.bz2|$RELEASES/asr-models/sherpa-onnx-moonshine-tiny-en-quantized-2026-02-27.tar.bz2|29858559|9ec31b342d8fa3240c3b81b8f82e1cf7e3ac467c93ca5a999b741d5887164f8d
silero_vad.onnx|$RELEASES/asr-models/silero_vad.onnx|643854|9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6
"

sha() { shasum -a 256 "$1" | cut -d' ' -f1; }
size() { stat -f%z "$1" 2>/dev/null || stat -c%s "$1"; }

mkdir -p "$DL"
echo "$FILES" | while IFS='|' read -r name url bytes sum; do
    [ -n "$name" ] || continue
    file="$DL/$name"
    if [ -f "$file" ] && [ "$(sha "$file")" = "$sum" ]; then echo "have $name"; continue; fi
    echo "fetching $name"
    rm -f "$file.part"
    curl -fL --proto '=https' --tlsv1.2 --retry 3 -o "$file.part" "$url"
    [ "$(size "$file.part")" = "$bytes" ] || { echo "$name: size $(size "$file.part"), expected $bytes" >&2; rm -f "$file.part"; exit 1; }
    [ "$(sha "$file.part")" = "$sum" ] || { echo "$name: SHA-256 $(sha "$file.part"), expected $sum" >&2; rm -f "$file.part"; exit 1; }
    mv "$file.part" "$file"
done

# Unpack into a fresh scratch folder. Archive paths are checked first: nothing absolute and no "..".
rm -rf "$OUT/unpacked"; mkdir -p "$OUT/unpacked"
for a in sherpa-onnx-v2.0.3-android sherpa-onnx-moonshine-base-en-quantized-2026-02-27 sherpa-onnx-moonshine-tiny-en-quantized-2026-02-27; do
    if tar -tjf "$DL/$a.tar.bz2" | grep -qE '(^/|(^|/)\.\.(/|$))'; then echo "$a: unsafe path in archive" >&2; exit 1; fi
    mkdir -p "$OUT/unpacked/$a"
    tar -xjf "$DL/$a.tar.bz2" -C "$OUT/unpacked/$a" --no-same-owner --no-same-permissions
done

# The two libraries dictation uses, arm64 only. The app's own libc++_shared.so (from the NDK, for llama.cpp) is used, not the archive's.
rm -rf "$OUT/jniLibs"; mkdir -p "$OUT/jniLibs/arm64-v8a"
for so in libsherpa-onnx-jni.so libonnxruntime.so; do
    src=$(find "$OUT/unpacked/sherpa-onnx-v2.0.3-android" -path '*arm64-v8a*' -name "$so" -type f | head -1)
    [ -n "$src" ] || { echo "$so not found in the Android archive" >&2; exit 1; }
    cp "$src" "$OUT/jniLibs/arm64-v8a/$so"
done

# One asset folder per model size, so the build picks one with a single word. Only the .onnx/.ort weights and tokens are taken; the archives'
# test WAVs are kept aside in test-wavs/ for the instrumented test (they are not put in the APK).
for s in tiny base; do
    dir=$(find "$OUT/unpacked/sherpa-onnx-moonshine-$s-en-quantized-2026-02-27" -mindepth 1 -maxdepth 1 -type d | head -1)
    rm -rf "$OUT/assets-$s"; mkdir -p "$OUT/assets-$s/speech/moonshine" "$OUT/test-wavs/$s"
    find "$dir" -maxdepth 1 -type f \( -name '*.onnx' -o -name '*.ort' -o -name 'tokens.txt' \) -exec cp {} "$OUT/assets-$s/speech/moonshine/" \;
    cp "$DL/silero_vad.onnx" "$OUT/assets-$s/speech/silero_vad.onnx"
    [ -d "$dir/test_wavs" ] && cp "$dir"/test_wavs/* "$OUT/test-wavs/$s/" 2>/dev/null || true
    echo "assets-$s:"; ls -l "$OUT/assets-$s/speech/moonshine"
done
echo "Done. Speech files are in $OUT"
