#!/bin/bash
# Compile and run the pure-Java MisakiG2p regression checks on the desktop JVM.
set -euo pipefail
P=$(cd "$(dirname "$0")" && pwd)
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
javac -encoding UTF-8 -d "$TMP" \
  "$P/java/app/citrusvoice/tts/Plx2Lexicon.java" \
  "$P/java/app/citrusvoice/tts/MisakiG2p.java" \
  "$P/tests/G2pCheck.java"
java -cp "$TMP" app.citrusvoice.tts.G2pCheck "$P/assets/mesm/us.plx2"
