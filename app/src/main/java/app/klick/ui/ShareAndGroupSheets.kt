package app.klick.ui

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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import app.klick.data.local.GroupInfoItem
import app.klick.data.local.GroupMemberItem
import app.klick.data.local.PairedPeer

@Composable
fun ShareConnectionSheet(
    subjectPeer: PairedPeer,
    allPeers: List<PairedPeer>,
    groups: List<GroupInfoItem>,
    onSendVouch: (subjectPeerId: String, recipientPeerIds: List<String>) -> Unit,
    onAddToGroup: (groupId: String, friendPeerId: String) -> Unit,
    onRequestNewGroup: (preselectPeerId: String) -> Unit,
    onDismiss: () -> Unit
) {
    var selectedTab by remember { mutableIntStateOf(0) } // 0 = Vouch / Share, 1 = Add to Group
    val candidateRecipients = remember(allPeers, subjectPeer.peerId) {
        allPeers.filter { !it.isBlocked && it.peerId != subjectPeer.peerId }
    }
    var selectedRecipientIds by remember { mutableStateOf(setOf<String>()) }
    val joinableGroups = remember(groups, subjectPeer.peerId) {
        groups.filter { !it.isPendingAccept }
    }

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 620.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(RadioColors.PineRaised)
                .border(1.dp, RadioColors.PineLine, RoundedCornerShape(24.dp))
                .padding(20.dp)
                .verticalScroll(rememberScrollState())
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Share ${subjectPeer.callsign}",
                        fontSize = 20.sp,
                        color = RadioColors.Cream,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = (-0.4).sp
                    )
                    Text(
                        text = "Key ${subjectPeer.shortFingerprint}",
                        fontSize = 11.sp,
                        color = RadioColors.Muted
                    )
                }
                TextButton(onClick = onDismiss) { Text("Close", color = RadioColors.Muted) }
            }

            Spacer(Modifier.height(14.dp))

            // Two distinct flows: Vouch / Share Contact vs Add to Group
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(RadioColors.Pine)
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                SheetTabPill(
                    label = "Vouch Contact",
                    selected = selectedTab == 0,
                    modifier = Modifier.weight(1f),
                    onClick = { selectedTab = 0 }
                )
                SheetTabPill(
                    label = "Add to Group",
                    selected = selectedTab == 1,
                    modifier = Modifier.weight(1f),
                    onClick = { selectedTab = 1 }
                )
            }

            Spacer(Modifier.height(16.dp))

            if (selectedTab == 0) {
                Text(
                    text = "Pick friends to vouch for ${subjectPeer.callsign}. You both accept before you can talk directly.",
                    color = RadioColors.Muted,
                    fontSize = 12.sp,
                    lineHeight = 17.sp
                )
                Spacer(Modifier.height(12.dp))

                if (candidateRecipients.isEmpty()) {
                    Text(
                        text = "Pair another friend first so you can vouch ${subjectPeer.callsign} to them.",
                        color = RadioColors.Amber,
                        fontSize = 12.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(RadioColors.Pine)
                            .padding(14.dp)
                    )
                } else {
                    candidateRecipients.forEach { recipient ->
                        val checked = recipient.peerId in selectedRecipientIds
                        SelectableFriendRow(
                            peer = recipient,
                            checked = checked,
                            subtitle = "Key ${recipient.shortFingerprint}",
                            onClick = {
                                selectedRecipientIds = if (checked) {
                                    selectedRecipientIds - recipient.peerId
                                } else {
                                    selectedRecipientIds + recipient.peerId
                                }
                            }
                        )
                    }
                    Spacer(Modifier.height(16.dp))
                    PrimaryRadioButton(
                        label = if (selectedRecipientIds.isEmpty()) {
                            "Select friends to vouch"
                        } else {
                            "Send Vouch (${selectedRecipientIds.size})"
                        },
                        enabled = selectedRecipientIds.isNotEmpty(),
                        onClick = {
                            onSendVouch(subjectPeer.peerId, selectedRecipientIds.toList())
                            onDismiss()
                        }
                    )
                }
            } else {
                Text(
                    text = "Add ${subjectPeer.callsign} to one of your groups. Being in a group doesn't add anyone as a direct, paired friend.",
                    color = RadioColors.Muted,
                    fontSize = 12.sp,
                    lineHeight = 17.sp
                )
                Spacer(Modifier.height(12.dp))

                if (joinableGroups.isNotEmpty()) {
                    joinableGroups.forEach { group ->
                        val alreadyIn = group.members.any { it.memberEndpointId == subjectPeer.peerId }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(RadioColors.Pine)
                                .border(
                                    1.dp,
                                    if (alreadyIn) RadioColors.PineLine else RadioColors.Lime.copy(alpha = 0.25f),
                                    RoundedCornerShape(12.dp)
                                )
                                .clickable(enabled = !alreadyIn) {
                                    onAddToGroup(group.groupId, subjectPeer.peerId)
                                    onDismiss()
                                }
                                .padding(13.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(RadioColors.Moss),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "${group.members.size}",
                                    color = RadioColors.Lime,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            Spacer(Modifier.width(11.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(group.name, color = RadioColors.Cream, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                                Text(
                                    text = if (alreadyIn) "Already in group" else "${group.members.size} members · tap to add",
                                    color = if (alreadyIn) RadioColors.Muted else RadioColors.Lime,
                                    fontSize = 11.sp
                                )
                            }
                            if (!alreadyIn) {
                                Text("+ Add", color = RadioColors.Lime, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                } else {
                    Text(
                        text = "No groups yet. Create one below with ${subjectPeer.callsign}.",
                        color = RadioColors.Muted,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(vertical = 8.dp)
                    )
                }

                PrimaryRadioButton(
                    label = "+ New Group with ${subjectPeer.callsign}",
                    onClick = {
                        onDismiss()
                        onRequestNewGroup(subjectPeer.peerId)
                    }
                )
            }
        }
    }
}

@Composable
fun CreateGroupDialog(
    peers: List<PairedPeer>,
    preselectedPeerId: String? = null,
    onCreate: (name: String, friendPeerIds: List<String>) -> Unit,
    onDismiss: () -> Unit
) {
    val activeFriends = remember(peers) { peers.filter { !it.isBlocked } }
    var name by remember { mutableStateOf("") }
    var selectedIds by remember(preselectedPeerId) {
        mutableStateOf(if (!preselectedPeerId.isNullOrBlank()) setOf(preselectedPeerId) else emptySet())
    }

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 620.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(RadioColors.PineRaised)
                .border(1.dp, RadioColors.PineLine, RoundedCornerShape(24.dp))
                .padding(20.dp)
                .verticalScroll(rememberScrollState())
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("New Group", fontSize = 20.sp, color = RadioColors.Cream, fontWeight = FontWeight.SemiBold)
                    Text("Only paired friends can be added", fontSize = 11.sp, color = RadioColors.Muted)
                }
                TextButton(onClick = onDismiss) { Text("Cancel", color = RadioColors.Muted) }
            }

            Spacer(Modifier.height(14.dp))

            OutlinedTextField(
                value = name,
                onValueChange = { name = it.take(32) },
                singleLine = true,
                placeholder = { Text("Squad, Family, Roadtrip…", color = RadioColors.Muted, fontSize = 13.sp) },
                label = { Text("Group name", fontSize = 12.sp) },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = RadioColors.Cream,
                    unfocusedTextColor = RadioColors.Cream,
                    focusedBorderColor = RadioColors.Lime,
                    unfocusedBorderColor = RadioColors.PineLine,
                    focusedLabelColor = RadioColors.Lime,
                    unfocusedLabelColor = RadioColors.Muted,
                    cursorColor = RadioColors.Lime
                )
            )

            Spacer(Modifier.height(14.dp))
            Text(
                text = "SELECT FRIENDS",
                color = RadioColors.Muted,
                fontSize = 10.sp,
                letterSpacing = 1.sp,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(8.dp))

            if (activeFriends.isEmpty()) {
                Text(
                    text = "Pair at least one friend before creating a group.",
                    color = RadioColors.Amber,
                    fontSize = 12.sp
                )
            } else {
                activeFriends.forEach { friend ->
                    val checked = friend.peerId in selectedIds
                    SelectableFriendRow(
                        peer = friend,
                        checked = checked,
                        subtitle = "Key ${friend.shortFingerprint}",
                        onClick = {
                            selectedIds = if (checked) selectedIds - friend.peerId else selectedIds + friend.peerId
                        }
                    )
                }
            }

            Spacer(Modifier.height(16.dp))
            PrimaryRadioButton(
                label = "Create Group",
                enabled = name.trim().isNotEmpty() && selectedIds.isNotEmpty(),
                onClick = {
                    onCreate(name.trim(), selectedIds.toList())
                    onDismiss()
                }
            )
        }
    }
}

@Composable
fun GroupInfoSheet(
    group: GroupInfoItem,
    allPeers: List<PairedPeer>,
    myEndpointId: String,
    onAddFriend: (groupId: String, friendPeerId: String) -> Unit,
    onAcceptInvite: (groupId: String) -> Unit,
    onLeaveGroup: (groupId: String) -> Unit,
    onDismiss: () -> Unit
) {
    var showAddPicker by remember { mutableStateOf(false) }
    val memberIds = remember(group.members) { group.members.map { it.memberEndpointId }.toSet() }
    val addableFriends = remember(allPeers, memberIds) {
        allPeers.filter { !it.isBlocked && it.peerId !in memberIds }
    }

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 640.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(RadioColors.PineRaised)
                .border(1.dp, RadioColors.PineLine, RoundedCornerShape(24.dp))
                .padding(20.dp)
                .verticalScroll(rememberScrollState())
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(group.name, fontSize = 21.sp, color = RadioColors.Cream, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = if (group.isPendingAccept) {
                            "Waiting for your answer · ${group.members.size} members"
                        } else {
                            "${group.members.size} members · encrypted group talk"
                        },
                        fontSize = 11.sp,
                        color = if (group.isPendingAccept) RadioColors.Amber else RadioColors.Muted
                    )
                }
                TextButton(onClick = onDismiss) { Text("Close", color = RadioColors.Muted) }
            }

            if (group.isPendingAccept) {
                Spacer(Modifier.height(14.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(44.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(RadioColors.Lime)
                            .clickable {
                                onAcceptInvite(group.groupId)
                                onDismiss()
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Text("Accept Invite", color = RadioColors.Pine, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(44.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xFF30231F))
                            .clickable {
                                onLeaveGroup(group.groupId)
                                onDismiss()
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Text("Leave", color = RadioColors.Coral, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
            HorizontalDivider(color = RadioColors.PineLine)
            Spacer(Modifier.height(12.dp))

            Text(
                text = "MEMBERS",
                color = RadioColors.Muted,
                fontSize = 10.sp,
                letterSpacing = 1.sp,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(8.dp))

            group.members.forEach { member ->
                val isMe = member.memberEndpointId == myEndpointId
                val (badgeText, badgeColor, badgeBg) = when (member.syncState) {
                    GroupMemberItem.SYNC_SYNCED -> Triple("READY", RadioColors.Lime, RadioColors.Moss)
                    GroupMemberItem.SYNC_PENDING_ACCEPT -> Triple("INVITED", RadioColors.Amber, Color(0xFF2B2619))
                    else -> Triple("WAITING", RadioColors.Amber, Color(0xFF2B2619))
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(RadioColors.Pine)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = if (isMe) "${member.callsign} (You)" else member.callsign,
                                color = RadioColors.Cream,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            if (member.isAdmin) {
                                Spacer(Modifier.width(6.dp))
                                Text("ADMIN", color = RadioColors.Lime, fontSize = 8.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                        Text(
                            text = when {
                                isMe -> "This phone"
                                member.isPinned -> "Paired friend"
                                else -> "Not paired yet"
                            },
                            color = if (!isMe && !member.isPinned) RadioColors.Amber else RadioColors.Muted,
                            fontSize = 10.sp
                        )
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(99.dp))
                            .background(badgeBg)
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Text(badgeText, color = badgeColor, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }

            if (!group.isPendingAccept) {
                Spacer(Modifier.height(14.dp))
                if (addableFriends.isNotEmpty()) {
                    TextButton(
                        onClick = { showAddPicker = !showAddPicker },
                        modifier = Modifier.align(Alignment.Start)
                    ) {
                        Text(
                            text = if (showAddPicker) "Hide friend picker" else "+ Add a paired friend",
                            color = RadioColors.Lime,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    if (showAddPicker) {
                        addableFriends.forEach { friend ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 3.dp)
                                    .clip(RoundedCornerShape(11.dp))
                                    .background(RadioColors.Pine)
                                    .clickable {
                                        onAddFriend(group.groupId, friend.peerId)
                                        showAddPicker = false
                                    }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(friend.callsign, color = RadioColors.Cream, fontSize = 13.sp, modifier = Modifier.weight(1f))
                                Text("+ Add", color = RadioColors.Lime, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF30231F))
                        .clickable {
                            onLeaveGroup(group.groupId)
                            onDismiss()
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text("Leave Group", color = RadioColors.Coral, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun SheetTabPill(
    label: String,
    selected: Boolean,
    modifier: Modifier,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(9.dp))
            .background(if (selected) RadioColors.Moss else Color.Transparent)
            .border(1.dp, if (selected) RadioColors.Lime.copy(alpha = 0.55f) else Color.Transparent, RoundedCornerShape(9.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 9.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (selected) RadioColors.Lime else RadioColors.Muted,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
private fun SelectableFriendRow(
    peer: PairedPeer,
    checked: Boolean,
    subtitle: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (checked) RadioColors.Moss else RadioColors.Pine)
            .border(1.dp, if (checked) RadioColors.Lime else RadioColors.PineLine, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(20.dp)
                .clip(CircleShape)
                .background(if (checked) RadioColors.Lime else Color.Transparent)
                .border(1.5.dp, if (checked) RadioColors.Lime else RadioColors.Muted, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            if (checked) Text("✓", color = RadioColors.Pine, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.width(11.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(peer.callsign, color = RadioColors.Cream, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, color = RadioColors.Muted, fontSize = 10.sp)
        }
    }
}
