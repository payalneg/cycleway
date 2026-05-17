package app.organicmaps.ble;

import java.util.UUID;

public final class BleUuids
{
  // 0xB13E ≈ "bike". Using the standard 128-bit form derived from the 16-bit assigned-number layout.
  public static final UUID SERVICE = UUID.fromString("0000b13e-0000-1000-8000-00805f9b34fb");
  // Notify characteristic: chunked map frames.
  public static final UUID FRAME = UUID.fromString("0000b13f-0000-1000-8000-00805f9b34fb");
  // Write characteristic: ASCII control commands (START, STOP, RES <w> <h>, INT <ms>, FMT JPEG|PNG).
  public static final UUID CONTROL = UUID.fromString("0000b140-0000-1000-8000-00805f9b34fb");
  // Standard CCCD descriptor.
  public static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

  private BleUuids() {}
}
