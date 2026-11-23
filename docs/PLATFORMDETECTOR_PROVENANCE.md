# PlatformDetector expression-level provenance dossier

Change: `prepare-public-release`, task group 5 (owner decision B). Date: 2026-11-22.
Scope: read-only expression-level review of `com.boz.platformdetector` in the canonical candidate
`ReelioV1-public-export-wtognxv9/public-candidate-work/`, plus a read-only inspection of the sibling
repo `~/AndroidStudioProjects/PlatformDetector`. No app source was edited and no functionality removed.

## Method

- Marker scan of every source/test file for copied-expression and attribution signals
  (`yt-dlp`/`youtube-dl`, `adapted/ported/based/derived/copied from`, `copyright`, `@author`,
  `licensed under`, `SPDX`, license names, upstream repository URLs).
- Targeted expression comparison of the one flagged file (`YoutubeClients.kt`) against yt-dlp
  upstream `yt_dlp/extractor/youtube/_base.py` (master HEAD, fetched 2026-11-22; not a pinned tag).
- Scrutiny of the plausible porting suspects (`JsChallengeSolver.kt`, `TiktokChallenge.kt`,
  `FacebookSjsReader.kt`, DASH/HLS parsers) for copied algorithm expression.
- Candidate-to-sibling file comparison (the per-file sha256/line-similarity index already in
  `docs/REDISTRIBUTION_PROVENANCE.json`); sibling git history inspected for external contributors.

## Findings

1. **No third-party copied expression detected.** No file carries a copyright/author/license/SPDX
   header or a derivation attribution. The code is original Kotlin implementing standard protocols
   (YouTube InnerTube, MPEG-DASH ISO/IEC 23009-1, HLS) through Android `MediaExtractor`/`MediaCodec`/
   `MediaMuxer` and OkHttp APIs. Standard-protocol implementation and platform-API usage are not
   copied expression from a specific upstream library.
2. **The only upstream reference is factual, public-domain data.** `YoutubeClients.kt:15` states
   "Protocol data, verified against yt-dlp INNERTUBE_CLIENTS and live requests on 2026-10-18."
   The two client profiles (VISIONOS numericId 101 / version 1.02 / Apple; ANDROID_VR numericId 28 /
   version 1.65.10 / Oculus) match yt-dlp's factual InnerTube constants exactly. These are YouTube API
   protocol facts (client names, numeric ids, version strings, device fields), not copyrightable
   expression; yt-dlp is dedicated to the public domain under the **Unlicense**. The Kotlin expression
   (a two-entry `data class` map + `buildJsonObject` + OkHttp `Request.Builder`) is original and
   structurally unlike yt-dlp's Python `INNERTUBE_CLIENTS` dict. **No notice obligation arises.**
3. **No signature-deciphering code is present.** `JsChallengeSolver.kt` is only a `fun interface`,
   redacted data classes and an `UnavailableJsChallengeSolver` stub returning `CIPHER_REQUIRED`; it
   implements no player-transform algorithm, so no yt-dlp/youtube-dl decipher expression is copied.
4. **Fixtures are synthetic/controlled.** Per the per-platform fixture READMEs, former capture
   excerpts were replaced with controlled generator output / synthetic edge cases; no creator captions,
   account ids, captured manifests or audiovisual works are claimed. Public target ids are inert parser
   inputs; media URLs use reserved example domains or the parser-required `googlevideo.com` allowlist.
5. **Candidate is owner-developed, evolved from the sibling.** The sibling repo has 11 commits, a single
   author/committer (`Mac <mac@MacBook-Air.local>`), and no external contributor or co-author markers.
   The candidate is a modified subset (some files identical, some modified; candidate adds
   `Mp4CodecProbe.kt` and `TranscriptionMediaSelector.kt`; sibling-only UI/MainActivity/content/post/
   reel/summary packages are not in the candidate). **Git authorship alone is not proof of exclusive
   ownership** (owner decision B); the sibling has **no LICENSE/NOTICE/COPYING file**.

## Per-file disposition — main source (42 files)

Disposition classes: **Original** = original expression, no third-party copying detected;
**Original + PD-fact** = original expression incorporating public-domain factual protocol data.
Rights authorization is separately **pending** for every file (see Limitations); disposition here is
about expression provenance, not a rights grant.

| File | Expression disposition |
| --- | --- |
| `app/src/main/java/com/boz/platformdetector/download/AndroidMediaMuxer.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/download/DashDownloadPlan.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/download/DownloadSelection.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/download/DownloadTransport.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/download/HlsDownloadPlan.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/download/Mp4CodecProbe.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/download/OptionalManifests.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/extraction/DashManifest.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/extraction/Diagnostics.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/extraction/Errors.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/extraction/ExtractionEngine.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/extraction/ExtractionModule.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/extraction/HlsManifest.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/extraction/Http.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/extraction/MediaValidator.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/extraction/Models.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/extraction/PlatformDetector.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/extraction/StreamSelector.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/extraction/facebook/FacebookDash.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/extraction/facebook/FacebookExtractor.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/extraction/facebook/FacebookPayload.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/extraction/facebook/FacebookReelQuery.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/extraction/facebook/FacebookUrls.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/extraction/facebook/post/FacebookPostCandidate.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/extraction/facebook/post/FacebookPostExtractor.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/extraction/facebook/post/FacebookPostStrategies.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/extraction/facebook/post/FacebookPostUrls.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/extraction/facebook/post/FacebookSjsReader.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/extraction/instagram/InstagramDash.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/extraction/instagram/InstagramExtractor.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/extraction/instagram/InstagramPayload.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/extraction/instagram/InstagramUrl.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/extraction/tiktok/TiktokChallenge.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/extraction/tiktok/TiktokExtractor.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/extraction/tiktok/TiktokParser.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/extraction/tiktok/TiktokUrl.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/extraction/youtube/JsChallengeSolver.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/extraction/youtube/VisitorDataCache.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/extraction/youtube/YoutubeClients.kt` | Original expression; factual InnerTube protocol data verified against public-domain yt-dlp (Unlicense) |
| `app/src/main/java/com/boz/platformdetector/extraction/youtube/YoutubeExtractor.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/extraction/youtube/YoutubePlayerParser.kt` | Original |
| `app/src/main/java/com/boz/platformdetector/transcription/TranscriptionMediaSelector.kt` | Original |

## Per-file disposition — tests (33 files + 1 cross-package)

| File | Expression disposition |
| --- | --- |
| `app/src/test/java/com/boz/platformdetector/download/AndroidMediaMuxerTest.kt` | Original (test code; synthetic/loopback fixtures) |
| `app/src/test/java/com/boz/platformdetector/download/DownloadSelectionTest.kt` | Original (test code; synthetic/loopback fixtures) |
| `app/src/test/java/com/boz/platformdetector/download/DownloadTransportTest.kt` | Original (test code; synthetic/loopback fixtures) |
| `app/src/test/java/com/boz/platformdetector/download/ManifestDownloadTest.kt` | Original (test code; synthetic/loopback fixtures) |
| `app/src/test/java/com/boz/platformdetector/download/Mp4CodecProbeTest.kt` | Original (test code; synthetic/loopback fixtures) |
| `app/src/test/java/com/boz/platformdetector/extraction/AllPlatformsLiveTest.kt` | Original (test code; synthetic/loopback fixtures) |
| `app/src/test/java/com/boz/platformdetector/extraction/CoreLiveTest.kt` | Original (test code; synthetic/loopback fixtures) |
| `app/src/test/java/com/boz/platformdetector/extraction/CoreTest.kt` | Original (test code; synthetic/loopback fixtures) |
| `app/src/test/java/com/boz/platformdetector/extraction/ExtractionEnginePostShapeTest.kt` | Original (test code; synthetic/loopback fixtures) |
| `app/src/test/java/com/boz/platformdetector/extraction/ExtractionModuleTest.kt` | Original (test code; synthetic/loopback fixtures) |
| `app/src/test/java/com/boz/platformdetector/extraction/LiveTestSupportTest.kt` | Original (test code; synthetic/loopback fixtures) |
| `app/src/test/java/com/boz/platformdetector/extraction/ManifestMediaValidatorTest.kt` | Original (test code; synthetic/loopback fixtures) |
| `app/src/test/java/com/boz/platformdetector/extraction/MediaValidatorTest.kt` | Original (test code; synthetic/loopback fixtures) |
| `app/src/test/java/com/boz/platformdetector/extraction/OkHttpJvmTest.kt` | Original (test code; synthetic/loopback fixtures) |
| `app/src/test/java/com/boz/platformdetector/extraction/RedactionTest.kt` | Original (test code; synthetic/loopback fixtures) |
| `app/src/test/java/com/boz/platformdetector/extraction/YoutubeProbeDiagnosticLiveTest.kt` | Original (test code; synthetic/loopback fixtures) |
| `app/src/test/java/com/boz/platformdetector/extraction/facebook/FacebookLiveTest.kt` | Original (test code; synthetic/loopback fixtures) |
| `app/src/test/java/com/boz/platformdetector/extraction/facebook/FacebookTest.kt` | Original (test code; synthetic/loopback fixtures) |
| `app/src/test/java/com/boz/platformdetector/extraction/facebook/post/FacebookPostExtractorTest.kt` | Original (test code; synthetic/loopback fixtures) |
| `app/src/test/java/com/boz/platformdetector/extraction/facebook/post/FacebookPostParserTest.kt` | Original (test code; synthetic/loopback fixtures) |
| `app/src/test/java/com/boz/platformdetector/extraction/facebook/post/FacebookPostUrlsTest.kt` | Original (test code; synthetic/loopback fixtures) |
| `app/src/test/java/com/boz/platformdetector/extraction/facebook/post/FacebookSjsReaderTest.kt` | Original (test code; synthetic/loopback fixtures) |
| `app/src/test/java/com/boz/platformdetector/extraction/facebook/post/FacebookVideoRegressionTest.kt` | Original (test code; synthetic/loopback fixtures) |
| `app/src/test/java/com/boz/platformdetector/extraction/instagram/InstagramExtractorTest.kt` | Original (test code; synthetic/loopback fixtures) |
| `app/src/test/java/com/boz/platformdetector/extraction/instagram/InstagramLiveTest.kt` | Original (test code; synthetic/loopback fixtures) |
| `app/src/test/java/com/boz/platformdetector/extraction/instagram/InstagramParserTest.kt` | Original (test code; synthetic/loopback fixtures) |
| `app/src/test/java/com/boz/platformdetector/extraction/instagram/InstagramPostParserTest.kt` | Original (test code; synthetic/loopback fixtures) |
| `app/src/test/java/com/boz/platformdetector/extraction/live/LiveTestSupport.kt` | Original (test code; synthetic/loopback fixtures) |
| `app/src/test/java/com/boz/platformdetector/extraction/tiktok/TiktokLiveTest.kt` | Original (test code; synthetic/loopback fixtures) |
| `app/src/test/java/com/boz/platformdetector/extraction/tiktok/TiktokTest.kt` | Original (test code; synthetic/loopback fixtures) |
| `app/src/test/java/com/boz/platformdetector/extraction/youtube/YoutubeLiveTest.kt` | Original (test code; synthetic/loopback fixtures) |
| `app/src/test/java/com/boz/platformdetector/extraction/youtube/YoutubeTest.kt` | Original (test code; synthetic/loopback fixtures) |
| `app/src/test/java/com/boz/platformdetector/transcription/TranscriptionMediaSelectorTest.kt` | Original (test code; synthetic/loopback fixtures) |
| `app/src/test/java/com/boz/reeliov1/data/processing/AndroidMediaAcquisitionTest.kt` | Original (test code; synthetic/loopback fixtures) |

Fixture READMEs (`app/src/test/resources/fixtures/{youtube,facebook,tiktok,instagram}/README.md`)
document the synthetic replacement and explicitly state the replacement "does not resolve
PlatformDetector contributor rights."

## Limitations / open publication blockers

1. **Rights grant unverified (OPEN, owner B).** No third-party copying was found that would require
   upstream notices, but the authority to license this owner-developed code (e.g. under the proposed
   Apache-2.0) is not established: the sibling has no LICENSE, no written contributor/rights-holder
   grants are recorded, and the owner declaration is a declaration, not a verified grant. Git authorship
   is not ownership proof. **The owner must provide rights authorization before publication.** This
   dossier produces the expression evidence, not the grant.
2. **Fixture generator absent.** The youtube/facebook/instagram fixture READMEs reference
   `scripts/generate_release_fixtures.py` as the reproducible generator, but `scripts/` is empty in both
   the candidate and the sibling — the script is **absent**. The reproducibility claim is unsupported
   until the generator is restored or the READMEs corrected (docs/privacy workstream; not edited here).
3. **yt-dlp comparison revision.** Compared against yt-dlp `master` HEAD fetched 2026-11-22, not a
   pinned tag; the factual InnerTube constants matched. The reference is public-domain (Unlicense).
4. **Review scope.** This is a marker-based scan plus targeted expression comparison and sibling
   diff. It is not an automated full-corpus similarity scan against every possible upstream; it does
   not prove the absence of all third-party expression, only that none was detected by this method.

## Conclusion

Expression provenance is clean: original Kotlin with a single public-domain factual reference to
yt-dlp (Unlicense), which imposes no notice obligation. Functionality is preserved (no source changed).
Publication remains **blocked on the owner rights grant** (limitation 1), not on any third-party
copied-expression finding.

## Addendum — final release verification (2026-11-22)

- Limitation 2 is resolved: `scripts/generate_release_fixtures.py` was restored by the scanner/privacy
  workstream and is present in the final 965-path manifest.
- The project license is now **selected by the owner: Apache-2.0, conditional on rights confirmation**
  (final owner decisions, 2026-11-22). Limitation 1 remains OPEN: the owner's rights grant for the
  PlatformDetector material is still unverified, and selecting a license is not proof of ownership.
