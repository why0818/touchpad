package com.qoder.touchpad.phone

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException

/** 通过 UDP 广播在同一 Wi-Fi / 手机热点下搜索平板端服务 */
object LanDiscovery {

    data class Result(val host: String, val port: Int)

    private const val PROBE = "TP_DISCOVER"
    private const val REPLY_PREFIX = "TP_TABLET"

    fun discover(port: Int = TouchClient.DEFAULT_PORT, timeoutMs: Long = 2800L): Result? {
        val targets = mutableListOf<InetAddress>()
        try {
            targets.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {
        }
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (nif in interfaces) {
                if (!nif.isUp || nif.isLoopback) continue
                for (ia in nif.interfaceAddresses) {
                    val addr = ia.address
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        try {
                            ia.broadcast?.let { targets.add(it) }
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        val distinctTargets = targets.distinct()
        if (distinctTargets.isEmpty()) return null

        var sock: DatagramSocket? = null
        try {
            sock = DatagramSocket().apply {
                broadcast = true
                soTimeout = 350
            }
            val probe = PROBE.toByteArray(Charsets.UTF_8)
            val buf = ByteArray(128)
            val deadline = System.currentTimeMillis() + timeoutMs
            var lastSend = 0L
            while (System.currentTimeMillis() < deadline) {
                val now = System.currentTimeMillis()
                if (now - lastSend >= 600L) {
                    lastSend = now
                    for (target in distinctTargets) {
                        try {
                            sock.send(DatagramPacket(probe, probe.size, target, port))
                        } catch (_: Exception) {
                        }
                    }
                }
                val packet = DatagramPacket(buf, buf.size)
                try {
                    sock.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: Exception) {
                    break
                }
                val text = String(packet.data, 0, packet.length, Charsets.UTF_8).trim()
                if (text.startsWith(REPLY_PREFIX)) {
                    val host = packet.address?.hostAddress ?: continue
                    if (host.isNotBlank()) {
                        val replyPort = text.split(Regex("\\s+"))
                            .getOrNull(1)?.toIntOrNull() ?: port
                        return Result(host, replyPort)
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                sock?.close()
            } catch (_: Exception) {
            }
        }
        return null
    }
}
