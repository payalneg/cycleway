package app.organicmaps.ble;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.ParcelUuid;
import android.util.Log;
import android.view.SurfaceView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.core.content.ContextCompat;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * BLE peripheral GATT server that advertises the BikeMaps frame-stream service and pushes
 * compressed map snapshots through the FRAME characteristic.
 *
 * Protocol — see {@link BleUuids}. Each notification = one chunk.
 * Header (5 bytes, big- and little-endian mixed for compactness):
 *   [0]      frame_id (uint8, rolling)
 *   [1..2]   chunk_idx (uint16 LE)
 *   [3..4]   total_chunks (uint16 LE)
 *   [5..N]   payload (raw JPEG/PNG bytes)
 *
 * Chunk size is computed from the lowest negotiated MTU among subscribed centrals
 * (fallback to 23 → 15 byte payload).
 */
@RequiresApi(26)
public final class BleMapStreamer
{
  private static final String TAG = "BleMapStreamer";

  private static final int DEFAULT_MTU = 23;
  private static final int ATT_HEADER = 3;
  private static final int CHUNK_HEADER = 5;
  private static final String ADVERTISED_NAME = "BikeMaps";

  @NonNull private final Context mAppContext;
  @Nullable private MapFrameCapturer mCapturer;

  @Nullable private BluetoothGattServer mGattServer;
  @Nullable private BluetoothLeAdvertiser mAdvertiser;
  @Nullable private BluetoothGattCharacteristic mFrameChar;

  private final Set<BluetoothDevice> mSubscribers = Collections.synchronizedSet(new HashSet<>());
  // Per-device MTU — defaults to 23 until onMtuChanged.
  private final java.util.Map<String, Integer> mMtuByDevice = new java.util.concurrent.ConcurrentHashMap<>();

  private final ConcurrentLinkedQueue<byte[]> mPendingChunks = new ConcurrentLinkedQueue<>();
  private final AtomicBoolean mNotifyInFlight = new AtomicBoolean(false);

  private int mFrameId = 0;
  private boolean mStreamingRequested = false;
  private volatile boolean mStarted = false;

  public BleMapStreamer(@NonNull Context appContext)
  {
    mAppContext = appContext.getApplicationContext();
  }

  /** Attach to a live map SurfaceView. Idempotent; replaces previous binding. */
  public synchronized void bindSurface(@NonNull SurfaceView surface)
  {
    if (mCapturer != null)
    {
      mCapturer.release();
      mCapturer = null;
    }
    mCapturer = new MapFrameCapturer(surface, this::onEncodedFrame);
    if (mStreamingRequested && !mSubscribers.isEmpty())
      mCapturer.start();
  }

  public synchronized void unbindSurface()
  {
    if (mCapturer != null)
    {
      mCapturer.release();
      mCapturer = null;
    }
  }

  /** Start BLE peripheral side (open GATT server, advertise). Safe to call repeatedly. */
  @SuppressLint("MissingPermission")
  public synchronized boolean start()
  {
    if (mStarted) return true;
    if (!hasRequiredPermissions())
    {
      Log.w(TAG, "Missing BLUETOOTH_CONNECT/ADVERTISE — cannot start");
      return false;
    }
    BluetoothManager bm = (BluetoothManager) mAppContext.getSystemService(Context.BLUETOOTH_SERVICE);
    if (bm == null || bm.getAdapter() == null || !bm.getAdapter().isEnabled())
    {
      Log.w(TAG, "Bluetooth disabled or unavailable");
      return false;
    }

    mGattServer = bm.openGattServer(mAppContext, mServerCallback);
    if (mGattServer == null)
    {
      Log.e(TAG, "openGattServer returned null");
      return false;
    }
    mGattServer.addService(buildService());

    mAdvertiser = bm.getAdapter().getBluetoothLeAdvertiser();
    if (mAdvertiser == null)
    {
      Log.w(TAG, "No BLE advertiser; peripheral mode not supported");
      mGattServer.close();
      mGattServer = null;
      return false;
    }
    AdvertiseSettings settings = new AdvertiseSettings.Builder()
                                     .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                                     .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                                     .setConnectable(true)
                                     .setTimeout(0)
                                     .build();
    AdvertiseData data = new AdvertiseData.Builder()
                             .setIncludeDeviceName(false)
                             .addServiceUuid(new ParcelUuid(BleUuids.SERVICE))
                             .build();
    AdvertiseData scanResponse = new AdvertiseData.Builder()
                                     .setIncludeDeviceName(true)
                                     .build();
    bm.getAdapter().setName(ADVERTISED_NAME);
    mAdvertiser.startAdvertising(settings, data, scanResponse, mAdvertiseCallback);
    mStarted = true;
    Log.i(TAG, "GATT server + advertising started");
    return true;
  }

  @SuppressLint("MissingPermission")
  public synchronized void stop()
  {
    if (!mStarted) return;
    mStreamingRequested = false;
    if (mCapturer != null) mCapturer.stop();
    if (mAdvertiser != null)
    {
      try { mAdvertiser.stopAdvertising(mAdvertiseCallback); } catch (Throwable ignored) {}
      mAdvertiser = null;
    }
    if (mGattServer != null)
    {
      try { mGattServer.close(); } catch (Throwable ignored) {}
      mGattServer = null;
    }
    mSubscribers.clear();
    mMtuByDevice.clear();
    mPendingChunks.clear();
    mNotifyInFlight.set(false);
    mStarted = false;
    Log.i(TAG, "GATT server stopped");
  }

  public boolean isStarted() { return mStarted; }

  private BluetoothGattService buildService()
  {
    BluetoothGattService svc = new BluetoothGattService(BleUuids.SERVICE,
                                                        BluetoothGattService.SERVICE_TYPE_PRIMARY);

    mFrameChar = new BluetoothGattCharacteristic(BleUuids.FRAME,
                                                 BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                                                 BluetoothGattCharacteristic.PERMISSION_READ);
    BluetoothGattDescriptor cccd = new BluetoothGattDescriptor(BleUuids.CCCD,
                                                               BluetoothGattDescriptor.PERMISSION_READ
                                                                   | BluetoothGattDescriptor.PERMISSION_WRITE);
    mFrameChar.addDescriptor(cccd);

    BluetoothGattCharacteristic control = new BluetoothGattCharacteristic(
        BleUuids.CONTROL,
        BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
        BluetoothGattCharacteristic.PERMISSION_WRITE);

    svc.addCharacteristic(mFrameChar);
    svc.addCharacteristic(control);
    return svc;
  }

  private boolean hasRequiredPermissions()
  {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
    {
      return ContextCompat.checkSelfPermission(mAppContext, Manifest.permission.BLUETOOTH_CONNECT)
                 == PackageManager.PERMISSION_GRANTED
             && ContextCompat.checkSelfPermission(mAppContext, Manifest.permission.BLUETOOTH_ADVERTISE)
                    == PackageManager.PERMISSION_GRANTED;
    }
    return true;
  }

  /** Called by MapFrameCapturer once a compressed frame is ready. Splits into chunks and queues. */
  private void onEncodedFrame(@NonNull byte[] payload)
  {
    if (mFrameChar == null || mGattServer == null) return;
    if (mSubscribers.isEmpty()) return;

    final int chunkPayloadSize = Math.max(1, currentChunkPayloadSize());
    final int totalChunks = (payload.length + chunkPayloadSize - 1) / chunkPayloadSize;
    if (totalChunks > 0xFFFF)
    {
      Log.w(TAG, "frame too large for protocol: " + payload.length);
      return;
    }
    final int frameId = (mFrameId++) & 0xFF;

    for (int i = 0; i < totalChunks; i++)
    {
      final int off = i * chunkPayloadSize;
      final int sz = Math.min(chunkPayloadSize, payload.length - off);
      ByteBuffer buf = ByteBuffer.allocate(CHUNK_HEADER + sz).order(ByteOrder.LITTLE_ENDIAN);
      buf.put((byte) frameId);
      buf.putShort((short) i);
      buf.putShort((short) totalChunks);
      buf.put(payload, off, sz);
      mPendingChunks.add(buf.array());
    }
    pumpQueue();
  }

  private int currentChunkPayloadSize()
  {
    int minMtu = Integer.MAX_VALUE;
    for (Integer m : mMtuByDevice.values())
      if (m != null && m > 0 && m < minMtu) minMtu = m;
    if (minMtu == Integer.MAX_VALUE) minMtu = DEFAULT_MTU;
    return Math.max(1, minMtu - ATT_HEADER - CHUNK_HEADER);
  }

  @SuppressLint("MissingPermission")
  private void pumpQueue()
  {
    if (!mNotifyInFlight.compareAndSet(false, true)) return;
    sendNext();
  }

  @SuppressLint("MissingPermission")
  private void sendNext()
  {
    byte[] next = mPendingChunks.poll();
    if (next == null || mFrameChar == null || mGattServer == null || mSubscribers.isEmpty())
    {
      mNotifyInFlight.set(false);
      return;
    }
    mFrameChar.setValue(next);
    List<BluetoothDevice> targets;
    synchronized (mSubscribers) { targets = new ArrayList<>(mSubscribers); }
    if (targets.isEmpty())
    {
      mNotifyInFlight.set(false);
      return;
    }
    // Single-central case (typical for testing). For multi-central we'd serialize per-device,
    // but BluetoothGattServer.notifyCharacteristicChanged is per-device already and we only
    // release the in-flight lock from onNotificationSent below.
    boolean ok = mGattServer.notifyCharacteristicChanged(targets.get(0), mFrameChar, false);
    if (!ok)
    {
      Log.w(TAG, "notifyCharacteristicChanged returned false, dropping chunk");
      mNotifyInFlight.set(false);
    }
  }

  private final BluetoothGattServerCallback mServerCallback = new BluetoothGattServerCallback()
  {
    @Override
    public void onConnectionStateChange(BluetoothDevice device, int status, int newState)
    {
      if (newState == BluetoothProfile.STATE_DISCONNECTED)
      {
        mSubscribers.remove(device);
        mMtuByDevice.remove(device.getAddress());
        if (mSubscribers.isEmpty() && mCapturer != null) mCapturer.stop();
      }
    }

    @Override
    public void onMtuChanged(BluetoothDevice device, int mtu)
    {
      mMtuByDevice.put(device.getAddress(), mtu);
      Log.i(TAG, "MTU for " + device.getAddress() + " = " + mtu);
    }

    @SuppressLint("MissingPermission")
    @Override
    public void onDescriptorWriteRequest(BluetoothDevice device, int requestId,
                                         BluetoothGattDescriptor descriptor, boolean preparedWrite,
                                         boolean responseNeeded, int offset, byte[] value)
    {
      if (BleUuids.CCCD.equals(descriptor.getUuid()))
      {
        boolean enable = value != null && value.length >= 2 && (value[0] & 0x01) != 0;
        if (enable)
        {
          mSubscribers.add(device);
          if (mStreamingRequested && mCapturer != null) mCapturer.start();
        }
        else
        {
          mSubscribers.remove(device);
          if (mSubscribers.isEmpty() && mCapturer != null) mCapturer.stop();
        }
      }
      if (responseNeeded && mGattServer != null)
        mGattServer.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value);
    }

    @SuppressLint("MissingPermission")
    @Override
    public void onCharacteristicWriteRequest(BluetoothDevice device, int requestId,
                                             BluetoothGattCharacteristic characteristic,
                                             boolean preparedWrite, boolean responseNeeded,
                                             int offset, byte[] value)
    {
      if (BleUuids.CONTROL.equals(characteristic.getUuid()) && value != null)
        handleControl(new String(value, StandardCharsets.UTF_8));
      if (responseNeeded && mGattServer != null)
        mGattServer.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value);
    }

    @Override
    public void onNotificationSent(BluetoothDevice device, int status)
    {
      // Release the in-flight slot and pump the next chunk.
      mNotifyInFlight.set(false);
      if (!mPendingChunks.isEmpty()) pumpQueue();
    }
  };

  private void handleControl(@NonNull String raw)
  {
    final String cmd = raw.trim();
    if (cmd.isEmpty()) return;
    Log.i(TAG, "CONTROL: " + cmd);

    final String upper = cmd.toUpperCase(Locale.ROOT);
    if (upper.equals("START"))
    {
      mStreamingRequested = true;
      if (mCapturer != null) mCapturer.start();
    }
    else if (upper.equals("STOP"))
    {
      mStreamingRequested = false;
      if (mCapturer != null) mCapturer.stop();
    }
    else if (upper.startsWith("RES "))
    {
      String[] parts = cmd.substring(4).trim().split("\\s+");
      if (parts.length == 2 && mCapturer != null)
      {
        try
        {
          mCapturer.setResolution(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]));
        }
        catch (NumberFormatException ignored) {}
      }
    }
    else if (upper.startsWith("INT "))
    {
      try { if (mCapturer != null) mCapturer.setIntervalMs(Long.parseLong(cmd.substring(4).trim())); }
      catch (NumberFormatException ignored) {}
    }
    else if (upper.startsWith("FMT "))
    {
      String f = cmd.substring(4).trim().toUpperCase(Locale.ROOT);
      if (mCapturer != null) mCapturer.setFormat("PNG".equals(f));
    }
  }

  private final AdvertiseCallback mAdvertiseCallback = new AdvertiseCallback()
  {
    @Override
    public void onStartSuccess(AdvertiseSettings settingsInEffect)
    {
      Log.i(TAG, "advertising started");
    }

    @Override
    public void onStartFailure(int errorCode)
    {
      Log.e(TAG, "advertising failed: " + errorCode);
    }
  };
}
