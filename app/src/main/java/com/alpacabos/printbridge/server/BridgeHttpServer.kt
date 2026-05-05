package com.alpacabos.printbridge.server

import android.util.Log
import com.alpacabos.printbridge.label.LabelRequest
import com.alpacabos.printbridge.label.PrintResult
import com.alpacabos.printbridge.queue.JobState
import com.alpacabos.printbridge.queue.PrintQueue
import com.alpacabos.printbridge.settings.PrinterSettings
import com.alpacabos.printbridge.usb.Sp310UsbDriver
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Localhost HTTP server the AlpacaBOS web app POSTs to.
 *
 * Why an HTTP server instead of WebUSB or a custom URI scheme?
 *   - WebUSB requires Chrome-only origin trial flags and an HTTPS origin;
 *     it doesn't work on stock Android WebView.
 *   - Custom URI schemes (alpacaprint://) can't return a response, so
 *     the web app has no way to know whether a print succeeded.
 *   - A localhost HTTP server is the de facto standard for browser→native
 *     bridges (Plaid, Stripe Terminal, Square Reader SDK all use this).
 *
 * Endpoints:
 *   GET    /health        → { ok, version, printer_connected, queue_depth }
 *   GET    /printer       → printer info or 404 if not connected
 *   POST   /print         → enqueue and (optionally) wait for result
 *   POST   /test          → print a built-in test label
 *   GET    /jobs          → list all known jobs (queued + recent history)
 *   GET    /jobs/:id      → job status by id
 *   DELETE /jobs/:id      → cancel a queued job, or remove a terminal entry
 *   DELETE /jobs          → cancel all queued + clear all history
 *
 * CORS: We allow null origins (Android WebView), file://, and localhost.
 * If the AlpacaBOS web app is served from the cloud (typical SaaS case),
 * the user enables [PrinterSettings.allowAnyOrigin] so the cloud origin
 * can reach the bridge from the same tablet's browser.
 */
class BridgeHttpServer(
    private val port: Int,
    private val driver: Sp310UsbDriver,
    private val queue: PrintQueue,
    private val settings: PrinterSettings,
    private val versionName: String,
) : NanoHTTPD("127.0.0.1", port) {

    /**
     * NanoHTTPD binds to the given hostname; "127.0.0.1" restricts the
     * server to loopback so the printer isn't accidentally exposed on
     * the local Wi-Fi network. WebView requests from the same device hit
     * this fine because they go through the OS network stack.
     */

    override fun serve(session: IHTTPSession): Response {
        val origin = session.headers["origin"] ?: ""
        val originAllowed = isOriginAllowed(origin)

        // Preflight
        if (session.method == Method.OPTIONS) {
            return corsResponse(newFixedLengthResponse(""), origin, originAllowed)
        }

        if (!originAllowed) {
            return corsResponse(
                newFixedLengthResponse(
                    Response.Status.FORBIDDEN, "application/json",
                    """{"error":"Origin not allowed: $origin"}""",
                ),
                origin, originAllowed = false,
            )
        }

        val response = try {
            route(session)
        } catch (e: Exception) {
            Log.e(TAG, "Request handler crashed", e)
            jsonResponse(Response.Status.INTERNAL_ERROR, mapOf(
                "error" to "Internal error",
                "message" to (e.message ?: "unknown"),
            ))
        }
        return corsResponse(response, origin, originAllowed)
    }

    private fun route(session: IHTTPSession): Response {
        val uri = session.uri.trimEnd('/')
        return when {
            session.method == Method.GET && uri == "/health" -> handleHealth()
            session.method == Method.GET && uri == "/printer" -> handlePrinter()
            session.method == Method.POST && uri == "/print" -> handlePrint(session)
            session.method == Method.POST && uri == "/test" -> handleTestPrint()
            session.method == Method.GET && uri == "/jobs" -> handleListJobs()
            session.method == Method.GET && uri.startsWith("/jobs/") -> handleJobStatus(uri.removePrefix("/jobs/"))
            session.method == Method.DELETE && uri == "/jobs" -> handleClearAll()
            session.method == Method.DELETE && uri.startsWith("/jobs/") -> handleDeleteJob(uri.removePrefix("/jobs/"))
            session.method == Method.GET && uri == "/preview/latest" -> handlePreviewLatest()
            session.method == Method.GET && uri == "/preview/list" -> handlePreviewList()
            session.method == Method.GET && uri.startsWith("/preview/job/") ->
                handlePreviewByJob(uri.removePrefix("/preview/job/"))
            else -> jsonResponse(Response.Status.NOT_FOUND, mapOf("error" to "Not found", "path" to uri))
        }
    }

    // ---------- Endpoints ----------

    private fun handleHealth(): Response {
        val device = driver.connectedDevice()
        return jsonResponse(Response.Status.OK, buildMap {
            put("ok", true)
            put("version", versionName)
            put("printer_connected", device != null)
            put("queue_depth", queue.queueDepth())
            if (device != null) {
                put("printer", buildMap {
                    put("device_name", device.deviceName)
                    put("vendor_id", "0x%04X".format(device.vendorId))
                    put("product_id", "0x%04X".format(device.productId))
                    put("manufacturer", device.manufacturerName ?: "")
                    put("product", device.productName ?: "")
                })
            }
        })
    }

    private fun handlePrinter(): Response {
        val device = driver.connectedDevice()
            ?: return jsonResponse(Response.Status.NOT_FOUND, mapOf(
                "error" to "No printer connected",
                "hint" to "Plug in the SP310 over USB-OTG and grant permission in the bridge app.",
            ))
        val status = driver.queryStatus()
        return jsonResponse(Response.Status.OK, buildMap {
            put("device_name", device.deviceName)
            put("vendor_id", "0x%04X".format(device.vendorId))
            put("product_id", "0x%04X".format(device.productId))
            put("manufacturer", device.manufacturerName ?: "")
            put("product", device.productName ?: "")
            if (status != null) {
                put("status", status.describe())
                put("ready", status.isReady)
            }
        })
    }

    private fun handlePrint(session: IHTTPSession): Response {
        val body = readBody(session)
        if (body.isBlank()) {
            return jsonResponse(Response.Status.BAD_REQUEST, mapOf("error" to "Empty body"))
        }
        val request = try {
            LabelRequest.fromJson(body)
        } catch (e: JSONException) {
            return jsonResponse(Response.Status.BAD_REQUEST, mapOf(
                "error" to "Invalid JSON", "message" to (e.message ?: ""),
            ))
        } catch (e: IllegalArgumentException) {
            return jsonResponse(Response.Status.BAD_REQUEST, mapOf(
                "error" to "Invalid request", "message" to (e.message ?: ""),
            ))
        }

        val jobId = queue.submit(request)
        // Synchronous-ish response: the AlpacaBOS UX is "click button → toast",
        // so we wait briefly for the job to finish. If it doesn't finish in
        // [SYNC_WAIT_MS] we return ACCEPTED and the client polls /jobs/:id.
        val finalStatus = waitForCompletion(jobId, SYNC_WAIT_MS)
        return if (finalStatus != null) {
            val result = queue.toResult(finalStatus)
            jsonResponse(
                if (result.ok) Response.Status.OK else Response.Status.INTERNAL_ERROR,
                resultToMap(result),
            )
        } else {
            jsonResponse(Response.Status.ACCEPTED, mapOf(
                "job_id" to jobId,
                "ok" to true,
                "message" to "Job queued. Poll /jobs/$jobId for status.",
            ))
        }
    }

    private fun handleTestPrint(): Response {
        val testJson = """
            {
              "labels": [
                {"item_name": "Test Label", "price": "9.99",
                 "sku": "TEST-001", "barcode": "TEST001",
                 "barcode_format": "CODE128", "quantity": 1}
              ],
              "tag_size": "${settings.defaultTagSize.label}"
            }
        """.trimIndent()
        val request = LabelRequest.fromJson(testJson)
        val jobId = queue.submit(request)
        val finalStatus = waitForCompletion(jobId, SYNC_WAIT_MS)
        return if (finalStatus != null) {
            jsonResponse(
                if (finalStatus.state == JobState.DONE) Response.Status.OK else Response.Status.INTERNAL_ERROR,
                resultToMap(queue.toResult(finalStatus)),
            )
        } else {
            jsonResponse(Response.Status.ACCEPTED, mapOf("job_id" to jobId, "ok" to true))
        }
    }

    private fun handleJobStatus(jobId: String): Response {
        val s = queue.statusOf(jobId)
            ?: return jsonResponse(Response.Status.NOT_FOUND, mapOf("error" to "Unknown job", "job_id" to jobId))
        return jsonResponse(Response.Status.OK, mapOf(
            "job_id" to s.jobId,
            "state" to s.state.name,
            "message" to s.message,
            "labels_attempted" to s.labelsAttempted,
            "labels_printed" to s.labelsPrinted,
            "last_updated_ms" to s.lastUpdatedMs,
        ))
    }

    /**
     * List all known jobs (queued, in-progress, and recent history).
     * Used by the bridge app's Queue screen and could be used by
     * AlpacaBOS to surface queue state to operators.
     */
    private fun handleListJobs(): Response {
        val jobs = queue.listJobs().map { s ->
            mapOf(
                "job_id" to s.jobId,
                "state" to s.state.name,
                "message" to s.message,
                "labels_attempted" to s.labelsAttempted,
                "labels_printed" to s.labelsPrinted,
                "last_updated_ms" to s.lastUpdatedMs,
            )
        }
        return jsonResponse(Response.Status.OK, mapOf(
            "ok" to true,
            "count" to jobs.size,
            "jobs" to jobs,
        ))
    }

    /**
     * Delete a job. For QUEUED jobs this cancels them (removes from
     * the deque before they can print); for terminal-state jobs (DONE/
     * FAILED/etc.) this just removes the history entry. PRINTING jobs
     * cannot be cancelled and return 409 Conflict.
     */
    private fun handleDeleteJob(jobId: String): Response {
        val current = queue.statusOf(jobId)
            ?: return jsonResponse(Response.Status.NOT_FOUND, mapOf("error" to "Unknown job", "job_id" to jobId))

        return when (current.state) {
            JobState.PRINTING, JobState.RETRYING -> jsonResponse(
                Response.Status.CONFLICT,
                mapOf(
                    "error" to "job_in_progress",
                    "message" to "Job is currently printing and cannot be cancelled.",
                    "job_id" to jobId,
                ),
            )
            JobState.QUEUED -> {
                queue.cancelJob(jobId)
                jsonResponse(Response.Status.OK, mapOf(
                    "ok" to true,
                    "action" to "cancelled",
                    "job_id" to jobId,
                ))
            }
            // Terminal states: just drop from history.
            else -> {
                queue.removeJob(jobId)
                jsonResponse(Response.Status.OK, mapOf(
                    "ok" to true,
                    "action" to "removed",
                    "job_id" to jobId,
                ))
            }
        }
    }

    /**
     * Clear the entire queue: cancel all queued jobs and remove all
     * terminal-state history entries. The currently-printing job (if
     * any) continues to completion — interrupting USB mid-write is
     * unsafe.
     */
    private fun handleClearAll(): Response {
        val affected = queue.clearAll()
        return jsonResponse(Response.Status.OK, mapOf(
            "ok" to true,
            "affected" to affected,
        ))
    }

    // ---------- preview endpoints ----------

    /**
     * Serve the most recent preview as a PNG. Returns 404 if no
     * previews have been generated yet (e.g. just after install,
     * before the first print).
     */
    private fun handlePreviewLatest(): Response {
        val entry = com.alpacabos.printbridge.preview.PreviewRegistry.latest()
            ?: return jsonResponse(Response.Status.NOT_FOUND, mapOf("error" to "No previews yet"))
        return pngResponse(entry.bitmap)
    }

    /**
     * Serve the preview for a specific job_id. Returns 404 if the job
     * preview was never generated (job too old / evicted from the
     * 20-entry registry).
     */
    private fun handlePreviewByJob(jobId: String): Response {
        val entry = com.alpacabos.printbridge.preview.PreviewRegistry.byJobId(jobId)
            ?: return jsonResponse(Response.Status.NOT_FOUND, mapOf(
                "error" to "Preview not found",
                "job_id" to jobId,
            ))
        return pngResponse(entry.bitmap)
    }

    /**
     * List all available previews as JSON. Used by the preview UI to
     * show a browsable history.
     */
    private fun handlePreviewList(): Response {
        val entries = com.alpacabos.printbridge.preview.PreviewRegistry.all()
        val list = entries.map { e ->
            mapOf(
                "job_id" to e.jobId,
                "tag_size" to e.tagSize.label,
                "template_id" to (e.templateId ?: ""),
                "item_name" to e.item.itemName,
                "price" to (e.item.price ?: ""),
                "sku" to (e.item.sku ?: ""),
                "created_ms" to e.createdMs,
                "preview_url" to "/preview/job/${e.jobId}",
            )
        }
        return jsonResponse(Response.Status.OK, mapOf(
            "ok" to true,
            "count" to entries.size,
            "previews" to list,
        ))
    }

    /**
     * Encode a Bitmap as PNG and return as an image/png response.
     * NanoHTTPD wants an InputStream, so we compress to a byte array
     * and wrap it.
     */
    private fun pngResponse(bitmap: android.graphics.Bitmap): Response {
        val baos = java.io.ByteArrayOutputStream()
        bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, baos)
        val bytes = baos.toByteArray()
        val response = newFixedLengthResponse(
            Response.Status.OK,
            "image/png",
            java.io.ByteArrayInputStream(bytes),
            bytes.size.toLong(),
        )
        // Don't cache previews — they update as the user prints.
        response.addHeader("Cache-Control", "no-store")
        return response
    }

    // ---------- helpers ----------

    /**
     * Block until the job reaches a terminal state or [maxWaitMs] elapses.
     * Returns null on timeout (caller treats as 202 Accepted). Polling
     * interval is fixed; the SP310 finishes most single-label jobs in
     * 200-400ms so 50ms is plenty fine-grained.
     */
    private fun waitForCompletion(jobId: String, maxWaitMs: Long): com.alpacabos.printbridge.queue.JobStatus? {
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (System.currentTimeMillis() < deadline) {
            val s = queue.statusOf(jobId)
            if (s != null && (
                s.state == JobState.DONE ||
                s.state == JobState.FAILED ||
                s.state == JobState.DROPPED ||
                s.state == JobState.CANCELLED
            )) {
                return s
            }
            try {
                Thread.sleep(50)
            } catch (_: InterruptedException) {
                return null
            }
        }
        return null
    }

    private fun resultToMap(r: PrintResult): Map<String, Any> = mapOf(
        "job_id" to r.jobId,
        "ok" to r.ok,
        "message" to r.message,
        "labels_attempted" to r.labelsAttempted,
        "labels_printed" to r.labelsPrinted,
    )

    /**
     * Origin policy:
     *   - Empty / null → allow (WebView same-origin requests omit Origin).
     *   - http(s)://localhost or 127.0.0.1 → allow.
     *   - file:// → allow (PWAs / local HTML test pages).
     *   - capacitor:// or ionic:// → allow (hybrid mobile shells).
     *   - Anything else → only if user opted in to allowAnyOrigin.
     */
    private fun isOriginAllowed(origin: String): Boolean {
        if (origin.isBlank()) return true
        if (settings.allowAnyOrigin) return true
        val lower = origin.lowercase()
        return ALLOWED_ORIGIN_PREFIXES.any { lower.startsWith(it) } ||
            lower.contains("localhost") ||
            lower.contains("127.0.0.1")
    }

    private fun corsResponse(response: Response, origin: String, originAllowed: Boolean): Response {
        // For credential-bearing requests we'd echo the origin; we don't
        // accept cookies on this server, so wildcard is fine for non-allowed
        // origins (the body already 403s anyway).
        if (originAllowed) {
            response.addHeader("Access-Control-Allow-Origin", origin.ifBlank { "*" })
        } else {
            response.addHeader("Access-Control-Allow-Origin", "null")
        }
        response.addHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        response.addHeader("Access-Control-Allow-Headers", "Content-Type, X-Alpaca-Client")
        response.addHeader("Access-Control-Max-Age", "86400")
        return response
    }

    private fun jsonResponse(status: Response.Status, body: Map<String, Any?>): Response {
        return newFixedLengthResponse(status, "application/json", mapToJson(body).toString())
    }

    @Suppress("UNCHECKED_CAST")
    private fun mapToJson(m: Map<String, Any?>): JSONObject {
        val obj = JSONObject()
        for ((k, v) in m) {
            when (v) {
                null -> obj.put(k, JSONObject.NULL)
                is Map<*, *> -> obj.put(k, mapToJson(v as Map<String, Any?>))
                is List<*> -> obj.put(k, JSONArray(v))
                else -> obj.put(k, v)
            }
        }
        return obj
    }

    private fun readBody(session: IHTTPSession): String {
        val files = HashMap<String, String>()
        // NanoHTTPD's parseBody buffers POST data into the files map. The
        // raw JSON ends up under the "postData" key. This approach works
        // for bodies under 1MB; if we ever need streaming, switch to a
        // direct read on session.inputStream.
        return try {
            session.parseBody(files)
            files["postData"] ?: ""
        } catch (e: Exception) {
            Log.w(TAG, "parseBody failed: ${e.message}")
            ""
        }
    }

    companion object {
        private const val TAG = "BridgeHttpServer"
        private const val SYNC_WAIT_MS = 8_000L
        private val ALLOWED_ORIGIN_PREFIXES = listOf(
            "http://localhost", "https://localhost",
            "http://127.0.0.1", "https://127.0.0.1",
            "file://", "capacitor://", "ionic://",
            "http://10.0.2.2", // Android emulator → host machine
        )
    }
}
