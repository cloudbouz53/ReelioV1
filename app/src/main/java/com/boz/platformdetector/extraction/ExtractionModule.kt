package com.boz.platformdetector.extraction

import com.boz.platformdetector.extraction.facebook.FacebookExtractor
import com.boz.platformdetector.extraction.instagram.InstagramExtractor
import com.boz.platformdetector.extraction.tiktok.TiktokExtractor
import com.boz.platformdetector.extraction.youtube.YoutubeExtractor

/** All public extractors with shared HTTP resources and persistent, platform-isolated sessions. */
fun defaultExtractionEngine(
    validateTopN: Int = 1,
    timeoutMs: Long = 45_000,
    maxHeight: Int? = null,
    logger: ExtractionLogger = ExtractionLogger {},
    http: ExtractionHttpClient = ExtractionHttpClient(),
): ExtractionEngine = ExtractionEngine(
    extractors = listOf(YoutubeExtractor(), InstagramExtractor(), FacebookExtractor(), TiktokExtractor()),
    http = http,
    validateTopN = validateTopN,
    timeoutMs = timeoutMs,
    maxHeight = maxHeight,
    logger = logger,
)
