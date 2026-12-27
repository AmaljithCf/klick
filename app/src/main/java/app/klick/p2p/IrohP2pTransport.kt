package app.klick.p2p

import android.content.Context
import android.util.Log
import app.klick.crypto.CryptoPrimitives
import app.klick.crypto.KeystoreManager
import app.klick.crypto.KlickConnectProtocol
import app.klick.crypto.SignedEnvelopes
import app.klick.data.local.FloorState
import app.klick.data.local.PairedPeer
import app.klick.data.local.PeerRepository
import app.klick.data.local.TransportState
import computer.iroh.AddrChangeCallback
import computer.iroh.BiStream
import computer.iroh.Connection
import computer.iroh.Endpoint
import computer.iroh.EndpointAddr
import computer.iroh.EndpointId
import computer.iroh.EndpointOptions
import computer.iroh.HomeRelayCallback
import computer.iroh.IrohAndroid
import computer.iroh.PathChangeCallback
import computer.iroh.PathSnapshot
import computer.iroh.RelayMode
import computer.iroh.RelayStatus
import computer.iroh.WatchHandle
import computer.iroh.presetN0
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Real Rust `iroh` (v2.0.0) QUIC transport powered by `computer.iroh:iroh-android`:
 *  - `presetN0()` multi-region public relays + `dns.iroh.link` lookup by default.
 *  - Strict Ed25519 key pinning before allocating any audio or text buffers.
 *  - Multiplexed typed envelopes:
 *      - `AUDIO_FRAME` / `GROUP_AUDIO_FRAME` / `KEEP_ALIVE` / `FLOOR_*` over QUIC datagrams (RFC 9221)
 *      - `TEXT_MSG` / `GROUP_TEXT_MSG` / `VOICE_DROP` / `GROUP_VOICE_DROP` / signed control envelopes over bi-streams
 *  - Immutable `StateFlow.update { ... }` snapshots so telemetry never duplicates.
 */
class IrohP2pTransport(
    context: Context,
    private val keystore: KeystoreManager,
    private val peerRepo: PeerRepository,
    initialRelayOverride: String = ""
) : P2pTransport {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val rateLimiter = PeerRateLimiter()

    @Volatile private var endpoint: Endpoint? = null
    @Volatile private var running = false
    @Volatile private var relayOverrideRaw: String = normalizeRelayUrl(initialRelayOverride)

    private var acceptJob: Job? = null
    private var presenceJob: Job? = null
    private var addrWatch: WatchHandle? = null
    private var relayWatch: WatchHandle? = null

    private val connections = ConcurrentHashMap<String, Connection>()
    private val peerJobs = ConcurrentHashMap<String, MutableList<Job>>()
    private val peerWatchHandles = ConcurrentHashMap<String, WatchHandle>()
    private val discoveryLookups = AtomicLong(0L)
    private val txFrames = AtomicLong(0L)
    private val rxFrames = AtomicLong(0L)
    private val txText = AtomicLong(0L)
    private val rxText = AtomicLong(0L)
    private val queueFlushed = AtomicLong(0L)

    private val _connectionState = MutableStateFlow(TransportState.OFFLINE_VOICE_DROP)
    override val connectionState: StateFlow<TransportState> = _connectionState.asStateFlow()

    private val _peerStates = MutableStateFlow<Map<String, PeerConnectionInfo>>(emptyMap())
    override val peerStates: StateFlow<Map<String, PeerConnectionInfo>> = _peerStates.asStateFlow()

    private val _peerActivity = MutableStateFlow<Map<String, PeerActivity>>(emptyMap())
    override val peerActivity: StateFlow<Map<String, PeerActivity>> = _peerActivity.asStateFlow()
    @Volatile private var localActivity: PeerActivity = PeerActivity.ONLINE

    private val _activeFloors = MutableStateFlow<Map<String, FloorState>>(emptyMap())
    override val activeFloors: StateFlow<Map<String, FloorState>> = _activeFloors.asStateFlow()

    private val _incomingAudioFrames = MutableSharedFlow<IncomingAudioFrame>(extraBufferCapacity = 128)
    override val incomingAudioFrames: Flow<IncomingAudioFrame> = _incomingAudioFrames.asSharedFlow()

    private val _incomingTextMessages = MutableSharedFlow<IncomingTextMessage>(extraBufferCapacity = 64)
    override val incomingTextMessages: Flow<IncomingTextMessage> = _incomingTextMessages.asSharedFlow()

    private val _incomingVoiceDrops = MutableSharedFlow<IncomingVoiceDrop>(extraBufferCapacity = 16)
    override val incomingVoiceDrops: Flow<IncomingVoiceDrop> = _incomingVoiceDrops.asSharedFlow()

    // Replay so a pairing envelope that arrives before the UI collector starts (e.g. cold start
    // from ConnectActivity) is still delivered; handlers are idempotent.
    private val _incomingControlEnvelopes = MutableSharedFlow<IncomingControlEnvelope>(
        replay = 16,
        extraBufferCapacity = 32
    )
    override val incomingControlEnvelopes: Flow<IncomingControlEnvelope> = _incomingControlEnvelopes.asSharedFlow()

    private val _networkSnapshot = MutableStateFlow(NetworkSnapshot(relayUrl = relayOverrideRaw))
    override val networkSnapshot: StateFlow<NetworkSnapshot> = _networkSnapshot.asStateFlow()

    override val rateLimitStats: StateFlow<RateLimitStats> = rateLimiter.stats

    private val _mutualPresenceEvents = MutableSharedFlow<String>(extraBufferCapacity = 32)
    override val mutualPresenceEvents: Flow<String> = _mutualPresenceEvents.asSharedFlow()

    override suspend fun start() {
        val alreadyRunning = synchronized(this) {
            if (running) true else { running = true; false }
        }
        if (alreadyRunning) return

        withContext(Dispatchers.IO) {
            try {
                IrohAndroid.installAndroidContext(appContext)
                val (edSeed, xPriv, pqPriv) = keystore.exportIdentitySeeds()
                CryptoPrimitives.wipe(xPriv)
                CryptoPrimitives.wipe(pqPriv)

                val relayMode = if (relayOverrideRaw.isNotBlank()) {
                    try {
                        RelayMode.customFromUrls(listOf(relayOverrideRaw))
                    } catch (_: Exception) {
                        RelayMode.defaultMode()
                    }
                } else {
                    RelayMode.defaultMode()
                }

                val ep = try {
                    Endpoint.bind(
                        EndpointOptions(
                            preset = presetN0(),
                            secretKey = edSeed,
                            alpns = listOf(ALPN),
                            relayMode = relayMode
                        )
                    )
                } finally {
                    CryptoPrimitives.wipe(edSeed)
                }

                endpoint = ep
                val idShort = ep.id().fmtShort()
                val sockets = try { ep.boundSockets() } catch (_: Exception) { emptyList() }
                Log.i(TAG, "endpoint_bound id=$idShort sockets=$sockets preset=N0 customRelay=${relayOverrideRaw.ifBlank { "default" }}")

                _networkSnapshot.update {
                    it.copy(
                        endpointIdShort = idShort,
                        boundSockets = sockets,
                        lastUpdatedMs = System.currentTimeMillis()
                    )
                }
                updateNetworkFromEndpoint(ep)

                addrWatch = ep.watchAddr(object : AddrChangeCallback {
                    override suspend fun onChange(addr: EndpointAddr) {
                        publishAddr(addr, ep)
                    }
                })
                relayWatch = ep.watchHomeRelay(object : HomeRelayCallback {
                    override suspend fun onChange(statuses: List<RelayStatus>) {
                        val connected = statuses.firstOrNull { it.isConnected }
                        val first = statuses.firstOrNull()
                        if (connected != null) {
                            Log.i(TAG, "home_relay_selected url=${connected.url} connected=true")
                        } else if (first?.lastError != null) {
                            Log.w(TAG, "home_relay_selected url=${first.url} connected=false err=${first.lastError}")
                        }
                        _networkSnapshot.update { prev ->
                            prev.copy(
                                relayUrl = connected?.url ?: first?.url ?: prev.relayUrl,
                                relayConnected = connected != null,
                                relayLastError = if (connected != null) null else first?.lastError,
                                lastUpdatedMs = System.currentTimeMillis()
                            )
                        }
                    }
                })

                acceptJob = scope.launch { acceptLoop(ep) }
                presenceJob = scope.launch {
                    while (running) {
                        delay(3_000L)
                        broadcastLocalPresence()
                    }
                }

                scope.launch {
                    try {
                        withTimeoutOrNull(10_000L) { ep.online() }
                        updateNetworkFromEndpoint(ep)
                        peerRepo.listActive().forEach { _mutualPresenceEvents.tryEmit(it.peerId) }
                    } catch (_: Exception) {
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "endpoint_bind_failed err=${e.message}")
                synchronized(this@IrohP2pTransport) { running = false }
            }
        }
    }

    override fun stop() {
        val ep: Endpoint?
        synchronized(this) {
            if (!running) return
            running = false
            ep = endpoint
            endpoint = null
        }
        acceptJob?.cancel()
        acceptJob = null
        presenceJob?.cancel()
        presenceJob = null
        try { addrWatch?.close() } catch (_: Exception) {}
        try { relayWatch?.close() } catch (_: Exception) {}
        addrWatch = null
        relayWatch = null
        peerWatchHandles.values.forEach { try { it.close() } catch (_: Exception) {} }
        peerWatchHandles.clear()
        peerJobs.values.flatten().forEach { it.cancel() }
        peerJobs.clear()
        connections.values.forEach {
            try { it.close(0L, "shutdown".toByteArray(StandardCharsets.UTF_8)) } catch (_: Exception) {}
        }
        connections.clear()
        _peerStates.update { emptyMap() }
        _peerActivity.update { emptyMap() }
        _activeFloors.update { emptyMap() }
        _connectionState.update { TransportState.OFFLINE_VOICE_DROP }
        _networkSnapshot.update { it.copy(connectedPeers = 0, relayConnected = false, lastUpdatedMs = System.currentTimeMillis()) }
        ep?.let {
            scope.launch {
                try { it.shutdown() } catch (_: Exception) {}
            }
        }
    }

    override fun setCustomRelayOverride(relayUrl: String) {
        val clean = normalizeRelayUrl(relayUrl)
        if (clean == relayOverrideRaw) return
        relayOverrideRaw = clean
        _networkSnapshot.update { it.copy(relayUrl = clean, lastUpdatedMs = System.currentTimeMillis()) }
        scope.launch {
            if (running) {
                stop()
                start()
            }
        }
    }

    override suspend fun connectToPeer(peerId: String, timeoutMs: Long): Boolean {
        if (!running) start()
        val ep = awaitEndpoint(timeoutMs = 6_000L) ?: return false
        val peer = peerRepo.findById(peerId) ?: return false
        if (peer.isBlocked) return false

        connections[peerId]?.let { existing ->
            if (existing.closeReason() == null) return true
            connections.remove(peerId)
        }

        return withContext(Dispatchers.IO) {
            try {
                val remoteId = EndpointId.fromBytes(peer.ed25519PublicKey)
                val cachedDirect = listOfNotNull(
                    peer.lastKnownIpv6Endpoint,
                    peer.lastKnownLanEndpoint,
                    peer.lastKnownEndpoint
                )
                val primaryAddr = EndpointAddr(
                    id = remoteId,
                    relayUrl = relayOverrideRaw.takeIf { it.isNotBlank() },
                    addresses = cachedDirect
                )
                discoveryLookups.incrementAndGet()
                val conn = try {
                    withTimeoutOrNull(timeoutMs.coerceAtLeast(3_500L)) {
                        ep.connect(primaryAddr, ALPN)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "connect_primary_failed peer=${peerId.take(8)} err=${e.message}")
                    null
                } ?: if (cachedDirect.isNotEmpty()) {
                    val discoveryAddr = EndpointAddr(
                        id = remoteId,
                        relayUrl = relayOverrideRaw.takeIf { it.isNotBlank() },
                        addresses = emptyList()
                    )
                    try {
                        withTimeoutOrNull(timeoutMs.coerceAtLeast(4_500L)) {
                            ep.connect(discoveryAddr, ALPN)
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "connect_fallback_failed peer=${peerId.take(8)} err=${e.message}")
                        null
                    }
                } else {
                    null
                }

                if (conn == null) {
                    Log.w(TAG, "connect_timeout peer=${peerId.take(8)}")
                    return@withContext false
                }

                installConnection(peer, conn)
                true
            } catch (e: Exception) {
                Log.w(TAG, "connect_failed peer=${peerId.take(8)} err=${e.javaClass.simpleName}: ${e.message}")
                false
            }
        }
    }

    /** One-shot send of a signed `VOUCH_ACCEPT` to a not-yet-pinned subject peer. */
    suspend fun sendOneShotVouchAccept(
        targetEd25519Pub: ByteArray,
        relayHint: String?,
        payloadJson: String,
        timeoutMs: Long = 5_000L
    ): Boolean = sendOneShotPairEnvelope(targetEd25519Pub, relayHint, WireEnvelope.VOUCH_ACCEPT, payloadJson, timeoutMs)

    /**
     * One-shot send of a signed `PAIR_ACK`, `PAIR_ACTIVE`, or `VOUCH_ACCEPT` control frame
     * to a peer that is not yet pinned. Opens NO audio/text loops and closes immediately after ACK.
     */
    override suspend fun sendOneShotPairEnvelope(
        targetEd25519Pub: ByteArray,
        relayHint: String?,
        type: Byte,
        payloadJson: String,
        timeoutMs: Long
    ): Boolean {
        if (!running) start()
        val ep = awaitEndpoint(timeoutMs = 8_000L) ?: return false
        return withContext(Dispatchers.IO) {
            try {
                val remoteId = EndpointId.fromBytes(targetEd25519Pub)
                val addr = EndpointAddr(
                    id = remoteId,
                    relayUrl = relayHint?.takeIf { it.isNotBlank() }?.let(::normalizeRelayUrl),
                    addresses = emptyList()
                )
                val conn = withTimeoutOrNull(timeoutMs) { ep.connect(addr, ALPN) } ?: return@withContext false
                val ok = writeControlBiStream(conn, type, payloadJson)
                try { conn.close(0L, "pair-ctl".toByteArray(StandardCharsets.UTF_8)) } catch (_: Exception) {}
                ok
            } catch (e: Exception) {
                Log.w(TAG, "pair_envelope_send_failed type=$type err=${e.message}")
                false
            }
        }
    }

    override suspend fun sendAudioFrame(
        peerId: String,
        codec: Byte,
        payload: ByteArray,
        seq: Int,
        groupId: String?
    ): Boolean {
        val conn = connections[peerId] ?: return false
        if (conn.closeReason() != null) return false
        return try {
            val packet = if (groupId.isNullOrBlank()) {
                ByteBuffer.allocate(6 + payload.size)
                    .put(WireEnvelope.AUDIO_FRAME)
                    .put(codec)
                    .putInt(seq)
                    .put(payload)
                    .array()
            } else {
                val gid = groupId.toByteArray(StandardCharsets.UTF_8)
                if (gid.size > 64) return false
                ByteBuffer.allocate(7 + gid.size + payload.size)
                    .put(WireEnvelope.GROUP_AUDIO_FRAME)
                    .put(gid.size.toByte())
                    .put(gid)
                    .put(codec)
                    .putInt(seq)
                    .put(payload)
                    .array()
            }
            conn.sendDatagram(packet)
            val total = txFrames.incrementAndGet()
            if (total == 1L || total % 50L == 0L) {
                Log.i(TAG, "tx_frames count=$total peer=${peerId.take(8)} grp=${groupId?.take(6) ?: "1:1"} codec=$codec")
                syncCounters()
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "send_audio_failed peer=${peerId.take(8)} err=${e.message}")
            false
        }
    }

    override suspend fun sendFloorControl(peerId: String, type: Byte, groupId: String, speakerCallsign: String): Boolean {
        val conn = connections[peerId] ?: return false
        if (conn.closeReason() != null) return false
        return try {
            val gid = groupId.toByteArray(StandardCharsets.UTF_8)
            val name = speakerCallsign.take(24).toByteArray(StandardCharsets.UTF_8)
            val pkt = ByteBuffer.allocate(1 + 1 + gid.size + 1 + name.size)
                .put(type)
                .put(gid.size.toByte())
                .put(gid)
                .put(name.size.toByte())
                .put(name)
                .array()
            conn.sendDatagram(pkt)
            true
        } catch (_: Exception) {
            false
        }
    }

    override suspend fun sendKeepAlive(peerId: String, seq: Int): Boolean {
        val conn = connections[peerId] ?: return false
        if (conn.closeReason() != null) return false
        return try {
            val packet = ByteBuffer.allocate(5)
                .put(WireEnvelope.KEEP_ALIVE)
                .putInt(seq)
                .array()
            conn.sendDatagram(packet)
            true
        } catch (_: Exception) {
            false
        }
    }

    override fun setLocalActivity(activity: PeerActivity) {
        if (localActivity == activity) return
        localActivity = activity
        scope.launch { broadcastLocalPresence() }
    }

    private suspend fun broadcastLocalPresence() {
        val packet = byteArrayOf(WireEnvelope.PRESENCE, localActivity.wireCode)
        for ((_, conn) in connections) {
            try {
                if (conn.closeReason() == null) conn.sendDatagram(packet)
            } catch (_: Exception) {
            }
        }
    }

    override suspend fun sendTextMessage(
        peerId: String,
        messageId: String,
        body: String,
        createdAtMs: Long,
        groupId: String?,
        timeoutMs: Long
    ): Boolean {
        val conn = connections[peerId] ?: return false
        if (conn.closeReason() != null) return false
        return withContext(Dispatchers.IO) {
            try {
                val idBytes = messageId.toByteArray(StandardCharsets.UTF_8)
                val bodyBytes = body.toByteArray(StandardCharsets.UTF_8)
                if (idBytes.size > 127 || bodyBytes.size > 4096) return@withContext false

                val out = ByteArrayOutputStream()
                DataOutputStream(out).use { d ->
                    if (groupId.isNullOrBlank()) {
                        d.writeByte(WireEnvelope.TEXT_MSG.toInt())
                    } else {
                        val gid = groupId.toByteArray(StandardCharsets.UTF_8)
                        d.writeByte(WireEnvelope.GROUP_TEXT_MSG.toInt())
                        d.writeByte(gid.size.coerceAtMost(64))
                        d.write(gid, 0, gid.size.coerceAtMost(64))
                    }
                    d.writeByte(idBytes.size)
                    d.write(idBytes)
                    d.writeLong(createdAtMs)
                    d.writeShort(bodyBytes.size)
                    d.write(bodyBytes)
                }
                val bytes = out.toByteArray()
                val ok = withTimeoutOrNull(timeoutMs.coerceAtLeast(4_000L)) {
                    val bi = conn.openBi()
                    val send = bi.send()
                    val recv = bi.recv()
                    send.writeAll(bytes)
                    send.finish()
                    recv.readExact(1u).firstOrNull() == WireEnvelope.ACK_OK
                } == true
                if (ok) {
                    val total = txText.incrementAndGet()
                    Log.i(TAG, "tx_text count=$total peer=${peerId.take(8)} grp=${groupId?.take(6) ?: "1:1"} len=${bodyBytes.size}")
                    syncCounters()
                }
                ok
            } catch (e: Exception) {
                Log.w(TAG, "send_text_failed peer=${peerId.take(8)} err=${e.javaClass.simpleName}: ${e.message}")
                false
            }
        }
    }

    override suspend fun sendVoiceDrop(
        peerId: String,
        dropId: String,
        codec: Byte,
        durationMs: Long,
        frames: List<ByteArray>,
        groupId: String?,
        groupName: String?,
        timeoutMs: Long
    ): Boolean {
        val conn = connections[peerId] ?: return false
        if (conn.closeReason() != null) return false

        return withContext(Dispatchers.IO) {
            try {
                val out = ByteArrayOutputStream()
                DataOutputStream(out).use { d ->
                    if (groupId.isNullOrBlank()) {
                        d.writeByte(WireEnvelope.VOICE_DROP.toInt())
                    } else {
                        val gid = groupId.toByteArray(StandardCharsets.UTF_8)
                        val gname = (groupName ?: "Group").take(40).toByteArray(StandardCharsets.UTF_8)
                        d.writeByte(WireEnvelope.GROUP_VOICE_DROP.toInt())
                        d.writeByte(gid.size.coerceAtMost(64))
                        d.write(gid, 0, gid.size.coerceAtMost(64))
                        d.writeByte(gname.size.coerceAtMost(64))
                        d.write(gname, 0, gname.size.coerceAtMost(64))
                    }
                    val idBytes = dropId.toByteArray(StandardCharsets.UTF_8)
                    val safeLen = idBytes.size.coerceAtMost(127)
                    d.writeByte(safeLen)
                    d.write(idBytes, 0, safeLen)
                    d.writeByte(codec.toInt())
                    d.writeLong(durationMs)
                    d.writeInt(frames.size)
                    for (f in frames) {
                        d.writeShort(f.size)
                        d.write(f)
                    }
                }
                val bytes = out.toByteArray()
                val ok = withTimeoutOrNull(timeoutMs.coerceAtLeast(6_000L)) {
                    val bi = conn.openBi()
                    val send = bi.send()
                    val recv = bi.recv()
                    send.writeAll(bytes)
                    send.finish()
                    recv.readExact(1u).firstOrNull() == WireEnvelope.ACK_OK
                } == true
                ok
            } catch (e: Exception) {
                Log.w(TAG, "send_drop_failed peer=${peerId.take(8)} err=${e.javaClass.simpleName}: ${e.message}")
                false
            }
        }
    }

    override suspend fun sendControlEnvelope(
        peerId: String,
        type: Byte,
        payloadJson: String,
        timeoutMs: Long
    ): Boolean {
        val conn = connections[peerId] ?: return false
        if (conn.closeReason() != null) return false
        return withContext(Dispatchers.IO) {
            withTimeoutOrNull(timeoutMs) {
                writeControlBiStream(conn, type, payloadJson)
            } == true
        }
    }

    /** Waits for the endpoint bind that another caller may have started to finish. */
    private suspend fun awaitEndpoint(timeoutMs: Long): Endpoint? {
        endpoint?.let { return it }
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!running) return endpoint
            delay(50L)
            endpoint?.let { return it }
        }
        return endpoint
    }

    private suspend fun writeControlBiStream(conn: Connection, type: Byte, payloadJson: String): Boolean = try {
        val jsonBytes = payloadJson.toByteArray(StandardCharsets.UTF_8)
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { d ->
            d.writeByte(type.toInt())
            d.writeInt(jsonBytes.size)
            d.write(jsonBytes)
        }
        val bi = conn.openBi()
        val send = bi.send()
        val recv = bi.recv()
        send.writeAll(out.toByteArray())
        send.finish()
        recv.readExact(1u).firstOrNull() == WireEnvelope.ACK_OK
    } catch (_: Exception) {
        false
    }

    override suspend fun onNetworkChanged(networkLabel: String) {
        _networkSnapshot.update { it.copy(networkType = networkLabel, lastUpdatedMs = System.currentTimeMillis()) }
        val ep = endpoint ?: return
        withContext(Dispatchers.IO) {
            try {
                ep.networkChange()
                withTimeoutOrNull(6_000L) { ep.online() }
                updateNetworkFromEndpoint(ep)
                for (peer in peerRepo.listActive()) {
                    _mutualPresenceEvents.tryEmit(peer.peerId)
                }
            } catch (_: Exception) {
            }
        }
    }

    override suspend fun refreshPresenceNow() {
        val ep = endpoint ?: return
        withContext(Dispatchers.IO) {
            try {
                // Prune expired floor control leases automatically
                val now = System.currentTimeMillis()
                _activeFloors.update { map -> map.filterValues { it.expiresAtMs > now } }
                updateNetworkFromEndpoint(ep)
                for (peer in peerRepo.listActive()) {
                    try {
                        val remoteId = EndpointId.fromBytes(peer.ed25519PublicKey)
                        ep.remoteAddr(remoteId)?.let { addr ->
                            discoveryLookups.incrementAndGet()
                            val direct = addr.directAddresses()
                            if (direct.isNotEmpty() || addr.relayUrl() != null) {
                                peerRepo.updateEndpoints(
                                    peerId = peer.peerId,
                                    ipv4 = direct.firstOrNull { !it.contains('[') },
                                    ipv6 = direct.firstOrNull { it.contains('[') }
                                )
                                _mutualPresenceEvents.tryEmit(peer.peerId)
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
                syncCounters()
            } catch (_: Exception) {
            }
        }
    }

    override fun recordQueueFlushed(count: Int) {
        if (count <= 0) return
        val total = queueFlushed.addAndGet(count.toLong())
        Log.i(TAG, "queue_flushed delta=$count total=$total")
        syncCounters()
    }

    override fun closePeer(peerId: String) {
        peerWatchHandles.remove(peerId)?.let { try { it.close() } catch (_: Exception) {} }
        peerJobs.remove(peerId)?.forEach { it.cancel() }
        connections.remove(peerId)?.let {
            try { it.close(0L, "closed".toByteArray(StandardCharsets.UTF_8)) } catch (_: Exception) {}
        }
        rateLimiter.resetPeer(peerId)
        _peerActivity.update { it - peerId }
        publishPeerState(peerId, TransportState.OFFLINE_VOICE_DROP, "Offline • Queued", null, 0)
    }

    private suspend fun acceptLoop(ep: Endpoint) {
        while (running) {
            val incoming = try {
                ep.acceptNext()
            } catch (_: Exception) {
                if (!running) break
                continue
            } ?: break

            scope.launch {
                try {
                    val accepting = incoming.accept()
                    val alpn = accepting.alpn()
                    if (!CryptoPrimitives.constantTimeEquals(alpn, ALPN)) return@launch
                    val conn = accepting.connect()
                    val remotePub = conn.remoteId().toBytes()
                    val remotePeerId = CryptoPrimitives.toHexLower(CryptoPrimitives.sha256(remotePub))

                    // Strict Ed25519 key pinning BEFORE allocating audio/text buffers.
                    val peer = peerRepo.findByEd25519PublicKey(remotePub)
                    if (peer == null || peer.isBlocked) {
                        // Allow ONLY a single validly signed control frame (`VOUCH_ACCEPT`, `PAIR_ACK`, `PAIR_ACTIVE`).
                        val handled = tryHandleUnpinnedControl(remotePub, remotePeerId, conn)
                        if (conn.closeReason() == null) {
                            if (handled) {
                                try { conn.close(0L, "pair-ctl".toByteArray(StandardCharsets.UTF_8)) } catch (_: Exception) {}
                            } else {
                                try { conn.close(403L, "untrusted".toByteArray(StandardCharsets.UTF_8)) } catch (_: Exception) {}
                            }
                        }
                        return@launch
                    }
                    installConnection(peer, conn)
                } catch (_: Exception) {
                }
            }
        }
    }

    /** Returns true when a valid control frame was accepted and ACK_OK was sent. */
    private suspend fun tryHandleUnpinnedControl(remotePub: ByteArray, remotePeerId: String, conn: Connection): Boolean {
        val bi = withTimeoutOrNull(2_500L) { conn.acceptBi() } ?: return false
        val remoteEdHex = CryptoPrimitives.toHexLower(remotePub)
        try {
            val bytes = bi.recv().readToEnd(65_536u)
            if (bytes.isEmpty()) return false
            DataInputStream(ByteArrayInputStream(bytes)).use { d ->
                val type = d.readByte()
                val len = d.readInt()
                if (len !in 1..32_768) return false
                val jsonBuf = ByteArray(len)
                d.readFully(jsonBuf)
                val json = String(jsonBuf, StandardCharsets.UTF_8)
                val verified = when (type) {
                    WireEnvelope.VOUCH_ACCEPT -> {
                        val parsed = SignedEnvelopes.VouchAcceptPayload.fromJson(json) ?: return false
                        parsed.acceptorEndpointId == remotePeerId && SignedEnvelopes.verifyVouchAccept(parsed)
                    }
                    WireEnvelope.PAIR_ACK -> {
                        val parsed = KlickConnectProtocol.PairAckPayload.fromJson(json) ?: return false
                        parsed.receiverId == remoteEdHex && KlickConnectProtocol.verifyPairAck(parsed)
                    }
                    WireEnvelope.PAIR_ACTIVE -> {
                        val parsed = KlickConnectProtocol.PairActivePayload.fromJson(json) ?: return false
                        parsed.senderId == remoteEdHex && KlickConnectProtocol.verifyPairActive(parsed)
                    }
                    else -> false
                }
                if (!verified) return false
                _incomingControlEnvelopes.tryEmit(IncomingControlEnvelope(remotePeerId, type, json))
                val send = bi.send()
                send.writeAll(byteArrayOf(WireEnvelope.ACK_OK))
                send.finish()
            }
            // Hold the connection until the sender reads ACK_OK and closes, instead of killing it first.
            withTimeoutOrNull(2_500L) {
                try { conn.closed() } catch (_: Exception) {}
            }
            return true
        } catch (_: Exception) {
            return false
        }
    }

    private fun installConnection(peer: PairedPeer, conn: Connection) {
        val peerId = peer.peerId
        peerWatchHandles.remove(peerId)?.let { try { it.close() } catch (_: Exception) {} }
        peerJobs.remove(peerId)?.forEach { it.cancel() }
        connections.put(peerId, conn)?.let { old ->
            if (old.stableId() != conn.stableId()) {
                try { old.close(0L, "replaced".toByteArray(StandardCharsets.UTF_8)) } catch (_: Exception) {}
            }
        }

        publishFromPaths(peerId, conn.paths(), conn.rtt()?.toInt() ?: 0)

        try {
            val watch = conn.watchPaths(object : PathChangeCallback {
                override suspend fun onChange(paths: List<PathSnapshot>) {
                    publishFromPaths(peerId, paths, conn.rtt()?.toInt() ?: 0)
                }
            })
            peerWatchHandles[peerId] = watch
        } catch (_: Exception) {
        }

        val dgramJob = scope.launch { datagramReadLoop(peerId, conn) }
        val biJob = scope.launch { biStreamAcceptLoop(peerId, conn) }
        val closeJob = scope.launch {
            try {
                conn.closed()
            } catch (_: Exception) {
            } finally {
                if (connections[peerId]?.stableId() == conn.stableId()) {
                    connections.remove(peerId)
                    peerWatchHandles.remove(peerId)?.let { try { it.close() } catch (_: Exception) {} }
                    _peerActivity.update { it - peerId }
                    publishPeerState(peerId, TransportState.OFFLINE_VOICE_DROP, "Offline • Queued", null, 0)
                }
            }
        }
        peerJobs[peerId] = mutableListOf(dgramJob, biJob, closeJob)
        scope.launch {
            try {
                conn.sendDatagram(byteArrayOf(WireEnvelope.PRESENCE, localActivity.wireCode))
            } catch (_: Exception) {
            }
        }
        _mutualPresenceEvents.tryEmit(peerId)
        syncCounters()
    }

    private suspend fun datagramReadLoop(peerId: String, conn: Connection) {
        while (running && conn.closeReason() == null) {
            val data = try {
                conn.readDatagram()
            } catch (_: Exception) {
                break
            }
            if (data.isEmpty()) continue
            when (data[0]) {
                WireEnvelope.AUDIO_FRAME -> {
                    if (data.size < 6) continue
                    if (!rateLimiter.allowAudio(peerId)) {
                        rateLimiter.publishStats()
                        continue
                    }
                    val codec = data[1]
                    val seq = ByteBuffer.wrap(data, 2, 4).int
                    val payload = data.copyOfRange(6, data.size)
                    recordRxFrame(peerId, codec)
                    _incomingAudioFrames.tryEmit(IncomingAudioFrame(peerId, seq, codec, payload, null))
                }
                WireEnvelope.GROUP_AUDIO_FRAME -> {
                    if (data.size < 8) continue
                    if (!rateLimiter.allowAudio(peerId)) {
                        rateLimiter.publishStats()
                        continue
                    }
                    val gidLen = data[1].toInt() and 0xFF
                    if (gidLen <= 0 || data.size < 7 + gidLen) continue
                    val groupId = String(data, 2, gidLen, StandardCharsets.UTF_8)
                    val codec = data[2 + gidLen]
                    val seq = ByteBuffer.wrap(data, 3 + gidLen, 4).int
                    val payload = data.copyOfRange(7 + gidLen, data.size)
                    recordRxFrame(peerId, codec)
                    _incomingAudioFrames.tryEmit(IncomingAudioFrame(peerId, seq, codec, payload, groupId))
                }
                WireEnvelope.FLOOR_TALKING,
                WireEnvelope.FLOOR_GRANTED,
                WireEnvelope.FLOOR_RELEASED -> {
                    if (data.size < 4) continue
                    val gidLen = data[1].toInt() and 0xFF
                    if (data.size < 3 + gidLen) continue
                    val groupId = String(data, 2, gidLen, StandardCharsets.UTF_8)
                    val nameLen = data[2 + gidLen].toInt() and 0xFF
                    val name = if (data.size >= 3 + gidLen + nameLen) {
                        String(data, 3 + gidLen, nameLen, StandardCharsets.UTF_8)
                    } else "Friend"
                    val now = System.currentTimeMillis()
                    _activeFloors.update { map ->
                        if (data[0] == WireEnvelope.FLOOR_RELEASED) {
                            if (map[groupId]?.speakerPeerId == peerId) map - groupId else map
                        } else {
                            val current = map[groupId]
                            if (current == null || current.expiresAtMs <= now || current.speakerPeerId == peerId) {
                                map + (groupId to FloorState(groupId, peerId, name, now, now + FLOOR_LEASE_MS))
                            } else map
                        }
                    }
                }
                WireEnvelope.PRESENCE -> {
                    if (data.size < 2) continue
                    val activity = PeerActivity.fromWireCode(data[1]) ?: continue
                    _peerActivity.update { it + (peerId to activity) }
                    _peerStates.update { map ->
                        val cur = map[peerId] ?: return@update map
                        map + (peerId to cur.copy(lastPacketMs = System.currentTimeMillis()))
                    }
                }
                WireEnvelope.KEEP_ALIVE -> {
                    _peerStates.update { map ->
                        val cur = map[peerId] ?: return@update map
                        map + (peerId to cur.copy(lastPacketMs = System.currentTimeMillis()))
                    }
                }
            }
        }
    }

    private fun recordRxFrame(peerId: String, codec: Byte) {
        val total = rxFrames.incrementAndGet()
        if (total == 1L || total % 50L == 0L) {
            Log.i(TAG, "rx_frames count=$total peer=${peerId.take(8)} codec=$codec")
            syncCounters()
        }
    }

    private suspend fun biStreamAcceptLoop(peerId: String, conn: Connection) {
        while (running && conn.closeReason() == null) {
            val bi = try {
                conn.acceptBi()
            } catch (_: Exception) {
                break
            }
            scope.launch { handleIncomingStream(peerId, bi) }
        }
    }

    private suspend fun handleIncomingStream(peerId: String, bi: BiStream) {
        try {
            val recv = bi.recv()
            val send = bi.send()
            val bytes = recv.readToEnd(MAX_DROP_BYTES)
            if (bytes.isEmpty()) return
            DataInputStream(ByteArrayInputStream(bytes)).use { d ->
                val type = d.readByte()
                when (type) {
                    WireEnvelope.TEXT_MSG, WireEnvelope.GROUP_TEXT_MSG -> {
                        val groupId = if (type == WireEnvelope.GROUP_TEXT_MSG) {
                            val gl = d.readUnsignedByte()
                            ByteArray(gl).also { d.readFully(it) }.toString(StandardCharsets.UTF_8)
                        } else null
                        val idLen = d.readUnsignedByte()
                        val idBuf = ByteArray(idLen)
                        d.readFully(idBuf)
                        val createdAtMs = d.readLong()
                        val bodyLen = d.readUnsignedShort()
                        if (bodyLen > 4096) return
                        val bodyBuf = ByteArray(bodyLen)
                        d.readFully(bodyBuf)
                        val msgId = String(idBuf, StandardCharsets.UTF_8)
                        val body = String(bodyBuf, StandardCharsets.UTF_8)
                        val total = rxText.incrementAndGet()
                        Log.i(TAG, "rx_text count=$total peer=${peerId.take(8)} grp=${groupId?.take(6) ?: "1:1"} len=$bodyLen")
                        syncCounters()
                        _incomingTextMessages.tryEmit(IncomingTextMessage(peerId, msgId, body, createdAtMs, groupId))
                        send.writeAll(byteArrayOf(WireEnvelope.ACK_OK))
                        send.finish()
                    }
                    WireEnvelope.VOICE_DROP, WireEnvelope.GROUP_VOICE_DROP -> {
                        var groupId: String? = null
                        var groupName: String? = null
                        if (type == WireEnvelope.GROUP_VOICE_DROP) {
                            val gl = d.readUnsignedByte()
                            groupId = ByteArray(gl).also { d.readFully(it) }.toString(StandardCharsets.UTF_8)
                            val gn = d.readUnsignedByte()
                            groupName = ByteArray(gn).also { d.readFully(it) }.toString(StandardCharsets.UTF_8)
                        }
                        val idLen = d.readUnsignedByte()
                        val idBuf = ByteArray(idLen)
                        d.readFully(idBuf)
                        val dropId = String(idBuf, StandardCharsets.UTF_8)
                        val codec = d.readByte()
                        val durationMs = d.readLong()
                        val count = d.readInt()
                        if (count !in 1..20_000) return
                        val frames = ArrayList<ByteArray>(count)
                        repeat(count) {
                            val len = d.readUnsignedShort()
                            val f = ByteArray(len)
                            d.readFully(f)
                            frames.add(f)
                        }
                        _incomingVoiceDrops.tryEmit(IncomingVoiceDrop(peerId, dropId, codec, durationMs, frames, groupId, groupName))
                        send.writeAll(byteArrayOf(WireEnvelope.ACK_OK))
                        send.finish()
                    }
                    WireEnvelope.VOUCH,
                    WireEnvelope.VOUCH_ACCEPT,
                    WireEnvelope.GROUP_MEMBER_ADD,
                    WireEnvelope.GROUP_ROSTER_UPDATE,
                    WireEnvelope.PAIR_ACK,
                    WireEnvelope.PAIR_ACTIVE -> {
                        val jsonLen = d.readInt()
                        if (jsonLen !in 1..65_536) return
                        val jsonBuf = ByteArray(jsonLen)
                        d.readFully(jsonBuf)
                        val json = String(jsonBuf, StandardCharsets.UTF_8)
                        _incomingControlEnvelopes.tryEmit(IncomingControlEnvelope(peerId, type, json))
                        send.writeAll(byteArrayOf(WireEnvelope.ACK_OK))
                        send.finish()
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun publishFromPaths(peerId: String, paths: List<PathSnapshot>, fallbackRttMs: Int) {
        val selected = paths.firstOrNull { it.isSelected } ?: paths.firstOrNull()
        val prevState = _peerStates.value[peerId]?.state
        if (selected == null) {
            if (prevState != TransportState.ENCRYPTED_RELAY) {
                Log.i(TAG, "peer_path_relay peer=${peerId.take(8)} addr=relay")
            }
            publishPeerState(peerId, TransportState.ENCRYPTED_RELAY, "Encrypted Relay", null, fallbackRttMs)
            return
        }
        val state = if (selected.isRelay) TransportState.ENCRYPTED_RELAY else TransportState.DIRECT_P2P
        val label = when {
            selected.isRelay -> "Encrypted Relay"
            selected.remoteAddr.contains('[') -> "Direct P2P (IPv6)"
            else -> "Direct P2P"
        }
        val rtt = selected.rttMs.toInt().takeIf { it > 0 } ?: fallbackRttMs
        if (state != prevState) {
            val event = if (state == TransportState.DIRECT_P2P) "peer_path_direct" else "peer_path_relay"
            Log.i(TAG, "$event peer=${peerId.take(8)} addr=${selected.remoteAddr} rttMs=$rtt")
        }
        publishPeerState(peerId, state, label, selected.remoteAddr, rtt)
        if (!selected.isRelay && selected.remoteAddr.isNotBlank()) {
            peerRepo.updateEndpoints(
                peerId = peerId,
                ipv4 = selected.remoteAddr.takeIf { !it.contains('[') },
                ipv6 = selected.remoteAddr.takeIf { it.contains('[') }
            )
        }
    }

    private fun updateNetworkFromEndpoint(ep: Endpoint) {
        try {
            publishAddr(ep.addr(), ep)
            val statuses = ep.homeRelayStatus()
            val connected = statuses.firstOrNull { it.isConnected }
            val first = statuses.firstOrNull()
            if (connected != null) {
                Log.i(TAG, "home_relay_selected url=${connected.url} connected=true")
            }
            _networkSnapshot.update { prev ->
                prev.copy(
                    relayUrl = connected?.url ?: first?.url ?: prev.relayUrl,
                    relayConnected = connected != null,
                    relayLastError = if (connected != null) null else first?.lastError,
                    lastUpdatedMs = System.currentTimeMillis()
                )
            }
        } catch (_: Exception) {
        }
    }

    private fun publishAddr(addr: EndpointAddr, ep: Endpoint) {
        val direct = addr.directAddresses()
        val sockets = try { ep.boundSockets() } catch (_: Exception) { emptyList() }
        val ipv4 = direct.firstOrNull { !it.contains('[') && !it.startsWith("192.168.") && !it.startsWith("10.") && !it.startsWith("172.") }
        val lan = direct.firstOrNull { it.startsWith("192.168.") || it.startsWith("10.") || it.startsWith("172.") }
        val ipv6 = direct.firstOrNull { it.contains('[') }
        _networkSnapshot.update { prev ->
            prev.copy(
                boundSockets = sockets.ifEmpty { prev.boundSockets },
                publicIpv4Endpoint = ipv4 ?: prev.publicIpv4Endpoint,
                publicIpv6Endpoint = ipv6 ?: prev.publicIpv6Endpoint,
                lanEndpoint = lan ?: prev.lanEndpoint,
                relayUrl = addr.relayUrl() ?: prev.relayUrl,
                discoveryLookups = discoveryLookups.get(),
                connectedPeers = _peerStates.value.count { it.value.state != TransportState.OFFLINE_VOICE_DROP },
                lastUpdatedMs = System.currentTimeMillis()
            )
        }
    }

    private fun syncCounters() {
        _networkSnapshot.update { prev ->
            prev.copy(
                discoveryLookups = discoveryLookups.get(),
                connectedPeers = _peerStates.value.count { it.value.state != TransportState.OFFLINE_VOICE_DROP },
                txFrames = txFrames.get(),
                rxFrames = rxFrames.get(),
                txText = txText.get(),
                rxText = rxText.get(),
                queueFlushed = queueFlushed.get(),
                lastUpdatedMs = System.currentTimeMillis()
            )
        }
    }

    private fun publishPeerState(
        peerId: String,
        state: TransportState,
        pathLabel: String,
        endpointAddr: String?,
        rttMs: Int
    ) {
        _peerStates.update { current ->
            val updated = current + (peerId to PeerConnectionInfo(
                peerId = peerId,
                state = state,
                activePathLabel = pathLabel,
                activeEndpoint = endpointAddr,
                rttMs = rttMs,
                lastPacketMs = System.currentTimeMillis()
            ))
            _connectionState.update {
                when {
                    updated.values.any { it.state == TransportState.DIRECT_P2P } -> TransportState.DIRECT_P2P
                    updated.values.any { it.state == TransportState.ENCRYPTED_RELAY } -> TransportState.ENCRYPTED_RELAY
                    else -> TransportState.OFFLINE_VOICE_DROP
                }
            }
            updated
        }
        syncCounters()
    }

    private fun normalizeRelayUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) trimmed else "https://$trimmed"
    }

    companion object {
        private const val TAG = "Klick"
        val ALPN: ByteArray = "klick/iroh/2".toByteArray(StandardCharsets.UTF_8)
        private val MAX_DROP_BYTES: UInt = 4_194_304u
        private const val FLOOR_LEASE_MS = 12_000L
    }
}
