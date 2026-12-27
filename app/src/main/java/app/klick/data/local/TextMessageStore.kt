package app.klick.data.local

import app.klick.crypto.ChaCha20Poly1305
import app.klick.crypto.CryptoPrimitives
import app.klick.crypto.KeystoreManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * Encrypted short-text message store supporting both 1:1 and group channels,
 * read/unread state, and per-member delivery tracking (`3/4 delivered`).
 */
class TextMessageStore(
    private val keystore: KeystoreManager,
    private val db: VoiceDropDatabase
) {
    suspend fun saveMessage(
        peerId: String,
        peerCallsign: String,
        body: String,
        direction: String,
        status: String,
        id: String = UUID.randomUUID().toString(),
        createdAtMs: Long = System.currentTimeMillis(),
        isRead: Boolean = direction == TextMessageItem.DIRECTION_OUTGOING,
        groupId: String? = null,
        deliveredCount: Int = 0,
        totalRecipients: Int = 0
    ): TextMessageItem? = withContext(Dispatchers.IO) {
        val clean = body.trim().take(1000)
        if (clean.isEmpty()) return@withContext null
        val expiresAt = createdAtMs + TextMessageItem.TTL_MS
        val ephemeralKey = CryptoPrimitives.randomBytes(ChaCha20Poly1305.KEY_SIZE)
        val nonce = CryptoPrimitives.randomBytes(ChaCha20Poly1305.NONCE_SIZE)
        val aad = "$id|$peerId|$createdAtMs|$direction".toByteArray(StandardCharsets.UTF_8)
        val plain = clean.toByteArray(StandardCharsets.UTF_8)
        return@withContext try {
            val ct = ChaCha20Poly1305.seal(ephemeralKey, nonce, plain, aad)
            val wrappedKey = keystore.wrapKey(ephemeralKey, id.toByteArray(StandardCharsets.UTF_8))
            val row = TextMessageRow(
                id = id,
                peerId = peerId,
                peerCallsign = peerCallsign.ifBlank { "Friend" }.take(48),
                direction = direction,
                createdAtEpochMs = createdAtMs,
                expiresAtEpochMs = expiresAt,
                status = status,
                wrappedKey = wrappedKey,
                nonce = nonce,
                ciphertext = ct,
                isRead = isRead,
                groupId = groupId,
                deliveredCount = deliveredCount,
                totalRecipients = totalRecipients
            )
            if (db.insertTextRow(row)) {
                TextMessageItem(id, peerId, row.peerCallsign, clean, direction, createdAtMs, expiresAt, status, isRead, groupId, deliveredCount, totalRecipients)
            } else null
        } catch (e: Exception) {
            android.util.Log.e("Klick", "save_text_failed err=${e.javaClass.simpleName}: ${e.message}", e)
            null
        } finally {
            CryptoPrimitives.wipe(ephemeralKey)
            CryptoPrimitives.wipe(plain)
        }
    }

    suspend fun listForPeer(peerId: String): List<TextMessageItem> = withContext(Dispatchers.IO) {
        db.deleteExpiredTexts(System.currentTimeMillis())
        db.queryTextForPeer(peerId).mapNotNull(::decryptRow)
    }

    suspend fun listForGroup(groupId: String): List<TextMessageItem> = withContext(Dispatchers.IO) {
        db.deleteExpiredTexts(System.currentTimeMillis())
        db.queryTextForGroup(groupId).mapNotNull(::decryptRow)
    }

    suspend fun pendingOutgoingForPeer(peerId: String): List<TextMessageItem> = withContext(Dispatchers.IO) {
        db.deleteExpiredTexts(System.currentTimeMillis())
        db.queryPendingTextsForPeer(peerId, System.currentTimeMillis()).mapNotNull(::decryptRow)
    }

    suspend fun pendingGroupTextsForMember(memberId: String): List<TextMessageItem> = withContext(Dispatchers.IO) {
        db.deleteExpiredTexts(System.currentTimeMillis())
        db.queryPendingGroupTextsForMember(memberId, System.currentTimeMillis()).mapNotNull(::decryptRow)
    }

    suspend fun updateStatus(id: String, status: String): Boolean = withContext(Dispatchers.IO) {
        db.updateTextStatus(id, status) > 0
    }

    suspend fun recordMemberDelivery(messageId: String, groupId: String, memberPeerId: String, status: String) =
        withContext(Dispatchers.IO) {
            db.upsertDelivery(messageId, groupId, memberPeerId, status)
            val (sent, total) = db.deliveryCounts(messageId)
            val overall = when {
                sent >= total && total > 0 -> TextMessageItem.STATUS_SENT
                sent > 0 -> TextMessageItem.STATUS_SENDING
                else -> status
            }
            db.updateTextDeliveryCounts(messageId, sent, total, overall)
        }

    suspend fun markChannelRead(peerId: String?, groupId: String?) = withContext(Dispatchers.IO) {
        db.markTextsReadForChannel(peerId, groupId)
    }

    suspend fun purgeAll() = withContext(Dispatchers.IO) {
        db.deleteAllTexts()
        Unit
    }

    private fun decryptRow(row: TextMessageRow): TextMessageItem? {
        val rawKey = keystore.unwrapKey(row.wrappedKey, row.id.toByteArray(StandardCharsets.UTF_8))
            ?: return null
        return try {
            val aad = "${row.id}|${row.peerId}|${row.createdAtEpochMs}|${row.direction}"
                .toByteArray(StandardCharsets.UTF_8)
            val plain = ChaCha20Poly1305.open(rawKey, row.nonce, row.ciphertext, aad) ?: return null
            TextMessageItem(
                id = row.id,
                peerId = row.peerId,
                peerCallsign = row.peerCallsign,
                body = String(plain, StandardCharsets.UTF_8),
                direction = row.direction,
                createdAtEpochMs = row.createdAtEpochMs,
                expiresAtEpochMs = row.expiresAtEpochMs,
                status = row.status,
                isRead = row.isRead,
                groupId = row.groupId,
                deliveredCount = row.deliveredCount,
                totalRecipients = row.totalRecipients
            )
        } catch (e: Exception) {
            android.util.Log.e("Klick", "open_text_failed err=${e.javaClass.simpleName}: ${e.message}", e)
            null
        } finally {
            CryptoPrimitives.wipe(rawKey)
        }
    }
}
