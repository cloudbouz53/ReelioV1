package com.boz.reeliov1.data

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes

enum class ReelioNotificationType {
    Success,
    Info,
    Warning,
    Error
}

/**
 * A localizable notification value.  Keeping plural resources distinct from
 * ordinary string resources makes it impossible for a caller to accidentally
 * send an R.plurals id through stringResource().
 */
sealed interface ReelioText {
    data class Raw(val value: String) : ReelioText
    data class Resource(
        @StringRes val id: Int,
        val formatArgs: List<Any> = emptyList()
    ) : ReelioText

    data class Plural(
        @PluralsRes val id: Int,
        val quantity: Int,
        val formatArgs: List<Any> = listOf(quantity)
    ) : ReelioText
}

data class ReelioNotificationAction(
    val label: ReelioText,
    val onAction: () -> Unit
)

data class ReelioNotificationEvent(
    val message: ReelioText,
    val type: ReelioNotificationType,
    val action: ReelioNotificationAction? = null
)

data class ReelioNotification(
    val id: Long,
    val message: ReelioText,
    val type: ReelioNotificationType,
    val action: ReelioNotificationAction? = null
)

/** Root-owned transient notification queue. */
class ReelioNotificationQueue {
    private var nextId = 0L
    private val pending = ArrayDeque<ReelioNotification>()
    private var actionHandledForId: Long? = null

    var current by mutableStateOf<ReelioNotification?>(null)
        private set

    fun enqueue(event: ReelioNotificationEvent) {
        val notification = ReelioNotification(
            id = ++nextId,
            message = event.message,
            type = event.type,
            action = event.action
        )
        if (current == null) {
            current = notification
        } else {
            pending.addLast(notification)
        }
    }

    fun dismiss(id: Long) {
        if (current?.id != id) return
        current = pending.removeFirstOrNull()
    }

    fun performAction(id: Long) {
        val notification = current ?: return
        if (notification.id != id || actionHandledForId == id) return

        actionHandledForId = id
        notification.action?.onAction?.invoke()
        dismiss(id)
    }
}
