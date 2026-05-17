package app.organicmaps.ble;

import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.PixelCopy;
import android.view.SurfaceView;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;

import java.io.ByteArrayOutputStream;

@RequiresApi(26)
public final class MapFrameCapturer
{
  private static final String TAG = "BleMapCapturer";

  public interface FrameSink
  {
    void onFrame(@NonNull byte[] payload);
  }

  @NonNull private final SurfaceView mSurface;
  @NonNull private final FrameSink mSink;
  @NonNull private final HandlerThread mThread;
  @NonNull private final Handler mHandler;

  private int mTargetWidth = 420;
  private int mTargetHeight = 360;
  private long mIntervalMs = 3000;
  private int mJpegQuality = 75;
  private boolean mUsePng = false;

  private volatile boolean mRunning = false;
  private Bitmap mScratch;

  public MapFrameCapturer(@NonNull SurfaceView surface, @NonNull FrameSink sink)
  {
    mSurface = surface;
    mSink = sink;
    mThread = new HandlerThread("BleMapCapture");
    mThread.start();
    mHandler = new Handler(mThread.getLooper());
  }

  public synchronized void setResolution(int w, int h)
  {
    if (w <= 0 || h <= 0 || w > 1024 || h > 1024)
      return;
    if (w == mTargetWidth && h == mTargetHeight)
      return;
    mTargetWidth = w;
    mTargetHeight = h;
    mScratch = null;
  }

  public synchronized void setIntervalMs(long ms)
  {
    if (ms < 250) ms = 250;
    if (ms > 60_000) ms = 60_000;
    mIntervalMs = ms;
  }

  public synchronized void setFormat(boolean usePng)
  {
    mUsePng = usePng;
  }

  public void start()
  {
    if (mRunning) return;
    mRunning = true;
    mHandler.post(this::captureOnce);
  }

  public void stop()
  {
    mRunning = false;
    mHandler.removeCallbacksAndMessages(null);
  }

  public void release()
  {
    stop();
    mThread.quitSafely();
  }

  private void captureOnce()
  {
    if (!mRunning) return;

    final int sw = mSurface.getWidth();
    final int sh = mSurface.getHeight();
    if (sw <= 0 || sh <= 0)
    {
      mHandler.postDelayed(this::captureOnce, 200);
      return;
    }

    if (mScratch == null || mScratch.getWidth() != mTargetWidth || mScratch.getHeight() != mTargetHeight)
      mScratch = Bitmap.createBitmap(mTargetWidth, mTargetHeight, Bitmap.Config.ARGB_8888);

    final Bitmap dst = mScratch;
    PixelCopy.request(mSurface, new Rect(0, 0, sw, sh), dst, copyResult -> {
      if (!mRunning) return;
      if (copyResult == PixelCopy.SUCCESS)
      {
        try
        {
          ByteArrayOutputStream baos = new ByteArrayOutputStream(8192);
          if (mUsePng)
            dst.compress(Bitmap.CompressFormat.PNG, 100, baos);
          else
            dst.compress(Bitmap.CompressFormat.JPEG, mJpegQuality, baos);
          mSink.onFrame(baos.toByteArray());
        }
        catch (Throwable t)
        {
          Log.w(TAG, "encode failed", t);
        }
      }
      else
      {
        Log.w(TAG, "PixelCopy failed: " + copyResult);
      }
      if (mRunning)
        mHandler.postDelayed(this::captureOnce, mIntervalMs);
    }, mHandler);
  }
}
