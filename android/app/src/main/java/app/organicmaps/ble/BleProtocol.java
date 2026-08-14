package app.organicmaps.ble;

/**
 * Wire protocol for the "send map bundle to device" feature.
 *
 * Transport: the phone is the BLE central; the device ("SuperVESCDisplay") is the peripheral that
 * exposes {@link BleUuids#SERVICE} with the {@link BleUuids#FRAME} characteristic (WRITE_NO_RESPONSE).
 * The phone writes a stream of chunks; the device reassembles messages.
 *
 * Each BLE write is one chunk with a 6-byte little-endian header:
 * <pre>
 *   [0]      msg_type   (uint8)  see MSG_* below
 *   [1]      msg_id     (uint8)  rolling id, groups chunks of one logical message
 *   [2..3]   chunk_idx  (uint16 LE) 0-based
 *   [4..5]   total      (uint16 LE) total chunks for this msg_id
 *   [6..N]   payload
 * </pre>
 *
 * A "bundle" is the sequence: MANIFEST, OVERVIEW, TILE*, ROUTE, END. POSITION messages are sent
 * live during navigation and are not part of the bundle.
 *
 * Payload layouts (all multi-byte fields little-endian):
 * <ul>
 *   <li>MANIFEST (single chunk): zoom u8, tileSize u16, tileCount u16, routePtCount u16,
 *       minTileX u32, minTileY u32, maxTileX u32, maxTileY u32,
 *       overviewW u16, overviewH u16,
 *       ovMinLat i32, ovMinLon i32, ovMaxLat i32, ovMaxLon i32 (geo bbox of the overview frame, 1e7).</li>
 *   <li>OVERVIEW: first chunk starts with jpegLen u32, then JPEG bytes spanning chunks.</li>
 *   <li>TILE: first chunk starts with tileX u32, tileY u32, jpegLen u32, then JPEG bytes.</li>
 *   <li>ROUTE: array of points, each lat i32, lon i32 (degrees * 1e7).</li>
 *   <li>POSITION (single chunk): lat i32, lon i32, heading u16 (deg*100), nearestIdx u16, flags u8.</li>
 *   <li>END: empty.</li>
 * </ul>
 */
public final class BleProtocol
{
  public static final int MSG_MANIFEST = 0;
  public static final int MSG_TILE = 1;
  public static final int MSG_ROUTE = 2;
  public static final int MSG_POSITION = 3;
  public static final int MSG_END = 4;
  public static final int MSG_OVERVIEW = 5;

  /** Size of the per-chunk header prepended to every BLE write. */
  public static final int CHUNK_HEADER = 6;

  /** Fixed-precision factor for geo coordinates transmitted as int32. */
  public static final double COORD_SCALE = 1e7;

  private BleProtocol() {}
}
