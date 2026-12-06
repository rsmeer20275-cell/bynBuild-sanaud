package com.lynx.proxyvpn.vpn

import android.net.VpnService
import android.util.Base64
import com.lynx.proxyvpn.model.ProxyServer
import com.lynx.proxyvpn.model.ProxyType
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class TunForwarder(
    private val vpnService: VpnService,
    @Volatile var proxy: ProxyServer,
    private val tunInput: FileInputStream,
    private val tunOutput: FileOutputStream,
    private val maxSegmentSize: Int,
    private val adBlockEnabled: Boolean,
    private val killSwitchEnabled: Boolean,
    private val lanBypassEnabled: Boolean,
    private val blockedDomains: Set<String>,
    private val onStatsUpdate: (txBytes: Long, rxBytes: Long, blockedCount: Long) -> Unit,
    private val onConnectionLog: (String) -> Unit,
    private val onProxyFailure: () -> Unit
) {
    private val running = AtomicBoolean(false)
    private val executor: ExecutorService = Executors.newCachedThreadPool()
    private val tcpSessions = ConcurrentHashMap<String, TcpSession>()
    private val txBytes = AtomicLong(0)
    private val rxBytes = AtomicLong(0)
    private val blockedCount = AtomicLong(0)
    private val consecutiveFailures = AtomicInteger(0)
    private val writeLock = Any()

    private val defaultAdDomains = setOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "adservice.google.com", "ads.yahoo.com", "adnxs.com", "taboola.com",
        "outbrain.com", "scorecardresearch.com", "app-measurement.com",
        "adcolony.com", "unityads.unity3d.com", "applovin.com", "mopub.com",
        "chartboost.com", "flurry.com", "mixpanel.com", "adjust.com", "appsflyer.com"
    )

    fun start() {
        running.set(true)
        executor.execute { readLoop() }
    }

    fun stop() {
        running.set(false)
        tcpSessions.values.forEach { it.close() }
        tcpSessions.clear()
        executor.shutdownNow()
    }

    private fun readLoop() {
        val buffer = ByteArray(32767)
        while (running.get()) {
            try {
                val len = tunInput.read(buffer)
                if (len <= 0) continue
                txBytes.addAndGet(len.toLong())
                onStatsUpdate(txBytes.get(), rxBytes.get(), blockedCount.get())

                val packet = buffer.copyOf(len)
                val version = (packet[0].toInt() ushr 4) and 0x0F
                if (version != 4 || len < 20) continue

                val ihl = (packet[0].toInt() and 0x0F) * 4
                val protocol = packet[9].toInt() and 0xFF
                val srcIp = packet.copyOfRange(12, 16)
                val dstIp = packet.copyOfRange(16, 20)

                when (protocol) {
                    17 -> handleUdp(packet, ihl, srcIp, dstIp)
                    6 -> handleTcp(packet, ihl, srcIp, dstIp)
                }
            } catch (_: Exception) {
                if (!running.get()) break
            }
        }
    }

    private fun isLanIp(ip: ByteArray): Boolean {
        val b0 = ip[0].toInt() and 0xFF
        val b1 = ip[1].toInt() and 0xFF
        return b0 == 10 || (b0 == 192 && b1 == 168) || (b0 == 172 && b1 in 16..31) || b0 == 127
    }

    private fun extractDnsQname(payload: ByteArray): String? {
        if (payload.size < 13) return null
        val sb = StringBuilder()
        var idx = 12
        while (idx < payload.size) {
            val labelLen = payload[idx].toInt() and 0xFF
            if (labelLen == 0) break
            idx++
            if (idx + labelLen > payload.size) return null
            if (sb.isNotEmpty()) sb.append('.')
            sb.append(String(payload, idx, labelLen, Charsets.US_ASCII))
            idx += labelLen
        }
        return sb.toString().lowercase()
    }

    private fun buildDnsNxDomainResponse(query: ByteArray): ByteArray {
        val resp = query.copyOf()
        if (resp.size >= 4) {
            resp[2] = (0x81).toByte()
            resp[3] = (0x83).toByte()
        }
        return resp
    }

    private fun handleUdp(packet: ByteArray, ihl: Int, srcIp: ByteArray, dstIp: ByteArray) {
        if (packet.size < ihl + 8) return
        val srcPort = ((packet[ihl].toInt() and 0xFF) shl 8) or (packet[ihl + 1].toInt() and 0xFF)
        val dstPort = ((packet[ihl + 2].toInt() and 0xFF) shl 8) or (packet[ihl + 3].toInt() and 0xFF)
        val payload = packet.copyOfRange(ihl + 8, packet.size)

        if (dstPort == 53) {
            val qname = extractDnsQname(payload)
            if (qname != null) {
                val isBlocked = (adBlockEnabled && defaultAdDomains.any { qname.endsWith(it) }) ||
                    blockedDomains.any { qname.endsWith(it) }
                if (isBlocked) {
                    blockedCount.incrementAndGet()
                    onConnectionLog("[BLOCKED DNS] $qname")
                    onStatsUpdate(txBytes.get(), rxBytes.get(), blockedCount.get())
                    val nx = buildDnsNxDomainResponse(payload)
                    writeToTun(buildUdpPacket(dstIp, dstPort, srcIp, srcPort, nx))
                    return
                }
            }

            executor.execute {
                var dnsResp: ByteArray? = null
                try {
                    val dnsSocket = DatagramSocket()
                    vpnService.protect(dnsSocket)
                    dnsSocket.soTimeout = 2500
                    val targetAddr = InetAddress.getByAddress(dstIp)
                    dnsSocket.send(DatagramPacket(payload, payload.size, targetAddr, dstPort))

                    val respBuf = ByteArray(4096)
                    val respPkt = DatagramPacket(respBuf, respBuf.size)
                    dnsSocket.receive(respPkt)
                    dnsResp = respBuf.copyOf(respPkt.length)
                    dnsSocket.close()
                } catch (_: Exception) {
                    // Fallback to DNS-over-TCP if UDP port 53 is blocked by ISP
                    dnsResp = queryDnsOverTcp(dstIp, payload)
                }

                if (dnsResp != null) {
                    writeToTun(buildUdpPacket(dstIp, dstPort, srcIp, srcPort, dnsResp!!))
                }
            }
        }
    }

    private fun queryDnsOverTcp(dnsIp: ByteArray, query: ByteArray): ByteArray? {
        return try {
            Socket().use { s ->
                vpnService.protect(s)
                s.connect(InetSocketAddress(InetAddress.getByAddress(dnsIp), 53), 3000)
                s.soTimeout = 3000
                val dos = DataOutputStream(s.getOutputStream())
                dos.writeShort(query.size)
                dos.write(query)
                dos.flush()
                val dis = DataInputStream(s.getInputStream())
                val len = dis.readUnsignedShort()
                val resp = ByteArray(len)
                dis.readFully(resp)
                resp
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun handleTcp(packet: ByteArray, ihl: Int, srcIp: ByteArray, dstIp: ByteArray) {
        if (packet.size < ihl + 20) return
        val srcPort = ((packet[ihl].toInt() and 0xFF) shl 8) or (packet[ihl + 1].toInt() and 0xFF)
        val dstPort = ((packet[ihl + 2].toInt() and 0xFF) shl 8) or (packet[ihl + 3].toInt() and 0xFF)
        val seq = ByteBuffer.wrap(packet, ihl + 4, 4).int.toLong() and 0xFFFFFFFFL
        val dataOffset = ((packet[ihl + 12].toInt() ushr 4) and 0x0F) * 4
        val flags = packet[ihl + 13].toInt() and 0xFF
        val payloadStart = ihl + dataOffset
        val payload = if (payloadStart < packet.size) packet.copyOfRange(payloadStart, packet.size) else ByteArray(0)

        val dstStr = ipToString(dstIp)
        val key = "${ipToString(srcIp)}:$srcPort->$dstStr:$dstPort"

        val isSyn = (flags and 0x02) != 0
        val isAck = (flags and 0x10) != 0
        val isFin = (flags and 0x01) != 0
        val isRst = (flags and 0x04) != 0

        if (isRst) {
            tcpSessions.remove(key)?.close()
            return
        }

        if (isSyn && !isAck) {
            tcpSessions.remove(key)?.close()
            val direct = lanBypassEnabled && isLanIp(dstIp)
            onConnectionLog(if (direct) "[DIRECT LAN] $dstStr:$dstPort" else "[${proxy.type.name}] $dstStr:$dstPort -> ${proxy.address}")
            val session = TcpSession(key, srcIp, srcPort, dstIp, dstPort, seq, direct)
            tcpSessions[key] = session
            executor.execute { session.connectAndPump() }
            return
        }

        val session = tcpSessions[key] ?: return
        if (payload.isNotEmpty()) {
            session.onClientData(seq, payload)
        }
        if (isFin) {
            session.onClientFin(seq + payload.size)
            tcpSessions.remove(key)
        }
    }

    private fun writeToTun(packet: ByteArray) {
        synchronized(writeLock) {
            try {
                tunOutput.write(packet)
                rxBytes.addAndGet(packet.size.toLong())
                onStatsUpdate(txBytes.get(), rxBytes.get(), blockedCount.get())
            } catch (_: Exception) {
            }
        }
    }

    private inner class TcpSession(
        private val key: String,
        private val clientIp: ByteArray,
        private val clientPort: Int,
        private val serverIp: ByteArray,
        private val serverPort: Int,
        clientInitSeq: Long,
        private val directLan: Boolean
    ) {
        @Volatile private var clientNextSeq = (clientInitSeq + 1) and 0xFFFFFFFFL
        @Volatile private var serverSeq = 1000L
        private var socket: Socket? = null
        private var outStream: OutputStream? = null
        private val writeExecutor = Executors.newSingleThreadExecutor()
        @Volatile private var closed = false

        fun connectAndPump() {
            val activeProxy = proxy
            try {
                val s = Socket()
                vpnService.protect(s)
                var activeSocket: Socket = s
                if (directLan) {
                    s.connect(InetSocketAddress(InetAddress.getByAddress(serverIp), serverPort), 4000)
                } else {
                    s.connect(InetSocketAddress(activeProxy.host, activeProxy.port), 5000)
                    if (activeProxy.type == ProxyType.SSL_TUNNEL) {
                        val sslSock = (javax.net.ssl.SSLSocketFactory.getDefault() as javax.net.ssl.SSLSocketFactory)
                            .createSocket(s, activeProxy.host, activeProxy.port, true) as javax.net.ssl.SSLSocket
                        sslSock.startHandshake()
                        activeSocket = sslSock
                    }
                }
                activeSocket.soTimeout = 30000
                val inp = activeSocket.getInputStream()
                val out = activeSocket.getOutputStream()

                val targetIpStr = ipToString(serverIp)
                val ok = if (directLan) {
                    true
                } else {
                    when (activeProxy.type) {
                        ProxyType.SOCKS5 -> handshakeSocks5(inp, out, serverIp, serverPort, activeProxy)
                        ProxyType.SOCKS4, ProxyType.SOCKS4A -> handshakeSocks4(inp, out, serverIp, serverPort)
                        ProxyType.HTTP, ProxyType.HTTPS, ProxyType.SSL_TUNNEL -> handshakeHttpConnect(inp, out, targetIpStr, serverPort, activeProxy)
                    }
                }

                if (!ok) {
                    activeSocket.close()
                    handleFailure()
                    sendRst()
                    return
                }

                consecutiveFailures.set(0)
                socket = activeSocket
                outStream = out

                val synAck = buildTcpPacket(
                    serverIp, serverPort, clientIp, clientPort,
                    serverSeq, clientNextSeq, 0x12, ByteArray(0)
                )
                serverSeq = (serverSeq + 1) and 0xFFFFFFFFL
                writeToTun(synAck)

                val buf = ByteArray(16384)
                while (!closed && running.get()) {
                    val n = inp.read(buf)
                    if (n == -1) break
                    if (n > 0) {
                        var offset = 0
                        while (offset < n && !closed) {
                            val segLen = minOf(maxSegmentSize, n - offset)
                            val chunk = buf.copyOfRange(offset, offset + segLen)
                            val p = buildTcpPacket(
                                serverIp, serverPort, clientIp, clientPort,
                                serverSeq, clientNextSeq, 0x18, chunk
                            )
                            serverSeq = (serverSeq + segLen) and 0xFFFFFFFFL
                            writeToTun(p)
                            offset += segLen
                        }
                    }
                }
            } catch (_: Exception) {
                if (!directLan) handleFailure()
                sendRst()
            } finally {
                close()
                tcpSessions.remove(key)
            }
        }

        private fun handleFailure() {
            if (consecutiveFailures.incrementAndGet() >= 2) {
                consecutiveFailures.set(0)
                onProxyFailure()
            }
        }

        fun onClientData(seq: Long, data: ByteArray) {
            if (closed) return
            if (seq < clientNextSeq) {
                val ackPkt = buildTcpPacket(
                    serverIp, serverPort, clientIp, clientPort,
                    serverSeq, clientNextSeq, 0x10, ByteArray(0)
                )
                writeToTun(ackPkt)
                return
            }
            clientNextSeq = (seq + data.size) and 0xFFFFFFFFL
            val ackPkt = buildTcpPacket(
                serverIp, serverPort, clientIp, clientPort,
                serverSeq, clientNextSeq, 0x10, ByteArray(0)
            )
            writeToTun(ackPkt)

            writeExecutor.execute {
                try {
                    outStream?.write(data)
                    outStream?.flush()
                } catch (_: Exception) {
                    close()
                }
            }
        }

        fun onClientFin(finSeq: Long) {
            clientNextSeq = (finSeq + 1) and 0xFFFFFFFFL
            val finAck = buildTcpPacket(
                serverIp, serverPort, clientIp, clientPort,
                serverSeq, clientNextSeq, 0x11, ByteArray(0)
            )
            writeToTun(finAck)
            close()
        }

        private fun sendRst() {
            val rst = buildTcpPacket(
                serverIp, serverPort, clientIp, clientPort,
                serverSeq, clientNextSeq, 0x14, ByteArray(0)
            )
            writeToTun(rst)
        }

        fun close() {
            closed = true
            writeExecutor.shutdownNow()
            try {
                socket?.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun handshakeSocks5(
        inp: InputStream,
        out: OutputStream,
        dstIp: ByteArray,
        dstPort: Int,
        p: ProxyServer
    ): Boolean {
        val hasAuth = !p.username.isNullOrEmpty() && p.password != null
        if (hasAuth) {
            out.write(byteArrayOf(0x05, 0x02, 0x00, 0x02))
        } else {
            out.write(byteArrayOf(0x05, 0x01, 0x00))
        }
        out.flush()
        val greet = ByteArray(2)
        if (inp.read(greet) != 2 || greet[0].toInt() != 0x05) return false

        if (greet[1].toInt() == 0x02 && hasAuth) {
            val uBytes = p.username!!.toByteArray(Charsets.UTF_8)
            val pBytes = p.password!!.toByteArray(Charsets.UTF_8)
            val authReq = ByteArray(3 + uBytes.size + pBytes.size)
            authReq[0] = 0x01
            authReq[1] = uBytes.size.toByte()
            System.arraycopy(uBytes, 0, authReq, 2, uBytes.size)
            authReq[2 + uBytes.size] = pBytes.size.toByte()
            System.arraycopy(pBytes, 0, authReq, 3 + uBytes.size, pBytes.size)
            out.write(authReq)
            out.flush()
            val authResp = ByteArray(2)
            if (inp.read(authResp) != 2 || authResp[1].toInt() != 0x00) return false
        }

        val req = byteArrayOf(
            0x05, 0x01, 0x00, 0x01,
            dstIp[0], dstIp[1], dstIp[2], dstIp[3],
            ((dstPort ushr 8) and 0xFF).toByte(),
            (dstPort and 0xFF).toByte()
        )
        out.write(req)
        out.flush()
        val resp = ByteArray(10)
        val read = inp.read(resp)
        return read >= 2 && resp[1].toInt() == 0x00
    }

    private fun handshakeSocks4(inp: InputStream, out: OutputStream, dstIp: ByteArray, dstPort: Int): Boolean {
        val req = byteArrayOf(
            0x04, 0x01,
            ((dstPort ushr 8) and 0xFF).toByte(),
            (dstPort and 0xFF).toByte(),
            dstIp[0], dstIp[1], dstIp[2], dstIp[3],
            0x00
        )
        out.write(req)
        out.flush()
        val resp = ByteArray(8)
        val read = inp.read(resp)
        return read >= 2 && resp[1].toInt() == 0x5A
    }

    private fun handshakeHttpConnect(
        inp: InputStream,
        out: OutputStream,
        host: String,
        port: Int,
        p: ProxyServer
    ): Boolean {
        val sb = StringBuilder("CONNECT $host:$port HTTP/1.1\r\nHost: $host:$port\r\n")
        if (!p.username.isNullOrEmpty() && p.password != null) {
            val token = Base64.encodeToString("${p.username}:${p.password}".toByteArray(), Base64.NO_WRAP)
            sb.append("Proxy-Authorization: Basic $token\r\n")
        }
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.US_ASCII))
        out.flush()
        val buf = ByteArray(1024)
        val read = inp.read(buf)
        if (read <= 0) return false
        val header = String(buf, 0, read, Charsets.US_ASCII)
        return header.contains("200")
    }

    private fun ipToString(ip: ByteArray): String =
        "${ip[0].toInt() and 0xFF}.${ip[1].toInt() and 0xFF}.${ip[2].toInt() and 0xFF}.${ip[3].toInt() and 0xFF}"

    private fun buildUdpPacket(
        srcIp: ByteArray, srcPort: Int,
        dstIp: ByteArray, dstPort: Int,
        payload: ByteArray
    ): ByteArray {
        val totalLen = 20 + 8 + payload.size
        val pkt = ByteArray(totalLen)
        pkt[0] = 0x45
        pkt[2] = ((totalLen ushr 8) and 0xFF).toByte()
        pkt[3] = (totalLen and 0xFF).toByte()
        pkt[8] = 64
        pkt[9] = 17
        System.arraycopy(srcIp, 0, pkt, 12, 4)
        System.arraycopy(dstIp, 0, pkt, 16, 4)
        val ipCsum = checksum(pkt, 0, 20)
        pkt[10] = ((ipCsum ushr 8) and 0xFF).toByte()
        pkt[11] = (ipCsum and 0xFF).toByte()

        val udpLen = 8 + payload.size
        pkt[20] = ((srcPort ushr 8) and 0xFF).toByte()
        pkt[21] = (srcPort and 0xFF).toByte()
        pkt[22] = ((dstPort ushr 8) and 0xFF).toByte()
        pkt[23] = (dstPort and 0xFF).toByte()
        pkt[24] = ((udpLen ushr 8) and 0xFF).toByte()
        pkt[25] = (udpLen and 0xFF).toByte()
        System.arraycopy(payload, 0, pkt, 28, payload.size)
        return pkt
    }

    private fun buildTcpPacket(
        srcIp: ByteArray, srcPort: Int,
        dstIp: ByteArray, dstPort: Int,
        seq: Long, ack: Long,
        flags: Int,
        payload: ByteArray
    ): ByteArray {
        val totalLen = 20 + 20 + payload.size
        val pkt = ByteArray(totalLen)
        pkt[0] = 0x45
        pkt[2] = ((totalLen ushr 8) and 0xFF).toByte()
        pkt[3] = (totalLen and 0xFF).toByte()
        pkt[8] = 64
        pkt[9] = 6
        System.arraycopy(srcIp, 0, pkt, 12, 4)
        System.arraycopy(dstIp, 0, pkt, 16, 4)
        val ipCsum = checksum(pkt, 0, 20)
        pkt[10] = ((ipCsum ushr 8) and 0xFF).toByte()
        pkt[11] = (ipCsum and 0xFF).toByte()

        val tcpLen = 20 + payload.size
        pkt[20] = ((srcPort ushr 8) and 0xFF).toByte()
        pkt[21] = (srcPort and 0xFF).toByte()
        pkt[22] = ((dstPort ushr 8) and 0xFF).toByte()
        pkt[23] = (dstPort and 0xFF).toByte()
        ByteBuffer.wrap(pkt, 24, 4).putInt(seq.toInt())
        ByteBuffer.wrap(pkt, 28, 4).putInt(ack.toInt())
        pkt[32] = 0x50
        pkt[33] = (flags and 0xFF).toByte()
        pkt[34] = 0x7F
        pkt[35] = 0xFF.toByte()
        System.arraycopy(payload, 0, pkt, 40, payload.size)

        val tcpCsum = transportChecksum(srcIp, dstIp, 6, pkt, 20, tcpLen)
        pkt[36] = ((tcpCsum ushr 8) and 0xFF).toByte()
        pkt[37] = (tcpCsum and 0xFF).toByte()
        return pkt
    }

    private fun checksum(buf: ByteArray, offset: Int, len: Int): Int {
        var sum = 0L
        var i = offset
        val end = offset + len
        while (i < end - 1) {
            sum += ((buf[i].toInt() and 0xFF) shl 8) or (buf[i + 1].toInt() and 0xFF)
            i += 2
        }
        if (i < end) sum += (buf[i].toInt() and 0xFF) shl 8
        while ((sum ushr 16) != 0L) sum = (sum and 0xFFFF) + (sum ushr 16)
        return sum.inv().toInt() and 0xFFFF
    }

    private fun transportChecksum(
        srcIp: ByteArray, dstIp: ByteArray, proto: Int,
        buf: ByteArray, offset: Int, len: Int
    ): Int {
        var sum = 0L
        sum += ((srcIp[0].toInt() and 0xFF) shl 8) or (srcIp[1].toInt() and 0xFF)
        sum += ((srcIp[2].toInt() and 0xFF) shl 8) or (srcIp[3].toInt() and 0xFF)
        sum += ((dstIp[0].toInt() and 0xFF) shl 8) or (dstIp[1].toInt() and 0xFF)
        sum += ((dstIp[2].toInt() and 0xFF) shl 8) or (dstIp[3].toInt() and 0xFF)
        sum += proto.toLong()
        sum += len.toLong()

        var i = offset
        val end = offset + len
        while (i < end - 1) {
            sum += ((buf[i].toInt() and 0xFF) shl 8) or (buf[i + 1].toInt() and 0xFF)
            i += 2
        }
        if (i < end) sum += (buf[i].toInt() and 0xFF) shl 8
        while ((sum ushr 16) != 0L) sum = (sum and 0xFFFF) + (sum ushr 16)
        return sum.inv().toInt() and 0xFFFF
    }
}
