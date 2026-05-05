package com.alpacabos.printbridge.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Log
import java.util.concurrent.atomic.AtomicReference

/**
 * USB driver for iDPRT SP310 (and other TSPL-class label printers).
 *
 * Responsibilities:
 *   - Enumerate connected USB devices and pick a TSPL-compatible printer.
 *   - Acquire user permission via the Android USB Host API.
 *   - Find the bulk-OUT endpoint and ship raw TSPL bytes to it.
 *   - Optionally read printer status from the bulk-IN endpoint.
 *
 * The Android USB Host API requires the tablet to support USB OTG. Most
 * tablets sold for retail POS do; many cheap "kid" tablets don't. The
 * [USB_HOST] feature is declared in the manifest so Play Store filters
 * out incompatible devices.
 *
 * Threading: all USB I/O is synchronous and blocks the calling thread.
 * Callers should run [printJob] off the main thread (the print queue
 * worker handles this).
 */
class Sp310UsbDriver(private val context: Context) {

    private val usbManager: UsbManager =
        context.getSystemService(Context.USB_SERVICE) as UsbManager

    /** Currently-attached printer + its open connection, if any. */
    private val active = AtomicReference<ActiveConnection?>(null)

    /**
     * Locate a connected printer. Strategy:
     *   1. Match against [KNOWN_PRINTERS] (vendor+product pairs we've
     *      tested or are documented to speak TSPL).
     *   2. Failing that, match any device with USB class 7 (printer) or
     *      a vendor-specific class with a bulk-OUT endpoint — this catches
     *      OEM rebrands of the SP310 chassis.
     *
     * Returns the first match. Multi-printer setups are out of scope for v1.
     */
    fun findPrinter(): UsbDevice? {
        val devices = usbManager.deviceList.values
        // Pass 1: exact VID/PID match
        for (device in devices) {
            val key = device.vendorId to device.productId
            if (KNOWN_PRINTERS.contains(key)) {
                Log.i(TAG, "Found known printer: ${device.deviceName} (VID=0x${device.vendorId.toString(16)} PID=0x${device.productId.toString(16)})")
                return device
            }
        }
        // Pass 2: any USB printer-class device
        for (device in devices) {
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                if (iface.interfaceClass == UsbConstants.USB_CLASS_PRINTER) {
                    Log.i(TAG, "Found generic USB printer: ${device.deviceName}")
                    return device
                }
            }
        }
        // Pass 3: vendor-specific class with a bulk-OUT endpoint.
        // The SP310 enumerates as vendor-specific (class 0xFF) on some firmware
        // revisions, so fall through to a structural heuristic.
        for (device in devices) {
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                if (iface.interfaceClass != UsbConstants.USB_CLASS_VENDOR_SPEC) continue
                val hasBulkOut = (0 until iface.endpointCount).any { ep ->
                    val e = iface.getEndpoint(ep)
                    e.type == UsbConstants.USB_ENDPOINT_XFER_BULK &&
                        e.direction == UsbConstants.USB_DIR_OUT
                }
                if (hasBulkOut) {
                    Log.i(TAG, "Found vendor-spec device with bulk-OUT (probable printer): ${device.deviceName}")
                    return device
                }
            }
        }
        return null
    }

    /** True if we already hold permission for the device. */
    fun hasPermission(device: UsbDevice): Boolean = usbManager.hasPermission(device)

    /**
     * Request permission asynchronously. The caller registers a receiver
     * for [ACTION_USB_PERMISSION] before calling.
     *
     * On Android 14+ the PendingIntent must be MUTABLE because the system
     * USB stack writes the EXTRA_PERMISSION_GRANTED flag into it.
     */
    fun requestPermission(device: UsbDevice) {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE
        } else {
            0
        }
        val intent = PendingIntent.getBroadcast(
            context, 0, Intent(ACTION_USB_PERMISSION).setPackage(context.packageName), flags,
        )
        usbManager.requestPermission(device, intent)
    }

    /**
     * Open the printer and cache the connection. Idempotent — repeated
     * calls return the existing connection if the device is unchanged.
     */
    @Synchronized
    fun connect(device: UsbDevice): Boolean {
        val current = active.get()
        if (current != null && current.device.deviceId == device.deviceId) {
            return true  // already connected
        }
        // Tear down the old one if the device changed (e.g. user swapped printers)
        current?.close()

        if (!usbManager.hasPermission(device)) {
            Log.w(TAG, "Cannot connect — no permission for ${device.deviceName}")
            return false
        }

        // Find the printer-class interface (or first usable one)
        val (iface, bulkOut, bulkIn) = findInterfaceAndEndpoints(device) ?: run {
            Log.e(TAG, "No bulk-OUT endpoint on ${device.deviceName}")
            return false
        }

        val connection = usbManager.openDevice(device) ?: run {
            Log.e(TAG, "openDevice failed for ${device.deviceName}")
            return false
        }
        if (!connection.claimInterface(iface, true)) {
            Log.e(TAG, "claimInterface failed")
            connection.close()
            return false
        }

        active.set(ActiveConnection(device, connection, iface, bulkOut, bulkIn))
        Log.i(TAG, "Connected to ${device.deviceName}; bulk-OUT addr=0x${bulkOut.address.toString(16)}")
        return true
    }

    /** Release the device. Safe to call when not connected. */
    @Synchronized
    fun disconnect() {
        active.getAndSet(null)?.close()
    }

    /** True if a printer is currently open and ready for [write]. */
    fun isConnected(): Boolean = active.get() != null

    /** Currently-attached device, or null. */
    fun connectedDevice(): UsbDevice? = active.get()?.device

    /**
     * Send a raw TSPL byte stream to the printer. Returns true if every byte
     * was acked by the USB stack within [timeoutMs]. Splits large payloads
     * into 16KB chunks because some Android USB drivers cap a single
     * bulkTransfer at 16384 bytes.
     */
    @Throws(PrinterException::class)
    fun write(payload: ByteArray, timeoutMs: Int = 5000): Boolean {
        val conn = active.get() ?: throw PrinterException("Not connected")
        var written = 0
        while (written < payload.size) {
            val chunkSize = minOf(MAX_BULK_CHUNK, payload.size - written)
            val sent = conn.connection.bulkTransfer(
                conn.bulkOut, payload, written, chunkSize, timeoutMs,
            )
            if (sent < 0) {
                throw PrinterException("bulkTransfer failed at offset $written/${payload.size}")
            }
            if (sent == 0) {
                // 0 bytes is rare but legal; retry once before giving up to
                // avoid spinning forever on a wedged endpoint.
                Thread.sleep(10)
                val retry = conn.connection.bulkTransfer(
                    conn.bulkOut, payload, written, chunkSize, timeoutMs,
                )
                if (retry <= 0) throw PrinterException("bulkTransfer stalled at offset $written")
                written += retry
                continue
            }
            written += sent
        }
        return written == payload.size
    }

    /**
     * Query printer status. Sends ESC '!' '?' and reads 1 byte.
     * Returns null if the printer doesn't respond (older firmware or no
     * bulk-IN endpoint) — treat that as "no status info" rather than an
     * error, since most print jobs succeed without ever needing it.
     */
    fun queryStatus(timeoutMs: Int = 1000): PrinterStatus? {
        val conn = active.get() ?: return null
        val bulkIn = conn.bulkIn ?: return null
        try {
            // Send the query
            conn.connection.bulkTransfer(
                conn.bulkOut,
                com.alpacabos.printbridge.tspl.TsplCommand.STATUS_QUERY,
                com.alpacabos.printbridge.tspl.TsplCommand.STATUS_QUERY.size,
                timeoutMs,
            )
            // Read the response
            val buf = ByteArray(1)
            val read = conn.connection.bulkTransfer(bulkIn, buf, buf.size, timeoutMs)
            if (read <= 0) return null
            return PrinterStatus.fromByte(buf[0])
        } catch (e: Exception) {
            Log.w(TAG, "Status query failed: ${e.message}")
            return null
        }
    }

    /** Convenience wrapper — receiver registration for permission grants. */
    fun registerPermissionReceiver(
        receiver: BroadcastReceiver,
        onResult: (UsbDevice?, Boolean) -> Unit = { _, _ -> },
    ) {
        val filter = IntentFilter(ACTION_USB_PERMISSION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            context.registerReceiver(receiver, filter)
        }
    }

    // ---------- internals ----------

    private fun findInterfaceAndEndpoints(
        device: UsbDevice,
    ): Triple<UsbInterface, UsbEndpoint, UsbEndpoint?>? {
        // Prefer the printer-class interface; fall back to any with bulk-OUT.
        var fallback: Triple<UsbInterface, UsbEndpoint, UsbEndpoint?>? = null
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            var bulkOut: UsbEndpoint? = null
            var bulkIn: UsbEndpoint? = null
            for (e in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(e)
                if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                if (ep.direction == UsbConstants.USB_DIR_OUT && bulkOut == null) bulkOut = ep
                if (ep.direction == UsbConstants.USB_DIR_IN && bulkIn == null) bulkIn = ep
            }
            if (bulkOut == null) continue
            val triple = Triple(iface, bulkOut, bulkIn)
            if (iface.interfaceClass == UsbConstants.USB_CLASS_PRINTER) return triple
            if (fallback == null) fallback = triple
        }
        return fallback
    }

    private data class ActiveConnection(
        val device: UsbDevice,
        val connection: UsbDeviceConnection,
        val iface: UsbInterface,
        val bulkOut: UsbEndpoint,
        val bulkIn: UsbEndpoint?,
    ) {
        fun close() {
            try {
                connection.releaseInterface(iface)
            } catch (_: Exception) { /* device may already be detached */ }
            try {
                connection.close()
            } catch (_: Exception) { /* idem */ }
        }
    }

    companion object {
        private const val TAG = "Sp310UsbDriver"
        const val ACTION_USB_PERMISSION = "com.alpacabos.printbridge.USB_PERMISSION"

        /**
         * Max bytes per bulkTransfer call. Empirically, Android USB stacks
         * accept up to 16KB in one shot; larger sometimes returns -1.
         */
        private const val MAX_BULK_CHUNK = 16384

        /**
         * Known TSPL-compatible printers we've tested or that are documented
         * to use the iDPRT chassis. Pairs are (vendorId, productId) in
         * decimal as Android exposes them.
         *
         * 0x0483 / 0x5743 = Xiamen Hanin (iDPRT) SP310 — primary target.
         * 0x0483 / 0x5740 = same chassis, older firmware (some SP320 units).
         * 0x0FE6 / 0x811E = TSC TDP-225 — confirmed TSPL-compatible.
         *
         * If a customer reports their printer not being detected, capture
         * `lsusb` (or the Android USB info screen) and add the pair here.
         */
	private val KNOWN_PRINTERS = setOf(
            0x0483 to 0x5743,
            0x0483 to 0x5740,
            0x0FE6 to 0x811E,
            0x20D1 to 0x7008,   // iDPRT SP310 — newer firmware revision
        )
    }
}

/**
 * Decoded printer status byte (TSPL-2). Several conditions can be set
 * simultaneously — e.g. a paused, paper-out printer reports both bits.
 */
data class PrinterStatus(
    val raw: Byte,
    val paperJam: Boolean,
    val outOfPaper: Boolean,
    val headOpen: Boolean,
    val paused: Boolean,
    val printing: Boolean,
) {
    val isReady: Boolean get() = !paperJam && !outOfPaper && !headOpen && !paused && !printing

    fun describe(): String = when {
        outOfPaper -> "Out of paper"
        headOpen -> "Print head open"
        paperJam -> "Paper jam"
        paused -> "Paused"
        printing -> "Printing"
        else -> "Ready"
    }

    companion object {
        fun fromByte(b: Byte): PrinterStatus {
            val v = b.toInt() and 0xFF
            return PrinterStatus(
                raw = b,
                paperJam = v and 0x04 != 0,
                outOfPaper = v and 0x08 != 0,
                headOpen = v and 0x10 != 0,
                paused = v and 0x20 != 0,
                printing = v and 0x80 != 0,
            )
        }
    }
}

class PrinterException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
