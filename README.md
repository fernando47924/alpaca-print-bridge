# AlpacaBOS Print Bridge

Native Android app that lets the AlpacaBOS web client print barcode price
tags to a USB-attached **iDPRT SP310** (or any other TSPL-compatible
thermal label printer) without going through the browser's PDF flow.

**Developer**: Visha Thakur

---

## How it fits into AlpacaBOS

```
+-----------------------+     POST /print     +-----------------------+
|  AlpacaBOS web app    |  ───────────────▶   |  alpaca-print-bridge  |
|  (browser on tablet)  |  ◀───────────────   |  (foreground service) |
+-----------------------+      JSON result    +-----------+-----------+
                                                          │
                                                  USB OTG │ TSPL bytes
                                                          ▼
                                              +---------------------+
                                              |   iDPRT SP310       |
                                              +---------------------+
```

The bridge runs as a foreground service on the same tablet as the
AlpacaBOS web client. It binds an HTTP server to `127.0.0.1:9100` (the
IANA-registered raw print port) and exposes a small REST API. The web
client detects the bridge via a periodic `GET /health` and, when present,
displays a "Direct Print" button that bypasses the PDF download flow.

When the bridge is not installed or the printer is unplugged, the web
client falls back to the existing PDF flow with no user-visible change.

---

## Architecture decisions

### Why not the iDPRT Android SDK?

The official SDK is a thin Java wrapper around the public TSPL/TSPL2 byte
protocol. Using it would mean:

- closed-source AAR with no published source
- printer lock-in (the SDK is hard-coded to iDPRT VID/PID pairs)
- nothing to unit-test (the SDK swallows the bytes it sends)

We implement TSPL directly in `tspl/TsplCommand.kt` (~200 lines, fully
unit-tested). This gives us:

- Free support for TSC, Munbyn, Rongta, and any other TSPL printer
- A pure-Kotlin codebase that runs on the JVM for tests
- ~80KB total dependency footprint (just NanoHTTPD)

If a future printer needs a different protocol (ESC/POS for receipt
printers, ZPL for Zebra label printers), we'd add a sibling module under
`com.alpacabos.printbridge.escpos` / `.zpl` and keep the same HTTP API.

### Why an HTTP server, not WebUSB or a custom URI scheme?

- **WebUSB** requires Chrome flags and an HTTPS origin, and doesn't work
  in stock Android WebView. Most retail tablets use the system browser.
- **Custom URI schemes** (`alpacaprint://`) can't return a response, so
  the web app has no way to know whether a print succeeded.
- **Localhost HTTP** is the de facto standard for browser→native USB
  bridges. Plaid, Stripe Terminal, and Square Reader all do this.

The server binds explicitly to `127.0.0.1`, never `0.0.0.0`, so the
printer is never exposed on the local Wi-Fi network.

### Why a foreground service?

Android kills background services aggressively (especially Samsung,
Xiaomi, OnePlus). A bridge that stops working when the tablet's been
idle for 5 minutes is worse than no bridge at all. A `connectedDevice`
foreground service is the documented path for USB peripheral apps and
keeps the bridge alive whenever AlpacaBOS is in use.

---

## HTTP API

All requests/responses are JSON. CORS allows `localhost`, `127.0.0.1`,
`file://`, `capacitor://`, and `ionic://` origins by default; toggle
"Allow non-localhost requests" in the bridge app's Settings to permit
the AlpacaBOS cloud origin (e.g. `https://app.alpacasites.com`) when
the web client is served over the network.

### `GET /health`

Liveness + status probe. Cheap (under 1ms), called every 3 seconds by
the React client.

```json
{
  "ok": true,
  "version": "1.0.0",
  "printer_connected": true,
  "queue_depth": 0,
  "printer": {
    "device_name": "/dev/bus/usb/001/004",
    "vendor_id": "0x0483",
    "product_id": "0x5743",
    "manufacturer": "iDPRT",
    "product": "SP310"
  }
}
```

### `GET /printer`

Detailed printer info plus a TSPL status query. Returns 404 if no
printer is connected.

```json
{
  "device_name": "/dev/bus/usb/001/004",
  "vendor_id": "0x0483",
  "product_id": "0x5743",
  "manufacturer": "iDPRT",
  "product": "SP310",
  "status": "Ready",
  "ready": true
}
```

`status` can be `Ready`, `Out of paper`, `Print head open`, `Paper jam`,
`Paused`, or `Printing`. Older firmware doesn't reply to status queries
— if `status`/`ready` are missing, treat it as "unknown but probably ok."

### `POST /print`

Enqueue a print job. Returns 200 with the result if the job completes
within ~8 seconds, 202 with a job_id if it's still queued (poll
`/jobs/:id` for status). Returns 4xx on invalid JSON, 5xx on printer
errors that exhausted retries.

Request:

```json
{
  "labels": [
    {
      "item_name": "Garden Mulch",
      "price": "12.95",
      "sku": "MLCH12",
      "barcode": "MLCH12",
      "barcode_format": "CODE128",
      "quantity": 1
    }
  ],
  "tag_size": "2x1",
  "options": {
    "density": 8,
    "speed": 4,
    "gap_mm": 2.0
  }
}
```

Response:

```json
{
  "job_id": "8e3a-...",
  "ok": true,
  "message": "Printed",
  "labels_attempted": 1,
  "labels_printed": 1
}
```

**Field reference**

| Field            | Type    | Required | Notes                                                             |
|------------------|---------|----------|-------------------------------------------------------------------|
| `item_name`      | string  | yes      | Truncated/wrapped to fit. UTF-8 OK but only ASCII renders well.   |
| `price`          | string  | no       | Kept as string to preserve `12.95` vs `12.9`. `$` prefix optional.|
| `sku`            | string  | no       | Rendered below the barcode in small text.                         |
| `barcode`        | string  | no       | Encoded into the barcode/QR. Omit to skip the barcode.            |
| `barcode_format` | enum    | no       | `CODE128` (default), `CODE39`, `EAN8`, `EAN13`, `UPCA`, `QR`.     |
| `quantity`       | int     | no       | Number of copies. Defaults to 1. Sent as the TSPL `PRINT N` count. |
| `tag_size`       | enum    | no       | `1x1`, `2x1` (default), `2x2`, `3x1`. Inches.                     |
| `options.density`| int 0-15| no       | Print darkness. Falls back to user setting (default 8).           |
| `options.speed`  | int 2-5 | no       | Inches per second. Falls back to user setting (default 4).        |
| `options.gap_mm` | float   | no       | Gap between labels. Falls back to user setting (default 2.0mm).   |

### `GET /jobs/:id`

Status of an asynchronously-queued job.

```json
{
  "job_id": "8e3a-...",
  "state": "DONE",
  "message": "Printed",
  "labels_attempted": 5,
  "labels_printed": 5,
  "last_updated_ms": 1730145000000
}
```

`state` is one of: `QUEUED`, `PRINTING`, `RETRYING`, `DONE`, `FAILED`,
`DROPPED`.

### `POST /test`

Print a built-in single-label test pattern. Used by the bridge UI's
"Test print" button. Same response shape as `/print`.

---

## Building and running

### Prerequisites

- Android Studio Hedgehog (2023.1.1) or newer
- JDK 17
- An Android tablet with USB OTG support (most retail POS hardware
  qualifies; check `pm has-feature android.hardware.usb.host`)

### First-time setup

The Gradle wrapper jar is not committed (per `.gitignore`). Bootstrap it:

```bash
cd alpaca-print-bridge
gradle wrapper --gradle-version 8.7
```

Then build:

```bash
./gradlew assembleDebug
# APK lands in app/build/outputs/apk/debug/app-debug.apk
```

For a release build, set up signing in `keystore.properties` (not
committed) and:

```bash
./gradlew assembleRelease
```

### Running the unit tests

```bash
./gradlew test
```

Tests cover the TSPL byte-stream builder and the label renderer. They
run on the JVM with no Android dependency, so they're fast and
deterministic.

---

## Installing on a tablet

1. Sideload the APK (`adb install app-debug.apk`) or distribute via your
   MDM of choice.
2. Plug the SP310 into the tablet via USB-OTG.
3. The "AlpacaBOS Print Bridge" app launches automatically thanks to
   the manifest's `USB_DEVICE_ATTACHED` filter.
4. Tap "Allow" on the system permission dialog when asked.
5. Open AlpacaBOS in the tablet's browser. The "Print Price Tags" dialog
   will show a green "Printer ready" pill, and a "Direct Print" button
   appears next to the existing PDF print button.

The bridge auto-starts on subsequent boots if "Start automatically on
boot" is enabled in Settings (default: on).

---

## Adding a new printer model

If a customer reports their TSPL printer isn't being detected, two
edits are needed:

1. **Manifest USB filter** — add a `<usb-device>` line to
   `app/src/main/res/xml/usb_device_filter.xml`. Note that the IDs are
   in **decimal**, not hex. `0x0483` becomes `1155`.

2. **Driver allowlist** — add the (vendorId, productId) pair to
   `KNOWN_PRINTERS` in `Sp310UsbDriver.kt`.

The driver also has fallback heuristics (USB printer class, vendor-spec
class with bulk-OUT) that catch most TSPL printers without an explicit
allowlist entry, but adding the pair makes detection deterministic.

To capture the IDs of an unrecognized printer:

```bash
adb shell dumpsys usb | grep -A 2 "vendor"
```

or open the bridge app's main screen — it logs the VID/PID of any
attached device to logcat at `Sp310UsbDriver`.

---

## Settings

Persisted in `SharedPreferences` (`alpaca_print_bridge.xml`).

| Setting                           | Default | Effect                                              |
|-----------------------------------|---------|-----------------------------------------------------|
| HTTP port                         | 9100    | Port the bridge listens on. Restarts service.       |
| Default label size                | 2x1     | Used when a request doesn't specify `tag_size`.     |
| Print darkness                    | 8       | TSPL `DENSITY`. 0 = lightest, 15 = darkest.         |
| Print speed                       | 4       | TSPL `SPEED` in ips. 2-5 supported by SP310.        |
| Gap between labels (mm)           | 2.0     | TSPL `GAP`. Most die-cut stock is 2-3mm.            |
| Allow non-localhost requests      | off     | Set to on if AlpacaBOS is served from a remote URL. |
| Start automatically on boot       | on      | Triggers the foreground service from BOOT_COMPLETED.|

---

## Security

- The HTTP server binds to `127.0.0.1` only — never reachable on the
  network from another device.
- CORS allowlist limits which web origins can call the bridge. The
  default allows localhost / file / Capacitor only; cloud origins
  require the user to explicitly opt in via Settings.
- No card data, customer PII, or auth tokens are accepted by the
  bridge. The largest payload is a label batch (item name, price, SKU).
- The bridge does not write to any external storage; all state lives in
  `SharedPreferences`.

---

## Troubleshooting

### "No printer detected" but the SP310 is plugged in

- Confirm the tablet supports USB host mode. Some cheap tablets only
  have USB-C charging without OTG.
- Try a different USB-OTG adapter or cable. Power-only cables are
  surprisingly common.
- Check `dumpsys usb` for the device. If it doesn't appear, the kernel
  isn't enumerating it — typically a hardware issue.
- If it appears but the bridge says no printer, capture the VID/PID
  and add it to the allowlist (see "Adding a new printer model").

### Test prints work, real prints don't

- Verify the JSON payload validates against the schema above. Common
  issues: numeric `price` (should be string), missing `tag_size`.
- Check the bridge notification — it shows the last job message.
- Pull logcat with `adb logcat -s PrintBridgeService PrintQueue
  Sp310UsbDriver BridgeHttpServer`.

### Labels print but barcode doesn't scan

- Try a different barcode format. EAN13 needs 12-13 digits exactly.
- Increase `density` to 10-12 for darker bars.
- Check label stock orientation — if the tag is upside-down, rotate by
  flipping `direction` in `LabelRenderer.kt` or by feeding the roll the
  other way.

---

## Roadmap

Items deliberately out of scope for v1, in rough priority order:

- Bluetooth printer support (SP410-BT, SP320E-BT). Same TSPL protocol;
  needs a `BluetoothTsplDriver` that swaps `bulkTransfer` for
  `BluetoothSocket.outputStream`.
- Wi-Fi network printer support (the bridge becomes optional for those).
- Multi-printer setups (kitchen + label, etc.). Requires the API to
  accept a `printer_id` and the bridge to manage multiple connections.
- Per-customer label templates stored on the AlpacaBOS server and
  pulled on demand. Today the layouts are baked into `LabelRenderer`.
- ESC/POS receipt printer support. Same architecture, different
  protocol module.
