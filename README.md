# Floating Browser

<p align="center">
  A mini browser that stays on top of other Android apps.
  <br>
  <b>Made by Ilham</b>
</p>

Open a website without leaving the app you're currently using. The browser lives in its own floating window, so you can move it around, resize it, or tuck it away into a bubble.

## Features

- Floating bubble with drag and screen-edge snap.
- Resizable mini browser window.
- Minimize and restore without losing the current page.
- Address bar, back, forward, and refresh controls.
- Built-in file manager for website uploads.
- Password gate when starting the app.
- Animated splash screen with the app logo.
- Dark interface.

## Download

<p>
  <b>Latest release</b><br>
  <a href="https://github.com/HamzBotzzzzz/FloatingBrowser/releases/tag/v1.0-tahap7">Floating Browser v1.0-tahap7</a>
</p>
<sub>v1.0-tahap7 · Password Gate + Splash Screen</sub>

## How to Use

1. Open the app and enter the password.
2. Grant the permissions the app needs.
3. Tap **Aktifkan Floating Browser**.
4. Tap the bubble to open the browser window.
5. Choose **Minimize** to return to the bubble.
6. Choose **Matikan** when you're done.

> **Password session**
> The password is required again after Floating Browser is stopped. Minimizing the browser or switching to another app does not reset the session.

## Permissions

| Permission | Used for |
| --- | --- |
| Display over other apps | Showing the bubble and browser window |
| Notifications | Running the foreground service |
| All files access *(optional)* | Browsing shared storage in the built-in file manager |

You can still use the browser without file access permission. File browsing and uploads may be limited.

## Built With

- **Kotlin** and XML
- Android WebView
- WindowManager and Foreground Service
- Gradle Kotlin DSL
- GitHub Actions

Developed and managed using Termux.

## Project Structure

| Component | Description |
| --- | --- |
| `MainActivity` | Main screen and app controls |
| `PasswordActivity` | Password entry |
| `SplashActivity` | Animated splash screen |
| `FloatingService` | Floating windows and browser service |
| `BrowserWindow` | Mini browser interface |
| `FileManagerWindow` | Built-in file manager |

## Build

APK builds are handled by **GitHub Actions**. Push changes to the repository and check the Actions tab for the build artifact.

To build locally:

```bash
./gradlew assembleDebug
```

The debug APK will be generated at:

```
app/build/outputs/apk/debug/
```

<sub>Android Studio is not required if you already have a working Gradle environment.</sub>

Device

· Tested mainly on Android 13.
· Android platform.

Credits

Ilham Hidayat · Developer

Instagram: <a href="https://instagram.com/hamzz_jr">@hamzz_jr</a>

Special thanks to Rani.

<hr>

<p align="center">
  <b>Floating Browser</b><br>
  <sub>Made by Ilham</sub>
</p>


## Stage 16 — UI Interaction & Verification
Lihat `STAGE16_REPORT.md`. Satu siklus pilih opsi + verifikasi + Next + verifikasi, dipicu manual lewat intent `RUN_UI_CYCLE`. Tes JVM: `tools/stage16-tests/run_tests.sh`.

## Stage 17 — Automatic Answer UI & Orchestrator
Lihat `STAGE17_REPORT.md` dan `CHANGELOG_STAGE17.md`. Menu bubble > AUTOMATIC ANSWER membuka jendela floating sendiri (Start/Stop, batch 5/10/15/30, progres, status tahap). Controller baru menyambung Stage 11-16; Pointer Hybrid tetap terpisah. Belum mandiri penuh (migrasi Stage 17.5).
