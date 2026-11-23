# ReelioV1

> **Status: pre-release source snapshot. Not production-ready.** Cross-device sync is not verified, parts of the
> automated validation fail (known, pre-existing, listed below), and the licensing of some bundled material is
> unresolved. Do not rely on this code for anything that matters to you yet.
>
> **License: Apache-2.0 selected by the owner, conditional on rights confirmation — not yet a grant.** The tree
> contains an Apache-2.0 `LICENSE` and a `NOTICE`, but the owner has not yet confirmed the rights needed to license
> all included material, and `third_party/README.md` records the unresolved PlatformDetector owner rights grant.
> Selecting a license is not proof of ownership; no rights are granted until the confirmation is given.

ReelioV1 is an Android app that turns links to short videos (YouTube, Instagram, Facebook, TikTok) into a searchable
personal library of bilingual (English / Arabic) notes: it extracts the media on the device, transcribes it, and
generates a structured summary with an AI provider you configure.

## Architecture

```
Compose UI -> ViewModels -> Repository -> Room (local source of truth)
                                           -> durable mutation outbox -> sync engine -> Cloud Firestore
Firebase Auth identifies the user.   Media files -> Cloudflare Worker (worker/) -> Cloudflare R2.
AI processing (transcription + summary) runs from the device through OpenRouter, using the user's own API key.
```

* The app is **offline-first**: Room is the only local storage authority and every change is written locally first.
* There is **no application server**. An earlier FastAPI/Redis backend and its "LEGACY" storage mode were removed. A one-way importer (`data/local/importer/`) can still read
  files written by that older version.
* The OpenRouter key is entered by the user in Settings and stored encrypted per account; it is never part of the
  repository or of the build.

## Repository layout

| Path | Contents |
| --- | --- |
| `app/` | The Android application (`:app`, Kotlin + Jetpack Compose, min SDK 24, target SDK 37) |
| `app/src/main/java/com/boz/platformdetector/` | Media extraction (platform detection, download, HLS) |
| `worker/` | Cloudflare Worker that is the only path to R2 (Node test suite included) |
| `firebase/` | Firestore rules, emulator configuration and the emulator test runners |
| `docs/` | Redistribution evidence inventories; the Android inventory is historical and incomplete |
| `third_party/` | Notices for bundled third-party material (see `third_party/README.md`) |

## Building

Requirements: a recent JDK (the checks in this README were run with Android Studio's bundled OpenJDK 25.0.3; other
JDKs were not tried), the Android SDK with platform 37, and network access for Gradle on the first build. Gradle 9.6.0 is fetched by the wrapper.

```bash
export ANDROID_HOME=/path/to/android/sdk      # or create local.properties with sdk.dir=...
./gradlew :app:assembleDebug                  # debug APK
./gradlew :app:testDebugUnitTest              # JVM unit tests
./gradlew :app:lintDebug                      # Android lint
```

The project uses a Kotlin **pre-release** (`2.4.20-Beta1`) and pinned AGP/Room/KSP versions; do not change them casually.

### Cloud configuration

No Firebase, Cloudflare or Google identifiers are needed to build and run the unit tests. Cloud values are supplied
**only at build time** through explicit Gradle properties (`reelioFirebaseProjectId`, `reelioFirebaseApplicationId`,
`reelioFirebaseApiKey`, `reelioWorkerUrl`, `reelioGoogleWebClientId`, plus activation switches); see
`app/build.gradle.kts` for the exact names and the checks applied. Without them the app starts in an unconfigured
state: Firebase is not initialised and the Worker is not contacted (processing a link still calls OpenRouter and the
video platform you pasted). The official release build is additionally guarded by signing and
production-configuration gates that are deliberately not bypassable by a plain `assembleRelease`.
**No keystore, API key or deployment file is part of this repository**, and you must supply your own Firebase project
and Cloudflare account to use cloud sync. See `firebase/` and `worker/README.md`.

## Validation status (2026-11-22)

What was run, on the clean snapshot:

| Check | Result |
| --- | --- |
| JVM unit tests | **1277 run, 2 skipped, 0 failed** (1 pre-existing skip; 1 real-identity differential that assumes out without the private anchor) |
| Android lint, debug build | pass |
| Release variant compile and dex | pass (a **signed** release APK is not produced here: the production signing/config gates refuse it) |
| Cloudflare Worker tests (`npm test` + `npm run test:acceptance` in `worker/`) | 48 unit + 15 acceptance passed |
| Firestore rules tests (`firebase/run-emulator-tests.sh`) | 38 passed |
| Two-installation sync scenario, default path (historical harness) | 8 of 8 phases passed (2 emulators) |
| Instrumented suite (`connectedDebugAndroidTest`, one emulator) | 800 executed: 607 passed, 158 skipped by unmet opt-in conditions, **35 failed** |
| historical Android emulator harness | **fails in its first phase** (9 of 321 tests); later phases never ran |

**Known failures are inherited, not new.** The same 35 instrumented failures (12 test classes) and the same 9 failures
in the first emulator phase occur on the unmodified code from before the backend was removed. Causes seen include
tests that need Firebase emulators or an isolated `.validation` build, a headless emulator that cannot open the system
document picker, and several Room commit assertions. They are **not** passes and are not fixed here.

**Never executed:** the remaining phases of the Android emulator script (restart/process-death, durability, picker,
snapshot sweeps), the optional x06/x08/Phase-I two-device blocks, any run against a real Firebase project or a deployed
Worker, any physical device, and a signed release build.

**Known coverage gaps:** no executing walk of the Settings sub-screens, no JVM test of Room note save/delete
idempotency, and no instrumented "account switches while the file picker is open" test for the guarded exporter.

These results are historical evidence; they do not establish publication or production readiness.

## Security and privacy

Please read [`SECURITY.md`](SECURITY.md). Never commit secrets; report vulnerabilities privately.

## Contributing

See [`CONTRIBUTING.md`](CONTRIBUTING.md) for how to build and test the project without private production
credentials, and the distinction between public contributor builds and trusted production releases.
The contribution policy (whether external contributions are accepted) is set by the owner at publication.

An Arabic version of this README is available in [`README.ar.md`](README.ar.md).
