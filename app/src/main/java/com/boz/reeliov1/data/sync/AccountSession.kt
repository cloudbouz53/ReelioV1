package com.boz.reeliov1.data.sync

/**
 * The admitted owner session, seen by the library boundary.
 *
 * It is deliberately *the same type* as the production cloud session
 * ([com.boz.reeliov1.data.local.LocalSessionAdmission.Session]) rather than a parallel copy: a router
 * that accepted both would have to branch on which runtime produced it, and that branch is exactly
 * where a record could be committed under the wrong owner. One type means one owner view.
 */
internal typealias AccountSession = com.boz.reeliov1.data.local.LocalSessionAdmission.Session
