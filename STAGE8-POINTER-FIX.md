# Stage 8 Pointer Mode flow correction

## Updated interaction

1. Selecting Pointer Mode closes the visible browser window and immediately attaches `PointerOverlay` using `WindowManager`.
2. No `MediaProjection` instance is created and no screen-recording consent dialog is launched when Pointer Mode opens.
3. Cancel (`X`) removes the overlay and returns to `Mode.NONE` while keeping the floating bubble.
4. Confirm (`✓`) launches `CapturePermissionActivity` and requests Android screen-capture consent.
5. If consent is denied, the existing selection overlay remains active so the user can retry or cancel.
6. If consent is granted, the service removes the overlay and bubble before creating the one-shot `MediaProjection` virtual display, then crops the selected rectangle into app cache.
7. Projection, virtual display, and image reader are released after completion or failure.

## Android 13 capture mechanism

`MediaProjection` remains the appropriate public Android API for capturing another app's screen. `SYSTEM_ALERT_WINDOW` only authorizes drawing overlays; it does not grant screenshot access. Android therefore presents its own consent UI, now deferred until the explicit confirm action. The manifest declares the `mediaProjection` service type and its foreground-service permission. The service is initially promoted with `FOREGROUND_SERVICE_TYPE_NONE`; it is promoted to `FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION` only after consent succeeds. This is important for Android 13+ lifecycle correctness and avoids starting the projection-type foreground service when the user merely opens Pointer Mode.

## Runtime diagnosis limitation

No device Logcat export was included with the request. Source inspection confirms the previous ordering defect (permission activity launched on Pointer Mode entry, overlay created only after projection startup). The exact thrown runtime exception from the reported device cannot be established without its Logcat stack trace.
