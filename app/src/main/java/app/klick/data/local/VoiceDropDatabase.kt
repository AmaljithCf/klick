package app.klick.data.local

import android.content.ContentValues
import android.content.Context
import app.klick.crypto.CryptoPrimitives
import app.klick.crypto.KeystoreManager
import net.zetetic.database.sqlcipher.SQLiteDatabase
import net.zetetic.database.sqlcipher.SQLiteOpenHelper

internal data class VoiceDropRow(
    val id: String,
    val peerId: String,
    val peerCallsign: String,
    val durationMs: Long,
    val createdAtEpochMs: Long,
    val expiresAtEpochMs: Long,
    val isFlushed: Boolean,
    val direction: String,
    val codec: Byte,
    val fileName: String,
    val wrappedKey: ByteArray,
    val nonce: ByteArray,
    val status: String,
    val isRead: Boolean,
    val groupId: String?,
    val groupName: String?,
    val deliveredCount: Int,
    val totalRecipients: Int
)

internal data class TextMessageRow(
    val id: String,
    val peerId: String,
    val peerCallsign: String,
    val direction: String,
    val createdAtEpochMs: Long,
    val expiresAtEpochMs: Long,
    val status: String,
    val wrappedKey: ByteArray,
    val nonce: ByteArray,
    val ciphertext: ByteArray,
    val isRead: Boolean,
    val groupId: String?,
    val deliveredCount: Int,
    val totalRecipients: Int
)

/**
 * Full-database AES-256 encrypted local store powered by **SQLCipher 4.22.0**.
 *
 * Schema v5 adds:
 *  - `friends` mirror table with strict `FOREIGN KEY` constraints enforced (`PRAGMA foreign_keys = ON`)
 *  - `groups`, `group_members`, and `group_member_pins` (FK against `friends` so unpinned peers
 *    can NEVER become pinned 1:1 contacts through a group roster)
 *  - `vouches` (pending/accepted/rejected signed contact introductions)
 *  - `outbound_queue` (persistent queue for signed `VOUCH`, `VOUCH_ACCEPT`, `GROUP_MEMBER_ADD`,
 *    `GROUP_ROSTER_UPDATE` envelopes flushed automatically on `iroh` reconnect)
 *  - `message_deliveries` (per-member delivery tracking for group fan-out, e.g. `3/4 delivered`)
 *  - `is_read`, `group_id`, `group_name`, `delivered_count`, `total_recipients` columns on messages/drops.
 */
class VoiceDropDatabase private constructor(
    context: Context,
    passphraseBytes: ByteArray
) : SQLiteOpenHelper(
    context.applicationContext,
    DB_NAME,
    passphraseBytes,
    null,
    DB_VERSION,
    0,
    null,
    null,
    false
) {
    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE voice_drops_v2 (
                id TEXT PRIMARY KEY NOT NULL,
                peer_id TEXT NOT NULL,
                peer_callsign TEXT NOT NULL,
                duration_ms INTEGER NOT NULL,
                created_at_ms INTEGER NOT NULL,
                expires_at_ms INTEGER NOT NULL,
                is_flushed INTEGER NOT NULL DEFAULT 0,
                direction TEXT NOT NULL,
                codec INTEGER NOT NULL,
                file_name TEXT NOT NULL,
                wrapped_key BLOB NOT NULL,
                nonce BLOB NOT NULL,
                status TEXT NOT NULL DEFAULT 'QUEUED',
                is_read INTEGER NOT NULL DEFAULT 0,
                group_id TEXT,
                group_name TEXT,
                delivered_count INTEGER NOT NULL DEFAULT 0,
                total_recipients INTEGER NOT NULL DEFAULT 0
            )"""
        )
        db.execSQL("CREATE INDEX idx_voice_drops_peer ON voice_drops_v2(peer_id, direction, status)")
        db.execSQL("CREATE INDEX idx_voice_drops_expiry ON voice_drops_v2(expires_at_ms)")
        createTextTable(db)
        createV5Tables(db)
        createV6Tables(db)
        upgradeToV7(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 4) {
            createTextTable(db)
        }
        if (oldVersion < 5) {
            safeAlter(db, "ALTER TABLE voice_drops_v2 ADD COLUMN is_read INTEGER NOT NULL DEFAULT 1")
            safeAlter(db, "ALTER TABLE voice_drops_v2 ADD COLUMN group_id TEXT")
            safeAlter(db, "ALTER TABLE voice_drops_v2 ADD COLUMN group_name TEXT")
            safeAlter(db, "ALTER TABLE voice_drops_v2 ADD COLUMN delivered_count INTEGER NOT NULL DEFAULT 0")
            safeAlter(db, "ALTER TABLE voice_drops_v2 ADD COLUMN total_recipients INTEGER NOT NULL DEFAULT 0")
            safeAlter(db, "ALTER TABLE text_messages ADD COLUMN is_read INTEGER NOT NULL DEFAULT 1")
            safeAlter(db, "ALTER TABLE text_messages ADD COLUMN group_id TEXT")
            safeAlter(db, "ALTER TABLE text_messages ADD COLUMN delivered_count INTEGER NOT NULL DEFAULT 0")
            safeAlter(db, "ALTER TABLE text_messages ADD COLUMN total_recipients INTEGER NOT NULL DEFAULT 0")
            createV5Tables(db)
        }
        if (oldVersion < 6) {
            createV6Tables(db)
        }
        if (oldVersion < 7) {
            upgradeToV7(db)
        }
    }

    private fun upgradeToV7(db: SQLiteDatabase) {
        safeAlter(db, "ALTER TABLE friends ADD COLUMN mldsa44_pub BLOB")
        safeAlter(db, "ALTER TABLE vouches ADD COLUMN subject_mldsa44_pub TEXT NOT NULL DEFAULT ''")
        safeAlter(db, "ALTER TABLE vouches ADD COLUMN voucher_mldsa44_pub TEXT NOT NULL DEFAULT ''")
        safeAlter(db, "ALTER TABLE vouches ADD COLUMN mldsa44_sig_b64 TEXT NOT NULL DEFAULT ''")
    }

    private fun createV6Tables(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS connect_nonces (
                nonce TEXT PRIMARY KEY NOT NULL,
                sender_id TEXT NOT NULL,
                exp_sec INTEGER NOT NULL,
                seen_at_ms INTEGER NOT NULL
            )"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS connect_invites (
                nonce TEXT PRIMARY KEY NOT NULL,
                url_https TEXT NOT NULL,
                url_scheme TEXT NOT NULL,
                callsign TEXT NOT NULL,
                iat_sec INTEGER NOT NULL,
                exp_sec INTEGER NOT NULL,
                relay_url TEXT NOT NULL,
                state TEXT NOT NULL,
                locked_receiver_id TEXT,
                locked_receiver_cs TEXT,
                locked_receiver_short_hash TEXT,
                locked_receiver_x25519_b64 TEXT,
                locked_ack_json TEXT,
                created_at_ms INTEGER NOT NULL
            )"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS pending_mutual (
                nonce TEXT PRIMARY KEY NOT NULL,
                sender_id TEXT NOT NULL,
                sender_cs TEXT NOT NULL,
                sender_short_hash TEXT NOT NULL,
                sender_x25519_b64 TEXT,
                relay_url TEXT NOT NULL,
                iat_sec INTEGER NOT NULL,
                exp_sec INTEGER NOT NULL,
                state TEXT NOT NULL,
                created_at_ms INTEGER NOT NULL,
                collision_confirmed INTEGER NOT NULL DEFAULT 0
            )"""
        )
    }

    private fun safeAlter(db: SQLiteDatabase, sql: String) {
        try { db.execSQL(sql) } catch (_: Exception) {}
    }

    private fun createTextTable(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS text_messages (
                id TEXT PRIMARY KEY NOT NULL,
                peer_id TEXT NOT NULL,
                peer_callsign TEXT NOT NULL,
                direction TEXT NOT NULL,
                created_at_ms INTEGER NOT NULL,
                expires_at_ms INTEGER NOT NULL,
                status TEXT NOT NULL,
                wrapped_key BLOB NOT NULL,
                nonce BLOB NOT NULL,
                ciphertext BLOB NOT NULL,
                is_read INTEGER NOT NULL DEFAULT 0,
                group_id TEXT,
                delivered_count INTEGER NOT NULL DEFAULT 0,
                total_recipients INTEGER NOT NULL DEFAULT 0
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_text_peer ON text_messages(peer_id, direction, status)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_text_expiry ON text_messages(expires_at_ms)")
    }

    private fun createV5Tables(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS friends (
                endpoint_id TEXT PRIMARY KEY NOT NULL,
                callsign TEXT NOT NULL,
                ed25519_pub BLOB NOT NULL,
                x25519_pub BLOB NOT NULL,
                is_blocked INTEGER NOT NULL DEFAULT 0,
                paired_at_ms INTEGER NOT NULL
            )"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS groups (
                group_id TEXT PRIMARY KEY NOT NULL,
                name TEXT NOT NULL,
                created_at_ms INTEGER NOT NULL,
                created_by_endpoint_id TEXT NOT NULL,
                is_pending_accept INTEGER NOT NULL DEFAULT 0
            )"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS group_members (
                group_id TEXT NOT NULL,
                friend_endpoint_id TEXT NOT NULL,
                callsign TEXT NOT NULL,
                sync_state TEXT NOT NULL,
                is_pinned INTEGER NOT NULL DEFAULT 0,
                is_admin INTEGER NOT NULL DEFAULT 0,
                added_at_ms INTEGER NOT NULL,
                PRIMARY KEY(group_id, friend_endpoint_id),
                FOREIGN KEY(group_id) REFERENCES groups(group_id) ON DELETE CASCADE
            )"""
        )
        // Strict FK junction enforcing that locally-added pinned members MUST exist in `friends`.
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS group_member_pins (
                group_id TEXT NOT NULL,
                friend_endpoint_id TEXT NOT NULL,
                PRIMARY KEY(group_id, friend_endpoint_id),
                FOREIGN KEY(group_id) REFERENCES groups(group_id) ON DELETE CASCADE,
                FOREIGN KEY(friend_endpoint_id) REFERENCES friends(endpoint_id) ON DELETE CASCADE
            )"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS vouches (
                vouch_id TEXT PRIMARY KEY NOT NULL,
                voucher_endpoint_id TEXT NOT NULL,
                voucher_callsign TEXT NOT NULL,
                subject_endpoint_id TEXT NOT NULL,
                subject_ed25519_pub TEXT NOT NULL,
                subject_x25519_pub TEXT NOT NULL,
                subject_callsign TEXT NOT NULL,
                relay_hint TEXT,
                issued_at_ms INTEGER NOT NULL,
                expires_at_ms INTEGER NOT NULL,
                signature_b64 TEXT NOT NULL,
                direction TEXT NOT NULL,
                status TEXT NOT NULL,
                local_accepted INTEGER NOT NULL DEFAULT 0,
                remote_accepted INTEGER NOT NULL DEFAULT 0
            )"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS outbound_queue (
                queue_id TEXT PRIMARY KEY NOT NULL,
                recipient_peer_id TEXT NOT NULL,
                envelope_type INTEGER NOT NULL,
                payload_json TEXT NOT NULL,
                status TEXT NOT NULL,
                created_at_ms INTEGER NOT NULL,
                expires_at_ms INTEGER NOT NULL
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_outbound_recipient ON outbound_queue(recipient_peer_id, status)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS message_deliveries (
                message_id TEXT NOT NULL,
                group_id TEXT NOT NULL,
                member_peer_id TEXT NOT NULL,
                status TEXT NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                PRIMARY KEY(message_id, member_peer_id)
            )"""
        )
    }

    // ---- Friends mirror (enforces FK constraints for group_member_pins) ----

    internal fun upsertFriendMirror(peer: PairedPeer) {
        val cv = ContentValues().apply {
            put("endpoint_id", peer.peerId)
            put("callsign", peer.callsign)
            put("ed25519_pub", peer.ed25519PublicKey)
            put("x25519_pub", peer.x25519PublicKey)
            put("mldsa44_pub", peer.mldsa44PublicKey)
            put("is_blocked", if (peer.isBlocked) 1 else 0)
            put("paired_at_ms", peer.pairedAtMs)
        }
        writableDatabase.insertWithOnConflict("friends", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    internal fun deleteFriendMirror(peerId: String) {
        writableDatabase.delete("friends", "endpoint_id = ?", arrayOf(peerId))
    }

    internal fun isFriendPinnedInDb(peerId: String): Boolean {
        readableDatabase.rawQuery("SELECT 1 FROM friends WHERE endpoint_id = ? AND is_blocked = 0 LIMIT 1", arrayOf(peerId)).use {
            return it.moveToFirst()
        }
    }

    // ---- Groups & Roster ----

    internal fun upsertGroup(groupId: String, name: String, createdAtMs: Long, createdBy: String, pendingAccept: Boolean): Boolean {
        val cv = ContentValues().apply {
            put("group_id", groupId)
            put("name", name.take(40))
            put("created_at_ms", createdAtMs)
            put("created_by_endpoint_id", createdBy)
            put("is_pending_accept", if (pendingAccept) 1 else 0)
        }
        return writableDatabase.insertWithOnConflict("groups", null, cv, SQLiteDatabase.CONFLICT_REPLACE) >= 0
    }

    internal fun setGroupPendingAccept(groupId: String, pending: Boolean) {
        val cv = ContentValues().apply { put("is_pending_accept", if (pending) 1 else 0) }
        writableDatabase.update("groups", cv, "group_id = ?", arrayOf(groupId))
    }

    internal fun deleteGroup(groupId: String) {
        writableDatabase.delete("groups", "group_id = ?", arrayOf(groupId))
    }

    internal fun upsertGroupMember(member: GroupMemberItem, enforcePinFk: Boolean): Boolean {
        val db = writableDatabase
        val isPinnedLocally = isFriendPinnedInDb(member.memberEndpointId)
        if (enforcePinFk && !isPinnedLocally) {
            return false
        }
        val cv = ContentValues().apply {
            put("group_id", member.groupId)
            put("friend_endpoint_id", member.memberEndpointId)
            put("callsign", member.callsign.take(48))
            put("sync_state", member.syncState)
            put("is_pinned", if (isPinnedLocally) 1 else 0)
            put("is_admin", if (member.isAdmin) 1 else 0)
            put("added_at_ms", member.addedAtMs)
        }
        val ok = db.insertWithOnConflict("group_members", null, cv, SQLiteDatabase.CONFLICT_REPLACE) >= 0
        if (ok && enforcePinFk && isPinnedLocally) {
            val pinCv = ContentValues().apply {
                put("group_id", member.groupId)
                put("friend_endpoint_id", member.memberEndpointId)
            }
            db.insertWithOnConflict("group_member_pins", null, pinCv, SQLiteDatabase.CONFLICT_IGNORE)
        }
        return ok
    }

    internal fun updateGroupMemberSyncState(groupId: String, memberId: String, syncState: String) {
        val cv = ContentValues().apply { put("sync_state", syncState) }
        writableDatabase.update(
            "group_members",
            cv,
            "group_id = ? AND friend_endpoint_id = ?",
            arrayOf(groupId, memberId)
        )
    }

    internal fun queryAllGroups(): List<GroupInfoItem> {
        val groups = mutableListOf<GroupInfoItem>()
        readableDatabase.rawQuery("SELECT * FROM groups ORDER BY created_at_ms DESC", emptyArray()).use { c ->
            while (c.moveToNext()) {
                val gId = c.getString(c.getColumnIndexOrThrow("group_id"))
                val members = queryGroupMembers(gId)
                groups += GroupInfoItem(
                    groupId = gId,
                    name = c.getString(c.getColumnIndexOrThrow("name")),
                    createdAtMs = c.getLong(c.getColumnIndexOrThrow("created_at_ms")),
                    createdByEndpointId = c.getString(c.getColumnIndexOrThrow("created_by_endpoint_id")),
                    isPendingAccept = c.getInt(c.getColumnIndexOrThrow("is_pending_accept")) != 0,
                    members = members
                )
            }
        }
        return groups
    }

    internal fun queryGroupMembers(groupId: String): List<GroupMemberItem> {
        val list = mutableListOf<GroupMemberItem>()
        readableDatabase.rawQuery(
            "SELECT * FROM group_members WHERE group_id = ? ORDER BY added_at_ms ASC",
            arrayOf(groupId)
        ).use { c ->
            while (c.moveToNext()) {
                val memberId = c.getString(c.getColumnIndexOrThrow("friend_endpoint_id"))
                list += GroupMemberItem(
                    groupId = groupId,
                    memberEndpointId = memberId,
                    callsign = c.getString(c.getColumnIndexOrThrow("callsign")),
                    syncState = c.getString(c.getColumnIndexOrThrow("sync_state")),
                    isPinned = isFriendPinnedInDb(memberId),
                    isAdmin = c.getInt(c.getColumnIndexOrThrow("is_admin")) != 0,
                    addedAtMs = c.getLong(c.getColumnIndexOrThrow("added_at_ms"))
                )
            }
        }
        return list
    }

    // ---- Vouches ----

    internal fun upsertVouch(item: VouchRecordItem): Boolean {
        val cv = ContentValues().apply {
            put("vouch_id", item.vouchId)
            put("voucher_endpoint_id", item.voucherEndpointId)
            put("voucher_callsign", item.voucherCallsign)
            put("subject_endpoint_id", item.subjectEndpointId)
            put("subject_ed25519_pub", item.subjectEd25519PubB64)
            put("subject_x25519_pub", item.subjectX25519PubB64)
            put("subject_callsign", item.subjectCallsign)
            put("relay_hint", item.relayHint)
            put("issued_at_ms", item.issuedAtMs)
            put("expires_at_ms", item.expiresAtMs)
            put("signature_b64", item.signatureB64)
            put("direction", item.direction)
            put("status", item.status)
            put("local_accepted", if (item.localAccepted) 1 else 0)
            put("remote_accepted", if (item.remoteAccepted) 1 else 0)
            put("subject_mldsa44_pub", item.subjectMldsa44PubB64)
            put("voucher_mldsa44_pub", item.voucherMldsa44PubB64)
            put("mldsa44_sig_b64", item.mldsa44SigB64)
        }
        return writableDatabase.insertWithOnConflict("vouches", null, cv, SQLiteDatabase.CONFLICT_REPLACE) >= 0
    }

    internal fun queryVouches(): List<VouchRecordItem> {
        val list = mutableListOf<VouchRecordItem>()
        readableDatabase.rawQuery("SELECT * FROM vouches ORDER BY issued_at_ms DESC", emptyArray()).use { c ->
            while (c.moveToNext()) {
                list += VouchRecordItem(
                    vouchId = c.getString(c.getColumnIndexOrThrow("vouch_id")),
                    voucherEndpointId = c.getString(c.getColumnIndexOrThrow("voucher_endpoint_id")),
                    voucherCallsign = c.getString(c.getColumnIndexOrThrow("voucher_callsign")),
                    subjectEndpointId = c.getString(c.getColumnIndexOrThrow("subject_endpoint_id")),
                    subjectEd25519PubB64 = c.getString(c.getColumnIndexOrThrow("subject_ed25519_pub")),
                    subjectX25519PubB64 = c.getString(c.getColumnIndexOrThrow("subject_x25519_pub")),
                    subjectCallsign = c.getString(c.getColumnIndexOrThrow("subject_callsign")),
                    relayHint = c.getString(c.getColumnIndexOrThrow("relay_hint")),
                    issuedAtMs = c.getLong(c.getColumnIndexOrThrow("issued_at_ms")),
                    expiresAtMs = c.getLong(c.getColumnIndexOrThrow("expires_at_ms")),
                    signatureB64 = c.getString(c.getColumnIndexOrThrow("signature_b64")),
                    direction = c.getString(c.getColumnIndexOrThrow("direction")),
                    status = c.getString(c.getColumnIndexOrThrow("status")),
                    localAccepted = c.getInt(c.getColumnIndexOrThrow("local_accepted")) != 0,
                    remoteAccepted = c.getInt(c.getColumnIndexOrThrow("remote_accepted")) != 0,
                    subjectMldsa44PubB64 = c.optStringColumn("subject_mldsa44_pub"),
                    voucherMldsa44PubB64 = c.optStringColumn("voucher_mldsa44_pub"),
                    mldsa44SigB64 = c.optStringColumn("mldsa44_sig_b64")
                )
            }
        }
        return list
    }

    private fun android.database.Cursor.optStringColumn(name: String): String {
        val idx = getColumnIndex(name)
        return if (idx >= 0 && !isNull(idx)) getString(idx) ?: "" else ""
    }

    internal fun queryVouchById(vouchId: String): VouchRecordItem? =
        queryVouches().firstOrNull { it.vouchId == vouchId }

    // ---- Outbound Queue (signed VOUCH / GROUP envelopes) ----

    internal fun enqueueOutbound(item: OutboundQueueItem): Boolean {
        val cv = ContentValues().apply {
            put("queue_id", item.queueId)
            put("recipient_peer_id", item.recipientPeerId)
            put("envelope_type", item.envelopeType.toInt())
            put("payload_json", item.payloadJson)
            put("status", item.status)
            put("created_at_ms", item.createdAtMs)
            put("expires_at_ms", item.expiresAtMs)
        }
        return writableDatabase.insertWithOnConflict("outbound_queue", null, cv, SQLiteDatabase.CONFLICT_REPLACE) >= 0
    }

    internal fun queryPendingOutboundForPeer(peerId: String, nowMs: Long): List<OutboundQueueItem> {
        val list = mutableListOf<OutboundQueueItem>()
        readableDatabase.rawQuery(
            "SELECT * FROM outbound_queue WHERE recipient_peer_id = ? AND status IN ('QUEUED','FAILED') AND expires_at_ms > ? ORDER BY created_at_ms ASC",
            arrayOf(peerId, nowMs.toString())
        ).use { c ->
            while (c.moveToNext()) {
                list += OutboundQueueItem(
                    queueId = c.getString(c.getColumnIndexOrThrow("queue_id")),
                    recipientPeerId = c.getString(c.getColumnIndexOrThrow("recipient_peer_id")),
                    envelopeType = c.getInt(c.getColumnIndexOrThrow("envelope_type")).toByte(),
                    payloadJson = c.getString(c.getColumnIndexOrThrow("payload_json")),
                    status = c.getString(c.getColumnIndexOrThrow("status")),
                    createdAtMs = c.getLong(c.getColumnIndexOrThrow("created_at_ms")),
                    expiresAtMs = c.getLong(c.getColumnIndexOrThrow("expires_at_ms"))
                )
            }
        }
        return list
    }

    internal fun queryPendingOutboundAllPair(nowMs: Long): List<OutboundQueueItem> {
        val list = mutableListOf<OutboundQueueItem>()
        readableDatabase.rawQuery(
            "SELECT * FROM outbound_queue WHERE envelope_type IN (?, ?) AND status IN ('QUEUED','FAILED') AND expires_at_ms > ? ORDER BY created_at_ms ASC",
            arrayOf(
                app.klick.p2p.WireEnvelope.PAIR_ACK.toInt().toString(),
                app.klick.p2p.WireEnvelope.PAIR_ACTIVE.toInt().toString(),
                nowMs.toString()
            )
        ).use { c ->
            while (c.moveToNext()) {
                list += OutboundQueueItem(
                    queueId = c.getString(c.getColumnIndexOrThrow("queue_id")),
                    recipientPeerId = c.getString(c.getColumnIndexOrThrow("recipient_peer_id")),
                    envelopeType = c.getInt(c.getColumnIndexOrThrow("envelope_type")).toByte(),
                    payloadJson = c.getString(c.getColumnIndexOrThrow("payload_json")),
                    status = c.getString(c.getColumnIndexOrThrow("status")),
                    createdAtMs = c.getLong(c.getColumnIndexOrThrow("created_at_ms")),
                    expiresAtMs = c.getLong(c.getColumnIndexOrThrow("expires_at_ms"))
                )
            }
        }
        return list
    }

    internal fun updateOutboundStatus(queueId: String, status: String) {
        val cv = ContentValues().apply { put("status", status) }
        writableDatabase.update("outbound_queue", cv, "queue_id = ?", arrayOf(queueId))
    }

    // ---- Per-member group delivery tracking ----

    internal fun upsertDelivery(messageId: String, groupId: String, memberPeerId: String, status: String) {
        val cv = ContentValues().apply {
            put("message_id", messageId)
            put("group_id", groupId)
            put("member_peer_id", memberPeerId)
            put("status", status)
            put("updated_at_ms", System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict("message_deliveries", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    internal fun deliveryCounts(messageId: String): Pair<Int, Int> {
        var total = 0
        var sent = 0
        readableDatabase.rawQuery(
            "SELECT status FROM message_deliveries WHERE message_id = ?",
            arrayOf(messageId)
        ).use { c ->
            while (c.moveToNext()) {
                total++
                if (c.getString(0) == VoiceDropItem.STATUS_SENT) sent++
            }
        }
        return sent to total
    }

    // ---- Voice drops ----

    internal fun insertRow(row: VoiceDropRow): Boolean {
        val cv = ContentValues().apply {
            put("id", row.id)
            put("peer_id", row.peerId)
            put("peer_callsign", row.peerCallsign)
            put("duration_ms", row.durationMs)
            put("created_at_ms", row.createdAtEpochMs)
            put("expires_at_ms", row.expiresAtEpochMs)
            put("is_flushed", if (row.isFlushed) 1 else 0)
            put("direction", row.direction)
            put("codec", row.codec.toInt())
            put("file_name", row.fileName)
            put("wrapped_key", row.wrappedKey)
            put("nonce", row.nonce)
            put("status", row.status)
            put("is_read", if (row.isRead) 1 else 0)
            put("group_id", row.groupId)
            put("group_name", row.groupName)
            put("delivered_count", row.deliveredCount)
            put("total_recipients", row.totalRecipients)
        }
        return writableDatabase.insertWithOnConflict("voice_drops_v2", null, cv, SQLiteDatabase.CONFLICT_REPLACE) >= 0
    }

    internal fun queryAll(): List<VoiceDropRow> = readVoiceCursor(
        "SELECT * FROM voice_drops_v2 ORDER BY created_at_ms DESC",
        emptyArray()
    )

    internal fun queryById(id: String): VoiceDropRow? = readVoiceCursor(
        "SELECT * FROM voice_drops_v2 WHERE id = ?",
        arrayOf(id)
    ).firstOrNull()

    internal fun queryPendingOutgoing(peerId: String, nowMs: Long): List<VoiceDropRow> = readVoiceCursor(
        "SELECT * FROM voice_drops_v2 WHERE peer_id = ? AND group_id IS NULL AND direction = ? AND status IN ('QUEUED','FAILED') AND expires_at_ms > ? ORDER BY created_at_ms ASC",
        arrayOf(peerId, VoiceDropItem.DIRECTION_OUTGOING, nowMs.toString())
    )

    internal fun queryPendingGroupDropsForMember(memberId: String, nowMs: Long): List<VoiceDropRow> = readVoiceCursor(
        """SELECT v.* FROM voice_drops_v2 v
           INNER JOIN message_deliveries d ON v.id = d.message_id
           WHERE d.member_peer_id = ? AND d.status IN ('QUEUED','FAILED') AND v.expires_at_ms > ?
           ORDER BY v.created_at_ms ASC""",
        arrayOf(memberId, nowMs.toString())
    )

    internal fun queryExpired(nowMs: Long): List<VoiceDropRow> = readVoiceCursor(
        "SELECT * FROM voice_drops_v2 WHERE expires_at_ms <= ?",
        arrayOf(nowMs.toString())
    )

    internal fun deleteById(id: String): Int =
        writableDatabase.delete("voice_drops_v2", "id = ?", arrayOf(id))

    internal fun deleteAll(): Int =
        writableDatabase.delete("voice_drops_v2", null, null)

    internal fun updateVoiceStatus(id: String, status: String): Int {
        val cv = ContentValues().apply {
            put("status", status)
            if (status == VoiceDropItem.STATUS_SENT) put("is_flushed", 1)
        }
        return writableDatabase.update("voice_drops_v2", cv, "id = ?", arrayOf(id))
    }

    internal fun updateVoiceDeliveryCounts(id: String, delivered: Int, total: Int, overallStatus: String) {
        val cv = ContentValues().apply {
            put("delivered_count", delivered)
            put("total_recipients", total)
            put("status", overallStatus)
            if (overallStatus == VoiceDropItem.STATUS_SENT) put("is_flushed", 1)
        }
        writableDatabase.update("voice_drops_v2", cv, "id = ?", arrayOf(id))
    }

    internal fun markVoiceRead(id: String) {
        val cv = ContentValues().apply { put("is_read", 1) }
        writableDatabase.update("voice_drops_v2", cv, "id = ?", arrayOf(id))
    }

    private fun readVoiceCursor(sql: String, args: Array<String>): List<VoiceDropRow> {
        val list = mutableListOf<VoiceDropRow>()
        readableDatabase.rawQuery(sql, args).use { c ->
            val readIdx = c.getColumnIndex("is_read")
            val grpIdx = c.getColumnIndex("group_id")
            val grpNameIdx = c.getColumnIndex("group_name")
            val delivIdx = c.getColumnIndex("delivered_count")
            val totalIdx = c.getColumnIndex("total_recipients")
            while (c.moveToNext()) {
                val flushed = c.getInt(c.getColumnIndexOrThrow("is_flushed")) != 0
                val direction = c.getString(c.getColumnIndexOrThrow("direction"))
                val status = c.getString(c.getColumnIndexOrThrow("status"))
                list += VoiceDropRow(
                    id = c.getString(c.getColumnIndexOrThrow("id")),
                    peerId = c.getString(c.getColumnIndexOrThrow("peer_id")),
                    peerCallsign = c.getString(c.getColumnIndexOrThrow("peer_callsign")),
                    durationMs = c.getLong(c.getColumnIndexOrThrow("duration_ms")),
                    createdAtEpochMs = c.getLong(c.getColumnIndexOrThrow("created_at_ms")),
                    expiresAtEpochMs = c.getLong(c.getColumnIndexOrThrow("expires_at_ms")),
                    isFlushed = flushed,
                    direction = direction,
                    codec = c.getInt(c.getColumnIndexOrThrow("codec")).toByte(),
                    fileName = c.getString(c.getColumnIndexOrThrow("file_name")),
                    wrappedKey = c.getBlob(c.getColumnIndexOrThrow("wrapped_key")),
                    nonce = c.getBlob(c.getColumnIndexOrThrow("nonce")),
                    status = status,
                    isRead = if (readIdx >= 0) c.getInt(readIdx) != 0 else direction == VoiceDropItem.DIRECTION_OUTGOING,
                    groupId = if (grpIdx >= 0) c.getString(grpIdx) else null,
                    groupName = if (grpNameIdx >= 0) c.getString(grpNameIdx) else null,
                    deliveredCount = if (delivIdx >= 0) c.getInt(delivIdx) else 0,
                    totalRecipients = if (totalIdx >= 0) c.getInt(totalIdx) else 0
                )
            }
        }
        return list
    }

    // ---- Encrypted short text messages ----

    internal fun insertTextRow(row: TextMessageRow): Boolean {
        val cv = ContentValues().apply {
            put("id", row.id)
            put("peer_id", row.peerId)
            put("peer_callsign", row.peerCallsign)
            put("direction", row.direction)
            put("created_at_ms", row.createdAtEpochMs)
            put("expires_at_ms", row.expiresAtEpochMs)
            put("status", row.status)
            put("wrapped_key", row.wrappedKey)
            put("nonce", row.nonce)
            put("ciphertext", row.ciphertext)
            put("is_read", if (row.isRead) 1 else 0)
            put("group_id", row.groupId)
            put("delivered_count", row.deliveredCount)
            put("total_recipients", row.totalRecipients)
        }
        return writableDatabase.insertWithOnConflict("text_messages", null, cv, SQLiteDatabase.CONFLICT_REPLACE) >= 0
    }

    internal fun queryTextForPeer(peerId: String, limit: Int = 50): List<TextMessageRow> = readTextCursor(
        "SELECT * FROM text_messages WHERE peer_id = ? AND group_id IS NULL ORDER BY created_at_ms DESC LIMIT ?",
        arrayOf(peerId, limit.toString())
    ).reversed()

    internal fun queryTextForGroup(groupId: String, limit: Int = 50): List<TextMessageRow> = readTextCursor(
        "SELECT * FROM text_messages WHERE group_id = ? ORDER BY created_at_ms DESC LIMIT ?",
        arrayOf(groupId, limit.toString())
    ).reversed()

    internal fun queryPendingTextsForPeer(peerId: String, nowMs: Long): List<TextMessageRow> = readTextCursor(
        "SELECT * FROM text_messages WHERE peer_id = ? AND group_id IS NULL AND direction = ? AND status IN ('QUEUED','FAILED') AND expires_at_ms > ? ORDER BY created_at_ms ASC",
        arrayOf(peerId, TextMessageItem.DIRECTION_OUTGOING, nowMs.toString())
    )

    internal fun queryPendingGroupTextsForMember(memberId: String, nowMs: Long): List<TextMessageRow> = readTextCursor(
        """SELECT t.* FROM text_messages t
           INNER JOIN message_deliveries d ON t.id = d.message_id
           WHERE d.member_peer_id = ? AND d.status IN ('QUEUED','FAILED') AND t.expires_at_ms > ?
           ORDER BY t.created_at_ms ASC""",
        arrayOf(memberId, nowMs.toString())
    )

    internal fun updateTextStatus(id: String, status: String): Int {
        val cv = ContentValues().apply { put("status", status) }
        return writableDatabase.update("text_messages", cv, "id = ?", arrayOf(id))
    }

    internal fun updateTextDeliveryCounts(id: String, delivered: Int, total: Int, overallStatus: String) {
        val cv = ContentValues().apply {
            put("delivered_count", delivered)
            put("total_recipients", total)
            put("status", overallStatus)
        }
        writableDatabase.update("text_messages", cv, "id = ?", arrayOf(id))
    }

    internal fun markTextsReadForChannel(peerId: String?, groupId: String?) {
        val cv = ContentValues().apply { put("is_read", 1) }
        if (groupId != null) {
            writableDatabase.update("text_messages", cv, "group_id = ? AND is_read = 0", arrayOf(groupId))
        } else if (!peerId.isNullOrBlank()) {
            writableDatabase.update("text_messages", cv, "peer_id = ? AND group_id IS NULL AND is_read = 0", arrayOf(peerId))
        }
    }

    internal fun deleteExpiredTexts(nowMs: Long): Int =
        writableDatabase.delete("text_messages", "expires_at_ms <= ?", arrayOf(nowMs.toString()))

    internal fun deleteAllTexts(): Int =
        writableDatabase.delete("text_messages", null, null)

    private fun readTextCursor(sql: String, args: Array<String>): List<TextMessageRow> {
        val list = mutableListOf<TextMessageRow>()
        readableDatabase.rawQuery(sql, args).use { c ->
            val readIdx = c.getColumnIndex("is_read")
            val grpIdx = c.getColumnIndex("group_id")
            val delivIdx = c.getColumnIndex("delivered_count")
            val totalIdx = c.getColumnIndex("total_recipients")
            while (c.moveToNext()) {
                val direction = c.getString(c.getColumnIndexOrThrow("direction"))
                list += TextMessageRow(
                    id = c.getString(c.getColumnIndexOrThrow("id")),
                    peerId = c.getString(c.getColumnIndexOrThrow("peer_id")),
                    peerCallsign = c.getString(c.getColumnIndexOrThrow("peer_callsign")),
                    direction = direction,
                    createdAtEpochMs = c.getLong(c.getColumnIndexOrThrow("created_at_ms")),
                    expiresAtEpochMs = c.getLong(c.getColumnIndexOrThrow("expires_at_ms")),
                    status = c.getString(c.getColumnIndexOrThrow("status")),
                    wrappedKey = c.getBlob(c.getColumnIndexOrThrow("wrapped_key")),
                    nonce = c.getBlob(c.getColumnIndexOrThrow("nonce")),
                    ciphertext = c.getBlob(c.getColumnIndexOrThrow("ciphertext")),
                    isRead = if (readIdx >= 0) c.getInt(readIdx) != 0 else direction == TextMessageItem.DIRECTION_OUTGOING,
                    groupId = if (grpIdx >= 0) c.getString(grpIdx) else null,
                    deliveredCount = if (delivIdx >= 0) c.getInt(delivIdx) else 0,
                    totalRecipients = if (totalIdx >= 0) c.getInt(totalIdx) else 0
                )
            }
        }
        return list
    }

    // ---- URL-to-Connect Nonce Replay Cache & Invites (v6) ----

    internal fun hasConnectNonce(nonce: String): Boolean {
        readableDatabase.rawQuery("SELECT 1 FROM connect_nonces WHERE nonce = ? LIMIT 1", arrayOf(nonce)).use {
            return it.moveToFirst()
        }
    }

    internal fun recordConnectNonce(nonce: String, senderId: String, expSec: Long): Boolean {
        val cv = ContentValues().apply {
            put("nonce", nonce)
            put("sender_id", senderId)
            put("exp_sec", expSec)
            put("seen_at_ms", System.currentTimeMillis())
        }
        return writableDatabase.insertWithOnConflict("connect_nonces", null, cv, SQLiteDatabase.CONFLICT_IGNORE) >= 0
    }

    internal fun pruneExpiredConnectNonces(nowSec: Long) {
        writableDatabase.delete("connect_nonces", "exp_sec < ?", arrayOf((nowSec - 3600L).toString()))
    }

    internal fun upsertConnectInvite(item: ConnectInviteItem) {
        val cv = ContentValues().apply {
            put("nonce", item.nonce)
            put("url_https", item.urlHttps)
            put("url_scheme", item.urlScheme)
            put("callsign", item.callsign)
            put("iat_sec", item.iatSec)
            put("exp_sec", item.expSec)
            put("relay_url", item.relayUrl)
            put("state", item.state)
            put("locked_receiver_id", item.lockedReceiverId)
            put("locked_receiver_cs", item.lockedReceiverCs)
            put("locked_receiver_short_hash", item.lockedReceiverShortHash)
            put("locked_receiver_x25519_b64", item.lockedReceiverX25519B64)
            put("locked_ack_json", item.lockedAckJson)
            put("created_at_ms", item.createdAtMs)
        }
        writableDatabase.insertWithOnConflict("connect_invites", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    internal fun queryConnectInvites(): List<ConnectInviteItem> {
        val list = mutableListOf<ConnectInviteItem>()
        readableDatabase.rawQuery("SELECT * FROM connect_invites ORDER BY created_at_ms DESC LIMIT 20", null).use { c ->
            while (c.moveToNext()) {
                list += ConnectInviteItem(
                    nonce = c.getString(c.getColumnIndexOrThrow("nonce")),
                    urlHttps = c.getString(c.getColumnIndexOrThrow("url_https")),
                    urlScheme = c.getString(c.getColumnIndexOrThrow("url_scheme")),
                    callsign = c.getString(c.getColumnIndexOrThrow("callsign")),
                    iatSec = c.getLong(c.getColumnIndexOrThrow("iat_sec")),
                    expSec = c.getLong(c.getColumnIndexOrThrow("exp_sec")),
                    relayUrl = c.getString(c.getColumnIndexOrThrow("relay_url")),
                    state = c.getString(c.getColumnIndexOrThrow("state")),
                    lockedReceiverId = c.getString(c.getColumnIndexOrThrow("locked_receiver_id")),
                    lockedReceiverCs = c.getString(c.getColumnIndexOrThrow("locked_receiver_cs")),
                    lockedReceiverShortHash = c.getString(c.getColumnIndexOrThrow("locked_receiver_short_hash")),
                    lockedReceiverX25519B64 = c.getString(c.getColumnIndexOrThrow("locked_receiver_x25519_b64")),
                    lockedAckJson = c.getString(c.getColumnIndexOrThrow("locked_ack_json")),
                    createdAtMs = c.getLong(c.getColumnIndexOrThrow("created_at_ms"))
                )
            }
        }
        return list
    }

    internal fun queryConnectInviteByNonce(nonce: String): ConnectInviteItem? =
        queryConnectInvites().firstOrNull { it.nonce == nonce }

    /** Atomically locks an outbound invite single-use on the first valid PAIR_ACK only. */
    internal fun lockConnectInviteOnFirstAck(
        nonce: String,
        receiverId: String,
        receiverCs: String,
        receiverShortHash: String,
        receiverX25519B64: String,
        ackJson: String
    ): Boolean {
        val db = writableDatabase
        val cv = ContentValues().apply {
            put("state", ConnectInviteItem.STATE_LOCKED_ACK_RECEIVED)
            put("locked_receiver_id", receiverId)
            put("locked_receiver_cs", receiverCs)
            put("locked_receiver_short_hash", receiverShortHash)
            put("locked_receiver_x25519_b64", receiverX25519B64)
            put("locked_ack_json", ackJson)
        }
        val rows = db.update(
            "connect_invites",
            cv,
            "nonce = ? AND state IN (?, ?) AND locked_receiver_id IS NULL",
            arrayOf(nonce, ConnectInviteItem.STATE_INVITE_PENDING, ConnectInviteItem.STATE_EXPIRED)
        )
        return rows > 0
    }

    internal fun updateConnectInviteState(nonce: String, state: String) {
        val cv = ContentValues().apply { put("state", state) }
        writableDatabase.update("connect_invites", cv, "nonce = ?", arrayOf(nonce))
    }

    internal fun upsertPendingMutual(item: PendingMutualItem) {
        val cv = ContentValues().apply {
            put("nonce", item.nonce)
            put("sender_id", item.senderId)
            put("sender_cs", item.senderCs)
            put("sender_short_hash", item.senderShortHash)
            put("sender_x25519_b64", item.senderX25519B64)
            put("relay_url", item.relayUrl)
            put("iat_sec", item.iatSec)
            put("exp_sec", item.expSec)
            put("state", item.state)
            put("created_at_ms", item.createdAtMs)
            put("collision_confirmed", if (item.collisionConfirmed) 1 else 0)
        }
        writableDatabase.insertWithOnConflict("pending_mutual", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    internal fun queryPendingMutual(): List<PendingMutualItem> {
        val list = mutableListOf<PendingMutualItem>()
        readableDatabase.rawQuery("SELECT * FROM pending_mutual ORDER BY created_at_ms DESC LIMIT 20", null).use { c ->
            while (c.moveToNext()) {
                list += PendingMutualItem(
                    nonce = c.getString(c.getColumnIndexOrThrow("nonce")),
                    senderId = c.getString(c.getColumnIndexOrThrow("sender_id")),
                    senderCs = c.getString(c.getColumnIndexOrThrow("sender_cs")),
                    senderShortHash = c.getString(c.getColumnIndexOrThrow("sender_short_hash")),
                    senderX25519B64 = c.getString(c.getColumnIndexOrThrow("sender_x25519_b64")),
                    relayUrl = c.getString(c.getColumnIndexOrThrow("relay_url")),
                    iatSec = c.getLong(c.getColumnIndexOrThrow("iat_sec")),
                    expSec = c.getLong(c.getColumnIndexOrThrow("exp_sec")),
                    state = c.getString(c.getColumnIndexOrThrow("state")),
                    createdAtMs = c.getLong(c.getColumnIndexOrThrow("created_at_ms")),
                    collisionConfirmed = c.getInt(c.getColumnIndexOrThrow("collision_confirmed")) != 0
                )
            }
        }
        return list
    }

    internal fun updatePendingMutualState(nonce: String, state: String, senderX25519B64: String? = null) {
        val cv = ContentValues().apply {
            put("state", state)
            if (!senderX25519B64.isNullOrBlank()) put("sender_x25519_b64", senderX25519B64)
        }
        writableDatabase.update("pending_mutual", cv, "nonce = ?", arrayOf(nonce))
    }

    companion object {
        // Legacy name kept so the existing encrypted database file opens after the Klick rename.
        private const val DB_NAME = "bumptalk_sqlcipher_v4.db"
        private const val DB_VERSION = 7

        @Volatile
        private var instance: VoiceDropDatabase? = null

        @Volatile
        private var libraryLoaded = false

        private fun ensureSqlCipherLoaded() {
            if (!libraryLoaded) {
                synchronized(this) {
                    if (!libraryLoaded) {
                        System.loadLibrary("sqlcipher")
                        libraryLoaded = true
                    }
                }
            }
        }

        fun getInstance(context: Context, keystore: KeystoreManager = KeystoreManager(context)): VoiceDropDatabase =
            instance ?: synchronized(this) {
                instance ?: run {
                    ensureSqlCipherLoaded()
                    val dbKey = keystore.getOrCreateDatabaseKey()
                    val db = VoiceDropDatabase(context.applicationContext, dbKey)
                    db.writableDatabase
                    CryptoPrimitives.wipe(dbKey)
                    db.also { instance = it }
                }
            }
    }
}
