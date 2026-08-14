# Cycleway BLE — map bundle to device

The Cycleway app sends a **pre-rendered map bundle** (manifest, route overview, corridor tiles,
route polyline) plus live position updates to an ESP32 bike-computer display over BLE. The phone is
the **GATT central**; the ESP32 ("SuperVESCDisplay") is the **peripheral**.

> The previous *live map-frame streaming* harness in this directory is **obsolete** — the protocol
> changed (6-byte chunk header, typed messages, one-shot bundle). See the firmware contract below.

## The protocol / firmware contract

**[ESP32_PERIPHERAL_SPEC.md](ESP32_PERIPHERAL_SPEC.md)** is the authoritative spec: GATT layout,
chunk framing, all message bodies (MANIFEST / OVERVIEW / TILE / ROUTE / POSITION / END), reassembly,
and slippy-tile math. Implement the ESP32 peripheral against that document.

Android side (where the bundle is produced and sent):
- `android/app/src/main/java/app/organicmaps/ble/BleProtocol.java` — wire constants & layout.
- `BleMapSender.java` — BLE central: scan/connect/MTU/chunked writes.
- `RouteCorridor.java` — route polyline → set of slippy tiles (+ margin).
- `CorridorRenderer.java` — drives the map viewport + PixelCopy-captures each tile to JPEG.
- `MapBundleSession.java` — orchestrates MANIFEST → OVERVIEW → TILE\* → ROUTE → END, then POSITION.
- UI entry point: "Send map to device" button in the route plan panel (`altitude_chart_panel.xml`,
  handled in `MwmActivity.onSendMapToDevice()`).

## `ble_frame_receiver.py` (legacy)

This script implemented the old live-streaming central and **does not match the current protocol**.
Kept only for reference until a peripheral-side simulator or a bundle dump tool replaces it. For
end-to-end testing use a real ESP32 peripheral built from the spec, or `nRF Connect` to inspect GATT.
