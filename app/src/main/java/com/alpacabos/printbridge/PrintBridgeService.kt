package com.alpacabos.printbridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.alpacabos.printbridge.queue.JobState
import com.alpacabos.printbridge.queue.PrintQueue
import com.alpacabos.printbridge.server.BridgeHttpServer
import com.alpacabos.printbridge.settings.PrinterSettings
import com.alpacabos.printbridge.ui.MainActivity
import com.alpacabos.printbridge.usb.Sp310UsbDriver

/**
 * Long-running foreground service that keeps the print bridge alive
 * while AlpacaBOS uses the tablet.
 *
 * Why a foreground service?
 *   - Android kills background services aggressively (especially on OEMs
 *     like Samsung/Xiaomi). A bridge that stops working when the tablet
 *     is idle for 5 minutes is worse than no bridge.
 *   - The HTTP server needs to be reachable on demand. A bound service
 *     would die when the bound activity (the AlpacaBOS WebView host) is
 *     paused.
 *   - Foreground services with the connectedDevice type (Android 14+)
 *     are the official path for USB peripheral apps.
 *
 * Lifecycle:
 *   onStartCommand → start HTTP server, start queue worker, register
 *   USB receivers, attempt initial printer connection.
 *   onDestroy → tear it all down in reverse.
 */
class PrintBridgeService : Service() {

    private lateinit var settings: PrinterSettings
    private lateinit var driver: Sp310UsbDriver
    private lateinit var queue: PrintQueue
    private var httpServer: BridgeHttpServer? = null

    @Volatile
    private var lastJobMessage: String = "Idle"

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    Log.i(TAG, "USB device attached — attempting to connect")
                    tryAutoConnect()
                    updateNotification()
                }

                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    Log.i(TAG, "USB device detached")
                    driver.disconnect()
                    updateNotification()
                }

                Sp310UsbDriver.ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    Log.i(TAG, "USB permission result: granted=$granted")
                    if (granted) tryAutoConnect()
                    updateNotification()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        settings = PrinterSettings(this)
        driver = Sp310UsbDriver(this)
        queue = PrintQueue(
            driver = driver,
            renderDefaults = { settings.renderDefaults() },
            context = this,  // for bundled-font lookup
            onJobUpdate = { status ->
                lastJobMessage = "${status.state.name.lowercase().replaceFirstChar { it.uppercase() }}: ${status.message}"
                if (status.state == JobState.DONE ||
                    status.state == JobState.FAILED ||
                    status.state == JobState.RETRYING
                ) {
                    updateNotification()
                }
            },
        )

        createNotificationChannel()
        instance = this
        // Load any persisted preview entries from disk so the user
        // can browse history that pre-dates the current process.
        com.alpacabos.printbridge.preview.PreviewRegistry.init(this)
    }

    /**
     * Submit a label item directly to the print queue. Used by
     * activity-side reprint flows that need to enqueue from a
     * [PreviewEntry] without going through the HTTP API.
     *
     * Returns the job id assigned by the queue, or null if the
     * service isn't ready (driver not initialized — shouldn't happen
     * in practice since the activity wouldn't show a Print Again
     * button without a connected printer, but defensive).
     */
    fun reprintLabel(
        item: com.alpacabos.printbridge.label.LabelItem,
        tagSize: com.alpacabos.printbridge.label.TagSize,
        copies: Int,
    ): String? {
        if (!::queue.isInitialized) return null
        val request = com.alpacabos.printbridge.label.LabelRequest(
            tagSize = tagSize,
            labels = listOf(item.copy(quantity = copies)),
            options = com.alpacabos.printbridge.label.PrintOptions(),
        )
        return queue.submit(request)
    }

    /**
     * Print arbitrary text on a label, using a synthetic single-
     * element template that fills the whole label. The user's
     * "Active template" selection is bypassed for this path because
     * it doesn't make sense to show a price/barcode/SKU layout for
     * free-form notes.
     *
     * Returns the job id, or null if the service isn't ready.
     */
    fun printSimpleText(
        text: String,
        tagSize: com.alpacabos.printbridge.label.TagSize,
        copies: Int,
    ): String? {
        if (!::queue.isInitialized) return null

        val item = com.alpacabos.printbridge.label.LabelItem(
            itemName = text,
            price = null,
            sku = null,
            barcode = null,
            barcodeFormat = com.alpacabos.printbridge.label.BarcodeFormat.CODE128,
            quantity = copies,
            extra = mapOf("note" to text),
        )

        // Synthetic template: one large auto-fitted text element
        // filling most of the label area. Margins of ~1mm on all sides
        // so descenders don't touch the edges.
        // Max font size scales with label height. The label is
        // tagSize.heightMm × 8 dots/mm. We aim for the text to fill
        // ~70% of the label vertically, leaving ~15% margin top and
        // bottom — readable but not cramped against the edges.
        // Auto-fit will also enforce the maxWidth constraint, so for
        // long text the font shrinks below this ceiling.
        val maxFontPx = (tagSize.heightMm * 8.0 * 0.70).toInt()
        // Min font size: keep readable. 16px is roughly 2mm tall —
        // small but legible when everything else is also small.
        val minFontPx = 16

        val syntheticTemplate = com.alpacabos.printbridge.label.template.LabelTemplate(
            id = "__simple-text__",
            name = "Simple Text (synthetic)",
            tagSizeLabel = tagSize.label,
            elements = listOf(
                com.alpacabos.printbridge.label.template.TextElement(
                    xMm = com.alpacabos.printbridge.label.template.Coord.Center,
                    yMm = 0.0,  // ignored — verticalCenter takes over
                    field = "note",
                    maxWidthMm = tagSize.widthMm - 4.0,  // 2mm margin each side
                    maxSizePx = maxFontPx,
                    minSizePx = minFontPx,
                    bold = true,
                    verticalCenter = true,
                ),
            ),
        )

        val request = com.alpacabos.printbridge.label.LabelRequest(
            tagSize = tagSize,
            labels = listOf(item),
            options = com.alpacabos.printbridge.label.PrintOptions(),
        )
        return queue.submitWithTemplate(request, syntheticTemplate)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()

        // Start queue + server. Order matters: queue first so the server has
        // somewhere to enqueue to from the very first request.
        queue.start()

        if (httpServer == null) {
            try {
                val versionName = packageManager.getPackageInfo(packageName, 0).versionName ?: "unknown"
                httpServer = BridgeHttpServer(
                    port = settings.httpPort,
                    driver = driver,
                    queue = queue,
                    settings = settings,
                    versionName = versionName,
                ).also { it.start(NanoSocketTimeoutMs, false) }
                Log.i(TAG, "HTTP server listening on 127.0.0.1:${settings.httpPort}")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start HTTP server on port ${settings.httpPort}", e)
                lastJobMessage = "HTTP server failed: ${e.message}"
                updateNotification()
            }
        }

        registerUsbReceivers()
        tryAutoConnect()

        // START_STICKY: if Android kills us, recreate without the original
        // intent (we don't need it — onCreate already hydrates state).
        return START_STICKY
    }

    override fun onDestroy() {
        instance = null
        try { unregisterReceiver(usbReceiver) } catch (_: IllegalArgumentException) { /* never registered */ }
        httpServer?.stop()
        httpServer = null
        queue.stop()
        driver.disconnect()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null  // not bound

    // ---------- helpers ----------

    private fun startForegroundCompat() {
        val notification = buildNotification()
        // 3-arg startForeground (with service type) was added in API 29 and
        // is required on API 34+ for "specialUse / connectedDevice" services.
        // Pre-29 devices use the legacy 2-arg call; the manifest's
        // foregroundServiceType is silently ignored on those builds.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // dataSync only — connectedDevice requires us to hold a USB
            // device permission at the moment of startForeground, which we
            // don't have until the printer is plugged in AND the user grants
            // permission. dataSync is appropriate for the localhost HTTP
            // server we run, and matches the manifest declaration.
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun registerUsbReceivers() {
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(Sp310UsbDriver.ACTION_USB_PERMISSION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(usbReceiver, filter)
        }
    }

    /**
     * Connect to a printer if exactly one is plugged in. We don't auto-pick
     * across multiple devices — that's the user's call via the main UI.
     */
    private fun tryAutoConnect() {
        val device = driver.findPrinter() ?: return
        if (driver.hasPermission(device)) {
            driver.connect(device)
        } else {
            // Asking for permission shows a system dialog; the receiver
            // above retries [tryAutoConnect] when the user grants.
            driver.requestPermission(device)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Print Bridge",
            NotificationManager.IMPORTANCE_LOW,  // no sound, no popup
        ).apply {
            description = "Status of the AlpacaBOS print bridge"
            setShowBadge(false)
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm?.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val title = "AlpacaBOS Print Bridge"
        val text = if (driver.isConnected()) {
            val device = driver.connectedDevice()
            "SP310 connected · ${device?.productName ?: "USB"} · $lastJobMessage"
        } else {
            "Waiting for printer · $lastJobMessage"
        }

        val tapIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_save)  // app icon set on the manifest swap
            .setOngoing(true)
            .setContentIntent(tapIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun updateNotification() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIFICATION_ID, buildNotification())
    }

    companion object {
        private const val TAG = "PrintBridgeService"
        private const val CHANNEL_ID = "print_bridge_status"
        private const val NOTIFICATION_ID = 1001

        // NanoHTTPD socket read timeout (ms). Long-poll endpoints aren't
        // used yet, so a single-digit-second timeout is fine.
        private const val NanoSocketTimeoutMs = 5_000

        /**
         * Active service instance, or null if the service is stopped.
         * Used by activities (e.g. PreviewActivity reprint) that need
         * direct in-process access to the print queue without going
         * through HTTP loopback.
         *
         * Set in [onCreate] and cleared in [onDestroy]. Always check for
         * null before using — the service can stop at any moment if the
         * user taps Disconnect.
         */
        @Volatile
        var instance: PrintBridgeService? = null
            private set

        fun start(context: Context) {
            val intent = Intent(context, PrintBridgeService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, PrintBridgeService::class.java))
        }
    }
}
