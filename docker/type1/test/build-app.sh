#!/bin/bash
# build-app.sh DIR: compiles app/ to DIR/probe.apk. JAVA_HOME (17 or later), ANDROID_HOME with build-tools and platforms/android-34.
# AAPT2 names an aapt2 that runs here; with BASE_APK the manifest and assets are linked already.
set -euo pipefail
T="$(cd "$(dirname "$0")" && pwd)"; OUT="$1"; mkdir -p "$OUT"; cd "$OUT"
PATH="$JAVA_HOME/bin:$PATH"; TOOLS="$(ls -d "$ANDROID_HOME"/build-tools/* | sort -V | tail -1)"; ANDROID="$ANDROID_HOME/platforms/android-34/android.jar"
ASM="$(ls "$T"/../../../work/lib/asm-9*.jar | tail -1)"
if [ -n "${BASE_APK:-}" ]; then cp "$BASE_APK" probe.apk; else "${AAPT2:-$TOOLS/aapt2}" link -o probe.apk --manifest "$T/app/AndroidManifest.xml" -I "$ANDROID" -A "$T/app/assets"; fi
rm -rf s c && mkdir s c && cp "$T"/app/src/Main.java s/
# One public class a file, as the system needs of a manifest's components.
python3 - "$T/app/src/Parts.java" <<'P'
import re, sys
head, body = open(sys.argv[1]).read().split("import java.io.*;\n", 1)
for m in re.finditer(r"(?ms)^class (\w+) .*?(?=^class |\Z)", body):
    open("s/%s.java" % m[1], "w").write(head + "import java.io.*;\npublic " + m[0])
P
javac -nowarn --release 17 -cp "$ANDROID" -d c s/*.java
java -cp "$ASM" "$T/Strip.java" $(find c -name "*.class")
java -cp "$TOOLS/lib/d8.jar" com.android.tools.r8.D8 --min-api 26 --lib "$ANDROID" --output . $(find c -name "*.class")
zip -q probe.apk classes.dex
[ -f k.jks ] || keytool -genkeypair -keystore k.jks -storepass android -alias a -keyalg RSA -dname CN=probe -validity 9999 2>/dev/null
java -jar "$TOOLS/lib/apksigner.jar" sign --ks k.jks --ks-pass pass:android probe.apk
