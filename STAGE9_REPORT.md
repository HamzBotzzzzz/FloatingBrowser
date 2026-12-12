# FLOATING BROWSER — STAGE 9

## Implemented

- Keeps the existing FloatingService as the owner of the floating bubble, BrowserWindow/WebView, PointerOverlay, and FileManagerWindow.
- Pointer Mode opens the selection overlay directly. MediaProjection permission is requested only after the user taps the check button.
- Reuses the Stage 8 screen capture and crop pipeline. The cropped PNG is decoded and passed to Google ML Kit Text Recognition (Latin script, bundled on-device model).
- OCR runs on a single background executor. The recognized blocks and lines are emitted in reading order as separate lines/paragraphs.
- Shows an editable OCR preview with Cancel, Scan Again, and Continue to AI actions. Empty results and results above 20,000 characters return to selection with feedback.
- Continues only with user-confirmed text. The app copies a formatted question to the Android clipboard and opens the official Google AI Mode entry page in the existing WebView.
- Google documents `google.com/ai` as an AI Mode entry point and documents typing in its “Ask anything” field. Google does not document a supported URL parameter for pre-filling that field, so this build deliberately uses clipboard + manual paste rather than undocumented URL parameters or brittle page selectors.
- Stops a pending capture service when leaving Pointer Mode or stopping FloatingService, and removes late-arriving crop files if the mode has already changed.
- Keeps the existing GitHub Actions workflow and application/package identifiers.

## Dependencies

`com.google.mlkit:text-recognition:16.0.1` — bundled Latin text recognition model. OCR itself is on-device and does not upload the crop image.

## Build and device validation

The source archive was prepared in an environment without Gradle, Android SDK, or network access. Therefore `:app:assembleDebug` could not be run here, and no Android 13 device/emulator was available. Compilation, APK installation, screen capture permissions, ML Kit runtime behavior, and the full Stage 1–9 regression suite still require validation in Android Studio or GitHub Actions.

Build command:

```bash
gradle :app:assembleDebug --stacktrace
```

Expected APK:

`app/build/outputs/apk/debug/app-debug.apk`

## Important Google AI Mode handoff limitation

The clipboard contains:

> Tolong bantu jawab dan jelaskan soal berikut dengan langkah yang mudah dipahami:
>
> [confirmed OCR text]

After the existing browser opens `https://www.google.com/ai`, paste the clipboard content into **Ask anything** and submit it. The app does not claim the question has been automatically submitted to Google.
