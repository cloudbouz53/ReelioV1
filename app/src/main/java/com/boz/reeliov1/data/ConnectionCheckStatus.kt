package com.boz.reeliov1.data

import androidx.annotation.StringRes
import com.boz.reeliov1.R

enum class ConnectionCheckStatus {
    NOT_CHECKED,
    CHECKING,
    CONNECTED,
    API_KEY_REQUIRED,
    INVALID_KEY,
    UNAVAILABLE
}

@StringRes
fun ConnectionCheckStatus.labelResId(): Int = when (this) {
    ConnectionCheckStatus.NOT_CHECKED -> R.string.connection_not_checked
    ConnectionCheckStatus.CHECKING -> R.string.checking
    ConnectionCheckStatus.CONNECTED -> R.string.connected
    ConnectionCheckStatus.API_KEY_REQUIRED -> R.string.status_api_key_required
    ConnectionCheckStatus.INVALID_KEY -> R.string.status_invalid_api_key
    ConnectionCheckStatus.UNAVAILABLE -> R.string.status_connection_failed
}
