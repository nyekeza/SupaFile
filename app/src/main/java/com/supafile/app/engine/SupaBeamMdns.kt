package com.supafile.app.engine

import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * RFC-6762 mDNS responder (`supabeam.local`) and hotspot join detector bound strictly
 * to local Wi-Fi, hotspot, and USB interfaces.
 */
object SupaBeamMdns {

    const val HOSTNAME = "supabeam.local"
    private const val MDNS_ADDR = "224.0.0.251"
    private const val MDNS_PORT = 5353
    private const val TTL_SECONDS = 60

    // Uncompressed DNS wire encoding of "supabeam.local." (16 bytes)
    private val NAME_WIRE = byteArrayOf(
        8, 's'.code.toByte(), 'u'.code.toByte(), 'p'.code.toByte(), 'a'.code.toByte(),
        'b'.code.toByte(), 'e'.code.toByte(), 'a'.code.toByte(), 'm'.code.toByte(),
        5, 'l'.code.toByte(), 'o'.code.toByte(), 'c'.code.toByte(), 'a'.code.toByte(), 'l'.code.toByte(),
        0
    )

    private data class LocalIfaceBinding(
        val nif: NetworkInterface,
        val nameLower: String,
        val isHotspot: Boolean,
        val ipv4: Inet4Address,
        val prefixLen: Short
    )

    private val running = AtomicBoolean(false)
    @Volatile private var socket: MulticastSocket? = null

    /** True while the mDNS responder is up; the hostname is only worth showing then. */
    fun isActive(): Boolean = running.get()

    fun start(onHotspotPeerSeen: (String) -> Unit) {
        if (!running.compareAndSet(false, true)) return
        Thread({
            runLoop(onHotspotPeerSeen)
        }, "SupaBeam-mDNS").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        runCatching { socket?.close() }
        socket = null
    }

    fun announceNow() {
        val s = socket ?: return
        Thread({
            runCatching { sendAnnouncements(s, collectLocalBindings()) }
        }, "SupaBeam-mDNS-Announce").apply {
            isDaemon = true
            start()
        }
    }

    private fun collectLocalBindings(): List<LocalIfaceBinding> {
        val out = ArrayList<LocalIfaceBinding>(4)
        runCatching {
            val en = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (en.hasMoreElements()) {
                val nif = if (en.hasMoreElements()) en.nextElement() else break
                if (!nif.isUp || nif.isLoopback) continue
                val lower = nif.name.lowercase(Locale.ROOT)
                if (WifiTransferServer.isBlockedIfaceName(lower)) continue
                val isAp = WifiTransferServer.isHotspotIfaceName(lower)
                for (ia in nif.interfaceAddresses) {
                    val v4 = ia.address as? Inet4Address ?: continue
                    if (v4.isLoopbackAddress) continue
                    if (v4.isSiteLocalAddress || v4.isLinkLocalAddress) {
                        out.add(
                            LocalIfaceBinding(
                                nif = nif,
                                nameLower = lower,
                                isHotspot = isAp,
                                ipv4 = v4,
                                prefixLen = ia.networkPrefixLength.coerceIn(8, 30).toShort()
                            )
                        )
                    }
                }
            }
        }
        return out
    }

    private fun sameSubnet(a: ByteArray, b: ByteArray, prefixLen: Int): Boolean {
        if (a.size != 4 || b.size != 4) return false
        val aInt = ((a[0].toInt() and 0xFF) shl 24) or
            ((a[1].toInt() and 0xFF) shl 16) or
            ((a[2].toInt() and 0xFF) shl 8) or
            (a[3].toInt() and 0xFF)
        val bInt = ((b[0].toInt() and 0xFF) shl 24) or
            ((b[1].toInt() and 0xFF) shl 16) or
            ((b[2].toInt() and 0xFF) shl 8) or
            (b[3].toInt() and 0xFF)
        val mask = if (prefixLen <= 0) 0 else (-1 shl (32 - prefixLen))
        return (aInt and mask) == (bInt and mask)
    }

    private fun runLoop(onHotspotPeerSeen: (String) -> Unit) {
        val groupAddr = runCatching { InetAddress.getByName(MDNS_ADDR) }.getOrNull() ?: return
        val groupSockAddr = InetSocketAddress(groupAddr, MDNS_PORT)
        val joinedKeys = HashSet<String>()

        val sock = runCatching {
            MulticastSocket(null).apply {
                reuseAddress = true
                timeToLive = 255
                soTimeout = 1_500
                bind(InetSocketAddress(MDNS_PORT))
            }
        }.getOrNull() ?: return
        socket = sock

        fun refreshMemberships(): List<LocalIfaceBinding> {
            val bindings = collectLocalBindings()
            var newlyJoined = false
            for (b in bindings) {
                val key = "${b.nif.name}|${b.ipv4.hostAddress}"
                if (joinedKeys.add(key)) {
                    runCatching { sock.joinGroup(groupSockAddr, b.nif) }
                    newlyJoined = true
                }
            }
            if (newlyJoined) {
                runCatching { sendAnnouncements(sock, bindings) }
            }
            return bindings
        }

        try {
            var bindings = refreshMemberships()
            var lastRefreshMs = System.currentTimeMillis()
            var startupAnnounceLeft = 2
            val buf = ByteArray(1500)

            while (running.get() && !sock.isClosed) {
                val now = System.currentTimeMillis()
                if (now - lastRefreshMs >= 1_500L) {
                    bindings = refreshMemberships()
                    lastRefreshMs = now
                    if (startupAnnounceLeft > 0) {
                        startupAnnounceLeft--
                        runCatching { sendAnnouncements(sock, bindings) }
                    }
                }

                val pkt = DatagramPacket(buf, buf.size)
                try {
                    sock.receive(pkt)
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: Throwable) {
                    if (!running.get()) break
                    continue
                }

                val senderV4 = pkt.address as? Inet4Address ?: continue
                if (senderV4.isLoopbackAddress) continue
                if (!senderV4.isSiteLocalAddress && !senderV4.isLinkLocalAddress) continue

                if (bindings.isEmpty()) bindings = refreshMemberships()
                val senderBytes = senderV4.address
                val isSelf = bindings.any { it.ipv4.address.contentEquals(senderBytes) }
                if (isSelf) continue

                // Match the local interface on the same subnet as the sender
                val matchedBinding = bindings.firstOrNull {
                    sameSubnet(it.ipv4.address, senderBytes, it.prefixLen.toInt())
                } ?: bindings.firstOrNull { it.isHotspot } ?: bindings.firstOrNull()

                // Hands-free Hotspot peer detection: any non-self packet originating inside the Hotspot subnet
                if (matchedBinding != null &&
                    matchedBinding.isHotspot &&
                    sameSubnet(matchedBinding.ipv4.address, senderBytes, matchedBinding.prefixLen.toInt())
                ) {
                    senderV4.hostAddress?.let { onHotspotPeerSeen(it) }
                }

                val targetIpv4 = matchedBinding?.ipv4 ?: continue
                handleDnsPacket(
                    sock = sock,
                    groupAddr = groupAddr,
                    binding = matchedBinding,
                    targetIpv4 = targetIpv4,
                    senderAddr = senderV4,
                    senderPort = pkt.port,
                    data = pkt.data,
                    len = pkt.length
                )
            }
        } finally {
            running.set(false)
            runCatching { sock.close() }
        }
    }

    private fun sendAnnouncements(sock: MulticastSocket, bindings: List<LocalIfaceBinding>) {
        val groupAddr = InetAddress.getByName(MDNS_ADDR)
        for (b in bindings) {
            val payload = buildResponsePacket(txId = 0, ipv4Bytes = b.ipv4.address, onlyNsec = false)
            runCatching {
                synchronized(sock) {
                    runCatching { sock.networkInterface = b.nif }
                    sock.send(DatagramPacket(payload, payload.size, groupAddr, MDNS_PORT))
                }
            }
        }
    }

    private fun handleDnsPacket(
        sock: MulticastSocket,
        groupAddr: InetAddress,
        binding: LocalIfaceBinding,
        targetIpv4: Inet4Address,
        senderAddr: InetAddress,
        senderPort: Int,
        data: ByteArray,
        len: Int
    ) {
        if (len < 12) return
        val txId = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
        val flags = ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
        if ((flags and 0x8000) != 0) return // Ignore responses

        val qdCount = ((data[4].toInt() and 0xFF) shl 8) or (data[5].toInt() and 0xFF)
        if (qdCount !in 1..32) return

        var pos = 12
        var wantsA = false
        var wantsNsecOnly = false
        var unicastRequested = senderPort != MDNS_PORT

        for (i in 0 until qdCount) {
            val nameRes = readDnsName(data, len, pos) ?: break
            val qname = nameRes.first
            pos = nameRes.second
            if (pos + 4 > len) break

            val qType = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
            val qClassRaw = ((data[pos + 2].toInt() and 0xFF) shl 8) or (data[pos + 3].toInt() and 0xFF)
            pos += 4

            if (qname.equals(HOSTNAME, ignoreCase = true)) {
                if ((qClassRaw and 0x8000) != 0) unicastRequested = true
                val qClass = qClassRaw and 0x7FFF
                if (qClass == 1 || qClass == 255) {
                    when (qType) {
                        1, 255 -> wantsA = true
                        28 -> wantsNsecOnly = true
                    }
                }
            }
        }

        if (!wantsA && !wantsNsecOnly) return

        val onlyNsec = !wantsA && wantsNsecOnly
        val unicastPayload = buildResponsePacket(
            txId = if (senderPort != MDNS_PORT) txId else 0,
            ipv4Bytes = targetIpv4.address,
            onlyNsec = onlyNsec
        )

        synchronized(sock) {
            runCatching { sock.networkInterface = binding.nif }
            // Always send direct unicast to the querier for instant zero-packet-loss resolution
            runCatching {
                sock.send(DatagramPacket(unicastPayload, unicastPayload.size, senderAddr, senderPort))
            }
            // And multicast to 224.0.0.251:5353 when standard QM multicast was requested
            if (!unicastRequested) {
                val mcastPayload = if (senderPort != MDNS_PORT) {
                    buildResponsePacket(txId = 0, ipv4Bytes = targetIpv4.address, onlyNsec = onlyNsec)
                } else {
                    unicastPayload
                }
                runCatching {
                    sock.send(DatagramPacket(mcastPayload, mcastPayload.size, groupAddr, MDNS_PORT))
                }
            }
        }
    }

    private fun readDnsName(buf: ByteArray, len: Int, startPos: Int): Pair<String, Int>? {
        val sb = StringBuilder(32)
        var pos = startPos
        var nextPosAfterName = -1
        var hops = 0

        while (pos < len && hops < 24) {
            hops++
            val b = buf[pos].toInt() and 0xFF
            if (b == 0) {
                if (nextPosAfterName < 0) nextPosAfterName = pos + 1
                return sb.toString() to nextPosAfterName
            }
            if ((b and 0xC0) == 0xC0) {
                if (pos + 1 >= len) return null
                if (nextPosAfterName < 0) nextPosAfterName = pos + 2
                pos = ((b and 0x3F) shl 8) or (buf[pos + 1].toInt() and 0xFF)
                continue
            }
            if ((b and 0xC0) != 0) return null
            pos++
            if (pos + b > len) return null
            if (sb.isNotEmpty()) sb.append('.')
            for (k in 0 until b) {
                sb.append((buf[pos + k].toInt() and 0xFF).toChar())
            }
            pos += b
        }
        return null
    }

    private fun buildResponsePacket(txId: Int, ipv4Bytes: ByteArray, onlyNsec: Boolean): ByteArray {
        val out = ByteArrayOutputStream(96)
        fun writeU16(v: Int) {
            out.write((v ushr 8) and 0xFF)
            out.write(v and 0xFF)
        }
        fun writeU32(v: Int) {
            out.write((v ushr 24) and 0xFF)
            out.write((v ushr 16) and 0xFF)
            out.write((v ushr 8) and 0xFF)
            out.write(v and 0xFF)
        }

        // DNS Header (12 bytes): QR=1, AA=1 -> 0x8400
        writeU16(txId)
        writeU16(0x8400)
        writeU16(0) // QDCOUNT = 0
        writeU16(1) // ANCOUNT = 1
        writeU16(0) // NSCOUNT = 0
        writeU16(if (onlyNsec) 0 else 1) // ARCOUNT = 1 (attach NSEC to A response)

        if (!onlyNsec) {
            // Answer RR: supabeam.local. IN (cache-flush) A <ipv4>
            out.write(NAME_WIRE)
            writeU16(1) // TYPE A
            writeU16(0x8001) // CLASS IN + Cache-Flush
            writeU32(TTL_SECONDS)
            writeU16(4)
            out.write(ipv4Bytes, 0, 4)
        }

        // NSEC RR (Answer if onlyNsec, Additional otherwise): proves ONLY Type A exists (no AAAA)
        out.write(NAME_WIRE)
        writeU16(47) // TYPE NSEC
        writeU16(0x8001) // CLASS IN + Cache-Flush
        writeU32(TTL_SECONDS)
        writeU16(NAME_WIRE.size + 3) // RDLENGTH = 19
        out.write(NAME_WIRE) // Next Domain Name (uncompressed per RFC 6762 §18.14)
        out.write(0x00) // Window Block 0
        out.write(0x01) // Bitmap Length 1
        out.write(0x40) // Bit 1 = Type 1 (A)

        return out.toByteArray()
    }
}

