#!/bin/sh
# Build only the separate, unsigned instrumentation APK. Run from repository root.
set -eu
bt=${BUILD_TOOLS:-"$ANDROID_HOME/build-tools/30.0.3"}
api=${ANDROID_JAR:-"$ANDROID_HOME/platforms/android-33/android.jar"}
out=build/routecheck
mkdir -p "$out/classes"
javac --release 8 -parameters -g:lines,source -cp "$api" -d "$out/classes" tools/routecheck/RouteCheck.java
java -cp "$bt/lib/d8.jar" com.android.tools.r8.D8 --min-api 14 --no-desugaring --output "$out" "$out"/classes/com/github/tvbox/haierdiag/test45/*.class
"$bt/aapt" package -f -M tools/routecheck/AndroidManifest.xml -I "$api" -F "$out/unsigned.apk"
(cd "$out" && zip -q unsigned.apk classes.dex)
