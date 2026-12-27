package app.klick.ui

import android.Manifest
import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.klick.audio.RadioCueType
import app.klick.audio.RadioSoundPack
import app.klick.crypto.CryptoPrimitives
import app.klick.service.PermissionAndBatteryHelper

/**
 * Single-snapshot Telemetry & Settings screen.
 * Uses LazyColumn with fixed unique keys backed directly by immutable StateFlow snapshots
 * so sections NEVER duplicate across recompositions or updates.
 */
@Composable
fun SettingsScreen(
    context: Context,
    state: KlickUiState,
    refreshKey: Int,
    onBack: () -> Unit,
    onBluetooth: () -> Unit,
    onMicrophone: () -> Unit,
    onNotifications: () -> Unit,
    onBattery: () -> Unit,
    messageSoundTitle: String,
    onChooseMessageSound: () -> Unit,
    onManageMessageAlerts: () -> Unit,
    onSelectSoundPack: (RadioSoundPack) -> Unit,
    onPreviewSoundPack: (RadioSoundPack) -> Unit,
    onToggleSquelchTail: (Boolean) -> Unit,
    onToggleRogerBeep: (Boolean) -> Unit,
    onPreviewCue: (RadioCueType) -> Unit,
    onSaveDevRelay: (String) -> Unit,
    onExportBackup: () -> Unit,
    onRestoreBackup: () -> Unit
) {
    val bleAllowed = remember(refreshKey) { PermissionAndBatteryHelper.hasBlePermissions(context) }
    val bleOn = remember(refreshKey, bleAllowed) {
        if (bleAllowed) context.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true else false
    }
    val micAllowed = remember(refreshKey) { PermissionAndBatteryHelper.hasMicPermission(context) }
    val notifAllowed = remember(refreshKey) {
        (Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
            (context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() != false)
    }
    val batteryOk = remember(refreshKey) { PermissionAndBatteryHelper.isIgnoringBatteryOptimizations(context) }

    // Hidden developer override unlocked only by tapping the Telemetry header 5 times
    var devTapCount by remember { mutableIntStateOf(0) }
    val showDevRelay = devTapCount >= 5 || state.devRelayOverride.isNotBlank()
    var relayDraft by remember(state.devRelayOverride) { mutableStateOf(state.devRelayOverride) }
    val snap = state.networkSnapshot
    val rl = state.rateLimitStats

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(RadioColors.Pine)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 20.dp)
    ) {
        item(key = "header") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp, bottom = 20.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "‹",
                    fontSize = 30.sp,
                    color = RadioColors.Lime,
                    modifier = Modifier.clickable(onClick = onBack).padding(end = 14.dp)
                )
                Column {
                    Text("Settings", fontSize = 23.sp, color = RadioColors.Cream, fontWeight = FontWeight.SemiBold)
                    Text("Permissions, sounds, backup & connection info", fontSize = 12.sp, color = RadioColors.Muted)
                }
            }
        }

        item(key = "permissions") {
            Text("PERMISSIONS", fontSize = 10.sp, color = RadioColors.Muted, letterSpacing = 1.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(RadioColors.PineRaised)
                    .border(1.dp, RadioColors.PineLine, RoundedCornerShape(16.dp))
                    .padding(horizontal = 14.dp)
            ) {
                PermissionRow("Bluetooth", "Find phones nearby to pair, without sharing location", if (!bleAllowed) "Needed" else if (bleOn) "Ready" else "Off", bleAllowed && bleOn, if (bleAllowed && bleOn) "Manage" else if (bleAllowed) "Turn on" else "Allow", onBluetooth)
                HorizontalDivider(color = RadioColors.PineLine)
                PermissionRow("Microphone", "Used only while you hold the talk button", if (micAllowed) "Allowed" else "Needed", micAllowed, if (micAllowed) "Settings" else "Allow", onMicrophone)
                HorizontalDivider(color = RadioColors.PineLine)
                PermissionRow("Notifications", "Keeps the radio on and alerts you to messages", if (notifAllowed) "Allowed" else "Off", notifAllowed, if (notifAllowed) "Manage" else "Allow", onNotifications)
                HorizontalDivider(color = RadioColors.PineLine)
                PermissionRow("Battery optimization", "Stop your phone from sleeping Klick in the background", if (batteryOk) "Unrestricted" else "Optimized", batteryOk, if (batteryOk) "Manage" else "Disable", onBattery)
            }
            Spacer(Modifier.height(22.dp))
        }

        item(key = "notification_sounds") {
            Text("NOTIFICATION SOUNDS", fontSize = 10.sp, color = RadioColors.Muted, letterSpacing = 1.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(RadioColors.PineRaised)
                    .border(1.dp, RadioColors.PineLine, RoundedCornerShape(16.dp))
                    .padding(horizontal = 14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)
                        .clickable(role = Role.Button, onClick = onChooseMessageSound).padding(vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Background message sound", fontSize = 14.sp, color = RadioColors.Cream, fontWeight = FontWeight.Medium)
                        Text(messageSoundTitle, fontSize = 12.sp, color = RadioColors.Muted)
                    }
                    Spacer(Modifier.width(8.dp))
                    Text("›", fontSize = 20.sp, color = RadioColors.Lime)
                }
                HorizontalDivider(color = RadioColors.PineLine)
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)
                        .clickable(role = Role.Button, onClick = onManageMessageAlerts).padding(vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Manage in Android", fontSize = 14.sp, color = RadioColors.Cream, fontWeight = FontWeight.Medium)
                        Text("Alerts for texts and voice drops while Klick is in the background", fontSize = 12.sp, color = RadioColors.Muted)
                    }
                    Spacer(Modifier.width(8.dp))
                    Text("›", fontSize = 20.sp, color = RadioColors.Lime)
                }
            }
            Spacer(Modifier.height(22.dp))
        }

        item(key = "sound_pack") {
            Text("RADIO SOUND CUES", fontSize = 10.sp, color = RadioColors.Muted, letterSpacing = 1.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(RadioColors.PineRaised)
                    .border(1.dp, RadioColors.PineLine, RoundedCornerShape(16.dp))
                    .padding(horizontal = 14.dp, vertical = 6.dp)
            ) {
                RadioSoundPack.entries.forEachIndexed { idx, pack ->
                    if (idx > 0) HorizontalDivider(color = RadioColors.PineLine)
                    val selected = state.soundPack == pack
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelectSoundPack(pack) }
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(if (selected) RadioColors.Lime else RadioColors.PineLine)
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = pack.label,
                                fontSize = 14.sp,
                                color = if (selected) RadioColors.Lime else RadioColors.Cream,
                                fontWeight = FontWeight.Medium
                            )
                            Text(pack.subtitle, fontSize = 11.sp, color = RadioColors.Muted)
                        }
                        if (pack != RadioSoundPack.SILENT) {
                            TextButton(onClick = { onPreviewSoundPack(pack) }) {
                                Text("Tail", color = RadioColors.Lime, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }

                if (state.soundPack != RadioSoundPack.SILENT) {
                    HorizontalDivider(color = RadioColors.PineLine)
                    Spacer(Modifier.height(8.dp))
                    CueToggleRow(
                        title = "Squelch tail hiss",
                        subtitle = "Band-pass FM static & gate-closure snap",
                        checked = state.squelchTailEnabled,
                        onCheckedChange = onToggleSquelchTail
                    )
                    CueToggleRow(
                        title = "Roger beep / talk-permit tone",
                        subtitle = "Turn off for pure analog squelch only",
                        checked = state.rogerBeepEnabled,
                        onCheckedChange = onToggleRogerBeep
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "AUDITION CURRENT CUES",
                        fontSize = 9.sp,
                        color = RadioColors.Muted,
                        letterSpacing = 0.8.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(Modifier.height(7.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        CuePreviewChip("PTT Start", Modifier.weight(1f)) { onPreviewCue(RadioCueType.PTT_START) }
                        CuePreviewChip("Roger", Modifier.weight(1f)) { onPreviewCue(RadioCueType.PTT_END) }
                        CuePreviewChip("Incoming", Modifier.weight(1f)) { onPreviewCue(RadioCueType.INCOMING) }
                        CuePreviewChip("ACK", Modifier.weight(1f)) { onPreviewCue(RadioCueType.ACK) }
                    }
                }
            }
            Spacer(Modifier.height(22.dp))
        }

        item(key = "backup") {
            Text("ENCRYPTED BACKUP", fontSize = 10.sp, color = RadioColors.Muted, letterSpacing = 1.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(RadioColors.PineRaised)
                    .border(1.dp, RadioColors.PineLine, RoundedCornerShape(16.dp))
                    .padding(14.dp)
            ) {
                Text(
                    text = "Password-protected archive of your identity and paired friends. Restore it on a new phone to pick up where you left off.",
                    fontSize = 12.sp,
                    color = RadioColors.Muted,
                    lineHeight = 17.sp
                )
                Spacer(Modifier.height(12.dp))
                Row {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(11.dp))
                            .background(RadioColors.Lime)
                            .clickable(onClick = onExportBackup)
                            .padding(vertical = 11.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("Export backup", color = RadioColors.Pine, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    }
                    Spacer(Modifier.width(10.dp))
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(11.dp))
                            .background(RadioColors.Pine)
                            .border(1.dp, RadioColors.PineLine, RoundedCornerShape(11.dp))
                            .clickable(onClick = onRestoreBackup)
                            .padding(vertical = 11.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("Restore backup", color = RadioColors.Cream, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
            HorizontalDivider(color = RadioColors.PineLine)
            Spacer(Modifier.height(18.dp))
        }

        item(key = "telemetry_card") {
            Column(modifier = Modifier.fillMaxWidth().clickable { if (devTapCount < 5) devTapCount++ }) {
                Text("Crypto & iroh Telemetry", fontSize = 19.sp, color = RadioColors.Cream, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                Text(
                    text = if (state.identity?.strongBoxBacked == true) "Hardware security: StrongBox Keymaster" else "Hardware security: TEE Android Keystore",
                    fontSize = 11.sp,
                    color = RadioColors.Lime
                )
            }
            Spacer(Modifier.height(12.dp))

            TelemetryRow(
                "Local Ed25519 / iroh Endpoint ID",
                state.identity?.let { CryptoPrimitives.toFingerprintColonHex(CryptoPrimitives.fromHex(it.ed25519FingerprintHex) ?: ByteArray(0)) } ?: "—",
                "Short ID: ${snap.endpointIdShort.ifBlank { "Binding…" }} · strictly pinned by paired friends"
            )
            TelemetryRow(
                "Local X25519 key-agreement",
                state.identity?.let { CryptoPrimitives.toFingerprintColonHex(CryptoPrimitives.fromHex(it.x25519FingerprintHex) ?: ByteArray(0)) } ?: "—",
                "Used for ephemeral BLE pairing verification"
            )
            TelemetryRow(
                "Local ML-DSA-44 signing key",
                state.identity?.let { CryptoPrimitives.toFingerprintColonHex(CryptoPrimitives.fromHex(it.mldsa44FingerprintHex) ?: ByteArray(0)) } ?: "—",
                "Post-quantum hybrid signatures (FIPS 204) for invites, vouches and identity"
            )

            Spacer(Modifier.height(12.dp))
            Text("IROH NETWORK & RELAY", fontSize = 10.sp, color = RadioColors.Muted, letterSpacing = 1.sp, fontWeight = FontWeight.SemiBold)
            StatusRow("Preset", "presets::N0 (auto multi-region public relays)", true)
            StatusRow("Storage & DB", "Google Tink + DataStore + SQLCipher 4.22 (AES-256)", true)
            StatusRow("Voice codec", "Concentus Opus 18 kbps (FEC + DTX) + DSP denoiser", true)
            StatusRow(
                "UWB proximity hardware",
                if (PermissionAndBatteryHelper.hasUwbHardware(context)) "Detected (ready for future ranging)" else "Not present on this phone",
                PermissionAndBatteryHelper.hasUwbHardware(context)
            )
            StatusRow("Home relay", snap.relayUrl.ifBlank { "Selecting nearest relay…" }, snap.relayConnected)
            StatusRow("Bound UDP sockets", snap.boundSockets.joinToString(", ").ifBlank { "Binding…" }, snap.boundSockets.isNotEmpty())
            StatusRow("Public IPv4 candidate", snap.publicIpv4Endpoint ?: "Discovering…", snap.publicIpv4Endpoint != null)
            StatusRow("Direct IPv6 candidate", snap.publicIpv6Endpoint ?: "Unavailable on network", snap.publicIpv6Endpoint != null)
            StatusRow("LAN direct candidate", snap.lanEndpoint ?: "Unavailable", snap.lanEndpoint != null)
            StatusRow("Active peers", "${snap.connectedPeers} live · ${snap.discoveryLookups} lookups", snap.connectedPeers > 0)

            Spacer(Modifier.height(12.dp))
            Text("TRAFFIC COUNTERS", fontSize = 10.sp, color = RadioColors.Muted, letterSpacing = 1.sp, fontWeight = FontWeight.SemiBold)
            StatusRow("Audio frames", "TX ${snap.txFrames} · RX ${snap.rxFrames} · Dropped ${rl.audioDropped}", snap.txFrames > 0 || snap.rxFrames > 0)
            StatusRow("Encrypted short texts", "TX ${snap.txText} · RX ${snap.rxText}", snap.txText > 0 || snap.rxText > 0)
            StatusRow("Offline queue flushed", "${snap.queueFlushed} delivered", snap.queueFlushed > 0)
            Spacer(Modifier.height(20.dp))
        }

        if (showDevRelay) {
            item(key = "dev_relay_override") {
                Text("DEVELOPER RELAY OVERRIDE", fontSize = 10.sp, color = RadioColors.Amber, letterSpacing = 1.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(8.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(RadioColors.PineRaised)
                        .border(1.dp, RadioColors.Amber.copy(alpha = 0.4f), RoundedCornerShape(16.dp))
                        .padding(14.dp)
                ) {
                    Text(
                        text = "Optional custom iroh relay URL for lab testing. Leaving blank always uses presets::N0.",
                        fontSize = 11.sp,
                        color = RadioColors.Muted
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = relayDraft,
                            onValueChange = { relayDraft = it },
                            singleLine = true,
                            placeholder = { Text("https://relay.example.com", color = RadioColors.Muted, fontSize = 12.sp) },
                            modifier = Modifier.weight(1f),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedTextColor = RadioColors.Cream,
                                unfocusedTextColor = RadioColors.Cream,
                                focusedBorderColor = RadioColors.Lime,
                                unfocusedBorderColor = RadioColors.PineLine
                            )
                        )
                        TextButton(onClick = { onSaveDevRelay(relayDraft) }) {
                            Text("Apply", color = RadioColors.Lime, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun PermissionRow(
    title: String,
    desc: String,
    status: String,
    ready: Boolean,
    action: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp, color = RadioColors.Cream, fontWeight = FontWeight.Medium)
            Text(desc, fontSize = 11.sp, color = RadioColors.Muted)
            Text(status, fontSize = 10.sp, color = if (ready) RadioColors.Lime else RadioColors.Amber, fontWeight = FontWeight.SemiBold)
        }
        Spacer(Modifier.width(8.dp))
        TextButton(onClick = onClick) {
            Text(action, color = if (ready) RadioColors.Muted else RadioColors.Lime, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun TelemetryRow(title: String, value: String, detail: String) {
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 7.dp)) {
        Text(title, fontSize = 12.sp, color = RadioColors.Cream, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(3.dp))
        Text(value, fontSize = 9.sp, color = RadioColors.Lime, lineHeight = 13.sp)
        Text(detail, fontSize = 10.sp, color = RadioColors.Muted)
    }
}

@Composable
private fun CueToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontSize = 13.sp, color = RadioColors.Cream, fontWeight = FontWeight.Medium)
            Text(subtitle, fontSize = 10.sp, color = RadioColors.Muted)
        }
        Spacer(Modifier.width(8.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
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

@Composable
private fun CuePreviewChip(
    label: String,
    modifier: Modifier,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(RadioColors.Pine)
            .border(1.dp, RadioColors.PineLine, RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 9.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            fontSize = 10.sp,
            color = RadioColors.Lime,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1
        )
    }
}

@Composable
private fun StatusRow(title: String, status: String, active: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontSize = 12.sp, color = RadioColors.Cream, fontWeight = FontWeight.Medium)
            Text(status, fontSize = 10.sp, color = RadioColors.Muted)
        }
        Box(Modifier.size(7.dp).background(if (active) RadioColors.Lime else RadioColors.PineLine, CircleShape))
    }
}
