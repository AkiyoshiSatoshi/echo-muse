package jp.nuits.echomuse.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import jp.nuits.echomuse.protocol.BleFraming
import jp.nuits.echomuse.protocol.BleProvisionCredentials
import jp.nuits.echomuse.protocol.BleSetupController
import jp.nuits.echomuse.protocol.BleSetupNetwork
import jp.nuits.echomuse.protocol.BleSetupTransport
import jp.nuits.echomuse.protocol.GadgetIdentity
import jp.nuits.echomuse.protocol.GadgetStateStore
import jp.nuits.echomuse.protocol.MuseApi
import jp.nuits.echomuse.protocol.PairingSession
import jp.nuits.echomuse.protocol.ProvisionFailedException
import jp.nuits.echomuse.protocol.SavedPairing
import jp.nuits.echomuse.protocol.ServerHosts
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class AndroidSetupNetwork(private val context: Context) : BleSetupNetwork {
    @Volatile
    private var onlineCached = false
    private val running = AtomicBoolean(false)
    private var probeThread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        probeThread = Thread({
            onlineCached = checkTcpReachable()
            while (running.get()) {
                try {
                    Thread.sleep(10_000L)
                } catch (_: InterruptedException) {
                    break
                }
                if (!running.get()) break
                onlineCached = checkTcpReachable()
            }
        }, "setup-net-probe").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        probeThread?.interrupt()
    }

    override fun isOnlineNow(): Boolean {
        val ok = checkTcpReachable()
        onlineCached = ok
        return ok
    }

    override fun cachedOnline(): Boolean {
        if (onlineCached) return true
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    override fun currentSsid(): String? {
        return try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val raw = wm?.connectionInfo?.ssid ?: return null
            val cleaned = raw.removeSurrounding("\"")
            if (cleaned.isBlank() || cleaned == "<unknown ssid>") null else cleaned
        } catch (_: Exception) {
            null
        }
    }

    private fun checkTcpReachable(): Boolean {
        return try {
            Socket().use { sock ->
                sock.connect(InetSocketAddress("api.muse.ai", 443), 4000)
                true
            }
        } catch (_: Exception) {
            false
        }
    }
}

@SuppressLint("MissingPermission")
class AndroidBlePairingServer(
    private val context: Context,
    private val store: GadgetStateStore,
    private val version: String = MuseApi.APP_VERSION,
    private val onStatusUpdate: (String) -> Unit,
    private val onProvisionCommitted: () -> Unit = {},
    private val onPairedSuccess: (SavedPairing) -> Unit,
    private val onClosed: (String) -> Unit,
) : BleSetupTransport {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? = btManager.adapter
    private var advertiser: BluetoothLeAdvertiser? = null
    private var gattServer: BluetoothGattServer? = null
    private var txCharacteristic: BluetoothGattCharacteristic? = null
    private var savedAdapterName: String? = null

    @Volatile
    private var activeDevice: BluetoothDevice? = null

    @Volatile
    private var negotiatedMtu: Int = BleFraming.MAX_PACKET_BYTES + 3

    @Volatile
    private var notifying: Boolean = false

    @Volatile
    private var lastTxValue: ByteArray = ByteArray(0)

    private val stopped = AtomicBoolean(false)
    private val setupNet = AndroidSetupNetwork(context)
    private var controller: BleSetupController? = null
    @Volatile
    private var committedOwnerKey: String = ""

    private val timeoutRunnable = Runnable {
        stop("ペアリング受付時間（10分）が終了しました")
    }

    private val completeRunnable = Runnable {
        dispatchDelayedBleCompletion(
            alreadyStopped = stopped.get(),
            expectedOwnerKey = committedOwnerKey,
            store = store,
            stopServer = ::stop,
            onPairedSuccess = onPairedSuccess,
        )
    }

    override fun mtu(): Int = negotiatedMtu

    override fun sendPackets(packets: List<ByteArray>) {
        val srv = gattServer ?: return
        val dev = activeDevice ?: return
        val ch = txCharacteristic ?: return
        for ((idx, pkt) in packets.withIndex()) {
            if (idx > 0) {
                try {
                    Thread.sleep(BleFraming.CHUNK_STAGGER_MS)
                } catch (_: InterruptedException) {
                    return
                }
            }
            lastTxValue = pkt
            if (notifying) {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        srv.notifyCharacteristicChanged(dev, ch, false, pkt)
                    } else {
                        @Suppress("DEPRECATION")
                        ch.value = pkt
                        @Suppress("DEPRECATION")
                        srv.notifyCharacteristicChanged(dev, ch, false)
                    }
                } catch (_: Exception) {
                }
            }
        }
    }

    override fun disconnect(delayMs: Long) {
        mainHandler.postDelayed({
            val dev = activeDevice
            if (dev != null) {
                try {
                    gattServer?.cancelConnection(dev)
                } catch (_: Exception) {
                }
            }
        }, delayMs)
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            onStatusUpdate("BLEペアリング待機中（スマホの Muse アプリから追加してください）")
        }

        override fun onStartFailure(errorCode: Int) {
            stop("BLEアドバタイズ開始失敗 (error=$errorCode)")
        }
    }

    fun start(timeoutSeconds: Int = 600): GadgetIdentity {
        val bt = adapter ?: throw IllegalStateException("Bluetoothアダプターが見つかりません")
        if (!bt.isEnabled) {
            @Suppress("DEPRECATION")
            bt.enable()
            Thread.sleep(800L)
        }
        val adv = bt.bluetoothLeAdvertiser
            ?: throw IllegalStateException("この端末ではBLE Peripheralアドバタイズが利用できません")
        advertiser = adv

        val sdkToken = store.loadSdkToken()
        val identity = store.loadOrCreateIdentity()

        savedAdapterName = try { bt.name } catch (_: Exception) { null }
        try {
            bt.name = identity.bleName
        } catch (_: Exception) {
        }

        setupNet.start()

        val pairingSession = PairingSession(
            nodeId = identity.setupNodeId,
            deviceId = identity.deviceId,
            mac = identity.mac,
            firmwareVersion = version,
            sdkToken = sdkToken,
        )

        val ctrl = BleSetupController(
            pairing = pairingSession,
            identity = identity,
            version = version,
            transport = this,
            network = setupNet,
            onStatusLog = onStatusUpdate,
            provision = { creds, commit -> verifyAndSaveProvision(creds, commit, identity.setupNodeId, sdkToken) },
            onComplete = {
                if (!stopped.get()) {
                    mainHandler.postDelayed(completeRunnable, 1500L)
                }
            },
        )
        controller = ctrl

        val gattCallback = object : BluetoothGattServerCallback() {
            override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    activeDevice = device
                    negotiatedMtu = BleFraming.MAX_PACKET_BYTES + 3
                    onStatusUpdate("スマホがBLE接続しました。認証を開始しています...")
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    if (activeDevice?.address == device.address) {
                        activeDevice = null
                        notifying = false
                        negotiatedMtu = BleFraming.MAX_PACKET_BYTES + 3
                        ctrl.onDisconnect()
                    }
                }
            }

            override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
                negotiatedMtu = mtu
            }

            override fun onCharacteristicReadRequest(
                device: BluetoothDevice,
                requestId: Int,
                offset: Int,
                characteristic: BluetoothGattCharacteristic,
            ) {
                val v = lastTxValue
                val slice = if (offset < v.size) v.copyOfRange(offset, v.size) else ByteArray(0)
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice)
            }

            override fun onCharacteristicWriteRequest(
                device: BluetoothDevice,
                requestId: Int,
                characteristic: BluetoothGattCharacteristic,
                preparedWrite: Boolean,
                responseNeeded: Boolean,
                offset: Int,
                value: ByteArray?,
            ) {
                activeDevice = device
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                }
                if (characteristic.uuid == UUID.fromString(BleSetupController.RX_UUID) && value != null) {
                    ctrl.onWrite(value)
                }
            }

            override fun onDescriptorReadRequest(
                device: BluetoothDevice,
                requestId: Int,
                offset: Int,
                descriptor: BluetoothGattDescriptor,
            ) {
                val bytes = if (notifying) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                else BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, bytes)
            }

            override fun onDescriptorWriteRequest(
                device: BluetoothDevice,
                requestId: Int,
                descriptor: BluetoothGattDescriptor,
                preparedWrite: Boolean,
                responseNeeded: Boolean,
                offset: Int,
                value: ByteArray?,
            ) {
                activeDevice = device
                if (descriptor.uuid == UUID.fromString(BleSetupController.CCCD_UUID)) {
                    notifying = value != null && value.isNotEmpty() && value[0].toInt() != 0
                }
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                }
            }
        }

        val srv = btManager.openGattServer(context, gattCallback)
            ?: throw IllegalStateException("GATTサーバーの起動に失敗しました")
        gattServer = srv

        val service = BluetoothGattService(
            UUID.fromString(BleSetupController.SERVICE_UUID),
            BluetoothGattService.SERVICE_TYPE_PRIMARY,
        )
        val rxChar = BluetoothGattCharacteristic(
            UUID.fromString(BleSetupController.RX_UUID),
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE,
        )
        val txChar = BluetoothGattCharacteristic(
            UUID.fromString(BleSetupController.TX_UUID),
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ,
        )
        val cccd = BluetoothGattDescriptor(
            UUID.fromString(BleSetupController.CCCD_UUID),
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
        )
        txChar.addDescriptor(cccd)
        service.addCharacteristic(rxChar)
        service.addCharacteristic(txChar)
        txCharacteristic = txChar
        srv.addService(service)

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setConnectable(true)
            .setTimeout(0)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .build()

        // Split LocalName + ManufacturerData (26 bytes) and 128-bit Service UUID (18 bytes) across
        // AdvertiseData and ScanResponse so neither exceeds the 31-byte BLE legacy packet limit!
        val advData = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .setIncludeTxPowerLevel(false)
            .addManufacturerData(BleSetupController.PAIRED_FLAG_COMPANY_ID, byteArrayOf(0x00))
            .build()

        val scanResp = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(ParcelUuid.fromString(BleSetupController.SERVICE_UUID))
            .build()

        adv.startAdvertising(settings, advData, scanResp, advertiseCallback)
        mainHandler.postDelayed(timeoutRunnable, timeoutSeconds * 1000L)
        return identity
    }

    private fun verifyAndSaveProvision(
        creds: BleProvisionCredentials,
        commit: ((() -> Boolean) -> Boolean),
        setupNodeId: String,
        sdkToken: String?,
    ) {
        val apiUrl = creds.apiUrl.takeIf { it.startsWith("https://") } ?: ""
        val apiUrlV2 = creds.apiUrlV2.takeIf { it.startsWith("https://") } ?: ""
        val (vms, _) = MuseApi.fetchVmsWithStatus(creds.accessToken, ServerHosts.apiRoot(apiUrlV2))
        if (vms.isEmpty()) {
            throw ProvisionFailedException("auth_failed")
        }
        val record = SavedPairing(
            accessToken = creds.accessToken,
            refreshToken = creds.refreshToken,
            tokenType = "device",
            username = creds.username,
            apiUrl = apiUrl,
            apiUrlV2 = apiUrlV2,
            noiseHost = creds.noiseHost,
            accessTokenSavedAt = System.currentTimeMillis() / 1000L,
            sdkTokenHint = GadgetStateStore.sdkTokenHint(sdkToken),
            nodeId = setupNodeId,
            preferredVmId = creds.preferredVmId,
            pairingId = UUID.randomUUID().toString(),
        )
        val ok = commit {
            store.saveNewPairing(record)
            committedOwnerKey = record.ownerKey()
            true
        }
        if (!ok) throw ProvisionFailedException("error_storage")
        onProvisionCommitted()
    }

    fun stop(reason: String = "") {
        if (!stopped.compareAndSet(false, true)) return
        mainHandler.removeCallbacks(timeoutRunnable)
        mainHandler.removeCallbacks(completeRunnable)
        setupNet.stop()
        try {
            advertiser?.stopAdvertising(advertiseCallback)
        } catch (_: Exception) {
        }
        try {
            gattServer?.clearServices()
            gattServer?.close()
        } catch (_: Exception) {
        }
        controller?.close()
        val orig = savedAdapterName
        if (!orig.isNullOrBlank()) {
            try {
                adapter?.name = orig
            } catch (_: Exception) {
            }
        }
        onClosed(reason)
    }
}

internal fun dispatchDelayedBleCompletion(
    alreadyStopped: Boolean,
    expectedOwnerKey: String,
    store: GadgetStateStore,
    stopServer: (String) -> Unit,
    onPairedSuccess: (SavedPairing) -> Unit,
) {
    if (alreadyStopped) return
    val saved = if (expectedOwnerKey.isNotEmpty()) {
        store.loadPairing()?.takeIf { it.ownerKey() == expectedOwnerKey }
    } else {
        null
    }
    if (saved != null) {
        stopServer("ペアリングが完了しました")
        onPairedSuccess(saved)
    } else {
        stopServer("")
    }
}
