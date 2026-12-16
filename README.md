# BootAdb

An ultra-lightweight, Java-only Android application for Android 14+ Google TV devices. On boot (`BOOT_COMPLETED` / `LOCKED_BOOT_COMPLETED`), it enables Wireless Debugging, discovers the local ADB TLS port via mDNS, connects to `127.0.0.1` over TLS using ADB keys, executes shell commands from `commands.txt`, writes `last_run.log`, and exits immediately without staying resident in the background. It also includes a minimal `SettingsActivity` launched from the home screen for PC-free loopback ADB pairing, key generation, and inspecting/editing `commands.txt` and `last_run.log`.

## Features

- **Pure Java, Minimal UI**: Standard Android `Activity` UI with no `kotlin-stdlib` and no UI libraries (`androidx.appcompat` / Material).
- **Three-Class Architecture**:
  - [`SettingsActivity.java`](app/src/main/java/io/github/unfedorg/bootadb/SettingsActivity.java) — Home-launchable settings screen to generate 2048-bit RSA ADB keys (`adbkey` / `adbkey.pub`), pair with `127.0.0.1` via Wireless Debugging pairing code (and auto-grant `WRITE_SECURE_SETTINGS`), edit/save `commands.txt`, run `BootAdbService` manually, and view `last_run.log`.
  - [`BootReceiver.java`](app/src/main/java/io/github/unfedorg/bootadb/BootReceiver.java) — Listens for `ACTION_BOOT_COMPLETED` and `ACTION_LOCKED_BOOT_COMPLETED` and starts `BootAdbService`.
  - [`BootAdbService.java`](app/src/main/java/io/github/unfedorg/bootadb/BootAdbService.java) — Foreground service (`dataSync`) that runs the entire workflow on a single worker thread and calls `stopForeground` + `stopSelf()` upon completion or error.
- **TLS Loopback Execution**: Uses [`libadb-android`](https://github.com/MuntashirAkon/libadb-android), Conscrypt, and BouncyCastle (`bcpkix-jdk15to18`) to authenticate to `127.0.0.1:<port>` using your PC's `adbkey` and `adbkey.pub`.

## Project Structure

```text
bootadb/
├── settings.gradle
├── build.gradle
├── gradle.properties
├── commands.txt                                          # Sample commands file
└── app/
    ├── build.gradle
    ├── proguard-rules.pro
    └── src/main/
        ├── AndroidManifest.xml
        └── java/io/github/unfedorg/bootadb/
            ├── SettingsActivity.java
            ├── BootReceiver.java
            └── BootAdbService.java
```

## Build

Requires Android SDK Platform 34, Build-Tools 34, and JDK 17+ (e.g. Gradle 9.7.0 with JDK 25, or Gradle 8.x with JDK 17).

```bash
gradle assembleDebug --no-daemon
```

The output APK is generated at `app/build/outputs/apk/debug/app-debug.apk`.

## Setup on Google TV (Android 14+)

1. **Trust your PC's ADB key on the device**
   Enable *Wireless Debugging* in Developer Options and connect from your PC at least once (`adb pair` / `adb connect`) so `~/.android/adbkey.pub` is authorized on the device.

2. **Install the APK and grant `WRITE_SECURE_SETTINGS`**
   ```bash
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   adb shell pm grant io.github.unfedorg.bootadb android.permission.WRITE_SECURE_SETTINGS
   ```

3. **Push keys and `commands.txt` to app-specific external storage**
   ```bash
   adb shell mkdir -p /sdcard/Android/data/io.github.unfedorg.bootadb/files
   adb push ~/.android/adbkey /sdcard/Android/data/io.github.unfedorg.bootadb/files/adbkey
   adb push ~/.android/adbkey.pub /sdcard/Android/data/io.github.unfedorg.bootadb/files/adbkey.pub
   adb push commands.txt /sdcard/Android/data/io.github.unfedorg.bootadb/files/commands.txt
   ```

## `commands.txt` Format

- Blank lines and lines starting with `#` or `//` are skipped.
- A leading `adb shell ` prefix is automatically stripped.
- `sleep <seconds>` (e.g. `sleep 1.5`) pauses the worker thread via `Thread.sleep` instead of sending a shell command.
- Errors on individual lines are logged and do not abort subsequent lines.

Example ([`commands.txt`](commands.txt)):

```text
# Disable animations
settings put global window_animation_scale 0
settings put global transition_animation_scale 0
settings put global animator_duration_scale 0

# Background process limit = 0 (No background processes, Android 14 IActivityManager.setProcessLimit)
service call activity 51 i32 0
```

> Note: Binder transaction codes for `service call activity` can vary across Android versions. On Android 14 (API 34) tested on Google TV, `TRANSACTION_setProcessLimit` is `51`.

## Manual Execution & Log Inspection

Trigger the service manually without rebooting:

```bash
adb shell am start-foreground-service -n io.github.unfedorg.bootadb/.BootAdbService
```

Check the execution log:

```bash
adb shell cat /sdcard/Android/data/io.github.unfedorg.bootadb/files/last_run.log
```

Verify that the service has stopped and is not resident:

```bash
adb shell dumpsys activity services io.github.unfedorg.bootadb
```
