#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")" && pwd)"
: "${SCRATCH:?Set SCRATCH to an absolute disposable session directory}"
: "${FIREBASE_CLI:?Set FIREBASE_CLI to the firebase-tools 15.35.0 executable}"
[[ "$SCRATCH" = /* && -d "$SCRATCH" ]] || { echo 'SCRATCH must be an existing absolute directory' >&2; exit 1; }
node -e 'const [major,minor]=process.versions.node.split(".").map(Number); if(major!==24 || minor<12) process.exit(1)' || {
  echo 'Use Node 24.12+ in the 24.x line' >&2; exit 1;
}
[[ -s "$ROOT/firestore.rules" ]] || { echo 'Rules missing; refusing permissive emulator fallback' >&2; exit 1; }
[[ "$("$FIREBASE_CLI" --version)" = 15.35.0 ]] || { echo 'Expected Firebase CLI 15.35.0' >&2; exit 1; }
export FIREBASE_EMULATORS_PATH="$SCRATCH/firebase-emulators"
mkdir -p "$FIREBASE_EMULATORS_PATH"
printf -v TEST_COMMAND 'npm --prefix %q test' "$ROOT"
cd "$SCRATCH"
exec "$FIREBASE_CLI" --config "$ROOT/firebase.json" emulators:exec \
  --only auth,firestore --project demo-reelio-stage5 "$TEST_COMMAND"
