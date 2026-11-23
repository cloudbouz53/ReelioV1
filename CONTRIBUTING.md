# Contributing to ReelioV1

Thank you for your interest. This guide explains how to build and test the project **without any private
production credentials**, and how public contributor builds differ from trusted production releases.

> The contribution policy (whether external pull requests are accepted) is set by the owner when the
> repository is published. The project license is **Apache-2.0, selected by the owner conditional on
> rights confirmation (still pending)**;
> by submitting a contribution you agree your contribution is licensed under the project license once
> confirmed. Do not submit material you do not have the right to license.

## Contributor builds vs trusted production releases

ReelioV1 has two deliberately separated build paths:

- **Contributor build (public):** debug APK, JVM unit tests, lint, the Cloudflare Worker test suite and
  the Firestore rules emulator tests. These need **no** Firebase project, Cloudflare account, signing
  key or trusted-identity file. The app starts unconfigured; to exercise cloud sync you supply **your
  own** Firebase project and Cloudflare Worker via the explicit build properties below.
- **Trusted production release (private):** a signed official APK bound to the approved production
  identity. This requires privately provisioned signing material, the production cloud tuple, and the
  gitignored `identity/trusted-identity.json` anchor (see [`docs/trusted-identity.md`](docs/trusted-identity.md)).
  The production packaging gates **fail closed** without these; a plain `assembleRelease` cannot produce
  a signed official artifact. Contributors never need this path, and the gates are never weakened to
  make a public build pass.

## Prerequisites

- A JDK. Local verification used Android Studio's bundled OpenJDK (JBR) 25; CI uses a supported LTS JDK
  (see `.github/workflows/`). Gradle 9.6.0 is fetched by the wrapper.
- The Android SDK with platform 37 (`ANDROID_HOME`, or `local.properties` with `sdk.dir`).
- Node.js (the Worker suite was verified on Node 24 and 26) and npm.
- For the Firestore rules emulator tests: Java, Node and `firebase-tools` (the emulators download on
  first run).

The project uses a Kotlin **pre-release** (`2.4.20-Beta1`) and pinned AGP/Room/KSP/Firebase BOM versions.
**Do not change these casually**; dependency or version changes need justification and focused regression
tests.

## Build and test (contributor path)

```bash
export ANDROID_HOME=/path/to/android/sdk
./gradlew :app:assembleDebug          # debug APK
./gradlew :app:testDebugUnitTest      # JVM unit tests
./gradlew :app:lintDebug              # Android lint

# Cloudflare Worker (no deployment, no credentials):
cd worker && npm ci && npm test       # unit suite
npm run test:acceptance               # Miniflare/workerd acceptance (disposable local R2)

# Firestore rules emulator suite (disposable demo emulators, no live project):
firebase/run-emulator-tests.sh
```

To run the app against your own cloud project, pass the explicit properties (never commit them):
`-PreelioFirebaseProjectId=... -PreelioFirebaseApiKey=... -PreelioFirebaseApplicationId=...
-PreelioWorkerUrl=... -PreelioGoogleWebClientId=...`. See `app/build.gradle.kts` for the exact names and
the checks applied.

## Known validation limits

Some instrumented tests fail on the unmodified baseline (they need Firebase emulators running, an
isolated `.validation` build, or a system document picker unavailable on headless emulators). These are
**inherited, not new**; see the validation-status table in `README.md`. Do not "fix" a test by weakening
an assertion; fix the implementation or the environment.

## Rules

- **No secrets, ever.** No API keys, tokens, keystores, `google-services.json`, `production-target.json`,
  `identity/trusted-identity.json`, or personal infrastructure identifiers in commits, logs or fixtures.
  Use documented synthetic fixture values.
- Keep changes minimal and scoped; no drive-by refactors, renames or dependency bumps.
- Strings use `stringResource`, with every key present in both `values/` and `values-ar/`.
- Tests use hand-written fakes (no MockK/Mockito); camelCase test names; Compose UI tests use
  `createComposeRule`.
- Return errors as `DataResult`; do not throw across layers.
- Run the narrowest relevant tests for your change, plus lint. Critical Room/sync/auth/rules regression
  tests must never be skipped or bypassed.

## Reporting security issues

Do **not** open a public issue for a security problem. See [`SECURITY.md`](SECURITY.md) — reports go
through GitHub Private Vulnerability Reporting once the repository is published.
