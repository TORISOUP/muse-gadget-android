# muse-gadget-android

[日本語](docs/ja/README.md)

A Kotlin library for building Android gadgets that connect directly to a Muse VM over Wi-Fi. It implements the protocol of Meta's [Muse Gadget SDK](https://github.com/meta/muse-gadget-sdk) following its Linux reference client. The application provides the UI and device control.

Supports **Android 9 (API 28) and later** (since `v0.3.0`; `v0.1.0` and `v0.2.0` required Android 11 / API 30).

| Module (AAR) | Features | Dependencies |
|---|---|---|
| `core` | BLE Pairing v5, Device API, Noise XX, Control Link, Commands & `device.skills`, Chat, TTS, Crash Reports | No native code |
| `media-rtc` | Realtime voice, H.264 video reception, two-way Opus calls, 16/24/48 kHz audio engine, Avatar sync, `sound.play` | Pulls the matching version of `core` |
| `wakeword` | "Hey Muse" wake-word inference, 16/24/48 kHz input, pre-roll buffer | Standalone |

`media-rtc` (`libmuse_opus.so`, Xiph libopus 1.5.2) and `wakeword` (`libmuse_wakeword.so`, Japanese and English "Hey Muse" wake-word model) bundle prebuilt JNI libraries for `armeabi-v7a` and `arm64-v8a`. Consumer apps do not need an NDK toolchain.

## Install

Check the tag on the [latest formal Release](https://github.com/nuitsjp/muse-gadget-android/releases/latest) and resolve all modules at the same version from [JitPack](https://jitpack.io/#nuitsjp/muse-gadget-android).

```kotlin
// settings.gradle.kts, inside dependencyResolutionManagement
repositories {
    google()
    mavenCentral()
    maven("https://jitpack.io") {
        content { includeGroup("com.github.nuitsjp.muse-gadget-android") }
    }
}
```

```kotlin
// app/build.gradle.kts
dependencies {
    val version = "v0.4.0" // Replace with the latest published Release tag
    implementation("com.github.nuitsjp.muse-gadget-android:media-rtc:$version")
    implementation("com.github.nuitsjp.muse-gadget-android:wakeword:$version")
}
```

For text chat and device commands without voice/video, depend on `com.github.nuitsjp.muse-gadget-android:core:$version` alone.

## Quick start

Pair once over BLE with the Muse mobile app, then keep the gadget connected with `GadgetService` (or manage `LinkSession` directly for custom voice pre-warming):

```kotlin
import jp.nuits.muse.ble.AndroidBlePairingServer
import jp.nuits.muse.protocol.*
import org.json.JSONObject
import java.io.File

val store = GadgetStateStore(File(context.noBackupFilesDir, "muse"))

val device = DeviceDescription(
    nodeId = "",
    displayName = "Desk",
    version = "1.0",
    guide = "A desk display. Use desk.show to put a short message on screen.",
)
val service = GadgetService(
    store = store,
    device = device,
    commands = {
        listOf(
            Command(
                name = "desk.show",
                description = "Show a short text on the desk display.",
                required = mapOf("text" to Parameter(JsonType.STRING, "Text up to 80 characters")),
            ) { args ->
                showOnScreen(args.getString("text"))
                JSONObject()
            }
        )
    },
    onEvent = { event -> Log.i("Muse", event.toString()) },
)
scope.launch { service.run() } // Call service.stop() on shutdown

// Open BLE pairing window (create a new instance per pairing attempt)
store.saveSdkToken(sdkToken)
val pairing = AndroidBlePairingServer(
    context = context,
    store = store,
    onStatusUpdate = { status -> Log.i("Muse", status) },
    onPairedSuccess = { Log.i("Muse", "Paired!") },
    onClosed = { reason -> Log.i("Muse", "Pairing closed: $reason") },
)
pairing.start()
```

Voice calls use `RealtimeVoiceCall` with `AndroidMic24kCapture` and `AndroidPcm24kTrack` (measuring input/output latency automatically via `AudioTimestamp`, auto-detecting native 16/24/48 kHz microphone sample rates by default with an 80 Hz high-pass filter, noise-floor-guarded automatic preamp boost plus live-adjustable software gain in dB, and raw-rate frames via `nextCapturedFrame()` for single-pass wake-word detection, configurable `AudioAttributes.USAGE_*` output streams, configurable silence timers via `CallSilenceConfig`, and optional `overallGraceSec` so Muse finishes an in-progress reply when the call time limit is reached). Video calls use `RealtimeVideoCall` with `AndroidH264SurfaceDecoder`.

## Documentation

Detailed guides and protocol specifications are provided in Japanese:

| Document | Contents |
|---|---|
| [docs/ja/README.md](docs/ja/README.md) | Japanese overview and installation |
| [docs/ja/guide.md](docs/ja/guide.md) | Developer guide: BLE pairing, storage, `LinkSession`, commands, `GadgetService`, chat, voice/video calls, wake word |
| [docs/ja/protocol-spec.md](docs/ja/protocol-spec.md) | Summary of Meta's Muse Gadget SDK protocol |
| [docs/migration.md](docs/migration.md) | API migration notes and call examples since `v0.1.0` |
| [docs/muse-protocol-scope.md](docs/muse-protocol-scope.md) | Upstream tracking scope, Python interoperability tests, and JNI rebuild instructions |

## Build and verify

Requires JDK 17, Android SDK 35, and Build Tools 36.0.0.

```sh
./gradlew test lint assembleRelease
```

On Windows PowerShell, use `.\gradlew.bat`. AAR artifacts are written to `<module>/build/outputs/aar/`. See [docs/muse-protocol-scope.md](docs/muse-protocol-scope.md) for cross-language interoperability verification against the official Python SDK.

## Security and privacy boundaries

- Crash reporting (`CrashReports`) is opt-in and transmits only the crash reason, consecutive count, version (up to 31 printable ASCII characters), uptime, and exception simple class name (up to 47 printable ASCII characters) — never messages, stack traces, paths, or user data.
- Shell execution and arbitrary file access (`system.run`, `file.read`, `file.write`) are intentionally excluded.
- Store credentials in an app-private, non-backed-up directory (e.g. `context.noBackupFilesDir`, `android:allowBackup="false"`), and never log tokens or pairing records.

## License

[MIT](LICENSE). Third-party code, bundled Opus / ExecuTorch / wake-word model notices, and test vectors are documented in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
