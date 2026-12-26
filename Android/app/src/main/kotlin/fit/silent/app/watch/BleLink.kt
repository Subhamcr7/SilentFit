package fit.silent.app.watch

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.content.Context
import android.util.Log
import java.util.UUID

/**
 * BLE GATT link for the Noise ColorFit Vision 3 family.
 *
 * Unlike the classic RFCOMM/SPP link ([SppLink]) used by NF 2 watches, the
 * Vision 3 exposes a vendor GATT service (same family as the Noise REP band):
 *
 * ```
 * service 16186f00-0000-1000-8000-00807f9b34fb
 *   16186f01   command read / notify   <- replies arrive here
 *   16186f02   command write           <- send commands here (write-without-response)
 *   16186f03   activity data / notify  <- bulk file fragments
 * ```
 *
 * This transport only moves bytes; framing/handshake remains the caller's
 * responsibility (the same [BerryStreamParser] used over SPP).
 */
class BleLink(private val context: Context) : WatchLink {

    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var closing = false
    private val writeLock = Any()

    private val SERVICE_UUID = UUID.fromString("16186f00-0000-1000-8000-00807f9b34fb")
    private val WRITE_UUID = UUID.fromString("16186f02-0000-1000-8000-00807f9b34fb")
    private val NOTIFY_UUIDS = listOf(
        UUID.fromString("16186f01-0000-1000-8000-00807f9b34fb"),
        UUID.fromString("16186f03-0000-1000-8000-00807f9b34fb"),
    )
    private val CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    private var pendingNotifies = 0
    private var ready = false

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt?, status: Int, newState: Int) {
            if (closing) return
            when (newState) {
                BluetoothGatt.STATE_CONNECTED -> g?.discoverServices()
                BluetoothGatt.STATE_DISCONNECTED -> {
                    if (!closing) listener?.onState(LinkState.DISCONNECTED, "BLE disconnected")
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt?, status: Int) {
            if (closing) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                listener?.onState(LinkState.FAILED, "BLE service discovery failed ($status)")
                runCatching { g?.close() }
                return
            }
            val service = g?.getService(SERVICE_UUID)
            if (service == null || service.getCharacteristic(WRITE_UUID) == null) {
                listener?.onState(LinkState.FAILED, "BLE required service/characteristic missing")
                runCatching { g?.close() }
                return
            }
            pendingNotifies = NOTIFY_UUIDS.count { service.getCharacteristic(it) != null }
            if (pendingNotifies == 0) {
                markReady()
                return
            }
            NOTIFY_UUIDS.forEach { uuid ->
                val ch = service.getCharacteristic(uuid) ?: return@forEach
                g.setCharacteristicNotification(ch, true)
                val cccd = ch.getDescriptor(CCCD_UUID)
                if (cccd != null) {
                    cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    g.writeDescriptor(cccd)
                } else {
                    pendingNotifies--
                }
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt?, descriptor: BluetoothGattDescriptor?, status: Int) {
            if (closing) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                listener?.onState(LinkState.FAILED, "BLE enable-notify failed")
                return
            }
            if (pendingNotifies > 0) {
                pendingNotifies--
                if (pendingNotifies == 0) markReady()
            }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt?, characteristic: BluetoothGattCharacteristic?) {
            if (closing) return
            characteristic?.let { c ->
                val data = c.value
                if (data.isNotEmpty()) listener?.onBytes(data, data.size)
            }
        }
    }

    private fun markReady() {
        if (ready) return
        ready = true
        listener?.onState(LinkState.CONNECTED, "BLE connected")
    }

    @Volatile private var listener: LinkListener? = null

    @SuppressLint("MissingPermission")
    override fun open(address: String, listener: LinkListener) {
        close()
        closing = false
        ready = false
        pendingNotifies = 0
        this.listener = listener
        listener.onState(LinkState.CONNECTING, "Connecting BLE")
        val adapter = adapter(context)
        if (adapter == null || !adapter.isEnabled) {
            listener.onState(LinkState.FAILED, "Bluetooth is off")
            return
        }
        adapter.cancelDiscovery()
        val device: BluetoothDevice
        try {
            device = adapter.getRemoteDevice(address)
        } catch (_: IllegalArgumentException) {
            listener.onState(LinkState.FAILED, "Invalid address")
            return
        }
        gatt = device.connectGatt(context, false, callback)
        if (gatt == null) {
            listener.onState(LinkState.FAILED, "BLE connect failed")
            close()
        }
    }

    @SuppressLint("MissingPermission")
    override fun write(bytes: ByteArray): Boolean {
        val g = gatt ?: return false
        if (closing) return false
        return try {
            synchronized(writeLock) {
                val ch = g.getService(SERVICE_UUID)?.getCharacteristic(WRITE_UUID) ?: return false
                ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                ch.value = bytes
                g.writeCharacteristic(ch)
            }
        } catch (e: Exception) {
            Log.w(TAG, "BLE write failed", e)
            false
        }
    }

    override fun close() {
        closing = true
        val g = gatt
        gatt = null
        runCatching { g?.disconnect() }
        runCatching { g?.close() }
    }

    private fun adapter(context: Context): BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    companion object {
        private const val TAG = "SilentFit-BLE"
    }
}
