// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto.protocol.kove

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import dev.zanderp.opencfmoto.protocol.DashBleCompanion
import dev.zanderp.opencfmoto.protocol.ProtocolInputDecoder
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.UUID

/**
 * BLE GATT client companion for Kove / ThinkerRide dashboards.
 *
 * Orchestrates GATT MTU negotiation (`512` bytes), CCCD notification subscription on `0xFFE2`,
 * paced `WRITE_TYPE_NO_RESPONSE` packet transmission (`150 ms` cadence) on `0xFFE1`,
 * `send_pairresult` mirror/DVR activation, and `5 s` BLE keep-alives.
 */
@SuppressLint("MissingPermission")
class KoveBleManager(
    private val context: Context,
    private val inputDecoder: ProtocolInputDecoder,
    private val log: (String) -> Unit,
) : DashBleCompanion {

    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("0000e0ff-3c17-d293-8e48-14fe2e4da212")
        val WRITE_CHAR_UUID: UUID = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb")
        val NOTIFY_CHAR_UUID: UUID = UUID.fromString("0000ffe2-0000-1000-8000-00805f9b34fb")
        val CLIENT_CONFIG_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        private const val GATT_MTU_SIZE = 512
        private const val TX_PACING_MS = 150L
        private const val BLE_KEEPALIVE_INTERVAL_MS = 5000L
        private const val INITIAL_BACKOFF_MS = 1000L
        private const val MAX_BACKOFF_MS = 16000L

        private const val MSG_TYPE_DVR_STATE = 21
        private const val MSG_TYPE_MIRROR_STATE = 23
        private const val MSG_TYPE_KEEPALIVE = 24

        private val FALLBACK_SERVICE_UUIDS = listOf(
            UUID.fromString("0000e0ff-3c17-d293-8e48-14fe2e4da213"),
            UUID.fromString("0000e0ff-3e17-d293-8e48-14fe2e4da212"),
            UUID.fromString("0000e0ff-4017-d293-8e48-14fe2e4da212"),
        )
    }

    private val mainLooperHandler = Handler(Looper.getMainLooper())
    private val txQueue = ArrayDeque<ByteArray>()
    private var txWorkerActive = false

    private var activeGatt: BluetoothGatt? = null
    private var txCharacteristic: BluetoothGattCharacteristic? = null

    @Volatile private var sessionReady = false
    @Volatile private var autoReconnectEnabled = false
    private var targetDeviceMac: String? = null
    private var nextBackoffMs = INITIAL_BACKOFF_MS

    var onMirrorRequested: (() -> Unit)? = null

    private val keepAliveTask = object : Runnable {
        override fun run() {
            if (sessionReady) {
                enqueueJson(KovePacketBuilder.buildBleStatusMessage(MSG_TYPE_KEEPALIVE, 1))
                mainLooperHandler.postDelayed(this, BLE_KEEPALIVE_INTERVAL_MS)
            }
        }
    }

    private val reconnectTask = Runnable {
        val mac = targetDeviceMac
        if (autoReconnectEnabled && !mac.isNullOrBlank()) {
            log("[KOVE-BLE] Attempting GATT reconnect to $mac")
            openGattSession(mac)
        }
    }

    override fun connectOrAutoSelect(preferredMac: String?, preferredName: String?) {
        val resolvedMac = selectBondedDashMac(preferredMac, preferredName)
        if (resolvedMac == null) {
            log("[KOVE-BLE] No bonded Kove/CQKY BLE unit found; proceeding without BLE link")
            return
        }
        connect(resolvedMac)
    }

    override fun connect(macAddress: String) {
        autoReconnectEnabled = true
        targetDeviceMac = macAddress
        nextBackoffMs = INITIAL_BACKOFF_MS
        openGattSession(macAddress)
    }

    override fun disconnect() {
        autoReconnectEnabled = false
        targetDeviceMac = null
        val hadSession = sessionReady
        releaseGattResources()
        if (hadSession) {
            log("[KOVE-BLE] BLE session closed")
        }
    }

    override fun sendInitPackets() {
        if (!sessionReady) return
        try {
            for (packet in KovePacketBuilder.buildBleInitSequence()) {
                enqueueJson(packet)
            }
            log("[KOVE-BLE] Enqueued 4-step BLE init sequence")
        } catch (e: Exception) {
            log("[KOVE-BLE] Failed to enqueue BLE init sequence: ${e.message}")
        }
    }

    fun enqueueJson(json: JSONObject) {
        enqueueBytes(json.toString().toByteArray(Charsets.UTF_8))
    }

    fun enqueueBytes(payload: ByteArray) {
        val shouldSchedule = synchronized(txQueue) {
            txQueue.addLast(payload)
            if (!txWorkerActive) {
                txWorkerActive = true
                true
            } else {
                false
            }
        }
        if (shouldSchedule) {
            mainLooperHandler.post(::drainNextTxFrame)
        }
    }

    private fun drainNextTxFrame() {
        val frame = synchronized(txQueue) {
            if (txQueue.isEmpty()) {
                txWorkerActive = false
                null
            } else {
                txQueue.removeFirst()
            }
        } ?: return

        val gatt = activeGatt
        val characteristic = txCharacteristic
        if (gatt != null && characteristic != null && sessionReady) {
            val written = writeCharacteristicNoResponse(gatt, characteristic, frame)
            if (!written) {
                synchronized(txQueue) { txQueue.addFirst(frame) }
            }
        }

        mainLooperHandler.postDelayed(::drainNextTxFrame, TX_PACING_MS)
    }

    private fun writeCharacteristicNoResponse(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        payload: ByteArray,
    ): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(
                characteristic,
                payload,
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE,
            ) == BluetoothGatt.GATT_SUCCESS
        } else {
            @Suppress("DEPRECATION")
            characteristic.value = payload
            characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            @Suppress("DEPRECATION")
            gatt.writeCharacteristic(characteristic)
        }
    } catch (e: Exception) {
        log("[KOVE-BLE] Characteristic write failed: ${e.message}")
        false
    }

    private fun selectBondedDashMac(preferredMac: String?, preferredName: String?): String? {
        if (!preferredMac.isNullOrBlank() && BluetoothAdapter.checkBluetoothAddress(preferredMac.uppercase())) {
            return preferredMac.uppercase()
        }
        val adapter = resolveBluetoothAdapter() ?: return null
        val bonded = try {
            adapter.bondedDevices
        } catch (_: Exception) {
            null
        } ?: return null

        if (!preferredName.isNullOrBlank()) {
            bonded.firstOrNull { it.name?.equals(preferredName, ignoreCase = true) == true }
                ?.address
                ?.let { return it }
        }

        return bonded.firstOrNull { device ->
            val devName = device.name.orEmpty()
            val devAddr = device.address.orEmpty()
            devName.contains("CQKY", ignoreCase = true) ||
                devAddr.contains("CQKY", ignoreCase = true) ||
                devName.contains("KOVE", ignoreCase = true) ||
                devName.contains("THINKER", ignoreCase = true)
        }?.address
    }

    private fun resolveBluetoothAdapter(): BluetoothAdapter? {
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return manager?.adapter ?: BluetoothAdapter.getDefaultAdapter()
    }

    private fun openGattSession(macAddress: String) {
        releaseGattResources()
        val adapter = resolveBluetoothAdapter() ?: run {
            log("[KOVE-BLE] Bluetooth adapter unavailable")
            return
        }
        val device = try {
            adapter.getRemoteDevice(macAddress)
        } catch (e: Exception) {
            log("[KOVE-BLE] Invalid Bluetooth address $macAddress: ${e.message}")
            return
        }
        log("[KOVE-BLE] Opening LE GATT connection to $macAddress")
        activeGatt = device.connectGatt(context, false, gattEvents, BluetoothDevice.TRANSPORT_LE)
    }

    private fun releaseGattResources() {
        mainLooperHandler.removeCallbacks(keepAliveTask)
        mainLooperHandler.removeCallbacks(reconnectTask)
        synchronized(txQueue) {
            txQueue.clear()
            txWorkerActive = false
        }
        try { activeGatt?.disconnect() } catch (_: Exception) {}
        try { activeGatt?.close() } catch (_: Exception) {}
        activeGatt = null
        txCharacteristic = null
        sessionReady = false
    }

    private fun scheduleExponentialReconnect() {
        if (!autoReconnectEnabled || targetDeviceMac.isNullOrBlank()) return
        mainLooperHandler.removeCallbacks(reconnectTask)
        val delay = nextBackoffMs
        nextBackoffMs = (nextBackoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
        log("[KOVE-BLE] Reconnect scheduled in ${delay}ms")
        mainLooperHandler.postDelayed(reconnectTask, delay)
    }

    private fun locateThinkerRideService(gatt: BluetoothGatt): BluetoothGattService? {
        gatt.getService(SERVICE_UUID)?.let { primary ->
            if (hasRequiredCharacteristics(primary)) return primary
        }
        for (uuid in FALLBACK_SERVICE_UUIDS) {
            gatt.getService(uuid)?.let { candidate ->
                if (hasRequiredCharacteristics(candidate)) return candidate
            }
        }
        return gatt.services.firstOrNull(::hasRequiredCharacteristics)
    }

    private fun hasRequiredCharacteristics(service: BluetoothGattService): Boolean =
        service.getCharacteristic(WRITE_CHAR_UUID) != null &&
            service.getCharacteristic(NOTIFY_CHAR_UUID) != null

    private fun subscribeToNotifications(
        gatt: BluetoothGatt,
        notifyCharacteristic: BluetoothGattCharacteristic,
    ) {
        gatt.setCharacteristicNotification(notifyCharacteristic, true)
        val cccd = notifyCharacteristic.getDescriptor(CLIENT_CONFIG_UUID) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
        } else {
            @Suppress("DEPRECATION")
            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            @Suppress("DEPRECATION")
            gatt.writeDescriptor(cccd)
        }
    }

    private fun onDashNotificationReceived(payload: ByteArray) {
        val message = String(payload, Charsets.UTF_8)
        log("[KOVE-BLE] RX: $message")
        inputDecoder.processRawMessage(message)

        try {
            val json = JSONObject(message)
            val isPairAccepted = json.optInt("msg_id") == 27 &&
                json.optString("act") == "send_pairresult" &&
                json.optInt("result") == 1
            if (isPairAccepted) {
                log("[KOVE-BLE] Pairing accepted by dash; enabling Mirror & DVR states")
                onMirrorRequested?.invoke()
                enqueueJson(KovePacketBuilder.buildBleStatusMessage(MSG_TYPE_MIRROR_STATE, 1))
                enqueueJson(KovePacketBuilder.buildBleStatusMessage(MSG_TYPE_DVR_STATE, 1))
            }
        } catch (_: Exception) {}
    }

    private val gattEvents = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                log("[KOVE-BLE] GATT state error status=$status state=$newState")
                sessionReady = false
                mainLooperHandler.removeCallbacks(keepAliveTask)
                try { gatt.close() } catch (_: Exception) {}
                if (activeGatt === gatt) activeGatt = null
                scheduleExponentialReconnect()
                return
            }

            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    nextBackoffMs = INITIAL_BACKOFF_MS
                    val mtuInitiated = try {
                        gatt.requestMtu(GATT_MTU_SIZE)
                    } catch (_: Exception) {
                        false
                    }
                    if (!mtuInitiated) {
                        gatt.discoverServices()
                    }
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    sessionReady = false
                    log("[KOVE-BLE] GATT link disconnected")
                    mainLooperHandler.removeCallbacks(keepAliveTask)
                    try { gatt.close() } catch (_: Exception) {}
                    if (activeGatt === gatt) activeGatt = null
                    scheduleExponentialReconnect()
                }
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            log("[KOVE-BLE] Negotiated MTU=$mtu (status=$status); starting service discovery")
            gatt.discoverServices()
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                log("[KOVE-BLE] Service discovery error: $status")
                return
            }
            val service = locateThinkerRideService(gatt)
            if (service == null) {
                log("[KOVE-BLE] ThinkerRide GATT service not found on device")
                return
            }
            txCharacteristic = service.getCharacteristic(WRITE_CHAR_UUID)
            val notifyChar = service.getCharacteristic(NOTIFY_CHAR_UUID)
            if (txCharacteristic != null && notifyChar != null) {
                subscribeToNotifications(gatt, notifyChar)
            }
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                sessionReady = true
                sendInitPackets()
                mainLooperHandler.removeCallbacks(keepAliveTask)
                mainLooperHandler.post(keepAliveTask)
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            onDashNotificationReceived(value)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                @Suppress("DEPRECATION")
                val bytes = characteristic.value ?: return
                onDashNotificationReceived(bytes)
            }
        }
    }
}
