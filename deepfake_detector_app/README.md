# Deepfake Call Detector (Flutter + Shizuku)

Android client (`minSdk = 30`) for [server.py](../server.py) that captures `MediaRecorder.AudioSource.VOICE_DOWNLINK` at 16 kHz mono 16-bit PCM inside an AIDL-backed Shizuku `UserService` and streams raw PCM frames via OkHttp WebSocket to `ws://<laptop-ip>:8000/ws/live-call`.

## Architecture

- **Flutter UI** (`lib/main.dart`, `lib/models/detection_result.dart`, `lib/services/shizuku_channel.dart`)
  - Connects to Kotlin over `MethodChannel('deepfake/shizuku')`.
  - Lets you enter the laptop IP (defaults to port `8000`), check/grant Shizuku permission, start/stop streaming, and view live `REAL` / `DEEPFAKE` / `SILENCE` labels and scores.
- **Kotlin Bridge** (`android/app/src/main/kotlin/com/deepfake/detector/MainActivity.kt`)
  - Manages Shizuku binder/permission listeners (`dev.rikka.shizuku:api` & `dev.rikka.shizuku:provider` `13.1.5`).
  - Binds `VoiceCaptureUserService` via `Shizuku.bindUserService` and forwards status, JSON predictions, and errors back to Flutter on the main thread.
- **AIDL + Shizuku UserService** (`android/app/src/main/aidl/com/deepfake/detector/*.aidl`, `VoiceCaptureUserService.kt`)
  - Declares `destroy() = 16777114` as required by Shizuku `UserService`.
  - Opens `AudioRecord` with `MediaRecorder.AudioSource.VOICE_DOWNLINK` at `16000 Hz`, mono, `ENCODING_PCM_16BIT` (3200-byte / 100 ms frames).
  - Streams raw little-endian PCM bytes directly over `OkHttp` (`4.12.0`) WebSocket and forwards server JSON responses via `IStreamCallback`.

## Build & Run

The project is synced with **Flutter 3.50.4** (Gradle `9.5.0`, AGP `9.3.1`, Kotlin `2.4.20`, `material_ui: ^1.1.0`), including `android/gradlew*`, `android/gradle/wrapper/*`, and `android/local.properties`.

Once the Android SDK is installed (for example via Android Studio, or `flutter config --android-sdk <path>` + `flutter doctor --android-licenses`), run:

```bash
cd deepfake_detector_app
flutter pub get
flutter run
```

## Runtime Checklist

1. Start `server.py` on your laptop bound to `0.0.0.0:8000` (e.g. `uvicorn server:app --host 0.0.0.0 --port 8000`).
2. Ensure Windows Firewall allows inbound TCP on port `8000` on your local Wi-Fi network, and find your laptop IP via `ipconfig`.
3. On the Android 11+ device, install and start **Shizuku** (Wireless Debugging or root).
4. Open **Deepfake Call Detector**, tap **Grant Shizuku Permission**, enter your laptop IP, and tap **Start Live Detection** during a call.

## Notes on `VOICE_DOWNLINK`

- `MediaRecorder.AudioSource.VOICE_DOWNLINK` requires privileged capture access (`CAPTURE_AUDIO_OUTPUT`). On **rooted** Shizuku (UID `0`), this generally works directly. On **non-rooted ADB shell** Shizuku (UID `2000`), availability depends on your Android version and OEM ROM—if `AudioRecord` fails to initialize, the app displays the exact failure message returned by the `UserService`.
