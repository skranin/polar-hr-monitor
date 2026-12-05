package dev.hrmonitor

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.UUID

/**
 * Finds a Polar sensor, connects to it and streams:
 *  - heart rate + RR intervals (standard BLE Heart Rate Service), always;
 *  - ECG and accelerometer (Polar PMD service), when requested with [setStreams];
 *  - battery level (standard Battery Service), polled.
 * It also gives access to the sensor's file transfer service ([psftp]), used to back up
 * a recording in the sensor's own memory (see [StrapBackup]).
 * Reconnects automatically if the connection drops.
 *
 * All Bluetooth state is handled on the main thread. Android allows one GATT
 * operation at a time, so operations go through a queue.
 */
@SuppressLint("MissingPermission") // checked in hasPermissions() before any call
object HeartRateMonitor {
    enum class Status { NoPermission, BluetoothOff, Scanning, Connecting, Connected }

    private const val TAG = "HeartRateMonitor"
    private val HR_SERVICE = uuid16(0x180D)
    private val HR_MEASUREMENT = uuid16(0x2A37)
    private val BATTERY_SERVICE = uuid16(0x180F)
    private val BATTERY_LEVEL = uuid16(0x2A19)
    private val CCCD = uuid16(0x2902)
    private val PMD_SERVICE = UUID.fromString("fb005c80-02e7-f387-1cad-8acd2d8df0c8")
    private val PMD_CONTROL = UUID.fromString("fb005c81-02e7-f387-1cad-8acd2d8df0c8")
    private val PMD_DATA = UUID.fromString("fb005c82-02e7-f387-1cad-8acd2d8df0c8")
    private val PSFTP_SERVICE = uuid16(0xFEEE)
    private val PSFTP_MTU = UUID.fromString("fb005c51-02e7-f387-1cad-8acd2d8df0c8")
    private val PSFTP_D2H = UUID.fromString("fb005c52-02e7-f387-1cad-8acd2d8df0c8")

    private const val SCAN_WINDOW_MS = 30_000L
    private const val OP_TIMEOUT_MS = 5_000L
    private const val BATTERY_POLL_MS = 5 * 60_000L

    // ---- Public state ----

    private val _status = MutableStateFlow(Status.Scanning)
    val status = _status.asStateFlow()

    private val _deviceName = MutableStateFlow<String?>(null)
    val deviceName = _deviceName.asStateFlow()

    /** Most recent reading, null when not connected. */
    private val _latest = MutableStateFlow<HrSample?>(null)
    val latest = _latest.asStateFlow()

    /** Battery level in percent, null when unknown. */
    private val _battery = MutableStateFlow<Int?>(null)
    val battery = _battery.asStateFlow()

    /** Whether the connected sensor offers ECG/accelerometer streams (null = not known yet). */
    private val _pmdAvailable = MutableStateFlow<Boolean?>(null)
    val pmdAvailable = _pmdAvailable.asStateFlow()

    /** Last error reported by the sensor when starting a stream. */
    private val _streamError = MutableStateFlow<String?>(null)
    val streamError = _streamError.asStateFlow()

    /** True when the sensor's file transfer service is ready for [psftp]. */
    private val _psftpReady = MutableStateFlow(false)
    val psftpReady = _psftpReady.asStateFlow()

    private val _samples = MutableSharedFlow<HrSample>(extraBufferCapacity = 256)
    val samples = _samples.asSharedFlow()

    private val _ecg = MutableSharedFlow<PmdParser.EcgFrame>(extraBufferCapacity = 256)
    val ecg = _ecg.asSharedFlow()

    private val _acc = MutableSharedFlow<PmdParser.AccFrame>(extraBufferCapacity = 256)
    val acc = _acc.asSharedFlow()

    // ---- Internal state (main thread only) ----

    private lateinit var app: Context
    private val main = Handler(Looper.getMainLooper())
    private var active = false
    private var receiverRegistered = false
    private var scanning = false
    private var gatt: BluetoothGatt? = null
    private var device: BluetoothDevice? = null
    private var everConnected = false
    private var mtu = 23
    private val psftpFrames = Channel<ByteArray>(Channel.UNLIMITED)
    private val psftpLock = Mutex()

    private val ops = ArrayDeque<(BluetoothGatt) -> Boolean>()
    private var opBusy = false

    private var wantEcg = false
    // Motion data is always streamed while connected: it drives the live breathing rate.
    private var wantAcc = true
    private var pmdReady = false
    private val runningStreams = mutableSetOf<Int>()
    private val pendingStarts = mutableSetOf<Int>()

    private val adapter: BluetoothAdapter?
        get() = app.getSystemService(BluetoothManager::class.java)?.adapter

    val requiredPermissions = arrayOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_CONNECT,
    )

    fun hasPermissions(ctx: Context) = requiredPermissions.all {
        ctx.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }

    /** Start (or resume) searching for and talking to the sensor. Safe to call repeatedly. */
    fun start(ctx: Context) {
        app = ctx.applicationContext
        if (!receiverRegistered) {
            app.registerReceiver(
                bluetoothStateReceiver,
                IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                Context.RECEIVER_NOT_EXPORTED,
            )
            receiverRegistered = true
        }
        active = true
        main.post { connectOrScan() }
    }

    /** Disconnect and stop scanning, freeing the sensor for other apps. */
    fun stop() {
        active = false
        main.post { teardown() }
    }

    /** Request which PMD streams should run. Re-applied automatically after a reconnect. */
    fun setStreams(ecg: Boolean, acc: Boolean) {
        main.post {
            wantEcg = ecg
            wantAcc = acc
            _streamError.value = null
            reconcileStreams()
        }
    }

    // ---- Scanning and connecting ----

    private val retry = Runnable { connectOrScan() }

    private fun scheduleRetry(delayMs: Long) {
        main.removeCallbacks(retry)
        main.postDelayed(retry, delayMs)
    }

    private fun connectOrScan() {
        if (!active) return
        if (!hasPermissions(app)) {
            _status.value = Status.NoPermission
            return
        }
        val a = adapter
        if (a == null || !a.isEnabled) {
            _status.value = Status.BluetoothOff
            return
        }
        if (gatt != null || scanning) return

        val known = device
        if (known != null) {
            // Known sensor: let Android reconnect whenever it comes back in range.
            connect(known, autoConnect = true)
        } else {
            startScan()
        }
    }

    private fun startScan() {
        val scanner = adapter?.bluetoothLeScanner ?: return
        _status.value = Status.Scanning
        scanning = true
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(null, settings, scanCallback)
        // Android throttles very long scans, so restart the scan periodically.
        main.postDelayed(scanTimeout, SCAN_WINDOW_MS)
    }

    private val scanTimeout = Runnable {
        if (scanning) {
            stopScan()
            scheduleRetry(2_000)
        }
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        main.removeCallbacks(scanTimeout)
        try {
            adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (e: Exception) {
            Log.w(TAG, "stopScan failed", e)
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val name = result.scanRecord?.deviceName ?: result.device.name ?: return
            if (!name.startsWith("Polar")) return
            main.post {
                if (!scanning) return@post
                stopScan()
                device = result.device
                everConnected = false
                _deviceName.value = name
                connect(result.device, autoConnect = false)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            Log.w(TAG, "Scan failed: $errorCode")
            main.post {
                scanning = false
                main.removeCallbacks(scanTimeout)
                scheduleRetry(5_000)
            }
        }
    }

    private fun connect(d: BluetoothDevice, autoConnect: Boolean) {
        _status.value = Status.Connecting
        if (_deviceName.value == null) _deviceName.value = d.name
        gatt = d.connectGatt(app, autoConnect, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    private fun closeGatt() {
        gatt?.let {
            it.disconnect()
            it.close()
        }
        gatt = null
        _latest.value = null
        _battery.value = null
        ops.clear()
        opBusy = false
        main.removeCallbacks(opTimeout)
        main.removeCallbacks(batteryPoll)
        pmdReady = false
        runningStreams.clear()
        pendingStarts.clear()
        _psftpReady.value = false
        mtu = 23
    }

    private fun teardown() {
        main.removeCallbacks(retry)
        stopScan()
        closeGatt()
    }

    // ---- GATT operation queue ----

    private fun enqueue(op: (BluetoothGatt) -> Boolean) {
        ops.addLast(op)
        runNextOp()
    }

    private fun runNextOp() {
        if (opBusy) return
        val g = gatt ?: return ops.clear()
        while (ops.isNotEmpty()) {
            val op = ops.removeFirst()
            val started = try {
                op(g)
            } catch (e: Exception) {
                Log.w(TAG, "GATT op failed", e)
                false
            }
            if (started) {
                opBusy = true
                main.postDelayed(opTimeout, OP_TIMEOUT_MS)
                return
            }
        }
    }

    private fun opDone() {
        main.removeCallbacks(opTimeout)
        opBusy = false
        runNextOp()
    }

    private val opTimeout = Runnable {
        Log.w(TAG, "GATT op timed out")
        opBusy = false
        runNextOp()
    }

    private fun enableNotifications(service: UUID, characteristic: UUID) = enqueue { g ->
        val ch = g.getService(service)?.getCharacteristic(characteristic) ?: return@enqueue false
        val cccd = ch.getDescriptor(CCCD) ?: return@enqueue false
        g.setCharacteristicNotification(ch, true)
        val value = if ((ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0)
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        else
            BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        g.writeDescriptor(cccd, value) == BluetoothStatusCodes.SUCCESS
    }

    private fun readBattery() = enqueue { g ->
        val ch = g.getService(BATTERY_SERVICE)?.getCharacteristic(BATTERY_LEVEL) ?: return@enqueue false
        g.readCharacteristic(ch)
    }

    private val batteryPoll: Runnable = Runnable {
        if (gatt != null) {
            readBattery()
            main.postDelayed(batteryPoll, BATTERY_POLL_MS)
        }
    }

    private fun writePmd(cmd: ByteArray) = enqueue { g ->
        val ch = g.getService(PMD_SERVICE)?.getCharacteristic(PMD_CONTROL) ?: return@enqueue false
        g.writeCharacteristic(ch, cmd, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
            BluetoothStatusCodes.SUCCESS
    }

    /** Sends start/stop commands so the running PMD streams match what is wanted. */
    private fun reconcileStreams() {
        if (!pmdReady) return
        for ((type, want) in listOf(PmdParser.TYPE_ECG to wantEcg, PmdParser.TYPE_ACC to wantAcc)) {
            val on = type in runningStreams || type in pendingStarts
            if (want && !on) {
                pendingStarts += type
                writePmd(PmdParser.startCommand(type))
            } else if (!want && type in runningStreams) {
                runningStreams -= type
                writePmd(PmdParser.stopCommand(type))
            }
        }
    }

    private fun onPmdResponse(r: PmdParser.Response) {
        if (r.opCode != 0x02) return // only start responses matter
        pendingStarts -= r.type
        val name = if (r.type == PmdParser.TYPE_ECG) "ECG" else "Accelerometer"
        if (r.ok || r.alreadyRunning) {
            runningStreams += r.type
            Log.i(TAG, "$name stream started")
        } else {
            Log.w(TAG, "$name start failed: ${r.message}")
            _streamError.value = "$name: ${r.message}"
            // Don't retry automatically: clear the wish so we don't loop.
            if (r.type == PmdParser.TYPE_ECG) wantEcg = false else wantAcc = false
        }
        reconcileStreams() // e.g. stop a stream that was un-wanted while starting
    }

    // ---- File transfer (PS-FTP) ----

    /**
     * Sends one PS-FTP message (see [Psftp.query] / [Psftp.request]) and returns the reply.
     * One message at a time; fails if the sensor disconnects or doesn't answer.
     */
    suspend fun psftp(message: ByteArray, timeoutMs: Long = 30_000): ByteArray = psftpLock.withLock {
        if (!_psftpReady.value) throw IOException("Sensor file transfer not available")
        while (psftpFrames.tryReceive().isSuccess) { /* drop stale frames */ }
        withContext(Dispatchers.Main) {
            for (frame in Psftp.frames(message, mtu - 3)) enqueue { g ->
                val ch = g.getService(PSFTP_SERVICE)?.getCharacteristic(PSFTP_MTU) ?: return@enqueue false
                val type = if ((ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0)
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                g.writeCharacteristic(ch, frame, type) == BluetoothStatusCodes.SUCCESS
            }
        }
        val reader = Psftp.Reader()
        var waited = 0L
        while (true) {
            if (!_psftpReady.value) throw IOException("Sensor disconnected")
            val frame = withTimeoutOrNull(1_000) { psftpFrames.receive() }
            if (frame == null) {
                waited += 1_000
                if (waited >= timeoutMs) throw IOException("Sensor did not answer")
                continue
            }
            waited = 0
            reader.feed(frame)?.let { return@withLock it }
        }
        @Suppress("UNREACHABLE_CODE")
        throw IllegalStateException()
    }

    // ---- GATT callbacks (binder thread: hop to main) ----

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            main.post {
                if (g != gatt) {
                    g.close()
                    return@post
                }
                when (newState) {
                    BluetoothProfile.STATE_CONNECTED -> {
                        _status.value = Status.Connecting
                        // Large MTU so ECG frames (~230 bytes) fit in one notification.
                        enqueue { it.requestMtu(232) }
                        enqueue { it.discoverServices() }
                    }
                    BluetoothProfile.STATE_DISCONNECTED -> {
                        Log.i(TAG, "Disconnected (status $status)")
                        closeGatt()
                        // A sensor we never managed to use may be the wrong one: search again.
                        if (!everConnected) {
                            device = null
                            _deviceName.value = null
                        }
                        if (active) {
                            _status.value = if (device != null) Status.Connecting else Status.Scanning
                            scheduleRetry(1_000)
                        }
                    }
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            main.post {
                Log.i(TAG, "MTU $mtu")
                if (status == BluetoothGatt.GATT_SUCCESS) this@HeartRateMonitor.mtu = mtu
                opDone()
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            main.post {
                if (g != gatt) return@post
                opDone()
                if (g.getService(HR_SERVICE)?.getCharacteristic(HR_MEASUREMENT) == null) {
                    Log.w(TAG, "Heart rate service not found")
                    g.disconnect()
                    return@post
                }
                enableNotifications(HR_SERVICE, HR_MEASUREMENT)
                readBattery()
                main.removeCallbacks(batteryPoll)
                main.postDelayed(batteryPoll, BATTERY_POLL_MS)

                val hasPmd = g.getService(PMD_SERVICE)?.getCharacteristic(PMD_DATA) != null
                _pmdAvailable.value = hasPmd
                if (hasPmd) {
                    enableNotifications(PMD_SERVICE, PMD_CONTROL)
                    enableNotifications(PMD_SERVICE, PMD_DATA)
                }
                if (g.getService(PSFTP_SERVICE)?.getCharacteristic(PSFTP_MTU) != null) {
                    enableNotifications(PSFTP_SERVICE, PSFTP_MTU)
                    enableNotifications(PSFTP_SERVICE, PSFTP_D2H)
                }
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            main.post {
                if (g != gatt) return@post
                val ok = status == BluetoothGatt.GATT_SUCCESS
                when (d.characteristic.uuid) {
                    HR_MEASUREMENT -> if (ok) {
                        everConnected = true
                        _status.value = Status.Connected
                    }
                    PSFTP_D2H -> {
                        // Both PS-FTP notifications are on (MTU was enabled just before).
                        _psftpReady.value = ok
                        if (!ok) Log.w(TAG, "Enabling file transfer failed: $status")
                    }
                    PMD_DATA -> if (ok) {
                        pmdReady = true
                        reconcileStreams()
                    } else {
                        Log.w(TAG, "Enabling PMD data failed: $status")
                    }
                }
                opDone()
            }
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt,
            ch: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            main.post {
                if (ch.uuid == BATTERY_LEVEL && status == BluetoothGatt.GATT_SUCCESS && value.isNotEmpty()) {
                    _battery.value = value[0].toInt() and 0xFF
                }
                opDone()
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
            main.post {
                if (status != BluetoothGatt.GATT_SUCCESS) Log.w(TAG, "Write to ${ch.uuid} failed: $status")
                opDone()
            }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            ch: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            val now = System.currentTimeMillis()
            when (ch.uuid) {
                HR_MEASUREMENT -> {
                    val sample = HrParser.parse(value, now) ?: return
                    _latest.value = sample
                    _samples.tryEmit(sample)
                }
                PMD_DATA -> when (val frame = PmdParser.parseData(value, now)) {
                    is PmdParser.EcgFrame -> _ecg.tryEmit(frame)
                    is PmdParser.AccFrame -> _acc.tryEmit(frame)
                }
                PMD_CONTROL -> PmdParser.parseResponse(value)?.let { r -> main.post { onPmdResponse(r) } }
                PSFTP_MTU -> psftpFrames.trySend(value)
                BATTERY_LEVEL -> if (value.isNotEmpty()) _battery.value = value[0].toInt() and 0xFF
            }
        }
    }

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                BluetoothAdapter.STATE_ON -> main.post { connectOrScan() }
                BluetoothAdapter.STATE_OFF -> main.post {
                    teardown()
                    _status.value = Status.BluetoothOff
                }
            }
        }
    }

    private fun uuid16(v: Int): UUID = UUID.fromString(String.format("%08x-0000-1000-8000-00805f9b34fb", v))
}
