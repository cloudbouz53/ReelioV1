# ReelioV1 R2 object service (Cloudflare Worker)

The only path for videos, audio, images, PDFs and transcript blobs to reach Cloudflare R2. It is
**not deployed** and holds no credentials in this repository.

## Contract

| Route | Method | Behaviour |
|-------|--------|-----------|
| `/healthz` | GET | Public liveness probe. |
| `/u/<scope>/<kind>/<name>[.<ext>]` | PUT | Authenticated upload. Streamed to the R2 binding; verified against the declared digest when it fits `VERIFY_MAX_BYTES`. |
| `/u/<scope>/<kind>/<name>[.<ext>]` | GET | Authenticated download. `x-reelio-sha256` and `x-reelio-integrity` are returned. |
| `/u/<scope>/<kind>/<name>[.<ext>]` | DELETE | Authenticated delete, idempotent (204 even when already absent). |

`<scope>` is the first 32 hex characters of `SHA-256(firebase uid)`. The Worker recomputes it from the
verified token's `sub` and refuses any key that does not match, so ownership is proved rather than
claimed. `<kind>` is one of `video`, `audio`, `image`, `pdf`, `transcript`, `content`; the request's
`Content-Type` must be legal for that kind and the key's extension must be the one that MIME implies.

Uploads are idempotent: re-PUT to the same key replaces the object rather than creating a second one, and
a content-addressed name (64 lowercase hex characters) additionally requires `x-reelio-sha256` to equal
it. Every upload must carry `x-reelio-sha256`; every download returns it.

## Authentication

Firebase ID tokens are verified *locally*: RS256 signature against Google's published certificates
(cached for up to an hour, refreshed on an unknown `kid`), plus `iss`, `aud`, `sub`, `exp`, `iat` and
`auth_time` checks. No Admin SDK, no service account and no shared secret is needed — the Worker never
mints a token, it only refuses bad ones.

## Integrity boundary

Every upload carries `x-reelio-sha256`. What the Worker does with it depends on whether it can afford
to check it, and the answer is always reported rather than assumed:

- **Up to `VERIFY_MAX_BYTES` (default 8 MiB, env-overridable).** The Worker reads the body into a buffer
  bounded by that cap, hashes exactly the bytes it is about to store with `crypto.subtle.digest`, and
  refuses the upload with `400 DIGEST_MISMATCH` if it disagrees. A declared `content-length` that
  contradicts the received length is refused with `400 SIZE_MISMATCH`. The object is stored with
  `integrity: server-verified` in its custom metadata and receives `x-reelio-integrity: server-verified`.
- **Above the cap, or an unknown length.** The first chunks are read only until the cap is exceeded,
  then replayed ahead of the untouched remainder of the stream, so the object is still stored with
  memory bounded by the cap plus one chunk. The declared digest is recorded but *cannot* be checked, so
  the object is labelled `integrity: client-declared` in metadata and on download. That label is the
  contract: a client-declared digest is metadata, never evidence.

The verification path never trusts a client header to decide *whether* to verify: an omitted or
understated `content-length` cannot move an upload into the unchecked branch.

Why not stream a SHA-256 over the whole object? Web Crypto has no incremental digest, and a pure-JS
implementation cannot hash 256 MiB inside a Worker's CPU budget. A full server-side digest for
large objects therefore needs a different architecture (for example a queue consumer or an R2-side
digest), and is deliberately not claimed here.

## Deliberate trade-offs

- **Bytes are proxied, presigned URLs are not used.** A presigned URL is a bearer capability that
  outlives its request and leaks into logs; proxying keeps R2 credentials inside the Worker and lets every
  request be re-authorised.
- **Large objects carry a declared, not verified, digest.** See "Integrity boundary": the two cases are
  labelled distinctly instead of being presented as one guarantee.
- **A missing object and a foreign object differ only by status code, never by content.** Ownership is
  evaluated before storage is consulted.

## Tests

```
cd worker && node --test --test-concurrency=1 test/*.test.mjs
```

45 tests: key/scope parsing (including traversal and query-string attacks), real RS256 token
verification with a locally generated key, certificate → SPKI extraction, the integrity boundary
(server-verified vs client-declared, digest and length mismatches, replay of an over-cap stream), and
the full request handler against a fake R2 binding.

## Deploying

Deploying is a separate, explicit act and is **not** performed by any build here:

```
cd worker
npx wrangler login          # interactive, once
# set FIREBASE_PROJECT_ID and bucket_name in wrangler.toml
npx wrangler deploy
```

The bucket must be private. The only binding needed is `BUCKET`.
