package com.supafile.app.ui

import com.supafile.app.engine.WifiTransferServer

/**
 * Shared plumbing for the SupaBeam sheet, radar banner and remote sheet so the
 * three surfaces read pending client auth the same way.
 */
internal object SupaBeamUi {

    /** Pending client-auth request waiting for Approve/Block, or null. */
    fun pendingAuthOrNull(): WifiTransferServer.PendingClientAuth? =
        WifiTransferServer.currentClientAuth
            ?.takeIf { it.state == WifiTransferServer.AuthDecision.PENDING }
}
