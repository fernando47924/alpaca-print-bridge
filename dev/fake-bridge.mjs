// Fake AlpacaBOS Print Bridge — dev-only stand-in for the real Android app.
//
// Run on your dev machine to make the React UI behave as if a tablet with
// the bridge and an SP310 were attached. The /print endpoint just logs the
// payload instead of actually printing.
//
//   node fake-bridge.mjs
//
// Then open AlpacaBOS in the browser on the SAME machine. The pill
// "Printer ready" should appear in the Print Price Tags dialog header,
// and a "Direct Print" button should show up next to the PDF button.

import { createServer } from "node:http";

const PORT = 9100;

// Toggle these to test different UI states without restarting:
//   true,  true  → "Printer ready" pill (green) + Direct Print button
//   true,  false → "Printer offline" pill (grey), no Direct Print button
//   false, _     → no pill, no button (same as bridge not installed)
let bridgeUp = true;
let printerConnected = true;

const cors = (res, origin) => {
  res.setHeader("Access-Control-Allow-Origin", origin || "*");
  res.setHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
  res.setHeader("Access-Control-Allow-Headers", "Content-Type");
};

const json = (res, status, body) => {
  res.writeHead(status, { "Content-Type": "application/json" });
  res.end(JSON.stringify(body));
};

const server = createServer((req, res) => {
  cors(res, req.headers.origin);
  if (req.method === "OPTIONS") return res.end();

  if (!bridgeUp) {
    res.socket?.destroy(); // simulate connection refused
    return;
  }

  if (req.url === "/health" && req.method === "GET") {
    return json(res, 200, {
      ok: true,
      version: "fake-1.0.0",
      printer_connected: printerConnected,
      queue_depth: 0,
      printer: printerConnected
        ? {
            device_name: "/fake/usb/sp310",
            vendor_id: "0x0483",
            product_id: "0x5743",
            manufacturer: "iDPRT (fake)",
            product: "SP310",
          }
        : undefined,
    });
  }

  if (req.url === "/print" && req.method === "POST") {
    let body = "";
    req.on("data", (c) => (body += c));
    req.on("end", () => {
      console.log("\n--- /print received ---");
      try {
        const parsed = JSON.parse(body);
        console.log(JSON.stringify(parsed, null, 2));
        const total = (parsed.labels ?? []).reduce(
          (s, l) => s + (l.quantity ?? 1),
          0,
        );
        return json(res, 200, {
          job_id: `fake-${Date.now()}`,
          ok: true,
          message: "Printed (fake)",
          labels_attempted: total,
          labels_printed: total,
        });
      } catch (e) {
        return json(res, 400, { ok: false, message: e.message });
      }
    });
    return;
  }

  return json(res, 404, { error: "not found", path: req.url });
});

server.listen(PORT, "127.0.0.1", () => {
  console.log(`Fake bridge listening on http://127.0.0.1:${PORT}`);
  console.log(`  bridgeUp=${bridgeUp}  printerConnected=${printerConnected}`);
  console.log("Edit the variables at the top of this file to toggle UI states.");
});
