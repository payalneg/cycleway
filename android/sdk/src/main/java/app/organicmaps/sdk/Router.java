package app.organicmaps.sdk;

import androidx.annotation.NonNull;

public enum Router
{
  Bicycle(0);

  Router(int type)
  {
    this.type = type;
  }

  public static void set(@NonNull Router routerType)
  {
    nativeSet(routerType.type);
  }

  public static Router get()
  {
    return Bicycle;
  }

  public static Router getLastUsed()
  {
    return Bicycle;
  }

  public static Router getBest(double srcLat, double srcLon, double dstLat, double dstLon)
  {
    return Bicycle;
  }

  public static Router valueOf(int type)
  {
    return Bicycle;
  }

  private final int type;

  private static native void nativeSet(int routerType);

  private static native int nativeGet();

  private static native int nativeGetLastUsed();

  private static native int nativeGetBest(double srcLat, double srcLon, double dstLat, double dstLon);
}
