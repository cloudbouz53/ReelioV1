# TikTok fixtures — 2026-10-18, ATLAS fix1

Release sanitization (2026-11-04): the two captured challenge pages and video page
were replaced with synthetic fixtures. They no longer reproduce a captured hash
problem or retain creator/caption/content-hash metadata.

- `challenge-binary-synthetic.html`: prefix = SHA-256 of UTF-8
  `reelio-public-test-binary`; digest = SHA-256(prefix + ASCII `94`). Base64 encode
  both in `v.a` / `v.c`, then Base64 encode compact JSON. Nonce 94 takes 95 iterations.
- `challenge-empty-cookie-synthetic.html`: same recipe with label
  `reelio-public-test-empty-cookie` and nonce 50; explicitly empty `waforiginalreid`.
  No scripts, telemetry endpoints, signature or session values remain.
- `video-structured-synthetic.html`: retains the parser field structure and stream
  alternatives; fictional caption/creator, reserved CDN URLs. Removed Uri, UrlKey,
  FileHash and FileCs. The numeric content ID remains as a public parser identifier.
- `status-synthetic.html`: generated status-code/message-only geographic-denial response (not live evidence).

Real evidence metadata (no cookies or signed URLs):

- `native-live-fix2-evidence.json`: current corrected measurements after production
  validation was removed and exported cookies restricted to tt_chain_token. Three
  native cold/warm pairs passed with engine validateTopN=1, no in-call pacing,
  206 / 1,024-byte MP4, and anonymous 403. Includes the initial failed test-observer
  attempt (MEDIA_VALIDATION_FAILED, two requests, warm not attempted). Values are
  sanitized metrics only; cookie names in the first-party jar note have no values.

- `native-live-evidence.json` (HISTORICAL; latency/request counts superseded by fix2):
  after ATLAS cleared the core cookie fix, three separate
  native TiktokLiveTest invocations passed cold/warm (six rows). Preserves safe helper
  metrics plus reported 206 / 1,024-byte MP4 probe results; WAF absent, cookie-bound
  validation passed, no-cookie comparison 403 throughout. No cookie/token values or
  signed URLs. The initial JUnit return-type failure made zero network requests.

- `challenge-original-flow-evidence.json`: profile GET → solve (95 iterations) → cookie
  → second GET, HTTP 200 with rehydration and no further challenge.
- `session-video-evidence.json`: independent solved profile (51 iterations), then
  historical candidate's geographic denial. No profile post IDs were exposed.
- `alternate-video-evidence.json`: matching public video plus contextual Range 206 /
  1,024 MP4 bytes and no-cookie Range 403 / 504 HTML bytes.
- `video-pow-cookie-evidence.json`: that video's cold minimal-profile GET bypassed WAF;
  `tt_chain_token`-only Range 206 / 1,024 MP4 bytes, other cookies without that token
  403 / 502 HTML bytes. This demonstrates necessity/sufficiency for this URL/session.
- `video-capture-evidence.json`: historical candidate's direct status-10204 response.
- `live-flow-evidence.json`, `challenge-flow-evidence.json`, and
  `challenge-minimal-flow-evidence.json`: preliminary direct-rehydration observations;
  script/item content was not retained in those probes.
- `live-evidence.json`: the original turn's first profile WAF observation; its earlier
  stop-at-first-challenge conclusion is superseded by the successful probes above.

Explicitly SYNTHETIC edge cases:

- `challenge-synthetic.html`: ASCII prefix `fixture-prefix`, nonce 7, no real session
  data; used for deterministic challenge/cookie transport and failure cases.
- `video-synthetic.html`: controlled watermark/codec/bitrate/artificial future-expiry
  metadata. Its target ID is aligned to the structured test video; creator/caption/media
  fields are fictional. It must not be cited as a real page.
- `photo-synthetic.html`: fictional carousel, music and image metadata; no real photo
  response was captured. `nonce="fixture"` is an inert script-attribute-order edge case.

Every file is under 150 KB. No raw response Set-Cookie, cookie value, visitorData,
nonce/signature value, signed CDN URL or account/browser credential is persisted.
The public video did not challenge; the actual PoW → second GET was on the profile.
Do not combine these into an invented single video-challenge trace. Unit tests are
network-free except loopback MockWebServer. Three native cold/warm invocations subsequently passed after ATLAS clearance; see
`native-live-evidence.json` and the extraction document for all measurements.

The final redistribution pass removed source identities, header dumps and the WAF
response excerpt from the historical JSON evidence. Numeric measurements, status
codes and cookie names (no values) remain factual historical observations, not
new live or synthetic success evidence.
