package app.klick.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.klick.data.local.VoiceDropItem
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val OutgoingBg = Color(0xFF1E2E24)
private val OutgoingBorder = Color(0xFF3E5C45)
private val IncomingUnreadBg = Color(0xFF28261A)
private val IncomingUnreadBorder = Color(0xFFB5893D)
private val IncomingReadBg = Color(0xFF161F21)
private val IncomingReadBorder = Color(0xFF283A3E)
private val TealRead = Color(0xFF7BC2BE)

@Composable
fun VoiceDropsScreen(
    drops: List<VoiceDropItem>,
    playingDropId: String?,
    snackbarHostState: SnackbarHostState,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onTogglePlayback: (VoiceDropItem) -> Unit,
    onDeleteDrop: (String) -> Unit,
    onPurgeAll: () -> Unit
) {
    var confirmPurge by remember { mutableStateOf(false) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val dateFmt = remember { SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()) }

    LaunchedEffect(Unit) {
        while (true) {
            delay(60_000L)
            now = System.currentTimeMillis()
            onRefresh()
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(RadioColors.Pine)
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "‹",
                    fontSize = 30.sp,
                    color = RadioColors.Lime,
                    modifier = Modifier
                        .clickable(onClick = onBack)
                        .padding(end = 14.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text("Voice Drops", fontSize = 22.sp, color = RadioColors.Cream, fontWeight = FontWeight.SemiBold)
                    Text("Saved encrypted · auto-deletes after 7 days", fontSize = 11.sp, color = RadioColors.Muted)
                }
                val unreadCount = drops.count { it.direction == VoiceDropItem.DIRECTION_INCOMING && !it.isRead }
                if (unreadCount > 0) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(99.dp))
                            .background(RadioColors.Amber.copy(alpha = 0.2f))
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    ) {
                        Text("$unreadCount unread", color = RadioColors.Amber, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    }
                    Spacer(Modifier.width(8.dp))
                }
                Text("${drops.size}", fontSize = 13.sp, color = RadioColors.Muted)
            }
            HorizontalDivider(color = RadioColors.PineLine)

            // Compact color legend
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                LegendDot(RadioColors.Lime, "Sent")
                LegendDot(RadioColors.Amber, "Unread")
                LegendDot(TealRead, "Read")
            }

            if (drops.isEmpty()) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(72.dp)
                            .clip(CircleShape)
                            .background(RadioColors.PineRaised),
                        contentAlignment = Alignment.Center
                    ) {
                        WaveMark(level = 0.4f, active = false)
                    }
                    Spacer(Modifier.height(18.dp))
                    Text("No voice drops stored", fontSize = 20.sp, color = RadioColors.Cream, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "Every voice message you send or receive is saved here, encrypted, and deleted after 7 days.",
                        fontSize = 13.sp,
                        color = RadioColors.Muted,
                        lineHeight = 20.sp,
                        textAlign = TextAlign.Center
                    )
                }
            } else {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 18.dp, vertical = 6.dp)
                ) {
                    drops.forEach { drop ->
                        val isPlaying = playingDropId == drop.id
                        val isIncoming = drop.direction == VoiceDropItem.DIRECTION_INCOMING
                        val isUnread = isIncoming && !drop.isRead

                        val cardBg = when {
                            !isIncoming -> OutgoingBg
                            isUnread -> IncomingUnreadBg
                            else -> IncomingReadBg
                        }
                        val cardBorder = when {
                            !isIncoming -> OutgoingBorder
                            isUnread -> IncomingUnreadBorder
                            else -> IncomingReadBorder
                        }
                        val statusText = when {
                            !isIncoming -> when (drop.status) {
                                VoiceDropItem.STATUS_SENT -> "SENT"
                                VoiceDropItem.STATUS_FAILED -> "FAILED"
                                else -> "WAITING TO SEND"
                            }
                            isUnread -> "UNREAD"
                            else -> "READ"
                        }
                        val statusColor = when {
                            !isIncoming && drop.status == VoiceDropItem.STATUS_SENT -> RadioColors.Lime
                            !isIncoming && drop.status == VoiceDropItem.STATUS_FAILED -> RadioColors.Coral
                            !isIncoming -> RadioColors.Amber
                            isUnread -> RadioColors.Amber
                            else -> TealRead
                        }

                        val remaining = (drop.expiresAtEpochMs - now).coerceAtLeast(0L)
                        val days = remaining / (24L * 60 * 60 * 1000)
                        val hours = (remaining / (60L * 60 * 1000)) % 24
                        val expiry = if (days > 0) "${days}d ${hours}h left" else "${(remaining / 60_000L).coerceAtLeast(1)}m left"
                        val codecLabel = if (drop.codec == VoiceDropItem.CODEC_OPUS) "Opus" else "ADPCM"
                        val formattedDate = remember(drop.createdAtEpochMs) { dateFmt.format(Date(drop.createdAtEpochMs)) }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 5.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .background(cardBg)
                                .border(1.dp, cardBorder, RoundedCornerShape(16.dp))
                                .padding(13.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(46.dp)
                                    .clip(CircleShape)
                                    .background(
                                        when {
                                            isPlaying -> RadioColors.Lime
                                            isUnread -> RadioColors.Amber.copy(alpha = 0.25f)
                                            !isIncoming -> RadioColors.Moss
                                            else -> Color(0xFF1F3134)
                                        }
                                    )
                                    .clickable { onTogglePlayback(drop) },
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = if (isPlaying) "■" else "▶",
                                    fontSize = 15.sp,
                                    color = when {
                                        isPlaying -> RadioColors.Pine
                                        isUnread -> RadioColors.Amber
                                        !isIncoming -> RadioColors.Lime
                                        else -> TealRead
                                    }
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = if (isIncoming) drop.peerCallsign else "You → ${drop.peerCallsign}",
                                        fontSize = 14.sp,
                                        color = RadioColors.Cream,
                                        fontWeight = if (isUnread) FontWeight.Bold else FontWeight.Medium
                                    )
                                    if (!drop.groupName.isNullOrBlank()) {
                                        Spacer(Modifier.width(6.dp))
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(6.dp))
                                                .background(Color(0xFF283730))
                                                .padding(horizontal = 6.dp, vertical = 2.dp)
                                        ) {
                                            Text(drop.groupName, color = RadioColors.Lime, fontSize = 9.sp, fontWeight = FontWeight.SemiBold)
                                        }
                                    }
                                }
                                Spacer(Modifier.height(3.dp))
                                Text(
                                    text = "$formattedDate · ${formatDuration(drop.durationMs)} · $codecLabel",
                                    fontSize = 11.sp,
                                    color = RadioColors.Muted
                                )
                                Spacer(Modifier.height(6.dp))
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(99.dp))
                                            .background(statusColor.copy(alpha = 0.16f))
                                            .padding(horizontal = 7.dp, vertical = 2.dp)
                                    ) {
                                        Text(
                                            text = statusText,
                                            fontSize = 9.sp,
                                            color = statusColor,
                                            fontWeight = FontWeight.Bold,
                                            letterSpacing = 0.4.sp
                                        )
                                    }
                                    if (!isIncoming && drop.totalRecipients > 0) {
                                        Text(
                                            text = "${drop.deliveredCount}/${drop.totalRecipients} delivered",
                                            fontSize = 10.sp,
                                            color = RadioColors.Lime,
                                            fontWeight = FontWeight.Medium
                                        )
                                    }
                                    Text(
                                        text = expiry,
                                        fontSize = 10.sp,
                                        color = if (days <= 1) RadioColors.Amber else RadioColors.Muted
                                    )
                                }
                            }
                            TextButton(onClick = { onDeleteDrop(drop.id) }) {
                                Text("Delete", color = RadioColors.Muted, fontSize = 11.sp)
                            }
                        }
                    }
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 14.dp)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (drops.isEmpty()) RadioColors.PineRaised else Color(0xFF30231F))
                        .clickable(enabled = drops.isNotEmpty()) { confirmPurge = true },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Delete all voice drops",
                        fontSize = 14.sp,
                        color = if (drops.isEmpty()) RadioColors.Muted else RadioColors.Coral,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding()
        )
    }

    if (confirmPurge) {
        AlertDialog(
            onDismissRequest = { confirmPurge = false },
            containerColor = RadioColors.PineRaised,
            shape = RoundedCornerShape(20.dp),
            title = { Text("Delete all voice drops?", color = RadioColors.Cream, fontWeight = FontWeight.SemiBold) },
            text = { Text("This permanently erases every saved voice drop on this phone.", color = RadioColors.Muted) },
            dismissButton = { TextButton(onClick = { confirmPurge = false }) { Text("Cancel", color = RadioColors.Muted) } },
            confirmButton = {
                TextButton(onClick = { confirmPurge = false; onPurgeAll() }) {
                    Text("Delete all", color = RadioColors.Coral, fontWeight = FontWeight.SemiBold)
                }
            }
        )
    }
}

@Composable
private fun LegendDot(color: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(7.dp).background(color, CircleShape))
        Spacer(Modifier.width(5.dp))
        Text(label, color = RadioColors.Muted, fontSize = 10.sp)
    }
}

private fun formatDuration(ms: Long): String {
    val sec = ((ms + 999L) / 1000L).coerceAtLeast(1L)
    return "%d:%02d".format(sec / 60L, sec % 60L)
}
