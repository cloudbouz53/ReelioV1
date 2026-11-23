package com.boz.reeliov1.data.staging

import android.content.Context

/**
 * Release validation-cloud policy (I2).
 *
 * Release can never reach staging: there is no approved-run lease, no bootstrap gate and no cloud
 * target. Every method denies the staging path. This adapter exists so the
 * [com.boz.reeliov1.data.startup.AndroidCloudStartup] and [com.boz.reeliov1.data.auth.FirebaseIdentity]
 * call sites compile against a policy in every variant without a release source-set branch.
 */
object ValidationCloudPolicy {

    fun loadApprovedRun(context: Context): ApprovedRun? = null

    /**
     * A production build has no synthetic staging principal: the real authenticated account is the
     * admission evidence, and the run-lease restriction is not part of its policy.
     */
    fun verifyRestoredPrincipal(uid: String): Boolean = uid.isNotBlank()

    fun permitsCloud(context: Context): Boolean = true

    fun isRunAdmitted(context: Context): Boolean = true

    fun beginAuthBootstrap(expectedUid: String) = Unit

    fun completeAuthBootstrap(verifiedUid: String) = Unit

    fun abortAuthBootstrap() = Unit

    fun isBootstrapAdmitted(uid: String): Boolean = false
}