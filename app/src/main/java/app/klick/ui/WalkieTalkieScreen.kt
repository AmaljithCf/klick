package app.klick.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.klick.data.local.GroupInfoItem
import app.klick.data.local.PairedPeer
import app.klick.data.local.TextMessageItem
import app.klick.data.local.TransportState
import app.klick.p2p.PeerActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun WalkieTalkieScreen(
    state: KlickUiState,
    micGranted: Boolean,
    snackbarHostState: SnackbarHostState,
    onOpenSettings: () -> Unit,
    onOpenPairing: () -> Unit,
    onOpenVoiceDrops: () -> Unit,
    onSelectPeer: (String) -> Unit,
    onSelectGroup: (String) -> Unit,
    onCreateGroup: () -> Unit,
    onOpenGroupInfo: (GroupInfoItem) -> Unit,
    onAcceptGroupInvite: (String) -> Unit,
    onLeaveGroup: (String) -> Unit,
    onPttPress: () -> Unit,
    onPttRelease: () -> Unit,
    onSendText: (String) -> Unit,
    onTextPanelOpenChanged: (Boolean) -> Unit,
    onRequestMicPermission: () -> Unit,
    onToggleDnd: (Boolean) -> Unit,
    onToggleService: (Boolean) -> Unit,
    onReconnect: () -> Unit
) {
    val haptic = LocalHapticFeedback.current
    val activeFriends = state.peers.filter { !it.isBlocked }
    val selectedGroup = state.selectedGroupId?.let { gid -> state.groups.firstOrNull { it.groupId == gid } }
    val selectedPeer = if (selectedGroup == null) activeFriends.firstOrNull { it.peerId == state.selectedPeerId } else null
    val selectedConn = selectedPeer?.let { state.peerConnections[it.peerId] }
    val selectedActivity = selectedPeer?.let { state.peerActivity[it.peerId] }
    val selectedTransport = if (selectedGroup != null) {
        val groupTransports = selectedGroup.members
            .filter { it.isPinned }
            .mapNotNull { state.peerConnections[it.memberEndpointId]?.state }
        when {
            groupTransports.any { it == TransportState.DIRECT_P2P } -> TransportState.DIRECT_P2P
            groupTransports.any { it == TransportState.ENCRYPTED_RELAY } -> TransportState.ENCRYPTED_RELAY
            else -> TransportState.OFFLINE_VOICE_DROP
        }
    } else {
        selectedConn?.state ?: TransportState.OFFLINE_VOICE_DROP
    }
    val activeFloor = selectedGroup?.let { state.activeFloors[it.groupId] }
    val pendingVouchesCount = state.vouches.count { it.status == "PENDING" && it.direction == "INCOMING" } +
        state.outboundInvites.count { it.state == "LOCKED_ACK_RECEIVED" }

    var showTextComposer by remember { mutableStateOf(false) }
    var textDraft by remember { mutableStateOf("") }
    val textListState = rememberLazyListState()
    val unreadTextCount = state.messages.count { it.direction == TextMessageItem.DIRECTION_INCOMING && !it.isRead }

    LaunchedEffect(showTextComposer) {
        onTextPanelOpenChanged(showTextComposer)
    }
    LaunchedEffect(showTextComposer, state.messages.size) {
        if (showTextComposer && state.messages.isNotEmpty()) {
            textListState.animateScrollToItem(state.messages.lastIndex)
        }
    }
    DisposableEffect(Unit) {
        onDispose { onTextPanelOpenChanged(false) }
    }

    val pttScale by animateFloatAsState(
        targetValue = if (state.isPttActive) 0.94f + state.micLevel * 0.08f else 1f,
        label = "pttScale"
    )
    val outerPulse by animateFloatAsState(
        targetValue = if (state.isPttActive) 1.0f + state.micLevel * 0.16f else 1f,
        label = "outerPulse"
    )

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(RadioColors.Pine)
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            // Top bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    BrandMark(30)
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = "Klick",
                        fontSize = 19.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = RadioColors.Cream,
                        letterSpacing = (-0.4).sp
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "Settings",
                        color = RadioColors.Muted,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier
                            .clip(RoundedCornerShape(9.dp))
                            .clickable(onClick = onOpenSettings)
                            .padding(horizontal = 10.dp, vertical = 8.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    TransportDotPill(state.activeTransport)
                }
            }

            // Adaptive Foreground Service banner
            KeepReadyBanner(
                active = state.serviceRunning,
                modeLabel = state.heartbeatMode.label,
                networkLabel = state.networkSnapshot.networkType,
                relayConnected = state.networkSnapshot.relayConnected,
                onToggle = onToggleService,
                onReconnect = onReconnect
            )

            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp)
            ) {
                Spacer(Modifier.height(16.dp))

                // Friend & group selector bar with live transport badges
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "CHANNEL",
                        color = RadioColors.Muted,
                        fontSize = 11.sp,
                        letterSpacing = 1.1.sp,
                        fontWeight = FontWeight.Medium
                    )
                    val showChannelActions = activeFriends.isNotEmpty() || state.groups.isNotEmpty() || pendingVouchesCount > 0
                    if (showChannelActions) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (activeFriends.isNotEmpty()) {
                                Text(
                                    text = "+ Group",
                                    color = RadioColors.Cream,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable(onClick = onCreateGroup)
                                        .padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            }
                            Text(
                                text = if (pendingVouchesCount > 0) "Connections ($pendingVouchesCount)" else "+ Pair friend",
                                color = if (pendingVouchesCount > 0) RadioColors.Amber else RadioColors.Lime,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable(onClick = onOpenPairing)
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))

                if (activeFriends.isEmpty() && state.groups.isEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(RadioColors.PineRaised)
                            .border(1.dp, RadioColors.PineLine, RoundedCornerShape(16.dp))
                            .clickable(onClick = onOpenPairing)
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(42.dp)
                                .clip(CircleShape)
                                .background(RadioColors.Moss),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("+", fontSize = 24.sp, color = RadioColors.Lime, fontWeight = FontWeight.Light)
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Pair your first friend", color = RadioColors.Cream, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                            Text("Tap phones together, or send a code", color = RadioColors.Muted, fontSize = 12.sp)
                        }
                        Text("›", fontSize = 24.sp, color = RadioColors.Muted)
                    }
                } else {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(state.groups, key = { "grp:${it.groupId}" }) { group ->
                            GroupChannelChip(
                                group = group,
                                selected = selectedGroup?.groupId == group.groupId,
                                activeSpeaker = state.activeFloors[group.groupId]?.speakerCallsign,
                                onClick = { onSelectGroup(group.groupId) }
                            )
                        }
                        items(activeFriends, key = { it.peerId }) { peer ->
                            val conn = state.peerConnections[peer.peerId]
                            FriendChannelChip(
                                peer = peer,
                                transport = conn?.state ?: TransportState.OFFLINE_VOICE_DROP,
                                activity = state.peerActivity[peer.peerId],
                                selected = selectedGroup == null && peer.peerId == state.selectedPeerId,
                                onClick = { onSelectPeer(peer.peerId) }
                            )
                        }
                    }
                }

                Spacer(Modifier.height(22.dp))

                // Active channel summary
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = selectedGroup?.name ?: selectedPeer?.callsign ?: "Local Voice Drop",
                        color = RadioColors.Cream,
                        fontSize = 28.sp,
                        fontWeight = FontWeight.Medium,
                        letterSpacing = (-0.8).sp
                    )
                    if (selectedGroup != null) {
                        Spacer(Modifier.width(10.dp))
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(99.dp))
                                .background(RadioColors.PineRaised)
                                .border(1.dp, RadioColors.PineLine, RoundedCornerShape(99.dp))
                                .clickable { onOpenGroupInfo(selectedGroup) }
                                .padding(horizontal = 10.dp, vertical = 5.dp)
                        ) {
                            Text(
                                text = "${selectedGroup.members.size} members",
                                color = RadioColors.Lime,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    text = when {
                        selectedGroup != null && activeFloor != null -> "${activeFloor.speakerCallsign} is talking…"
                        selectedGroup != null && selectedGroup.isPendingAccept -> "Group invite pending · accept or leave below"
                        selectedGroup != null && selectedTransport == TransportState.DIRECT_P2P -> "Group · connected directly"
                        selectedGroup != null && selectedTransport == TransportState.ENCRYPTED_RELAY -> "Group · connected via relay"
                        selectedGroup != null -> "Group · offline · sends when members connect"
                        selectedPeer == null -> "No friend selected · recordings stay on this phone"
                        selectedTransport == TransportState.DIRECT_P2P -> listOfNotNull(
                            selectedActivity?.label,
                            selectedConn?.activePathLabel ?: "Direct P2P",
                            if ((selectedConn?.rttMs ?: 0) > 0) "${selectedConn!!.rttMs} ms" else null
                        ).joinToString(" · ")
                        selectedTransport == TransportState.ENCRYPTED_RELAY -> listOfNotNull(
                            selectedActivity?.label,
                            selectedConn?.activePathLabel ?: "Encrypted Relay",
                            if ((selectedConn?.rttMs ?: 0) > 0) "${selectedConn!!.rttMs} ms" else null,
                            "upgrading path"
                        ).joinToString(" · ")
                        else -> "Offline · sends when they're back"
                    },
                    color = when {
                        activeFloor != null -> RadioColors.Lime
                        selectedGroup?.isPendingAccept == true -> RadioColors.Amber
                        selectedTransport == TransportState.OFFLINE_VOICE_DROP -> RadioColors.Muted
                        selectedActivity == PeerActivity.BUSY -> RadioColors.Coral
                        selectedActivity == PeerActivity.IDLE -> RadioColors.Amber
                        selectedTransport == TransportState.DIRECT_P2P -> RadioColors.Lime
                        selectedTransport == TransportState.ENCRYPTED_RELAY -> RadioColors.Amber
                        else -> RadioColors.Muted
                    },
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )

                // Pending group invite banner
                if (selectedGroup != null && selectedGroup.isPendingAccept) {
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(13.dp))
                            .background(Color(0xFF28261A))
                            .border(1.dp, RadioColors.Amber.copy(alpha = 0.5f), RoundedCornerShape(13.dp))
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "Join '${selectedGroup.name}'?",
                            color = RadioColors.Cream,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f)
                        )
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(RadioColors.Lime)
                                .clickable { onAcceptGroupInvite(selectedGroup.groupId) }
                                .padding(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Text("Accept", color = RadioColors.Pine, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0xFF30231F))
                                .clickable { onLeaveGroup(selectedGroup.groupId) }
                                .padding(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Text("Leave", color = RadioColors.Coral, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))

                // Tactile Hold-to-Talk PTT button + compact Text-input toggle right beside it
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(242.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(216.dp)
                            .scale(outerPulse)
                            .border(
                                width = if (state.isPttActive) 2.dp else 1.dp,
                                color = if (state.isPttActive) RadioColors.Lime.copy(alpha = 0.45f) else RadioColors.PineLine,
                                shape = CircleShape
                            )
                    )
                    Box(
                        modifier = Modifier
                            .size(168.dp)
                            .scale(if (state.isPttActive) 1.0f + state.micLevel * 0.1f else 1f)
                            .border(
                                width = 1.dp,
                                color = if (state.isPttActive) RadioColors.Lime.copy(alpha = 0.7f) else RadioColors.PineLine.copy(alpha = 0.8f),
                                shape = CircleShape
                            )
                    )
                    Box(
                        modifier = Modifier
                            .size(124.dp)
                            .scale(pttScale)
                            .background(if (state.isPttActive) RadioColors.Lime else Color(0xFF202C25), CircleShape)
                            .border(
                                width = 1.5.dp,
                                color = if (state.isPttActive) RadioColors.Lime else Color(0xFF3B4A40),
                                shape = CircleShape
                            )
                            .pointerInput(micGranted, state.selectedPeerId) {
                                detectTapGestures(
                                    onPress = {
                                        if (!micGranted) {
                                            onRequestMicPermission()
                                            return@detectTapGestures
                                        }
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        onPttPress()
                                        try {
                                            awaitRelease()
                                        } finally {
                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            onPttRelease()
                                        }
                                    }
                                )
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            WaveMark(
                                level = state.micLevel,
                                active = state.isPttActive,
                                color = if (state.isPttActive) RadioColors.Pine else RadioColors.Lime,
                                barCount = 7
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = if (state.isPttActive) "TRANSMITTING" else "HOLD TO TALK",
                                fontSize = 9.sp,
                                color = if (state.isPttActive) RadioColors.Pine else RadioColors.Cream,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 0.6.sp
                            )
                        }
                    }

                    // Compact short-text toggle button right next to the PTT control
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .padding(end = 6.dp)
                            .size(48.dp)
                            .clip(CircleShape)
                            .background(if (showTextComposer) RadioColors.Lime else RadioColors.PineRaised)
                            .border(
                                1.dp,
                                when {
                                    showTextComposer -> RadioColors.Lime
                                    unreadTextCount > 0 -> RadioColors.Coral.copy(alpha = 0.8f)
                                    else -> RadioColors.PineLine
                                },
                                CircleShape
                            )
                            .clickable { showTextComposer = !showTextComposer },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (showTextComposer) "×" else "Aa",
                            color = if (showTextComposer) RadioColors.Pine else RadioColors.Lime,
                            fontSize = if (showTextComposer) 20.sp else 14.sp,
                            fontWeight = FontWeight.Bold
                        )
                        if (!showTextComposer && unreadTextCount > 0) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .offset(x = (-1).dp, y = 1.dp)
                                    .size(18.dp)
                                    .background(RadioColors.Coral, CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = if (unreadTextCount > 9) "9+" else unreadTextCount.toString(),
                                    color = RadioColors.Pine,
                                    fontSize = 8.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }

                    Box(
                        Modifier
                            .align(Alignment.TopCenter)
                            .offset(y = 12.dp)
                            .size(5.dp)
                            .background(RadioColors.Lime.copy(alpha = 0.65f), CircleShape)
                    )
                }

                // Encrypted text thread: shown only while the text button is open.
                AnimatedVisibility(visible = showTextComposer) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 14.dp)
                            .clip(RoundedCornerShape(15.dp))
                            .background(RadioColors.PineRaised)
                            .border(1.dp, RadioColors.PineLine, RoundedCornerShape(15.dp))
                            .padding(12.dp)
                    ) {
                        val msgDateFmt = remember { SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()) }
                        if (state.messages.isEmpty()) {
                            Text(
                                text = "No texts yet. Messages you send or receive here stay encrypted on this phone and clear after 7 days.",
                                color = RadioColors.Muted,
                                fontSize = 12.sp,
                                lineHeight = 17.sp,
                                modifier = Modifier.padding(vertical = 8.dp)
                            )
                        } else {
                            LazyColumn(
                                state = textListState,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 240.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                items(state.messages, key = { it.id }) { msg ->
                                    val isOut = msg.direction == TextMessageItem.DIRECTION_OUTGOING
                                    val isUnread = !isOut && !msg.isRead
                                    val bubbleBg = when {
                                        isOut -> Color(0xFF1E2E24)
                                        isUnread -> Color(0xFF28261A)
                                        else -> Color(0xFF161F21)
                                    }
                                    val bubbleBorder = when {
                                        isOut -> Color(0xFF3E5C45)
                                        isUnread -> Color(0xFFB5893D)
                                        else -> Color(0xFF283A3E)
                                    }
                                    val outgoingStatus = when (msg.status) {
                                        TextMessageItem.STATUS_SENT -> "Sent"
                                        TextMessageItem.STATUS_FAILED -> "Failed to send"
                                        TextMessageItem.STATUS_QUEUED, TextMessageItem.STATUS_SENDING -> "Waiting to send"
                                        else -> msg.status.lowercase().replaceFirstChar { it.uppercase() }
                                    }
                                    val statusLabel = when {
                                        isOut && msg.totalRecipients > 0 -> "$outgoingStatus · ${msg.deliveredCount}/${msg.totalRecipients} delivered"
                                        isOut -> outgoingStatus
                                        isUnread -> "Unread"
                                        else -> "Read"
                                    }
                                    val statusColor = when {
                                        isOut && msg.status == TextMessageItem.STATUS_SENT -> RadioColors.Lime
                                        isOut && msg.status == TextMessageItem.STATUS_FAILED -> RadioColors.Coral
                                        isOut -> RadioColors.Amber
                                        isUnread -> RadioColors.Amber
                                        else -> Color(0xFF7BC2BE)
                                    }
                                    val ts = remember(msg.createdAtEpochMs) { msgDateFmt.format(Date(msg.createdAtEpochMs)) }

                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = if (isOut) Arrangement.End else Arrangement.Start
                                    ) {
                                        Column(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(11.dp))
                                                .background(bubbleBg)
                                                .border(1.dp, bubbleBorder, RoundedCornerShape(11.dp))
                                                .padding(horizontal = 10.dp, vertical = 6.dp),
                                            horizontalAlignment = if (isOut) Alignment.End else Alignment.Start
                                        ) {
                                            Text(
                                                text = if (isOut) "You · $ts" else "${msg.peerCallsign} · $ts",
                                                color = RadioColors.Muted,
                                                fontSize = 9.sp
                                            )
                                            Text(msg.body, color = RadioColors.Cream, fontSize = 13.sp)
                                            Text(
                                                text = statusLabel,
                                                color = statusColor,
                                                fontSize = 8.sp,
                                                fontWeight = FontWeight.Bold,
                                                letterSpacing = 0.4.sp
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                value = textDraft,
                                onValueChange = { textDraft = it.take(500) },
                                singleLine = true,
                                placeholder = { Text("Encrypted short text…", color = RadioColors.Muted, fontSize = 12.sp) },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(12.dp),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedTextColor = RadioColors.Cream,
                                    unfocusedTextColor = RadioColors.Cream,
                                    focusedBorderColor = RadioColors.Lime,
                                    unfocusedBorderColor = RadioColors.PineLine,
                                    cursorColor = RadioColors.Lime
                                )
                            )
                            Spacer(Modifier.width(8.dp))
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(if (textDraft.isNotBlank()) RadioColors.Lime else RadioColors.PineLine)
                                    .clickable(enabled = textDraft.isNotBlank()) {
                                        onSendText(textDraft)
                                        textDraft = ""
                                    }
                                    .padding(horizontal = 14.dp, vertical = 14.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "Send",
                                    color = if (textDraft.isNotBlank()) RadioColors.Pine else RadioColors.Muted,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                }

                Text(
                    text = if (!micGranted) {
                        "Tap the radio button to grant microphone access."
                    } else {
                        "Hold the button or Volume Down to talk."
                    },
                    color = RadioColors.Muted,
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(Modifier.height(18.dp))

                // Emergency Mute / Busy (DND) toggle
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(15.dp))
                        .background(if (state.isDndEnabled) Color(0xFF303526) else RadioColors.PineRaised)
                        .border(
                            1.dp,
                            if (state.isDndEnabled) RadioColors.Lime.copy(alpha = 0.4f) else RadioColors.PineLine,
                            RoundedCornerShape(15.dp)
                        )
                        .clickable { onToggleDnd(!state.isDndEnabled) }
                        .padding(horizontal = 15.dp, vertical = 13.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (state.isDndEnabled) "■" else "◉",
                        color = if (state.isDndEnabled) RadioColors.Lime else RadioColors.Muted,
                        fontSize = 18.sp
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (state.isDndEnabled) "Busy (DND) active" else "Available for live audio",
                            color = RadioColors.Cream,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = if (state.isDndEnabled) {
                                "Incoming voice goes to Voice Drops"
                            } else {
                                "Incoming voice plays out loud"
                            },
                            color = RadioColors.Muted,
                            fontSize = 12.sp
                        )
                    }
                    Switch(
                        checked = state.isDndEnabled,
                        onCheckedChange = onToggleDnd,
                        modifier = Modifier.height(30.dp),
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = RadioColors.Pine,
                            checkedTrackColor = RadioColors.Lime,
                            uncheckedThumbColor = RadioColors.Muted,
                            uncheckedTrackColor = RadioColors.PineLine,
                            uncheckedBorderColor = RadioColors.PineLine
                        )
                    )
                }

                Spacer(Modifier.height(14.dp))

                // Voice Drop History row
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(RadioColors.PineRaised)
                        .border(1.dp, RadioColors.PineLine, RoundedCornerShape(14.dp))
                        .clickable(onClick = onOpenVoiceDrops)
                        .padding(horizontal = 16.dp, vertical = 15.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Encrypted Voice Drops", color = RadioColors.Cream, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        val pending = state.voiceDrops.count { !it.isFlushed }
                        Text(
                            text = if (pending > 0) "$pending waiting to send · auto-deletes after 7 days" else "Saved encrypted · auto-deletes after 7 days",
                            color = if (pending > 0) RadioColors.Amber else RadioColors.Muted,
                            fontSize = 12.sp
                        )
                    }
                    Text("${state.voiceDrops.size}  ›", color = RadioColors.Muted, fontSize = 14.sp)
                }

                Spacer(Modifier.height(22.dp))
                HorizontalDivider(color = RadioColors.PineLine)
                Spacer(Modifier.height(11.dp))
                Text(
                    text = "Signed in as ${state.callsign}",
                    color = RadioColors.Muted,
                    fontSize = 10.sp,
                    letterSpacing = 0.4.sp,
                    fontWeight = FontWeight.Medium
                )
                Spacer(Modifier.height(18.dp))
            }
        }
        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
        )
    }
}

@Composable
private fun TransportDotPill(state: TransportState) {
    val (color, label) = when (state) {
        TransportState.DIRECT_P2P -> RadioColors.Lime to "DIRECT"
        TransportState.ENCRYPTED_RELAY -> RadioColors.Amber to "RELAY"
        TransportState.OFFLINE_VOICE_DROP -> RadioColors.Muted to "OFFLINE"
    }
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(99.dp))
            .background(RadioColors.PineRaised)
            .border(1.dp, RadioColors.PineLine, RoundedCornerShape(99.dp))
            .padding(horizontal = 9.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(6.dp).background(color, CircleShape))
        Spacer(Modifier.width(5.dp))
        Text(label, color = RadioColors.Cream, fontSize = 9.sp, letterSpacing = 0.7.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun GroupChannelChip(
    group: GroupInfoItem,
    selected: Boolean,
    activeSpeaker: String?,
    onClick: () -> Unit
) {
    val dotColor = when {
        activeSpeaker != null -> RadioColors.Lime
        group.isPendingAccept -> RadioColors.Amber
        else -> Color(0xFF7BC2BE)
    }
    val subtitle = when {
        activeSpeaker != null -> "$activeSpeaker talking…"
        group.isPendingAccept -> "Invite pending"
        else -> "Group · ${group.members.size}"
    }
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) RadioColors.Moss else RadioColors.PineRaised)
            .border(
                1.dp,
                when {
                    selected -> RadioColors.Lime
                    group.isPendingAccept -> RadioColors.Amber.copy(alpha = 0.6f)
                    else -> RadioColors.PineLine
                },
                RoundedCornerShape(14.dp)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(7.dp).background(dotColor, CircleShape))
            Spacer(Modifier.width(7.dp))
            Text(group.name, color = RadioColors.Cream, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        }
        Spacer(Modifier.height(3.dp))
        Text(
            text = subtitle,
            color = when {
                activeSpeaker != null || selected -> RadioColors.Lime
                group.isPendingAccept -> RadioColors.Amber
                else -> RadioColors.Muted
            },
            fontSize = 10.sp
        )
    }
}

@Composable
private fun FriendChannelChip(
    peer: PairedPeer,
    transport: TransportState,
    activity: PeerActivity?,
    selected: Boolean,
    onClick: () -> Unit
) {
    val dotColor = when {
        transport == TransportState.OFFLINE_VOICE_DROP -> RadioColors.Muted
        activity == PeerActivity.ONLINE -> RadioColors.Lime
        activity == PeerActivity.IDLE -> RadioColors.Amber
        activity == PeerActivity.BUSY -> RadioColors.Coral
        transport == TransportState.DIRECT_P2P -> RadioColors.Lime
        else -> RadioColors.Amber
    }
    val badge = when {
        transport == TransportState.OFFLINE_VOICE_DROP -> "Offline • Queued"
        activity != null -> "${activity.label} · ${if (transport == TransportState.DIRECT_P2P) "P2P" else "Relay"}"
        transport == TransportState.DIRECT_P2P -> "Direct P2P"
        else -> "Encrypted Relay"
    }
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) RadioColors.Moss else RadioColors.PineRaised)
            .border(1.dp, if (selected) RadioColors.Lime else RadioColors.PineLine, RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(7.dp).background(dotColor, CircleShape))
            Spacer(Modifier.width(7.dp))
            Text(peer.callsign, color = RadioColors.Cream, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        }
        Spacer(Modifier.height(3.dp))
        Text(badge, color = if (selected) RadioColors.Lime else RadioColors.Muted, fontSize = 10.sp)
    }
}

@Composable
private fun KeepReadyBanner(
    active: Boolean,
    modeLabel: String,
    networkLabel: String,
    relayConnected: Boolean,
    onToggle: (Boolean) -> Unit,
    onReconnect: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(15.dp))
            .background(RadioColors.PineRaised)
            .border(1.dp, if (active) RadioColors.Lime.copy(alpha = 0.28f) else RadioColors.PineLine, RoundedCornerShape(15.dp))
            .padding(horizontal = 13.dp, vertical = 9.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (active) {
                        if (relayConnected) "Radio online (relay ready)" else "Radio reachable"
                    } else {
                        "Background radio paused"
                    },
                    fontSize = 13.sp,
                    color = RadioColors.Cream,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = if (active) "$modeLabel · $networkLabel" else "Turn on for instant wakeups",
                    fontSize = 11.sp,
                    color = if (active) RadioColors.Lime else RadioColors.Muted
                )
            }
            TextButton(
                onClick = onReconnect,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
            ) {
                Text("Refresh", fontSize = 11.sp, color = RadioColors.Lime, fontWeight = FontWeight.SemiBold)
            }
            Switch(
                checked = active,
                onCheckedChange = onToggle,
                modifier = Modifier.height(28.dp),
                colors = SwitchDefaults.colors(
                    checkedThumbColor = RadioColors.Pine,
                    checkedTrackColor = RadioColors.Lime,
                    uncheckedThumbColor = RadioColors.Muted,
                    uncheckedTrackColor = RadioColors.PineLine,
                    uncheckedBorderColor = RadioColors.PineLine
                )
            )
        }
    }
}
