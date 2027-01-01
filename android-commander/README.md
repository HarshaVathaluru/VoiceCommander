# Voice Commander for Android (Native Local Operator)

A standalone Kotlin Android app (`com.voicecommander.android`) that discovers and launches **any installed app** directly via Android's `PackageManager`, reads and controls **currently open apps** via `AccessibilityService`, reports **real device status** (`BatteryManager`, `ActivityManager`, `StatFs`), and exposes a draggable **Floating Orb** overlay powered by Gemini AI-first planning.

**Zero hardcoded app dictionaries. Zero fake device stats. Zero committed API keys.**

## How It Works

| File | Responsibility |
| --- | --- |
| `AppLauncher.kt` | Dynamically queries `PackageManager` (`QUERY_ALL_PACKAGES`) and launches any installed app with `FLAG_ACTIVITY_NEW_TASK`. |
| `CommanderAccessibilityService.kt` | Reads live UI nodes inside the active app, taps matching buttons/items, types into input fields, scrolls/swipes, and runs global actions (`back`, `home`, `recents`, `notifications`, `quick_settings`, `lock`). |
| `DeviceStatusProvider.kt` | Reads genuine battery percentage/charging state, RAM usage, and free storage directly from Android APIs. |
| `GeminiPlanner.kt` | Sends the user command + discovered app labels + live screen nodes + real device summary to Gemini (`x-goog-api-key` header) and parses an allowlisted JSON plan (`<= 6` steps). |
| `ActionExecutor.kt` | Runs plan steps sequentially, waits for app window transitions after `launch_app`, blocks unsafe URL schemes, and requires confirmation for sensitive actions (`send`, `delete`, `pay`, `purchase`, `checkout`, `transfer`, `uninstall`, `lock`, `reset`). |
| `FloatingOrbService.kt` | Foreground microphone service displaying a draggable, edge-snapping glowing floating orb with optional **Custom Wake Name** hands-free listening (say your chosen name + command without tapping). |
| `MainActivity.kt` | Astra Obsidian edge-to-edge dashboard, live status pills, custom wake name controls, local Gemini API key storage (`SharedPreferences`), floating orb toggle, and typed command console. |

## Build & Install

### Option A: Cloud Build via GitHub Actions (No Android Studio Needed)

This repo includes [build-android-apk.yml](../.github/workflows/build-android-apk.yml), which automatically builds the Debug APK on GitHub whenever `android-commander/` changes (or when triggered manually).

1. Open your GitHub repo → **Actions** tab → **Build Android APK**.
2. Click the latest green workflow run.
3. Under **Artifacts**, download **`voice-commander-android-debug-apk`**.
4. Unzip it on your Android phone and install `app-debug.apk` (allow "Install unknown apps" for your file manager/browser).

### Option B: Local Build via Android Studio

1. Install **Android Studio** (JDK 17 bundled) on your PC.
2. Open **`android-commander/`** in Android Studio and let Gradle sync (`compileSdk 35`, `minSdk 26`, `targetSdk 35`, Kotlin `2.0.21`).
3. Build the APK:
   - **Build → Build Bundle(s) / APK(s) → Build APK(s)**
   - Output: `android-commander/app/build/outputs/apk/debug/app-debug.apk`
4. Copy `app-debug.apk` to your Android phone and install it (allow "Install unknown apps" for your file manager/browser).

## First-Time Setup on Your Phone

1. Open **Voice Commander**.
2. Tap **Enable Accessibility Control** → find **AI Voice Commander Control** → turn **ON**.
   - On Android 13+, if it shows *"Restricted setting"*, open **Settings → Apps → Voice Commander → ⋮ (top right) → Allow restricted settings**, then enable Accessibility again.
3. Tap **Enable Floating Orb Overlay** → allow display over other apps.
4. Tap **Grant Microphone Permission** → allow microphone (and notifications on Android 13+).
5. Paste your **Gemini API key** → tap **Save Key** (stored only inside private app `SharedPreferences` on your phone).
6. Tap **Start Floating Orb** — drag the orb anywhere and tap it from any app to speak commands.

## Privacy & Distribution Note

- **Sideload only:** Google Play restricts `QUERY_ALL_PACKAGES` and broad `AccessibilityService` usage for general consumer apps, so install this as your personal APK.
- **On-device control:** Only triggered when you explicitly tap the orb or run a command; no continuous background recording or screen logging.
- **iOS note:** Apple iOS does not allow third-party apps to inspect or tap inside other apps; this full local operator architecture is Android-only.
