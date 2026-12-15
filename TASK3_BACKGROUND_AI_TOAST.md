# Task 3 — Screen Pinning → Background AI → Answer Toast

## Implemented flow
1. User confirms the existing Pointer/Screen Pinning selection.
2. Existing Stage 11 Hybrid Extraction runs unchanged (primary capture/OCR, Accessibility fallback).
3. The Hybrid success callback sends extracted text to `BackgroundAiProcessor`.
4. The processor parses the question/options with `QuestionParser`, builds the Automatic Answer prompt, and loads Google AI Mode in its own dedicated `WebView`.
5. `AiResponseProvider` monitors the dedicated WebView; `AutoAnswerResponseParser` validates the response against the parsed options.
6. A valid answer produces a compact Toast such as `✓ B.`. Invalid/ambiguous/timeout results produce an error Toast and restore the selection overlay for retry.

## Isolation guarantees in code
- The new processor creates its own `WebView`; it does not use `FloatingService.webView`, `BrowserWindow`, `createBrowser()`, or `BrowserWindow.navigate/show/hide`.
- Existing `sendToAiMode()` remains in the source as the legacy visible-browser path, but the Screen Pinning Hybrid success callback now routes to `sendToBackgroundAi()`.
- The background WebView is released on success, failure, cancellation, or service destruction.
- Google WebView cookies are provided through Android's shared `CookieManager`; an existing Google login may therefore be available, but this depends on the installed WebView/provider and account state.

## Audit findings / limitations
- Before Task 3, `HybridExtractionController.Listener.onSuccess()` called `sendToAiMode(text)`, which navigated and displayed `BrowserWindow`. This was the exact point where the requested background path needed to branch.
- Stage 11 Hybrid extraction and the selection/capture permission flow were left unchanged.
- Google AI Mode's `udm=50` URL convention and its DOM structure are not a documented stable API. The existing response extractor/provider are reused, but runtime compatibility must be verified on the target device.
- No Gradle executable or Gradle wrapper is present in this source package/environment, so a Gradle build/APK test could not be run here. Do not treat this ZIP as a verified successful build.
