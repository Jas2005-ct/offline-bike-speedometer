# BikeMeter

Offline Android bike speedometer (Kotlin + Jetpack Compose + GPS foreground
service + SQLite). Shows live speed, trip distance, moving average, top
speed, total distance and full-tank fuel mileage. No backend, no
`INTERNET` permission — everything stays on the phone.

The full build/usage plan is in `bike-speedometer-guide.md` in the
accompanying guide document.

## Get the APK (no local Android Studio needed)

Branch flow is `feature/**` → `development` → `master` (PRs). Pushes to
`master`, `development`, and `feature/**` branches — and pull requests
into `master`/`development` — trigger the GitHub Actions workflow
`.github/workflows/build-apk.yml`, which compiles the app on GitHub's
machines and attaches `app-debug.apk` as a workflow artifact:

1. Open this repo's **Actions** tab.
2. Open the latest **Build APK** run.
3. Download the `BikeMeter-debug-apk` artifact and unzip it.
4. Copy `app-debug.apk` to your phone and install it (allow install from
   unknown sources for your file manager/browser when prompted).
5. Grant Location permission on first launch. Set the app's battery
   usage to **Unrestricted** so OEM battery savers don't kill tracking.

Artifacts are kept for 90 days. To cut a new one, push any change or run
the workflow manually from the **Actions** tab (**Run workflow** button).

## Build locally (optional)

Requires JDK 17 and an Android SDK:

```bash
./gradlew assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

## Notes

- Trips checkpoint every 30 s / 500 m, so a killed ride is recoverable
  (Resume / Finish / Discard) instead of lost.
- Export CSV backups from the app before uninstalling — uninstalling
  deletes the local database.
