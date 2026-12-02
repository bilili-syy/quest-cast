package com.questcast.app.discovery

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import com.questcast.app.protocol.CastProtocol
import com.questcast.app.protocol.DiscoveryPacket
import com.questcast.app.streaming.CastHttpServer
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class LanDiscoveryEngine(
    private val peerRegistry: PeerRegistry,
    private val discoveryPort: Int = CastProtocol.DEFAULT_DISCOVERY_PORT,
    private val packetSupplier: (type: String) -> DiscoveryPacket,
    private val appContext: Context? = null,
    private val probeReplyMinIntervalMs: Long = DEFAULT_PROBE_REPLY_MIN_INTERVAL_MS
) {
    private val running = AtomicBoolean(false)
    @Volatile
    private var socket: DatagramSocket? = null
    private var receiverThread: Thread? = null
    private var scheduler: ScheduledExecutorService? = null
    @Volatile
    private var multicastLock: WifiManager.MulticastLock? = null
    private val lastProbeReplyByIp = ConcurrentHashMap<String, Long>()

    fun start() {
        if (!running.compareAndSet(false, true)) return

        try {
            acquireMulticastLock()

            val udpSocket = DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                soTimeout = 1_500
                bind(InetSocketAddress(discoveryPort))
            }
            socket = udpSocket

            receiverThread = Thread({ listenLoop(udpSocket) }, "QuestCast-UDP-Discovery").apply {
                isDaemon = true
                start()
            }

            scheduler = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "QuestCast-UDP-Beacon").apply { isDaemon = true }
            }.apply {
                // Immediate PROBE + ANNOUNCE on startup
                execute {
                    sendBroadcastPacket(CastProtocol.DiscoveryType.PROBE)
                    sendBroadcastPacket(CastProtocol.DiscoveryType.ANNOUNCE)
                }
                scheduleAtFixedRate(
                    {
                        try {
                            sendBroadcastPacket(CastProtocol.DiscoveryType.ANNOUNCE)
                            peerRegistry.pruneStale()
                        } catch (e: Exception) {
                            Log.w(TAG, "Beacon tick failed: ${e.message}")
                        }
                    },
                    CastProtocol.DISCOVERY_INTERVAL_MS,
                    CastProtocol.DISCOVERY_INTERVAL_MS,
                    TimeUnit.MILLISECONDS
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start LanDiscoveryEngine on UDP $discoveryPort", e)
            stop()
        }
    }

    fun sendProbeNow() {
        if (!running.get()) return
        scheduler?.execute {
            sendBroadcastPacket(CastProtocol.DiscoveryType.PROBE)
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try {
            scheduler?.shutdownNow()
        } catch (_: Exception) {
        }
        scheduler = null

        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null

        try {
            receiverThread?.interrupt()
        } catch (_: Exception) {
        }
        receiverThread = null

        lastProbeReplyByIp.clear()
        releaseMulticastLock()
    }

    private fun acquireMulticastLock() {
        val ctx = appContext ?: return
        try {
            val wifiManager = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            val lock = wifiManager.createMulticastLock("QuestLinkCast-LanDiscovery").apply {
                setReferenceCounted(false)
                acquire()
            }
            multicastLock = lock
        } catch (e: Exception) {
            Log.w(TAG, "Unable to acquire WifiManager.MulticastLock: ${e.message}")
        }
    }

    private fun releaseMulticastLock() {
        val lock = multicastLock
        multicastLock = null
        if (lock != null) {
            try {
                if (lock.isHeld) {
                    lock.release()
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun sendBroadcastPacket(type: String) {
        val activeSocket = socket ?: return
        if (activeSocket.isClosed) return

        val payload = packetSupplier(type).toJsonString().toByteArray(StandardCharsets.UTF_8)
        val targets = DeviceProfileDetector.resolveBroadcastAddresses()
        for (addr in targets) {
            try {
                val datagram = DatagramPacket(payload, payload.size, addr, discoveryPort)
                activeSocket.send(datagram)
            } catch (_: Exception) {
                // Ignore per-interface broadcast failures
            }
        }
    }

    private fun sendUnicastAnnounce(targetAddress: InetAddress, targetPort: Int) {
        val activeSocket = socket ?: return
        if (activeSocket.isClosed) return
        try {
            val payload = packetSupplier(CastProtocol.DiscoveryType.ANNOUNCE)
                .toJsonString()
                .toByteArray(StandardCharsets.UTF_8)
            val datagram = DatagramPacket(payload, payload.size, targetAddress, targetPort)
            activeSocket.send(datagram)
        } catch (_: Exception) {
        }
    }

    private fun shouldReplyToProbe(senderIp: String, nowMs: Long): Boolean {
        if (lastProbeReplyByIp.size > 256) {
            val cutoff = nowMs - (probeReplyMinIntervalMs * 10L).coerceAtLeast(5_000L)
            lastProbeReplyByIp.entries.removeIf { it.value < cutoff }
        }
        val prev = lastProbeReplyByIp[senderIp]
        if (prev != null && nowMs - prev < probeReplyMinIntervalMs) {
            return false
        }
        lastProbeReplyByIp[senderIp] = nowMs
        return true
    }

    private fun listenLoop(activeSocket: DatagramSocket) {
        val buffer = ByteArray(8192)
        while (running.get() && !activeSocket.isClosed) {
            try {
                val datagram = DatagramPacket(buffer, buffer.size)
                activeSocket.receive(datagram)

                val senderAddr = datagram.address ?: continue
                if (!CastHttpServer.isPrivateOrLoopbackAddress(senderAddr)) {
                    continue
                }

                val raw = String(datagram.data, datagram.offset, datagram.length, StandardCharsets.UTF_8).trim()
                if (raw.isEmpty()) continue

                val packet = DiscoveryPacket.fromJsonString(raw)
                val senderIp = CastHttpServer.normalizeIp(senderAddr.hostAddress ?: continue)
                val accepted = peerRegistry.upsert(packet, senderIp)

                if (accepted && packet.type == CastProtocol.DiscoveryType.PROBE) {
                    if (shouldReplyToProbe(senderIp, System.currentTimeMillis())) {
                        sendUnicastAnnounce(senderAddr, discoveryPort)
                    }
                }
            } catch (_: SocketTimeoutException) {
                // Normal poll timeout
            } catch (_: SocketException) {
                if (!running.get()) break
            } catch (e: Exception) {
                Log.w(TAG, "Discovery packet parse error: ${e.message}")
            }
        }
    }

    companion object {
        private const val TAG = "LanDiscoveryEngine"
        const val DEFAULT_PROBE_REPLY_MIN_INTERVAL_MS = 500L
    }
}
