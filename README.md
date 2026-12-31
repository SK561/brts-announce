# BRTS Announce (Ahmedabad)

Hands-free, TalkBack-accessible Android app that automatically detects which **Ahmedabad Janmarg BRTS** route and direction you are travelling on purely from GPS coordinates, and speaks stop announcements out loud using pre-recorded Hindi **Ogg Opus (24 kbps, mono)** clips bundled directly inside the APK.

No route selection, no screen navigation, and **zero device text-to-speech**.

---

## Features

- **Zero-navigation single screen**: Start or stop announcements with one large high-contrast button, plus a single **Announce current stop** repeat control.
- **Automatic route & direction inference** ([`RouteMatcher.kt`](app/src/main/java/in/ahmedabad/brtsannounce/engine/RouteMatcher.kt)): Matches the live GPS track against all 109 BRTS route variants using bounding-box filtering, corridor proximity, travel heading alignment (to separate paired `U`/`D` directions), monotonic stop progression, and switch hysteresis.
- **Real-time stop announcements** ([`AnnouncementEngine.kt`](app/src/main/java/in/ahmedabad/brtsannounce/engine/AnnouncementEngine.kt)):
  - **`Janmarg station, X`** — at the stop, within 55 metres (`audio/arrival/<slug>.ogg` → *"जनमार्ग स्टेशन, X"*)
  - **`Next Janmarg station, Y`** — ~200 metres before the next stop (`audio/approach/<slug>.ogg` → *"नेक्स्ट जनमार्ग स्टेशन, Y"*)
  - **`Janmarg station, X. Next Janmarg station, Y`** — when the nearest/current stop changes or on **Repeat** (`audio/arrival/<X>.ogg` → `audio/common/pause.ogg` → `audio/approach/<Y>.ogg`)
- **Pre-recorded Opus audio only** ([`ClipAnnouncementPlayer.kt`](app/src/main/java/in/ahmedabad/brtsannounce/audio/ClipAnnouncementPlayer.kt)): Uses **Media3 ExoPlayer** with audio-focus ducking (`USAGE_ASSISTANCE_NAVIGATION_GUIDANCE` + `AUDIO_CONTENT_TYPE_SPEECH`) and uncompressed `.ogg` APK assets.
- **Screen-off operation** ([`BrtsForegroundService.kt`](app/src/main/java/in/ahmedabad/brtsannounce/service/BrtsForegroundService.kt)): Runs a foreground location service (`FOREGROUND_SERVICE_LOCATION`) with `FusedLocationProviderClient` and a brief partial wake lock during clip playback. Notification includes **Repeat** and **Stop** actions.
- **TalkBack-first accessibility**: Every control has explicit `contentDescription` / `stateDescription`, live status uses `accessibilityLiveRegion`, minimum touch targets are ≥ 56 dp (primary button 116 dp), and every press emits a haptic tick.

---

## Project Structure

```
brts-announce/
├── app/
│   ├── build.gradle.kts                 # minSdk 26, targetSdk 35, compileSdk 35
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml
│       │   ├── assets/
│       │   │   ├── stops.json           # All 584 BRTS stops (583 geocoded)
│       │   │   ├── routes_index.json    # Index of all 109 routes + bounding boxes
│       │   │   ├── routes/*.json        # 109 route files (one JSON file per route)
│       │   │   └── audio/
│       │   │       ├── manifest.json    # Codec/voice metadata & clip inventory
│       │   │       ├── common/          # pause.ogg (220ms silence separator)
│       │   │       ├── arrival/         # 195 clips: "जनमार्ग स्टेशन, X"
│       │   │       └── approach/        # 195 clips: "नेक्स्ट जनमार्ग स्टेशन, Y"
│       │   ├── java/in/ahmedabad/brtsannounce/
│       │   │   ├── BrtsAnnounceApp.kt
│       │   │   ├── audio/ClipAnnouncementPlayer.kt
│       │   │   ├── data/TransitModels.kt
│       │   │   ├── data/TransitRepository.kt
│       │   │   ├── engine/GeoMath.kt
│       │   │   ├── engine/RouteMatcher.kt
│       │   │   ├── engine/AnnouncementEngine.kt
│       │   │   ├── service/BrtsForegroundService.kt
│       │   │   └── ui/MainActivity.kt
│       │   └── res/                     # High-contrast accessible layout & vectors
│       └── test/                        # JUnit tests for GeoMath, RouteMatcher, AnnouncementEngine
└── tools/
    ├── convert_gtfs.py                  # Converts ahmedabad-transit-gtfs-pipeline -> assets/
    ├── station_hindi_names.json         # Devanagari pronunciations for all 195 route stops
    └── generate_audio_clips.py          # Generates consistent Hindi Opus 24 kbps mono clips
```

---

## Transit Data Source & Attribution

- Source: [notnamansinha/ahmedabad-transit-gtfs-pipeline](https://github.com/notnamansinha/ahmedabad-transit-gtfs-pipeline) (MIT License), agency `brt`.
- **584 BRTS stops** (583 with coordinates; `brt-601` has `null` coordinates upstream and is not referenced by any route).
- **109 BRTS routes**, each stored as its own JSON file under `app/src/main/assets/routes/<route_id>.json` (covering all **195** unique stop names across **212** routed stop IDs).
- Map coordinates include data derived from OpenStreetMap (ODbL). See [`NOTICE`](NOTICE).

To regenerate the JSON assets from a local checkout of the upstream repo:

```bash
python3 tools/convert_gtfs.py --source /path/to/ahmedabad-transit-gtfs-pipeline
```

---

## Bundled Hindi Audio Clips (Opus 24 kbps mono)

The GitHub Actions workflow ([`.github/workflows/build.yml`](.github/workflows/build.yml)) automatically replaces the offline placeholder chimes with **Google Translate online Indian Hindi voice** (`gTTS`, `lang="hi"`, `tld="co.in"`), trims excess silence, normalizes loudness, and encodes every clip as **Ogg Opus, 24 kbps, mono, 48 kHz**.

To regenerate locally on a machine with internet access:

```bash
pip install gTTS
sudo apt-get install ffmpeg

python3 tools/generate_audio_clips.py --engine gtts --gtts-tld co.in
```

Alternative engines are also supported:

```bash
# Microsoft Neural Hindi voice via edge-tts
pip install edge-tts
python3 tools/generate_audio_clips.py --engine edge-tts --voice hi-IN-SwaraNeural

# Offline Hindi Piper ONNX voice
python3 tools/generate_audio_clips.py --engine piper --piper-model /path/to/hi_IN-model.onnx
```

Every generated clip updates `app/src/main/assets/audio/manifest.json` with `"placeholder": false`.

All 195 unique route station names have curated Hindi Devanagari entries in [`tools/station_hindi_names.json`](tools/station_hindi_names.json) (including expanded acronyms like `R.T.O`, `G.C.S.`, `ONGC`, `CTM`, `DCIS`, `ISKCON`, `ISRO`, and `S.T.`).

---

## Build Steps

### Requirements

- **JDK 17** or **JDK 21**
- **Android SDK** with **Platform 35** (`android-35`) and **Build-Tools 35.0.0**
- Internet access on first build to download Gradle 8.8 and Maven dependencies (AndroidX, Material, Play Services Location, Media3 ExoPlayer)

### Build Debug APK

```bash
# Optional: set ANDROID_HOME if not already configured
export ANDROID_HOME=/path/to/android-sdk

# Build debug APK
./gradlew assembleDebug
```

Output APK:

```
app/build/outputs/apk/debug/app-debug.apk
```

### Run Unit Tests

```bash
./gradlew testDebugUnitTest
```

### Install on a Device

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### Permissions on First Launch

1. Tap **Start announcing** — grants **Precise location** (`ACCESS_FINE_LOCATION`) and **Notifications** (`POST_NOTIFICATIONS` on Android 13+).
2. For best screen-off reliability on Android 10+, open **App Info → Permissions → Location → Allow all the time**.
3. If TalkBack is enabled, you can double-tap **Start announcing**, lock the screen, and ride hands-free.

---

## License

Application code is provided under the MIT License. Upstream transit data retains its MIT and OpenStreetMap ODbL attributions — see [`NOTICE`](NOTICE).
