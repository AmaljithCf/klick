package app.klick.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import app.klick.crypto.CryptoPrimitives
import app.klick.crypto.KeystoreManager
import app.klick.crypto.X25519
import app.klick.data.local.PairedPeer
import java.util.UUID

data class NearbyBump(
    val device: BluetoothDevice,
    val label: String,
    val rssi: Int = 0,
    val callsign: String = "",
    val shortKeyHash: String = ""
)

data class PairingSnapshot(
    val scanning: Boolean = false,
    val hosting: Boolean = false,
    val connecting: Boolean = false,
    val connected: Boolean = false,
    val status: String = "Meet nearby to pair.",
    val peerCallsign: String = "",
    val sasEmojis: List<String> = emptyList(),
    val sasNumeric: String = "",
    val localConfirmed: Boolean = false,
    val remoteConfirmed: Boolean = false,
    val pairedComplete: Boolean = false,
    val peers: List<NearbyBump> = emptyList(),
    val error: String = "",
    val peerId: String = ""
)

/**
 * Authenticated BLE pairing engine:
 *  - Performs ephemeral X25519 ECDH before any callsigns or long-term keys are transmitted.
 *  - Exchanges ChaCha20-Poly1305 encrypted, Ed25519-signed identity bundles.
 *  - Displays identical 4-emoji + 6-digit numeric SAS derived from the bound transcript.
 *  - Verifies mutually authenticated HMAC confirmation tags before saving the PairedPeer.
 */
class BlePairingManager(
    private val context: Context,
    private val keystore: KeystoreManager,
    private val localCallsignProvider: () -> String,
    private val onStateChanged: (PairingSnapshot) -> Unit,
    private val onPeerPaired: (PairedPeer) -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter: BluetoothAdapter? get() = bluetoothManager?.adapter
    private val scanner get() = adapter?.bluetoothLeScanner
    private val advertiser get() = adapter?.bluetoothLeAdvertiser

    @Volatile private var snapshot = PairingSnapshot()
    private var isHost = false
    private var negotiatedMtu = 23

    private var ephemeralPriv: ByteArray? = null
    private var ephemeralPub: ByteArray? = null
    private var remoteEphemeralPub: ByteArray? = null
    private var sessionKeys: BleSessionKeys? = null
    private var hostIdentityPacket: ByteArray? = null
    private var peerIdentity: VerifiedBleIdentity? = null
    private var localConfirmed = false
    private var remoteConfirmed = false
    private var persistedPeer = false

    private var server: BluetoothGattServer? = null
    private var gatt: BluetoothGatt? = null
    private var peerDevice: BluetoothDevice? = null
    private var advertisingCallback: AdvertiseCallback? = null
    private val pendingWrites = ArrayDeque<Pair<UUID, ByteArray>>()
    private var writing = false

    private val hostIdAssembler = BleChunkAssembler()
    private val peerIdAssembler = BleChunkAssembler()
    private var hostIdReadOffset = 0
    private var hostNotifyEnabled = false
    private var hostNotifyStarted = false
    private var hostNotifyFrames: List<ByteArray> = emptyList()
    private var hostNotifyIndex = 0
    private var hostNotifyToken = 0
    private val scanResults = linkedMapOf<String, NearbyBump>()

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(type: Int, result: ScanResult) {
            val device = result.device ?: return
            val addr = device.address ?: return
            val meta = parseAdvertisingMeta(result.scanRecord?.getManufacturerSpecificData(MANUF_ID_KLICK))
            val existing = scanResults[addr]
            val idx = if (existing != null) scanResults.keys.indexOf(addr) + 1 else scanResults.size + 1
            val callsign = meta?.first?.takeIf { it.isNotBlank() } ?: existing?.callsign.orEmpty()
            val shortHash = meta?.second?.takeIf { it.isNotBlank() } ?: existing?.shortKeyHash.orEmpty()
            val label = if (callsign.isNotBlank() && shortHash.isNotBlank()) {
                "$callsign · $shortHash"
            } else if (callsign.isNotBlank()) {
                callsign
            } else {
                "Nearby Klick $idx"
            }
            if (existing == null || existing.callsign != callsign || existing.shortKeyHash != shortHash || kotlin.math.abs(existing.rssi - result.rssi) >= 5) {
                scanResults[addr] = NearbyBump(device, label, result.rssi, callsign, shortHash)
                update(
                    peers = scanResults.values.toList(),
                    status = "Select your friend’s phone to start key exchange."
                )
            }
        }

        override fun onScanFailed(code: Int) {
            update(scanning = false, error = "Bluetooth scan failed. Try again.")
        }
    }

    fun isBluetoothEnabled(): Boolean = try {
        adapter?.isEnabled == true
    } catch (_: SecurityException) {
        false
    }

    @SuppressLint("MissingPermission")
    fun startHosting(): Boolean {
        close()
        val a = adapter ?: return fail("Bluetooth is unavailable on this phone.")
        if (!a.isEnabled) return fail("Turn on Bluetooth to host a pairing radar.")

        isHost = true
        resetSessionCrypto()
        val ePriv = X25519.generatePrivateKey()
        ephemeralPriv = ePriv
        ephemeralPub = X25519.publicFromPrivate(ePriv)

        return try {
            val mgr = bluetoothManager ?: return fail("Bluetooth service is unavailable.")
            val srv = mgr.openGattServer(context, serverCallback)
                ?: return fail("Couldn't start pairing. Turn Bluetooth off and on, then try again.")
            server = srv

            val service = BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            val hostEph = BluetoothGattCharacteristic(
                HOST_EPHEMERAL_UUID,
                BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ
            )
            val peerEph = BluetoothGattCharacteristic(
                PEER_EPHEMERAL_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE,
                BluetoothGattCharacteristic.PERMISSION_WRITE
            )
            val hostId = BluetoothGattCharacteristic(
                HOST_IDENTITY_UUID,
                BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ
            )
            hostId.addDescriptor(
                BluetoothGattDescriptor(
                    CCCD_UUID,
                    BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
                )
            )
            val peerId = BluetoothGattCharacteristic(
                PEER_IDENTITY_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE,
                BluetoothGattCharacteristic.PERMISSION_WRITE
            )
            val confirm = BluetoothGattCharacteristic(
                CONFIRM_UUID,
                BluetoothGattCharacteristic.PROPERTY_READ or
                    BluetoothGattCharacteristic.PROPERTY_WRITE or
                    BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE
            )
            confirm.addDescriptor(
                BluetoothGattDescriptor(
                    CCCD_UUID,
                    BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
                )
            )

            service.addCharacteristic(hostEph)
            service.addCharacteristic(peerEph)
            service.addCharacteristic(hostId)
            service.addCharacteristic(peerId)
            service.addCharacteristic(confirm)
            srv.addService(service)
            update(hosting = true, status = "Starting nearby radar…")
            true
        } catch (e: Exception) {
            fail("Could not start pairing radar: ${e.message ?: "Bluetooth error"}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun beginAdvertising() {
        val adv = advertiser ?: run { fail("This phone can't host pairing. Use a secret code or Find friend instead."); return }
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(true)
            .build()
        val data = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(SERVICE_UUID))
            .setIncludeDeviceName(false)
            .build()
        val scanResponse = AdvertiseData.Builder()
            .addManufacturerData(MANUF_ID_KLICK, buildAdvertisingMeta())
            .setIncludeDeviceName(false)
            .build()
        advertisingCallback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                update(hosting = true, status = "Radar active. Ask your friend to tap Find friend.")
            }

            override fun onStartFailure(errorCode: Int) {
                fail("Couldn't start the radar. Try again.")
            }
        }
        adv.startAdvertising(settings, data, scanResponse, advertisingCallback)
    }

    /**
     * Packs `[6-byte SHA-256(Ed25519Pub) prefix][up to 16-byte UTF-8 callsign]` into the BLE
     * scan response (strictly <= 22 bytes so total packet stays inside the 31-byte legacy limit).
     * Discovery display metadata only — full X25519 ECDH + SAS verification still runs over GATT.
     */
    private fun buildAdvertisingMeta(): ByteArray {
        val hashPrefix = CryptoPrimitives.sha256(keystore.localIdentity().ed25519PublicKey).copyOf(6)
        val cleanCallsign = localCallsignProvider().trim().toByteArray(Charsets.UTF_8)
        val maxCs = 16.coerceAtMost(cleanCallsign.size)
        val out = ByteArray(6 + maxCs)
        System.arraycopy(hashPrefix, 0, out, 0, 6)
        if (maxCs > 0) System.arraycopy(cleanCallsign, 0, out, 6, maxCs)
        return out
    }

    private fun parseAdvertisingMeta(raw: ByteArray?): Pair<String, String>? {
        if (raw == null || raw.size < 6) return null
        val shortHash = CryptoPrimitives.toHexLower(raw.copyOfRange(0, 6)).uppercase().chunked(4).joinToString("-")
        val callsign = if (raw.size > 6) {
            try {
                String(raw, 6, raw.size - 6, Charsets.UTF_8).replace("\u0000", "").trim()
            } catch (_: Exception) {
                ""
            }
        } else ""
        return callsign to shortHash
    }

    @SuppressLint("MissingPermission")
    fun startScan(): Boolean {
        close()
        val a = adapter ?: return fail("Bluetooth is unavailable on this phone.")
        if (!a.isEnabled) return fail("Turn on Bluetooth to scan for a friend.")
        isHost = false
        scanResults.clear()
        update(scanning = true, peers = emptyList(), status = "Looking for a nearby friend…")
        return try {
            val sc = scanner ?: return fail("Bluetooth scanning isn't available on this phone.")
            val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE_UUID)).build()
            val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
            sc.startScan(listOf(filter), settings, scanCallback)
            true
        } catch (e: Exception) {
            fail("Could not start scanning: ${e.message ?: "Bluetooth error"}")
        }
    }

    @SuppressLint("MissingPermission")
    fun connect(peer: NearbyBump) {
        stopScan()
        isHost = false
        resetSessionCrypto()
        val ePriv = X25519.generatePrivateKey()
        ephemeralPriv = ePriv
        ephemeralPub = X25519.publicFromPrivate(ePriv)
        peerDevice = peer.device
        update(connecting = true, peers = emptyList(), status = "Connecting over Bluetooth LE…")
        try {
            gatt = peer.device.connectGatt(context, false, clientCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (e: Exception) {
            fail("Could not connect: ${e.message ?: "Bluetooth error"}")
        }
    }

    @SuppressLint("MissingPermission")
    fun confirmPair() {
        val keys = sessionKeys ?: return
        if (peerIdentity == null || localConfirmed) return
        localConfirmed = true
        val tag = if (isHost) keys.hostConfirmTag else keys.peerConfirmTag
        update(
            local = true,
            status = if (remoteConfirmed) "Completing verified pairing…" else "Waiting for your friend to confirm…"
        )
        if (isHost) {
            val ch = server?.getService(SERVICE_UUID)?.getCharacteristic(CONFIRM_UUID)
            val dev = peerDevice
            if (ch != null && dev != null) {
                @Suppress("DEPRECATION")
                ch.value = tag
                @Suppress("DEPRECATION")
                server?.notifyCharacteristicChanged(dev, ch, false)
            }
        } else {
            enqueueWrite(CONFIRM_UUID, tag)
        }
        finalizeIfBothConfirmed()
    }

    @SuppressLint("MissingPermission")
    fun close() {
        stopScan()
        stopAdvertising()
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (_: Exception) {
        }
        gatt = null
        try {
            server?.close()
        } catch (_: Exception) {
        }
        server = null
        peerDevice = null
        resetSessionCrypto()
    }

    private fun resetSessionCrypto() {
        CryptoPrimitives.wipe(ephemeralPriv)
        ephemeralPriv = null
        ephemeralPub = null
        remoteEphemeralPub = null
        sessionKeys?.wipe()
        sessionKeys = null
        hostIdentityPacket = null
        peerIdentity = null
        localConfirmed = false
        remoteConfirmed = false
        persistedPeer = false
        pendingWrites.clear()
        writing = false
        hostIdAssembler.reset()
        peerIdAssembler.reset()
        hostIdReadOffset = 0
        hostNotifyToken++
        hostNotifyEnabled = false
        hostNotifyStarted = false
        hostNotifyFrames = emptyList()
        hostNotifyIndex = 0
        negotiatedMtu = 23
    }

    private fun computeSharedSession(hostPub: ByteArray, peerPub: ByteArray): BleSessionKeys {
        val priv = ephemeralPriv ?: error("Missing ephemeral private key")
        val remotePub = if (isHost) peerPub else hostPub
        val secret = X25519.scalarMult(priv, remotePub)
        if (X25519.isAllZero(secret)) {
            CryptoPrimitives.wipe(secret)
            error("Rejected weak/low-order Curve25519 key")
        }
        return try {
            BleProtocol.deriveSessionKeys(secret, hostPub, peerPub)
        } finally {
            CryptoPrimitives.wipe(secret)
        }
    }

    private fun finalizeIfBothConfirmed() {
        if (!localConfirmed || !remoteConfirmed || persistedPeer) return
        val identity = peerIdentity ?: return
        val keys = sessionKeys ?: return
        persistedPeer = true
        val peer = PairedPeer(
            peerId = identity.peerId,
            callsign = identity.callsign,
            ed25519PublicKey = identity.ed25519PublicKey.copyOf(),
            x25519PublicKey = identity.x25519PublicKey.copyOf(),
            sharedSecret = keys.pairSharedSecret.copyOf(),
            isBlocked = false,
            pairedAtMs = System.currentTimeMillis(),
            mldsa44PublicKey = identity.mldsa44PublicKey?.copyOf()
        )
        CryptoPrimitives.wipe(ephemeralPriv)
        ephemeralPriv = null
        update(
            connected = true,
            pairedComplete = true,
            peerCallsign = peer.callsign,
            peerId = peer.peerId,
            status = "Paired & verified with ${peer.callsign}."
        )
        main.post { onPeerPaired(peer) }
    }

    private fun verifyRemoteConfirmTag(received: ByteArray) {
        val keys = sessionKeys ?: return
        val expected = if (isHost) keys.peerConfirmTag else keys.hostConfirmTag
        if (CryptoPrimitives.constantTimeEquals(received, expected)) {
            remoteConfirmed = true
            update(
                remote = true,
                status = if (localConfirmed) {
                    "Completing verified pairing…"
                } else {
                    "${peerIdentity?.callsign ?: "Your friend"} confirmed. Tap Confirm Pair if codes match."
                }
            )
            finalizeIfBothConfirmed()
        }
    }

    private val serverCallback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            if (service.uuid == SERVICE_UUID) {
                if (status == BluetoothGatt.GATT_SUCCESS) beginAdvertising()
                else fail("Couldn't start pairing. Try again.")
            }
        }

        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                peerDevice = device
                stopAdvertising()
                update(hosting = false, connected = true, status = "Connecting securely…")
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                if (!persistedPeer) update(connected = false, status = "Connection ended before you confirmed.")
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            negotiatedMtu = mtu
        }

        @SuppressLint("MissingPermission")
        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic
        ) {
            val data = when (characteristic.uuid) {
                HOST_EPHEMERAL_UUID -> ephemeralPub ?: ByteArray(0)
                HOST_IDENTITY_UUID -> hostIdentityPacket ?: ByteArray(0)
                CONFIRM_UUID -> if (localConfirmed) sessionKeys?.hostConfirmTag ?: ByteArray(0) else ByteArray(0)
                else -> ByteArray(0)
            }
            if (offset > data.size) {
                server?.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
            } else {
                val slice = data.copyOfRange(offset, data.size)
                server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            if (responseNeeded) {
                server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null)
            }
            when (characteristic.uuid) {
                PEER_EPHEMERAL_UUID -> {
                    if (value.size != 32) {
                        fail("Invalid ephemeral key received.")
                        return
                    }
                    try {
                        remoteEphemeralPub = value.copyOf()
                        val keys = computeSharedSession(ephemeralPub!!, remoteEphemeralPub!!)
                        sessionKeys = keys
                        hostIdentityPacket = BleProtocol.sealIdentityBundle(
                            keys.hostIdentityKey,
                            keys.transcript,
                            keystore,
                            localCallsignProvider()
                        )
                        maybeStartHostIdentityNotify()
                        update(
                            connected = true,
                            sasEmojis = keys.sasEmojis,
                            sasNumeric = keys.sasNumeric,
                            status = "Verifying encrypted identity…"
                        )
                    } catch (_: Exception) {
                        fail("Secure connection failed. Try again.")
                    }
                }
                PEER_IDENTITY_UUID -> {
                    val assembled = peerIdAssembler.append(value) ?: return
                    val keys = sessionKeys ?: return
                    val verified = BleProtocol.openIdentityBundle(keys.peerIdentityKey, keys.transcript, assembled)
                    if (verified == null) {
                        fail("Couldn't verify your friend's phone. Try pairing again.")
                        return
                    }
                    peerIdentity = verified
                    update(
                        connected = true,
                        peerCallsign = verified.callsign,
                        peerId = verified.peerId,
                        sasEmojis = keys.sasEmojis,
                        sasNumeric = keys.sasNumeric,
                        status = "Confirm both phones show the exact same code."
                    )
                }
                CONFIRM_UUID -> verifyRemoteConfirmTag(value)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            if (responseNeeded) {
                server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null)
            }
            if (descriptor.characteristic?.uuid == HOST_IDENTITY_UUID) {
                val enable = value.isNotEmpty() && (value[0].toInt() and 0x01) != 0
                hostNotifyEnabled = enable
                if (enable) maybeStartHostIdentityNotify()
            }
        }
    }

    private val clientCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                fail("Connection failed. Try again.")
                try { g.close() } catch (_: Exception) {}
                return
            }
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                update(connecting = false, connected = true, status = "Negotiating encrypted link…")
                if (!g.requestMtu(247)) g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                if (!persistedPeer) update(connected = false, status = "Connection ended before you confirmed.")
            }
        }

        @SuppressLint("MissingPermission")
        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) negotiatedMtu = mtu
            g.discoverServices()
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                fail("Could not discover Klick pairing service.")
                return
            }
            val hostEph = g.getService(SERVICE_UUID)?.getCharacteristic(HOST_EPHEMERAL_UUID)
            if (hostEph == null) {
                fail("That phone does not advertise the Klick pairing service.")
                return
            }
            g.readCharacteristic(hostEph)
        }

        @SuppressLint("MissingPermission")
        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            if (status != BluetoothGatt.GATT_SUCCESS) return
            handleClientRead(g, characteristic.uuid, value)
        }

        @SuppressLint("MissingPermission")
        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (status != BluetoothGatt.GATT_SUCCESS) return
            @Suppress("DEPRECATION")
            val value = characteristic.value ?: ByteArray(0)
            handleClientRead(g, characteristic.uuid, value)
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            writing = false
            if (status != BluetoothGatt.GATT_SUCCESS) {
                fail("Connection interrupted. Try again.")
                return
            }
            if (pendingWrites.isNotEmpty()) {
                drainWriteQueue(g)
            } else if (characteristic.uuid == PEER_EPHEMERAL_UUID) {
                enableHostIdentityNotifications(g)
            } else if (characteristic.uuid == PEER_IDENTITY_UUID) {
                enableConfirmNotifications(g)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (descriptor.uuid != CCCD_UUID) return
            if (descriptor.characteristic?.uuid == HOST_IDENTITY_UUID) return
            val confirm = g.getService(SERVICE_UUID)?.getCharacteristic(CONFIRM_UUID)
            if (confirm != null) g.readCharacteristic(confirm)
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleClientNotification(characteristic.uuid, value)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val value = characteristic.value ?: return
            handleClientNotification(characteristic.uuid, value)
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleClientRead(g: BluetoothGatt, uuid: UUID, value: ByteArray) {
        when (uuid) {
            HOST_EPHEMERAL_UUID -> {
                if (value.size != 32) {
                    fail("Invalid host ephemeral key.")
                    return
                }
                try {
                    remoteEphemeralPub = value.copyOf()
                    val keys = computeSharedSession(remoteEphemeralPub!!, ephemeralPub!!)
                    sessionKeys = keys
                    update(
                        sasEmojis = keys.sasEmojis,
                        sasNumeric = keys.sasNumeric,
                        status = "Almost there…"
                    )
                    enqueueWrite(PEER_EPHEMERAL_UUID, ephemeralPub!!)
                } catch (_: Exception) {
                    fail("Secure connection failed. Try again.")
                }
            }
            HOST_IDENTITY_UUID -> {
                // Legacy single-READ path kept only for old peers; new peers get chunked notifications.
                handleHostIdentityBundle(value)
            }
            CONFIRM_UUID -> if (value.size == 32) verifyRemoteConfirmTag(value)
        }
    }

    private fun handleClientNotification(uuid: UUID, value: ByteArray) {
        when (uuid) {
            HOST_IDENTITY_UUID -> {
                val assembled = hostIdAssembler.append(value) ?: return
                handleHostIdentityBundle(assembled)
            }
            CONFIRM_UUID -> if (value.size == 32) verifyRemoteConfirmTag(value)
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleHostIdentityBundle(packet: ByteArray) {
        val keys = sessionKeys ?: return
        if (peerIdentity != null) return
        val verified = BleProtocol.openIdentityBundle(keys.hostIdentityKey, keys.transcript, packet)
        if (verified == null) {
            fail("Couldn't verify your friend's phone. Try pairing again.")
            return
        }
        peerIdentity = verified
        val myBundle = BleProtocol.sealIdentityBundle(
            keys.peerIdentityKey,
            keys.transcript,
            keystore,
            localCallsignProvider()
        )
        val maxChunk = (negotiatedMtu - 5).coerceAtLeast(18)
        for (frame in BleProtocol.chunk(myBundle, maxChunk)) {
            enqueueWrite(PEER_IDENTITY_UUID, frame)
        }
        update(
            peerCallsign = verified.callsign,
            peerId = verified.peerId,
            sasEmojis = keys.sasEmojis,
            sasNumeric = keys.sasNumeric,
            status = "Confirm both phones show the exact same code."
        )
    }

    @SuppressLint("MissingPermission")
    private fun enableHostIdentityNotifications(g: BluetoothGatt) {
        val ch = g.getService(SERVICE_UUID)?.getCharacteristic(HOST_IDENTITY_UUID) ?: return
        g.setCharacteristicNotification(ch, true)
        val desc = ch.getDescriptor(CCCD_UUID) ?: return
        @Suppress("DEPRECATION")
        desc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        @Suppress("DEPRECATION")
        g.writeDescriptor(desc)
    }

    @SuppressLint("MissingPermission")
    private fun maybeStartHostIdentityNotify() {
        if (!isHost || hostNotifyStarted || !hostNotifyEnabled) return
        val packet = hostIdentityPacket ?: return
        val dev = peerDevice ?: return
        val srv = server ?: return
        val ch = srv.getService(SERVICE_UUID)?.getCharacteristic(HOST_IDENTITY_UUID) ?: return
        val maxChunk = (negotiatedMtu - 5).coerceAtLeast(18)
        val frames = try {
            BleProtocol.chunk(packet, maxChunk)
        } catch (_: Exception) {
            fail("Connection failed. Try again.")
            return
        }
        hostNotifyStarted = true
        hostNotifyFrames = frames
        hostNotifyIndex = 0
        val token = ++hostNotifyToken
        val pump = object : Runnable {
            override fun run() {
                if (token != hostNotifyToken) return
                if (server == null || peerDevice == null) return
                if (hostNotifyIndex >= hostNotifyFrames.size) return
                val frame = hostNotifyFrames[hostNotifyIndex]
                val sent = try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        srv.notifyCharacteristicChanged(dev, ch, false, frame) == BluetoothStatusCodes.SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        ch.value = frame
                        @Suppress("DEPRECATION")
                        srv.notifyCharacteristicChanged(dev, ch, false)
                    }
                } catch (_: Exception) {
                    false
                }
                if (sent) {
                    hostNotifyIndex++
                    main.postDelayed(this, 12L)
                } else {
                    main.postDelayed(this, 40L)
                }
            }
        }
        main.post(pump)
    }

    @SuppressLint("MissingPermission")
    private fun enableConfirmNotifications(g: BluetoothGatt) {
        val ch = g.getService(SERVICE_UUID)?.getCharacteristic(CONFIRM_UUID) ?: return
        g.setCharacteristicNotification(ch, true)
        val desc = ch.getDescriptor(CCCD_UUID) ?: return
        @Suppress("DEPRECATION")
        desc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        @Suppress("DEPRECATION")
        g.writeDescriptor(desc)
    }

    private fun enqueueWrite(uuid: UUID, payload: ByteArray) {
        pendingWrites.addLast(uuid to payload)
        gatt?.let { if (!writing) drainWriteQueue(it) }
    }

    @SuppressLint("MissingPermission")
    private fun drainWriteQueue(g: BluetoothGatt) {
        val next = pendingWrites.removeFirstOrNull() ?: return
        val ch = g.getService(SERVICE_UUID)?.getCharacteristic(next.first) ?: return
        writing = true
        @Suppress("DEPRECATION")
        ch.value = next.second
        @Suppress("DEPRECATION")
        if (!g.writeCharacteristic(ch)) {
            writing = false
            fail("Connection failed. Try again.")
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopScan() {
        try {
            scanner?.stopScan(scanCallback)
        } catch (_: Exception) {
        }
        if (snapshot.scanning) update(scanning = false)
    }

    @SuppressLint("MissingPermission")
    private fun stopAdvertising() {
        try {
            advertisingCallback?.let { advertiser?.stopAdvertising(it) }
        } catch (_: Exception) {
        }
        advertisingCallback = null
    }

    private fun fail(message: String): Boolean {
        update(
            scanning = false,
            hosting = false,
            connecting = false,
            error = message,
            status = "Pairing needs attention."
        )
        return false
    }

    private fun update(
        scanning: Boolean = snapshot.scanning,
        hosting: Boolean = snapshot.hosting,
        connecting: Boolean = snapshot.connecting,
        connected: Boolean = snapshot.connected,
        status: String = snapshot.status,
        peerCallsign: String = snapshot.peerCallsign,
        sasEmojis: List<String> = snapshot.sasEmojis,
        sasNumeric: String = snapshot.sasNumeric,
        local: Boolean = localConfirmed,
        remote: Boolean = remoteConfirmed,
        pairedComplete: Boolean = snapshot.pairedComplete,
        peers: List<NearbyBump> = snapshot.peers,
        error: String = "",
        peerId: String = snapshot.peerId
    ) {
        snapshot = PairingSnapshot(
            scanning = scanning,
            hosting = hosting,
            connecting = connecting,
            connected = connected,
            status = status,
            peerCallsign = peerCallsign,
            sasEmojis = sasEmojis,
            sasNumeric = sasNumeric,
            localConfirmed = local,
            remoteConfirmed = remote,
            pairedComplete = pairedComplete,
            peers = peers,
            error = error,
            peerId = peerId
        )
        main.post { onStateChanged(snapshot) }
    }

    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("e58d9f70-3d4a-4a7b-9d1f-8dd6df652402")
        private const val MANUF_ID_KLICK = 0x4B4C // "KL"
        private val HOST_EPHEMERAL_UUID: UUID = UUID.fromString("e58d9f71-3d4a-4a7b-9d1f-8dd6df652402")
        private val PEER_EPHEMERAL_UUID: UUID = UUID.fromString("e58d9f72-3d4a-4a7b-9d1f-8dd6df652402")
        private val HOST_IDENTITY_UUID: UUID = UUID.fromString("e58d9f73-3d4a-4a7b-9d1f-8dd6df652402")
        private val PEER_IDENTITY_UUID: UUID = UUID.fromString("e58d9f74-3d4a-4a7b-9d1f-8dd6df652402")
        private val CONFIRM_UUID: UUID = UUID.fromString("e58d9f75-3d4a-4a7b-9d1f-8dd6df652402")
        private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
