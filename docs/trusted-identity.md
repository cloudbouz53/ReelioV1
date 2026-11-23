# Trusted identity configuration (operator guide)

ReelioV1's production packaging gate and on-device live-staging gate compare a build's cloud target
against an **approved identity anchor**. So that no account-tied identifier ships in public source,
that anchor lives in a mandatory, gitignored local file rather than in the build script or Kotlin
constants (owner decision A, `prepare-public-release`).

This file is **never** committed, exported, or published. `/identity/` is in `.gitignore` and excluded
from every fresh export.

## Contributor builds need none of this

A contributor can clone the public tree and run, with only a JDK and the Android SDK:

```bash
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
```

With no identity file present the app builds in an unconfigured state: Firebase is not initialised and
no Worker is contacted. To use cloud sync a contributor supplies **their own** Firebase project and
Cloudflare Worker through the explicit build properties documented in `README.md` and
`app/build.gradle.kts` (`reelioFirebaseProjectId`, `reelioFirebaseApiKey`, `reelioFirebaseApplicationId`,
`reelioWorkerUrl`, `reelioGoogleWebClientId`). The production release gate and live-staging gate stay
**fail-closed** without a provisioned anchor — a plain `assembleRelease` cannot produce a signed
official artifact.

## The anchor file (trusted operators only)

Create `identity/trusted-identity.json` at the repository root with this exact shape:

```json
{
  "schemaVersion": 1,
  "production": {
    "projectId": "<approved production Firebase project id>",
    "firebaseAppId": "<approved production Firebase Android app id>",
    "workerUrl": "<approved production Worker origin, https://...>",
    "googleWebClientId": "<approved production Google Web OAuth client id>"
  },
  "stagingDenyList": {
    "existingProjectNumber": "<existing/shared Firebase project number to deny>",
    "existingFirebaseAppId": "<existing/shared Firebase app id to deny>",
    "existingAccountWorkerSuffix": "<existing/shared Cloudflare account suffix to deny>"
  }
}
```

- `production` is the **expected** anchor the release gate compares the per-build cloud tuple against.
  It must hold the exact approved production identity. The per-build `-P` / `ORG_GRADLE_PROJECT_*`
  cloud tuple is the **actual** input; the two are deliberately separate inputs.
- `stagingDenyList` names the existing/shared environment a new isolated staging run must never reuse.
  It is injected into the debug BuildConfig so the on-device `StagingTargetPolicy` can refuse it.

## Fail-closed semantics

The loader is strict. Any of the following refuses the operation (never a permissive default):

- file **absent** → production release refused; on-device staging refuses every real-cloud target
  (`TRUSTED_IDENTITY_UNAVAILABLE`);
- file **unreadable**, **malformed JSON**, **duplicate keys**, **unknown keys**, **wrong types**,
  **blank or missing required values**, or `schemaVersion != 1` → refused.

A blank deny-list can never widen acceptance: the policy's first rule refuses every target when the
deny-list is unprovisioned, so a blank account suffix cannot reach a `endsWith("")` match-all.

## Verify the wiring

```bash
# Strict-parser self-test (synthetic fixtures; no real identifier needed):
./gradlew :app:verifyTrustedIdentityParsing

# Differential equivalence: externalized policy vs the pinned reference over a 49-case corpus.
# The real-identity variant runs only when the anchor is provisioned, and prints only a count:
./gradlew :app:testDebugUnitTest --tests 'com.boz.reeliov1.data.staging.StagingTargetPolicyDifferentialTest'

# Production gate (requires signing inputs + production cloud tuple + --no-configuration-cache):
./gradlew :app:validateProductionReleaseInputs --no-configuration-cache
```

## Trust model and limits

The anchor's integrity rests on the security of the operator's build host — the same trust root that
holds the signing keystore. A gitignored file is **not** an independently administered, signed policy
and does not establish tamper-resistance on a compromised host. The differential test proves the
externalized gate makes the *same decisions* as the former pinned gate; it does not prove
tamper-resistance. Signing, Firebase and OAuth gates are unchanged. Never weaken these gates to make a
public build pass; the public path is contributor-only by design.
