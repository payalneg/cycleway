package app.organicmaps.ble;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.SurfaceView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import app.organicmaps.sdk.Framework;

/**
 * Drives the live map viewport across a {@link RouteCorridor} and captures each tile (and a route
 * overview frame) to JPEG via {@link MapFrameCapturer}.
 *
 * Sequential state machine on the main thread: for each tile we move the viewport to the tile
 * center at the corridor zoom, wait a settle delay for drape to stream + render the tiles, then
 * PixelCopy-capture the surface.
 *
 * KNOWN LIMITATIONS (need on-device tuning — see plan risks #1/#2):
 *  - Framing: {@code nativeZoomToPoint(center, zoom)} does NOT guarantee that the captured surface
 *    equals exactly one slippy tile (OM draw-scale vs slippy-z, and the non-square surface). The
 *    proper fix is a new JNI that sets the viewport to a precise mercator rect (Framework::ShowRect).
 *    Until then this captures the central region around the tile center — good enough to iterate.
 *  - The "my position" marker may bake into tiles; hiding it before capture is a TODO.
 *  - SETTLE_MS is a guess; ideally we'd wait on a drape "graphics ready" callback like qt Screenshoter.
 */
@RequiresApi(26)
public final class CorridorRenderer
{
  private static final String TAG = "CorridorRenderer";

  /** Delay after moving the viewport before capturing, to let drape stream + draw the tiles. */
  private static final long SETTLE_MS = 450;

  public interface Callback
  {
    /** A tile finished (index is 0-based into corridor.tiles). jpeg may be null on failure. */
    void onTileRendered(int index, @NonNull RouteCorridor.Tile tile, @Nullable byte[] jpeg);
    /** The route overview frame finished. boundsLatLon = {minLat, minLon, maxLat, maxLon}. */
    void onOverviewRendered(@Nullable byte[] jpeg, @NonNull double[] boundsLatLon);
    /** All tiles + overview done. */
    void onComplete();
  }

  @NonNull private final SurfaceView mSurface;
  @NonNull private final Handler mMain = new Handler(Looper.getMainLooper());
  @NonNull private final MapFrameCapturer mCapturer;
  private final int mTileSize;

  @NonNull private final RouteCorridor mCorridor;
  @NonNull private final double[] mOverviewBounds; // {minLat,minLon,maxLat,maxLon} of the whole route
  private final int mOverviewW, mOverviewH;
  @NonNull private final Callback mCallback;

  private int mIndex = -1; // -1 = overview pending, 0..n-1 = tiles
  private boolean mCancelled = false;

  public CorridorRenderer(@NonNull SurfaceView surface, @NonNull RouteCorridor corridor,
                          @NonNull double[] overviewBounds, int overviewW, int overviewH,
                          int tileSize, @NonNull Callback cb)
  {
    mSurface = surface;
    mCorridor = corridor;
    mOverviewBounds = overviewBounds;
    mOverviewW = overviewW;
    mOverviewH = overviewH;
    mTileSize = tileSize;
    mCallback = cb;
    mCapturer = new MapFrameCapturer(surface, this::onCaptured);
    mCapturer.start();
  }

  /** Begin rendering: overview first, then each tile in corridor order. */
  public void start()
  {
    // TODO(device): hide the my-position marker / UI overlays here so they don't bake into tiles.
    Log.i(TAG, "start: tiles=" + mCorridor.tiles.size() + " surface=" + mSurface.getWidth() + "x" + mSurface.getHeight());
    mIndex = -1;
    mMain.post(this::step);
  }

  public void cancel()
  {
    mCancelled = true;
    mMain.removeCallbacksAndMessages(null);
    mCapturer.release();
  }

  // --- state machine -------------------------------------------------------

  private void step()
  {
    if (mCancelled) return;

    if (mIndex < 0)
    {
      // Overview: fit the whole route bbox to the device-sized frame.
      mCapturer.setResolution(mOverviewW, mOverviewH);
      final double cLat = (mOverviewBounds[0] + mOverviewBounds[2]) / 2.0;
      final double cLon = (mOverviewBounds[1] + mOverviewBounds[3]) / 2.0;
      final int ovZoom = overviewZoom();
      Framework.nativeZoomToPoint(cLat, cLon, ovZoom, false);
      mMain.postDelayed(mCapturer::captureNow, SETTLE_MS);
      return;
    }

    if (mIndex >= mCorridor.tiles.size())
    {
      Log.i(TAG, "complete: rendered " + mCorridor.tiles.size() + " tiles");
      mMain.post(mCallback::onComplete);
      return;
    }

    final RouteCorridor.Tile t = mCorridor.tiles.get(mIndex);
    mCapturer.setResolution(mTileSize, mTileSize);
    Framework.nativeZoomToPoint(mCorridor.tileCenterLat(t), mCorridor.tileCenterLon(t), mCorridor.zoom, false);
    if (mIndex % 10 == 0)
      Log.i(TAG, "tile " + mIndex + "/" + mCorridor.tiles.size() + " @ " + t);
    mMain.postDelayed(mCapturer::captureNow, SETTLE_MS);
  }

  /** Called on the capturer thread when a frame is encoded. */
  private void onCaptured(@NonNull byte[] jpeg)
  {
    if (mCancelled) return;
    if (mIndex < 0 || mIndex % 10 == 0)
      Log.i(TAG, "captured idx=" + mIndex + " bytes=" + jpeg.length);
    mMain.post(() -> {
      if (mCancelled) return;
      if (mIndex < 0)
      {
        mCallback.onOverviewRendered(jpeg, mOverviewBounds);
      }
      else
      {
        final RouteCorridor.Tile t = mCorridor.tiles.get(mIndex);
        mCallback.onTileRendered(mIndex, t, jpeg);
      }
      mIndex++;
      step();
    });
  }

  /**
   * Pick an integer zoom whose tiles fit the route bbox into the overview frame. Walks down from the
   * corridor zoom until the bbox spans at most one screen of tiles.
   */
  private int overviewZoom()
  {
    final double minLat = mOverviewBounds[0], minLon = mOverviewBounds[1];
    final double maxLat = mOverviewBounds[2], maxLon = mOverviewBounds[3];
    for (int z = mCorridor.zoom; z >= 1; z--)
    {
      final int n = 1 << z;
      final double fx0 = (minLon + 180.0) / 360.0 * n;
      final double fx1 = (maxLon + 180.0) / 360.0 * n;
      final double fy0 = latToFy(maxLat, n); // north → smaller y
      final double fy1 = latToFy(minLat, n);
      if (Math.abs(fx1 - fx0) <= 1.0 && Math.abs(fy1 - fy0) <= 1.0)
        return z;
    }
    return 1;
  }

  private static double latToFy(double lat, int n)
  {
    final double r = Math.toRadians(lat);
    return (1.0 - Math.log(Math.tan(r) + 1.0 / Math.cos(r)) / Math.PI) / 2.0 * n;
  }
}
