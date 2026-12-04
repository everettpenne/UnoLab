#!/bin/bash
# Speaks every entry of the tidy ramble corpus (app/src/test/resources/tidy/corpus.json) with macOS `say`, as 16 kHz mono 16-bit WAV, into
# build/ramble-audio/<id>.wav, for feeding the speech model real audio of the corpus's "spoken" text. Cycles through a few English voices
# that are installed (falls back to the default voice). Writes nothing outside build/. macOS only; needs no network and no Python (the JSON
# is read with osascript's JavaScript).
set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"
corpus="$root/app/src/test/resources/tidy/corpus.json"
out="$root/build/ramble-audio"
command -v say >/dev/null || { echo "needs macOS say" >&2; exit 1; }
[ -f "$corpus" ] || { echo "no corpus at $corpus" >&2; exit 1; }
mkdir -p "$out"

# Voices worth having, in turn; only those installed are used. A name ends where the locale column starts (names can have spaces).
wanted=("Samantha" "Daniel" "Karen" "Moira" "Alex" "Tessa" "Fred" "Eddy (English (US))" "Flo (English (UK))" "Reed (English (US))")
installed="$(say -v '?' | sed -E 's/[[:space:]]+[a-z]{2,3}_[A-Za-z0-9]+[[:space:]]+#.*$//')"
voices=()
for v in "${wanted[@]}"; do
    if grep -qxF "$v" <<<"$installed"; then voices+=("$v"); fi
done
echo "voices: ${voices[*]:-default}"

# One line per entry: id <TAB> spoken (tabs and newlines in spoken text become spaces).
entries="$(osascript -l JavaScript -e '
function run(argv) {
  const text = $.NSString.stringWithContentsOfFileEncodingError(argv[0], $.NSUTF8StringEncoding, null).js;
  return JSON.parse(text).map(e => e.id + "\t" + e.spoken.replace(/[\t\n\r]+/g, " ")).join("\n");
}' "$corpus")"

n=0
while IFS=$'\t' read -r id spoken; do
    [ -n "$id" ] || continue
    case "$id" in *[!A-Za-z0-9_-]*) echo "skipping unsafe id: $id" >&2; continue ;; esac
    file="$out/$id.wav"
    if [ ${#voices[@]} -gt 0 ]; then
        voice="${voices[$((n % ${#voices[@]}))]}"
        say -v "$voice" -o "$file" --data-format=LEI16@16000 -- "$spoken"
    else
        voice="default"
        say -o "$file" --data-format=LEI16@16000 -- "$spoken"
    fi
    echo "$id ($voice)"
    n=$((n + 1))
done <<<"$entries"

echo "$n files in $out, $(du -sh "$out" | cut -f1) in all"
