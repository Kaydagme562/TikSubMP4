# TikSub MP4

Android Kotlin app: import UTF-8 TXT/SRT and export black H.264 + AAC MP4 with Vietnamese TTS aligned to cue timestamps. No accessibility service, overlay or internet permission.

## GitHub Actions
1. Copy the contents of this directory into the root of your repository (including `.github/workflows/android.yml`). Remove the previous FloatingService, SubFillerAccessibilityService, their configuration and outdated workflows. Replace the manifest, Gradle files and layouts. Remove conflicting `.kts` Gradle files if using this Groovy setup.
2. Commit and push to main or master; or in Actions choose **Build Android APK → Run workflow**. The workflow installs Gradle 8.7 and Android SDK 34; no Gradle wrapper required.
3. Download the `TikSub-debug` artifact from the completed run, unzip and install `app-debug.apk` on your test phone. Android may require permission for the installer to install APKs. This is a debug-signed APK.
4. If you already installed another APK with the same package but a different signing key, Android may reject the update. Back up any needed app data before uninstalling the old app.

Local build: JDK 17, Android SDK 34, Gradle 8.7; run `gradle :app:assembleDebug`. Output: `app/build/outputs/apk/debug/app-debug.apk`.

## Phone usage
- Choose a UTF-8 `.srt` or `.txt` file. TXT uses `MM:SS | text` or `HH:MM:SS | text`. Milliseconds are accepted too.
- Press Xuất video MP4 giọng đọc. Keep the app open until export completes. Output: `Movies/TikSub/` (MediaStore on Android 10+; legacy storage permission only on Android 8/9).
- To ensure Vietnamese pronunciation, install Vietnamese voice data in the phone's text-to-speech settings. Google TTS is preferred if available; fallback is the default engine and then default locale if Vietnamese language is unavailable. The app warns when the default locale is used. The TTS engine itself may need Internet to obtain voices.
- Import the MP4 into a video editor as an audio/overlay source. The black image is opaque, not transparent; avoid covering the original image if only the audio is needed. The app does not interact with TikTok or guarantee TikTok's speech recognition output.

## Design and limits
- Sorted cue timestamps; overlapping cues are shortened to the next start minus 50ms; reject duplicate/too-close starts (<=50ms), empty cues, invalid timestamps, and timestamps beyond 2h.
- Speech rate estimated at 75ms per character, 1.05–1.85x. Actual WAV duration is measured and TTS retried up to twice. If still too long, linear PCM time compression fits the available duration, preserving the full sample sequence but raising pitch and possibly reducing intelligibility. No promise of natural speech for arbitrarily short cues.
- Read RIFF WAV chunks, actual rate/channels, PCM 8/16/24/32-bit and float32; mix to mono and resample to 44.1kHz. File-backed PCM with explicit zero-filled gaps, not a full timeline held in RAM.
- H.264 encoder starts at 64x64, tries 128/256/320 if unsupported and multiple advertised YUV formats. AAC-LC mono 64kbps. Track encoding is sequential then combined with MediaExtractor/MediaMuxer. MediaCodec implementations differ; exact output duration can be affected by AAC encoder priming/padding and 25fps video frame rounding. PCM cue positions are sample-aligned, but audible speech onset also depends on TTS leading silence. No guarantee of exact TikTok caption boundaries.
- Export is foreground Activity work; leaving app or OS killing process may interrupt export. No foreground service. Cache uses approximately 5.3 MB per minute for PCM plus encoded media and WAV. Up to 2h timeline.
- Only parser tests and XML syntax have been verified locally. Android SDK/Gradle and a physical Samsung device were unavailable; full APK build and device tests are not yet verified.
