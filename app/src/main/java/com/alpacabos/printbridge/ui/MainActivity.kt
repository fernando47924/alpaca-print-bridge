package com.alpacabos.printbridge.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.alpacabos.printbridge.PrintBridgeService
import com.alpacabos.printbridge.R
import com.alpacabos.printbridge.settings.PrinterSettings
import com.alpacabos.printbridge.usb.Sp310UsbDriver

/**
 * Status / control screen for the print bridge.
 *
 * Designed to be opened occasionally (mostly during setup or when staff
 * need to test the printer). Day-to-day printing flows through the
 * AlpacaBOS web app and never lands here.
 *
 * The activity is intentionally lightweight — it doesn't own the print
 * queue or HTTP server (those live in [PrintBridgeService]). It only
 * displays state pulled from a fresh [Sp310UsbDriver] instance and routes
 * user actions through the service.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var driver: Sp310UsbDriver
    private lateinit var settings: PrinterSettings

    private lateinit var statusText: TextView
    private lateinit var portText: TextView
    private lateinit var connectButton: Button
    private lateinit var disconnectButton: Button
    private lateinit var testPrintButton: Button

    private val handler = Handler(Looper.getMainLooper())
    private val refreshRunnable = object : Runnable {
        override fun run() {
            refreshStatus()
            handler.postDelayed(this, REFRESH_INTERVAL_MS)
        }
    }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // Refresh on any USB or permission event. The service handles the
            // actual connect/disconnect; we just re-read driver state.
            refreshStatus()
            if (intent.action == Sp310UsbDriver.ACTION_USB_PERMISSION) {
                val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                if (granted) toast("Printer access granted")
                else toast("Printer access denied")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // Initialize the preview registry early so any activity (not
        // just PreviewActivity) can read history. Idempotent — the
        // service also calls this when it starts.
        com.alpacabos.printbridge.preview.PreviewRegistry.init(this)

        driver = Sp310UsbDriver(this)
        settings = PrinterSettings(this)

        statusText = findViewById(R.id.statusText)
        portText = findViewById(R.id.portText)
        connectButton = findViewById(R.id.connectButton)
        disconnectButton = findViewById(R.id.disconnectButton)
        testPrintButton = findViewById(R.id.testPrintButton)

        testPrintButton.setOnClickListener { testPrint() }
        findViewById<Button>(R.id.settingsButton).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        findViewById<Button>(R.id.viewQueueButton).setOnClickListener {
            startActivity(Intent(this, QueueActivity::class.java))
        }
        findViewById<Button>(R.id.viewPreviewButton).setOnClickListener {
            startActivity(Intent(this, PreviewActivity::class.java))
        }
        findViewById<Button>(R.id.customPrintButton).setOnClickListener {
            startActivity(Intent(this, CustomPrintActivity::class.java))
        }
        connectButton.setOnClickListener { onConnectTapped() }
        disconnectButton.setOnClickListener { onDisconnectTapped() }

        // Make sure the service is running. If the user opened the app
        // directly without the device receiving a boot or USB-attach event,
        // we still want the bridge online.
        PrintBridgeService.start(this)
    }

    override fun onResume() {
        super.onResume()
        registerReceivers()
        refreshStatus()
        handler.post(refreshRunnable)
    }

    override fun onPause() {
        super.onPause()
        try { unregisterReceiver(usbReceiver) } catch (_: IllegalArgumentException) { /* not registered */ }
        handler.removeCallbacks(refreshRunnable)
    }

    private fun registerReceivers() {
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

    private fun refreshStatus() {
        val device = driver.findPrinter()
        // Test Print is only meaningful when a printer is fully connected
        // (detected AND we have permission) AND the bridge service is
        // actually running. If the user just hit Disconnect, even though
        // USB state looks healthy, the service isn't there to handle the
        // request — so we treat it as not-ready.
        val printerDetected = device != null && driver.hasPermission(device)
        val printerReady = printerDetected && !bridgeStopped
        testPrintButton.isEnabled = printerReady
        testPrintButton.alpha = if (printerReady) 1.0f else 0.4f
        // Disconnect: only show when the bridge is running AND the
        // printer is fully accessible. Once the user has disconnected,
        // hide it (Reconnect is the way back).
        disconnectButton.visibility = if (printerReady) View.VISIBLE else View.GONE

        when {
            bridgeStopped -> {
                // User stopped the bridge — show distinct state regardless
                // of whether the USB device is physically still plugged in.
                statusText.text = getString(R.string.status_bridge_stopped)
                connectButton.text = getString(R.string.btn_reconnect)
                connectButton.visibility = View.VISIBLE
            }
            device == null -> {
                statusText.text = getString(R.string.status_no_printer)
                connectButton.text = getString(R.string.btn_check_again)
                connectButton.visibility = View.VISIBLE
            }
            !driver.hasPermission(device) -> {
                statusText.text = getString(
                    R.string.status_needs_permission,
                    device.productName ?: device.deviceName,
                )
                connectButton.text = getString(R.string.btn_grant_access)
                connectButton.visibility = View.VISIBLE
            }
            else -> {
                statusText.text = getString(
                    R.string.status_connected,
                    device.productName ?: device.deviceName,
                    "0x%04X".format(device.vendorId),
                    "0x%04X".format(device.productId),
                )
                connectButton.text = getString(R.string.btn_reconnect)
                connectButton.visibility = View.VISIBLE
            }
        }
        portText.text = getString(R.string.bridge_port_template, settings.httpPort)
    }

    private fun onConnectTapped() {
        val device = driver.findPrinter()
        if (device == null) {
            refreshStatus()
            toast(getString(R.string.toast_no_printer_detected))
            return
        }
        if (!driver.hasPermission(device)) {
            driver.requestPermission(device)
            return
        }
        // Fully connected state: button reads "Reconnect" — perform a
        // hard restart of the bridge service. The service owns the USB
        // connection (MainActivity has its own driver instance, used
        // only for permission/discovery), so restarting it forces a
        // clean reacquire of the printer interface. Useful when the
        // bridge appears stuck or jobs aren't being processed.
        reconnectService()
    }

    /** Track whether the user explicitly stopped the bridge via Disconnect.
     *  Survives only the activity lifetime — if the user backs out and
     *  reopens, we re-check the actual service state on resume. */
    private var bridgeStopped: Boolean = false

    /**
     * Stop the bridge service entirely, which releases the USB
     * connection and shuts down the HTTP server. AlpacaBOS will
     * immediately see "bridge unavailable" on its next health check.
     *
     * Useful when the user wants to physically unplug the printer or
     * troubleshoot a stuck state. To get back online, the user can tap
     * the connect button or simply re-open the app — the service has
     * a separate auto-start path on USB attach events.
     */
    private fun onDisconnectTapped() {
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.disconnect_confirm_title)
            .setMessage(R.string.disconnect_confirm_message)
            .setPositiveButton(R.string.btn_disconnect) { _, _ ->
                PrintBridgeService.stop(this)
                bridgeStopped = true
                toast(getString(R.string.toast_disconnected))
                statusText.postDelayed({ refreshStatus() }, 500)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * Stop and restart the bridge service. Ordering matters: stopService
     * is asynchronous, so we kick off start() immediately after but the
     * Android service framework will sequence them correctly (start is
     * queued until stop completes its onDestroy).
     *
     * The HTTP server has a brief gap (~few hundred ms) where it's not
     * listening. AlpacaBOS will see one failed health check and recover
     * on the next 3-second poll.
     */
    private fun reconnectService() {
        toast(getString(R.string.toast_reconnecting))
        // Reconnecting clears the user-stopped flag — we're starting
        // the service back up, so the post-disconnect state no longer
        // applies.
        bridgeStopped = false
        PrintBridgeService.stop(this)
        PrintBridgeService.start(this)
        // After a short delay, refresh the status display AND probe the
        // bridge to confirm it's actually back up. We don't just trust
        // findPrinter() because that only checks USB; the bridge service
        // could fail to start (port in use, etc.) and the user wouldn't
        // know without an explicit health probe.
        statusText.postDelayed({
            refreshStatus()
            verifyReconnectSucceeded()
        }, 1_500)
    }

    /**
     * After a reconnect attempt, ping the bridge's /health endpoint to
     * make sure it's listening again. Show an appropriate toast based
     * on the outcome — silent success would leave the user unsure if
     * anything happened.
     *
     * Service startup is async and can take 2-4 seconds (NanoHTTPD
     * binding the socket, USB reacquire, etc.). We retry up to 6 times
     * over ~6 seconds rather than giving up after a single attempt.
     */
    private fun verifyReconnectSucceeded() {
        Thread {
            var ok = false
            var lastError: String? = null
            for (attempt in 1..6) {
                try {
                    val url = java.net.URL("http://127.0.0.1:${settings.httpPort}/health")
                    val conn = url.openConnection() as java.net.HttpURLConnection
                    conn.requestMethod = "GET"
                    conn.connectTimeout = 1_500
                    conn.readTimeout = 1_500
                    val code = conn.responseCode
                    conn.disconnect()
                    if (code in 200..299) {
                        ok = true
                        break
                    }
                    lastError = "HTTP $code"
                } catch (e: Exception) {
                    lastError = e.javaClass.simpleName + ": " + (e.message ?: "")
                }
                // Don't sleep after the final attempt.
                if (attempt < 6) {
                    try {
                        Thread.sleep(1_000)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
            runOnUiThread {
                if (ok) {
                    toast(getString(R.string.toast_reconnect_succeeded))
                } else {
                    longToast(getString(R.string.error_reconnect_failed))
                }
            }
        }.start()
    }

    /**
     * Issue a test label by hitting the bridge's /test endpoint over
     * loopback. We deliberately don't print directly through a transient
     * driver — that would race with the live service's print queue on
     * the same USB endpoint, producing garbled output if the user
     * happens to be printing from AlpacaBOS at the same moment.
     */
    private fun testPrint() {
        Thread {
            try {
                val url = java.net.URL("http://127.0.0.1:${settings.httpPort}/test")
                val conn = url.openConnection() as java.net.HttpURLConnection
                conn.requestMethod = "POST"
                // Connect timeout: be generous because the service may
                // have just been (re)started and is still binding the
                // socket. 5s is well above empirical worst-case startup.
                conn.connectTimeout = 5_000
                // Read timeout: bridge's SYNC_WAIT_MS is 8s; if a job is
                // still running after that it returns 202 Accepted with
                // ok:true. So 20s gives plenty of margin.
                conn.readTimeout = 20_000
                conn.doOutput = true
                conn.outputStream.use { /* empty body */ }
                val code = conn.responseCode
                val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.use { it.readText() } ?: ""
                runOnUiThread {
                    if (code in 200..299) {
                        val (text, _) = friendlySuccessMessage(body)
                        longToast(text)
                    } else {
                        longToast(friendlyErrorMessage(code, body))
                    }
                }
            } catch (e: Exception) {
                // Connection-level failure. Surface the exception class
                // name so we can distinguish ConnectException (port not
                // open), SocketTimeoutException (bridge hung), etc. when
                // diagnosing in the field.
                val detail = "${e.javaClass.simpleName}: ${e.message ?: "no detail"}"
                runOnUiThread {
                    longToast(getString(R.string.error_bridge_unreachable_with_detail, detail))
                }
            }
        }.start()
    }

    /**
     * Translate a /test 2xx response into a user-friendly toast string.
     *
     * Even on a 2xx HTTP status, the print job itself can have failed —
     * `ok:false` means the worker tried to print but the printer refused
     * the data (e.g. paper out, head open). We surface that distinction
     * because "200 OK" doesn't mean "you got a label out the front."
     *
     * @return Pair of (toast text, isError). isError=true means the toast
     *   should use LENGTH_LONG so the user has time to read a fuller
     *   sentence about what went wrong.
     */
    private fun friendlySuccessMessage(body: String): Pair<String, Boolean> {
        val jobOk: Boolean
        val message: String?
        val labelsPrinted: Int
        val labelsAttempted: Int
        try {
            val obj = org.json.JSONObject(body)
            jobOk = obj.optBoolean("ok", true)
            message = obj.optString("message", "").takeIf { it.isNotBlank() }
            labelsPrinted = obj.optInt("labels_printed", 0)
            labelsAttempted = obj.optInt("labels_attempted", 0)
        } catch (_: Exception) {
            return getString(R.string.toast_test_submitted) to false
        }

        return when {
            // Job succeeded AND printed at least one label.
            jobOk && labelsPrinted > 0 -> getString(R.string.toast_test_succeeded) to false
            // Job submitted but still queued (we got 202 Accepted before
            // the worker finished).
            jobOk && labelsAttempted == 0 -> getString(R.string.toast_test_submitted) to false
            // ok:true but nothing printed — show progress.
            jobOk -> getString(R.string.toast_test_partial, labelsPrinted, labelsAttempted) to false
            // ok:false from the worker even though HTTP was 2xx — most
            // commonly a hardware issue (paper, head, ribbon).
            else -> {
                val text = when {
                    message != null && looksLikePrinterHardwareError(message) ->
                        getString(R.string.error_printer_hardware)
                    message != null -> message
                    else -> getString(R.string.error_printer_hardware)
                }
                text to true
            }
        }
    }

    /**
     * Translate a /test error response into a user-friendly toast string.
     *
     * The bridge returns errors as JSON. The shape varies depending on
     * which code path produced the error:
     *   - Validation/auth errors:  {"error": "<short_code>", "message": "<detail>"}
     *   - Job failures:            {"job_id":"...", "ok": false, "message": "<detail>", ...}
     *
     * We map known short codes to localized strings. For anything else,
     * we surface the server's message field directly. If parsing fails
     * entirely (response wasn't JSON), we show a generic error rather
     * than dumping raw bytes into a toast.
     */
    private fun friendlyErrorMessage(httpCode: Int, body: String): String {
        // Use real JSON parsing instead of regex so escaped quotes,
        // nested objects, and unicode escapes don't break us. If the
        // response isn't JSON at all (e.g. an HTML 502 from a proxy),
        // JSONObject throws and we fall through to the generic error.
        val errorCode: String?
        val message: String?
        try {
            val obj = org.json.JSONObject(body)
            errorCode = obj.optString("error", "").takeIf { it.isNotBlank() }
            message = obj.optString("message", "").takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            return getString(R.string.error_generic, httpCode)
        }

        return when (errorCode) {
            "no_printer", "printer_not_connected" -> getString(R.string.error_no_printer)
            "permission_denied" -> getString(R.string.error_no_permission)
            "queue_full" -> getString(R.string.error_queue_full)
            "invalid_request" -> getString(R.string.error_invalid_request)
            else -> {
                // No mapped error code — show the server's message field
                // verbatim if it has one. This is the path for job failures
                // like "Failed after 3 attempts: USB transfer error" which
                // typically indicate the printer is out of paper, head is
                // open, ribbon out, or USB cable issue.
                if (!message.isNullOrBlank()) {
                    // Heuristic: USB transfer failures most commonly mean
                    // paper / head / ribbon issues. Surface a more helpful
                    // hint than the raw exception text.
                    if (looksLikePrinterHardwareError(message)) {
                        getString(R.string.error_printer_hardware)
                    } else {
                        message
                    }
                } else {
                    getString(R.string.error_generic, httpCode)
                }
            }
        }
    }

    /**
     * Best-effort detection of "printer is connected via USB but can't
     * physically print" errors. These all manifest as USB write or bulk
     * transfer failures from our perspective, because TSPL is fire-and-
     * forget; the printer can't tell us "I'm out of paper" through the
     * data channel. So we infer it from the exception message pattern.
     */
    private fun looksLikePrinterHardwareError(message: String): Boolean {
        val lower = message.lowercase()
        return "usb transfer" in lower
            || "bulk transfer" in lower
            || "failed after" in lower  // PrintQueue's retry-exhaustion message
            || "write failed" in lower
            || "endpoint" in lower
    }

    private fun toast(s: String) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    }

    private fun longToast(s: String) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show()
    }

    companion object {
        private const val REFRESH_INTERVAL_MS = 2_000L
    }
}
