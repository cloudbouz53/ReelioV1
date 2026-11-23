package com.boz.reeliov1.data.management

/** Fail closed until import can durably install and resolve archived media. */
internal fun requireNoUnrestorableMedia(contentCount: Int) {
    check(contentCount == 0) { "IMPORT_MEDIA_RESTORATION_UNAVAILABLE" }
}
