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
  private int mJpegQuality = 80;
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

  /** Trigger a single on-demand capture. Caller drives one capture per rendered viewport. */
  public void captureNow()
  {
    if (!mRunning) return;
    mHandler.post(this::captureOnce);
  }

  public synchronized void setFormat(boolean usePng)
  {
    mUsePng = usePng;
  }

  /** Enable captures. Does not auto-capture; the caller must invoke {@link #captureNow()}. */
  public void start()
  {
    mRunning = true;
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

  private static Rect computeCenterCropRect(int srcW, int srcH, int dstW, int dstH)
  {
    // Source aspect vs destination aspect — keep destination ratio, shrink source dimension that overflows.
    final long srcWxDstH = (long) srcW * dstH;
    final long srcHxDstW = (long) srcH * dstW;
    int cropW, cropH;
    if (srcWxDstH > srcHxDstW)
    {
      // Source is wider than destination — crop width.
      cropH = srcH;
      cropW = (int) (srcHxDstW / dstH);  // == srcH * dstW / dstH
    }
    else
    {
      // Source is taller (or equal) — crop height.
      cropW = srcW;
      cropH = (int) (srcWxDstH / dstW);  // == srcW * dstH / dstW
    }
    if (cropW < 1) cropW = 1;
    if (cropH < 1) cropH = 1;
    final int left = (srcW - cropW) / 2;
    final int top  = (srcH - cropH) / 2;
    return new Rect(left, top, left + cropW, top + cropH);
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
    // Center-crop the source to the destination aspect ratio so the scaled output isn't squished.
    final Rect srcRect = computeCenterCropRect(sw, sh, mTargetWidth, mTargetHeight);
    PixelCopy.request(mSurface, srcRect, dst, copyResult -> {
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
    }, mHandler);
  }
}
