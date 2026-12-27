package app.klick

import android.Manifest
import android.app.KeyguardManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.RingtoneManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.KeyEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.klick.bluetooth.BlePairingManager
import app.klick.bluetooth.PairingSnapshot
import app.klick.data.local.GroupInfoItem
import app.klick.data.local.HeartbeatMode
import app.klick.data.local.PairedPeer
import app.klick.p2p.P2pRuntime
import app.klick.service.CoalescedNotifier
import app.klick.service.PermissionAndBatteryHelper
import app.klick.ui.KlickTheme
import app.klick.ui.KlickViewModel
import app.klick.ui.CreateGroupDialog
import app.klick.ui.GroupInfoSheet
import app.klick.ui.OnboardingScreen
import app.klick.ui.PairingModal
import app.klick.ui.RadioColors
import app.klick.ui.SettingsScreen
import app.klick.ui.ShareConnectionSheet
import app.klick.ui.ShareLinkSheet
import app.klick.ui.VoiceDropsScreen
import app.klick.ui.WalkieTalkieScreen
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private var volumePttHeld = false
    private var headsetPttHeld = false
    private var mediaSession: MediaSession? = null

    companion object {
        const val EXTRA_TILE_START_RADIO = "tile_start_radio"
    }

    private val viewModel: KlickViewModel by lazy {
        ViewModelProvider(this, object : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                val app = applicationContext
                @Suppress("UNCHECKED_CAST")
                return KlickViewModel(
                    appContext = app,
                    keystore = P2pRuntime.keystore(app),
                    peerRepo = P2pRuntime.peers(app),
                    groupRepo = P2pRuntime.groups(app),
                    connectRepo = P2pRuntime.connects(app),
                    dropStore = P2pRuntime.voiceDrops(app),
                    textStore = P2pRuntime.textMessages(app),
                    transport = P2pRuntime.transport(app)
                ) as T
            }
        })[KlickViewModel::class.java]
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        window.statusBarColor = android.graphics.Color.rgb(16, 23, 20)
        @Suppress("DEPRECATION")
        window.navigationBarColor = android.graphics.Color.rgb(16, 23, 20)
        setupHeadsetPtt()
        if (intent?.getBooleanExtra(EXTRA_TILE_START_RADIO, false) == true) {
            intent.removeExtra(EXTRA_TILE_START_RADIO)
            viewModel.startForegroundService()
        }
        setContent {
            val radioVolumeStream by viewModel.radioVolumeStream.collectAsState()
            LaunchedEffect(radioVolumeStream) { volumeControlStream = radioVolumeStream }
            KlickTheme {
                KlickRoot(viewModel)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_TILE_START_RADIO, false)) {
            intent.removeExtra(EXTRA_TILE_START_RADIO)
            viewModel.startForegroundService()
        }
    }

    override fun onStart() {
        super.onStart()
        mediaSession?.isActive = true
    }

    override fun onStop() {
        mediaSession?.isActive = false
        volumePttHeld = false
        headsetPttHeld = false
        if (viewModel.uiState.value.isPttActive) viewModel.stopPtt()
        super.onStop()
    }

    override fun onDestroy() {
        mediaSession?.release()
        mediaSession = null
        super.onDestroy()
    }

    /** Earbud / headset play button acts as push-to-talk while Klick is on screen. */
    private fun setupHeadsetPtt() {
        val session = MediaSession(this, "KlickPtt")
        session.setCallback(object : MediaSession.Callback() {
            @Suppress("DEPRECATION")
            override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                val event = mediaButtonIntent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return false
                val isPttButton = event.keyCode == KeyEvent.KEYCODE_HEADSETHOOK ||
                    event.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
                    event.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY
                if (!isPttButton) return false
                if (!viewModel.uiState.value.onboarded || !PermissionAndBatteryHelper.hasMicPermission(this@MainActivity)) return false
                when (event.action) {
                    KeyEvent.ACTION_DOWN -> {
                        if (!headsetPttHeld && event.repeatCount == 0) {
                            headsetPttHeld = true
                            viewModel.startPtt()
                        }
                        return true
                    }
                    KeyEvent.ACTION_UP -> {
                        if (headsetPttHeld) {
                            headsetPttHeld = false
                            viewModel.stopPtt()
                        }
                        return true
                    }
                }
                return false
            }
        }, Handler(Looper.getMainLooper()))
        session.setPlaybackState(
            PlaybackState.Builder()
                .setState(PlaybackState.STATE_STOPPED, 0L, 1f)
                .setActions(PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_PLAY)
                .build()
        )
        mediaSession = session
    }

    /** Hardware Volume Down push-to-talk mapping when onboarded & mic permitted. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN &&
            viewModel.uiState.value.onboarded &&
            PermissionAndBatteryHelper.hasMicPermission(this)
        ) {
            when (event.action) {
                KeyEvent.ACTION_DOWN -> {
                    if (!volumePttHeld && event.repeatCount == 0) {
                        volumePttHeld = true
                        viewModel.startPtt()
                    }
                    return true
                }
                KeyEvent.ACTION_UP -> {
                    if (volumePttHeld) {
                        volumePttHeld = false
                        viewModel.stopPtt()
                    }
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }
}

@Composable
private fun KlickRoot(viewModel: KlickViewModel) {
    val state by viewModel.uiState.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var showPairing by remember { mutableStateOf(false) }
    var showShareLink by remember { mutableStateOf(false) }
    var showVoiceDrops by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var shareTargetPeer by remember { mutableStateOf<PairedPeer?>(null) }
    var showCreateGroup by remember { mutableStateOf(false) }
    var createGroupPreselectPeerId by remember { mutableStateOf<String?>(null) }
    var activeGroupInfoId by remember { mutableStateOf<String?>(null) }
    var permissionRefresh by remember { mutableIntStateOf(0) }
    var pendingBleAction by remember { mutableStateOf("") }
    var pairSnapshot by remember { mutableStateOf(PairingSnapshot()) }

    var backupExportDialog by remember { mutableStateOf(false) }
    var backupRestoreDialog by remember { mutableStateOf(false) }
    var pendingRestoreContent by remember { mutableStateOf("") }
    var pendingExportPassphrase by remember { mutableStateOf("") }

    val bleManager = remember {
        BlePairingManager(
            context = context.applicationContext,
            keystore = viewModel.keystore,
            localCallsignProvider = { viewModel.uiState.value.callsign.ifBlank { "Friend" } },
            onStateChanged = { pairSnapshot = it },
            onPeerPaired = { peer -> viewModel.onPeerPaired(peer) }
        )
    }
    DisposableEffect(Unit) { onDispose { bleManager.close() } }

    LaunchedEffect(viewModel) {
        viewModel.events.collect { msg -> snackbarHostState.showSnackbar(msg) }
    }

    // Track Doze / idle mode for adaptive 15s vs 60–120s heartbeats
    DisposableEffect(context) {
        val pm = context.getSystemService(PowerManager::class.java)
        val updateMode = {
            viewModel.setHeartbeatMode(
                if (pm?.isDeviceIdleMode == true) HeartbeatMode.DOZE_ADAPTIVE else HeartbeatMode.ACTIVE_15S
            )
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) { updateMode() }
        }
        val filter = IntentFilter(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            context.registerReceiver(receiver, filter)
        }
        updateMode()
        onDispose { try { context.unregisterReceiver(receiver) } catch (_: Exception) {} }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> viewModel.setAppInForeground(true)
                Lifecycle.Event.ON_STOP -> viewModel.setAppInForeground(false)
                Lifecycle.Event.ON_RESUME -> permissionRefresh++
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val micGranted = remember(permissionRefresh) { PermissionAndBatteryHelper.hasMicPermission(context) }
    LaunchedEffect(micGranted) { viewModel.setAudioCaptureEnabled(micGranted) }

    val allPermsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissionRefresh++ }

    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { permissionRefresh++ }

    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { permissionRefresh++ }

    val settingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { permissionRefresh++ }

    fun openMessageAlertSettings() {
        try {
            settingsLauncher.launch(CoalescedNotifier.channelSettingsIntent(context))
        } catch (_: ActivityNotFoundException) {
            settingsLauncher.launch(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            )
        }
    }

    val soundPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            val data = result.data ?: return@rememberLauncherForActivityResult
            val key = RingtoneManager.EXTRA_RINGTONE_PICKED_URI
            if (!data.hasExtra(key)) return@rememberLauncherForActivityResult
            val sound = if (Build.VERSION.SDK_INT >= 33) {
                data.getParcelableExtra(key, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                data.getParcelableExtra<Uri>(key)
            }?.takeUnless { it == Uri.EMPTY }
            val saved = try {
                CoalescedNotifier.setMessageSound(context, sound)
            } catch (_: SecurityException) {
                false
            }
            if (!saved) {
                Toast.makeText(context, "Change the sound in Android notification settings instead.", Toast.LENGTH_SHORT).show()
                openMessageAlertSettings()
            }
            permissionRefresh++
        }
    }

    val bleLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        permissionRefresh++
        if (results.values.all { it }) {
            when (pendingBleAction) {
                "host" -> bleManager.startHosting()
                "scan" -> bleManager.startScan()
            }
        } else {
            pairSnapshot = pairSnapshot.copy(error = "Bluetooth permission is required for Bump-to-Pair.")
        }
        pendingBleAction = ""
    }

    val exportDocLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri: Uri? ->
        if (uri != null && pendingExportPassphrase.isNotEmpty()) {
            val pass = pendingExportPassphrase
            pendingExportPassphrase = ""
            scope.launch {
                val payload = viewModel.createEncryptedBackup(pass)
                context.contentResolver.openOutputStream(uri)?.use { it.write(payload.toByteArray()) }
                snackbarHostState.showSnackbar("Backup saved.")
            }
        }
    }

    val importDocLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            val content = try {
                context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: ""
            } catch (_: Exception) {
                ""
            }
            if (content.isNotBlank()) {
                pendingRestoreContent = content
                backupRestoreDialog = true
            }
        }
    }

    // Request runtime permissions gently on first entry into main radio screen
    var pendingGuardAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val credentialLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val action = pendingGuardAction
        pendingGuardAction = null
        if (result.resultCode == android.app.Activity.RESULT_OK && action != null) action()
    }

    fun guarded(action: () -> Unit) {
        val km = context.getSystemService(KeyguardManager::class.java)
        val intent = km?.createConfirmDeviceCredentialIntent("Confirm it's you", "Unlock to continue in Klick")
        if (km?.isDeviceSecure == true && intent != null) {
            pendingGuardAction = action
            try {
                credentialLauncher.launch(intent)
            } catch (_: Exception) {
                pendingGuardAction = null
                action()
            }
        } else {
            action()
        }
    }

    LaunchedEffect(state.onboarded) {
        if (state.onboarded) {
            val prefs = context.getSharedPreferences("profile", Context.MODE_PRIVATE)
            if (!prefs.getBoolean("initial_perms_requested_v2", false)) {
                prefs.edit().putBoolean("initial_perms_requested_v2", true).apply()
                val missing = PermissionAndBatteryHelper.missingPermissions(context)
                if (missing.isNotEmpty()) allPermsLauncher.launch(missing.toTypedArray())
            }
            if (state.serviceRunning) viewModel.startForegroundService()
        }
    }

    fun triggerBle(action: String) {
        if (PermissionAndBatteryHelper.hasBlePermissions(context)) {
            if (!bleManager.isBluetoothEnabled()) {
                pairSnapshot = pairSnapshot.copy(error = "Turn on Bluetooth first, then try again.")
            } else {
                if (action == "host") bleManager.startHosting() else bleManager.startScan()
            }
        } else {
            pendingBleAction = action
            val req = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE)
            } else {
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            bleLauncher.launch(req)
        }
    }

    // Handle system back swipe / button inside Klick instead of exiting the app
    BackHandler(
        enabled = showShareLink || shareTargetPeer != null || showCreateGroup || activeGroupInfoId != null ||
            showSettings || showVoiceDrops || showPairing
    ) {
        when {
            showShareLink -> showShareLink = false
            shareTargetPeer != null -> shareTargetPeer = null
            showCreateGroup -> { showCreateGroup = false; createGroupPreselectPeerId = null }
            activeGroupInfoId != null -> activeGroupInfoId = null
            showPairing -> {
                bleManager.close()
                pairSnapshot = PairingSnapshot()
                showPairing = false
            }
            showSettings -> showSettings = false
            showVoiceDrops -> showVoiceDrops = false
        }
    }

    when {
        !state.onboarded -> {
            OnboardingScreen(
                identity = state.identity,
                onComplete = { viewModel.completeOnboarding(it) },
                onRequestRestoreBackup = { guarded { importDocLauncher.launch(arrayOf("text/plain", "*/*")) } }
            )
        }
        showVoiceDrops -> {
            VoiceDropsScreen(
                drops = state.voiceDrops,
                playingDropId = state.playingDropId,
                snackbarHostState = snackbarHostState,
                onBack = { showVoiceDrops = false },
                onRefresh = { viewModel.refreshVoiceDrops() },
                onTogglePlayback = { viewModel.toggleDropPlayback(it) },
                onDeleteDrop = { viewModel.deleteDrop(it) },
                onPurgeAll = { guarded { viewModel.purgeAllVoiceDrops() } }
            )
        }
        showSettings -> {
            SettingsScreen(
                context = context,
                state = state,
                refreshKey = permissionRefresh,
                onBack = { showSettings = false },
                onBluetooth = {
                    if (PermissionAndBatteryHelper.hasBlePermissions(context)) {
                        val on = context.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true
                        val action = if (on) Settings.ACTION_BLUETOOTH_SETTINGS else BluetoothAdapter.ACTION_REQUEST_ENABLE
                        settingsLauncher.launch(Intent(action))
                    } else {
                        triggerBle("")
                    }
                },
                onMicrophone = {
                    if (!micGranted) micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    else settingsLauncher.launch(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                            .setData(Uri.parse("package:${context.packageName}"))
                    )
                },
                onNotifications = {
                    if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                        notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        settingsLauncher.launch(
                            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                        )
                    }
                },
                onBattery = {
                    val intent = if (PermissionAndBatteryHelper.isIgnoringBatteryOptimizations(context)) {
                        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                    } else {
                        PermissionAndBatteryHelper.requestIgnoreBatteryOptimizationsIntent(context)
                    }
                    try {
                        settingsLauncher.launch(intent)
                    } catch (_: Exception) {
                        settingsLauncher.launch(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    }
                },
                messageSoundTitle = remember(context, permissionRefresh) { CoalescedNotifier.messageSoundTitle(context) },
                onChooseMessageSound = {
                    val picker = CoalescedNotifier.soundPickerIntent(context)
                    if (picker == null) {
                        openMessageAlertSettings()
                    } else {
                        try {
                            soundPicker.launch(picker)
                        } catch (_: ActivityNotFoundException) {
                            openMessageAlertSettings()
                        }
                    }
                },
                onManageMessageAlerts = ::openMessageAlertSettings,
                onSelectSoundPack = { viewModel.setSoundPack(it) },
                onPreviewSoundPack = { viewModel.previewSoundPack(it) },
                onToggleSquelchTail = { viewModel.setSquelchTailEnabled(it) },
                onToggleRogerBeep = { viewModel.setRogerBeepEnabled(it) },
                onPreviewCue = { viewModel.previewRadioCue(it) },
                onSaveDevRelay = { viewModel.setDevRelayOverride(it) },
                onExportBackup = { guarded { backupExportDialog = true } },
                onRestoreBackup = { guarded { importDocLauncher.launch(arrayOf("text/plain", "*/*")) } }
            )
        }
        else -> {
            WalkieTalkieScreen(
                state = state,
                micGranted = micGranted,
                snackbarHostState = snackbarHostState,
                onOpenSettings = { showSettings = true },
                onOpenPairing = { showPairing = true },
                onOpenVoiceDrops = { viewModel.refreshVoiceDrops(); showVoiceDrops = true },
                onSelectPeer = { viewModel.selectPeer(it) },
                onSelectGroup = { viewModel.selectGroup(it) },
                onCreateGroup = { createGroupPreselectPeerId = null; showCreateGroup = true },
                onOpenGroupInfo = { activeGroupInfoId = it.groupId },
                onAcceptGroupInvite = { viewModel.acceptGroupInvite(it) },
                onLeaveGroup = { viewModel.leaveGroup(it) },
                onPttPress = { viewModel.startPtt() },
                onPttRelease = { viewModel.stopPtt() },
                onSendText = { viewModel.sendTextMessage(it) },
                onTextPanelOpenChanged = { viewModel.setTextPanelOpen(it) },
                onRequestMicPermission = { micLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                onToggleDnd = { viewModel.toggleDnd(it) },
                onToggleService = { enable ->
                    if (enable) viewModel.startForegroundService() else viewModel.stopForegroundService()
                },
                onReconnect = { viewModel.reconnectNow() }
            )
        }
    }

    if (showPairing) {
        PairingModal(
            state = pairSnapshot,
            peers = state.peers,
            groups = state.groups,
            vouches = state.vouches,
            outboundInvites = state.outboundInvites,
            onHost = { triggerBle("host") },
            onScan = { triggerBle("scan") },
            onConnect = { bleManager.connect(it) },
            onConfirm = { bleManager.confirmPair() },
            onRename = { id, newName -> viewModel.renamePeer(id, newName) },
            onToggleBlock = { viewModel.toggleBlockPeer(it) },
            onUnpair = { viewModel.unpairPeer(it) },
            onSharePeer = { peer -> shareTargetPeer = peer },
            onAcceptVouch = { viewModel.acceptVouch(it) },
            onRejectVouch = { viewModel.rejectVouch(it) },
            onConfirmInviteAck = { viewModel.confirmInviteAck(it) },
            onRejectInviteAck = { viewModel.rejectInviteAck(it) },
            onCreateGroup = { createGroupPreselectPeerId = null; showCreateGroup = true },
            onOpenGroupInfo = { activeGroupInfoId = it.groupId },
            onOpenShareLink = { showShareLink = true },
            onDismiss = {
                bleManager.close()
                pairSnapshot = PairingSnapshot()
                showPairing = false
            }
        )
    }

    if (showShareLink) {
        ShareLinkSheet(
            outboundInvites = state.outboundInvites,
            pendingMutual = state.pendingMutual,
            qrCodeForInvite = { viewModel.qrCompanionCode(it) },
            onCreateAndShareInvite = { ttlSec, onReady -> viewModel.createConnectInvite(ttlSec, onReady) },
            onConfirmInviteAck = { viewModel.confirmInviteAck(it) },
            onRejectInviteAck = { viewModel.rejectInviteAck(it) },
            onDismiss = { showShareLink = false }
        )
    }

    shareTargetPeer?.let { subject ->
        ShareConnectionSheet(
            subjectPeer = subject,
            allPeers = state.peers,
            groups = state.groups,
            onSendVouch = { subjectId, recipientIds -> viewModel.sendVouch(subjectId, recipientIds) },
            onAddToGroup = { groupId, friendId -> viewModel.addFriendToGroup(groupId, friendId) },
            onRequestNewGroup = { preselect ->
                createGroupPreselectPeerId = preselect
                showCreateGroup = true
            },
            onDismiss = { shareTargetPeer = null }
        )
    }

    if (showCreateGroup) {
        CreateGroupDialog(
            peers = state.peers,
            preselectedPeerId = createGroupPreselectPeerId,
            onCreate = { name, ids -> viewModel.createGroup(name, ids) },
            onDismiss = { showCreateGroup = false; createGroupPreselectPeerId = null }
        )
    }

    activeGroupInfoId?.let { gid ->
        val group = state.groups.firstOrNull { it.groupId == gid }
        if (group == null) {
            activeGroupInfoId = null
        } else {
            GroupInfoSheet(
                group = group,
                allPeers = state.peers,
                myEndpointId = state.identity?.ed25519FingerprintHex ?: "",
                onAddFriend = { groupId, friendId -> viewModel.addFriendToGroup(groupId, friendId) },
                onAcceptInvite = { viewModel.acceptGroupInvite(it) },
                onLeaveGroup = { viewModel.leaveGroup(it) },
                onDismiss = { activeGroupInfoId = null }
            )
        }
    }

    if (backupExportDialog) {
        PassphraseDialog(
            title = "Export Encrypted Backup",
            message = "Choose a strong passphrase. It encrypts your identity and friends list.",
            confirmLabel = "Save File",
            onConfirm = { pass ->
                backupExportDialog = false
                pendingExportPassphrase = pass
                exportDocLauncher.launch("klick-backup.btbak")
            },
            onDismiss = { backupExportDialog = false }
        )
    }

    if (backupRestoreDialog) {
        PassphraseDialog(
            title = "Restore Encrypted Backup",
            message = "Enter the passphrase you chose when creating this backup.",
            confirmLabel = "Restore",
            onConfirm = { pass ->
                backupRestoreDialog = false
                val raw = pendingRestoreContent
                pendingRestoreContent = ""
                scope.launch {
                    val ok = viewModel.restoreEncryptedBackup(pass, raw)
                    snackbarHostState.showSnackbar(
                        if (ok) "Backup restored. Identity & friends recovered." else "Wrong passphrase or corrupted backup file."
                    )
                }
            },
            onDismiss = { backupRestoreDialog = false; pendingRestoreContent = "" }
        )
    }
}

@Composable
private fun PassphraseDialog(
    title: String,
    message: String,
    confirmLabel: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var pass by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = RadioColors.PineRaised,
        title = { Text(title, color = RadioColors.Cream) },
        text = {
            androidx.compose.foundation.layout.Column {
                Text(message, color = RadioColors.Muted)
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = pass,
                    onValueChange = { pass = it },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    placeholder = { Text("Passphrase (min 6 chars)", color = RadioColors.Muted) },
                    modifier = Modifier.fillMaxWidth(),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = RadioColors.Cream,
                        unfocusedTextColor = RadioColors.Cream,
                        focusedBorderColor = RadioColors.Lime,
                        unfocusedBorderColor = RadioColors.PineLine,
                        cursorColor = RadioColors.Lime
                    )
                )
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel", color = RadioColors.Muted) } },
        confirmButton = {
            TextButton(enabled = pass.length >= 6, onClick = { onConfirm(pass) }) {
                Text(confirmLabel, color = RadioColors.Lime)
            }
        }
    )
}
