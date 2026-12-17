package com.supafile.app.engine

import org.junit.Assert.*
import org.junit.Test

/** Tests local network link classification. */
class SupaBeamLinkPolicyTest {
    @Test fun disconnectedWifiIsNotAnActiveHotspot() {
        assertFalse(SupaBeamLinkPolicy.isHotspot("wlan1", null, -1, false, false))
        assertFalse(SupaBeamLinkPolicy.isHotspot("p2p0", null, -1, false, false))
        assertFalse(SupaBeamLinkPolicy.isUsable("wlan1", null, false))
        assertFalse(SupaBeamLinkPolicy.isUsable("random0", null, false))
        assertFalse(SupaBeamLinkPolicy.isHotspot("ap0", null, 12, false, false))
    }

    @Test fun validLanAndHotspotLinksRemainAvailable() {
        assertTrue(SupaBeamLinkPolicy.isUsable("wlan0", "wlan0", false))
        assertTrue(SupaBeamLinkPolicy.isUsable("eth0", null, false))
        assertTrue(SupaBeamLinkPolicy.isUsable("rndis0", null, false))
        assertTrue(SupaBeamLinkPolicy.isHotspot("p2p-wlan0-0", "wlan0", -1, true, true))
        assertTrue(SupaBeamLinkPolicy.isHotspot("wlan1", "wlan0", 13, false, false))
        assertTrue(SupaBeamLinkPolicy.isHotspot("ap0", null, -1, false, false))
        assertFalse(SupaBeamLinkPolicy.isHotspot("wlan0", "wlan0", 13, false, false))
    }
}
