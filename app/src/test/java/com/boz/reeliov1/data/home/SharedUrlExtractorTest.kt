package com.boz.reeliov1.data.home

import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull

class SharedUrlExtractorTest {
    @Test fun direct() = assertEquals(
        "https://www.instagram.com/reel/DOq3xzwFIrv/?igsh=abc",
        SharedUrlExtractor.extract("  https://www.instagram.com/reel/DOq3xzwFIrv/?igsh=abc\n"))
    @Test fun caption() = assertEquals(
        "https://youtube.com/shorts/abcdefghijk?si=x",
        SharedUrlExtractor.extract("Look at this!\nhttps://youtube.com/shorts/abcdefghijk?si=x\nwow."))
    @Test fun skipsUnsupportedFirst() = assertEquals(
        "https://vm.tiktok.com/ZMabc123/",
        SharedUrlExtractor.extract("see https://example.com/a and https://vm.tiktok.com/ZMabc123/."))
    @Test fun unsupported() = assertNull(SharedUrlExtractor.extract("hello https://example.com/x"))
    @Test fun plainText() = assertNull(SharedUrlExtractor.extract("just text"))
    @Test fun nullInput() = assertNull(SharedUrlExtractor.extract(null))
}
