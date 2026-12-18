package com.mesh.intercom

import android.content.Context
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.*
import java.nio.ByteBuffer
import java.util.Collections
import java.util.LinkedHashMap
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class MeshManager(context: Context) {
    private val client = Nearby.getConnectionsClient(context)
    val audioEngine = AudioEngine(context)

    val statusText = mutableStateOf("Idle — Ready to Host or Scan")
    val roomCode = mutableStateOf("")
    val connectedPeers = mutableStateListOf<String>()

    private val localNodeId: Long = UUID.randomUUID().mostSignificantBits
    private val localName = "Node-${(100..999).random()}"
    private val sequenceCounter = AtomicInteger(0)

    private val seenPackets: MutableMap<String, Boolean> = Collections.synchronizedMap(
        object : LinkedHashMap<String, Boolean>(512, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean {
                return size > 500
            }
        }
    )

    companion object {
        private const val HEADER_SIZE = 13
        private const val MAX_HOPS: Byte = 4
    }

    fun startHosting(): String {
        val code = if (roomCode.value.startsWith("MESH-")) {
            roomCode.value
        } else {
            "MESH-" + UUID.randomUUID().toString().take(6).uppercase()
        }
        startMeshNode(code)
        statusText.value = "Room $code Active — Share QR"
        return code
    }

    fun joinRoom(code: String) {
        startMeshNode(code)
        statusText.value = "Scanning for Room $code..."
    }

    private fun startMeshNode(serviceId: String) {
        stopAll()
        roomCode.value = serviceId

        audioEngine.startMicCapture { pcmBytes ->
            if (connectedPeers.isEmpty()) return@startMicCapture
            val seq = sequenceCounter.incrementAndGet()
            val packetKey = "$localNodeId:$seq"
            seenPackets[packetKey] = true

            val packet = encodePacket(localNodeId, seq, MAX_HOPS, pcmBytes)
            broadcastToPeers(packet, excludeEndpointId = null)
        }

        val advOptions = AdvertisingOptions.Builder().setStrategy(Strategy.P2P_CLUSTER).build()
        val discOptions = DiscoveryOptions.Builder().setStrategy(Strategy.P2P_CLUSTER).build()

        client.startAdvertising(localName, serviceId, connectionLifecycle, advOptions)
        client.startDiscovery(serviceId, endpointDiscovery, discOptions)
    }

    private val endpointDiscovery = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(endpointId: String, info: DiscoveredEndpointInfo) {
            client.requestConnection(localName, endpointId, connectionLifecycle)
        }
        override fun onEndpointLost(endpointId: String) {}
    }

    private val connectionLifecycle = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(endpointId: String, info: ConnectionInfo) {
            client.acceptConnection(endpointId, payloadCallback)
        }

        override fun onConnectionResult(endpointId: String, result: ConnectionResolution) {
            if (result.status.isSuccess) {
                if (!connectedPeers.contains(endpointId)) connectedPeers.add(endpointId)
                statusText.value = "Mesh Active (${connectedPeers.size} direct link(s))"
            }
        }

        override fun onDisconnected(endpointId: String) {
            connectedPeers.remove(endpointId)
            statusText.value = if (connectedPeers.isEmpty()) {
                "Waiting for peers..."
            } else {
                "Mesh Active (${connectedPeers.size} direct link(s))"
            }
        }
    }

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(senderEndpointId: String, payload: Payload) {
            val raw = payload.asBytes() ?: return
            if (raw.size <= HEADER_SIZE) return

            val buf = ByteBuffer.wrap(raw)
            val originId = buf.long
            val seq = buf.int
            val ttl = buf.get()

            if (originId == localNodeId) return
            val packetKey = "$originId:$seq"
            if (seenPackets.putIfAbsent(packetKey, true) != null) return

            val pcm = ByteArray(raw.size - HEADER_SIZE)
            buf.get(pcm)
            audioEngine.playPcmFromSpeaker(originId.toString(), pcm)

            val nextTtl = (ttl - 1).toByte()
            if (nextTtl > 0 && connectedPeers.size > 1) {
                val relayedPacket = encodePacket(originId, seq, nextTtl, pcm)
                broadcastToPeers(relayedPacket, excludeEndpointId = senderEndpointId)
            }
        }

        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) {}
    }

    private fun broadcastToPeers(packet: ByteArray, excludeEndpointId: String?) {
        val targets = connectedPeers.filter { it != excludeEndpointId }
        if (targets.isNotEmpty()) {
            client.sendPayload(targets, Payload.fromBytes(packet))
        }
    }

    private fun encodePacket(originId: Long, seq: Int, ttl: Byte, pcm: ByteArray): ByteArray {
        return ByteBuffer.allocate(HEADER_SIZE + pcm.size)
            .putLong(originId)
            .putInt(seq)
            .put(ttl)
            .put(pcm)
            .array()
    }

    fun stopAll() {
        client.stopAdvertising()
        client.stopDiscovery()
        client.stopAllEndpoints()
        connectedPeers.clear()
        seenPackets.clear()
        roomCode.value = ""
        audioEngine.stopAll()
        statusText.value = "Disconnected"
    }
}
