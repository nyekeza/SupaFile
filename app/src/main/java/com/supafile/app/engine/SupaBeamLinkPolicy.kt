package com.supafile.app.engine

/** Classifies only verified local links; an enabled Wi-Fi radio alone is not a connection. */
internal object SupaBeamLinkPolicy {
    fun isHotspot(name: String, sta: String?, apState: Int, localHotspot: Boolean, directGroup: Boolean): Boolean {
        val isP2p = name.startsWith("p2p") || name.contains("p2p-")
        if (isP2p) return directGroup
        if (sta != null && name == sta) return false
        val dedicated = name.startsWith("ap") || name.startsWith("sap") || name.startsWith("uap") ||
            name.startsWith("swlan") || name.startsWith("softap")
        val wifi = name.startsWith("wlan") || name.startsWith("wifi")
        val bridge = name.startsWith("br")
        return if (localHotspot || apState == 13) dedicated || wifi || bridge else apState < 0 && dedicated
    }

    fun isWired(name: String): Boolean = name.startsWith("rndis") || name.startsWith("usb") ||
        name.startsWith("ncm") || name.startsWith("eth") || name.startsWith("en")

    fun isUsable(name: String, sta: String?, hotspot: Boolean): Boolean =
        hotspot || (sta != null && name == sta) || isWired(name)
}
