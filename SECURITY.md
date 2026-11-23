# Security policy

> **Reporting channel decided by the owner (2026-11-22):** GitHub Private Vulnerability Reporting,
> enabled by the owner when the public repository is created. No email address is invented.

## Project status

ReelioV1 is a **pre-release, not production-ready** source snapshot. There are no supported releases, so no version
currently receives security fixes. Treat every build as experimental, and do not use it with data you cannot lose
or credentials you cannot rotate.

Known limits that are security-relevant:

* Cross-device sync and the production Cloudflare Worker/Firebase configuration are **not verified** (see the validation status in `README.md`).
* Part of the automated validation fails on the unmodified code as well (see `README.md`, "Validation status").
* A fresh OSV query of the exact resolved release-runtime artifacts and the Worker npm lockfile returned zero known advisories (see `docs/RELEASE_RUNTIME_CLOSURE.json`). Database coverage is limited; zero findings is not proof of absence.
* The project builds on a Kotlin pre-release compiler.

## Reporting a vulnerability

**Do not open a public issue for a security problem.**

Report privately through **GitHub Private Vulnerability Reporting** — the "Report a vulnerability"
button on the repository's Security tab. The owner enables this channel when the public repository is
created; until then no public reporting channel exists. No email address is published for security
reports, and none should be invented.

Please include the affected component and commit, steps to reproduce, and the impact you believe it has. Do not include
other people's personal data in a report. No response time or bounty is promised for this pre-release project.

## Scope

In scope: the Android app (`app/`), the Cloudflare Worker (`worker/`), the Firestore rules and emulator tooling
(`firebase/`), and the build scripts.

Out of scope: third-party services (Firebase, Cloudflare, OpenRouter, the video platforms), vulnerabilities that exist
only in an unmodified upstream dependency (report those upstream), and issues that require a rooted device or physical
access to an unlocked device.

## Design notes relevant to reviewers

* **Secrets are never stored in the repository.** The OpenRouter API key is entered by the user and stored encrypted
  per account on the device. Firebase and Worker configuration is supplied only at build time. Signing keys are held
  outside the repository.
* **Per-user isolation.** Local rows and cloud documents are keyed by the Firebase user id; Firestore rules enforce
  ownership. The Worker verifies Firebase ID tokens and scopes every object to the caller.
* **Local-first data.** Deleting data on a device does not by itself delete cloud media; remote deletion requires additional safeguards.
* **No application server.** The former FastAPI/Redis backend was removed; there is no server-side component other than
  the Worker.

If you believe you found a leaked credential in this repository or its history, report it privately as above and do
not use it.
