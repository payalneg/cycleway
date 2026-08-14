package app.organicmaps.ble;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.SurfaceView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Orchestrates one "send map to device" run: build the corridor, connect (via {@link BleMapSender}),
 * then stream MANIFEST → OVERVIEW → TILE* → ROUTE → END as the {@link CorridorRenderer} produces
 * frames. Rendering (~hundreds of ms per tile) naturally paces the BLE writes, so no extra throttle.
 */
@RequiresApi(26)
public final class MapBundleSession implements BleMapSender.Listener, CorridorRenderer.Callback
{
  private static final String TAG = "MapBundleSession";

  public interface ProgressListener
  {
    void onProgress(int tilesDone, int tilesTotal);
    void onDone();
    void onFailed(@NonNull String reason);
  }

  @NonNull private final BleMapSender mSender;
  @NonNull private final SurfaceView mSurface;
  @NonNull private final double[] mLats;
  @NonNull private final double[] mLons;
  private final int mZoom;
  private final int mTileSize;
  private final int mOverviewW;
  private final int mOverviewH;
  @NonNull private final ProgressListener mProgress;
  @NonNull private final Handler mMain = new Handler(Looper.getMainLooper());

  @NonNull private final RouteCorridor mCorridor;
  @NonNull private final double[] mRouteBounds; // {minLat,minLon,maxLat,maxLon}
  @Nullable private CorridorRenderer mRenderer;
  private boolean mStarted = false;
  private boolean mFinished = false;

  public MapBundleSession(@NonNull BleMapSender sender, @NonNull SurfaceView surface,
                          @NonNull double[] lats, @NonNull double[] lons,
                          int zoom, int marginTiles, int tileSize, int overviewW, int overviewH,
                          @NonNull ProgressListener progress)
  {
    mSender = sender;
    mSurface = surface;
    mLats = lats;
    mLons = lons;
    mZoom = zoom;
    mTileSize = tileSize;
    mOverviewW = overviewW;
    mOverviewH = overviewH;
    mProgress = progress;
    mCorridor = RouteCorridor.build(lats, lons, zoom, marginTiles);
    mRouteBounds = routeBounds(lats, lons);
  }

  /** Connect (if needed) and begin. If already connected, sending starts immediately. */
  public void start()
  {
    mSender.setListener(this);
    if (mSender.isReady())
      onReady();
    else if (!mSender.start())
      fail("Cannot start BLE (Bluetooth off or permission missing)");
    // otherwise onReady() fires once connected
  }

  public void cancel()
  {
    mFinished = true;
    if (mRenderer != null) mRenderer.cancel();
    mSender.setListener(null);
  }

  // --- BleMapSender.Listener ----------------------------------------------

  @Override
  public void onReady()
  {
    if (mStarted) return;
    mStarted = true;
    Log.i(TAG, "connected; corridor has " + mCorridor.tileCount() + " tiles");
    mSender.sendMessage(BleProtocol.MSG_MANIFEST, buildManifest());
    mRenderer = new CorridorRenderer(mSurface, mCorridor, mRouteBounds, mOverviewW, mOverviewH,
                                     mTileSize, this);
    mRenderer.start();
    mProgress.onProgress(0, mCorridor.tileCount());
  }

  @Override
  public void onDisconnected()
  {
    if (!mFinished)
      fail("Device disconnected");
  }

  // --- CorridorRenderer.Callback ------------------------------------------

  @Override
  public void onOverviewRendered(@Nullable byte[] jpeg, @NonNull double[] boundsLatLon)
  {
    if (jpeg != null)
      mSender.sendMessage(BleProtocol.MSG_OVERVIEW, buildOverview(jpeg));
  }

  @Override
  public void onTileRendered(int index, @NonNull RouteCorridor.Tile tile, @Nullable byte[] jpeg)
  {
    if (jpeg != null)
      mSender.sendMessage(BleProtocol.MSG_TILE, buildTile(tile, jpeg));
    mProgress.onProgress(index + 1, mCorridor.tileCount());
  }

  @Override
  public void onComplete()
  {
    mSender.sendMessage(BleProtocol.MSG_ROUTE, buildRoute());
    mSender.sendMessage(BleProtocol.MSG_END, new byte[0]);
    mFinished = true;
    mMain.post(mProgress::onDone);
  }

  private void fail(@NonNull String reason)
  {
    if (mFinished) return;
    mFinished = true;
    Log.w(TAG, "failed: " + reason);
    mMain.post(() -> mProgress.onFailed(reason));
  }

  // --- message bodies ------------------------------------------------------

  private byte[] buildManifest()
  {
    ByteBuffer b = ByteBuffer.allocate(1 + 2 + 2 + 2 + 16 + 2 + 2 + 16).order(ByteOrder.LITTLE_ENDIAN);
    b.put((byte) mZoom);
    b.putShort((short) mTileSize);
    b.putShort((short) mCorridor.tileCount());
    b.putShort((short) Math.min(mLats.length, mLons.length));
    b.putInt(mCorridor.minX);
    b.putInt(mCorridor.minY);
    b.putInt(mCorridor.maxX);
    b.putInt(mCorridor.maxY);
    b.putShort((short) mOverviewW);
    b.putShort((short) mOverviewH);
    b.putInt(toFixed(mRouteBounds[0]));
    b.putInt(toFixed(mRouteBounds[1]));
    b.putInt(toFixed(mRouteBounds[2]));
    b.putInt(toFixed(mRouteBounds[3]));
    return b.array();
  }

  private static byte[] buildOverview(@NonNull byte[] jpeg)
  {
    ByteBuffer b = ByteBuffer.allocate(4 + jpeg.length).order(ByteOrder.LITTLE_ENDIAN);
    b.putInt(jpeg.length);
    b.put(jpeg);
    return b.array();
  }

  private static byte[] buildTile(@NonNull RouteCorridor.Tile t, @NonNull byte[] jpeg)
  {
    ByteBuffer b = ByteBuffer.allocate(4 + 4 + 4 + jpeg.length).order(ByteOrder.LITTLE_ENDIAN);
    b.putInt(t.x);
    b.putInt(t.y);
    b.putInt(jpeg.length);
    b.put(jpeg);
    return b.array();
  }

  private byte[] buildRoute()
  {
    final int n = Math.min(mLats.length, mLons.length);
    ByteBuffer b = ByteBuffer.allocate(n * 8).order(ByteOrder.LITTLE_ENDIAN);
    for (int i = 0; i < n; i++)
    {
      b.putInt(toFixed(mLats[i]));
      b.putInt(toFixed(mLons[i]));
    }
    return b.array();
  }

  private static int toFixed(double deg) { return (int) Math.round(deg * BleProtocol.COORD_SCALE); }

  @NonNull
  private static double[] routeBounds(@NonNull double[] lats, @NonNull double[] lons)
  {
    double minLat = Double.MAX_VALUE, minLon = Double.MAX_VALUE;
    double maxLat = -Double.MAX_VALUE, maxLon = -Double.MAX_VALUE;
    final int n = Math.min(lats.length, lons.length);
    for (int i = 0; i < n; i++)
    {
      minLat = Math.min(minLat, lats[i]);
      maxLat = Math.max(maxLat, lats[i]);
      minLon = Math.min(minLon, lons[i]);
      maxLon = Math.max(maxLon, lons[i]);
    }
    if (n == 0) return new double[] {0, 0, 0, 0};
    return new double[] {minLat, minLon, maxLat, maxLon};
  }
}
