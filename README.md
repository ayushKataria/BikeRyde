# BikeRyde

A personal motorbike ride tracker: single & multi-day ride tracking, Strava-style graphics,
animated multi-day trip videos, fuel logging, and (planned) AI-assisted ride planning.

Local-first, no backend, no hosting cost. Native Android app built in Kotlin.

See [`BIKERYDE_DESIGNDOC.md`](./BIKERYDE_DESIGNDOC.md) for the full design and spec doc.

## Status

Early development. Build order follows the phases in the spec doc:

1. Core tracking + static graphics — **done**
2. Multi-day tracking + video export — **done**
3. Photo backgrounds + animation polish — **done** (see [Known gaps](#known-gaps))
4. AI ride planning — not started
5. Backup — **done** (manual, to a file the rider can keep in Google Drive; no built-in sync)

## Implemented vs planned features

### Implemented

- Single-day ride tracking with foreground-service GPS logging (`RideTrackingService`)
- Multi-day ride tracking, including a "still riding?" safety check-in notification
  (`MultiDayRideTrackingService`, `StillRidingWatchdog`, `StillRidingNotifier`)
- Ride history (with each route's rough shape), ride detail, and stop grouping/renaming along a route
- Static route image rendering (`StaticImageRenderer`, `RouteFrameDrawer`)
- Animated trip video rendering via `MediaCodec`/`MediaMuxer`, run in the background through
  WorkManager (`VideoRenderWorker`), with stop exclusion and duration customization; targets
  1080p60 and falls back to 30fps when the device's H.264 encoder can't sustain 60
- Photo backgrounds on rendered output: a cover photo for a static image, per-stop photos
  (crossfaded) for a single-day video, and per-day photos plus optional day captions for a
  multi-day video (`RenderEditFragment`, `RouteFrameDrawer`)
- A map design for rendered output (`MapDesignRender`), with the map itself drawn by MapLibre from
  free OpenFreeMap and AWS Terrain Tiles data (`MapBackdropLoader`, `assets/map_style.json`). In an
  emulator, map labels only get the right colors with `-gpu host`
- A 3D flyover version of the map video, drawn with OpenGL ES 3: `FlyoverSceneLoader` gets the ground and
  its map, `FlyoverPath` flies the camera, and `FlyoverRender` draws the frames
- Fuel log tracking with fill-up entries and a mileage trend chart (`FuelLogFragment`,
  `TrendLineChartView`)
- Local settings for units, AI mode, and API key fields (stored in plain
  `SharedPreferences` today, not yet encrypted)
- In-app updates from GitHub releases (`AppUpdater`)
- Manual backup to a file, and restore (`BackupFile`, `BackupRepository`)
- Onboarding flow

### Planned / not yet implemented

- AI-assisted ride planning (currently a "Coming soon" placeholder screen)
- On-device AI planning via MediaPipe LLM Inference (Gemma), with a cloud AI toggle
- Weather and places lookups via Open-Meteo and OpenStreetMap Nominatim/Overpass
- `EncryptedSharedPreferences` for API key storage (design spec §5.7; currently plain
  `SharedPreferences`)

### Known gaps

Small hardening items left over from the finished phases, not missing features:

- **Video encoder fallback.** The frame rate falls back from 60 to 30fps, but the resolution is
  fixed at 1080x1920: a device with no H.264 encoder that supports it fails the render, with no
  lower-resolution or software-encoder fallback (design spec §8). The 60→30 fallback has not been
  exercised on a low-end device.
- **Render photo cleanup.** Photos picked for a render are copied into app storage
  (`render_backgrounds`) and are not deleted when replaced, removed, or when the customize screen is
  left without generating. The design spec's `Photo` entity linking photos to rides is not
  implemented.

## Tech stack

Current implementation:

- Kotlin, XML layouts + Fragments, Jetpack Navigation component
- Kotlin Coroutines + `StateFlow` for tracking state
- Raw SQLite via a `SQLiteOpenHelper` (`RideDbHelper`) for ride/fuel data
- Plain `SharedPreferences`-backed repositories for settings
- Manual dependency wiring (no DI framework)
- `FusedLocationProviderClient` + `ForegroundService` for background GPS tracking
- `MediaCodec` / `MediaMuxer` for hardware-accelerated video rendering, driven by WorkManager

Planned (per the design spec, not yet wired in):

- MediaPipe LLM Inference API (Gemma) for on-device AI planning, with a cloud AI toggle
- Open-Meteo and OpenStreetMap Nominatim/Overpass for weather and places (free, no key required)

## Requirements

- Android Studio (latest stable)
- JDK 11+ (project is currently configured for Java 11 source/target compatibility)
- Android SDK, compileSdk 37 / minSdk 24 / targetSdk 37 (see `app/build.gradle.kts`)
- A physical device or emulator running Android 10 (API 29) or later recommended, given the
  background location and foreground service work involved

## Getting started

```bash
# clone and open in Android Studio, or build from the CLI:

# build a debug APK
./gradlew assembleDebug

# install on a connected device/emulator
./gradlew installDebug

# run unit tests
./gradlew test

# run instrumented tests on an emulator. Not on a phone with rides you want to keep: Gradle
# uninstalls the app afterwards, which deletes its data
./gradlew connectedAndroidTest
```

## Releases

The version is `versionName` in `app/build.gradle.kts` (`versionCode` is derived from it). When a
push to `main` contains a version that has no release yet, `.github/workflows/release.yml` builds a
signed APK and publishes it as GitHub release `v<version>`. The release notes are that version's
section in [`CHANGELOG.md`](./CHANGELOG.md), and the workflow fails if there isn't one.

The app installs these releases itself: Settings > Check for updates (`AppUpdater`). It can only
update a copy signed with the release key, so not a debug build installed from Android Studio.

The workflow needs these repository secrets (Settings > Secrets and variables > Actions):

| Secret | Value |
| --- | --- |
| `RELEASE_KEYSTORE_BASE64` | The keystore file, base64-encoded |
| `RELEASE_KEYSTORE_PASSWORD` | The keystore password (also used for the key) |
| `RELEASE_KEY_ALIAS` | The key alias, e.g. `bikeryde` |

To create a keystore:

```bash
keytool -genkeypair -v -keystore bikeryde-release.jks -alias bikeryde -keyalg RSA -keysize 4096 -validity 10000
```

Keep the keystore out of the repo and back it up. Android only installs an update signed with the
same key, so losing it means uninstalling the app, and its local ride data, to move to a new one.

## Backups

Settings > Backup saves all rides, fuel logs and settings as one gzipped JSON file (`BackupFile`),
wherever the rider chooses in Android's file picker, which can include cloud apps like Google Drive.
Restoring replaces the data on the phone, and can be undone. API keys and rendered images/videos
aren't included. Expect roughly 45 KB per hour of riding.

## API keys

This app does not ship with any default or shared API keys. Settings has fields for a places
API key and a cloud AI key for features that aren't wired up yet — weather/places lookups and
cloud AI planning are both still on the roadmap. Keys are currently stored in plain
`SharedPreferences`; migrating to `EncryptedSharedPreferences` is planned but not yet done.

## Project structure

```
app/
  src/main/java/com/ayushkataria/bikeryde/
    fuel/            # Fuel log model + repository
    media/            # Route/video rendering: MediaCodec encoding, stop grouping, image/file storage
    planning/          # Ride plan model (AI planning UI not yet built)
    ride/               # Ride tracking services, state, SQLite repository/helper
    settings/            # App settings model + SharedPreferences-backed repository
    ui/
      fuel/              # Fuel log screens
      history/            # Ride history screen
      home/                # Home screen
      onboarding/           # Onboarding flow
      placeholder/           # "Coming soon" placeholder screen (used by unbuilt features)
      render/                  # Render customization + preview screens
      ride/                     # Single-day/multi-day ride tracking + detail screens
      settings/                  # Settings screen
  src/main/res/          # Resources (layouts, navigation graph, icons, strings)
  src/test/               # Unit tests
  src/androidTest/         # Instrumented tests
```

## License

Personal project — license TBD.
