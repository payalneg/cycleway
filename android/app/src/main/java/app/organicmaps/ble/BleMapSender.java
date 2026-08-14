package app.organicmaps.ble;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.core.content.ContextCompat;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Collections;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * BLE central that connects to a "SuperVESCDisplay" peripheral and writes the pre-rendered map
 * bundle (manifest, overview, tiles, route) plus live position updates into the SINK characteristic
 * (WRITE_NO_RESPONSE).
 *
 * Connection flow: scan by device name → connect → request MTU → discover services → locate SINK
 * char → fire {@link Listener#onReady()}. Writes are chunked per {@link BleProtocol} and gated by
 * onCharacteristicWrite to respect the local stack's write buffer.
 *
 * This replaces the previous live frame streamer: the transport (scan/connect/MTU/chunking/gating)
 * is reused, but there is no capture loop here — callers push concrete messages on demand.
 */
@RequiresApi(26)
public final class BleMapSender
{
  private static final String TAG = "BleMapSender";

  private static final String TARGET_DEVICE_NAME = "SuperVESCDisplay";

  private static final int DEFAULT_MTU = 23;
  private static final int REQUESTED_MTU = 517;
  private static final int ATT_HEADER = 3;

  private static final long RECONNECT_DELAY_MS = 3_000;

  public interface Listener
  {
    /** Connected, MTU negotiated, SINK characteristic resolved — safe to send. */
    void onReady();
    /** Lost the link (will auto-reconnect while started). */
    void onDisconnected();
  }

  @NonNull private final Context mAppContext;
  @NonNull private final Handler mMainHandler = new Handler(Looper.getMainLooper());
  @Nullable private Listener mListener;

  @Nullable private BluetoothLeScanner mScanner;
  @Nullable private BluetoothGatt mGatt;
  @Nullable private BluetoothGattCharacteristic mSinkChar;

  private volatile int mMtu = DEFAULT_MTU;

  private final ConcurrentLinkedQueue<byte[]> mPendingChunks = new ConcurrentLinkedQueue<>();
  private final AtomicBoolean mWriteInFlight = new AtomicBoolean(false);

  private int mMsgId = 0;
  private volatile boolean mStarted = false;
  private volatile boolean mScanning = false;
  private volatile boolean mReady = false;  // connected, MTU negotiated, SINK char resolved

  public BleMapSender(@NonNull Context appContext)
  {
    mAppContext = appContext.getApplicationContext();
  }

  public void setListener(@Nullable Listener l) { mListener = l; }

  public boolean isStarted() { return mStarted; }

  public boolean isReady() { return mReady; }

  /** Start central side: kick off a scan for the target device. Safe to call repeatedly. */
  @SuppressLint("MissingPermission")
  public synchronized boolean start()
  {
    if (mStarted) return true;
    if (!hasRequiredPermissions())
    {
      Log.w(TAG, "Missing BLUETOOTH_SCAN/CONNECT — cannot start");
      return false;
    }
    BluetoothManager bm = (BluetoothManager) mAppContext.getSystemService(Context.BLUETOOTH_SERVICE);
    if (bm == null) return false;
    BluetoothAdapter adapter = bm.getAdapter();
    if (adapter == null || !adapter.isEnabled())
    {
      Log.w(TAG, "Bluetooth disabled or unavailable");
      return false;
    }
    mScanner = adapter.getBluetoothLeScanner();
    if (mScanner == null)
    {
      Log.w(TAG, "BLE scanner unavailable");
      return false;
    }
    mStarted = true;
    startScan();
    return true;
  }

  @SuppressLint("MissingPermission")
  public synchronized void stop()
  {
    if (!mStarted) return;
    mStarted = false;
    mReady = false;
    stopScanInternal();
    closeGattInternal();
    mPendingChunks.clear();
    mWriteInFlight.set(false);
    Log.i(TAG, "sender stopped");
  }

  // ------------------------------------------------------------------ send API

  /**
   * Split {@code body} into chunks tagged with {@code msgType} and a fresh rolling msg id, then
   * enqueue for transmission. Returns false if not connected.
   */
  public boolean sendMessage(int msgType, @NonNull byte[] body)
  {
    if (!mReady || mSinkChar == null || mGatt == null) return false;

    final int chunkPayloadSize = Math.max(1, currentChunkPayloadSize());
    final int totalChunks = Math.max(1, (body.length + chunkPayloadSize - 1) / chunkPayloadSize);
    if (totalChunks > 0xFFFF)
    {
      Log.w(TAG, "message too large for protocol: " + body.length);
      return false;
    }
    final int msgId = (mMsgId++) & 0xFF;

    for (int i = 0; i < totalChunks; i++)
    {
      final int off = i * chunkPayloadSize;
      final int sz = Math.min(chunkPayloadSize, body.length - off);
      ByteBuffer buf = ByteBuffer.allocate(BleProtocol.CHUNK_HEADER + Math.max(0, sz))
                                 .order(ByteOrder.LITTLE_ENDIAN);
      buf.put((byte) msgType);
      buf.put((byte) msgId);
      buf.putShort((short) i);
      buf.putShort((short) totalChunks);
      if (sz > 0) buf.put(body, off, sz);
      mPendingChunks.add(buf.array());
    }
    pumpQueue();
    return true;
  }

  /** Number of chunks currently waiting to be written — lets callers throttle/await drain. */
  public int pendingChunks() { return mPendingChunks.size(); }

  // ------------------------------------------------------------------ transport

  private int currentChunkPayloadSize()
  {
    return Math.max(1, mMtu - ATT_HEADER - BleProtocol.CHUNK_HEADER);
  }

  private void pumpQueue()
  {
    if (!mWriteInFlight.compareAndSet(false, true)) return;
    sendNext();
  }

  @SuppressLint("MissingPermission")
  private void sendNext()
  {
    final BluetoothGatt gatt = mGatt;
    final BluetoothGattCharacteristic ch = mSinkChar;
    if (gatt == null || ch == null || !mReady)
    {
      mWriteInFlight.set(false);
      return;
    }
    byte[] next = mPendingChunks.poll();
    if (next == null)
    {
      mWriteInFlight.set(false);
      return;
    }

    final int writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
    boolean ok;
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
    {
      ok = gatt.writeCharacteristic(ch, next, writeType) == BluetoothGatt.GATT_SUCCESS;
    }
    else
    {
      ch.setWriteType(writeType);
      ch.setValue(next);
      ok = gatt.writeCharacteristic(ch);
    }
    if (!ok)
    {
      // Stack busy — requeue at head and back off briefly.
      mPendingChunks.add(next);
      mWriteInFlight.set(false);
      mMainHandler.postDelayed(this::pumpQueue, 10);
    }
  }

  @SuppressLint("MissingPermission")
  private void startScan()
  {
    if (mScanner == null || mScanning) return;
    ScanFilter filter = new ScanFilter.Builder().setDeviceName(TARGET_DEVICE_NAME).build();
    ScanSettings settings = new ScanSettings.Builder()
                                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                                .build();
    try
    {
      mScanner.startScan(Collections.singletonList(filter), settings, mScanCallback);
      mScanning = true;
      Log.i(TAG, "scanning for \"" + TARGET_DEVICE_NAME + "\"");
    }
    catch (Throwable t)
    {
      Log.e(TAG, "startScan failed", t);
    }
  }

  @SuppressLint("MissingPermission")
  private void stopScanInternal()
  {
    if (mScanner != null && mScanning)
    {
      try { mScanner.stopScan(mScanCallback); } catch (Throwable ignored) {}
    }
    mScanning = false;
  }

  @SuppressLint("MissingPermission")
  private void closeGattInternal()
  {
    if (mGatt != null)
    {
      try { mGatt.disconnect(); } catch (Throwable ignored) {}
      try { mGatt.close(); } catch (Throwable ignored) {}
      mGatt = null;
    }
    mSinkChar = null;
    mMtu = DEFAULT_MTU;
  }

  private void scheduleReconnect()
  {
    mMainHandler.removeCallbacks(mReconnectRunnable);
    mMainHandler.postDelayed(mReconnectRunnable, RECONNECT_DELAY_MS);
  }

  private final Runnable mReconnectRunnable = () -> {
    synchronized (BleMapSender.this)
    {
      if (!mStarted) return;
      closeGattInternal();
      startScan();
    }
  };

  private boolean hasRequiredPermissions()
  {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
    {
      return ContextCompat.checkSelfPermission(mAppContext, Manifest.permission.BLUETOOTH_CONNECT)
                 == PackageManager.PERMISSION_GRANTED
             && ContextCompat.checkSelfPermission(mAppContext, Manifest.permission.BLUETOOTH_SCAN)
                    == PackageManager.PERMISSION_GRANTED;
    }
    return ContextCompat.checkSelfPermission(mAppContext, Manifest.permission.ACCESS_FINE_LOCATION)
           == PackageManager.PERMISSION_GRANTED;
  }

  private final ScanCallback mScanCallback = new ScanCallback()
  {
    @SuppressLint("MissingPermission")
    @Override
    public void onScanResult(int callbackType, ScanResult result)
    {
      BluetoothDevice device = result.getDevice();
      if (device == null) return;
      String name = result.getScanRecord() != null ? result.getScanRecord().getDeviceName() : null;
      if (name == null) name = device.getName();
      if (!TARGET_DEVICE_NAME.equals(name)) return;

      synchronized (BleMapSender.this)
      {
        if (!mStarted || mGatt != null) return;
        stopScanInternal();
        Log.i(TAG, "found " + name + " " + device.getAddress() + ", connecting");
        mGatt = device.connectGatt(mAppContext, false, mGattCallback, BluetoothDevice.TRANSPORT_LE);
      }
    }

    @Override
    public void onScanFailed(int errorCode)
    {
      Log.e(TAG, "scan failed: " + errorCode);
      mScanning = false;
    }
  };

  private final BluetoothGattCallback mGattCallback = new BluetoothGattCallback()
  {
    @SuppressLint("MissingPermission")
    @Override
    public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState)
    {
      if (newState == BluetoothProfile.STATE_CONNECTED)
      {
        Log.i(TAG, "connected, requesting MTU " + REQUESTED_MTU);
        if (!gatt.requestMtu(REQUESTED_MTU))
          gatt.discoverServices();
      }
      else if (newState == BluetoothProfile.STATE_DISCONNECTED)
      {
        Log.i(TAG, "disconnected (status=" + status + ")");
        mReady = false;
        notifyDisconnected();
        synchronized (BleMapSender.this)
        {
          closeGattInternal();
          if (mStarted) scheduleReconnect();
        }
      }
    }

    @SuppressLint("MissingPermission")
    @Override
    public void onMtuChanged(BluetoothGatt gatt, int mtu, int status)
    {
      if (status == BluetoothGatt.GATT_SUCCESS)
        mMtu = mtu;
      Log.i(TAG, "MTU negotiated: " + mMtu);
      gatt.discoverServices();
    }

    @Override
    public void onServicesDiscovered(BluetoothGatt gatt, int status)
    {
      if (status != BluetoothGatt.GATT_SUCCESS)
      {
        Log.w(TAG, "service discovery failed: " + status);
        return;
      }
      BluetoothGattService svc = gatt.getService(BleUuids.SERVICE);
      if (svc == null)
      {
        Log.w(TAG, "service " + BleUuids.SERVICE + " not found on peer");
        return;
      }
      BluetoothGattCharacteristic sink = svc.getCharacteristic(BleUuids.FRAME);
      if (sink == null)
      {
        Log.w(TAG, "SINK characteristic " + BleUuids.FRAME + " not found");
        return;
      }
      mSinkChar = sink;
      mReady = true;
      Log.i(TAG, "ready — SINK char acquired");
      notifyReady();
    }

    @Override
    public void onCharacteristicWrite(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, int status)
    {
      // For WRITE_NO_RESPONSE this fires when the stack accepts the buffer — gate next write here.
      mWriteInFlight.set(false);
      if (!mPendingChunks.isEmpty())
        pumpQueue();
    }
  };

  private void notifyReady()
  {
    final Listener l = mListener;
    if (l != null) mMainHandler.post(l::onReady);
  }

  private void notifyDisconnected()
  {
    final Listener l = mListener;
    if (l != null) mMainHandler.post(l::onDisconnected);
  }
}
