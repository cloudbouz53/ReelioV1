package com.boz.reeliov1.data.local

import com.boz.reeliov1.data.library.AddLinkOutcome
import com.boz.reeliov1.data.library.DataFailure
import com.boz.reeliov1.data.library.LinkEditResult
import com.boz.reeliov1.data.library.LinkFailure
import com.boz.reeliov1.data.library.LinkGrounding
import com.boz.reeliov1.data.library.LinkOrigin
import com.boz.reeliov1.data.library.RelatedLink
import com.boz.reeliov1.data.library.RelatedLinkUrl
import com.boz.reeliov1.data.library.RelatedLinks

/** Shared by the Room repository and the Firebase router so both apply identical link rules. */
internal object RelatedLinkEdits {
    fun add(current: RelatedLinks, rawUrl: String, linkId: String, nowMs: Long): LocalWriteStore.LinkEdit {
        val url = RelatedLinkUrl.parse(rawUrl) ?: return LocalWriteStore.LinkEdit.Refuse(LinkFailure.INVALID)
        val link = RelatedLink(linkId, url.value, LinkGrounding.kindOf(url), LinkOrigin.USER, nowMs)
        return when (val outcome = current.add(link)) {
            is AddLinkOutcome.Added -> LocalWriteStore.LinkEdit.Apply(outcome.links)
            is AddLinkOutcome.Rejected -> LocalWriteStore.LinkEdit.Refuse(outcome.failure)
        }
    }

    /** Maps a store result to the caller-facing outcome; [reload] supplies the committed list. */
    suspend fun result(written: WriteResult, failure: (RejectReason) -> DataFailure, reload: suspend () -> LinkEditResult): LinkEditResult =
        when (written) {
            is WriteResult.Rejected -> when (written.reason) {
                RejectReason.LINK_INVALID -> LinkEditResult.Rejected(LinkFailure.INVALID)
                RejectReason.LINK_DUPLICATE -> LinkEditResult.Rejected(LinkFailure.DUPLICATE)
                RejectReason.LINK_LIMIT_REACHED -> LinkEditResult.Rejected(LinkFailure.LIMIT_REACHED)
                else -> LinkEditResult.Failed(failure(written.reason))
            }
            else -> reload()
        }
}
