package app.klick.audio

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import app.klick.data.local.TransportState
import app.klick.data.local.VoiceDropItem
import app.klick.data.local.VoiceDropStore
import app.klick.p2p.IncomingAudioFrame
import app.klick.p2p.P2pTransport
import app.klick.p2p.WireEnvelope
import app.klick.service.CoalescedNotifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max

/**
 * Modular AudioEngine:
 *  - Live voice, voice drops and radio cues share the same output and volume stream.
 *  - **ALWAYS saves** both outgoing PTT audio and incoming voice locally in SQLCipher + ChaCha20-Poly1305.
 *  - **Foreground:** auto-plays incoming live & drop voice (FIFO-queued if another speaker is active).
 *  - **Background (or DND):** skips auto-play, saves as `UNREAD`, and posts ONE coalesced notification per group/peer.
 *  - Supports both 1:1 and group mesh fan-out with lightweight `FLOOR_TALKING`/`FLOOR_RELEASED` control.
 */
class AudioPipelineController(
    context: Context,
    private val transport: P2pTransport,
    private val dropStore: VoiceDropStore,
    private val soundEngine: RadioSoundEngine = RadioSoundEngine(),
    private val onAudioActiveChanged: (Boolean) -> Unit = {},
    private val onDropSaved: (VoiceDropItem, String) -> Unit = { _, _ -> },
    private val onPttDiscarded: (String) -> Unit = {}
) : AutoCloseable {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    private val routingLock = Any()
    @Volatile private var outputRoute = RadioOutputRoute()
    @Volatile private var routeInput: AudioDeviceInfo? = null
    @Volatile private var lastRouteCheckMs = 0L
    private var closed = false
    private var ownsCommunicationMode = false
    private var requestedCommunicationId: Int? = null
    private var bluetoothScoRequested = false
    private var bluetoothScoConnected = false
    private val _volumeStream = MutableStateFlow(AudioManager.STREAM_MUSIC)
    val volumeStream: StateFlow<Int> = _volumeStream.asStateFlow()

    private val communicationDeviceListener = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        AudioManager.OnCommunicationDeviceChangedListener { maybeRefreshRouting(force = true) }
    } else null

    private val scoReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            synchronized(routingLock) {
                if (!bluetoothScoRequested || closed) return
                bluetoothScoConnected = intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1) ==
                    AudioManager.SCO_AUDIO_STATE_CONNECTED
                ensureAudioRouting()
            }
        }
    }

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            maybeRefreshRouting(force = true)
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            maybeRefreshRouting(force = true)
        }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val codec = VoiceCodec()
    private val jitterBuffer = AdaptiveJitterBuffer()
    private val autoPlayQueue = ConcurrentLinkedQueue<VoiceDropItem>()
    private val lock = Any()
    // Serializes AudioRecord open/close off the UI thread so pressing PTT stays instant.
    private val captureControl = Executors.newSingleThreadExecutor { r ->
        Thread(r, "Klick-MicControl").apply { isDaemon = true }
    }

    private val prePttRing = ArrayDeque<ShortArray>(PRE_PTT_FRAME_COUNT)
    private val stagedPrePttPcm = ArrayDeque<ShortArray>(ONSET_PREBUFFER_FRAMES)
    private val activePttFrames = mutableListOf<ByteArray>()
    private var activePttCodec: Byte = codec.activeCodecByte
    private var activePeerId: String = ""
    private var activeTargetPeers: List<String> = emptyList()
    private var activeGroupId: String? = null
    private var activeGroupName: String? = null
    private var activePeerCallsign: String = "Friend"
    private var activeLocalCallsign: String = "Me"
    private var pttStartedAtMs: Long = 0L
    private var liveConnectedPeers: MutableSet<String> = mutableSetOf()
    private var vadGateOpen = false
    private var hasDetectedVoice = false
    private var voicedFrameCount = 0
    private var floorAnnounced = false
    private var dtxSilentRun = 0
    private var keepAliveTick = 0
    private val seqCounter = AtomicInteger(0)

    // Accumulates incoming live frames so every incoming burst is ALWAYS saved locally!
    private val incomingLiveBuffers = mutableMapOf<String, MutableList<ByteArray>>()
    private val incomingLiveCodecs = mutableMapOf<String, Byte>()
    private val incomingLiveMeta = mutableMapOf<String, Triple<String, String?, String?>>() // callsign, groupId, groupName
    private val incomingLastRxMs = mutableMapOf<String, Long>()

    @Volatile private var captureEnabled = false
    @Volatile private var captureRunning = false
    @Volatile private var pttActive = false
    @Volatile private var dndEnabled = false
    @Volatile private var playingDrop = false
    @Volatile var isAppInForeground: Boolean = false
        private set

    private var captureThread: Thread? = null
    private var captureGen = 0
    private var playbackThread: Thread? = null
    private var incomingFlushThread: Thread? = null
    @Volatile private var recorder: AudioRecord? = null
    private val livePlayback = VoicePlayback()
    private val dropPlaybackLock = Any()
    private var dropPlayback: VoicePlayback? = null

    private val _micLevel = MutableStateFlow(0f)
    val micLevel: StateFlow<Float> = _micLevel.asStateFlow()

    private val _playingDropId = MutableStateFlow<String?>(null)
    val playingDropId: StateFlow<String?> = _playingDropId.asStateFlow()

    init {
        audioManager?.registerAudioDeviceCallback(audioDeviceCallback, Handler(Looper.getMainLooper()))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            communicationDeviceListener?.let { audioManager?.addOnCommunicationDeviceChangedListener(appContext.mainExecutor, it) }
        } else {
            appContext.registerReceiver(scoReceiver, IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED))
        }
        startLivePlaybackLoop()
        startIncomingFlushLoop()
    }

    fun setAppInForeground(foreground: Boolean) {
        isAppInForeground = foreground
        if (!foreground) jitterBuffer.clear()
        maybeRefreshRouting(force = true)
    }

    @Suppress("DEPRECATION")
    private fun ensureAudioRouting() {
        val am = audioManager ?: return
        synchronized(routingLock) {
            if (closed) return
            val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            val wired = outputs.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_DEVICE
            }
            var callAudio = false
            val mode = am.mode
            if (isAppInForeground && wired == null &&
                (mode == AudioManager.MODE_NORMAL || (ownsCommunicationMode && mode == AudioManager.MODE_IN_COMMUNICATION))
            ) {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        val devices = am.availableCommunicationDevices.filter {
                            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                        }
                        val active = am.communicationDevice
                        val headset = devices.firstOrNull { it.id == requestedCommunicationId }
                            ?: devices.firstOrNull { it.id == active?.id }
                            ?: devices.firstOrNull()
                        if (headset != null) {
                            enterCommunicationMode(am)
                            if (requestedCommunicationId != headset.id && am.setCommunicationDevice(headset)) {
                                requestedCommunicationId = headset.id
                            }
                            if (requestedCommunicationId == headset.id) {
                                callAudio = am.communicationDevice?.id == headset.id
                            } else {
                                releaseCommunicationRoute(am)
                            }
                        } else {
                            releaseCommunicationRoute(am)
                        }
                    } else if (am.isBluetoothScoAvailableOffCall && outputs.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }) {
                        enterCommunicationMode(am)
                        if (!bluetoothScoRequested) {
                            am.startBluetoothSco()
                            bluetoothScoRequested = true
                        }
                        if (am.isBluetoothScoOn != bluetoothScoConnected) am.isBluetoothScoOn = bluetoothScoConnected
                        callAudio = bluetoothScoConnected
                    } else {
                        releaseCommunicationRoute(am)
                    }
                } catch (e: SecurityException) {
                    releaseCommunicationRoute(am)
                    android.util.Log.w("Klick", "Bluetooth voice route unavailable", e)
                }
            } else {
                releaseCommunicationRoute(am)
            }

            val input = wired?.let { output ->
                am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull {
                    it.type == output.type && (output.address.isEmpty() || it.address == output.address)
                }
            }
            if (routeInput?.id != input?.id) {
                routeInput = input
                recorder?.setPreferredDevice(input)
            }
            val route = RadioOutputRoute(wired, callAudio)
            outputRoute = route
            soundEngine.outputRoute = route
            _volumeStream.value = route.volumeStream
        }
    }

    private fun enterCommunicationMode(am: AudioManager) {
        if (ownsCommunicationMode) return
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        ownsCommunicationMode = true
    }

    @Suppress("DEPRECATION")
    private fun releaseCommunicationRoute(am: AudioManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (requestedCommunicationId != null) {
                requestedCommunicationId = null
                am.clearCommunicationDevice()
            }
        } else if (bluetoothScoRequested) {
            bluetoothScoRequested = false
            bluetoothScoConnected = false
            am.isBluetoothScoOn = false
            am.stopBluetoothSco()
        }
        if (ownsCommunicationMode) {
            ownsCommunicationMode = false
            am.mode = AudioManager.MODE_NORMAL
        }
    }

    private fun maybeRefreshRouting(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastRouteCheckMs < 500L) return
        lastRouteCheckMs = now
        ensureAudioRouting()
    }

    fun setCaptureEnabled(enabled: Boolean) {
        // Records permission state only: the microphone stays closed until PTT is held.
        synchronized(lock) {
            captureEnabled = enabled
            if (!enabled) pttActive = false
        }
        if (!enabled) requestStopCapture()
    }

    private fun requestStopCapture() {
        try {
            captureControl.execute {
                synchronized(lock) { stopCaptureLocked() }
            }
        } catch (_: Exception) {
        }
    }

    fun setDndEnabled(enabled: Boolean) {
        synchronized(lock) { dndEnabled = enabled }
    }

    fun startPtt(
        targetPeerIds: List<String>,
        displayName: String,
        localCallsign: String,
        groupId: String? = null,
        groupName: String? = null
    ) {
        if (!captureEnabled) {
            android.util.Log.w("Klick", "startPtt ignored: RECORD_AUDIO permission not granted")
            return
        }
        // Cue first, before any AudioRecord work, so the click is heard the instant PTT is pressed.
        soundEngine.playPttStart()
        var needStart = false
        synchronized(lock) {
            activeTargetPeers = targetPeerIds.distinct().filter { it.isNotBlank() }
            activePeerId = if (groupId != null) groupId else activeTargetPeers.firstOrNull().orEmpty()
            activeGroupId = groupId
            activeGroupName = groupName
            activePeerCallsign = displayName.ifBlank { "Friend" }
            activeLocalCallsign = localCallsign.ifBlank { "Me" }
            activePttFrames.clear()
            stagedPrePttPcm.clear()
            // Keep only the most recent 200ms pre-roll buffered locally until real sound occurs
            prePttRing.takeLast(ONSET_PREBUFFER_FRAMES).forEach { stagedPrePttPcm.addLast(it) }
            activePttCodec = codec.activeCodecByte
            pttStartedAtMs = System.currentTimeMillis()
            liveConnectedPeers.clear()
            vadGateOpen = false
            hasDetectedVoice = false
            voicedFrameCount = 0
            floorAnnounced = false
            dtxSilentRun = 0
            keepAliveTick = 0
            pttActive = true
            needStart = !captureRunning
        }
        onAudioActiveChanged(true)
        if (needStart) {
            try {
                captureControl.execute {
                    var failed = false
                    synchronized(lock) {
                        // Skip if the button was already released, or capture is already live.
                        if (captureEnabled && pttActive && !captureRunning) {
                            startCaptureLocked()
                            failed = !captureRunning
                        }
                    }
                    if (failed) {
                        android.util.Log.e("Klick", "startPtt failed: AudioRecord could not initialize")
                        val stillActive = synchronized(lock) {
                            if (pttActive) { pttActive = false; true } else false
                        }
                        if (stillActive) {
                            _micLevel.value = 0f
                            onAudioActiveChanged(false)
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }

        val targets = activeTargetPeers.toList()
        scope.launch {
            for (pid in targets) {
                val onlineNow = transport.peerStates.value[pid]?.state?.let {
                    it == TransportState.DIRECT_P2P || it == TransportState.ENCRYPTED_RELAY
                } ?: false
                if (onlineNow) {
                    synchronized(lock) { liveConnectedPeers.add(pid) }
                } else {
                    scope.launch {
                        val ok = transport.connectToPeer(pid, timeoutMs = 2_000L)
                        if (ok) {
                            val staged = synchronized(lock) {
                                liveConnectedPeers.add(pid)
                                if (hasDetectedVoice) activePttFrames.toList() else emptyList()
                            }
                            staged.forEach { encoded ->
                                transport.sendAudioFrame(pid, activePttCodec, encoded, seqCounter.getAndIncrement(), groupId)
                            }
                        }
                    }
                }
            }
        }
    }

    fun stopPtt() {
        val targets: List<String>
        val groupId: String?
        val groupName: String?
        val peerId: String
        val callsign: String
        val frames: List<ByteArray>
        val cByte: Byte
        val connectedSnapshot: Set<String>
        val durationMs: Long
        val hadVoice: Boolean
        val hadFloor: Boolean

        synchronized(lock) {
            if (!pttActive) return
            pttActive = false
            captureRunning = false
            vadGateOpen = false
            targets = activeTargetPeers.toList()
            groupId = activeGroupId
            groupName = activeGroupName
            peerId = activePeerId
            callsign = activePeerCallsign
            frames = activePttFrames.toList()
            cByte = activePttCodec
            connectedSnapshot = liveConnectedPeers.toSet()
            durationMs = (System.currentTimeMillis() - pttStartedAtMs).coerceAtLeast(frames.size * VoiceCodec.FRAME_DURATION_MS)
            hadVoice = hasDetectedVoice && frames.size >= MIN_SAVE_FRAMES
            hadFloor = floorAnnounced
            hasDetectedVoice = false
            voicedFrameCount = 0
            floorAnnounced = false
            stagedPrePttPcm.clear()
            activePttFrames.clear()
        }
        _micLevel.value = 0f
        onAudioActiveChanged(false)
        requestStopCapture()

        if (hadFloor && groupId != null) {
            targets.forEach { pid ->
                scope.launch {
                    transport.sendFloorControl(pid, WireEnvelope.FLOOR_RELEASED, groupId, activeLocalCallsign)
                }
            }
        }

        // Prevent accidental silent / zero-audio touches from sending or saving anything!
        if (!hadVoice) {
            onPttDiscarded("No sound detected — message discarded.")
            return
        }

        soundEngine.playPttEnd()

        // Always save genuine outgoing voice audio locally for history & offline auto-flush.
        scope.launch {
            val totalTargets = targets.size
            val liveCount = targets.count { it in connectedSnapshot }
            val initialStatus = when {
                totalTargets == 0 -> VoiceDropItem.STATUS_QUEUED
                liveCount == totalTargets -> VoiceDropItem.STATUS_SENT
                liveCount > 0 -> VoiceDropItem.STATUS_SENDING
                else -> VoiceDropItem.STATUS_QUEUED
            }
            val saved = dropStore.saveFrames(
                peerId = peerId.ifBlank { "local" },
                peerCallsign = callsign,
                codec = cByte,
                sampleRateHz = VoiceCodec.SAMPLE_RATE_HZ,
                frames = frames,
                durationMs = durationMs,
                direction = VoiceDropItem.DIRECTION_OUTGOING,
                initialStatus = initialStatus,
                isRead = true,
                groupId = groupId,
                groupName = groupName,
                deliveredCount = liveCount,
                totalRecipients = totalTargets
            )
            if (saved != null) {
                if (groupId != null) {
                    for (pid in targets) {
                        val st = if (pid in connectedSnapshot) VoiceDropItem.STATUS_SENT else VoiceDropItem.STATUS_QUEUED
                        dropStore.recordMemberDelivery(saved.id, groupId, pid, st)
                    }
                }
                val note = when {
                    totalTargets == 0 -> "Saved encrypted voice message locally."
                    liveCount == totalTargets -> if (groupId != null) "Sent to $groupName ($liveCount/$totalTargets)." else "Sent & saved."
                    liveCount > 0 -> "Sent $liveCount/$totalTargets · remaining queued."
                    else -> "Offline • Queued encrypted voice message."
                }
                onDropSaved(saved, note)
            }
        }
    }

    fun onIncomingAudio(frame: IncomingAudioFrame, senderCallsign: String, groupName: String?) {
        val key = "${frame.groupId ?: "dm"}:${frame.peerId}"
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val list = incomingLiveBuffers.getOrPut(key) { mutableListOf() }
            if (list.size < 3000) list.add(frame.payload.copyOf())
            incomingLiveCodecs[key] = frame.codec
            incomingLiveMeta[key] = Triple(senderCallsign, frame.groupId, groupName)
            incomingLastRxMs[key] = now
        }
        // Only auto-play live incoming audio when app is in FOREGROUND and DND is off
        if (isAppInForeground && !dndEnabled) {
            maybeRefreshRouting()
            jitterBuffer.push(frame.seq, frame.codec, frame.payload)
        }
    }

    /** Called when a complete VOICE_DROP arrives via reliable QUIC bi-stream. */
    fun onIncomingVoiceDropSaved(item: VoiceDropItem) {
        if (isAppInForeground && !dndEnabled) {
            enqueueAutoPlay(item)
        } else {
            val channelKey = item.groupId ?: item.peerId
            val title = item.groupName ?: item.peerCallsign
            CoalescedNotifier.notifyMessage(appContext, channelKey, title, isVoice = true)
        }
    }

    fun enqueueAutoPlay(item: VoiceDropItem) {
        synchronized(dropPlaybackLock) {
            if (playingDrop) autoPlayQueue.offer(item) else playDropLocked(item)
        }
    }

    fun toggleDropPlayback(item: VoiceDropItem) {
        synchronized(dropPlaybackLock) {
            val wasPlaying = _playingDropId.value == item.id
            stopDropPlayback()
            if (!wasPlaying) playDropLocked(item)
        }
    }

    private fun playDropLocked(item: VoiceDropItem) {
        val playback = VoicePlayback()
        dropPlayback = playback
        _playingDropId.value = item.id
        playingDrop = true
        onAudioActiveChanged(true)
        maybeRefreshRouting(force = true)
        scope.launch {
            try {
                if (!item.isRead) {
                    dropStore.markRead(item.id)
                    onDropSaved(item.copy(isRead = true), "")
                }
                val decoded = dropStore.openDrop(item.id) ?: return@launch
                val dropCodec = VoiceCodec(decoded.sampleRateHz)
                try {
                    for (frame in decoded.frames) {
                        if (playback.stopped) break
                        playback.write(dropCodec.decode(decoded.codec, frame), decoded.sampleRateHz)
                    }
                    playback.drain()
                } finally {
                    dropCodec.close()
                }
            } catch (e: IllegalStateException) {
                android.util.Log.w("Klick", "Voice drop playback unavailable", e)
            } finally {
                playback.close()
                synchronized(dropPlaybackLock) {
                    if (dropPlayback === playback) {
                        dropPlayback = null
                        playingDrop = false
                        _playingDropId.value = null
                        onAudioActiveChanged(false)
                        if (isAppInForeground && !dndEnabled) autoPlayQueue.poll()?.let(::playDropLocked)
                        else autoPlayQueue.clear()
                    }
                }
            }
        }
    }

    fun stopDropPlayback() {
        synchronized(dropPlaybackLock) {
            autoPlayQueue.clear()
            val playback = dropPlayback ?: return
            dropPlayback = null
            playback.stop()
            playingDrop = false
            _playingDropId.value = null
            onAudioActiveChanged(false)
        }
    }

    /** Periodically seals finished incoming live bursts so incoming voice is ALWAYS persisted. */
    private fun startIncomingFlushLoop() {
        incomingFlushThread = Thread({
            while (!Thread.currentThread().isInterrupted) {
                try {
                    Thread.sleep(600L)
                    val now = System.currentTimeMillis()
                    val ready = mutableListOf<TupleIncoming>()
                    synchronized(lock) {
                        val iter = incomingLastRxMs.entries.iterator()
                        while (iter.hasNext()) {
                            val (key, lastMs) = iter.next()
                            if (now - lastMs > 1_200L) {
                                iter.remove()
                                val frames = incomingLiveBuffers.remove(key) ?: continue
                                val cByte = incomingLiveCodecs.remove(key) ?: VoiceDropItem.CODEC_OPUS
                                val meta = incomingLiveMeta.remove(key) ?: continue
                                val peerId = key.substringAfter(':')
                                if (frames.isNotEmpty()) {
                                    ready += TupleIncoming(peerId, meta.first, meta.second, meta.third, cByte, frames)
                                }
                            }
                        }
                    }
                    for (burst in ready) {
                        scope.launch {
                            val autoRead = isAppInForeground && !dndEnabled
                            val saved = dropStore.saveFrames(
                                peerId = burst.peerId,
                                peerCallsign = burst.callsign,
                                codec = burst.codec,
                                sampleRateHz = VoiceCodec.SAMPLE_RATE_HZ,
                                frames = burst.frames,
                                durationMs = burst.frames.size * VoiceCodec.FRAME_DURATION_MS,
                                direction = VoiceDropItem.DIRECTION_INCOMING,
                                initialStatus = VoiceDropItem.STATUS_RECEIVED,
                                isRead = autoRead,
                                groupId = burst.groupId,
                                groupName = burst.groupName
                            )
                            if (saved != null) {
                                if (!autoRead) {
                                    val chKey = burst.groupId ?: burst.peerId
                                    val title = burst.groupName ?: burst.callsign
                                    CoalescedNotifier.notifyMessage(appContext, chKey, title, isVoice = true)
                                }
                                onDropSaved(saved, "")
                            }
                        }
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (_: Exception) {
                }
            }
        }, "Klick-IncomingFlush").apply { isDaemon = true; start() }
    }

    private data class TupleIncoming(
        val peerId: String,
        val callsign: String,
        val groupId: String?,
        val groupName: String?,
        val codec: Byte,
        val frames: List<ByteArray>
    )

    private fun handleEncodedPttFrame(rawPcm: ShortArray) {
        val level = codec.computeLevel(rawPcm)
        val silent = level < 0.14f
        val processedPcm: ShortArray
        val shouldSendAudio: Boolean
        val sendKeepAlive: Boolean
        val groupId: String?
        val localCallsign: String
        val liveTargets: List<String>
        var onsetBurst: List<ShortArray>? = null
        var announceFloor = false

        synchronized(lock) {
            groupId = activeGroupId
            localCallsign = activeLocalCallsign
            liveTargets = liveConnectedPeers.toList()

            if (!hasDetectedVoice) {
                // Keep buffering a rolling 200ms window until genuine sound triggers transmission.
                if (stagedPrePttPcm.size >= ONSET_PREBUFFER_FRAMES) stagedPrePttPcm.removeFirst()
                stagedPrePttPcm.addLast(rawPcm)
                if (level >= VOICE_ONSET_LEVEL) {
                    voicedFrameCount++
                } else {
                    voicedFrameCount = 0
                }
                if (voicedFrameCount < MIN_VOICED_FRAMES) {
                    return
                }
                // Genuine speech/sound detected — unlock streaming & flush pre-roll cleanly!
                hasDetectedVoice = true
                vadGateOpen = true
                dtxSilentRun = 0
                keepAliveTick = 0
                onsetBurst = stagedPrePttPcm.toList()
                stagedPrePttPcm.clear()
                if (groupId != null && !floorAnnounced) {
                    floorAnnounced = true
                    announceFloor = true
                }
                processedPcm = rawPcm
                shouldSendAudio = true
                sendKeepAlive = false
            } else if (!silent) {
                val reopening = !vadGateOpen
                vadGateOpen = true
                dtxSilentRun = 0
                keepAliveTick = 0
                processedPcm = if (reopening) codec.applyCrossFade(rawPcm, 0f, 1f) else rawPcm
                shouldSendAudio = true
                sendKeepAlive = false
            } else {
                dtxSilentRun++
                if (vadGateOpen && dtxSilentRun == VAD_HANGOVER_FRAMES) {
                    vadGateOpen = false
                    processedPcm = codec.applyCrossFade(rawPcm, 1f, 0f)
                    shouldSendAudio = true
                    sendKeepAlive = false
                } else if (vadGateOpen) {
                    processedPcm = rawPcm
                    shouldSendAudio = true
                    sendKeepAlive = false
                } else {
                    keepAliveTick++
                    processedPcm = rawPcm
                    shouldSendAudio = false
                    sendKeepAlive = (keepAliveTick % 25 == 0)
                }
            }
        }

        if (announceFloor && groupId != null && liveTargets.isNotEmpty()) {
            liveTargets.forEach { pid ->
                scope.launch { transport.sendFloorControl(pid, WireEnvelope.FLOOR_TALKING, groupId, localCallsign) }
            }
        }

        val burst = onsetBurst
        if (burst != null) {
            for ((idx, framePcm) in burst.withIndex()) {
                val conditioned = codec.denoiseSpeech(if (idx == 0) codec.applyCrossFade(framePcm, 0f, 1f) else framePcm)
                encodeAndDispatchPttFrame(conditioned, groupId)
            }
            return
        }

        if (sendKeepAlive && liveTargets.isNotEmpty()) {
            val seq = seqCounter.getAndIncrement()
            liveTargets.forEach { pid -> scope.launch { transport.sendKeepAlive(pid, seq) } }
            return
        }
        if (!shouldSendAudio) return

        encodeAndDispatchPttFrame(codec.denoiseSpeech(processedPcm), groupId)
    }

    private fun encodeAndDispatchPttFrame(conditionedPcm: ShortArray, groupId: String?) {
        val (cByte, encoded) = codec.encode(conditionedPcm)
        val targetsNow = synchronized(lock) {
            activePttCodec = cByte
            if (activePttFrames.size < 3000) activePttFrames.add(encoded)
            liveConnectedPeers.toList()
        }
        if (targetsNow.isNotEmpty()) {
            val seq = seqCounter.getAndIncrement()
            targetsNow.forEach { pid ->
                scope.launch { transport.sendAudioFrame(pid, cByte, encoded, seq, groupId) }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startCaptureLocked() {
        maybeRefreshRouting(force = true)
        val minBytes = AudioRecord.getMinBufferSize(
            VoiceCodec.SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBytes <= 0) return
        try {
            val source = synchronized(routingLock) {
                if (ownsCommunicationMode) MediaRecorder.AudioSource.VOICE_COMMUNICATION
                else MediaRecorder.AudioSource.VOICE_RECOGNITION
            }
            val record = AudioRecord(
                source,
                VoiceCodec.SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                max(minBytes, VoiceCodec.FRAME_SAMPLES * 2 * 6)
            )
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                android.util.Log.e("Klick", "audio_record_init_failed state=${record.state}")
                record.release()
                return
            }
            synchronized(routingLock) {
                recorder = record
                record.setPreferredDevice(routeInput)
            }
            captureRunning = true
            captureGen++
            val gen = captureGen
            record.startRecording()
            captureThread = Thread({ captureLoop(record, gen) }, "Klick-AudioRecord").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }
        } catch (e: Exception) {
            android.util.Log.e("Klick", "audio_record_start_failed err=${e.javaClass.simpleName}: ${e.message}")
            captureRunning = false
            stopCaptureLocked()
        }
    }

    private fun captureLoop(record: AudioRecord, gen: Int) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val samples = ShortArray(VoiceCodec.FRAME_SAMPLES)
        while (captureRunning && gen == captureGen) {
            var count = 0
            while (captureRunning && gen == captureGen && count < samples.size) {
                val read = try {
                    record.read(samples, count, samples.size - count, AudioRecord.READ_BLOCKING)
                } catch (_: Exception) {
                    -1
                }
                if (read <= 0) break
                count += read
            }
            if (!captureRunning || gen != captureGen) break
            if (count != samples.size) continue
            val copy = samples.copyOf()
            if (pttActive) {
                _micLevel.value = codec.computeLevel(copy)
                handleEncodedPttFrame(copy)
            } else {
                synchronized(lock) {
                    if (prePttRing.size == PRE_PTT_FRAME_COUNT) prePttRing.removeFirst()
                    prePttRing.addLast(copy)
                }
            }
        }
    }

    private fun stopCaptureLocked() {
        captureRunning = false
        captureGen++
        val old = synchronized(routingLock) { recorder.also { recorder = null } }
        val oldThread = captureThread
        captureThread = null
        try { old?.stop() } catch (_: Exception) {}
        try { old?.release() } catch (_: Exception) {}
        try { oldThread?.interrupt() } catch (_: Exception) {}
        if (!pttActive) _micLevel.value = 0f
    }

    private fun startLivePlaybackLoop() {
        playbackThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            var activeRx = false
            var idleTicks = 0
            try {
                while (!Thread.currentThread().isInterrupted) {
                    if (!isAppInForeground || dndEnabled || playingDrop) {
                        if (activeRx) {
                            activeRx = false
                            livePlayback.close()
                            if (!playingDrop && !pttActive) onAudioActiveChanged(false)
                        }
                        Thread.sleep(12L)
                        continue
                    }
                    if (!activeRx) {
                        if (!jitterBuffer.isReadyToPlay()) {
                            Thread.sleep(12L)
                            continue
                        }
                        activeRx = true
                        idleTicks = 0
                        onAudioActiveChanged(true)
                        maybeRefreshRouting(force = true)
                        soundEngine.playIncoming()
                    }
                    val pcm = jitterBuffer.pop(
                        { c, data -> codec.decode(c, data) },
                        { c, data -> codec.decodeFec(c, data) }
                    )
                    if (pcm != null) {
                        idleTicks = 0
                        try {
                            livePlayback.write(pcm, VoiceCodec.SAMPLE_RATE_HZ)
                        } catch (e: IllegalStateException) {
                            android.util.Log.w("Klick", "Live voice playback unavailable", e)
                            Thread.sleep(20L)
                        }
                    } else if (++idleTicks >= 20) {
                        activeRx = false
                        jitterBuffer.clear()
                        livePlayback.close()
                        if (!pttActive) onAudioActiveChanged(false)
                    } else {
                        Thread.sleep(15L)
                    }
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                livePlayback.close()
                if (activeRx && !playingDrop && !pttActive) onAudioActiveChanged(false)
            }
        }, "Klick-AudioTrack").apply {
            isDaemon = true
            start()
        }
    }

    private inner class VoicePlayback : AutoCloseable {
        private var track: AudioTrack? = null
        private var route: RadioOutputRoute? = null
        private var framesWritten = 0L
        @Volatile var stopped = false
            private set

        @Synchronized
        private fun trackFor(sampleRate: Int): AudioTrack? {
            if (stopped) return null
            val next = outputRoute
            val current = track
            if (current != null && next.callAudio == route?.callAudio) {
                if (next.device?.id != route?.device?.id) current.setPreferredDevice(next.device)
                route = next
                return current
            }

            close()
            val minBytes = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val created = AudioTrack.Builder()
                .setAudioAttributes(next.attributes(AudioAttributes.CONTENT_TYPE_SPEECH))
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(max(minBytes, sampleRate / 5))
                .build()
            track = created
            next.device?.let { created.setPreferredDevice(it) }
            created.play()
            route = next
            return created
        }

        fun write(pcm: ShortArray, sampleRate: Int) {
            val current = trackFor(sampleRate) ?: return
            val written = current.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
            if (written > 0) framesWritten += written
            else if (written < 0) close()
        }

        fun drain() {
            val current = track ?: return
            val deadline = SystemClock.elapsedRealtime() + 600L
            while (!stopped && Integer.toUnsignedLong(current.playbackHeadPosition) < framesWritten &&
                SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(8L)
            }
        }

        @Synchronized
        fun stop() {
            stopped = true
            track?.let { it.pause(); it.flush() }
        }

        @Synchronized
        override fun close() {
            track?.release()
            track = null
            framesWritten = 0L
        }
    }

    override fun close() {
        stopDropPlayback()
        incomingFlushThread?.interrupt()
        incomingFlushThread = null
        captureControl.shutdownNow()
        synchronized(lock) { stopCaptureLocked() }
        playbackThread?.interrupt()
        playbackThread = null
        livePlayback.stop()
        synchronized(routingLock) {
            closed = true
            audioManager?.let(::releaseCommunicationRoute)
        }
        audioManager?.unregisterAudioDeviceCallback(audioDeviceCallback)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            communicationDeviceListener?.let { audioManager?.removeOnCommunicationDeviceChangedListener(it) }
        } else {
            appContext.unregisterReceiver(scoReceiver)
        }
        codec.close()
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    companion object {
        private const val PRE_PTT_FRAME_COUNT = 600 / 20
        private const val ONSET_PREBUFFER_FRAMES = 10 // 200ms pre-roll before speech onset
        private const val MIN_VOICED_FRAMES = 3        // 60ms of real sound to avoid accidental clicks
        private const val MIN_SAVE_FRAMES = 4          // minimum encoded frames to save/send
        private const val VOICE_ONSET_LEVEL = 0.24f    // ~-43 dBFS: passes quiet speech, blocks room hush
        private const val VAD_HANGOVER_FRAMES = 10
    }
}

typealias AudioEngine = AudioPipelineController
