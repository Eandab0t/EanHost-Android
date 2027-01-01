# EanHost Python Lab — optional, Termux-free prototype

This is an isolated Android application, not a replacement for the existing EanHost APK. It uses Chaquopy 17.2.0 and embedded CPython 3.11. Android API 24+ and armeabi-v7a, arm64-v8a, x86_64 are target configurations, not confirmed device support. Python 3.11 was chosen to retain 32-bit ABI support. No desktop Linux executable is used.

The app starts a user-visible foreground service for up to five minutes. It lazily initializes the embedded interpreter, executes bundled Python every five seconds, and records a durable SQLite counter. The screen reports the actual interpreter version, ABI bitness, SQLite and OpenSSL versions. No Termux, ADB transport, network permission, imported scripts, package installation or EAN-Hub credentials are needed. ADB is useful only for installing/testing this debug APK. Stop is cooperative for this known bounded workload; it is not a general arbitrary Python kill mechanism. There is no automatic boot recovery or claim of uninterrupted background execution.

## Build (JDK 17, Gradle 8.7, Android SDK platform 34, Python 3.11)

From this directory:
```sh
python3.11 -m unittest discover -s tests -v
gradle :app:assembleDebug -PprobeAbi=armeabi-v7a
# Or select arm64-v8a or x86_64; omit property for a multi-ABI APK.
sha256sum app/build/outputs/apk/debug/app-debug.apk
```

With an Android 7+ compatible device/emulator running:
```sh
gradle :app:connectedDebugAndroidTest -PprobeAbi=x86_64
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Choose the ABI matching the device. The instrumentation test must execute real CPython and make two committed SQLite updates. The host Python test proves only fixture logic; it does not prove Android compatibility. The CI workflow builds both ARM variants plus x86_64 and attempts an x86_64 emulator instrumentation run. No APK or successful Android test is claimed before CI evidence exists.

## Gates before EAN-Hub integration

1. Build all ABIs, run the instrumentation test, inspect APK sizes, license notices and resolved dependency inventory.
2. Physically test ARM32 and ARM64, notification behavior, foreground stop, screen-off operation and measured PSS/RSS.
3. Design a separate worker process/lifecycle and a narrowly scoped authenticated control adapter; no arbitrary code in the EAN-Hub identity process. Separate process alone is not an Android security sandbox.
4. Validate real EanXP dependencies, version compatibility, network behavior, package maintenance and explicit operator-approved project import. Build-time Chaquopy pip packaging is not a general on-device pip package manager. Keep Termux available as an alternative.
5. Integrate the runtime provider only after the above checks. Do not claim native Node.js or customer isolation from this proof.

References: https://chaquo.com/chaquopy/doc/current/android.html and https://github.com/chaquo/chaquopy . Review third-party notices and distribution obligations before publishing. Production Android and EAN-Hub are intentionally untouched.
