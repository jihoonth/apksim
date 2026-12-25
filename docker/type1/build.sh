#!/bin/bash
# Compiles the runtime into DIR/work: what docker/type1/Dockerfile's `build` stage makes. To try a change without that stage
# (a minute instead of several), run this where work/lib is filled (gradle deps) and give Docker the folder in its place:
#   TRAIN_APK=apksim-testapp-0.105.0.apk docker/type1/build.sh DIR
#   docker build -t type1-apksim -f docker/type1/Dockerfile --build-context build=DIR .
# Needs JAVA_HOME (24), zip and unzip. APKSIM_KEEP_FLAT=1 keeps DIR's flattened framework, for a change to no shadow class.
set -euo pipefail
cd "$(dirname "$0")/../.."
OUT="${1:?a folder}"; OUT="${OUT%/}/work"
APKSIM_SKIP_FLATTEN=1 scripts/build.sh
mkdir -p "$OUT"
if [ -z "${APKSIM_KEEP_FLAT:-}" ] || [ ! -f "$OUT/android-all-flat.jar" ]; then
  "$JAVA_HOME/bin/java" -XX:+UseSerialGC -Xmx2g -XX:TieredStopAtLevel=1 -cp "work/apksim.jar:$(ls work/lib/*.jar | tr '\n' ':')" \
    dev.apksim.FrameworkFlattener "$(ls work/lib/android-all-instrumented-*.jar | sort -V | tail -1)" "$OUT/android-all-flat.jar" work/apksim.jar work/lib
  rm -f "$OUT/android-all-flat.jar.stamp"
fi
cp work/apksim.jar "$OUT/"
cp "${TRAIN_APK:?the test app of the upstream release}" "$OUT/train.apk"
