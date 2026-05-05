package com.alpacabos.printbridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.alpacabos.printbridge.settings.PrinterSettings

/**
 * Starts the print bridge service when:
 *   - the device finishes booting (BOOT_COMPLETED) and the user has
 *     opted in via [PrinterSettings.startOnBoot]; or
 *   - the SP310 is plugged in (USB_DEVICE_ATTACHED) — the manifest
 *     filter ensures we only get woken when a TSPL printer attaches,
 *     not for every USB device.
 *
 * Both cases call [PrintBridgeService.start], which is idempotent: if
 * the service is already running it just returns.
 */
class StartupReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        Log.i(TAG, "Received broadcast: $action")
        when (action) {
            Intent.ACTION_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",  // HTC, some Samsungs
            -> {
                if (PrinterSettings(context).startOnBoot) {
                    PrintBridgeService.start(context)
                } else {
                    Log.i(TAG, "Auto-start disabled in settings — skipping boot launch")
                }
            }
            "android.hardware.usb.action.USB_DEVICE_ATTACHED" -> {
                // The matching device-filter is in res/xml/usb_device_filter.xml;
                // by the time we receive this we know a TSPL printer is on the wire.
                PrintBridgeService.start(context)
            }
        }
    }

    companion object {
        private const val TAG = "StartupReceiver"
    }
}
