#!/usr/bin/env fish
# Build and test locally, then capture the foreground PhoneBridge dashboard.
cd (path dirname (status filename))/..
or exit 1
set -l project (pwd -P)
set -l package dev.localworkbench.phonebridge
set -l serial (python3 -B tools/galaxy_usb.py); or exit 1
set -gx ANDROID_SERIAL "$serial"
if not test -x "$JAVA_HOME/bin/javac"; or not test -x "$ANDROID_HOME/build-tools/37.0.0/apksigner"
    echo "Source the Android Fish configuration before running verification." >&2
    exit 1
end
mkdir -p verification
or exit 1
set -l out (mktemp -d "$project/verification/run-"(date +%Y%m%d-%H%M%S)"-XXXX"); or exit 1
echo "Verification files: $out"
./gradlew --console=plain :app:assembleDebug :app:assembleDebugAndroidTest :app:testDebugUnitTest :app:lintDebug > "$out/gradle.log" 2>&1
or begin
    tail -40 "$out/gradle.log" >&2
    exit 1
end
cp app/build/outputs/apk/debug/app-debug.apk "$out/phonebridge-debug.apk"; or exit 1
cp app/build/test-results/testDebugUnitTest/TEST-*.xml "$out/"; or exit 1
cp app/build/reports/lint-results-debug.xml "$out/lint.xml"; or exit 1
"$ANDROID_HOME/build-tools/37.0.0/apksigner" verify --verbose --print-certs "$out/phonebridge-debug.apk" > "$out/signature.txt"; or exit 1
adb -s "$ANDROID_SERIAL" install -r "$out/phonebridge-debug.apk" > "$out/install.txt"; or exit 1
adb -s "$ANDROID_SERIAL" install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk > "$out/install-test.txt"; or exit 1
set -l installed (adb -s "$ANDROID_SERIAL" shell pm path $package | string trim | string replace 'package:' '')
set -l local_sha (sha256sum "$out/phonebridge-debug.apk" | string split ' ')[1]
set -l device_sha (adb -s "$ANDROID_SERIAL" shell sha256sum "$installed" | string split ' ')[1]
test "$local_sha" = "$device_sha"; or exit 1
printf '%s  phonebridge-debug.apk\n' $local_sha > "$out/apk.sha256"
printf '%s  installed base.apk\n' $device_sha > "$out/installed.sha256"
set -l integration_args
if contains -- --paired-dialer $argv
    set integration_args -e pairedDialer true
end
adb -s "$ANDROID_SERIAL" shell am instrument -w -r $integration_args "$package.test/androidx.test.runner.AndroidJUnitRunner" > "$out/instrumentation.txt"; or exit 1
if not rg -q '^OK \([1-9][0-9]* tests?\)' "$out/instrumentation.txt"
    tail -30 "$out/instrumentation.txt" >&2
    exit 1
end
adb -s "$ANDROID_SERIAL" shell am start -W -n $package/.MainActivity > "$out/launch.txt"; or exit 1
rg -q '^Status: ok' "$out/launch.txt"; or exit 1
if contains -- --paired $argv; or contains -- --paired-dialer $argv
    python3 -B backend/tests/direct_status.py > "$out/desktop-status.json"; or exit 1
end
if contains -- --paired-dialer $argv
    companionctl device.dialer.probe > "$out/default-phone-probe.json"; or exit 1
end
function focused
    adb -s "$ANDROID_SERIAL" shell 'dumpsys window | grep mCurrentFocus= | grep -qF dev.localworkbench.phonebridge/'
end
focused; or begin; echo "The phone must show the PhoneBridge dashboard for capture." >&2; exit 1; end
adb -s "$ANDROID_SERIAL" exec-out uiautomator dump /dev/tty | python3 tools/inspect-hierarchy.py "$out/dashboard-hierarchy.xml"
set -l hierarchy_status $pipestatus
test $hierarchy_status[1] -eq 0; and test $hierarchy_status[2] -eq 0; or exit 1
focused; or exit 1
adb -s "$ANDROID_SERIAL" exec-out screencap -p > "$out/dashboard.png"; or exit 1
set -l app_pid (adb -s "$ANDROID_SERIAL" shell pidof -s $package | string trim)
test -n "$app_pid"; or exit 1
adb -s "$ANDROID_SERIAL" logcat -d --pid=$app_pid -v brief -s PhoneBridge:I AndroidRuntime:E '*:S' > "$out/app-logcat.txt"; or exit 1
if rg -q 'FATAL EXCEPTION' "$out/app-logcat.txt"
    exit 1
end
adb -s "$ANDROID_SERIAL" shell cmd role get-role-holders --user 0 android.app.role.DIALER > "$out/default-dialer.txt"; or exit 1
adb -s "$ANDROID_SERIAL" shell dumpsys package $package | rg 'android.permission.(ACCESS_LOCAL_NETWORK|BLUETOOTH_CONNECT|BLUETOOTH_SCAN|READ_CONTACTS|READ_PHONE_STATE|CALL_PHONE|ANSWER_PHONE_CALLS|READ_CALL_LOG|POST_NOTIFICATIONS|CAMERA): granted=' > "$out/app-permissions.txt"; or exit 1
if test -f backend/build/CTestTestfile.cmake
    ctest --test-dir backend/build --output-on-failure --parallel 3 > "$out/desktop-tests.txt" 2>&1; or exit 1
end
echo "Build, signature, installation digest, tests, and UI capture passed."
