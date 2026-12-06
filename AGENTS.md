# AGENTS.md

## Product & Connection Boundaries

- **Single article-library sync flow**: Bluetooth RFCOMM over an already-paired watch. Do not add manual IP/port Wi-Fi, acoustic-guided Wi-Fi, or pure-sound connection modes.
- **QR scanning scope**: Supported only for account binding and authenticated cloud-key delivery via a watch's internet `watch_pairing` QR — never as an article-library connection mode. Request `CAMERA` permission only after the user selects “扫码绑定手表”.
- **Bluetooth-proxy IP sync port constraint**: OPPO watch's system proxy truncates TCP destination ports `>= 32768` via a signed 16-bit short; keep `IP_SYNC_PORT_CANDIDATES` inside `1..32767` and disjoint from port `18765` (`LocalAudioProbeServer`). See `docs/bluetooth-proxy-ip-sync.md`.
- **Licensing**: App is MIT-licensed. `app/libs/com.heytap.msp_V3.7.1.aar` (OPPO Push SDK) is the only approved closed-source dependency; do not add others without approval.

## Non-Obvious Runtime Rules

- **Inbound external intent error visibility**: Errors from external intents (`HomeActivity.handleInboundIntent`, `importSharedFile`, or any new cold-start/share entrypoint) must report via `MainViewModel.showContentError` (page-independent Toast), **not** `showError` (rendered only inside `ImportActionsCard` on the Imports page, invisible on cold start). In-app file picker errors on the Imports page may continue using `showError`.

## Verification Commands & Host Unit Test Profiles

```bash
./gradlew :app:testDebugUnitTest                                     # Daily development + structural guardrails
./gradlew :app:testDebugUnitTest -PwatchrssTestProfile=on-demand     # Large projection & encoding regressions only
./gradlew :app:testDebugUnitTest -PwatchrssTestProfile=full          # Full unit suite (including test releases)
./gradlew lint                                                       # Android Lint
./gradlew :app:executeScreenshotTests                                # Verify UI screenshots (-Precord to update)
```

All test profiles retain the existing separate joint/P99 tasks; use `-PwatchrssTestProfile=full` when comparing historical full-suite results.

Structural invariants (Compose-only no XML layouts, `app/libs` allowlist, `productionSetting()` push credentials, prohibited manifest permissions, `pairing/` decoupled from Compose, IP sync port range, contiguous Room migrations, inbound intent `showContentError` usage, exported activities & backup exclusions) are enforced automatically by `RepoGuardrailsTest` and `AppAccessManifestTest`.
