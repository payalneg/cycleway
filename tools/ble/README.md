# Cycleway BLE map-frame streaming — test harness

The Cycleway Android app can advertise a BLE GATT service that pushes
JPEG/PNG snapshots of the current map view to a connected central
(intended for DIY ESP32-based bike computers).

This directory contains a macOS test client that connects to the phone,
subscribes to the FRAME characteristic and saves each completed frame
to disk.

## Protocol

| Role            | UUID                                       | Properties           |
| --------------- | ------------------------------------------ | -------------------- |
| Service         | `0000b13e-0000-1000-8000-00805f9b34fb`     | advertised           |
| FRAME           | `0000b13f-0000-1000-8000-00805f9b34fb`     | NOTIFY               |
| CONTROL         | `0000b140-0000-1000-8000-00805f9b34fb`     | WRITE / WRITE_NO_RSP |

Each notification is one chunk:

```
offset  size   field
  0      1     frame_id        uint8, rolling 0..255
  1      2     chunk_idx       uint16 LE, 0-based
  3      2     total_chunks    uint16 LE
  5     ...    raw JPEG / PNG bytes
```

Receiver concatenates payloads by `chunk_idx`. When `frame_id` changes,
any incomplete previous frame is dropped. Chunk payload size is
`negotiatedMTU - 3 (ATT) - 5 (chunk header)` (≈ 239 B at MTU 247,
15 B at default MTU 23).

### CONTROL commands (ASCII)

```
START                  begin streaming
STOP                   stop streaming
RES <width> <height>   e.g.  RES 420 360
INT <millis>           frame interval; clamped 250..60000
FMT JPEG | PNG         compression format
Q <0..100>             JPEG quality (default 75)
```

## Running the phone side

1. Open Cycleway on the Android phone (debug or release build from this
   tree).
2. Settings → "Stream map frames over BLE" → ON.
3. Grant the Nearby devices / Bluetooth runtime permission prompt on
   Android 12+.
4. Return to the map view (advertising/streaming starts when MwmActivity
   resumes and there is at least one subscribed central).

## Running the macOS receiver

```bash
pip install bleak pillow
# optional, for the live --show window:
pip install opencv-python numpy

python3 tools/ble/ble_frame_receiver.py
python3 tools/ble/ble_frame_receiver.py --show
python3 tools/ble/ble_frame_receiver.py --res 420 360 --interval 2000 --fmt JPEG --quality 70
```

By default it scans for service UUID `0000b13e-…` (advertised name
`Cycleway`), connects, sends `START`, and writes complete frames to
`./ble_frames/frame_NNNNN.jpg` while printing chunk-arrival stats.

`Ctrl+C` sends `STOP` and disconnects cleanly.

## Troubleshooting

* **No peripheral found during scan** — on the phone: confirm Bluetooth
  is on, the BLE toggle is enabled in Settings, the map view is in the
  foreground, runtime permissions are granted. On macOS: System Settings
  → Privacy & Security → Bluetooth → allow Terminal / your IDE.
* **`org.bluez … not paired` (Linux only)** — unrelated; this harness is
  macOS-focused but works on Linux too.
* **Chunks arriving but no frame finishes** — likely the central is
  dropping notifications. Try a larger MTU or a shorter `INT`
  (longer-spaced frames have time to drain in between).
* **`PixelCopy failed: 1`** — Android wouldn't render to bitmap. Usually
  means the map view is not yet attached / surface invalid; restart the
  activity.
