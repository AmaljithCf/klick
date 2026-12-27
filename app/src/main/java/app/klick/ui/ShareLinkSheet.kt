package app.klick.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import app.klick.ConnectActivity
import app.klick.crypto.KlickConnectProtocol
import app.klick.data.local.ConnectInviteItem
import app.klick.data.local.PendingMutualItem
import kotlinx.coroutines.delay

/**
 * Secret Invite Code sheet for Klick's timed, hybrid-signed (Ed25519 + ML-DSA-44), single-use pairing flow.
 *  - Generates an opaque, masked, SHA-256 checksummed `KLICK2-...` code (no URL, no domain).
 *  - TTL presets: 1m, 3m, 5m, 10m, 1h.
 *  - Copy Code, Share via `Intent.ACTION_SEND`, and Paste & Verify directly in-app.
 *  - Tracks outbound `INVITE_PENDING` live countdown and locked `PAIR_ACK` confirmation.
 */
@Composable
fun ShareLinkSheet(
    outboundInvites: List<ConnectInviteItem>,
    pendingMutual: List<PendingMutualItem>,
    qrCodeForInvite: (ConnectInviteItem) -> String?,
    onCreateAndShareInvite: (ttlSec: Long, onReady: (ConnectInviteItem) -> Unit) -> Unit,
    onConfirmInviteAck: (nonce: String) -> Unit,
    onRejectInviteAck: (nonce: String) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var selectedTtlSec by remember { mutableLongStateOf(300L) } // default 5m
    var nowSec by remember { mutableLongStateOf(System.currentTimeMillis() / 1000L) }
    var pasteInput by remember { mutableStateOf("") }
    var pasteError by remember { mutableStateOf("") }
    var qrInviteNonce by remember { mutableStateOf<String?>(null) }
    var showQrScanner by remember { mutableStateOf(false) }

    val camLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            showQrScanner = true
        } else {
            Toast.makeText(
                context,
                "Camera permission is needed to scan a QR code. You can paste the code instead.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    LaunchedEffect(Unit) {
        while (true) {
            delay(1000L)
            nowSec = System.currentTimeMillis() / 1000L
        }
    }

    fun copyToClipboard(code: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("Klick Secret Code", code))
        Toast.makeText(context, "Invite code copied", Toast.LENGTH_SHORT).show()
    }

    fun shareInvite(invite: ConnectInviteItem) {
        val rem = formatRemaining((invite.expSec - nowSec).coerceAtLeast(0L))
        val shareText = "Klick invite code (expires in $rem — paste it in Klick to pair with me):\n${invite.urlScheme}"
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Klick invite code")
            putExtra(Intent.EXTRA_TEXT, shareText)
        }
        context.startActivity(Intent.createChooser(sendIntent, "Share Klick invite code"))
    }

    fun openPastedCode(raw: String) {
        val parsed = KlickConnectProtocol.extractFromText(raw)
        if (parsed == null) {
            pasteError = "That code isn’t complete. Copy the whole invite code and try again."
            return
        }
        pasteError = ""
        val intent = Intent(context, ConnectActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            putExtra(ConnectActivity.EXTRA_RAW_LINK, raw)
        }
        onDismiss()
        context.startActivity(intent)
    }

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 680.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(RadioColors.PineRaised)
                .border(1.dp, RadioColors.PineLine, RoundedCornerShape(24.dp))
                .padding(20.dp)
                .verticalScroll(rememberScrollState())
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Secret Invite Code", fontSize = 20.sp, color = RadioColors.Cream, fontWeight = FontWeight.SemiBold)
                    Text("Single-use · expires automatically", fontSize = 11.sp, color = RadioColors.Muted)
                }
                TextButton(onClick = onDismiss) { Text("Close", color = RadioColors.Muted) }
            }

            Spacer(Modifier.height(10.dp))
            Text(
                text = "Create a one-time code and send it to your friend in any chat. They paste it in Klick to connect with you.",
                color = RadioColors.Muted,
                fontSize = 11.sp,
                lineHeight = 15.sp
            )

            Spacer(Modifier.height(14.dp))
            Text(
                text = "EXPIRES AFTER",
                color = RadioColors.Muted,
                fontSize = 10.sp,
                letterSpacing = 1.sp,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(8.dp))

            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                KlickConnectProtocol.TTL_PRESETS.forEach { (sec, label) ->
                    val selected = selectedTtlSec == sec
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (selected) RadioColors.Moss else RadioColors.Pine)
                            .border(1.dp, if (selected) RadioColors.Lime else RadioColors.PineLine, RoundedCornerShape(10.dp))
                            .clickable { selectedTtlSec = sec }
                            .padding(vertical = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = label,
                            color = if (selected) RadioColors.Lime else RadioColors.Cream,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .clip(RoundedCornerShape(13.dp))
                        .background(RadioColors.Lime)
                        .clickable {
                            onCreateAndShareInvite(selectedTtlSec) { item -> shareInvite(item) }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text("Share", color = RadioColors.Pine, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .clip(RoundedCornerShape(13.dp))
                        .background(RadioColors.Pine)
                        .border(1.dp, RadioColors.Lime.copy(alpha = 0.55f), RoundedCornerShape(13.dp))
                        .clickable {
                            onCreateAndShareInvite(selectedTtlSec) { item ->
                                copyToClipboard(item.urlScheme)
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text("Copy Code", color = RadioColors.Lime, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                }
                Box(
                    modifier = Modifier
                        .weight(0.85f)
                        .height(48.dp)
                        .clip(RoundedCornerShape(13.dp))
                        .background(RadioColors.Pine)
                        .border(1.dp, RadioColors.Lime.copy(alpha = 0.55f), RoundedCornerShape(13.dp))
                        .clickable {
                            onCreateAndShareInvite(selectedTtlSec) { item ->
                                qrInviteNonce = item.nonce
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text("QR Code", color = RadioColors.Lime, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                }
            }

            // Paste & Verify received secret code directly inside Klick
            Spacer(Modifier.height(18.dp))
            HorizontalDivider(color = RadioColors.PineLine)
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "PASTE OR SCAN A CODE",
                    color = RadioColors.Muted,
                    fontSize = 10.sp,
                    letterSpacing = 1.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = {
                    if (context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                        showQrScanner = true
                    } else {
                        camLauncher.launch(Manifest.permission.CAMERA)
                    }
                }) {
                    Text("Scan QR", color = RadioColors.Lime, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                }
                TextButton(onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                    if (clip.isNotBlank()) {
                        pasteInput = clip
                        pasteError = ""
                    } else {
                        pasteError = "Clipboard is empty."
                    }
                }) {
                    Text("Paste", color = RadioColors.Lime, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            OutlinedTextField(
                value = pasteInput,
                onValueChange = { pasteInput = it; pasteError = "" },
                singleLine = true,
                placeholder = { Text("KLICK2-…", color = RadioColors.Muted, fontSize = 12.sp, fontFamily = FontFamily.Monospace) },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = RadioColors.Cream,
                    unfocusedTextColor = RadioColors.Cream,
                    focusedBorderColor = RadioColors.Lime,
                    unfocusedBorderColor = RadioColors.PineLine,
                    cursorColor = RadioColors.Lime
                )
            )
            if (pasteError.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(pasteError, color = RadioColors.Coral, fontSize = 11.sp)
            }
            Spacer(Modifier.height(8.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(42.dp)
                    .clip(RoundedCornerShape(11.dp))
                    .background(if (pasteInput.isNotBlank()) RadioColors.Moss else RadioColors.Pine)
                    .border(
                        1.dp,
                        if (pasteInput.isNotBlank()) RadioColors.Lime.copy(alpha = 0.6f) else RadioColors.PineLine,
                        RoundedCornerShape(11.dp)
                    )
                    .clickable(enabled = pasteInput.isNotBlank()) { openPastedCode(pasteInput) },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "Open Code",
                    color = if (pasteInput.isNotBlank()) RadioColors.Lime else RadioColors.Muted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }

            // Active outbound invites (INVITE_PENDING countdown or LOCKED_ACK_RECEIVED confirm)
            val relevantOut = outboundInvites.filter {
                it.state == ConnectInviteItem.STATE_INVITE_PENDING ||
                    it.state == ConnectInviteItem.STATE_LOCKED_ACK_RECEIVED ||
                    it.state == ConnectInviteItem.STATE_EXPIRED
            }.take(5)

            if (relevantOut.isNotEmpty()) {
                Spacer(Modifier.height(18.dp))
                HorizontalDivider(color = RadioColors.PineLine)
                Spacer(Modifier.height(12.dp))
                Text(
                    text = "ACTIVE CODES",
                    color = RadioColors.Muted,
                    fontSize = 10.sp,
                    letterSpacing = 1.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(Modifier.height(8.dp))

                relevantOut.forEach { invite ->
                    val rem = (invite.expSec - nowSec).coerceAtLeast(0L)
                    val isExpired = invite.state == ConnectInviteItem.STATE_EXPIRED ||
                        (invite.state == ConnectInviteItem.STATE_INVITE_PENDING && rem <= 0L)
                    val codePreview = if (invite.urlScheme.length > 22) {
                        "${invite.urlScheme.take(15)}…${invite.urlScheme.takeLast(6)}"
                    } else invite.urlScheme

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(
                                when {
                                    invite.state == ConnectInviteItem.STATE_LOCKED_ACK_RECEIVED -> Color(0xFF222B1E)
                                    isExpired -> Color(0xFF2B1E1B)
                                    else -> RadioColors.Pine
                                }
                            )
                            .border(
                                1.dp,
                                when {
                                    invite.state == ConnectInviteItem.STATE_LOCKED_ACK_RECEIVED -> RadioColors.Lime.copy(alpha = 0.6f)
                                    isExpired -> RadioColors.Coral.copy(alpha = 0.45f)
                                    else -> RadioColors.PineLine
                                },
                                RoundedCornerShape(12.dp)
                            )
                            .padding(12.dp)
                    ) {
                        when {
                            invite.state == ConnectInviteItem.STATE_LOCKED_ACK_RECEIVED -> {
                                Text("ACCEPTED YOUR CODE", color = RadioColors.Lime, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = "${invite.lockedReceiverCs ?: "Friend"} (${invite.lockedReceiverShortHash ?: "—"})",
                                    color = RadioColors.Cream,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = "Confirm to add them as a friend and start talking.",
                                    color = RadioColors.Muted,
                                    fontSize = 11.sp
                                )
                                Spacer(Modifier.height(8.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .clip(RoundedCornerShape(9.dp))
                                            .background(RadioColors.Lime)
                                            .clickable { onConfirmInviteAck(invite.nonce) }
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
                                            .clickable { onRejectInviteAck(invite.nonce) }
                                            .padding(vertical = 8.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text("Reject", color = RadioColors.Coral, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                    }
                                }
                            }
                            isExpired -> {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("EXPIRED · $codePreview", color = RadioColors.Coral, fontSize = 10.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                                        Text("Code expired before confirmation", color = RadioColors.Muted, fontSize = 11.sp)
                                    }
                                    TextButton(onClick = {
                                        onCreateAndShareInvite(selectedTtlSec) { fresh -> shareInvite(fresh) }
                                    }) {
                                        Text("Resend", color = RadioColors.Lime, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                    }
                                }
                            }
                            else -> {
                                Text("Waiting for friend · ${formatRemaining(rem)}", color = RadioColors.Amber, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                Text(codePreview, color = RadioColors.Cream.copy(alpha = 0.78f), fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                                Spacer(Modifier.height(8.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    val qrOpen = qrInviteNonce == invite.nonce
                                    InviteActionButton(
                                        label = "Copy",
                                        primary = false,
                                        modifier = Modifier.weight(1f),
                                        onClick = { copyToClipboard(invite.urlScheme) }
                                    )
                                    InviteActionButton(
                                        label = "Share",
                                        primary = true,
                                        modifier = Modifier.weight(1f),
                                        onClick = { shareInvite(invite) }
                                    )
                                    InviteActionButton(
                                        label = if (qrOpen) "Hide QR" else "QR Code",
                                        primary = qrOpen,
                                        modifier = Modifier.weight(1f),
                                        onClick = { qrInviteNonce = if (qrOpen) null else invite.nonce }
                                    )
                                }
                                if (qrInviteNonce == invite.nonce) {
                                    val companionCode = remember(invite.nonce, invite.expSec, invite.urlScheme) { qrCodeForInvite(invite) }
                                    val qrBitmap = remember(companionCode) { companionCode?.let { encodeQrBitmap(it, 640) } }
                                    if (qrBitmap != null) {
                                        Spacer(Modifier.height(10.dp))
                                        Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                                            Image(
                                                bitmap = qrBitmap.asImageBitmap(),
                                                contentDescription = "QR code for this invite",
                                                modifier = Modifier
                                                    .size(200.dp)
                                                    .clip(RoundedCornerShape(12.dp))
                                            )
                                        }
                                        Spacer(Modifier.height(6.dp))
                                        Text(
                                            "Your friend can scan this with Klick instead of pasting the code.",
                                            color = RadioColors.Muted,
                                            fontSize = 10.sp
                                        )
                                    } else {
                                        Spacer(Modifier.height(6.dp))
                                        Text(
                                            "Couldn’t build a QR code for this invite — use Copy or Share instead.",
                                            color = RadioColors.Coral,
                                            fontSize = 10.sp
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Receiver-side PENDING_MUTUAL status list
            val activeMutual = pendingMutual.filter { it.state == PendingMutualItem.STATE_PENDING_MUTUAL }.take(4)
            if (activeMutual.isNotEmpty()) {
                Spacer(Modifier.height(16.dp))
                HorizontalDivider(color = RadioColors.PineLine)
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "WAITING FOR THEM TO CONFIRM",
                    color = RadioColors.Muted,
                    fontSize = 10.sp,
                    letterSpacing = 1.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(Modifier.height(6.dp))
                activeMutual.forEach { pm ->
                    val rem = (pm.expSec - nowSec).coerceAtLeast(0L)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 3.dp)
                            .clip(RoundedCornerShape(11.dp))
                            .background(RadioColors.Pine)
                            .padding(11.dp)
                    ) {
                        Text(
                            text = "${pm.senderCs} (${pm.senderShortHash})",
                            color = RadioColors.Cream,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = if (rem > 0L) "Waiting for confirmation · ${formatRemaining(rem)} left" else "Expired before they confirmed",
                            color = if (rem > 0L) RadioColors.Amber else RadioColors.Coral,
                            fontSize = 10.sp
                        )
                    }
                }
            }
        }
    }

    if (showQrScanner) {
        QrScannerDialog(
            onDecoded = { text ->
                showQrScanner = false
                openPastedCode(text)
            },
            onDismiss = { showQrScanner = false }
        )
    }
}

@Composable
private fun InviteActionButton(
    label: String,
    primary: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .height(36.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(if (primary) RadioColors.Lime else RadioColors.PineRaised)
            .border(1.dp, if (primary) RadioColors.Lime else RadioColors.PineLine, RoundedCornerShape(9.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (primary) RadioColors.Pine else RadioColors.Cream,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1
        )
    }
}

private fun formatRemaining(sec: Long): String {
    val m = sec / 60L
    val s = sec % 60L
    return "%d:%02d".format(m, s)
}
