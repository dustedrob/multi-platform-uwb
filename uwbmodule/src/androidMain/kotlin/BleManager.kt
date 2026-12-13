package com.dustedrob.uwb

import android.Manifest
import android.Manifest.permission.BLUETOOTH_CONNECT
import android.Manifest.permission.BLUETOOTH_SCAN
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
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import androidx.annotation.RequiresPermission
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private const val PREFERRED_MTU: Int = 256;
actual class BleManager(

    private val context: Context,
    private val config: BleDiscoveryConfig = BleDiscoveryConfig(),
    private val uwbManager: MultiplatformUwbManager = MultiplatformUwbManager()
) {
    private val TAG = "BleManager"

    /** Client Characteristic Configuration Descriptor — used to subscribe to notifications. */
    private val cccdUuid = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")


    private data class AccessoryDevice(
        val bleDevice: BluetoothDevice? = null,
        val profile: UwbProfile? = null,
    )

    private val bluetoothManager: BluetoothManager by lazy {
        context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    }
    private val bluetoothAdapter: BluetoothAdapter? by lazy {
        bluetoothManager.adapter
    }

    // Volatile for the same reason the collections below are concurrent: these are wired and later
    // cleared by cleanup() on Dispatchers.Default, while the scan and GATT callbacks read them on
    // other threads. Without it a callback thread may keep reading a stale reference after teardown.
    @Volatile
    private var deviceDiscoveredCallback: ((String, String) -> Unit)? = null
    @Volatile
    private var configExchangedCallback: ((String, UwbSessionConfig) -> Unit)? = null

    // GATT server state
    /** Assigned by startGattServer and read from the server callbacks on Binder threads. */
    @Volatile
    private var gattServer: BluetoothGattServer? = null

    // Every collection below is reached from at least two threads, so all of them are concurrent.
    // Scan results arrive on the looper, GATT client and server callbacks on Binder threads, and the
    // orchestrator calls connectAndExchangeConfig / sendToPeer / forgetDevice on Dispatchers.Default.
    // The iOS manager serializes its equivalent state behind one lock; here the collections do it,
    // which avoids holding a lock across a platform call. Plain mutableMapOf under concurrent
    // structural modification is not merely stale: it can throw or lose an entry outright, and a lost
    // accessoryConnections entry silently breaks ranging for that peer.
    //
    // Compound checks are still not atomic. The only one that matters is the discoveredDevices
    // check-then-put in onScanResult, and that pair runs entirely on the scan callback thread.

    // Track discovered peripherals for GATT client connections
    private val discoveredDevices = ConcurrentHashMap<String, AccessoryDevice>()

    /** Devices [BleDiscoveryConfig.nameContains] rejected, so each one is judged and logged once. */
    private val filteredDevices: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())

    /** A live accessory connection kept open during ranging, for [sendToPeer] and the stop handshake. */
    private class AccessoryConnection(
        val gatt: BluetoothGatt,
        val writeChar: BluetoothGattCharacteristic,
        val queue: BleQueueManager,
    )
    private val accessoryConnections = ConcurrentHashMap<String, AccessoryConnection>()

    /**
     * Accessories whose next did-stop must leave the BLE link open (see [retainAccessoryLink]).
     * Read as a test-and-clear (`retainedLinks.remove(peerId)`), which is atomic here.
     */
    private val retainedLinks: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())

    /**
     * GATT clients opened for a config exchange but not yet promoted to [accessoryConnections].
     * connectGatt's handle has to be kept somewhere or an exchange abandoned part way through (by
     * the stale purge, say) leaks the client until the process dies, and Android allows only a
     * handful at a time (#66).
     */
    private val pendingGatts = ConcurrentHashMap<String, BluetoothGatt>()

    /**
     * Scan results arrive on the main looper, and preparing a peer's UWB config is several GMS round
     * trips, so that work is moved off the callback here.
     */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Profiles we host on the local GATT server — only phone-to-phone (read/write) ones. */
    private fun serverProfiles(): List<UwbProfile> =
        config.profiles.filter { it.exchange == ExchangeProtocol.ReadWrite && it.readFromUuid != null }

    /** Deliver a peer's serialized config to the app (single entry point, no duplicate dispatch). */
    private fun deliverRemoteConfig(peerId: String, bytes: ByteArray?) {
        val remoteConfig = bytes?.let { UwbSessionConfig.fromByteArray(it,false) }
        if (remoteConfig != null) {
            val connectionLocalConfig=uwbManager.getConnectionConfig(peerId)
            if(connectionLocalConfig != null) {
                // Pass the peer's config through unchanged. Role election and parameter/address
                // selection happen in startRanging, which needs the peer's controlee and controller
                // addresses both intact.
                Log.d(TAG, "received config from $peerId")
                configExchangedCallback?.invoke(peerId, remoteConfig)
            }
        } else {
            Log.e(TAG, "failed to parse config from $peerId")
        }
    }

    /** Deliver an accessory's raw configuration blob (opaque — wrapped, not parsed as our envelope). */
    @RequiresPermission(BLUETOOTH_CONNECT)
    private fun deliverAccessoryConfig(peerId: String, raw: ByteArray) {
        Log.d(TAG, "received accessory config from $peerId (${raw.size} bytes)")
        val remoteConfig = raw.let { UwbSessionConfig.fromByteArray(it, true) }
        if (remoteConfig != null) {
            if (uwbManager.getConnectionConfig(peerId) == null) { // we need our own address to send to the accessory (controller)
                Log.e(TAG, "local config not created")
                return
            }
            // accessory has decided on anything except its hwAddress, so use the local scope.... to run the session
            // this is cause the local uwbSessionConfig to be sent to the accessory which has all the same data except OUR hwAddress
            val rangingRemoteConfig= uwbManager.getConnectionConfig(peerId)!!.copy(
                uwbAddress=remoteConfig.uwbAddress, isAccessoryDevice = true
            )
            configExchangedCallback?.invoke(peerId, rangingRemoteConfig) // this starts ranging
        } else {
            Log.e(TAG, "failed to parse config from $peerId")
        }
    }

    @RequiresPermission(BLUETOOTH_CONNECT)
    private fun cleanUpGatt(gatt:BluetoothGatt ) {
        gatt.disconnect();
        gatt.close();
    }
    // ---- Scan callback ----

    private val scanCallback = object : ScanCallback() {
        @RequiresPermission(BLUETOOTH_CONNECT)
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device
            val deviceAddress = device.address
            // Prefer the advertised local name: it rides in the scan response (see advertise()),
            // needs no BLUETOOTH_CONNECT, and is what a name filter is written against. device.name
            // is the cached GAP name and is often null until we have connected once.
            val deviceName = result.scanRecord?.deviceName
                ?: (if (hasConnectPermission()) device.name else null)
                ?: "Unknown Device"
            if (discoveredDevices[deviceAddress] != null) return
            if (deviceAddress in filteredDevices) return
            if (!config.accepts(deviceName)) {
                // Remember the verdict so 50 advertisements from the same board log once.
                filteredDevices.add(deviceAddress)
                Log.d(TAG, "Filtered out by app: $deviceName ($deviceAddress)")
                return
            }

            var profile: UwbProfile? = null
            result.scanRecord?.serviceUuids?.forEach { uuid ->
                config.activeProfiles.forEach { p ->
                    // Android normalizes 16-bit advertisements to the full base UUID, so a plain
                    // case-insensitive full-string compare matches both short and long forms.
                    if (profile == null && p.advertisedUuid.equals(uuid.toString(), ignoreCase = true)) {
                        profile = p
                    }
                }
            }
            discoveredDevices[deviceAddress] = AccessoryDevice(device, profile)
            val isAccessory = profile?.exchange == ExchangeProtocol.AccessoryNotify
            Log.d(TAG, "Found device: $deviceName ($deviceAddress) profile=${profile?.name}")
            // The config must exist before the app hears about the device (it hands the config to
            // connectAndExchangeConfig), so report the discovery once it is ready. If it can't be
            // prepared, drop the cache entry so the next advertisement retries.
            scope.launch {
                val config = uwbManager.prepareConnectionConfig(deviceAddress, isAccessory)
                if (config == null) {
                    discoveredDevices.remove(deviceAddress)
                    Log.w(TAG, "No UWB config for $deviceAddress; will retry on next advertisement")
                } else {
                    deviceDiscoveredCallback?.invoke(deviceAddress, deviceName)
                }
            }
        }

        override fun onScanFailed(errorCode: Int) {
            Log.e(TAG, "Scan failed with error code: $errorCode")
        }
    }

    // ---- Advertise callback ----

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            Log.d(TAG, "BLE Advertising started successfully")
        }

        override fun onStartFailure(errorCode: Int) {
            Log.e(TAG, "BLE Advertising failed with error code: $errorCode")
        }
    }

    // ---- GATT Server callback ----

    private val gattServerCallback = object : BluetoothGattServerCallback() {

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                Log.d(TAG, "GATT server: device connected: ${device.address}")
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                Log.d(TAG, "GATT server: device disconnected: ${device.address}")
            }
        }

        @RequiresPermission(BLUETOOTH_CONNECT)
        override fun onServiceAdded(status: Int, service: BluetoothGattService?) {
            super.onServiceAdded(status, service)
            Log.d(TAG, "Service added ${service?.uuid}, status=$status")
            // addService() is async — chain the next profile's service only after this one is added.
            val added = service?.uuid?.toString() ?: return
            val hosted = serverProfiles()
            val index = hosted.indexOfFirst { it.discoveryServiceUuid.equals(added, ignoreCase = true) }
            if (index in 0 until hosted.lastIndex) {
                addGattService(hosted[index + 1])
            }
        }

        @RequiresPermission(BLUETOOTH_CONNECT)
        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic
        ) {
            // The connecting central isn't in discoveredDevices (that map is filled by scanning, not
            // the server role), so match the characteristic against any hosted profile's read char.
            val isReadChar = serverProfiles().any {
                it.readFromUuid.equals(characteristic.uuid.toString(), ignoreCase = true)
            }
            if (isReadChar) {
                var connectionLocalConfig: UwbSessionConfig?=uwbManager.getConnectionConfig(device.address)
                connectionLocalConfig =
                    connectionLocalConfig ?: uwbManager.createConnectionConfig(device.address,false)
                val configBytes = connectionLocalConfig?.toByteArray() ?: ByteArray(0)
                val responseBytes = if (offset < configBytes.size) {
                    configBytes.copyOfRange(offset, configBytes.size)
                } else {
                    ByteArray(0)
                }
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, responseBytes)
                Log.d(TAG, "GATT server: sent config to ${device.address} (${configBytes.size} bytes)")
            } else {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
            }
        }

        @RequiresPermission(BLUETOOTH_CONNECT)
        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            val isWriteChar = serverProfiles().any {
                it.writeToUuid.equals(characteristic.uuid.toString(), ignoreCase = true)
            }
            if (isWriteChar && value != null) {
                // ACK the write so the client's write completes (the write char is PROPERTY_WRITE).
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                }
                deliverRemoteConfig(device.address, value)
            } else if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
            }
        }
    }

    // ---- Permission helpers ----

    private fun hasScanPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun hasAdvertisePermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun hasConnectPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    // ---- Public API: Scanning ----

    @RequiresPermission(BLUETOOTH_SCAN)
    actual fun startScanning() {
        if (bluetoothAdapter == null || bluetoothAdapter?.isEnabled != true) {
            Log.e(TAG, "Bluetooth is not enabled or not supported")
            return
        }
        if (!hasScanPermission()) {
            Log.e(TAG, "Missing scan permission")
            return
        }

        try {
            val scanner = bluetoothAdapter?.bluetoothLeScanner ?: run {
                Log.e(TAG, "BLE Scanner not available")
                return
            }

            val scanSettings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()

            if (config.activeProfiles.size < config.profiles.size) {
                Log.w(TAG, "Accessory profiles ignored: set BleDiscoveryConfig.enableAndroidAccessoryProtocol to use them")
            }
            val filters: MutableList<ScanFilter> = mutableListOf()
            config.activeProfiles.forEach { profile ->
                val scanFilter = ScanFilter.Builder()
                    .setServiceUuid(ParcelUuid(UUID.fromString(profile.advertisedUuid.uppercase())))
                    .build()
                filters.add(scanFilter)
            }
            scanner.startScan(filters, scanSettings, scanCallback)
            Log.d(TAG, "BLE scanning started")
        } catch (e: Exception) {
            Log.e(TAG, "Error starting BLE scan: ${e.message}")
        }
    }

    @RequiresPermission(BLUETOOTH_SCAN)
    actual fun stopScanning() {
        if (!hasScanPermission()) return
        try {
            bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback)
            Log.d(TAG, "BLE scanning stopped")
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping BLE scan: ${e.message}")
        }
    }


    // ---- Public API: Advertising ----

    @RequiresPermission(BLUETOOTH_CONNECT)
    actual fun advertise() {
        if (!config.advertise) {
            Log.d(TAG, "Advertising disabled by BleDiscoveryConfig")
            return
        }
        if (bluetoothAdapter == null || bluetoothAdapter?.isEnabled != true) {
            Log.e(TAG, "Bluetooth is not enabled or not supported")
            return
        }
        if (!hasAdvertisePermission()) {
            Log.e(TAG, "Missing BLUETOOTH_ADVERTISE permission")
            return
        }

        try {
            val advertiser = bluetoothAdapter?.bluetoothLeAdvertiser ?: run {
                Log.e(TAG, "BLE Advertiser not available")
                return
            }

            val settings = AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .setConnectable(true)
                .build()

            // The primary advertisement carries only the service UUID. The device
            // name goes in the scan response: a 128-bit service UUID already uses
            // 18 of the 31-byte legacy advertisement budget, so including the name
            // here too overflows it and fails with ADVERTISE_FAILED_DATA_TOO_LARGE
            // (error code 1).
            val advertisedUuid = config.profiles.find { it.name == config.advertiseProfile }?.advertisedUuid
            val data = AdvertiseData.Builder()
                .setIncludeDeviceName(false)
                .addServiceUuid(ParcelUuid(UUID.fromString(advertisedUuid?.uppercase())))
                .build()

            val scanResponse = AdvertiseData.Builder()
                .setIncludeDeviceName(true)
                .build()

            advertiser.startAdvertising(settings, data, scanResponse, advertiseCallback)
            Log.d(TAG, "BLE advertising started")
        } catch (e: Exception) {
            Log.e(TAG, "Error starting BLE advertising: ${e.message}")
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_ADVERTISE)
    actual fun stopAdvertising() {
        if (!hasAdvertisePermission()) return
        try {
            bluetoothAdapter?.bluetoothLeAdvertiser?.stopAdvertising(advertiseCallback)
            Log.d(TAG, "BLE advertising stopped")
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping BLE advertising: ${e.message}")
        }
    }

    // ---- Public API: Callbacks ----

    actual fun setDeviceDiscoveredCallback(callback: (id: String, name: String) -> Unit) {
        deviceDiscoveredCallback = callback
    }

    actual fun setConfigExchangedCallback(callback: (peerId: String, remoteConfig: UwbSessionConfig) -> Unit) {
        configExchangedCallback = callback
    }

    // ---- Public API: GATT Server ----

    @RequiresPermission(BLUETOOTH_CONNECT)
    actual fun startGattServer() {
        if (!config.hostGattServer) {
            Log.d(TAG, "GATT server disabled by BleDiscoveryConfig")
            return
        }
        if (!hasConnectPermission()) {
            Log.e(TAG, "Missing BLUETOOTH_CONNECT permission for GATT server")
            return
        }

        try {
            gattServer = bluetoothManager.openGattServer(context, gattServerCallback)
            // Host only phone-to-phone profiles; accessory profiles are client-only (the accessory
            // is the server). The first service is added here; the rest chain via onServiceAdded.
            serverProfiles().firstOrNull()?.let { addGattService(it) }
            Log.d(TAG, "GATT server started")
        } catch (e: Exception) {
            Log.e(TAG, "Error starting GATT server: ${e.message}")
        }
    }

    @RequiresPermission(BLUETOOTH_CONNECT)
    actual fun stopGattServer() {
        try {
            gattServer?.close()
            gattServer = null
            Log.d(TAG, "GATT server stopped")
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping GATT server: ${e.message}")
        }
    }

    @RequiresPermission(BLUETOOTH_CONNECT)
    private fun addGattService(entry: UwbProfile) {
        // Build the UWB config service. All profiles are PRIMARY so each is independently
        // discoverable by a connecting client.
        val service = BluetoothGattService(
            UUID.fromString(entry.discoveryServiceUuid.uppercase()),
            BluetoothGattService.SERVICE_TYPE_PRIMARY
        )

        // Readable characteristic: our local config (read-only; server-side notify is out of scope).
        val readChar = BluetoothGattCharacteristic(
            UUID.fromString(entry.readFromUuid!!.uppercase()),
            BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ
        )
        service.addCharacteristic(readChar)

        // Writable characteristic: peer writes their config here.
        val writeChar = BluetoothGattCharacteristic(
            UUID.fromString(entry.writeToUuid.uppercase()),
            BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        service.addCharacteristic(writeChar)
        gattServer?.addService(service)
    }

    // ---- Public API: GATT Client (config exchange) ----

    @RequiresPermission(BLUETOOTH_CONNECT)
    actual fun connectAndExchangeConfig(peerId: String, connectionConfig: UwbSessionConfig) {
        val device = discoveredDevices[peerId]?.bleDevice
        if (device == null) {
            Log.e(TAG, "No BluetoothDevice cached for $peerId")
            return
        }
        if (!hasConnectPermission()) {
            Log.e(TAG, "Missing BLUETOOTH_CONNECT permission for GATT client")
            return
        }
        val profile: UwbProfile? = discoveredDevices[peerId]?.profile

        // An accessory being restarted still has its link open (retained across the stop): re-send
        // init on it instead of opening a second GATT connection to the same device.
        accessoryConnections[peerId]?.let { conn ->
            val initCmd = profile?.initCommand ?: byteArrayOf(ANDROID_ACCESSORY_INIT_COMMAND)
            conn.queue.enqueue(
                BleCommand.WriteCharacteristic(conn.writeChar, initCmd, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
            )
            Log.d(TAG, "GATT client: re-sent accessory init to $peerId on the open link")
            return
        }

        // Serializes GATT writes for this connection; created on service discovery.
        var queue: BleQueueManager? = null

        try {
            // Named client, not gatt, so it does not shadow the callbacks' own gatt parameter.
            val client: BluetoothGatt? = device.connectGatt(context, false, object : BluetoothGattCallback()  {
                @RequiresPermission(BLUETOOTH_CONNECT)
                override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                    if (status == 133) {
                        // Handle Error 133 cleanly
                        cleanUpGatt(gatt);
                    }
                    if (newState == BluetoothProfile.STATE_CONNECTED) {
                        Log.d(TAG, "GATT client: connected to $peerId, discovering services")
                        gatt.discoverServices()
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        Log.d(TAG, "GATT client: disconnected from $peerId")
                        pendingGatts.remove(peerId)
                        // The link is gone, so the accessory entry has to go with it: connectAndExchange
                        // treats an entry here as an open link and would re-send INIT into a dead client
                        // forever, and sendToPeer would write into one. Retaining a link belongs to the
                        // stop-for-suspension case (see NI_ACCESSORY_DID_STOP); a real disconnect is not that.
                        if (accessoryConnections[peerId]?.gatt === gatt) accessoryConnections.remove(peerId)
                        retainedLinks.remove(peerId)
                        // Android caps concurrent GATT clients app-wide and an unclosed one holds its slot
                        // until the process dies. A restart is release + re-exchange, so leaving this out
                        // spent a slot on every recovery cycle.
                        gatt.close()
                    }
                }

                @RequiresPermission(BLUETOOTH_CONNECT)
                override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        Log.e(TAG, "GATT client: service discovery failed for $peerId")
                        gatt.close()
                        return
                    }
                    if (profile == null) {
                        Log.e(TAG, "GATT client: no matched profile for $peerId")
                        gatt.close()
                        return
                    }
                    val service = gatt.getService(UUID.fromString(profile.discoveryServiceUuid.uppercase()))
                    if (service == null) {
                        Log.e(TAG, "GATT client: UWB config service not found on $peerId")
                        gatt.close()
                        return
                    }
                    // only instantiate once
                    if(queue == null)
                       queue = BleQueueManager(gatt)
                    gatt.requestMtu(PREFERRED_MTU);
                    when (profile.exchange) {
                        ExchangeProtocol.ReadWrite -> {
                            val readChar = profile.readFromUuid
                                ?.let { service.getCharacteristic(UUID.fromString(it.uppercase())) }
                            if (readChar != null) {
                                gatt.readCharacteristic(readChar)
                            } else {
                                Log.e(TAG, "GATT client: read characteristic not found on $peerId")
                                gatt.close()
                            }
                        }

                        ExchangeProtocol.AccessoryNotify -> {
                            val notifyChar = profile.notifyFromUuid
                                ?.let { service.getCharacteristic(UUID.fromString(it.uppercase())) }
                            val writeChar = service.getCharacteristic(UUID.fromString(profile.writeToUuid.uppercase()))
                            if (notifyChar != null && writeChar != null) {
                                // Subscribe to the accessory's tx, then write the init command so it
                                // notifies its config back (handled in onCharacteristicChanged).
                                gatt.setCharacteristicNotification(notifyChar, true)
                                notifyChar.getDescriptor(cccdUuid)?.let { cccd ->
                                    queue.enqueue(
                                        BleCommand.WriteDescriptor(
                                            cccd,
                                            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                                        )
                                    )
                                }
                                val initCmd = profile.initCommand ?: byteArrayOf(ANDROID_ACCESSORY_INIT_COMMAND)
                                queue.enqueue(
                                    BleCommand.WriteCharacteristic(
                                        writeChar, initCmd,
                                        BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                                    )
                                )
                                // Keep the connection open for the rest of the accessory protocol
                                // (configure-and-start, stop) — see sendToPeer.
                                queue.let { accessoryConnections[peerId] = AccessoryConnection(gatt, writeChar, it) }
                                Log.d(TAG, "GATT client: sent accessory init to $peerId")
                            } else {
                                Log.e(TAG, "GATT client: accessory characteristics not found on $peerId")
                                gatt.close()
                            }
                        }
                    }
                }

                @RequiresPermission(BLUETOOTH_CONNECT)
                @Suppress("DEPRECATION")
                override fun onCharacteristicRead(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    status: Int
                ) {
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        Log.e(TAG, "GATT client: read failed for $peerId")
                        gatt.close()
                        return
                    }
                    val readUuid = profile?.readFromUuid?.let { UUID.fromString(it.uppercase()) }
                    if (characteristic.uuid == readUuid) {
                        deliverRemoteConfig(peerId, characteristic.value)
                        Log.d(TAG, "sending config to remote")
                        // Step 2: write our config back to the peer.
                        val service = gatt.getService(UUID.fromString(profile!!.discoveryServiceUuid.uppercase()))
                        val writeChar = service?.getCharacteristic(UUID.fromString(profile.writeToUuid.uppercase()))
                        if (writeChar != null) {
                            queue?.enqueue(
                                BleCommand.WriteCharacteristic(
                                    writeChar, connectionConfig.toByteArray(),
                                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                                )
                            )
                        } else {
                            gatt.close()
                        }
                    }
                }

                // Accessory notify. Override BOTH signatures: API 33+ dispatches the 3-arg form and
                // does NOT fall back to the deprecated 2-arg, while older devices call the 2-arg.
                @RequiresPermission(BLUETOOTH_CONNECT)
                override fun onCharacteristicChanged(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    value: ByteArray
                ) {
                    handleAccessoryNotify(gatt, value)
                }

                @RequiresPermission(BLUETOOTH_CONNECT)
                @Suppress("DEPRECATION")
                override fun onCharacteristicChanged(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic
                ) {
                    handleAccessoryNotify(gatt, characteristic.value ?: return)
                }

                @RequiresPermission(BLUETOOTH_CONNECT)
                private fun handleAccessoryNotify(gatt: BluetoothGatt, value: ByteArray) {
                    // First byte is the NI message id, the rest is the payload.
                    if (value.isEmpty()) return
                    Log.d(TAG, "notify received ${value.size} bytes")
                    when (value[0]) {
                        NI_ACCESSORY_CONFIG_DATA -> {
                            // Opaque accessory config — deliver raw; the UWB layer builds the session
                            // and replies (via sendToPeer) with configure-and-start. Stay connected.
                            Log.d(TAG, "GATT client: accessory sent config, ${value.toHexString()}")
                            deliverAccessoryConfig(peerId, value.copyOfRange(1, value.size))
                        }
                        NI_ACCESSORY_DID_START -> Log.d(TAG, "GATT client: accessory did start")
                        NI_ACCESSORY_DID_STOP -> {
                            if (retainedLinks.remove(peerId)) {
                                // Stopped only for a session suspension; the resume needs this link.
                                Log.d(TAG, "GATT client: accessory did stop (link retained)")
                            } else {
                                Log.d(TAG, "GATT client: accessory did stop")
                                accessoryConnections.remove(peerId)
                                gatt.disconnect()
                                gatt.close()
                            }
                        }
                        else -> Log.d(TAG, "GATT client: unexpected accessory response ${value[0]}")
                    }
                }

                @RequiresPermission(BLUETOOTH_CONNECT)
                override fun onDescriptorWrite(
                    gatt: BluetoothGatt,
                    descriptor: BluetoothGattDescriptor,
                    status: Int
                ) {
                    queue?.operationComplete()
                }

                @RequiresPermission(BLUETOOTH_CONNECT)
                override fun onCharacteristicWrite(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    status: Int
                ) {
                    queue?.operationComplete()
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        Log.d(TAG, "GATT client: wrote to $peerId")
                    } else {
                        Log.e(TAG, "GATT client: write failed for $peerId, status=$status")
                    }
                    // For phone-to-phone, the exchange ends once we've written our config back.
                    if (profile?.exchange == ExchangeProtocol.ReadWrite) {
                        gatt.disconnect()
                        gatt.close()
                    }
                }
            })
            // connectGatt returns null when the device cannot be reached at all. Keeping the handle is
            // what lets forgetDevice close an abandoned exchange, and a null would throw on insertion.
            if (client == null) {
                Log.e(TAG, "GATT client: connectGatt gave no client for $peerId")
            } else {
                pendingGatts[peerId] = client
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error connecting GATT to $peerId: ${e.message}")
        }
    }

    @RequiresPermission(BLUETOOTH_CONNECT)
    actual fun sendToPeer(peerId: String, data: ByteArray) {
        val conn = accessoryConnections[peerId]
        if (conn == null) {
            Log.d(TAG, "sendToPeer: no open accessory connection for $peerId")
            return
        }
        conn.queue.enqueue(
            BleCommand.WriteCharacteristic(
                conn.writeChar, data,
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            )
        )
        Log.d(TAG, "sendToPeer: wrote ${data.size} bytes to $peerId")
    }

    actual fun retainAccessoryLink(peerId: String) {
        retainedLinks.add(peerId)
    }

    @RequiresPermission(BLUETOOTH_CONNECT)
    actual fun forgetDevice(peerId: String) {
        discoveredDevices.remove(peerId)
        retainedLinks.remove(peerId)
        val accessory = accessoryConnections.remove(peerId)
        accessory?.let {
            it.gatt.disconnect()
            it.gatt.close()
        }
        // An exchange still in flight has no entry above, and its client would otherwise stay open
        // for the life of the process while the peer is pushed back through discovery (#66).
        pendingGatts.remove(peerId)?.let { pending ->
            if (pending != accessory?.gatt) {
                pending.disconnect()
                pending.close()
            }
        }
        Log.d(TAG, "Forgot $peerId; it will be reported again on its next advertisement")
    }

    @RequiresPermission(BLUETOOTH_SCAN)
    actual fun cleanup() {
        scope.cancel()
        stopScanning()
        stopAdvertising()
        stopGattServer()
        if (hasConnectPermission()) {
            accessoryConnections.values.forEach { it.gatt.close() }
        }
        accessoryConnections.clear()
        if (hasConnectPermission()) {
            pendingGatts.values.forEach { it.close() }
        }
        pendingGatts.clear()
        retainedLinks.clear()
        discoveredDevices.clear()
        deviceDiscoveredCallback = null
        configExchangedCallback = null
        Log.d(TAG, "BLE cleanup completed")
    }
}
