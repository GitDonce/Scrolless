# 01 — Hard Mode: Shorts gone for good

Status: plan only (written in a phone session). Code happens at the PC.
Scope: personal fork, sideloaded `oss` build. Not for upstream or Play.

## Why

Scrolless's **Block All** already kicks me out of YouTube Shorts every time
(`BlockOption.BlockAll` → `GLOBAL_ACTION_BACK` on `reel_player_page_container`).
That part is a real block, not a timer. What makes it soft is the way out:

| Escape hatch | Where |
|---|---|
| Pause button (5 min) | `TodayBlockingControls.kt` → `PauseButton`, `UserSettingsStore.setPauseUntil` |
| Switch mode to Daily Limit / Interval / Nothing | home screen mode picker → `BlockOption` |
| DM exemption | `DmExemptionRule` (YouTube rule at `BlockableApp.kt` ~218) |
| Turn the service off | system Settings → Accessibility |
| Force stop / clear data / uninstall | system Settings → App info, launcher, package installer |

Hard Mode closes all of them for a period I choose up front.

## Behaviour

1. **Start Hard Mode**: pick a period (7 / 30 / 90 days) and confirm by
   typing a sentence. Store `hardModeUntil` in `UserSettingsStore`.
2. While `now < hardModeUntil`:
   - Mode is forced to **Block All**. Picker is shown greyed out with
     "Locked until <date>".
   - **Pause** is hidden and `isPauseActive()` always returns false.
   - **DM exemption** is ignored for every app.
   - Blocked hours / limits are irrelevant (Block All wins).
   - Home screen shows a lock card: days left, Shorts blocked so far.
3. Hard Mode can't be ended early from inside the app. It ends on its own
   at `hardModeUntil`.

## Guard against switching it off (the "1 am" defence)

While Hard Mode is on, the accessibility service also watches the system
screens used to escape and presses Back (or Home) on them:

- Accessibility settings **page for Scrolless** (the toggle screen), not
  the whole Accessibility list.
- **App info for Scrolless** (Force stop, Clear storage, Uninstall).
- **Uninstall dialog** that names Scrolless (package installer, launcher
  long-press, Play Store).

Implementation notes:
- In Hard Mode, add these packages to `serviceInfo.packageNames` next to
  the blockable apps (see `updateServiceConfig`): `com.android.settings`,
  `com.google.android.packageinstaller`, `com.android.packageinstaller`,
  plus my phone maker's settings package if different (check with the
  inspector on my phone).
- Detect by window title / visible text containing the app label
  "Scrolless" + a settings-specific marker. Screens vary by phone maker, so
  keep the matchers in one place, like `BlockableApp`.
- New `BlockableApp`-style entry or a separate `SelfProtection` class.
  Keep it separate to make upstream merges easy.

**Emergency exit (must stay possible):** rebooting into **safe mode** turns
off third-party accessibility services, so I can always uninstall from
there. Write this in the Hard Mode confirm screen so I'm never truly stuck.

## Hide the Shorts tab (phase 2)

So the habit tap goes nowhere instead of open → bounce:
- On YouTube windows, find the bottom-bar node with text/contentDescription
  "Shorts" (label depends on phone language, so keep a list) →
  `getBoundsInScreen` → draw a `TYPE_ACCESSIBILITY_OVERLAY` patch in the
  bar colour that swallows taps. Reuse the pattern in
  `ui/overlay/BlockedContentOverlayManager.kt`.
- Hide the patch when YouTube isn't in front, the bar is hidden
  (fullscreen / keyboard), or bounds are empty. Follow dark/light mode.
- The Block All bounce stays as the safety net.

## Housekeeping

- Build **`ossRelease`** signed with my own key for daily use. The debug
  build has an exported `ScreenshotSeedReceiver` (debug-only test data
  loader) and a different app id.
- Optional: `android:allowBackup="false"` so nothing is copied to my Google
  backup. Not required for privacy (it goes to my account, not the dev).
- Keep my changes small and behind a `hardMode` flag/file set, so I can
  pull upstream updates (YouTube detection fixes) with few conflicts.
  Upstream: `duartebarbosadev/Scrolless`.

## Privacy audit (done 2026-12-21, upstream commit f04999a)

- No INTERNET permission declared in any manifest. No network code, no
  analytics, no crash reporting.
- Play in-app review lib only in the `play` flavor. `oss` has none.
- Data: settings + usage sessions in a local Room DB.
- Still to confirm on every build: the merged APK has no
  `android.permission.INTERNET` (`aapt2 dump permissions <apk>`).

## Test checklist

- [ ] Block All: Shorts from tab, Home shelf, search, chat link → bounced
- [ ] Hard Mode on: Pause hidden, mode picker locked, DM videos blocked
- [ ] Opening Scrolless's accessibility toggle → bounced
- [ ] App info → Force stop / Clear storage / Uninstall → bounced
- [ ] Launcher long-press → Uninstall → bounced
- [ ] Other settings pages and other apps' App info still work normally
- [ ] Safe mode reboot → service off → uninstall possible (emergency exit)
- [ ] Hard Mode ends by itself at the end date
- [ ] Phase 2: Shorts tab hidden in dark + light mode, no stray patch in
      fullscreen / rotation
- [ ] APK has no INTERNET permission

## Open questions

- Default period: 30 days?
- Bounce from guarded settings screens to Back or to the Home screen?
- Also guard turning on Developer options / ADB? (Probably overkill.)
