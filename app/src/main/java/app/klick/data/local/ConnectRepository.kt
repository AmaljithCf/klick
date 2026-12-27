package app.klick.data.local

import app.klick.crypto.KlickConnectProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Repository backing Klick's timed, signed, single-use URL-to-connect pairing flow.
 * Enforces nonce replay caching, atomic single-use invite locking on the first valid `PAIR_ACK`,
 * and expiry-aware offline queuing of `PAIR_ACK` / `PAIR_ACTIVE`.
 */
class ConnectRepository(private val db: VoiceDropDatabase) {
    private val _outboundInvites = MutableStateFlow<List<ConnectInviteItem>>(emptyList())
    val outboundInvites: StateFlow<List<ConnectInviteItem>> = _outboundInvites.asStateFlow()

    private val _pendingMutual = MutableStateFlow<List<PendingMutualItem>>(emptyList())
    val pendingMutual: StateFlow<List<PendingMutualItem>> = _pendingMutual.asStateFlow()

    init {
        reloadSync()
    }

    private fun reloadSync() {
        val nowSec = System.currentTimeMillis() / 1000L
        db.pruneExpiredConnectNonces(nowSec)
        val out = db.queryConnectInvites().map { item ->
            if (item.state == ConnectInviteItem.STATE_INVITE_PENDING && nowSec >= item.expSec) {
                db.updateConnectInviteState(item.nonce, ConnectInviteItem.STATE_EXPIRED)
                item.copy(state = ConnectInviteItem.STATE_EXPIRED)
            } else item
        }
        val inc = db.queryPendingMutual().map { item ->
            if (item.state == PendingMutualItem.STATE_PENDING_MUTUAL && nowSec >= item.expSec) {
                db.updatePendingMutualState(item.nonce, PendingMutualItem.STATE_EXPIRED)
                item.copy(state = PendingMutualItem.STATE_EXPIRED)
            } else item
        }
        _outboundInvites.update { out }
        _pendingMutual.update { inc }
    }

    suspend fun refresh() = withContext(Dispatchers.IO) { reloadSync() }

    suspend fun saveOutboundInvite(payload: KlickConnectProtocol.KlickConnectPayload): ConnectInviteItem =
        withContext(Dispatchers.IO) {
            val secretCode = payload.toSecretCode()
            val item = ConnectInviteItem(
                nonce = payload.nonce,
                urlHttps = secretCode,
                urlScheme = secretCode,
                callsign = payload.cs,
                iatSec = payload.iat,
                expSec = payload.exp,
                relayUrl = payload.relay,
                state = ConnectInviteItem.STATE_INVITE_PENDING,
                createdAtMs = System.currentTimeMillis()
            )
            db.upsertConnectInvite(item)
            reloadSync()
            item
        }

    fun isNonceUsedSync(nonce: String): Boolean = db.hasConnectNonce(nonce)

    suspend fun acceptIncomingInvite(
        payload: KlickConnectProtocol.KlickConnectPayload,
        collisionConfirmed: Boolean
    ): PendingMutualItem? = withContext(Dispatchers.IO) {
        if (!db.recordConnectNonce(payload.nonce, payload.id, payload.exp)) {
            return@withContext null // replay rejected!
        }
        val item = PendingMutualItem(
            nonce = payload.nonce,
            senderId = payload.id,
            senderCs = payload.cs,
            senderShortHash = payload.shortKeyHash,
            senderX25519B64 = null,
            relayUrl = payload.relay,
            iatSec = payload.iat,
            expSec = payload.exp,
            state = PendingMutualItem.STATE_PENDING_MUTUAL,
            createdAtMs = System.currentTimeMillis(),
            collisionConfirmed = collisionConfirmed
        )
        db.upsertPendingMutual(item)
        reloadSync()
        item
    }

    /** Atomically locks outbound invite on first valid `PAIR_ACK`; rejects any subsequent racers. */
    suspend fun lockInviteOnFirstAck(ack: KlickConnectProtocol.PairAckPayload): Boolean =
        withContext(Dispatchers.IO) {
            val locked = db.lockConnectInviteOnFirstAck(
                nonce = ack.nonce,
                receiverId = ack.receiverId,
                receiverCs = ack.receiverCs,
                receiverShortHash = ack.receiverShortHash,
                receiverX25519B64 = ack.receiverX25519B64,
                ackJson = ack.toJson()
            )
            reloadSync()
            locked
        }

    suspend fun findOutboundByNonce(nonce: String): ConnectInviteItem? = withContext(Dispatchers.IO) {
        db.queryConnectInviteByNonce(nonce)
    }

    suspend fun findPendingMutualByNonce(nonce: String): PendingMutualItem? = withContext(Dispatchers.IO) {
        db.queryPendingMutual().firstOrNull { it.nonce == nonce }
    }

    suspend fun updateOutboundState(nonce: String, state: String) = withContext(Dispatchers.IO) {
        db.updateConnectInviteState(nonce, state)
        reloadSync()
    }

    suspend fun updatePendingMutualState(nonce: String, state: String, senderX25519B64: String? = null) =
        withContext(Dispatchers.IO) {
            db.updatePendingMutualState(nonce, state, senderX25519B64)
            reloadSync()
        }

    suspend fun enqueuePairEnvelopeUntilExp(
        recipientPeerIdHex: String,
        envelopeType: Byte,
        payloadJson: String,
        expSec: Long
    ) = withContext(Dispatchers.IO) {
        val item = OutboundQueueItem(
            queueId = UUID.randomUUID().toString(),
            recipientPeerId = recipientPeerIdHex,
            envelopeType = envelopeType,
            payloadJson = payloadJson,
            status = OutboundQueueItem.STATUS_QUEUED,
            createdAtMs = System.currentTimeMillis(),
            expiresAtMs = (expSec + KlickConnectProtocol.PAIR_GRACE_SEC) * 1000L
        )
        db.enqueueOutbound(item)
    }

    suspend fun pendingPairEnvelopes(): List<OutboundQueueItem> = withContext(Dispatchers.IO) {
        val nowMs = System.currentTimeMillis()
        db.queryPendingOutboundAllPair(nowMs)
    }

    suspend fun markOutboundEnvelopeStatus(queueId: String, status: String) = withContext(Dispatchers.IO) {
        db.updateOutboundStatus(queueId, status)
    }
}
