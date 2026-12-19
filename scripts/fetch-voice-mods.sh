#!/usr/bin/env bash
# Downloads the Simple Voice Chat build for Minecraft 1.21.1 and one mod loader, checks it
# against a pinned checksum, and prints the path of the JAR. The JAR is kept in the user's
# cache directory and is never part of the repository. Use it to run the smoke test with a
# real voice mod:
#   MCLINK_SMOKE_MODS=$(scripts/fetch-voice-mods.sh fabric) ./gradlew :versions:1.21.1:fabric:runSmoke
set -euo pipefail

VERSION=2.6.28
case "${1:-}" in
  fabric)
    file="voicechat-fabric-1.21.1-$VERSION.jar"
    url="https://cdn.modrinth.com/data/9eGKb6K1/versions/qhaeuCW2/$file"
    sha512=7d484a66e8b47410f48eb51592eccc9128873bc831a76bb32b3e3215c8de88613799d95ce8614c4a2af7402ff224115be7578b873c68d0d3acdb226bf0167604
    ;;
  neoforge)
    file="voicechat-neoforge-1.21.1-$VERSION.jar"
    url="https://cdn.modrinth.com/data/9eGKb6K1/versions/1xbK8gcD/$file"
    sha512=65d9f51d263928a670d8dda07b0240d4463a57bb40acc9758921f7adbaa3b32c2963d9dd6fabbee13307a887bdba691f0b52761395f31d664fc5680fedc3ef2f
    ;;
  *)
    echo "usage: $0 fabric|neoforge" >&2
    exit 2
    ;;
esac

checksum() {
  if command -v sha512sum >/dev/null; then sha512sum "$1" | cut -d' ' -f1; else shasum -a 512 "$1" | cut -d' ' -f1; fi
}

directory="${XDG_CACHE_HOME:-$HOME/.cache}/mclink/mods"
jar="$directory/$file"
if [[ ! -f "$jar" || $(checksum "$jar") != "$sha512" ]]; then
  mkdir -p "$directory"
  temporary=$(mktemp "$directory/$file.XXXXXX")
  trap 'rm -f "$temporary"' EXIT
  curl --retry 3 -fsSL "$url" -o "$temporary"
  actual=$(checksum "$temporary")
  if [[ "$actual" != "$sha512" ]]; then
    echo "checksum mismatch for $url: got $actual" >&2
    exit 1
  fi
  mv "$temporary" "$jar"
fi
echo "$jar"
