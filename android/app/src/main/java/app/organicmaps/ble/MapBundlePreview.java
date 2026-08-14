package app.organicmaps.ble;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.File;
import java.io.FileOutputStream;

/**
 * Debug sink for a corridor render: writes every tile + the route overview to disk and stitches a
 * downscaled mosaic of the whole corridor so we can eyeball coverage and tile framing without an
 * actual BLE device. Not used in the real send path.
 */
public final class MapBundlePreview
{
  private static final String TAG = "MapBundlePreview";

  @NonNull private final File mDir;
  private final int mMinX, mMinY, mCols, mRows;
  private final int mCellPx;

  @Nullable private Bitmap mMosaic;
  @Nullable private Canvas mMosaicCanvas;
  private final Paint mPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
  private final Paint mGrid = new Paint();

  @Nullable private Bitmap mOverview;
  private int mTilesWritten;

  public MapBundlePreview(@NonNull File dir, @NonNull RouteCorridor corridor)
  {
    mDir = dir;
    //noinspection ResultOfMethodCallIgnored
    mDir.mkdirs();
    mMinX = corridor.minX;
    mMinY = corridor.minY;
    mCols = corridor.maxX - corridor.minX + 1;
    mRows = corridor.maxY - corridor.minY + 1;
    // Keep the mosaic bitmap bounded regardless of corridor size.
    final int maxSide = 3072;
    mCellPx = Math.max(24, Math.min(128, maxSide / Math.max(1, Math.max(mCols, mRows))));
    mGrid.setColor(Color.argb(90, 0, 0, 0));
    mGrid.setStyle(Paint.Style.STROKE);
    mGrid.setStrokeWidth(1f);
  }

  public void onTile(@NonNull RouteCorridor.Tile t, @NonNull byte[] jpeg)
  {
    writeFile("tile_" + t.x + "_" + t.y + ".jpg", jpeg);
    mTilesWritten++;
    ensureMosaic();
    final Bitmap src = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
    if (src == null || mMosaicCanvas == null) return;
    final int left = (t.x - mMinX) * mCellPx;
    final int top = (t.y - mMinY) * mCellPx;
    final Rect dst = new Rect(left, top, left + mCellPx, top + mCellPx);
    mMosaicCanvas.drawBitmap(src, null, dst, mPaint);
    mMosaicCanvas.drawRect(dst, mGrid);
    src.recycle();
  }

  public void onOverview(@NonNull byte[] jpeg)
  {
    writeFile("overview.jpg", jpeg);
    mOverview = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
  }

  @Nullable public Bitmap getMosaic() { return mMosaic; }
  @Nullable public Bitmap getOverview() { return mOverview; }
  public int tilesWritten() { return mTilesWritten; }
  @NonNull public String dirPath() { return mDir.getAbsolutePath(); }

  private void ensureMosaic()
  {
    if (mMosaic != null) return;
    try
    {
      mMosaic = Bitmap.createBitmap(mCols * mCellPx, mRows * mCellPx, Bitmap.Config.RGB_565);
      mMosaic.eraseColor(Color.LTGRAY);
      mMosaicCanvas = new Canvas(mMosaic);
    }
    catch (Throwable t)
    {
      Log.w(TAG, "mosaic alloc failed (" + mCols + "x" + mRows + " @" + mCellPx + ")", t);
    }
  }

  private void writeFile(@NonNull String name, @NonNull byte[] bytes)
  {
    final File f = new File(mDir, name);
    try (FileOutputStream fos = new FileOutputStream(f))
    {
      fos.write(bytes);
    }
    catch (Throwable t)
    {
      Log.w(TAG, "write failed: " + f, t);
    }
  }
}
