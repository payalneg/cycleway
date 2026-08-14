# SuperVESCDisplay — BLE peripheral spec (ESP32 side)

This document is the complete contract for the ESP32 firmware that receives a **pre-rendered map
bundle** plus **live position updates** from a phone running the Cycleway Android app. Use it to
generate the ESP32 code (display driver out of scope — focus on BLE reception, message reassembly,
JPEG decode, tile storage, and drawing the position marker).

The phone is the **GATT central**. The ESP32 is the **GATT peripheral**.

> **What changed vs. the old "live frame streaming" protocol:** the phone no longer streams the
> live screen. After the user plans a route and taps "Send map to device", the phone pre-renders a
> corridor of map tiles along the route and sends them once as a *bundle*
> (MANIFEST → OVERVIEW → TILE\* → ROUTE → END). During the ride it sends only small POSITION
> updates. The chunk header grew from 5 to **6 bytes** (a `msg_type` and `msg_id`), and the payload
> is now typed messages, not a single image.

## High-level flow

```
   ESP32 (peripheral)                  Phone (central)
   ──────────────────                  ──────────────
   advertise name + service     ◄──── scan filter by NAME "SuperVESCDisplay"
   accept connection            ◄──── connectGatt(LE)
   ATT_MTU response             ────► (phone requested 517)
   GATT services exposed        ◄──── discoverServices()
                                ◄──── write(SINK, chunk, WRITE_NO_RESPONSE)   // bundle
   reassemble by msg_id
   dispatch by msg_type
   store tiles / show overview
                                ◄──── write(SINK, POSITION chunk)             // live, during ride
   move position marker
```

## BLE advertisement

* **Complete Local Name (AD type 0x09): `SuperVESCDisplay`** — the only thing the phone scans on.
  Put it in the primary advertisement payload (the phone uses `ScanFilter.setDeviceName`).
* Service UUID may be in the scan response or omitted; the phone discovers by UUID after connecting.
* Connectable, undirected. Low-latency advertising interval (30–50 ms) while idle.

## GATT layout

Single primary service with one writeable characteristic ("SINK").

| Role     | UUID                                       | Properties                       | Notes |
|----------|--------------------------------------------|----------------------------------|-------|
| Service  | `0000b13e-0000-1000-8000-00805f9b34fb`     | —                                | Primary |
| SINK     | `0000b13f-0000-1000-8000-00805f9b34fb`     | `WRITE_NO_RESPONSE` (mandatory); optionally `WRITE` | One chunk per ATT write. No CCCD. |

The historical `CONTROL` characteristic (`0000b140-…`) is **not used**. A reverse channel
(device → phone, NOTIFY) is a possible later extension (e.g. ACK/flow control); out of scope here.

### MTU

* Phone calls `requestMtu(517)` right after connecting.
* Accept up to **517** (ESP-IDF: `esp_ble_gatt_set_local_mtu(517)`; NimBLE-Arduino:
  `NimBLEDevice::setMTU(517)`).
* Effective per-chunk payload = `MTU - 3 (ATT) - 6 (chunk header)` = **508 B at MTU 517**.

## Wire format (chunk)

Every write to SINK is one chunk. **6-byte header**, little-endian multi-byte fields:

```
offset  size  field         description
  0      1    msg_type      see table below
  1      1    msg_id        uint8 rolling — groups all chunks of one logical message
  2..3   2    chunk_idx     uint16 LE — 0-based index within the message
  4..5   2    total_chunks  uint16 LE — total chunks expected for this msg_id
  6..    ...  payload       message body fragment
```

| msg_type | value | meaning |
|----------|-------|---------|
| MANIFEST | 0 | bundle header; sent first |
| TILE     | 1 | one map tile (JPEG) |
| ROUTE    | 2 | route polyline |
| POSITION | 3 | live position (single chunk) |
| END      | 4 | bundle complete |
| OVERVIEW | 5 | whole-route preview frame (JPEG) |

Constraints: `total_chunks ≥ 1`, `chunk_idx < total_chunks`, `total_chunks ≤ 0xFFFF`.
A single `msg_id` value identifies one message; `msg_id` is reused (rolls) across messages, but
never for two messages in flight at once (the phone sends them sequentially).

## Reassembly

Reassemble per `msg_id`: when `msg_id` changes, start a new buffer of `total_chunks`. Place each
chunk's payload at `chunk_idx * stride`, where `stride` = payload length of chunk 0 (all chunks but
the last are full-size). When all chunks arrive, the linear buffer is the **message body** —
dispatch on `msg_type`. Bodies up to ~64 KB (a tile JPEG); plan a buffer accordingly. Writes arrive
in order in practice, but key on `chunk_idx` to tolerate reordering.

## Message bodies (little-endian)

Coordinates are fixed-point: `int32 = round(degrees * 1e7)`.

### MANIFEST (msg_type 0) — single message, sent first
```
offset size field
  0     1   zoom            u8   slippy zoom of all TILEs
  1     2   tile_size       u16  tile pixel size (square, e.g. 256)
  3     2   tile_count      u16  number of TILE messages to expect
  5     2   route_pt_count  u16  number of points in the ROUTE message
  7     4   min_tile_x      u32  corridor tile-x range (inclusive)
 11     4   min_tile_y      u32
 15     4   max_tile_x      u32
 19     4   max_tile_y      u32
 23     2   overview_w      u16  OVERVIEW frame width px
 25     2   overview_h      u16  OVERVIEW frame height px
 27     4   ov_min_lat      i32  OVERVIEW geographic bbox (route bounds), 1e7
 31     4   ov_min_lon      i32
 35     4   ov_max_lat      i32
 39     4   ov_max_lon      i32
                                  (total 43 bytes)
```

### OVERVIEW (msg_type 5) — whole-route preview JPEG
```
0   4   jpeg_len  u32
4  ...  jpeg bytes (one complete JPEG file)
```
Display it as the route preview. Its geographic extent is the MANIFEST `ov_*` bbox, so you can also
overlay the live position on the overview using a simple linear lat/lon → pixel map.

### TILE (msg_type 1) — one slippy tile
```
0   4   tile_x    u32
4   4   tile_y    u32
8   4   jpeg_len  u32
12 ...  jpeg bytes (one complete JPEG file, tile_size × tile_size)
```
Store by `(tile_x, tile_y)` at MANIFEST `zoom`. To draw the map, pick the tile under the current
position and its neighbours and blit by slippy address.

### ROUTE (msg_type 2) — polyline
```
repeat route_pt_count times:
  0   4   lat  i32 (1e7)
  4   4   lon  i32 (1e7)
```
The ordered route geometry. Use it to draw the route line (if not relying on the line baked into the
tiles) and to snap/seek the live position.

### POSITION (msg_type 3) — live, single chunk, sent repeatedly during the ride
```
0   4   lat          i32 (1e7)
4   4   lon          i32 (1e7)
8   2   heading       u16  degrees * 100 (0..35999), 0xFFFF = unknown
10  2   nearest_idx   u16  index into the ROUTE polyline closest to the position
12  1   flags         u8   bit0 = off-route (reserved; more bits later)
                            (total 13 bytes)
```
Convert lat/lon to a tile/pixel and move the position marker. `nearest_idx` lets you show progress
along the route without recomputing the nearest point on-device.

### END (msg_type 4) — empty body
Marks the bundle (MANIFEST/OVERVIEW/TILE\*/ROUTE) fully sent. Switch from "receiving" to "ready".

## Slippy tile math (for placing tiles & position)

Standard Web Mercator, matching the phone:
```
n = 2^zoom
tile_x = floor((lon + 180) / 360 * n)
tile_y = floor((1 - ln(tan(lat_rad) + sec(lat_rad)) / PI) / 2 * n)
// inverse (tile edge):
lon(x) = x / n * 360 - 180
lat(y) = atan(sinh(PI * (1 - 2*y/n)))   // radians → degrees
```

## Decoding & display

Tile/overview bytes are complete **JPEG** files (quality ~80). Suggested ESP32 libs:
* **JPEGDEC** (Larry Bank) — fast software JPEG, line-callback output, scaling 1/2…1/8.
* On ESP32-P4 use the hardware JPEG decoder if available.
Tile store: keep a small LRU of decoded tiles around the current position; the full corridor may be
dozens–hundreds of tiles, so decode on demand from the stored JPEG bytes.

## Recommended firmware stack

* **ESP-IDF (Bluedroid)** or **NimBLE-Arduino**. NimBLE is lighter; either works.
* BLE callback task pushes completed messages to a worker task (queue) for decode/store.

## Test against the phone — sanity checklist

1. Flash ESP32; with `nRF Connect` confirm advertised name `SuperVESCDisplay`, service `0000b13e-…`,
   SINK `0000b13f-…` with `WRITE_NO_RESPONSE`.
2. Build/install Cycleway debug: `cd android && ./gradlew assembleGoogleDebug -Parm64`.
3. Plan a bike route, tap **Send map to device**. Expect on the wire, in order:
   one MANIFEST, one OVERVIEW, `tile_count` TILEs, one ROUTE, one END.
4. While navigating, expect periodic POSITION chunks (13-byte body).

## Constants summary (copy-paste ready)

```
DEVICE_NAME      = "SuperVESCDisplay"
SERVICE_UUID     = 0000b13e-0000-1000-8000-00805f9b34fb
SINK_CHAR_UUID   = 0000b13f-0000-1000-8000-00805f9b34fb
CHUNK_HEADER     = 6 bytes  ([msg_type:u8][msg_id:u8][chunk_idx:u16le][total:u16le])
MSG  MANIFEST=0  TILE=1  ROUTE=2  POSITION=3  END=4  OVERVIEW=5
MTU_REQUESTED    = 517      (peripheral should support up to this)
COORD            = int32, degrees * 1e7
TILES            = JPEG, slippy z/x/y, square tile_size (e.g. 256), quality ~80
```
