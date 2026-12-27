package app.klick

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.klick.crypto.KlickConnectProtocol
import app.klick.data.local.PairedPeer
import app.klick.p2p.P2pRuntime
import app.klick.p2p.WireEnvelope
import app.klick.ui.BrandMark
import app.klick.ui.KlickTheme
import app.klick.ui.PrimaryRadioButton
import app.klick.ui.RadioColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Deep-link & share receiver for Klick's timed, hybrid-signed (Ed25519 + ML-DSA-44) invite codes:
 *  - `KLICK2-...` secret invite codes (legacy `KLICK1-...` still accepted)
 *  - `klick://connect?...` (or `#...` fragment)
 *  - `Intent.ACTION_SEND` (`text/plain`) for sharing copied invite messages directly to Klick
 *
 * Never silently pins or auto-dials: verifies hybrid signatures, TTL/clock-skew bounds, and
 * persistent nonce replay cache before enabling **Accept**. On Accept, saves `PENDING_MUTUAL`
 * and sends a hybrid-signed `PAIR_ACK` over `iroh` (queued until `exp` if offline).
 */
class ConnectActivity : ComponentActivity() {
    private var incomingIntentState = mutableStateOf<Intent?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        window.statusBarColor = android.graphics.Color.rgb(16, 23, 20)
        @Suppress("DEPRECATION")
        window.navigationBarColor = android.graphics.Color.rgb(16, 23, 20)
        incomingIntentState.value = intent
        P2pRuntime.start(applicationContext)

        setContent {
            KlickTheme {
                val activeIntent by incomingIntentState
                ConnectScreen(
                    intent = activeIntent,
                    onDone = { openMain ->
                        if (openMain) {
                            startActivity(
                                Intent(this, MainActivity::class.java)
                                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                            )
                        }
                        finish()
                    }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        incomingIntentState.value = intent
    }

    @Composable
    private fun ConnectScreen(
        intent: Intent?,
        onDone: (openMain: Boolean) -> Unit
    ) {
        val app = applicationContext
        val keystore = remember { P2pRuntime.keystore(app) }
        val peerRepo = remember { P2pRuntime.peers(app) }
        val connectRepo = remember { P2pRuntime.connects(app) }
        val transport = remember { P2pRuntime.transport(app) }
        val scope = rememberCoroutineScope()

        val myIdHex = remember {
            KlickConnectProtocol.endpointIdHexFromEd25519(keystore.localIdentity().ed25519PublicKey)
        }
        val myCallsign = remember {
            app.getSharedPreferences("profile", MODE_PRIVATE).getString("callsign", "") ?: ""
        }

        val validation = remember(intent) {
            val parsed = when (intent?.action) {
                Intent.ACTION_SEND -> KlickConnectProtocol.extractFromText(intent.getStringExtra(Intent.EXTRA_TEXT))
                else -> KlickConnectProtocol.extractFromText(intent?.getStringExtra(EXTRA_RAW_LINK))
                    ?: KlickConnectProtocol.parseUri(intent?.data)
                    ?: KlickConnectProtocol.extractFromText(intent?.getStringExtra(Intent.EXTRA_TEXT))
            }
            if (parsed == null) {
                KlickConnectProtocol.ValidationResult.Invalid(
                    "This isn’t a complete Klick code. Paste the whole KLICK2-… code and try again."
                )
            } else {
                val result = KlickConnectProtocol.verifyInvite(parsed, myIdHex)
                if (result is KlickConnectProtocol.ValidationResult.Valid && connectRepo.isNonceUsedSync(parsed.nonce)) {
                    KlickConnectProtocol.ValidationResult.Invalid("This code was already used. Ask for a new one.")
                } else {
                    result
                }
            }
        }

        var nowSec by remember { mutableLongStateOf(System.currentTimeMillis() / 1000L) }
        var submitting by remember { mutableStateOf(false) }
        var statusNote by remember { mutableStateOf("") }
        var collisionPeer by remember { mutableStateOf<PairedPeer?>(null) }

        LaunchedEffect(validation) {
            while (true) {
                delay(1000L)
                nowSec = System.currentTimeMillis() / 1000L
            }
        }

        fun proceedAccept(payload: KlickConnectProtocol.KlickConnectPayload, collisionConfirmed: Boolean) {
            if (submitting) return
            submitting = true
            statusNote = "Sending your confirmation…"
            scope.launch {
                val currentSec = System.currentTimeMillis() / 1000L
                if (currentSec >= payload.exp) {
                    submitting = false
                    statusNote = "This code expired just now. Ask ${payload.cs} for a new one."
                    return@launch
                }
                val saved = connectRepo.acceptIncomingInvite(payload, collisionConfirmed)
                if (saved == null) {
                    submitting = false
                    statusNote = "This code was already used. Ask for a new one."
                    return@launch
                }
                val ack = KlickConnectProtocol.signPairAck(
                    keystore = keystore,
                    nonce = payload.nonce,
                    exp = payload.exp,
                    senderId = payload.id,
                    receiverCallsign = myCallsign.ifBlank { "FRIEND" },
                    receiverRelay = transport.networkSnapshot.value.relayUrl
                )
                val ackJson = ack.toJson()
                val senderPub = payload.senderEd25519Bytes()
                val sent = if (senderPub != null) {
                    transport.sendOneShotPairEnvelope(
                        targetEd25519Pub = senderPub,
                        relayHint = payload.relay.takeIf { it.isNotBlank() },
                        type = WireEnvelope.PAIR_ACK,
                        payloadJson = ackJson
                    )
                } else false

                if (!sent) {
                    connectRepo.enqueuePairEnvelopeUntilExp(
                        recipientPeerIdHex = payload.id,
                        envelopeType = WireEnvelope.PAIR_ACK,
                        payloadJson = ackJson,
                        expSec = payload.exp
                    )
                }
                statusNote = if (sent) {
                    "Accepted. Waiting for ${payload.cs} to confirm on their phone."
                } else {
                    "Accepted. ${payload.cs} will get your confirmation when they're back online."
                }
                delay(900L)
                onDone(true)
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(RadioColors.Pine)
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    BrandMark(34)
                    Spacer(Modifier.padding(start = 10.dp))
                    Text(
                        text = "Klick Connect",
                        color = RadioColors.Cream,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Spacer(Modifier.height(28.dp))

                when (validation) {
                    is KlickConnectProtocol.ValidationResult.Invalid -> {
                        ErrorCard("Code Not Accepted", validation.reason)
                    }
                    is KlickConnectProtocol.ValidationResult.Expired -> {
                        val p = validation.payload
                        ErrorCard(
                            "Code Expired",
                            "The code from ${p.cs} (${p.shortKeyHash}) has expired. Ask them to send a new code."
                        )
                    }
                    is KlickConnectProtocol.ValidationResult.Valid -> {
                        val p = validation.payload
                        val remainingSec = (p.exp - nowSec).coerceAtLeast(0L)
                        val expiredNow = remainingSec <= 0L
                        val existingBySameId = remember(p.id) {
                            peerRepo.findByEd25519PublicKey(p.senderEd25519Bytes() ?: ByteArray(0))
                        }
                        val existingCollision = remember(p.cs, p.id) {
                            peerRepo.listAll().firstOrNull {
                                it.callsign.equals(p.cs, ignoreCase = true) &&
                                    !it.ed25519PublicKey.contentEquals(p.senderEd25519Bytes())
                            }
                        }

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(22.dp))
                                .background(RadioColors.PineRaised)
                                .border(
                                    1.dp,
                                    if (expiredNow) RadioColors.Coral.copy(alpha = 0.55f) else RadioColors.Lime.copy(alpha = 0.45f),
                                    RoundedCornerShape(22.dp)
                                )
                                .padding(20.dp)
                        ) {
                            Text(
                                text = if (expiredNow) "CODE EXPIRED" else "CODE VERIFIED",
                                color = if (expiredNow) RadioColors.Coral else RadioColors.Lime,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 1.sp
                            )
                            Spacer(Modifier.height(10.dp))
                            Text(
                                text = p.cs,
                                color = RadioColors.Cream,
                                fontSize = 30.sp,
                                fontWeight = FontWeight.SemiBold,
                                letterSpacing = (-0.6).sp
                            )
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = "Key ${p.shortKeyHash}",
                                color = RadioColors.Lime,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium
                            )
                            Spacer(Modifier.height(3.dp))
                            Text(
                                text = "Friend ID\n${p.id.take(24)}…${p.id.takeLast(12)}",
                                color = RadioColors.Muted,
                                fontSize = 10.sp,
                                lineHeight = 14.sp
                            )

                            Spacer(Modifier.height(18.dp))
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(RadioColors.Pine)
                                    .padding(vertical = 12.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = if (expiredNow) {
                                        "Expired (0:00) — ask ${p.cs} to resend"
                                    } else {
                                        "Expires in ${formatCountdown(remainingSec)}"
                                    },
                                    color = if (expiredNow) RadioColors.Coral else RadioColors.Amber,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }

                            if (existingCollision != null) {
                                Spacer(Modifier.height(12.dp))
                                Text(
                                    text = "You already have a friend named '${existingCollision.callsign}' with a different key. You'll be asked to confirm before adding this one.",
                                    color = RadioColors.Amber,
                                    fontSize = 12.sp,
                                    lineHeight = 17.sp
                                )
                            } else if (existingBySameId != null) {
                                Spacer(Modifier.height(12.dp))
                                Text(
                                    text = "Already paired as ${existingBySameId.callsign}.",
                                    color = RadioColors.Muted,
                                    fontSize = 12.sp
                                )
                            }

                            Spacer(Modifier.height(14.dp))
                            Text(
                                text = "You both confirm before you can talk. Opening a code never adds anyone on its own.",
                                color = RadioColors.Muted,
                                fontSize = 12.sp,
                                lineHeight = 17.sp
                            )
                        }

                        if (statusNote.isNotBlank()) {
                            Spacer(Modifier.height(14.dp))
                            Text(
                                text = statusNote,
                                color = RadioColors.Lime,
                                fontSize = 12.sp,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }

                        collisionPeer?.let { clash ->
                            AlertDialog(
                                onDismissRequest = { collisionPeer = null },
                                containerColor = RadioColors.PineRaised,
                                title = { Text("Same name, different friend", color = RadioColors.Amber, fontWeight = FontWeight.SemiBold) },
                                text = {
                                    Text(
                                        "You already have a friend named '${clash.callsign}' with a different key (${clash.shortFingerprint}).\n\nAdding this one keeps both friends separate. Continue?",
                                        color = RadioColors.Cream,
                                        fontSize = 13.sp,
                                        lineHeight = 18.sp
                                    )
                                },
                                dismissButton = {
                                    TextButton(onClick = { collisionPeer = null }) {
                                        Text("Cancel", color = RadioColors.Muted)
                                    }
                                },
                                confirmButton = {
                                    TextButton(onClick = {
                                        collisionPeer = null
                                        proceedAccept(p, collisionConfirmed = true)
                                    }) {
                                        Text("Accept anyway", color = RadioColors.Amber, fontWeight = FontWeight.Bold)
                                    }
                                }
                            )
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (validation is KlickConnectProtocol.ValidationResult.Valid) {
                    val p = validation.payload
                    val remainingSec = (p.exp - nowSec).coerceAtLeast(0L)
                    val expiredNow = remainingSec <= 0L
                    val existingCollision = remember(p.cs, p.id) {
                        peerRepo.listAll().firstOrNull {
                            it.callsign.equals(p.cs, ignoreCase = true) &&
                                !it.ed25519PublicKey.contentEquals(p.senderEd25519Bytes())
                        }
                    }
                    PrimaryRadioButton(
                        label = when {
                            expiredNow -> "Expired — Ask for a New Code"
                            submitting -> "Sending…"
                            else -> "Accept & Confirm"
                        },
                        enabled = !expiredNow && !submitting,
                        onClick = {
                            if (existingCollision != null) {
                                collisionPeer = existingCollision
                            } else {
                                proceedAccept(p, collisionConfirmed = false)
                            }
                        }
                    )
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(RadioColors.PineRaised)
                        .border(1.dp, RadioColors.PineLine, RoundedCornerShape(14.dp))
                        .clickable { onDone(false) },
                    contentAlignment = Alignment.Center
                ) {
                    Text("Close", color = RadioColors.Muted, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                }
            }
        }
    }

    @Composable
    private fun ErrorCard(title: String, body: String) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(22.dp))
                .background(Color(0xFF2B1E1B))
                .border(1.dp, RadioColors.Coral.copy(alpha = 0.5f), RoundedCornerShape(22.dp))
                .padding(20.dp)
        ) {
            Text(title, color = RadioColors.Coral, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            Text(body, color = RadioColors.Cream, fontSize = 13.sp, lineHeight = 19.sp)
        }
    }

    private fun formatCountdown(sec: Long): String {
        val m = sec / 60L
        val s = sec % 60L
        return "%d:%02d".format(m, s)
    }

    companion object {
        const val EXTRA_RAW_LINK = "extra_raw_klick_link"
    }
}
