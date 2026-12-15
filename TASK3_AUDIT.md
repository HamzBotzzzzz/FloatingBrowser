# Task 3 — Baseline Audit

Baseline: `FloatingBrowser_Task2_AutoReadToast.zip`

## Relevant flow found
- `FloatingService.confirmSelection()` receives the confirmed screen selection.
- `beginCapture()` starts the existing screen capture and Hybrid extraction.
- `HybridExtractionController` performs primary OCR and Accessibility fallback.
- `FloatingService.hybridListener.onSuccess()` is the handoff point after extraction.
- Before Task 3, that callback called `sendToAiMode(text)`.
- `sendToAiMode()` used `createBrowser()`, `BrowserWindow.navigate(url)`, and `BrowserWindow.show()`, so it necessarily changed the visible BrowserWindow.
- Existing response infrastructure is reusable: `AiResponseProvider`, `AiResponseExtractor`, `AiResponseMonitor`, `AiResponseValidator`.
- Existing Automatic Answer parsing infrastructure is reusable: `QuestionParser`, `AutoAnswerPrompt`, `AutoAnswerResponseParser`.

## Task 3 changes
- Rewired only the Hybrid success handoff from `sendToAiMode(text)` to `sendToBackgroundAi(text)`.
- Added `BackgroundAiProcessor.kt`, which owns a dedicated WebView and its own `AiResponseProvider`.
- The background processor validates parsed question/options before sending, monitors the response, then validates the returned option with `AutoAnswerResponseParser`.
- A valid response is reduced to `✓ <option key>.`; failures show a short Toast and restore the selection overlay.
- The existing `sendToAiMode()` implementation remains in place and was not repurposed.
- The background WebView is released on completion/failure and when `FloatingService` is destroyed.

## Preserved
- Stage 11 Hybrid extraction internals.
- Screen selection, permission, capture and OCR implementation.
- Existing BrowserWindow and its WebView lifecycle.
- Existing visible `sendToAiMode()` method.

## Verification status
Source-level inspection completed. Build and device runtime tests were not possible in this environment: the ZIP has no Gradle wrapper and no system Gradle/Android SDK is available. Google AI Mode automation is dependent on Google's current page behavior and must be tested on the target Android device.
