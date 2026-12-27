package app.klick.p2p

import app.klick.data.local.FloorState
import app.klick.data.local.TransportState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** Typed wire envelopes multiplexed over every authenticated iroh QUIC session. */
object WireEnvelope {
    const val AUDIO_FRAME: Byte = 0x10
    const val TEXT_MSG: Byte = 0x11
    const val GROUP_TEXT_MSG: Byte = 0x12
    const val GROUP_AUDIO_FRAME: Byte = 0x13
    const val VOICE_DROP: Byte = 0x20
    const val VOUCH: Byte = 0x21
    const val VOUCH_ACCEPT: Byte = 0x22
    const val GROUP_MEMBER_ADD: Byte = 0x23
    const val GROUP_ROSTER_UPDATE: Byte = 0x24
    const val GROUP_VOICE_DROP: Byte = 0x25
    const val PAIR_ACK: Byte = 0x26
    const val PAIR_ACTIVE: Byte = 0x27
    const val KEEP_ALIVE: Byte = 0x30
    const val PRESENCE: Byte = 0x31
    const val FLOOR_TALKING: Byte = 0x40
    const val FLOOR_GRANTED: Byte = 0x41
    const val FLOOR_RELEASED: Byte = 0x42
    const val ACK_OK: Byte = 0x01
}

/** App-level presence shared with connected peers. */
enum class PeerActivity(val wireCode: Byte, val label: String) {
    ONLINE(1, "Online"),
    IDLE(2, "Idle"),
    BUSY(3, "Busy");

    companion object {
        fun fromWireCode(code: Byte): PeerActivity? = entries.firstOrNull { it.wireCode == code }
    }
}

data class IncomingAudioFrame(
    val peerId: String,
    val seq: Int,
    val codec: Byte,
    val payload: ByteArray,
    val groupId: String? = null
)

data class IncomingTextMessage(
    val peerId: String,
    val messageId: String,
    val body: String,
    val createdAtMs: Long,
    val groupId: String? = null
)

data class IncomingVoiceDrop(
    val peerId: String,
    val dropId: String,
    val codec: Byte,
    val durationMs: Long,
    val frames: List<ByteArray>,
    val groupId: String? = null,
    val groupName: String? = null
)

data class IncomingControlEnvelope(
    val senderPeerId: String,
    val type: Byte,
    val payloadJson: String
)

/** Single immutable telemetry snapshot — always replaced atomically via StateFlow.update. */
data class NetworkSnapshot(
    val endpointIdShort: String = "",
    val boundSockets: List<String> = emptyList(),
    val relayUrl: String = "",
    val relayConnected: Boolean = false,
    val relayLastError: String? = null,
    val publicIpv4Endpoint: String? = null,
    val publicIpv6Endpoint: String? = null,
    val lanEndpoint: String? = null,
    val networkType: String = "Offline",
    val discoveryLookups: Long = 0L,
    val connectedPeers: Int = 0,
    val txFrames: Long = 0L,
    val rxFrames: Long = 0L,
    val txText: Long = 0L,
    val rxText: Long = 0L,
    val queueFlushed: Long = 0L,
    val lastUpdatedMs: Long = 0L
)

data class RateLimitStats(
    val audioAllowed: Long = 0L,
    val audioDropped: Long = 0L
)

data class PeerConnectionInfo(
    val peerId: String,
    val state: TransportState,
    val activePathLabel: String,
    val activeEndpoint: String?,
    val rttMs: Int = 0,
    val lastPacketMs: Long = 0L
)

interface P2pTransport {
    val connectionState: StateFlow<TransportState>
    val peerStates: StateFlow<Map<String, PeerConnectionInfo>>
    val peerActivity: StateFlow<Map<String, PeerActivity>>
    val activeFloors: StateFlow<Map<String, FloorState>>
    val incomingAudioFrames: Flow<IncomingAudioFrame>
    val incomingTextMessages: Flow<IncomingTextMessage>
    val incomingVoiceDrops: Flow<IncomingVoiceDrop>
    val incomingControlEnvelopes: Flow<IncomingControlEnvelope>
    val networkSnapshot: StateFlow<NetworkSnapshot>
    val rateLimitStats: StateFlow<RateLimitStats>
    val mutualPresenceEvents: Flow<String>

    suspend fun start()
    fun stop()
    suspend fun connectToPeer(peerId: String, timeoutMs: Long = 3_000L): Boolean
    suspend fun sendAudioFrame(
        peerId: String,
        codec: Byte,
        payload: ByteArray,
        seq: Int,
        groupId: String? = null
    ): Boolean
    suspend fun sendFloorControl(peerId: String, type: Byte, groupId: String, speakerCallsign: String): Boolean
    suspend fun sendKeepAlive(peerId: String, seq: Int): Boolean
    suspend fun sendTextMessage(
        peerId: String,
        messageId: String,
        body: String,
        createdAtMs: Long,
        groupId: String? = null,
        timeoutMs: Long = 5_000L
    ): Boolean
    suspend fun sendVoiceDrop(
        peerId: String,
        dropId: String,
        codec: Byte,
        durationMs: Long,
        frames: List<ByteArray>,
        groupId: String? = null,
        groupName: String? = null,
        timeoutMs: Long = 8_000L
    ): Boolean
    suspend fun sendControlEnvelope(
        peerId: String,
        type: Byte,
        payloadJson: String,
        timeoutMs: Long = 6_000L
    ): Boolean
    suspend fun sendOneShotPairEnvelope(
        targetEd25519Pub: ByteArray,
        relayHint: String?,
        type: Byte,
        payloadJson: String,
        timeoutMs: Long = 6_000L
    ): Boolean = false
    suspend fun onNetworkChanged(networkLabel: String = "Changed")
    suspend fun refreshPresenceNow()
    fun recordQueueFlushed(count: Int)
    fun setCustomRelayOverride(relayUrl: String)
    fun setLocalActivity(activity: PeerActivity)
    fun closePeer(peerId: String)
}

typealias TransportEngine = P2pTransport
