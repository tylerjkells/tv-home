#!/usr/bin/env bash
# Build the launcher APK with the bare SDK tools (no Gradle) and install it on the TV as the home screen.
#   launcher/build-and-install.sh            build + install
#   launcher/build-and-install.sh --build    build only
set -euo pipefail
cd "$(dirname "$0")"
case "$(uname -s)" in MINGW*|MSYS*|CYGWIN*) WIN=1 ;; *) WIN= ;; esac
if [ -n "$WIN" ]; then
  # Windows (Git Bash): JDK 17 in Program Files, SDK in %LOCALAPPDATA%, d8/apksigner are .bat wrappers.
  export JAVA_HOME="$(cygpath -w "${JAVA_HOME:-$(ls -d "/c/Program Files/Java/jdk-17"* | head -1)}")"
  export PATH="$(cygpath -u "$JAVA_HOME")/bin:$PATH"
  export MSYS_NO_PATHCONV=1  # keep TV-side paths like /data/local/tmp as-is
  SDK="${ANDROID_HOME:-$LOCALAPPDATA/Android/Sdk}"
  X=.bat PY=../tools/venv/Scripts/python.exe
else
  export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17}"
  export PATH="$JAVA_HOME/bin:$PATH"
  SDK="${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}"
  X= PY=../tools/venv/bin/python
fi
BT="$SDK/build-tools/34.0.0"
JAR="$SDK/platforms/android-34/android.jar"
# Google TV stock launcher; older Android TV sets use com.google.android.tvlauncher.
STOCK_LAUNCHER="${STOCK_LAUNCHER:-com.google.android.apps.tv.launcherx}"
B=build
# Every build gets a bigger version number (minutes since 2026), so the TV's updater knows it's newer.
VERSION_CODE=$(( ($(date -u +%s) - 1767225600) / 60 ))
VERSION_NAME=$(date +%Y.%m.%d-%H%M)

rm -rf "$B" && mkdir -p "$B/gen" "$B/classes" "$B/dex"
"$BT/aapt2" compile --dir res -o "$B/res.zip"
# aapt2 on Windows names assets "assets/wallpapers\01.jpg", which Android can't find; add them with aapt below.
ASSETS_FLAG="-A assets"; [ -n "$WIN" ] && ASSETS_FLAG=
"$BT/aapt2" link -o "$B/base.apk" -I "$JAR" --manifest AndroidManifest.xml --java "$B/gen" \
  $ASSETS_FLAG --min-sdk-version 30 --target-sdk-version 34 \
  --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" --replace-version "$B/res.zip"
javac -encoding UTF-8 -nowarn -Xlint:-options --release 11 -classpath "$JAR" -d "$B/classes" \
  $(find src "$B/gen" -name '*.java')
"$BT/d8$X" --min-api 30 --lib "$JAR" --output "$B/dex" $(find "$B/classes" -name '*.class')
cp "$B/base.apk" "$B/unsigned.apk"
if command -v zip >/dev/null; then
  (cd "$B/dex" && zip -q -u ../unsigned.apk classes.dex)
else
  (cd "$B/dex" && "$BT/aapt" add -v ../unsigned.apk classes.dex >/dev/null)
fi
[ -z "$WIN" ] || "$BT/aapt" add "$B/unsigned.apk" $(find assets -type f) >/dev/null
"$BT/zipalign" -f 4 "$B/unsigned.apk" "$B/aligned.apk"
# The TV only installs updates signed with the key it already has: never sign a GitHub build with a new one.
if [ ! -f debug.keystore ] && [ -n "${CI:-}" ]; then
  echo "No signing key: add the KEYSTORE_B64 secret (see README). Not building with a key the TV would refuse." >&2
  exit 1
fi
[ -f debug.keystore ] || keytool -genkeypair -keystore debug.keystore -storepass android -keypass android \
  -alias tvhome -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=tvhome" >/dev/null 2>&1
"$BT/apksigner$X" sign --ks debug.keystore --ks-pass pass:android --out "$B/tvhome.apk" "$B/aligned.apk"
printf '{"versionCode": %s, "versionName": "%s"}\n' "$VERSION_CODE" "$VERSION_NAME" > "$B/version.json"
echo "built $B/tvhome.apk ($(wc -c < "$B/tvhome.apk") bytes), version $VERSION_NAME"
[ "${1:-}" = "--build" ] && exit 0

"$PY" -I ../tools/tv.py --push-b64 "$B/tvhome.apk" /data/local/tmp/tvhome.apk
printf '%s\n' \
  "pm install -r /data/local/tmp/tvhome.apk" \
  "rm -f /data/local/tmp/tvhome.apk" \
  "pm grant com.mihir.tvhome android.permission.ACCESS_FINE_LOCATION" \
  "pm grant com.mihir.tvhome android.permission.READ_CALENDAR" \
  "pm grant com.mihir.tvhome android.permission.WRITE_CALENDAR" \
  "appops set com.mihir.tvhome SYSTEM_ALERT_WINDOW allow" \
  "appops set com.mihir.tvhome REQUEST_INSTALL_PACKAGES allow" \
  "cmd notification allow_listener com.mihir.tvhome/com.mihir.tvhome.NowPlayingListener" \
  "cmd package set-home-activity --user 0 com.mihir.tvhome/.MainActivity" \
  "pm disable-user --user 0 $STOCK_LAUNCHER" \
  "pm disable-user --user 0 com.google.android.tungsten.setupwraith" \
  "cmd package set-home-activity --user 0 com.mihir.tvhome/.MainActivity" \
  "am force-stop com.android.tv.settings" \
  "input keyevent KEYCODE_HOME" \
  | "$PY" -I ../tools/tv.py --batch

# ESPN private-league login (git-ignored espn.local, see espn.local.example): handed to the launcher
# as intent extras so it ends up in app-private storage, never in the APK. Not echoed.
if [ -f espn.local ]; then
  espn() { grep -E "^$1=" espn.local | head -1 | cut -d= -f2- | tr -d "\r\"'"; }
  "$PY" -I ../tools/tv.py "am start -n com.mihir.tvhome/.MainActivity --es espn_league '$(espn ESPN_LEAGUE_ID)'" \
    "--es espn_s2 '$(espn ESPN_S2)' --es espn_swid '$(espn ESPN_SWID)'" >/dev/null
  echo "ESPN login sent to the TV."
fi
echo "Installed. Press Home on the remote."
