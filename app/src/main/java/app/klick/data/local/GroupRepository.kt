package app.klick.data.local

import android.content.Context
import app.klick.crypto.SignedEnvelopes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Single-source-of-truth repository for:
 *  - Groups & member rosters (strict FK check against `friends` for local additions)
 *  - Signed contact vouch cards (mutual acceptance required before 1:1 pinning)
 *  - Persistent offline outbound queue for signed `VOUCH`, `VOUCH_ACCEPT`, `GROUP_MEMBER_ADD`,
 *    and `GROUP_ROSTER_UPDATE` envelopes.
 */
class GroupRepository(private val db: VoiceDropDatabase) {
    private val _groups = MutableStateFlow<List<GroupInfoItem>>(emptyList())
    val groups: StateFlow<List<GroupInfoItem>> = _groups.asStateFlow()

    private val _vouches = MutableStateFlow<List<VouchRecordItem>>(emptyList())
    val vouches: StateFlow<List<VouchRecordItem>> = _vouches.asStateFlow()

    init {
        reloadSync()
    }

    private fun reloadSync() {
        _groups.update { db.queryAllGroups() }
        _vouches.update { db.queryVouches() }
    }

    suspend fun refresh() = withContext(Dispatchers.IO) { reloadSync() }

    /**
     * Creates a named group from pinned friends only.
     * Unpinned peers cannot be added locally (enforced via `group_member_pins` FK).
     */
    suspend fun createGroup(
        name: String,
        creatorEndpointId: String,
        creatorCallsign: String,
        pinnedFriendIds: List<Pair<String, String>>
    ): GroupInfoItem? = withContext(Dispatchers.IO) {
        val clean = name.trim().take(40)
        if (clean.isEmpty()) return@withContext null
        val groupId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        if (!db.upsertGroup(groupId, clean, now, creatorEndpointId, pendingAccept = false)) {
            return@withContext null
        }
        // Creator row (local identity, not constrained by friend FK)
        db.upsertGroupMember(
            GroupMemberItem(
                groupId = groupId,
                memberEndpointId = creatorEndpointId,
                callsign = creatorCallsign.ifBlank { "Me" },
                syncState = GroupMemberItem.SYNC_SYNCED,
                isPinned = true,
                isAdmin = true,
                addedAtMs = now
            ),
            enforcePinFk = false
        )
        for ((friendId, friendName) in pinnedFriendIds.distinctBy { it.first }) {
            if (friendId == creatorEndpointId) continue
            db.upsertGroupMember(
                GroupMemberItem(
                    groupId = groupId,
                    memberEndpointId = friendId,
                    callsign = friendName,
                    syncState = GroupMemberItem.SYNC_PENDING_ACCEPT,
                    isPinned = true,
                    isAdmin = false,
                    addedAtMs = now
                ),
                enforcePinFk = true
            )
        }
        reloadSync()
        _groups.value.firstOrNull { it.groupId == groupId }
    }

    /** Directly adds a pinned friend to an existing group (FK enforced). */
    suspend fun addPinnedFriendToGroup(
        groupId: String,
        friendEndpointId: String,
        friendCallsign: String,
        initialSyncState: String = GroupMemberItem.SYNC_QUEUED
    ): Boolean = withContext(Dispatchers.IO) {
        val ok = db.upsertGroupMember(
            GroupMemberItem(
                groupId = groupId,
                memberEndpointId = friendEndpointId,
                callsign = friendCallsign,
                syncState = initialSyncState,
                isPinned = true,
                isAdmin = false,
                addedAtMs = System.currentTimeMillis()
            ),
            enforcePinFk = true
        )
        reloadSync()
        ok
    }

    /** Applies a verified incoming `GROUP_MEMBER_ADD` invite (never pins strangers!). */
    suspend fun applyIncomingGroupInvite(payload: SignedEnvelopes.GroupEnvelopePayload) = withContext(Dispatchers.IO) {
        val exists = db.queryAllGroups().any { it.groupId == payload.groupId }
        db.upsertGroup(
            groupId = payload.groupId,
            name = payload.groupName,
            createdAtMs = payload.issuedAtMs,
            createdBy = payload.senderEndpointId,
            pendingAccept = !exists
        )
        for (m in payload.members) {
            db.upsertGroupMember(
                GroupMemberItem(
                    groupId = payload.groupId,
                    memberEndpointId = m.endpointId,
                    callsign = m.callsign,
                    syncState = m.syncState,
                    isPinned = db.isFriendPinnedInDb(m.endpointId),
                    isAdmin = m.isAdmin,
                    addedAtMs = payload.issuedAtMs
                ),
                enforcePinFk = false // Remote roster entries NEVER insert into `friends`
            )
        }
        reloadSync()
    }

    /** Applies a verified incoming `GROUP_ROSTER_UPDATE` (never pins strangers!). */
    suspend fun applyRosterUpdate(payload: SignedEnvelopes.GroupEnvelopePayload) = withContext(Dispatchers.IO) {
        val existing = db.queryAllGroups().firstOrNull { it.groupId == payload.groupId } ?: return@withContext
        db.upsertGroup(
            groupId = payload.groupId,
            name = payload.groupName,
            createdAtMs = existing.createdAtMs,
            createdBy = existing.createdByEndpointId,
            pendingAccept = existing.isPendingAccept
        )
        for (m in payload.members) {
            db.upsertGroupMember(
                GroupMemberItem(
                    groupId = payload.groupId,
                    memberEndpointId = m.endpointId,
                    callsign = m.callsign,
                    syncState = m.syncState,
                    isPinned = db.isFriendPinnedInDb(m.endpointId),
                    isAdmin = m.isAdmin,
                    addedAtMs = payload.issuedAtMs
                ),
                enforcePinFk = false
            )
        }
        reloadSync()
    }

    suspend fun acceptGroupInvite(groupId: String, myEndpointId: String) = withContext(Dispatchers.IO) {
        db.setGroupPendingAccept(groupId, false)
        db.updateGroupMemberSyncState(groupId, myEndpointId, GroupMemberItem.SYNC_SYNCED)
        reloadSync()
    }

    suspend fun leaveOrDeleteGroup(groupId: String) = withContext(Dispatchers.IO) {
        db.deleteGroup(groupId)
        reloadSync()
    }

    suspend fun setMemberSyncState(groupId: String, memberId: String, syncState: String) = withContext(Dispatchers.IO) {
        db.updateGroupMemberSyncState(groupId, memberId, syncState)
        reloadSync()
    }

    // ---- Vouches ----

    suspend fun saveVouch(item: VouchRecordItem) = withContext(Dispatchers.IO) {
        db.upsertVouch(item)
        reloadSync()
    }

    suspend fun findVouch(vouchId: String): VouchRecordItem? = withContext(Dispatchers.IO) {
        db.queryVouchById(vouchId)
    }

    suspend fun updateVouchAcceptance(
        vouchId: String,
        localAccepted: Boolean? = null,
        remoteAccepted: Boolean? = null,
        status: String? = null
    ): VouchRecordItem? = withContext(Dispatchers.IO) {
        val existing = db.queryVouchById(vouchId) ?: return@withContext null
        val updated = existing.copy(
            localAccepted = localAccepted ?: existing.localAccepted,
            remoteAccepted = remoteAccepted ?: existing.remoteAccepted,
            status = status ?: existing.status
        )
        db.upsertVouch(updated)
        reloadSync()
        updated
    }

    // ---- Persistent Outbound Control Queue ----

    suspend fun enqueueOutbound(recipientPeerId: String, envelopeType: Byte, payloadJson: String): OutboundQueueItem =
        withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val item = OutboundQueueItem(
                queueId = UUID.randomUUID().toString(),
                recipientPeerId = recipientPeerId,
                envelopeType = envelopeType,
                payloadJson = payloadJson,
                status = OutboundQueueItem.STATUS_QUEUED,
                createdAtMs = now,
                expiresAtMs = now + VoiceDropItem.TTL_MS
            )
            db.enqueueOutbound(item)
            item
        }

    suspend fun pendingOutboundForPeer(peerId: String): List<OutboundQueueItem> = withContext(Dispatchers.IO) {
        db.queryPendingOutboundForPeer(peerId, System.currentTimeMillis())
    }

    suspend fun updateOutboundStatus(queueId: String, status: String) = withContext(Dispatchers.IO) {
        db.updateOutboundStatus(queueId, status)
    }
}
