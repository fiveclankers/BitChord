#!/usr/bin/env bash
# A package or signing change prevents Android from updating the installed app.
set -euo pipefail
tools="$ANDROID_HOME/build-tools/35.0.0"
revision=${GITHUB_RUN_NUMBER:?}
version="1.0.$revision"
signer=85c203f00e3475c8799bd302c335aec272242676a2f6fb03ecffd0873b78f9c1
# Catch upstream launcher substitutions before an update goes out.
res=app/src/main/res
grep -Fq 'android:icon="@mipmap/ic_launcher"' app/src/main/AndroidManifest.xml
grep -Fq '@drawable/ic_launcher_foreground' "$res/mipmap-anydpi/ic_launcher.xml"
grep -Fq '@drawable/ic_launcher_aria' "$res/drawable/ic_launcher_foreground.xml"
test -s "$res/drawable-nodpi/ic_launcher_aria.png"
grep -Fq '#120F20' "$res/drawable/ic_launcher_background.xml"
grep -Fq 'RELEASE_REPO = "fiveclankers/BitChord"' app/src/main/java/com/music/bitchord/data/AppUpdateChecker.kt
mkdir dist
for abi in arm64-v8a armeabi-v7a x86_64 universal; do
    apk="app/build/outputs/apk/prod/release/app-prod-$abi-release.apk"
    certificate=$("$tools/apksigner" verify --print-certs "$apk" | sed -n 's/^Signer #1 certificate SHA-256 digest: //p')
    [[ "$certificate" == "$signer" ]] || { echo "Unexpected Aria signing certificate"; exit 1; }
    info=$("$tools/aapt" dump badging "$apk")
    grep -Fq "package: name='io.github.fiveclankers.aria' versionCode='$((100000+revision))' versionName='$version'" <<<"$info"
    grep -Fxq "application-label:'Aria'" <<<"$info"
    if grep -q '^application-debuggable' <<<"$info"; then exit 1; fi
    suffix="_$abi"
    if [[ "$abi" == universal ]]; then suffix=''; fi
    cp "$apk" "dist/Aria-v${version}${suffix}.apk"
done
(cd dist && sha256sum *.apk > SHA256SUMS)
