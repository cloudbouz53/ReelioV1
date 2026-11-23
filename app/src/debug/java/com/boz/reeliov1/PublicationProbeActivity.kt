package com.boz.reeliov1

import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

/** Debug-only instrumentation host. Uses the real system picker, never a custom provider. */
class PublicationProbeActivity : ComponentActivity() {
    companion object {
        @Volatile var result: ((Uri?) -> Unit)? = null
        @Volatile var creations = 0
    }
    // Stable key on the real lifecycle-aware registry; this host is ComponentActivity,
    // not FragmentActivity and does not require a Fragment dependency.
    private val create = activityResultRegistry.register(
        "stage7-publication-probe", this, ActivityResultContracts.CreateDocument("application/zip")
    ) { result?.invoke(it) }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        creations++
    }
    fun pick(name: String) = create.launch(name)
}
