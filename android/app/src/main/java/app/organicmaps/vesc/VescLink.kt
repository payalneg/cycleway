package app.organicmaps.vesc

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
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import app.organicmaps.sdk.util.log.Logger
import java.util.ArrayDeque

/**
 * GATT client for the ESP32-P4 head unit's navigator channel.
 *
 * The head unit advertises the Nordic UART service and puts its name in the
 * scan response (`SuperVESCDisplay`), so a scan filtered on the NUS UUID is
 * how it is found without a pairing screen. Everything GATT is serialized
 * through a single queue: Android allows one outstanding operation, and a
 * route is dozens of writes in a row.
 *
 * Nothing here knows about Organic Maps: it speaks bytes, reports state and
 * hands notifications to the [Listener].
 */
@SuppressLint("MissingPermission")
class VescLink(private val context: Context, private val listener: Listener) {
    interface Listener {
        fun onLinkState(state: State)
        fun onNavNotification(data: ByteArray)
    }

    enum class State {
        IDLE,
        SCANNING,
        CONNECTING,
        READY,
        DISCONNECTED,
    }

    private class Op(val name: String, val awaitCallback: Boolean, val run: () -> Boolean, val done: () -> Unit = {})

    private val main = Handler(Looper.getMainLooper())
    private val adapter: BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private val queue = ArrayDeque<Op>()
    private var busy = false
    private var generation = 0
    private var current: Op? = null

    private var gatt: BluetoothGatt? = null
    private var navCtrl: BluetoothGattCharacteristic? = null
    private var navData: BluetoothGattCharacteristic? = null

    private var closed = false
    private var scanning = false
    private var discovering = false
    private var reconnectAttempt = 0

    private var maxChunk = FALLBACK_CHUNK
    private var seqCounter = 0

    private var routeInFlight = false
    private var pendingAckSeq = -1
    private var pendingAckDone: ((Boolean) -> Unit)? = null
    private var queuedRoute: Pair<DoubleArray, (Boolean) -> Unit>? = null

    private var frameInFlight = false
    private var pendingFrameSeq = -1
    private var pendingFrameBytes = 0
    private var pendingFrameStartedAt = 0L
    private var pendingFrameDone: ((Boolean) -> Unit)? = null
    /** Adaptive BLE pacing: 0 = full burst, steps to 4096 -> 2048 -> 1024 on truncation/timeout. */
    private var frameAckEveryBytes = 0

    private var state = State.IDLE
        set(value) {
            if (field == value) {
                return
            }
            field = value
            Logger.i(TAG, "link state: $value")
            listener.onLinkState(value)
        }

    fun isReady(): Boolean = state == State.READY

    /** Connect to [savedAddress], or scan for a head unit when there is none. */
    fun start(savedAddress: String?) {
        closed = false
        val a = adapter
        if (a == null || !a.isEnabled) {
            Logger.w(TAG, "no usable Bluetooth adapter")
            state = State.IDLE
            return
        }
        if (!hasPermission()) {
            Logger.w(TAG, "BLUETOOTH_CONNECT is not granted")
            state = State.IDLE
            return
        }
        if (!savedAddress.isNullOrEmpty()) {
            // Known head unit: let the OS hold the connect request. It wakes
            // the phone when the unit advertises, so a parked or powered-off
            // head unit costs no radio wake-ups and the app sleeps.
            connectTo(a.getRemoteDevice(savedAddress), autoConnect = true)
        } else {
            scan()
        }
    }

    fun close() {
        closed = true
        main.removeCallbacksAndMessages(null)
        stopScan()
        val queued = queuedRoute
        queuedRoute = null
        queued?.second?.invoke(false)
        if (routeInFlight) {
            finishRoute(false)
        }
        if (frameInFlight) {
            finishFrame(false)
        }
        queue.clear()
        busy = false
        current = null
        generation++
        gatt?.let {
            it.disconnect()
            it.close()
        }
        gatt = null
        navCtrl = null
        navData = null
        routeInFlight = false
        pendingAckDone = null
        state = State.IDLE
    }

    // ---- outgoing frames ----

    /** A VIEW or GUIDE frame: small, frequent, dropped when the queue is deep. */
    fun sendNavCtrl(bytes: ByteArray) {
        if (state != State.READY || queue.size > MAX_BACKLOG) {
            return
        }
        writeCtrl(bytes)
    }

    /**
     * Replace the route line on the head unit: ROUTE_BEGIN, the point pairs,
     * ROUTE_END, then wait for the acknowledgement. An empty array clears it.
     * One route at a time: a request that arrives while one is on the wire
     * replaces the queued one and starts as soon as the link is free.
     */
    fun sendRoute(points: DoubleArray, onDone: (Boolean) -> Unit = {}) {
        if (state != State.READY) {
            onDone(false)
            return
        }
        val count = points.size / 2
        if (count > VescProtocol.ROUTE_MAX_POINTS) {
            onDone(false)
            return
        }
        if (routeInFlight || frameInFlight) {
            queuedRoute = points to onDone
            return
        }
        startRoute(points, onDone)
    }

    private fun startRoute(points: DoubleArray, onDone: (Boolean) -> Unit) {
        val count = points.size / 2
        routeInFlight = true
        val seq = (++seqCounter) and 0xFFFF
        pendingAckSeq = seq
        pendingAckDone = onDone
        writeCtrl(VescProtocol.routeBegin(count, seq))
        if (count > 0) {
            val body = VescProtocol.routePoints(points)
            var offset = 0
            var unacked = 0
            while (offset < body.size) {
                val len = minOf(maxChunk, body.size - offset)
                val acked = unacked + len >= ACK_EVERY_BYTES
                writeData(body.copyOfRange(offset, offset + len), withResponse = acked)
                unacked = if (acked) 0 else unacked + len
                offset += len
            }
            writeCtrl(VescProtocol.routeEnd(seq))
        }
        main.postDelayed(routeTimeout, ROUTE_TIMEOUT_MS)
    }

    private val routeTimeout = Runnable {
        if (routeInFlight) {
            Logger.w(TAG, "route acknowledgement timed out")
            finishRoute(false)
        }
    }

    private fun finishRoute(ok: Boolean) {
        routeInFlight = false
        main.removeCallbacks(routeTimeout)
        val done = pendingAckDone
        pendingAckDone = null
        pendingAckSeq = -1
        done?.invoke(ok)
        val queued = queuedRoute
        queuedRoute = null
        if (queued != null && state == State.READY) {
            startRoute(queued.first, queued.second)
        }
    }

    fun isTransferBusy(): Boolean = routeInFlight || frameInFlight

    fun sendFound(hits: List<VescProtocol.SearchHit>, attemptsLeft: Int = 20) {
        if (state != State.READY) {
            return
        }
        if (routeInFlight || frameInFlight) {
            if (attemptsLeft > 0) {
                main.postDelayed({ sendFound(hits, attemptsLeft - 1) }, 150L)
            }
            return
        }
        val list = hits.take(6)
        val seq = (++seqCounter) and 0xFFFF
        if (list.isEmpty()) {
            writeCtrl(VescProtocol.foundBegin(0, 0, seq))
            return
        }
        val body = VescProtocol.foundBody(list)
        routeInFlight = true
        pendingAckSeq = seq
        pendingAckDone = null
        writeCtrl(VescProtocol.foundBegin(list.size, body.size, seq))
        var offset = 0
        var unacked = 0
        while (offset < body.size) {
            val len = minOf(maxChunk, body.size - offset)
            val acked = unacked + len >= ACK_EVERY_BYTES
            writeData(body.copyOfRange(offset, offset + len), withResponse = acked)
            unacked = if (acked) 0 else unacked + len
            offset += len
        }
        writeCtrl(VescProtocol.foundEnd(seq))
        main.postDelayed(routeTimeout, ROUTE_TIMEOUT_MS)
    }

    /**
     * Send one JPEG map picture: FRAME_BEGIN, DATA chunks, FRAME_END, then wait
     * for FRAME_ACK. One frame in flight; returns immediately with false if the
     * link is busy or not ready.
     */
    fun sendFrame(w: Int, h: Int, jpeg: ByteArray, onDone: (Boolean) -> Unit = {}) {
        if (state != State.READY || routeInFlight || frameInFlight ||
            jpeg.isEmpty() || jpeg.size > VescProtocol.MAX_ROUTE_BYTES
        ) {
            onDone(false)
            return
        }
        frameInFlight = true
        val seq = (++seqCounter) and 0xFFFF
        pendingFrameSeq = seq
        pendingFrameBytes = jpeg.size
        pendingFrameStartedAt = android.os.SystemClock.elapsedRealtime()
        pendingFrameDone = onDone
        writeCtrl(VescProtocol.frameBegin(w, h, jpeg.size, seq))
        val ackEvery = frameAckEveryBytes
        var offset = 0
        var unacked = 0
        while (offset < jpeg.size) {
            val len = minOf(maxChunk, jpeg.size - offset)
            val acked = ackEvery > 0 && unacked + len >= ackEvery
            writeData(jpeg.copyOfRange(offset, offset + len), withResponse = acked)
            unacked = if (acked) 0 else unacked + len
            offset += len
        }
        writeCtrl(VescProtocol.frameEnd(seq))
        main.postDelayed(frameTimeout, FRAME_TIMEOUT_MS)
    }

    /** Send one NVT1 vector (or PNG) tile over BLE to the head unit's PSRAM tile cache. */
    fun sendTile(fmt: Int, z: Int, x: Int, y: Int, payload: ByteArray, onDone: (Boolean) -> Unit = {}) {
        if (state != State.READY || routeInFlight || frameInFlight ||
            payload.isEmpty() || payload.size > VescProtocol.MAX_ROUTE_BYTES
        ) {
            onDone(false)
            return
        }
        frameInFlight = true
        val seq = (++seqCounter) and 0xFFFF
        pendingFrameSeq = seq
        pendingFrameBytes = payload.size
        pendingFrameStartedAt = android.os.SystemClock.elapsedRealtime()
        pendingFrameDone = onDone
        writeCtrl(VescProtocol.tileBegin(fmt, z, x, y, payload.size, seq))
        val ackEvery = frameAckEveryBytes
        var offset = 0
        var unacked = 0
        while (offset < payload.size) {
            val len = minOf(maxChunk, payload.size - offset)
            val acked = ackEvery > 0 && unacked + len >= ackEvery
            writeData(payload.copyOfRange(offset, offset + len), withResponse = acked)
            unacked = if (acked) 0 else unacked + len
            offset += len
        }
        writeCtrl(VescProtocol.tileEnd(seq))
        main.postDelayed(frameTimeout, FRAME_TIMEOUT_MS)
    }

    /** Send one 3x3 JPEG tile patch into the head unit's 400x240 canvas. */
    fun sendPatch(x: Int, y: Int, w: Int, h: Int, jpeg: ByteArray, onDone: (Boolean) -> Unit = {}) {
        if (state != State.READY || routeInFlight || frameInFlight ||
            jpeg.isEmpty() || jpeg.size > VescProtocol.MAX_ROUTE_BYTES
        ) {
            onDone(false)
            return
        }
        frameInFlight = true
        val seq = (++seqCounter) and 0xFFFF
        pendingFrameSeq = seq
        pendingFrameBytes = jpeg.size
        pendingFrameStartedAt = android.os.SystemClock.elapsedRealtime()
        pendingFrameDone = onDone
        writeCtrl(VescProtocol.patchBegin(x, y, w, h, jpeg.size, seq))
        var offset = 0
        var unacked = 0
        while (offset < jpeg.size) {
            val len = minOf(maxChunk, jpeg.size - offset)
            val acked = unacked + len >= ACK_EVERY_BYTES
            writeData(jpeg.copyOfRange(offset, offset + len), withResponse = acked)
            unacked = if (acked) 0 else unacked + len
            offset += len
        }
        writeCtrl(VescProtocol.patchEnd(seq))
        main.postDelayed(frameTimeout, FRAME_TIMEOUT_MS)
    }

    /** Send one H.264 Annex-B access unit (SPS+PPS+IDR or P-frame) over burst BLE. */
    fun sendH264(w: Int, h: Int, nal: ByteArray, onDone: (Boolean) -> Unit = {}) {
        if (state != State.READY || routeInFlight || frameInFlight ||
            nal.isEmpty() || nal.size > VescProtocol.MAX_ROUTE_BYTES
        ) {
            onDone(false)
            return
        }
        frameInFlight = true
        val seq = (++seqCounter) and 0xFFFF
        pendingFrameSeq = seq
        pendingFrameBytes = nal.size
        pendingFrameStartedAt = android.os.SystemClock.elapsedRealtime()
        pendingFrameDone = onDone
        writeCtrl(VescProtocol.h264Begin(w, h, nal.size, seq))
        var offset = 0
        while (offset < nal.size) {
            val len = minOf(maxChunk, nal.size - offset)
            writeData(nal.copyOfRange(offset, offset + len), withResponse = false)
            offset += len
        }
        writeCtrl(VescProtocol.h264End(seq))
        main.postDelayed(frameTimeout, FRAME_TIMEOUT_MS)
    }

    private val frameTimeout = Runnable {
        if (frameInFlight) {
            Logger.w(TAG, "frame acknowledgement timed out")
            stepDownFrameBurst()
            finishFrame(false)
        }
    }

    private fun stepDownFrameBurst() {
        val next = when (frameAckEveryBytes) {
            0 -> 4096
            4096 -> 2048
            else -> 1024
        }
        if (next != frameAckEveryBytes) {
            frameAckEveryBytes = next
            Logger.i(TAG, "stepping down BLE frame burst -> ack every ${next}B")
        }
    }

    private fun finishFrame(ok: Boolean) {
        frameInFlight = false
        main.removeCallbacks(frameTimeout)
        val done = pendingFrameDone
        pendingFrameDone = null
        pendingFrameSeq = -1
        done?.invoke(ok)
        val queued = queuedRoute
        if (queued != null && !routeInFlight && state == State.READY) {
            queuedRoute = null
            startRoute(queued.first, queued.second)
        }
    }

    // ---- connection ----

    private fun connectTo(device: BluetoothDevice, autoConnect: Boolean = false) {
        stopScan()
        main.removeCallbacks(reconnect)
        main.removeCallbacks(connectTimeout)
        state = State.CONNECTING
        Logger.i(TAG, "connecting to ${device.address} (auto=$autoConnect)")
        val g = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                device.connectGatt(context, autoConnect, callback, BluetoothDevice.TRANSPORT_LE)
            } else {
                device.connectGatt(context, autoConnect, callback)
            }
        } catch (e: Exception) {
            Logger.w(TAG, "connectGatt failed", e)
            null
        }
        gatt = g
        if (g == null) {
            scheduleReconnect()
            return
        }
        // An OS-level autoConnect waits for the head unit indefinitely, which
        // is what lets the phone sleep instead of probing every 30 s. The
        // short timeout only belongs to an on-demand connect.
        if (!autoConnect) {
            main.postDelayed(connectTimeout, CONNECT_TIMEOUT_MS)
        }
    }

    private val connectTimeout = Runnable {
        if (state != State.READY) {
            Logger.w(TAG, "connect timed out")
            dropLink()
            scheduleReconnect()
        }
    }

    private fun dropLink() {
        main.removeCallbacks(connectTimeout)
        val queued = queuedRoute
        queuedRoute = null
        queued?.second?.invoke(false)
        if (routeInFlight) {
            finishRoute(false)
        }
        if (frameInFlight) {
            finishFrame(false)
        }
        queue.clear()
        busy = false
        current = null
        generation++
        discovering = false
        navCtrl = null
        navData = null
        gatt?.let {
            try {
                it.disconnect()
            } catch (_: Exception) {
            }
            try {
                it.close()
            } catch (_: Exception) {
            }
        }
        gatt = null
        state = State.DISCONNECTED
    }

    private val reconnect = Runnable {
        if (closed) {
            return@Runnable
        }
        val saved = VescSettings.get(context).deviceAddress
        if (saved.isNullOrEmpty()) {
            scan()
        } else {
            start(saved)
        }
    }

    private fun scheduleReconnect() {
        if (closed) {
            return
        }
        val delay = minOf(30_000L, 2_000L shl minOf(reconnectAttempt, 4))
        reconnectAttempt++
        Logger.i(TAG, "reconnect in ${delay}ms")
        main.removeCallbacks(reconnect)
        main.postDelayed(reconnect, delay)
    }

    // ---- scan ----

    private fun scan() {
        val a = adapter ?: return
        if (scanning) {
            return
        }
        val scanner = a.bluetoothLeScanner
        if (scanner == null) {
            Logger.w(TAG, "no BLE scanner")
            scheduleReconnect()
            return
        }
        scanning = true
        state = State.SCANNING
        val filters = listOf(
            ScanFilter.Builder().setServiceUuid(ParcelUuid(VescUuids.NUS_SERVICE)).build(),
        )
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
            .build()
        try {
            scanner.startScan(filters, settings, scanCallback)
            main.postDelayed(scanTimeout, SCAN_TIMEOUT_MS)
        } catch (e: Exception) {
            Logger.w(TAG, "startScan failed", e)
            scanning = false
            state = State.IDLE
            scheduleReconnect()
        }
    }

    private fun stopScan() {
        if (!scanning) {
            return
        }
        scanning = false
        main.removeCallbacks(scanTimeout)
        try {
            adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Exception) {
        }
    }

    private val scanTimeout = Runnable {
        if (scanning) {
            Logger.w(TAG, "scan timed out")
            stopScan()
            scheduleReconnect()
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            // The scanner keeps delivering the same advertisement until
            // stopScan() lands; connecting once is enough.
            if (state != State.SCANNING) {
                return
            }
            val name = result.scanRecord?.deviceName ?: result.device.name
            Logger.d(TAG, "scan hit ${result.device.address} name=$name")
            if (name != VescUuids.DEVICE_NAME) {
                return
            }
            stopScan()
            VescSettings.get(context).rememberDevice(result.device.address, name)
            connectTo(result.device)
        }

        override fun onScanFailed(errorCode: Int) {
            Logger.w(TAG, "scan failed: $errorCode")
            scanning = false
            state = State.IDLE
            scheduleReconnect()
        }
    }

    // ---- GATT plumbing ----

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            main.post {
                if (g !== gatt) {
                    return@post
                }
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    main.removeCallbacks(connectTimeout)
                    reconnectAttempt = 0
                    if (!g.requestMtu(MTU)) {
                        discover(g)
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    Logger.i(TAG, "disconnected (status $status)")
                    dropLink()
                    scheduleReconnect()
                } else if (status != BluetoothGatt.GATT_SUCCESS) {
                    Logger.w(TAG, "connect error status $status")
                    dropLink()
                    scheduleReconnect()
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            main.post {
                if (g !== gatt) {
                    return@post
                }
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    maxChunk = minOf(mtu - 3, VescProtocol.MAX_DATA_WRITE).coerceAtLeast(FALLBACK_CHUNK)
                }
                Logger.i(TAG, "mtu=$mtu chunk=$maxChunk")
                discover(g)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            main.post {
                if (g !== gatt) {
                    return@post
                }
                discovering = false
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    Logger.w(TAG, "service discovery failed: $status")
                    failLink()
                    return@post
                }
                onServices(g)
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
            main.post {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    Logger.w(TAG, "write ${ch.uuid} failed: $status")
                }
                completeOp(status == BluetoothGatt.GATT_SUCCESS)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            main.post {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    Logger.w(TAG, "descriptor ${d.uuid} write failed: $status")
                }
                completeOp(status == BluetoothGatt.GATT_SUCCESS)
            }
        }

        @Deprecated("Deprecated in API 33; kept for the pre-13 callback path")
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            onNotification(ch, ch.value ?: ByteArray(0))
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
            onNotification(ch, value)
        }
    }

    private fun discover(g: BluetoothGatt) {
        if (discovering) {
            return
        }
        discovering = true
        if (!g.discoverServices()) {
            Logger.w(TAG, "discoverServices refused")
            discovering = false
            failLink()
        }
    }

    private fun onServices(g: BluetoothGatt) {
        val service = g.getService(VescUuids.SERVICE)
        if (service == null) {
            Logger.w(TAG, "NotifBridge service not found")
            failLink()
            return
        }
        navCtrl = service.getCharacteristic(VescUuids.NAV_CTRL)
        navData = service.getCharacteristic(VescUuids.NAV_DATA)
        val ctrl = navCtrl
        if (ctrl == null || navData == null) {
            Logger.w(TAG, "firmware has no navigator channel")
            failLink()
            return
        }
        g.setCharacteristicNotification(ctrl, true)
        subscribe(ctrl) {
            try {
                g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    g.setPreferredPhy(
                        BluetoothDevice.PHY_LE_2M_MASK,
                        BluetoothDevice.PHY_LE_2M_MASK,
                        BluetoothDevice.PHY_OPTION_NO_PREFERRED,
                    )
                }
            } catch (_: Exception) {
            }
            state = State.READY
            // Greet right away so the head unit tells us its screen state and
            // the largest DATA write it takes before anything else is sent.
            writeCtrl(VescProtocol.hello())
        }
    }

    private fun subscribe(ch: BluetoothGattCharacteristic, then: () -> Unit) {
        enqueue(
            name = "subscribe ${ch.uuid}",
            awaitCallback = true,
            run = { writeCccd(ch, true) },
            done = then,
        )
    }

    private fun failLink() {
        dropLink()
        scheduleReconnect()
    }

    // ---- one-operation-at-a-time queue ----

    private fun enqueue(name: String, awaitCallback: Boolean, run: () -> Boolean, done: () -> Unit = {}) {
        queue.add(Op(name, awaitCallback, run, done))
        pump()
    }

    private fun pump() {
        if (busy || closed) {
            return
        }
        val op = queue.pollFirst() ?: return
        busy = true
        current = op
        val gen = ++generation
        main.postDelayed({
            if (gen == generation && busy) {
                Logger.w(TAG, "gatt operation timed out: ${op.name}")
                completeOp(false)
            }
        }, OP_TIMEOUT_MS)
        val started = try {
            op.run()
        } catch (e: Exception) {
            Logger.w(TAG, "gatt operation failed: ${op.name}", e)
            false
        }
        if (!started || !op.awaitCallback) {
            completeOp(started)
        }
    }

    private fun completeOp(success: Boolean) {
        if (!busy) {
            return
        }
        busy = false
        generation++
        val op = current
        current = null
        if (success) {
            op?.done?.invoke()
        }
        pump()
    }

    private fun writeCtrl(bytes: ByteArray) {
        val c = navCtrl ?: return
        enqueue("nav-ctrl ${bytes[0]}", true, { writeChar(c, bytes, true) })
    }

    private fun writeData(bytes: ByteArray, withResponse: Boolean) {
        val c = navData ?: return
        val canAck = (c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0
        val useAck = withResponse && canAck
        // Android's BluetoothGatt still invokes onCharacteristicWrite for
        // WRITE_TYPE_NO_RESPONSE and rejects overlapping writes until it fires.
        enqueue("nav-data ${bytes.size}", true, { writeChar(c, bytes, useAck) })
    }

    private fun writeChar(ch: BluetoothGattCharacteristic, bytes: ByteArray, withResponse: Boolean): Boolean {
        val g = gatt ?: return false
        val type = if (withResponse) {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(ch, bytes, type) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            run {
                ch.writeType = type
                ch.value = bytes
                g.writeCharacteristic(ch)
            }
        }
    }

    private fun writeCccd(ch: BluetoothGattCharacteristic, enable: Boolean): Boolean {
        val g = gatt ?: return false
        val descriptor = ch.getDescriptor(VescUuids.CCCD) ?: return false
        val value = if (enable) {
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        } else {
            BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            run {
                descriptor.value = value
                g.writeDescriptor(descriptor)
            }
        }
    }

    // ---- notifications from the head unit ----

    /** Called by the GATT callback when NAV-CTRL notifies. */
    private fun onNotification(ch: BluetoothGattCharacteristic, value: ByteArray) {
        if (ch.uuid != VescUuids.NAV_CTRL || value.isEmpty()) {
            return
        }
        main.post {
            val seqAck = VescProtocol.parseAck(value)
            if (seqAck != null) {
                if (routeInFlight && seqAck.seq == pendingAckSeq) {
                    finishRoute(seqAck.result == VescProtocol.ACK_OK)
                    return@post
                }
                if (frameInFlight && seqAck.seq == pendingFrameSeq) {
                    val elapsed = android.os.SystemClock.elapsedRealtime() - pendingFrameStartedAt
                    val kind = if (seqAck.tile) "tile" else "frame"
                    Logger.i(
                        TAG,
                        "$kind #${seqAck.seq}: ${pendingFrameBytes}B in ${elapsed}ms " +
                            "(head=${seqAck.ms}ms, res=${seqAck.result})",
                    )
                    if (seqAck.result == VescProtocol.ACK_TRUNCATED) {
                        stepDownFrameBurst()
                    }
                    finishFrame(seqAck.result == VescProtocol.ACK_OK)
                    return@post
                }
            }
            listener.onNavNotification(value)
        }
    }

    private fun hasPermission(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        ContextCompat.checkSelfPermission(context, android.Manifest.permission.BLUETOOTH_CONNECT) ==
        PackageManager.PERMISSION_GRANTED

    companion object {
        private const val TAG = "VescLink"
        private const val MTU = 512
        private const val FALLBACK_CHUNK = 244

        /** One acknowledged DATA write every this many bytes bounds the backlog. */
        private const val ACK_EVERY_BYTES = 2048
        private const val MAX_BACKLOG = 24

        private const val OP_TIMEOUT_MS = 3_000L
        private const val CONNECT_TIMEOUT_MS = 20_000L
        private const val SCAN_TIMEOUT_MS = 20_000L
        private const val ROUTE_TIMEOUT_MS = 8_000L
        private const val FRAME_TIMEOUT_MS = 4_000L
    }
}
