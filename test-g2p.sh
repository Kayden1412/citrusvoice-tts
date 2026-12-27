#!/bin/bash
# Compile and run the pure-Java G2P and PDN model regression checks on the desktop JVM.
set -euo pipefail
P=$(cd "$(dirname "$0")" && pwd)
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
javac -encoding UTF-8 -d "$TMP" \
  "$P/java/app/citrusvoice/tts/Plx2Lexicon.java" \
  "$P/java/app/citrusvoice/tts/MisakiG2p.java" \
  "$P/java/app/citrusvoice/tts/MesmJson.java" \
  "$P/java/app/citrusvoice/tts/PdnModel.java" \
  "$P/java/app/citrusvoice/tts/ChibiRouting.java" \
  "$P/tests/G2pCheck.java" \
  "$P/tests/PdnModelCheck.java" \
  "$P/tests/ChibiRoutingCheck.java"
java -cp "$TMP" app.citrusvoice.tts.G2pCheck "$P/assets/mesm/us.plx2"
java -cp "$TMP" app.citrusvoice.tts.PdnModelCheck
java -cp "$TMP" app.citrusvoice.tts.ChibiRoutingCheck
