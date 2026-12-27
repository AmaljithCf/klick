package app.klick.data.local

import app.klick.crypto.CryptoPrimitives

enum class TransportState {
    DIRECT_P2P,
    ENCRYPTED_RELAY,
    OFFLINE_VOICE_DROP
}

enum class HeartbeatMode(val label: String) {
    ACTIVE_15S("Active"),
    DOZE_ADAPTIVE("Power saver")
}

data class PairedPeer(
    val peerId: String,
    val callsign: String,
    val ed25519PublicKey: ByteArray,
    val x25519PublicKey: ByteArray,
    val sharedSecret: ByteArray,
    val isBlocked: Boolean = false,
    val pairedAtMs: Long = System.currentTimeMillis(),
    val lastKnownEndpoint: String? = null,
    val lastKnownIpv6Endpoint: String? = null,
    val lastKnownLanEndpoint: String? = null,
    val mldsa44PublicKey: ByteArray? = null,
    val lastSeenEpochSec: Long = 0L
) {
    val ed25519FingerprintFormatted: String
        get() = CryptoPrimitives.toFingerprintColonHex(CryptoPrimitives.sha256(ed25519PublicKey))

    val shortFingerprint: String
        get() = CryptoPrimitives.toHexLower(CryptoPrimitives.sha256(ed25519PublicKey)).take(12).uppercase().chunked(4).joinToString("-")

    val x25519FingerprintFormatted: String
        get() = CryptoPrimitives.toFingerprintColonHex(CryptoPrimitives.sha256(x25519PublicKey))

    val hasPostQuantumKey: Boolean
        get() = mldsa44PublicKey?.size == 1312

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PairedPeer) return false
        return peerId == other.peerId &&
            callsign == other.callsign &&
            ed25519PublicKey.contentEquals(other.ed25519PublicKey) &&
            x25519PublicKey.contentEquals(other.x25519PublicKey) &&
            sharedSecret.contentEquals(other.sharedSecret) &&
            isBlocked == other.isBlocked &&
            pairedAtMs == other.pairedAtMs &&
            lastKnownEndpoint == other.lastKnownEndpoint &&
            lastKnownIpv6Endpoint == other.lastKnownIpv6Endpoint &&
            lastKnownLanEndpoint == other.lastKnownLanEndpoint &&
            (mldsa44PublicKey?.contentEquals(other.mldsa44PublicKey) ?: (other.mldsa44PublicKey == null)) &&
            lastSeenEpochSec == other.lastSeenEpochSec
    }

    override fun hashCode(): Int {
        var r = peerId.hashCode()
        r = 31 * r + callsign.hashCode()
        r = 31 * r + ed25519PublicKey.contentHashCode()
        r = 31 * r + isBlocked.hashCode()
        return r
    }
}

data class VoiceDropItem(
    val id: String,
    val peerId: String,
    val peerCallsign: String,
    val durationMs: Long,
    val createdAtEpochMs: Long,
    val expiresAtEpochMs: Long,
    val isFlushed: Boolean = false,
    val direction: String = DIRECTION_OUTGOING,
    val codec: Byte = CODEC_OPUS,
    val fileName: String = "",
    val status: String = if (isFlushed) STATUS_SENT else STATUS_QUEUED,
    val isRead: Boolean = direction == DIRECTION_OUTGOING,
    val groupId: String? = null,
    val groupName: String? = null,
    val deliveredCount: Int = 0,
    val totalRecipients: Int = 0
) {
    val ageLabel: String
        get() {
            val diff = (System.currentTimeMillis() - createdAtEpochMs).coerceAtLeast(0L)
            val mins = diff / 60_000L
            return when {
                mins < 1 -> "Just now"
                mins < 60 -> "$mins min ago"
                mins < 1440 -> "${mins / 60} hr ago"
                else -> "${mins / 1440}d ago"
            }
        }

    companion object {
        const val DIRECTION_OUTGOING = "OUTGOING"
        const val DIRECTION_INCOMING = "INCOMING"
        const val STATUS_QUEUED = "QUEUED"
        const val STATUS_SENDING = "SENDING"
        const val STATUS_SENT = "SENT"
        const val STATUS_FAILED = "FAILED"
        const val STATUS_RECEIVED = "RECEIVED"
        const val CODEC_OPUS: Byte = 1
        const val CODEC_ADPCM: Byte = 2
        const val CODEC_WAV_LEGACY: Byte = 3
        const val TTL_MS = 7L * 24 * 60 * 60 * 1000L
    }
}

data class TextMessageItem(
    val id: String,
    val peerId: String,
    val peerCallsign: String,
    val body: String,
    val direction: String,
    val createdAtEpochMs: Long,
    val expiresAtEpochMs: Long,
    val status: String,
    val isRead: Boolean = direction == DIRECTION_OUTGOING,
    val groupId: String? = null,
    val deliveredCount: Int = 0,
    val totalRecipients: Int = 0
) {
    companion object {
        const val DIRECTION_OUTGOING = "OUTGOING"
        const val DIRECTION_INCOMING = "INCOMING"
        const val STATUS_QUEUED = "QUEUED"
        const val STATUS_SENDING = "SENDING"
        const val STATUS_SENT = "SENT"
        const val STATUS_FAILED = "FAILED"
        const val STATUS_RECEIVED = "RECEIVED"
        const val TTL_MS = 7L * 24 * 60 * 60 * 1000L
    }
}

// ---- Groups, Roster Sync & Contact Vouching ----

data class GroupMemberItem(
    val groupId: String,
    val memberEndpointId: String,
    val callsign: String,
    val syncState: String,
    val isPinned: Boolean,
    val isAdmin: Boolean,
    val addedAtMs: Long
) {
    companion object {
        const val SYNC_SYNCED = "SYNCED"
        const val SYNC_QUEUED = "QUEUED"
        const val SYNC_PENDING_ACCEPT = "PENDING_ACCEPT"
    }
}

data class GroupInfoItem(
    val groupId: String,
    val name: String,
    val createdAtMs: Long,
    val createdByEndpointId: String,
    val isPendingAccept: Boolean,
    val members: List<GroupMemberItem> = emptyList()
)

data class VouchRecordItem(
    val vouchId: String,
    val voucherEndpointId: String,
    val voucherCallsign: String,
    val subjectEndpointId: String,
    val subjectEd25519PubB64: String,
    val subjectX25519PubB64: String,
    val subjectCallsign: String,
    val relayHint: String?,
    val issuedAtMs: Long,
    val expiresAtMs: Long,
    val signatureB64: String,
    val direction: String, // INCOMING | OUTGOING
    val status: String,    // PENDING | ACCEPTED | REJECTED
    val localAccepted: Boolean,
    val remoteAccepted: Boolean,
    val subjectMldsa44PubB64: String = "",
    val voucherMldsa44PubB64: String = "",
    val mldsa44SigB64: String = ""
) {
    val shortSasFingerprint: String
        get() {
            val raw = try { android.util.Base64.decode(subjectEd25519PubB64, android.util.Base64.NO_WRAP) } catch (_: Exception) { ByteArray(0) }
            if (raw.isEmpty()) return subjectEndpointId.take(12).uppercase()
            return CryptoPrimitives.toHexLower(CryptoPrimitives.sha256(raw)).take(12).uppercase().chunked(4).joinToString("-")
        }

    companion object {
        const val DIRECTION_INCOMING = "INCOMING"
        const val DIRECTION_OUTGOING = "OUTGOING"
        const val STATUS_PENDING = "PENDING"
        const val STATUS_ACCEPTED = "ACCEPTED"
        const val STATUS_REJECTED = "REJECTED"
    }
}

data class OutboundQueueItem(
    val queueId: String,
    val recipientPeerId: String,
    val envelopeType: Byte,
    val payloadJson: String,
    val status: String,
    val createdAtMs: Long,
    val expiresAtMs: Long
) {
    companion object {
        const val STATUS_QUEUED = "QUEUED"
        const val STATUS_SENDING = "SENDING"
        const val STATUS_SENT = "SENT"
        const val STATUS_FAILED = "FAILED"
    }
}

data class FloorState(
    val groupId: String,
    val speakerPeerId: String,
    val speakerCallsign: String,
    val grantedAtMs: Long,
    val expiresAtMs: Long
)

data class PairingSession(
    val peerCallsign: String,
    val sasEmojis: List<String>,
    val sasNumeric: String,
    val peerId: String = "",
    val isVerified: Boolean = false
)

// ---- Timed, Signed URL-to-Connect Flow ----

data class ConnectInviteItem(
    val nonce: String,
    val urlHttps: String,
    val urlScheme: String,
    val callsign: String,
    val iatSec: Long,
    val expSec: Long,
    val relayUrl: String,
    val state: String, // INVITE_PENDING | LOCKED_ACK_RECEIVED | CONFIRMED | REJECTED | EXPIRED
    val lockedReceiverId: String? = null,
    val lockedReceiverCs: String? = null,
    val lockedReceiverShortHash: String? = null,
    val lockedReceiverX25519B64: String? = null,
    val lockedAckJson: String? = null,
    val createdAtMs: Long = System.currentTimeMillis()
) {
    companion object {
        const val STATE_INVITE_PENDING = "INVITE_PENDING"
        const val STATE_LOCKED_ACK_RECEIVED = "LOCKED_ACK_RECEIVED"
        const val STATE_CONFIRMED = "CONFIRMED"
        const val STATE_REJECTED = "REJECTED"
        const val STATE_EXPIRED = "EXPIRED"
    }
}

data class PendingMutualItem(
    val nonce: String,
    val senderId: String,
    val senderCs: String,
    val senderShortHash: String,
    val senderX25519B64: String? = null,
    val relayUrl: String,
    val iatSec: Long,
    val expSec: Long,
    val state: String, // PENDING_MUTUAL | CONFIRMED | REJECTED | EXPIRED
    val createdAtMs: Long = System.currentTimeMillis(),
    val collisionConfirmed: Boolean = false
) {
    companion object {
        const val STATE_PENDING_MUTUAL = "PENDING_MUTUAL"
        const val STATE_CONFIRMED = "CONFIRMED"
        const val STATE_REJECTED = "REJECTED"
        const val STATE_EXPIRED = "EXPIRED"
    }
}
