package app.klick.ui

import android.content.Context
import android.content.Intent
import android.util.Base64
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.klick.audio.AudioEngine
import app.klick.audio.RadioCueType
import app.klick.audio.RadioSoundEngine
import app.klick.audio.RadioSoundPack
import app.klick.audio.VoiceCodec
import app.klick.crypto.BackupManager
import app.klick.crypto.CryptoPrimitives
import app.klick.crypto.GroupEnvelopeTags
import app.klick.crypto.KeystoreManager
import app.klick.crypto.KlickConnectProtocol
import app.klick.crypto.LocalIdentity
import app.klick.crypto.MlDsa44
import app.klick.crypto.SignedEnvelopes
import app.klick.data.local.ConnectInviteItem
import app.klick.data.local.ConnectRepository
import app.klick.data.local.FloorState
import app.klick.data.local.GroupInfoItem
import app.klick.data.local.GroupMemberItem
import app.klick.data.local.GroupRepository
import app.klick.data.local.HeartbeatMode
import app.klick.data.local.OutboundQueueItem
import app.klick.data.local.PairedPeer
import app.klick.data.local.PeerRepository
import app.klick.data.local.PendingMutualItem
import app.klick.data.local.TextMessageItem
import app.klick.data.local.TextMessageStore
import app.klick.data.local.TransportState
import app.klick.data.local.VoiceDropItem
import app.klick.data.local.VoiceDropStore
import app.klick.data.local.VouchRecordItem
import app.klick.p2p.IncomingControlEnvelope
import app.klick.p2p.IrohP2pTransport
import app.klick.p2p.NetworkSnapshot
import app.klick.p2p.PeerActivity
import app.klick.p2p.PeerConnectionInfo
import app.klick.p2p.RateLimitStats
import app.klick.p2p.TransportEngine
import app.klick.p2p.WireEnvelope
import app.klick.service.KlickForegroundService
import app.klick.service.CoalescedNotifier
import app.klick.service.KlickTileService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

data class KlickUiState(
    val callsign: String = "",
    val onboarded: Boolean = false,
    val identity: LocalIdentity? = null,
    val heartbeatMode: HeartbeatMode = HeartbeatMode.ACTIVE_15S,
    val serviceRunning: Boolean = false,
    val isDndEnabled: Boolean = false,
    val isPttActive: Boolean = false,
    val micLevel: Float = 0f,
    val selectedPeerId: String = "",
    val selectedGroupId: String? = null,
    val peers: List<PairedPeer> = emptyList(),
    val groups: List<GroupInfoItem> = emptyList(),
    val vouches: List<VouchRecordItem> = emptyList(),
    val outboundInvites: List<ConnectInviteItem> = emptyList(),
    val pendingMutual: List<PendingMutualItem> = emptyList(),
    val activeFloors: Map<String, FloorState> = emptyMap(),
    val peerConnections: Map<String, PeerConnectionInfo> = emptyMap(),
    val peerActivity: Map<String, PeerActivity> = emptyMap(),
    val voiceDrops: List<VoiceDropItem> = emptyList(),
    val messages: List<TextMessageItem> = emptyList(),
    val playingDropId: String? = null,
    val activeTransport: TransportState = TransportState.OFFLINE_VOICE_DROP,
    val networkSnapshot: NetworkSnapshot = NetworkSnapshot(),
    val rateLimitStats: RateLimitStats = RateLimitStats(),
    val soundPack: RadioSoundPack = RadioSoundPack.FRS_ROGER,
    val squelchTailEnabled: Boolean = true,
    val rogerBeepEnabled: Boolean = true,
    val devRelayOverride: String = ""
)

class KlickViewModel(
    private val appContext: Context,
    val keystore: KeystoreManager,
    val peerRepo: PeerRepository,
    val groupRepo: GroupRepository,
    val connectRepo: ConnectRepository,
    val dropStore: VoiceDropStore,
    val textStore: TextMessageStore,
    val transport: TransportEngine
) : ViewModel() {
    private val prefs = appContext.getSharedPreferences("profile", Context.MODE_PRIVATE)
    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val events = _events.asSharedFlow()

    // Declared before init: Main.immediate launches in init run before later property initializers.
    private val pairFlushBusy = AtomicBoolean(false)
    @Volatile private var isTextPanelOpen = false

    private val initialSoundPack = RadioSoundPack.fromStored(prefs.getString("sound_pack", RadioSoundPack.FRS_ROGER.name))
    private val initialSquelchTail = prefs.getBoolean("squelch_tail_enabled", true)
    private val initialRogerBeep = prefs.getBoolean("roger_beep_enabled", true)

    private val soundEngine = RadioSoundEngine(
        initialPack = initialSoundPack,
        initialSquelchTail = initialSquelchTail,
        initialRogerBeep = initialRogerBeep
    )

    private val _uiState = MutableStateFlow(
        KlickUiState(
            callsign = prefs.getString("callsign", "") ?: "",
            onboarded = !prefs.getString("callsign", "").isNullOrBlank(),
            identity = keystore.localIdentity(),
            serviceRunning = prefs.getBoolean("service_enabled", false),
            selectedPeerId = prefs.getString("voice_recipient_id", "") ?: "",
            selectedGroupId = prefs.getString("selected_group_id", null)?.takeIf { it.isNotBlank() },
            soundPack = initialSoundPack,
            squelchTailEnabled = initialSquelchTail,
            rogerBeepEnabled = initialRogerBeep,
            devRelayOverride = prefs.getString("dev_relay_override", "") ?: ""
        )
    )
    val uiState: StateFlow<KlickUiState> = _uiState.asStateFlow()

    private val audio = AudioEngine(
        context = appContext,
        transport = transport,
        dropStore = dropStore,
        soundEngine = soundEngine,
        onAudioActiveChanged = { active ->
            if (_uiState.value.serviceRunning) {
                KlickForegroundService.setAudioLocksActive(appContext, active)
            }
        },
        onDropSaved = { _, message ->
            refreshVoiceDrops()
            if (message.isNotBlank()) _events.tryEmit(message)
        },
        onPttDiscarded = { message ->
            _events.tryEmit(message)
        }
    )

    init {
        viewModelScope.launch {
            peerRepo.peers.collect { peers ->
                val cur = _uiState.value
                val nextSel = if (peers.any { it.peerId == cur.selectedPeerId && !it.isBlocked }) {
                    cur.selectedPeerId
                } else {
                    peers.firstOrNull { !it.isBlocked }?.peerId ?: ""
                }
                if (nextSel != cur.selectedPeerId) {
                    prefs.edit().putString("voice_recipient_id", nextSel).apply()
                }
                _uiState.update { it.copy(peers = peers, selectedPeerId = nextSel) }
                refreshMessagesForSelected()
            }
        }
        viewModelScope.launch {
            groupRepo.groups.collect { groups ->
                _uiState.update { cur ->
                    val nextGrp = cur.selectedGroupId?.takeIf { gid -> groups.any { it.groupId == gid } }
                    cur.copy(groups = groups, selectedGroupId = nextGrp)
                }
            }
        }
        viewModelScope.launch {
            groupRepo.vouches.collect { vouches ->
                _uiState.update { it.copy(vouches = vouches) }
            }
        }
        viewModelScope.launch {
            connectRepo.outboundInvites.collect { invites ->
                _uiState.update { it.copy(outboundInvites = invites) }
            }
        }
        viewModelScope.launch {
            connectRepo.pendingMutual.collect { mutual ->
                _uiState.update { it.copy(pendingMutual = mutual) }
            }
        }
        viewModelScope.launch {
            transport.activeFloors.collect { floors ->
                _uiState.update { it.copy(activeFloors = floors) }
            }
        }
        viewModelScope.launch {
            transport.connectionState.collect { st ->
                _uiState.update { it.copy(activeTransport = st) }
                if (_uiState.value.serviceRunning) pushServiceNotification()
            }
        }
        viewModelScope.launch {
            transport.peerStates.collect { map ->
                _uiState.update { it.copy(peerConnections = map) }
            }
        }
        viewModelScope.launch {
            transport.peerActivity.collect { map ->
                _uiState.update { it.copy(peerActivity = map) }
            }
        }
        viewModelScope.launch {
            transport.networkSnapshot.collect { snap ->
                _uiState.update { it.copy(networkSnapshot = snap) }
            }
        }
        viewModelScope.launch {
            transport.rateLimitStats.collect { stats ->
                _uiState.update { it.copy(rateLimitStats = stats) }
            }
        }
        viewModelScope.launch {
            audio.micLevel.collect { lvl ->
                _uiState.update { it.copy(micLevel = lvl) }
            }
        }
        viewModelScope.launch {
            audio.playingDropId.collect { id ->
                _uiState.update { it.copy(playingDropId = id) }
            }
        }
        viewModelScope.launch {
            transport.incomingAudioFrames.collect { frame ->
                val senderName = peerRepo.findById(frame.peerId)?.callsign ?: "Friend"
                val grpName = frame.groupId?.let { gid -> _uiState.value.groups.firstOrNull { it.groupId == gid }?.name }
                audio.onIncomingAudio(frame, senderName, grpName)
            }
        }
        viewModelScope.launch {
            transport.incomingTextMessages.collect { msg ->
                val name = peerRepo.findById(msg.peerId)?.callsign ?: "Friend"
                val inForeground = audio.isAppInForeground && !_uiState.value.isDndEnabled
                textStore.saveMessage(
                    peerId = msg.peerId,
                    peerCallsign = name,
                    body = msg.body,
                    direction = TextMessageItem.DIRECTION_INCOMING,
                    status = TextMessageItem.STATUS_RECEIVED,
                    id = msg.messageId,
                    createdAtMs = msg.createdAtMs,
                    isRead = inForeground && isTextPanelOpen && (msg.groupId == _uiState.value.selectedGroupId || (msg.groupId == null && msg.peerId == _uiState.value.selectedPeerId)),
                    groupId = msg.groupId
                )
                refreshMessagesForSelected()
                if (inForeground) {
                    soundEngine.playIncoming()
                    if (msg.peerId != _uiState.value.selectedPeerId || msg.groupId != _uiState.value.selectedGroupId) {
                        _events.tryEmit("$name: ${msg.body.take(48)}")
                    }
                } else {
                    val grpName = msg.groupId?.let { gid -> _uiState.value.groups.firstOrNull { it.groupId == gid }?.name }
                    CoalescedNotifier.notifyMessage(appContext, msg.groupId ?: msg.peerId, grpName ?: name, isVoice = false)
                }
            }
        }
        viewModelScope.launch {
            transport.incomingVoiceDrops.collect { drop ->
                val name = peerRepo.findById(drop.peerId)?.callsign ?: "Friend"
                val grpName = drop.groupName ?: drop.groupId?.let { gid -> _uiState.value.groups.firstOrNull { it.groupId == gid }?.name }
                val saved = dropStore.saveFrames(
                    peerId = drop.peerId,
                    peerCallsign = name,
                    codec = drop.codec,
                    sampleRateHz = VoiceCodec.SAMPLE_RATE_HZ,
                    frames = drop.frames,
                    durationMs = drop.durationMs,
                    direction = VoiceDropItem.DIRECTION_INCOMING,
                    initialStatus = VoiceDropItem.STATUS_RECEIVED,
                    id = drop.dropId,
                    isRead = false,
                    groupId = drop.groupId,
                    groupName = grpName
                )
                if (saved != null) {
                    refreshVoiceDrops()
                    audio.onIncomingVoiceDropSaved(saved)
                    if (audio.isAppInForeground && !_uiState.value.isDndEnabled) {
                        _events.tryEmit("Playing voice message from ${grpName ?: name}")
                    }
                }
            }
        }
        viewModelScope.launch {
            transport.incomingControlEnvelopes.collect { env ->
                handleIncomingControl(env)
            }
        }
        viewModelScope.launch {
            transport.mutualPresenceEvents.collect { peerId ->
                flushQueueForPeer(peerId)
                flushPendingPairEnvelopes()
            }
        }
        viewModelScope.launch {
            // Queued PAIR_ACK / PAIR_ACTIVE travel to peers who are not pinned yet, so no
            // mutual-presence event will ever fire for them: retry on a steady timer.
            while (true) {
                val stillPending = flushPendingPairEnvelopesNow()
                delay(if (stillPending) 12_000L else 3_000L)
            }
        }
        refreshVoiceDrops()
        refreshMessagesForSelected()
        pushLocalActivity()
    }

    private fun pushLocalActivity() {
        val st = _uiState.value
        val activity = when {
            st.isDndEnabled -> PeerActivity.BUSY
            audio.isAppInForeground -> PeerActivity.ONLINE
            else -> PeerActivity.IDLE
        }
        transport.setLocalActivity(activity)
    }

    fun setTextPanelOpen(open: Boolean) {
        isTextPanelOpen = open
        if (open) markSelectedChannelRead()
    }

    fun markSelectedChannelRead() {
        val st = _uiState.value
        val chKey = st.selectedGroupId ?: st.selectedPeerId
        if (chKey.isBlank()) return
        CoalescedNotifier.clearChannel(appContext, chKey)
        viewModelScope.launch {
            textStore.markChannelRead(st.selectedPeerId.takeIf { st.selectedGroupId == null }, st.selectedGroupId)
            refreshMessagesForSelected()
        }
    }

    val radioVolumeStream: StateFlow<Int> get() = audio.volumeStream

    fun setAppInForeground(inForeground: Boolean) {
        audio.setAppInForeground(inForeground)
        pushLocalActivity()
        if (inForeground) {
            val chKey = _uiState.value.selectedGroupId ?: _uiState.value.selectedPeerId
            if (chKey.isNotBlank()) CoalescedNotifier.clearChannel(appContext, chKey)
        }
    }

    fun completeOnboarding(callsign: String) {
        val clean = callsign.trim().take(24)
        if (clean.isEmpty()) return
        prefs.edit().putString("callsign", clean).apply()
        _uiState.update { it.copy(callsign = clean, onboarded = true, identity = keystore.localIdentity()) }
    }

    fun onPeerPaired(peer: PairedPeer) {
        peerRepo.save(peer)
        if (_uiState.value.selectedPeerId.isBlank() && _uiState.value.selectedGroupId == null) {
            selectPeer(peer.peerId)
        }
        viewModelScope.launch {
            transport.connectToPeer(peer.peerId, timeoutMs = 4_000L)
            transport.refreshPresenceNow()
        }
        _events.tryEmit("Paired with ${peer.callsign}.")
    }

    fun renamePeer(peerId: String, newName: String) = peerRepo.rename(peerId, newName)

    fun toggleBlockPeer(peerId: String) {
        val peer = peerRepo.findById(peerId) ?: return
        val next = !peer.isBlocked
        peerRepo.setBlocked(peerId, next)
        if (next) transport.closePeer(peerId)
        _events.tryEmit(if (next) "Blocked ${peer.callsign}." else "Unblocked ${peer.callsign}.")
    }

    fun unpairPeer(peerId: String) {
        val name = peerRepo.findById(peerId)?.callsign ?: "Friend"
        transport.closePeer(peerId)
        peerRepo.remove(peerId)
        _events.tryEmit("Removed $name from this phone.")
    }

    fun selectPeer(peerId: String) {
        prefs.edit().putString("voice_recipient_id", peerId).remove("selected_group_id").apply()
        _uiState.update { it.copy(selectedPeerId = peerId, selectedGroupId = null) }
        CoalescedNotifier.clearChannel(appContext, peerId)
        viewModelScope.launch {
            textStore.markChannelRead(peerId, null)
            refreshMessagesForSelected()
            if (peerId.isNotBlank()) transport.connectToPeer(peerId, timeoutMs = 3_500L)
        }
    }

    fun selectGroup(groupId: String) {
        prefs.edit().putString("selected_group_id", groupId).apply()
        _uiState.update { it.copy(selectedGroupId = groupId) }
        CoalescedNotifier.clearChannel(appContext, groupId)
        viewModelScope.launch {
            textStore.markChannelRead(null, groupId)
            refreshMessagesForSelected()
            val members = groupRepo.groups.value.firstOrNull { it.groupId == groupId }?.members.orEmpty()
            members.filter { it.isPinned && it.memberEndpointId != myEndpointId() }.forEach { m ->
                launch { transport.connectToPeer(m.memberEndpointId, timeoutMs = 3_000L) }
            }
        }
    }

    private fun myEndpointId(): String = keystore.localIdentity().ed25519FingerprintHex

    // ---- 1. Signed Contact Vouching (NO silent auto-trust!) ----

    fun sendVouch(subjectPeerId: String, recipientPeerIds: List<String>) {
        val subject = peerRepo.findById(subjectPeerId) ?: return
        val recipients = recipientPeerIds.distinct().filter { it != subjectPeerId }
        if (recipients.isEmpty()) return
        val myCallsign = _uiState.value.callsign.ifBlank { "Friend" }
        val relayHint = _uiState.value.networkSnapshot.relayUrl.takeIf { it.isNotBlank() }

        viewModelScope.launch {
            var sent = 0
            var queued = 0
            for (recipientId in recipients) {
                val vouchId = UUID.randomUUID().toString()
                val payload = SignedEnvelopes.signVouch(
                    keystore = keystore,
                    vouchId = vouchId,
                    voucherCallsign = myCallsign,
                    subjectEndpointId = subject.peerId,
                    subjectEd25519PubB64 = Base64.encodeToString(subject.ed25519PublicKey, Base64.NO_WRAP),
                    subjectX25519PubB64 = Base64.encodeToString(subject.x25519PublicKey, Base64.NO_WRAP),
                    subjectCallsign = subject.callsign,
                    relayHint = relayHint,
                    subjectMldsa44PubB64 = subject.mldsa44PublicKey
                        ?.takeIf { MlDsa44.isValidPublicKey(it) }
                        ?.let { Base64.encodeToString(it, Base64.NO_WRAP) } ?: ""
                )
                val json = payload.toJson()
                val ok = sendOrQueueControl(recipientId, WireEnvelope.VOUCH, json)
                if (ok) sent++ else queued++
                groupRepo.saveVouch(
                    VouchRecordItem(
                        vouchId = vouchId,
                        voucherEndpointId = payload.voucherEndpointId,
                        voucherCallsign = myCallsign,
                        subjectEndpointId = subject.peerId,
                        subjectEd25519PubB64 = payload.subjectEd25519PubB64,
                        subjectX25519PubB64 = payload.subjectX25519PubB64,
                        subjectCallsign = subject.callsign,
                        relayHint = relayHint,
                        issuedAtMs = payload.issuedAtMs,
                        expiresAtMs = payload.expiresAtMs,
                        signatureB64 = payload.signatureB64,
                        direction = VouchRecordItem.DIRECTION_OUTGOING,
                        status = VouchRecordItem.STATUS_PENDING,
                        localAccepted = true,
                        remoteAccepted = false,
                        subjectMldsa44PubB64 = payload.subjectMldsa44PubB64,
                        voucherMldsa44PubB64 = payload.voucherMldsa44PubB64,
                        mldsa44SigB64 = payload.mldsa44SigB64
                    )
                )
            }
            _events.tryEmit("Shared ${subject.callsign}'s signed vouch ($sent sent, $queued queued).")
        }
    }

    fun acceptVouch(vouchId: String) {
        viewModelScope.launch {
            val v = groupRepo.findVouch(vouchId) ?: return@launch
            val updated = groupRepo.updateVouchAcceptance(
                vouchId = vouchId,
                localAccepted = true,
                status = if (v.remoteAccepted) VouchRecordItem.STATUS_ACCEPTED else VouchRecordItem.STATUS_PENDING
            ) ?: return@launch

            val myCallsign = _uiState.value.callsign.ifBlank { "Friend" }
            val acceptEnv = SignedEnvelopes.signVouchAccept(keystore, vouchId, myCallsign, v.voucherEndpointId)
            val json = acceptEnv.toJson()

            // Notify the subject peer directly (one-shot control stream; does NOT open audio yet!)
            val subjectEd = try { Base64.decode(v.subjectEd25519PubB64, Base64.NO_WRAP) } catch (_: Exception) { null }
            val delivered = if (subjectEd != null) {
                transport.sendOneShotPairEnvelope(subjectEd, v.relayHint, WireEnvelope.VOUCH_ACCEPT, json)
            } else false
            if (!delivered) {
                // Also queue via voucher/subject for reliable reconnect flush
                groupRepo.enqueueOutbound(v.subjectEndpointId, WireEnvelope.VOUCH_ACCEPT, json)
            }
            if (updated.localAccepted && updated.remoteAccepted) {
                pinFromMutualVouch(updated)
                _events.tryEmit("You and ${updated.subjectCallsign} are now paired.")
            } else {
                _events.tryEmit("Accepted vouch for ${updated.subjectCallsign}. Waiting for them to accept you too.")
            }
        }
    }

    fun rejectVouch(vouchId: String) {
        viewModelScope.launch {
            groupRepo.updateVouchAcceptance(vouchId, localAccepted = false, status = VouchRecordItem.STATUS_REJECTED)
            _events.tryEmit("Vouch rejected.")
        }
    }

    private fun pinFromMutualVouch(v: VouchRecordItem) {
        val storedPq = v.subjectMldsa44PubB64.takeIf { it.isNotBlank() }?.let {
            try { Base64.decode(it, Base64.NO_WRAP) } catch (_: Exception) { null }
        }?.takeIf { MlDsa44.isValidPublicKey(it) }
        val existingPeer = peerRepo.findById(v.subjectEndpointId)
        if (existingPeer != null) {
            if (existingPeer.mldsa44PublicKey == null && storedPq != null) {
                peerRepo.save(existingPeer.copy(mldsa44PublicKey = storedPq))
            }
            return
        }
        val edPub = try { Base64.decode(v.subjectEd25519PubB64, Base64.NO_WRAP) } catch (_: Exception) { return }
        val xPub = try { Base64.decode(v.subjectX25519PubB64, Base64.NO_WRAP) } catch (_: Exception) { return }
        if (edPub.size != 32 || xPub.size != 32) return
        val pqPub = storedPq
        val shared = try { keystore.x25519Agree(xPub) } catch (_: Exception) { return }
        peerRepo.save(
            PairedPeer(
                peerId = v.subjectEndpointId,
                callsign = v.subjectCallsign,
                ed25519PublicKey = edPub,
                x25519PublicKey = xPub,
                sharedSecret = shared,
                lastKnownEndpoint = null,
                mldsa44PublicKey = pqPub
            )
        )
    }

    // ---- 2. Group Creation & Direct Roster Updates ----

    fun createGroup(name: String, friendPeerIds: List<String>) {
        val myId = myEndpointId()
        val myCallsign = _uiState.value.callsign.ifBlank { "Me" }
        val pinnedPairs = friendPeerIds.distinct().mapNotNull { pid ->
            peerRepo.findById(pid)?.takeIf { !it.isBlocked }?.let { it.peerId to it.callsign }
        }
        viewModelScope.launch {
            val group = groupRepo.createGroup(name, myId, myCallsign, pinnedPairs) ?: return@launch
            selectGroup(group.groupId)
            val roster = group.members.map {
                SignedEnvelopes.RosterMember(it.memberEndpointId, it.callsign, it.syncState, it.isAdmin)
            }
            for ((friendId, _) in pinnedPairs) {
                val env = SignedEnvelopes.signGroupEnvelope(
                    keystore = keystore,
                    tag = GroupEnvelopeTags.ADD_V2,
                    groupId = group.groupId,
                    groupName = group.name,
                    senderCallsign = myCallsign,
                    targetEndpointId = friendId,
                    members = roster
                )
                val ok = sendOrQueueControl(friendId, WireEnvelope.GROUP_MEMBER_ADD, env.toJson())
                groupRepo.setMemberSyncState(
                    group.groupId,
                    friendId,
                    if (ok) GroupMemberItem.SYNC_PENDING_ACCEPT else GroupMemberItem.SYNC_QUEUED
                )
            }
            _events.tryEmit("Group '${group.name}' created (${pinnedPairs.size} invited).")
        }
    }

    fun addFriendToGroup(groupId: String, friendPeerId: String) {
        val friend = peerRepo.findById(friendPeerId)?.takeIf { !it.isBlocked } ?: return
        val group = _uiState.value.groups.firstOrNull { it.groupId == groupId } ?: return
        val myCallsign = _uiState.value.callsign.ifBlank { "Me" }

        viewModelScope.launch {
            val inserted = groupRepo.addPinnedFriendToGroup(
                groupId = groupId,
                friendEndpointId = friend.peerId,
                friendCallsign = friend.callsign,
                initialSyncState = GroupMemberItem.SYNC_QUEUED
            )
            if (!inserted) {
                _events.tryEmit("Only paired friends can be added to a group.")
                return@launch
            }
            val updatedGroup = groupRepo.groups.value.firstOrNull { it.groupId == groupId } ?: group
            val roster = updatedGroup.members.map {
                SignedEnvelopes.RosterMember(it.memberEndpointId, it.callsign, it.syncState, it.isAdmin)
            }
            // Send GROUP_MEMBER_ADD to the newly added friend
            val addEnv = SignedEnvelopes.signGroupEnvelope(
                keystore = keystore,
                tag = GroupEnvelopeTags.ADD_V2,
                groupId = updatedGroup.groupId,
                groupName = updatedGroup.name,
                senderCallsign = myCallsign,
                targetEndpointId = friend.peerId,
                members = roster
            )
            val addSent = sendOrQueueControl(friend.peerId, WireEnvelope.GROUP_MEMBER_ADD, addEnv.toJson())
            groupRepo.setMemberSyncState(
                groupId,
                friend.peerId,
                if (addSent) GroupMemberItem.SYNC_PENDING_ACCEPT else GroupMemberItem.SYNC_QUEUED
            )

            // Send GROUP_ROSTER_UPDATE to existing pinned members
            val myId = myEndpointId()
            val existingMembers = updatedGroup.members.filter {
                it.memberEndpointId != myId && it.memberEndpointId != friend.peerId && it.isPinned
            }
            for (member in existingMembers) {
                val updEnv = SignedEnvelopes.signGroupEnvelope(
                    keystore = keystore,
                    tag = GroupEnvelopeTags.ROSTER_V2,
                    groupId = updatedGroup.groupId,
                    groupName = updatedGroup.name,
                    senderCallsign = myCallsign,
                    targetEndpointId = null,
                    members = roster
                )
                val updSent = sendOrQueueControl(member.memberEndpointId, WireEnvelope.GROUP_ROSTER_UPDATE, updEnv.toJson())
                groupRepo.setMemberSyncState(
                    groupId,
                    member.memberEndpointId,
                    if (updSent) GroupMemberItem.SYNC_SYNCED else GroupMemberItem.SYNC_QUEUED
                )
            }
            _events.tryEmit("Added ${friend.callsign} to '${updatedGroup.name}'.")
        }
    }

    fun acceptGroupInvite(groupId: String) {
        viewModelScope.launch {
            groupRepo.acceptGroupInvite(groupId, myEndpointId())
            _events.tryEmit("Joined group channel.")
        }
    }

    fun leaveGroup(groupId: String) {
        viewModelScope.launch {
            groupRepo.leaveOrDeleteGroup(groupId)
            if (_uiState.value.selectedGroupId == groupId) {
                _uiState.update { it.copy(selectedGroupId = null) }
            }
            _events.tryEmit("Left group.")
        }
    }

    private suspend fun sendOrQueueControl(recipientPeerId: String, type: Byte, json: String): Boolean {
        val connected = isPeerLive(recipientPeerId) || transport.connectToPeer(recipientPeerId, timeoutMs = 2_000L)
        if (connected && transport.sendControlEnvelope(recipientPeerId, type, json)) {
            return true
        }
        groupRepo.enqueueOutbound(recipientPeerId, type, json)
        return false
    }

    private suspend fun handleIncomingControl(env: IncomingControlEnvelope) {
        val senderPeer = peerRepo.findById(env.senderPeerId)
        when (env.type) {
            WireEnvelope.VOUCH -> {
                if (senderPeer == null) return
                val payload = SignedEnvelopes.VouchPayload.fromJson(env.payloadJson) ?: return
                if (!SignedEnvelopes.verifyVouch(payload, senderPeer.ed25519PublicKey, senderPeer.mldsa44PublicKey)) {
                    Log.w("Klick", "rejected_invalid_vouch_sig from=${env.senderPeerId.take(8)}")
                    return
                }
                groupRepo.saveVouch(
                    VouchRecordItem(
                        vouchId = payload.vouchId,
                        voucherEndpointId = payload.voucherEndpointId,
                        voucherCallsign = senderPeer.callsign,
                        subjectEndpointId = payload.subjectEndpointId,
                        subjectEd25519PubB64 = payload.subjectEd25519PubB64,
                        subjectX25519PubB64 = payload.subjectX25519PubB64,
                        subjectCallsign = payload.subjectCallsign,
                        relayHint = payload.relayHint,
                        issuedAtMs = payload.issuedAtMs,
                        expiresAtMs = payload.expiresAtMs,
                        signatureB64 = payload.signatureB64,
                        direction = VouchRecordItem.DIRECTION_INCOMING,
                        status = VouchRecordItem.STATUS_PENDING,
                        localAccepted = false,
                        remoteAccepted = false,
                        subjectMldsa44PubB64 = payload.subjectMldsa44PubB64,
                        voucherMldsa44PubB64 = payload.voucherMldsa44PubB64,
                        mldsa44SigB64 = payload.mldsa44SigB64
                    )
                )
                _events.tryEmit("${senderPeer.callsign} vouched for ${payload.subjectCallsign}. Review in Connections.")
            }
            WireEnvelope.VOUCH_ACCEPT -> {
                val payload = SignedEnvelopes.VouchAcceptPayload.fromJson(env.payloadJson) ?: return
                if (!SignedEnvelopes.verifyVouchAccept(payload)) return
                val existing = groupRepo.findVouch(payload.vouchId)
                if (existing != null) {
                    // Enrich with the acceptor's hybrid key from their signed acceptance (bound by verifyVouchAccept).
                    if (existing.subjectMldsa44PubB64.isBlank() &&
                        payload.acceptorMldsa44PubB64.isNotBlank() &&
                        existing.subjectEndpointId.equals(payload.acceptorEndpointId, ignoreCase = true)
                    ) {
                        groupRepo.saveVouch(existing.copy(subjectMldsa44PubB64 = payload.acceptorMldsa44PubB64))
                    }
                    val updated = groupRepo.updateVouchAcceptance(
                        vouchId = existing.vouchId,
                        remoteAccepted = true,
                        status = if (existing.localAccepted) VouchRecordItem.STATUS_ACCEPTED else VouchRecordItem.STATUS_PENDING
                    )
                    if (updated != null && updated.localAccepted && updated.remoteAccepted) {
                        pinFromMutualVouch(updated)
                        _events.tryEmit("You and ${updated.subjectCallsign} are now paired.")
                    }
                } else {
                    // Record incoming acceptance so when local user also taps Accept it completes cleanly
                    groupRepo.saveVouch(
                        VouchRecordItem(
                            vouchId = payload.vouchId,
                            voucherEndpointId = payload.voucherEndpointId,
                            voucherCallsign = "Mutual friend",
                            subjectEndpointId = payload.acceptorEndpointId,
                            subjectEd25519PubB64 = payload.acceptorEd25519PubB64,
                            subjectX25519PubB64 = payload.acceptorX25519PubB64,
                            subjectCallsign = payload.acceptorCallsign,
                            relayHint = null,
                            issuedAtMs = payload.issuedAtMs,
                            expiresAtMs = payload.issuedAtMs + SignedEnvelopes.VOUCH_TTL_MS,
                            signatureB64 = payload.signatureB64,
                            direction = VouchRecordItem.DIRECTION_INCOMING,
                            status = VouchRecordItem.STATUS_PENDING,
                            localAccepted = false,
                            remoteAccepted = true,
                            subjectMldsa44PubB64 = payload.acceptorMldsa44PubB64,
                            mldsa44SigB64 = payload.mldsa44SigB64
                        )
                    )
                    _events.tryEmit("${payload.acceptorCallsign} accepted a vouch for you. Tap Accept in Connections to pair.")
                }
            }
            WireEnvelope.GROUP_MEMBER_ADD -> {
                if (senderPeer == null) return
                val payload = SignedEnvelopes.GroupEnvelopePayload.fromJson(env.payloadJson) ?: return
                val tag = if (payload.isHybrid) GroupEnvelopeTags.ADD_V2 else GroupEnvelopeTags.LEGACY_ADD_V1
                if (!SignedEnvelopes.verifyGroupEnvelope(tag, payload, senderPeer.ed25519PublicKey, senderPeer.mldsa44PublicKey)) {
                    Log.w("Klick", "rejected_invalid_group_add_sig from=${env.senderPeerId.take(8)}")
                    return
                }
                groupRepo.applyIncomingGroupInvite(payload)
                _events.tryEmit("${senderPeer.callsign} added you to group '${payload.groupName}'.")
            }
            WireEnvelope.GROUP_ROSTER_UPDATE -> {
                if (senderPeer == null) return
                val payload = SignedEnvelopes.GroupEnvelopePayload.fromJson(env.payloadJson) ?: return
                val tag = if (payload.isHybrid) GroupEnvelopeTags.ROSTER_V2 else GroupEnvelopeTags.LEGACY_ROSTER_V1
                if (!SignedEnvelopes.verifyGroupEnvelope(tag, payload, senderPeer.ed25519PublicKey, senderPeer.mldsa44PublicKey)) {
                    Log.w("Klick", "rejected_invalid_roster_sig from=${env.senderPeerId.take(8)}")
                    return
                }
                groupRepo.applyRosterUpdate(payload)
            }
            WireEnvelope.PAIR_ACK -> {
                val ack = KlickConnectProtocol.PairAckPayload.fromJson(env.payloadJson) ?: return
                val myIdHex = KlickConnectProtocol.endpointIdHexFromEd25519(keystore.localIdentity().ed25519PublicKey)
                if (!ack.senderId.equals(myIdHex, ignoreCase = true)) return
                if (!KlickConnectProtocol.verifyPairAck(ack)) {
                    Log.w("Klick", "rejected_invalid_pair_ack nonce=${ack.nonce.take(6)}")
                    return
                }
                val invite = connectRepo.findOutboundByNonce(ack.nonce) ?: return
                if (ack.exp != invite.expSec) return
                // Atomic single-use lock: first valid PAIR_ACK wins; any racers are rejected!
                val locked = connectRepo.lockInviteOnFirstAck(ack)
                if (!locked) {
                    Log.i("Klick", "pair_ack_racer_rejected nonce=${ack.nonce.take(6)}")
                    return
                }
                _events.tryEmit("${ack.receiverCs} (${ack.receiverShortHash}) accepted your link! Confirm in Share Link.")
            }
            WireEnvelope.PAIR_ACTIVE -> {
                val active = KlickConnectProtocol.PairActivePayload.fromJson(env.payloadJson) ?: return
                val myIdHex = KlickConnectProtocol.endpointIdHexFromEd25519(keystore.localIdentity().ed25519PublicKey)
                if (!active.receiverId.equals(myIdHex, ignoreCase = true)) return
                if (!KlickConnectProtocol.verifyPairActive(active)) {
                    Log.w("Klick", "rejected_invalid_pair_active nonce=${active.nonce.take(6)}")
                    return
                }
                val pending = connectRepo.findPendingMutualByNonce(active.nonce) ?: return
                if (pending.state != PendingMutualItem.STATE_PENDING_MUTUAL &&
                    pending.state != PendingMutualItem.STATE_EXPIRED
                ) return
                if (active.exp != pending.expSec) return
                if (!active.senderId.equals(pending.senderId, ignoreCase = true)) return

                val edPub = app.klick.crypto.CryptoPrimitives.fromHex(active.senderId) ?: return
                val xPub = try { Base64.decode(active.senderX25519B64, Base64.NO_WRAP) } catch (_: Exception) { return }
                if (edPub.size != 32 || xPub.size != 32) return
                val pqPub = active.senderMldsa44PubB64.takeIf { it.isNotBlank() }?.let {
                    try { Base64.decode(it, Base64.NO_WRAP) } catch (_: Exception) { null }
                }?.takeIf { MlDsa44.isValidPublicKey(it) }
                val shared = try { keystore.x25519Agree(xPub) } catch (_: Exception) { return }
                val peerId = app.klick.crypto.CryptoPrimitives.toHexLower(app.klick.crypto.CryptoPrimitives.sha256(edPub))
                peerRepo.save(
                    PairedPeer(
                        peerId = peerId,
                        callsign = pending.senderCs,
                        ed25519PublicKey = edPub,
                        x25519PublicKey = xPub,
                        sharedSecret = shared,
                        mldsa44PublicKey = pqPub
                    )
                )
                connectRepo.updatePendingMutualState(active.nonce, PendingMutualItem.STATE_CONFIRMED, active.senderX25519B64)
                if (_uiState.value.selectedPeerId.isBlank() && _uiState.value.selectedGroupId == null) {
                    selectPeer(peerId)
                }
                viewModelScope.launch { transport.connectToPeer(peerId, timeoutMs = 4_000L) }
                _events.tryEmit("Connected with ${pending.senderCs} (${pending.senderShortHash})! 1:1 PTT unlocked.")
            }
        }
    }

    // ---- 2b. Timed, Signed URL-to-Connect Flow ----

    fun createConnectInvite(ttlSec: Long, onReady: (ConnectInviteItem) -> Unit) {
        viewModelScope.launch {
            val relay = _uiState.value.networkSnapshot.relayUrl.takeIf { it.isNotBlank() } ?: ""
            val payload = KlickConnectProtocol.createSignedInvite(
                keystore = keystore,
                callsign = _uiState.value.callsign.ifBlank { "FRIEND" },
                ttlSec = ttlSec,
                relayUrl = relay
            )
            val saved = connectRepo.saveOutboundInvite(payload)
            onReady(saved)
        }
    }

    fun qrCompanionCode(invite: ConnectInviteItem): String? {
        val idHex = KlickConnectProtocol.endpointIdHexFromEd25519(keystore.localIdentity().ed25519PublicKey)
        return KlickConnectProtocol.createLegacyCompanionCode(
            keystore = keystore,
            idHex = idHex,
            callsign = invite.callsign,
            iat = invite.iatSec,
            exp = invite.expSec,
            nonce = invite.nonce,
            relayUrl = invite.relayUrl
        ) ?: invite.urlScheme.takeIf { it.startsWith(KlickConnectProtocol.LEGACY_CODE_PREFIX) }
    }

    fun confirmInviteAck(nonce: String) {
        viewModelScope.launch {
            val invite = connectRepo.findOutboundByNonce(nonce) ?: return@launch
            if (invite.state != ConnectInviteItem.STATE_LOCKED_ACK_RECEIVED) return@launch
            val recIdHex = invite.lockedReceiverId ?: return@launch
            val recCs = invite.lockedReceiverCs ?: "FRIEND"
            val recXPubB64 = invite.lockedReceiverX25519B64 ?: return@launch
            val edPub = app.klick.crypto.CryptoPrimitives.fromHex(recIdHex) ?: return@launch
            val xPub = try { Base64.decode(recXPubB64, Base64.NO_WRAP) } catch (_: Exception) { return@launch }
            if (edPub.size != 32 || xPub.size != 32) return@launch

            val shared = try { keystore.x25519Agree(xPub) } catch (_: Exception) { return@launch }
            val peerId = app.klick.crypto.CryptoPrimitives.toHexLower(app.klick.crypto.CryptoPrimitives.sha256(edPub))
            val lockedAckParsed = invite.lockedAckJson?.let { KlickConnectProtocol.PairAckPayload.fromJson(it) }
            val pqPub = lockedAckParsed?.receiverMldsa44PubB64?.takeIf { it.isNotBlank() }?.let {
                try { Base64.decode(it, Base64.NO_WRAP) } catch (_: Exception) { null }
            }?.takeIf { MlDsa44.isValidPublicKey(it) }
            peerRepo.save(
                PairedPeer(
                    peerId = peerId,
                    callsign = recCs,
                    ed25519PublicKey = edPub,
                    x25519PublicKey = xPub,
                    sharedSecret = shared,
                    mldsa44PublicKey = pqPub
                )
            )
            connectRepo.updateOutboundState(nonce, ConnectInviteItem.STATE_CONFIRMED)

            // Send signed PAIR_ACTIVE bound to (nonce, exp, senderId, receiverId)
            val pairActive = KlickConnectProtocol.signPairActive(
                keystore = keystore,
                nonce = nonce,
                exp = invite.expSec,
                receiverId = recIdHex,
                senderCallsign = _uiState.value.callsign.ifBlank { "FRIEND" }
            )
            val activeJson = pairActive.toJson()
            // The receiver's relay (captured in their PAIR_ACK) is how we can reach them.
            val lockedAck = invite.lockedAckJson?.let { KlickConnectProtocol.PairAckPayload.fromJson(it) }
            val receiverRelay = lockedAck?.receiverRelay?.takeIf { it.isNotBlank() }
            val sent = transport.sendOneShotPairEnvelope(
                targetEd25519Pub = edPub,
                relayHint = receiverRelay,
                type = WireEnvelope.PAIR_ACTIVE,
                payloadJson = activeJson
            )
            if (!sent) {
                connectRepo.enqueuePairEnvelopeUntilExp(recIdHex, WireEnvelope.PAIR_ACTIVE, activeJson, invite.expSec)
            }
            if (_uiState.value.selectedPeerId.isBlank() && _uiState.value.selectedGroupId == null) {
                selectPeer(peerId)
            }
            transport.connectToPeer(peerId, timeoutMs = 4_000L)
            _events.tryEmit("Confirmed $recCs (${invite.lockedReceiverShortHash ?: ""})! 1:1 PTT unlocked.")
        }
    }

    fun rejectInviteAck(nonce: String) {
        viewModelScope.launch {
            connectRepo.updateOutboundState(nonce, ConnectInviteItem.STATE_REJECTED)
            _events.tryEmit("Invite confirmation rejected.")
        }
    }

    private fun flushPendingPairEnvelopes() {
        viewModelScope.launch { flushPendingPairEnvelopesNow() }
    }

    private suspend fun flushPendingPairEnvelopesNow(): Boolean {
        if (!pairFlushBusy.compareAndSet(false, true)) return true
        var remaining = false
        try {
            val pending = connectRepo.pendingPairEnvelopes()
            for (env in pending) {
                val targetEd = CryptoPrimitives.fromHex(env.recipientPeerId) ?: continue
                if (targetEd.size != 32) continue
                connectRepo.markOutboundEnvelopeStatus(env.queueId, OutboundQueueItem.STATUS_SENDING)
                val ok = transport.sendOneShotPairEnvelope(
                    targetEd25519Pub = targetEd,
                    relayHint = relayHintForQueuedEnvelope(env),
                    type = env.envelopeType,
                    payloadJson = env.payloadJson
                )
                connectRepo.markOutboundEnvelopeStatus(
                    env.queueId,
                    if (ok) OutboundQueueItem.STATUS_SENT else OutboundQueueItem.STATUS_QUEUED
                )
                if (!ok) remaining = true
            }
        } catch (_: Exception) {
            remaining = true
        } finally {
            pairFlushBusy.set(false)
        }
        return remaining
    }

    private suspend fun relayHintForQueuedEnvelope(env: OutboundQueueItem): String? {
        val hint = try {
            when (env.envelopeType) {
                WireEnvelope.PAIR_ACK -> {
                    val ack = KlickConnectProtocol.PairAckPayload.fromJson(env.payloadJson)
                    ack?.let { connectRepo.findPendingMutualByNonce(it.nonce)?.relayUrl }
                }
                WireEnvelope.PAIR_ACTIVE -> {
                    val active = KlickConnectProtocol.PairActivePayload.fromJson(env.payloadJson)
                    val invite = active?.let { connectRepo.findOutboundByNonce(it.nonce) }
                    val ack = invite?.lockedAckJson?.let { KlickConnectProtocol.PairAckPayload.fromJson(it) }
                    ack?.receiverRelay
                }
                else -> null
            }
        } catch (_: Exception) {
            null
        }
        return hint?.takeIf { it.isNotBlank() }
    }

    // ---- 3. Audio PTT & Text Send (1:1 or Group Mesh Fan-Out) ----

    fun setAudioCaptureEnabled(enabled: Boolean) = audio.setCaptureEnabled(enabled)

    fun startPtt() {
        val st = _uiState.value
        val myCallsign = st.callsign.ifBlank { "Me" }
        val groupId = st.selectedGroupId
        if (groupId != null) {
            val group = st.groups.firstOrNull { it.groupId == groupId } ?: return
            val myId = myEndpointId()
            val targets = group.members.filter { it.memberEndpointId != myId && it.isPinned }.map { it.memberEndpointId }
            _uiState.update { it.copy(isPttActive = true) }
            audio.startPtt(targets, group.name, myCallsign, group.groupId, group.name)
        } else {
            val peerId = st.selectedPeerId
            val name = peerRepo.findById(peerId)?.callsign ?: "Local Drop"
            val targets = if (peerId.isNotBlank()) listOf(peerId) else emptyList()
            _uiState.update { it.copy(isPttActive = true) }
            audio.startPtt(targets, name, myCallsign, null, null)
        }
    }

    fun stopPtt() {
        _uiState.update { it.copy(isPttActive = false) }
        audio.stopPtt()
    }

    fun sendTextMessage(rawText: String) {
        val clean = rawText.trim().take(1000)
        if (clean.isEmpty()) return
        val st = _uiState.value
        val myCallsign = st.callsign.ifBlank { "Me" }
        val groupId = st.selectedGroupId

        if (groupId != null) {
            val group = st.groups.firstOrNull { it.groupId == groupId } ?: return
            val myId = myEndpointId()
            val targets = group.members.filter { it.memberEndpointId != myId && it.isPinned }.map { it.memberEndpointId }
            viewModelScope.launch {
                val saved = textStore.saveMessage(
                    peerId = groupId,
                    peerCallsign = myCallsign,
                    body = clean,
                    direction = TextMessageItem.DIRECTION_OUTGOING,
                    status = TextMessageItem.STATUS_QUEUED,
                    isRead = true,
                    groupId = groupId,
                    deliveredCount = 0,
                    totalRecipients = targets.size
                ) ?: return@launch
                refreshMessagesForSelected()

                var sent = 0
                for (pid in targets) {
                    val connected = isPeerLive(pid) || transport.connectToPeer(pid, timeoutMs = 2_000L)
                    val ok = connected && transport.sendTextMessage(pid, saved.id, saved.body, saved.createdAtEpochMs, groupId)
                    textStore.recordMemberDelivery(saved.id, groupId, pid, if (ok) TextMessageItem.STATUS_SENT else TextMessageItem.STATUS_QUEUED)
                    if (ok) sent++
                }
                refreshMessagesForSelected()
                if (sent > 0) {
                    soundEngine.playAck()
                    transport.recordQueueFlushed(sent)
                } else {
                    _events.tryEmit("Offline • Queued for ${group.name}.")
                }
            }
            return
        }

        val peerId = st.selectedPeerId
        if (peerId.isBlank()) {
            _events.tryEmit("Pair and select a friend or group first.")
            return
        }
        val callsign = peerRepo.findById(peerId)?.callsign ?: "Friend"
        viewModelScope.launch {
            val saved = textStore.saveMessage(
                peerId = peerId,
                peerCallsign = callsign,
                body = clean,
                direction = TextMessageItem.DIRECTION_OUTGOING,
                status = TextMessageItem.STATUS_QUEUED,
                isRead = true
            )
            if (saved == null) {
                _events.tryEmit("Could not save encrypted message locally.")
                return@launch
            }
            refreshMessagesForSelected()

            val connected = isPeerLive(peerId) || transport.connectToPeer(peerId, timeoutMs = 2_000L)
            if (!connected) {
                _events.tryEmit("Offline • Queued message for $callsign.")
                return@launch
            }
            textStore.updateStatus(saved.id, TextMessageItem.STATUS_SENDING)
            refreshMessagesForSelected()
            val ok = transport.sendTextMessage(peerId, saved.id, saved.body, saved.createdAtEpochMs)
            textStore.updateStatus(saved.id, if (ok) TextMessageItem.STATUS_SENT else TextMessageItem.STATUS_FAILED)
            refreshMessagesForSelected()
            if (ok) {
                soundEngine.playAck()
                transport.recordQueueFlushed(1)
            }
        }
    }

    fun toggleDnd(enabled: Boolean) {
        _uiState.update { it.copy(isDndEnabled = enabled) }
        audio.setDndEnabled(enabled)
        pushLocalActivity()
    }

    fun refreshVoiceDrops() {
        viewModelScope.launch {
            val list = dropStore.listAll()
            _uiState.update { it.copy(voiceDrops = list) }
        }
    }

    fun refreshMessagesForSelected() {
        val st = _uiState.value
        val gid = st.selectedGroupId
        val pid = st.selectedPeerId
        if (gid == null && pid.isBlank()) {
            _uiState.update { it.copy(messages = emptyList()) }
            return
        }
        viewModelScope.launch {
            val list = if (gid != null) textStore.listForGroup(gid) else textStore.listForPeer(pid)
            _uiState.update { it.copy(messages = list) }
        }
    }

    fun toggleDropPlayback(item: VoiceDropItem) = audio.toggleDropPlayback(item)

    fun deleteDrop(id: String) {
        viewModelScope.launch {
            if (_uiState.value.playingDropId == id) audio.stopDropPlayback()
            dropStore.deleteDrop(id)
            refreshVoiceDrops()
        }
    }

    fun purgeAllVoiceDrops() {
        audio.stopDropPlayback()
        viewModelScope.launch {
            dropStore.purgeAll()
            _uiState.update { it.copy(voiceDrops = emptyList(), messages = emptyList()) }
            _events.tryEmit("All local voice drops & text history purged.")
        }
    }

    fun setSoundPack(pack: RadioSoundPack) {
        prefs.edit().putString("sound_pack", pack.name).apply()
        soundEngine.soundPack = pack
        _uiState.update { it.copy(soundPack = pack) }
        if (pack != RadioSoundPack.SILENT) {
            soundEngine.playCue(RadioCueType.PTT_START, pack)
        }
    }

    fun setSquelchTailEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("squelch_tail_enabled", enabled).apply()
        soundEngine.squelchTailEnabled = enabled
        _uiState.update { it.copy(squelchTailEnabled = enabled) }
        if (_uiState.value.soundPack != RadioSoundPack.SILENT) {
            soundEngine.playCue(RadioCueType.PTT_END, squelchTail = enabled)
        }
    }

    fun setRogerBeepEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("roger_beep_enabled", enabled).apply()
        soundEngine.rogerBeepEnabled = enabled
        _uiState.update { it.copy(rogerBeepEnabled = enabled) }
        if (_uiState.value.soundPack != RadioSoundPack.SILENT) {
            soundEngine.playCue(RadioCueType.PTT_END, rogerBeep = enabled)
        }
    }

    fun previewSoundPack(pack: RadioSoundPack) {
        soundEngine.playCue(RadioCueType.PTT_END, pack)
    }

    fun previewRadioCue(cue: RadioCueType) {
        soundEngine.playCue(cue)
    }

    fun setHeartbeatMode(mode: HeartbeatMode) {
        _uiState.update { it.copy(heartbeatMode = mode) }
        if (_uiState.value.serviceRunning) pushServiceNotification()
    }

    fun setDevRelayOverride(url: String) {
        val clean = url.trim()
        prefs.edit().putString("dev_relay_override", clean).apply()
        transport.setCustomRelayOverride(clean)
        _uiState.update { it.copy(devRelayOverride = clean) }
        _events.tryEmit(if (clean.isEmpty()) "Restored default presets::N0 global relays." else "Dev relay override set.")
    }

    fun startForegroundService() {
        prefs.edit().putBoolean("service_enabled", true).apply()
        _uiState.update { it.copy(serviceRunning = true) }
        try {
            appContext.startForegroundService(serviceIntent(KlickForegroundService.ACTION_START))
        } catch (_: Exception) {
            _uiState.update { it.copy(serviceRunning = false) }
            _events.tryEmit("Could not start background radio service.")
        }
        KlickTileService.refresh(appContext)
    }

    fun stopForegroundService() {
        prefs.edit().putBoolean("service_enabled", false).apply()
        _uiState.update { it.copy(serviceRunning = false) }
        appContext.stopService(Intent(appContext, KlickForegroundService::class.java))
        KlickTileService.refresh(appContext)
    }

    fun reconnectNow() {
        viewModelScope.launch {
            transport.onNetworkChanged("Manual refresh")
            val sel = _uiState.value.selectedPeerId
            if (sel.isNotBlank()) transport.connectToPeer(sel, timeoutMs = 4_000L)
        }
        _events.tryEmit("Refreshing connection…")
    }

    suspend fun createEncryptedBackup(passphrase: String): String = withContext(Dispatchers.Default) {
        val json = BackupManager.buildBackupJson(_uiState.value.callsign, keystore, peerRepo.listAll())
        BackupManager.exportEncryptedBackup(passphrase.toCharArray(), json)
    }

    suspend fun restoreEncryptedBackup(passphrase: String, content: String): Boolean =
        withContext(Dispatchers.Default) {
            val json = BackupManager.importEncryptedBackup(passphrase.toCharArray(), content) ?: return@withContext false
            val restored = BackupManager.parseBackupJson(json) ?: return@withContext false
            keystore.importIdentitySeeds(restored.ed25519Seed, restored.x25519Private, restored.mldsa44Private)
            peerRepo.replaceAllFromBackup(restored.peers)
            prefs.edit().putString("callsign", restored.callsign).apply()
            _uiState.update {
                it.copy(callsign = restored.callsign, onboarded = true, identity = keystore.localIdentity())
            }
            true
        }

    private fun isPeerLive(peerId: String): Boolean =
        transport.peerStates.value[peerId]?.state?.let {
            it == TransportState.DIRECT_P2P || it == TransportState.ENCRYPTED_RELAY
        } ?: false

    private fun flushQueueForPeer(peerId: String) {
        viewModelScope.launch {
            val pendingDrops = dropStore.pendingOutgoingForPeer(peerId)
            val pendingGroupDrops = dropStore.pendingGroupDropsForMember(peerId)
            val pendingTexts = textStore.pendingOutgoingForPeer(peerId)
            val pendingGroupTexts = textStore.pendingGroupTextsForMember(peerId)
            val pendingControl = groupRepo.pendingOutboundForPeer(peerId)
            if (pendingDrops.isEmpty() && pendingGroupDrops.isEmpty() &&
                pendingTexts.isEmpty() && pendingGroupTexts.isEmpty() && pendingControl.isEmpty()
            ) return@launch
            if (!isPeerLive(peerId) && !transport.connectToPeer(peerId, timeoutMs = 3_500L)) return@launch

            var flushedCount = 0
            // 1. Signed control envelopes (VOUCH, GROUP_MEMBER_ADD, GROUP_ROSTER_UPDATE)
            for (env in pendingControl) {
                groupRepo.updateOutboundStatus(env.queueId, OutboundQueueItem.STATUS_SENDING)
                val ok = transport.sendControlEnvelope(peerId, env.envelopeType, env.payloadJson)
                groupRepo.updateOutboundStatus(
                    env.queueId,
                    if (ok) OutboundQueueItem.STATUS_SENT else OutboundQueueItem.STATUS_FAILED
                )
                if (ok) {
                    flushedCount++
                    if (env.envelopeType == WireEnvelope.GROUP_MEMBER_ADD || env.envelopeType == WireEnvelope.GROUP_ROSTER_UPDATE) {
                        SignedEnvelopes.GroupEnvelopePayload.fromJson(env.payloadJson)?.let { p ->
                            groupRepo.setMemberSyncState(
                                p.groupId,
                                peerId,
                                if (env.envelopeType == WireEnvelope.GROUP_MEMBER_ADD) GroupMemberItem.SYNC_PENDING_ACCEPT else GroupMemberItem.SYNC_SYNCED
                            )
                        }
                    }
                }
            }
            // 2. 1:1 & group text messages
            for (msg in pendingTexts) {
                textStore.updateStatus(msg.id, TextMessageItem.STATUS_SENDING)
                val ok = transport.sendTextMessage(peerId, msg.id, msg.body, msg.createdAtEpochMs)
                textStore.updateStatus(msg.id, if (ok) TextMessageItem.STATUS_SENT else TextMessageItem.STATUS_FAILED)
                if (ok) flushedCount++
            }
            for (msg in pendingGroupTexts) {
                val gid = msg.groupId ?: continue
                val ok = transport.sendTextMessage(peerId, msg.id, msg.body, msg.createdAtEpochMs, gid)
                textStore.recordMemberDelivery(msg.id, gid, peerId, if (ok) TextMessageItem.STATUS_SENT else TextMessageItem.STATUS_FAILED)
                if (ok) flushedCount++
            }
            // 3. 1:1 & group voice drops
            for (item in pendingDrops) {
                dropStore.updateStatus(item.id, VoiceDropItem.STATUS_SENDING)
                val opened = dropStore.openDrop(item.id)
                if (opened == null) { dropStore.updateStatus(item.id, VoiceDropItem.STATUS_FAILED); continue }
                val ok = transport.sendVoiceDrop(peerId, item.id, opened.codec, item.durationMs, opened.frames)
                dropStore.updateStatus(item.id, if (ok) VoiceDropItem.STATUS_SENT else VoiceDropItem.STATUS_FAILED)
                if (ok) flushedCount++
            }
            for (item in pendingGroupDrops) {
                val gid = item.groupId ?: continue
                val opened = dropStore.openDrop(item.id) ?: continue
                val ok = transport.sendVoiceDrop(peerId, item.id, opened.codec, item.durationMs, opened.frames, gid, item.groupName)
                dropStore.recordMemberDelivery(item.id, gid, peerId, if (ok) VoiceDropItem.STATUS_SENT else VoiceDropItem.STATUS_FAILED)
                if (ok) flushedCount++
            }
            if (flushedCount > 0) {
                transport.recordQueueFlushed(flushedCount)
                refreshVoiceDrops()
                refreshMessagesForSelected()
                val name = peerRepo.findById(peerId)?.callsign ?: "friend"
                _events.tryEmit("Auto-sent $flushedCount queued item${if (flushedCount == 1) "" else "s"} to $name.")
            }
        }
    }

    private fun pushServiceNotification() {
        try { appContext.startService(serviceIntent(null)) } catch (_: Exception) {}
    }

    private fun serviceIntent(action: String?): Intent {
        val st = _uiState.value
        val transportLabel = when (st.activeTransport) {
            TransportState.DIRECT_P2P -> "Direct P2P"
            TransportState.ENCRYPTED_RELAY -> "Encrypted Relay"
            TransportState.OFFLINE_VOICE_DROP -> "Offline • Queued"
        }
        return Intent(appContext, KlickForegroundService::class.java).apply {
            if (action != null) this.action = action
            putExtra(KlickForegroundService.EXTRA_TRANSPORT, transportLabel)
            putExtra(KlickForegroundService.EXTRA_HEARTBEAT, st.heartbeatMode.label)
        }
    }

    override fun onCleared() {
        audio.close()
        soundEngine.release()
        super.onCleared()
    }
}
