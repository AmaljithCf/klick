package app.klick.data.local

import android.content.Context
import app.klick.crypto.ChaCha20Poly1305
import app.klick.crypto.CryptoPrimitives
import app.klick.crypto.KeystoreManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.UUID

data class DecodedVoiceDrop(
    val item: VoiceDropItem,
    val codec: Byte,
    val sampleRateHz: Int,
    val frames: List<ByteArray>
)

/**
 * Encrypted offline & history voice drop store (ALWAYS saves incoming & outgoing):
 *  - Per-message random 32-byte ephemeral ChaCha20-Poly1305 key wrapped by Tink AES256-GCM.
 *  - Full metadata encrypted inside SQLCipher 4.22.0.
 *  - Read/unread tracking + group delivery counts (`3/4 delivered`).
 *  - 7-day automatic expiry TTL enforced on reads and daily WorkManager purges.
 */
class VoiceDropStore(
    context: Context,
    private val keystore: KeystoreManager,
    val db: VoiceDropDatabase = VoiceDropDatabase.getInstance(context, keystore)
) {
    private val dir = File(context.applicationContext.filesDir, "voice_drops_v2").apply { mkdirs() }

    suspend fun saveFrames(
        peerId: String,
        peerCallsign: String,
        codec: Byte,
        sampleRateHz: Int,
        frames: List<ByteArray>,
        durationMs: Long,
        direction: String = VoiceDropItem.DIRECTION_OUTGOING,
        initialStatus: String = if (direction == VoiceDropItem.DIRECTION_INCOMING) VoiceDropItem.STATUS_RECEIVED else VoiceDropItem.STATUS_QUEUED,
        createdAtMs: Long = System.currentTimeMillis(),
        id: String = UUID.randomUUID().toString(),
        isRead: Boolean = direction == VoiceDropItem.DIRECTION_OUTGOING,
        groupId: String? = null,
        groupName: String? = null,
        deliveredCount: Int = 0,
        totalRecipients: Int = 0
    ): VoiceDropItem? = withContext(Dispatchers.IO) {
        if (frames.isEmpty()) return@withContext null
        val fileName = "$id.btvd"
        val file = File(dir, fileName)
        val expiresAt = createdAtMs + VoiceDropItem.TTL_MS

        val container = serializeFrames(codec, sampleRateHz, frames)
        val ephemeralKey = CryptoPrimitives.randomBytes(ChaCha20Poly1305.KEY_SIZE)
        val nonce = CryptoPrimitives.randomBytes(ChaCha20Poly1305.NONCE_SIZE)
        val aad = "$id|$peerId|$createdAtMs|$direction".toByteArray(StandardCharsets.UTF_8)

        return@withContext try {
            val sealed = ChaCha20Poly1305.seal(ephemeralKey, nonce, container, aad)
            val wrappedKey = keystore.wrapKey(ephemeralKey, id.toByteArray(StandardCharsets.UTF_8))
            file.writeBytes(sealed)
            val row = VoiceDropRow(
                id = id,
                peerId = peerId,
                peerCallsign = peerCallsign.ifBlank { "Friend" }.take(48),
                durationMs = durationMs.coerceAtLeast(20L),
                createdAtEpochMs = createdAtMs,
                expiresAtEpochMs = expiresAt,
                isFlushed = initialStatus == VoiceDropItem.STATUS_SENT || initialStatus == VoiceDropItem.STATUS_RECEIVED,
                direction = direction,
                codec = codec,
                fileName = fileName,
                wrappedKey = wrappedKey,
                nonce = nonce,
                status = initialStatus,
                isRead = isRead,
                groupId = groupId,
                groupName = groupName,
                deliveredCount = deliveredCount,
                totalRecipients = totalRecipients
            )
            if (db.insertRow(row)) row.toItem() else { file.delete(); null }
        } catch (e: Exception) {
            android.util.Log.e("Klick", "save_drop_failed err=${e.javaClass.simpleName}: ${e.message}", e)
            file.delete()
            null
        } finally {
            CryptoPrimitives.wipe(ephemeralKey)
            CryptoPrimitives.wipe(container)
        }
    }

    suspend fun listAll(): List<VoiceDropItem> = withContext(Dispatchers.IO) {
        purgeExpiredInternal()
        db.queryAll().map { it.toItem() }
    }

    suspend fun pendingOutgoingForPeer(peerId: String): List<VoiceDropItem> = withContext(Dispatchers.IO) {
        purgeExpiredInternal()
        db.queryPendingOutgoing(peerId, System.currentTimeMillis()).map { it.toItem() }
    }

    suspend fun pendingGroupDropsForMember(memberId: String): List<VoiceDropItem> = withContext(Dispatchers.IO) {
        purgeExpiredInternal()
        db.queryPendingGroupDropsForMember(memberId, System.currentTimeMillis()).map { it.toItem() }
    }

    suspend fun openDrop(id: String): DecodedVoiceDrop? = withContext(Dispatchers.IO) {
        val row = db.queryById(id) ?: return@withContext null
        if (row.expiresAtEpochMs <= System.currentTimeMillis()) {
            File(dir, row.fileName).delete()
            db.deleteById(id)
            return@withContext null
        }
        val file = File(dir, row.fileName)
        if (!file.exists()) return@withContext null

        val rawKey = keystore.unwrapKey(row.wrappedKey, row.id.toByteArray(StandardCharsets.UTF_8))
            ?: return@withContext null
        return@withContext try {
            val aad = "${row.id}|${row.peerId}|${row.createdAtEpochMs}|${row.direction}"
                .toByteArray(StandardCharsets.UTF_8)
            val sealed = file.readBytes()
            val plain = ChaCha20Poly1305.open(rawKey, row.nonce, sealed, aad) ?: return@withContext null
            val parsed = deserializeFrames(plain) ?: return@withContext null
            DecodedVoiceDrop(row.toItem(), parsed.first, parsed.second, parsed.third)
        } catch (_: Exception) {
            null
        } finally {
            CryptoPrimitives.wipe(rawKey)
        }
    }

    suspend fun updateStatus(id: String, status: String): Boolean = withContext(Dispatchers.IO) {
        db.updateVoiceStatus(id, status) > 0
    }

    suspend fun recordMemberDelivery(dropId: String, groupId: String, memberPeerId: String, status: String) =
        withContext(Dispatchers.IO) {
            db.upsertDelivery(dropId, groupId, memberPeerId, status)
            val (sent, total) = db.deliveryCounts(dropId)
            val overall = when {
                sent >= total && total > 0 -> VoiceDropItem.STATUS_SENT
                sent > 0 -> VoiceDropItem.STATUS_SENDING
                else -> status
            }
            db.updateVoiceDeliveryCounts(dropId, sent, total, overall)
        }

    suspend fun markRead(id: String) = withContext(Dispatchers.IO) {
        db.markVoiceRead(id)
    }

    suspend fun markFlushed(id: String): Boolean = updateStatus(id, VoiceDropItem.STATUS_SENT)

    suspend fun deleteDrop(id: String) = withContext(Dispatchers.IO) {
        db.queryById(id)?.let { File(dir, it.fileName).delete() }
        db.deleteById(id)
        Unit
    }

    suspend fun purgeExpired(): Int = withContext(Dispatchers.IO) {
        val n = purgeExpiredInternal()
        n + db.deleteExpiredTexts(System.currentTimeMillis())
    }

    suspend fun purgeAll() = withContext(Dispatchers.IO) {
        dir.listFiles()?.forEach { it.delete() }
        db.deleteAll()
        db.deleteAllTexts()
        Unit
    }

    private fun purgeExpiredInternal(): Int {
        val now = System.currentTimeMillis()
        val expired = db.queryExpired(now)
        for (row in expired) {
            File(dir, row.fileName).delete()
            db.deleteById(row.id)
        }
        return expired.size
    }

    private fun serializeFrames(codec: Byte, sampleRateHz: Int, frames: List<ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { d ->
            d.writeInt(CONTAINER_MAGIC)
            d.writeByte(codec.toInt())
            d.writeInt(sampleRateHz)
            d.writeInt(frames.size)
            for (f in frames) {
                d.writeInt(f.size)
                d.write(f)
            }
        }
        return out.toByteArray()
    }

    private fun deserializeFrames(bytes: ByteArray): Triple<Byte, Int, List<ByteArray>>? = try {
        DataInputStream(ByteArrayInputStream(bytes)).use { d ->
            if (d.readInt() != CONTAINER_MAGIC) return null
            val codec = d.readByte()
            val sampleRate = d.readInt()
            val count = d.readInt()
            if (count < 0 || count > 20_000) return null
            val frames = ArrayList<ByteArray>(count)
            repeat(count) {
                val len = d.readInt()
                if (len < 0 || len > 16_384) return null
                val f = ByteArray(len)
                d.readFully(f)
                frames.add(f)
            }
            Triple(codec, sampleRate, frames)
        }
    } catch (_: Exception) {
        null
    }

    private fun VoiceDropRow.toItem() = VoiceDropItem(
        id = id,
        peerId = peerId,
        peerCallsign = peerCallsign,
        durationMs = durationMs,
        createdAtEpochMs = createdAtEpochMs,
        expiresAtEpochMs = expiresAtEpochMs,
        isFlushed = isFlushed,
        direction = direction,
        codec = codec,
        fileName = fileName,
        status = status,
        isRead = isRead,
        groupId = groupId,
        groupName = groupName,
        deliveredCount = deliveredCount,
        totalRecipients = totalRecipients
    )

    companion object {
        private const val CONTAINER_MAGIC = 0x42544632 // "BTF2"
    }
}
