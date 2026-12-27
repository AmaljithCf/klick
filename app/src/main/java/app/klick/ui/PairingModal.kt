package app.klick.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import app.klick.bluetooth.NearbyBump
import app.klick.bluetooth.PairingSnapshot
import app.klick.data.local.ConnectInviteItem
import app.klick.data.local.GroupInfoItem
import app.klick.data.local.PairedPeer
import app.klick.data.local.VouchRecordItem

@Composable
fun PairingModal(
    state: PairingSnapshot,
    peers: List<PairedPeer>,
    groups: List<GroupInfoItem>,
    vouches: List<VouchRecordItem>,
    outboundInvites: List<ConnectInviteItem>,
    onHost: () -> Unit,
    onScan: () -> Unit,
    onConnect: (NearbyBump) -> Unit,
    onConfirm: () -> Unit,
    onRename: (String, String) -> Unit,
    onToggleBlock: (String) -> Unit,
    onUnpair: (String) -> Unit,
    onSharePeer: (PairedPeer) -> Unit,
    onAcceptVouch: (String) -> Unit,
    onRejectVouch: (String) -> Unit,
    onConfirmInviteAck: (String) -> Unit,
    onRejectInviteAck: (String) -> Unit,
    onCreateGroup: () -> Unit,
    onOpenGroupInfo: (GroupInfoItem) -> Unit,
    onOpenShareLink: () -> Unit,
    onDismiss: () -> Unit
) {
    val activeRadar = state.hosting || state.scanning || state.connecting
    val pulseTransition = rememberInfiniteTransition(label = "radar")
    val radarScale by pulseTransition.animateFloat(
        initialValue = 0.65f,
        targetValue = 1.12f,
        animationSpec = infiniteRepeatable(
            animation = tween(1400, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "radarScale"
    )

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 700.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(RadioColors.PineRaised)
                .border(1.dp, RadioColors.PineLine, RoundedCornerShape(24.dp))
                .padding(20.dp)
                .verticalScroll(rememberScrollState())
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Bump-to-Pair",
                        fontSize = 22.sp,
                        color = RadioColors.Cream,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = (-0.5).sp
                    )
                    Text(
                        text = "Pair in person or with a secret code",
                        fontSize = 12.sp,
                        color = RadioColors.Muted
                    )
                }
                TextButton(onClick = onDismiss) { Text("Close", color = RadioColors.Muted) }
            }

            Spacer(Modifier.height(16.dp))

            // Animated BLE radar
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(RadioColors.Pine)
                    .padding(vertical = 22.dp),
                contentAlignment = Alignment.Center
            ) {
                if (activeRadar) {
                    Box(
                        Modifier
                            .size(144.dp)
                            .scale(radarScale)
                            .border(1.5.dp, RadioColors.Lime.copy(alpha = (1.15f - radarScale).coerceIn(0.08f, 0.6f)), CircleShape)
                    )
                }
                Box(Modifier.size(142.dp).border(1.dp, RadioColors.PineLine, CircleShape))
                Box(Modifier.size(96.dp).border(1.dp, RadioColors.PineLine, CircleShape))
                Box(
                    Modifier
                        .size(54.dp)
                        .background(RadioColors.Moss, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    WaveMark(level = if (activeRadar) 0.7f else 0.35f, active = activeRadar, color = RadioColors.Lime)
                }
            }

            Spacer(Modifier.height(12.dp))
            Text(
                text = state.status,
                color = if (state.pairedComplete || state.sasEmojis.isNotEmpty()) RadioColors.Lime else RadioColors.Cream,
                fontSize = 13.sp,
                lineHeight = 19.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
            if (state.error.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = state.error,
                    color = RadioColors.Amber,
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            if (state.sasEmojis.isNotEmpty()) {
                Spacer(Modifier.height(18.dp))
                if (state.peerCallsign.isNotBlank()) {
                    Text(
                        text = "VERIFYING ${state.peerCallsign}",
                        color = RadioColors.Muted,
                        fontSize = 10.sp,
                        letterSpacing = 1.1.sp,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(8.dp))
                }
                Text(
                    text = state.sasEmojis.joinToString("   "),
                    fontSize = 34.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = state.sasNumeric.chunked(3).joinToString(" "),
                    color = RadioColors.Lime,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 2.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "Both phones should show the same 4 symbols and 6 digits.",
                    color = RadioColors.Muted,
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(12.dp))
                if (state.pairedComplete) {
                    PrimaryRadioButton("Done", onClick = onDismiss)
                } else {
                    PrimaryRadioButton(
                        label = if (state.localConfirmed) "Waiting for friend…" else "Confirm Pair",
                        enabled = !state.localConfirmed && state.peerCallsign.isNotBlank(),
                        onClick = onConfirm
                    )
                }
            } else {
                Spacer(Modifier.height(16.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    PairRoleButton("Host radar", "Let friend find you", Modifier.weight(1f), onHost)
                    PairRoleButton("Find friend", "Scan nearby phones", Modifier.weight(1f), onScan)
                }
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(13.dp))
                        .background(RadioColors.Moss)
                        .border(1.dp, RadioColors.Lime.copy(alpha = 0.45f), RoundedCornerShape(13.dp))
                        .clickable(onClick = onOpenShareLink)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Secret Invite Code", color = RadioColors.Lime, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        Text("Send in any chat · expires in 1–60 min", color = RadioColors.Cream.copy(alpha = 0.8f), fontSize = 10.sp)
                    }
                    Text("›", color = RadioColors.Lime, fontSize = 20.sp)
                }
                if (state.peers.isNotEmpty()) {
                    Spacer(Modifier.height(14.dp))
                    Text("NEARBY PHONES", color = RadioColors.Muted, fontSize = 10.sp, letterSpacing = 1.sp, fontWeight = FontWeight.SemiBold)
                    state.peers.forEach { nearby ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 7.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(RadioColors.Pine)
                                .clickable { onConnect(nearby) }
                                .padding(13.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("◎", color = RadioColors.Lime, fontSize = 18.sp)
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = nearby.callsign.ifBlank { nearby.label },
                                    color = RadioColors.Cream,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = buildString {
                                        if (nearby.shortKeyHash.isNotBlank()) append("Key ${nearby.shortKeyHash} · ")
                                        append("Signal ${nearby.rssi} dBm")
                                    },
                                    color = RadioColors.Muted,
                                    fontSize = 10.sp
                                )
                            }
                            Text("Connect", color = RadioColors.Lime, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }

            Spacer(Modifier.height(20.dp))
            HorizontalDivider(color = RadioColors.PineLine)
            Spacer(Modifier.height(14.dp))

            // Incoming PAIR_ACK confirmations for outbound URL invites (single-use locked)
            val lockedAcks = outboundInvites.filter { it.state == ConnectInviteItem.STATE_LOCKED_ACK_RECEIVED }
            if (lockedAcks.isNotEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Invite confirmations", color = RadioColors.Cream, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.weight(1f))
                    Text("${lockedAcks.size} ready", color = RadioColors.Lime, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                }
                Spacer(Modifier.height(6.dp))
                lockedAcks.forEach { inv ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 6.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xFF222B1E))
                            .border(1.dp, RadioColors.Lime.copy(alpha = 0.55f), RoundedCornerShape(12.dp))
                            .padding(11.dp)
                    ) {
                        Text(
                            text = "${inv.lockedReceiverCs ?: "Friend"} accepted your code",
                            color = RadioColors.Cream,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Key ${inv.lockedReceiverShortHash ?: "—"} · single-use",
                            color = RadioColors.Lime,
                            fontSize = 10.sp
                        )
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(9.dp))
                                    .background(RadioColors.Lime)
                                    .clickable { onConfirmInviteAck(inv.nonce) }
                                    .padding(vertical = 8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text("Confirm", color = RadioColors.Pine, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(9.dp))
                                    .background(Color(0xFF30231F))
                                    .clickable { onRejectInviteAck(inv.nonce) }
                                    .padding(vertical = 8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text("Reject", color = RadioColors.Coral, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(14.dp))
                HorizontalDivider(color = RadioColors.PineLine)
                Spacer(Modifier.height(14.dp))
            }

            // Pending signed contact vouches (NO silent auto-trust!)
            val activeVouches = vouches.filter { it.status == VouchRecordItem.STATUS_PENDING }
            if (activeVouches.isNotEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Contact vouches", color = RadioColors.Cream, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.weight(1f))
                    Text("${activeVouches.size} pending", color = RadioColors.Amber, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                }
                Spacer(Modifier.height(6.dp))
                activeVouches.forEach { v ->
                    val isIncoming = v.direction == VouchRecordItem.DIRECTION_INCOMING
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 6.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xFF242318))
                            .border(1.dp, RadioColors.Amber.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
                            .padding(11.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = if (isIncoming) {
                                        "${v.voucherCallsign} vouched for ${v.subjectCallsign}"
                                    } else {
                                        "You vouched ${v.subjectCallsign}"
                                    },
                                    color = RadioColors.Cream,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = "Key ${v.subjectEndpointId.take(12)}… · code ${v.shortSasFingerprint}",
                                    color = RadioColors.Muted,
                                    fontSize = 10.sp
                                )
                                if (v.localAccepted && !v.remoteAccepted) {
                                    Text(
                                        text = "Waiting for them to accept you too…",
                                        color = RadioColors.Amber,
                                        fontSize = 10.sp
                                    )
                                } else if (!v.localAccepted && v.remoteAccepted) {
                                    Text(
                                        text = "They accepted too. Tap Accept to pair.",
                                        color = RadioColors.Lime,
                                        fontSize = 10.sp
                                    )
                                }
                            }
                        }
                        if (isIncoming && !v.localAccepted) {
                            Spacer(Modifier.height(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(9.dp))
                                        .background(RadioColors.Lime)
                                        .clickable { onAcceptVouch(v.vouchId) }
                                        .padding(vertical = 8.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text("Accept", color = RadioColors.Pine, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                }
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(9.dp))
                                        .background(Color(0xFF30231F))
                                        .clickable { onRejectVouch(v.vouchId) }
                                        .padding(vertical = 8.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text("Reject", color = RadioColors.Coral, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(14.dp))
                HorizontalDivider(color = RadioColors.PineLine)
                Spacer(Modifier.height(14.dp))
            }

            // Groups summary section
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Groups", color = RadioColors.Cream, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.weight(1f))
                Text(
                    text = "+ New Group",
                    color = RadioColors.Lime,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClick = onCreateGroup)
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }
            if (groups.isEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text("Pair a friend first, then add them via Share.", color = RadioColors.Muted, fontSize = 11.sp)
            } else {
                Spacer(Modifier.height(6.dp))
                groups.forEach { group ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 5.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(RadioColors.Pine)
                            .clickable { onOpenGroupInfo(group) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = group.name,
                                color = RadioColors.Cream,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = if (group.isPendingAccept) "Pending invite · tap to Accept/Leave" else "${group.members.size} members",
                                color = if (group.isPendingAccept) RadioColors.Amber else RadioColors.Muted,
                                fontSize = 10.sp
                            )
                        }
                        Text("Members ›", color = RadioColors.Lime, fontSize = 11.sp, fontWeight = FontWeight.Medium)
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
            HorizontalDivider(color = RadioColors.PineLine)
            Spacer(Modifier.height(14.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Paired friends", color = RadioColors.Cream, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.weight(1f))
                Text("${peers.size}", color = RadioColors.Muted, fontSize = 12.sp)
            }
            Spacer(Modifier.height(6.dp))
            if (peers.isEmpty()) {
                Text("Friends you verify in person will appear here.", color = RadioColors.Muted, fontSize = 12.sp)
            } else {
                peers.forEach { friend ->
                    var editName by remember(friend.peerId, friend.callsign) { mutableStateOf(friend.callsign) }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(RadioColors.Pine)
                            .padding(11.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = if (friend.isBlocked) "${friend.callsign} (Blocked)" else friend.callsign,
                                    color = if (friend.isBlocked) RadioColors.Amber else RadioColors.Cream,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = "Key ${friend.shortFingerprint}",
                                    color = RadioColors.Muted,
                                    fontSize = 9.sp
                                )
                            }
                            if (!friend.isBlocked) {
                                TextButton(onClick = { onSharePeer(friend) }) {
                                    Text("Share", color = RadioColors.Lime, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                            TextButton(onClick = { onToggleBlock(friend.peerId) }) {
                                Text(
                                    text = if (friend.isBlocked) "Unblock" else "Block",
                                    color = if (friend.isBlocked) RadioColors.Lime else RadioColors.Amber,
                                    fontSize = 11.sp
                                )
                            }
                            TextButton(onClick = { onUnpair(friend.peerId) }) {
                                Text("Unpair", color = RadioColors.Coral, fontSize = 11.sp)
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                value = editName,
                                onValueChange = { editName = it.take(32) },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                                label = { Text("Nickname", fontSize = 11.sp) },
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedTextColor = RadioColors.Cream,
                                    unfocusedTextColor = RadioColors.Cream,
                                    focusedBorderColor = RadioColors.Lime,
                                    unfocusedBorderColor = RadioColors.PineLine,
                                    focusedLabelColor = RadioColors.Lime,
                                    unfocusedLabelColor = RadioColors.Muted
                                )
                            )
                            TextButton(onClick = { if (editName.isNotBlank()) onRename(friend.peerId, editName) }) {
                                Text("Save", color = RadioColors.Lime, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PairRoleButton(
    title: String,
    subtitle: String,
    modifier: Modifier,
    onClick: () -> Unit
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(13.dp))
            .background(RadioColors.Pine)
            .border(1.dp, RadioColors.PineLine, RoundedCornerShape(13.dp))
            .clickable(onClick = onClick)
            .padding(12.dp)
    ) {
        Text(title, color = RadioColors.Cream, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(3.dp))
        Text(subtitle, color = RadioColors.Muted, fontSize = 10.sp)
    }
}
