package app.organicmaps.ble;

import androidx.annotation.NonNull;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Computes the set of slippy-map tiles (z/x/y) that cover a route polyline plus a margin — the
 * "corridor" we pre-render and ship to the device.
 *
 * Pure Java, no native/Android dependencies, so it is unit-testable. Web Mercator slippy math
 * mirrors {@code tools/mvt_prototype/config.py}.
 */
public final class RouteCorridor
{
  /** A slippy tile coordinate at {@link #zoom}. */
  public static final class Tile
  {
    public final int x;
    public final int y;

    Tile(int x, int y)
    {
      this.x = x;
      this.y = y;
    }

    @Override
    public boolean equals(Object o)
    {
      if (this == o) return true;
      if (!(o instanceof Tile)) return false;
      Tile t = (Tile) o;
      return x == t.x && y == t.y;
    }

    @Override
    public int hashCode() { return 31 * x + y; }

    @NonNull
    @Override
    public String toString() { return "Tile{" + x + "," + y + "}"; }
  }

  public final int zoom;
  @NonNull public final List<Tile> tiles; // ordered along the route, deduped, with margin
  public final int minX, minY, maxX, maxY;

  private RouteCorridor(int zoom, @NonNull List<Tile> tiles, int minX, int minY, int maxX, int maxY)
  {
    this.zoom = zoom;
    this.tiles = tiles;
    this.minX = minX;
    this.minY = minY;
    this.maxX = maxX;
    this.maxY = maxY;
  }

  public int tileCount() { return tiles.size(); }

  /** Center latitude/longitude of a tile in this corridor, degrees. */
  public double tileCenterLat(@NonNull Tile t) { return tileToLat(t.y + 0.5, zoom); }
  public double tileCenterLon(@NonNull Tile t) { return tileToLon(t.x + 0.5, zoom); }

  /** Tile geographic bounds, degrees: [minLat, minLon, maxLat, maxLon]. */
  @NonNull
  public double[] tileBounds(@NonNull Tile t)
  {
    double north = tileToLat(t.y, zoom);
    double south = tileToLat(t.y + 1, zoom);
    double west = tileToLon(t.x, zoom);
    double east = tileToLon(t.x + 1, zoom);
    return new double[] {south, west, north, east};
  }

  /**
   * Build a corridor covering the polyline given by parallel lat/lon arrays at {@code zoom},
   * expanded by {@code marginTiles} on every side.
   */
  @NonNull
  public static RouteCorridor build(@NonNull double[] lats, @NonNull double[] lons, int zoom, int marginTiles)
  {
    final int n = 1 << zoom;
    final Set<Long> base = new LinkedHashSet<>();

    final int count = Math.min(lats.length, lons.length);
    if (count == 1)
      base.add(key(clamp(lonToFx(lons[0], n), n), clamp(latToFy(lats[0], n), n)));

    for (int i = 0; i + 1 < count; i++)
    {
      final double fx0 = lonToFx(lons[i], n), fy0 = latToFy(lats[i], n);
      final double fx1 = lonToFx(lons[i + 1], n), fy1 = latToFy(lats[i + 1], n);
      // Sub-tile sampling so we never skip a tile a segment passes through diagonally.
      final int steps = Math.max(1, (int) Math.ceil(Math.max(Math.abs(fx1 - fx0), Math.abs(fy1 - fy0)) * 2));
      for (int s = 0; s <= steps; s++)
      {
        final double t = (double) s / steps;
        final int tx = clamp((int) Math.floor(fx0 + (fx1 - fx0) * t), n);
        final int ty = clamp((int) Math.floor(fy0 + (fy1 - fy0) * t), n);
        base.add(key(tx, ty));
      }
    }

    // Expand by margin, preserving route order for the base tiles first.
    final Set<Long> expanded = new LinkedHashSet<>();
    for (long k : base)
    {
      final int bx = unpackX(k), by = unpackY(k);
      for (int dy = -marginTiles; dy <= marginTiles; dy++)
        for (int dx = -marginTiles; dx <= marginTiles; dx++)
        {
          final int x = bx + dx, y = by + dy;
          if (x < 0 || y < 0 || x >= n || y >= n) continue;
          expanded.add(key(x, y));
        }
    }

    final List<Tile> tiles = new ArrayList<>(expanded.size());
    int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE;
    for (long k : expanded)
    {
      final int x = unpackX(k), y = unpackY(k);
      tiles.add(new Tile(x, y));
      if (x < minX) minX = x;
      if (y < minY) minY = y;
      if (x > maxX) maxX = x;
      if (y > maxY) maxY = y;
    }
    if (tiles.isEmpty()) { minX = minY = maxX = maxY = 0; }
    return new RouteCorridor(zoom, tiles, minX, minY, maxX, maxY);
  }

  // ------------------------------------------------------------------ slippy math

  private static double lonToFx(double lon, int n) { return (lon + 180.0) / 360.0 * n; }

  private static double latToFy(double lat, int n)
  {
    final double r = Math.toRadians(lat);
    return (1.0 - Math.log(Math.tan(r) + 1.0 / Math.cos(r)) / Math.PI) / 2.0 * n;
  }

  /** Tile X edge longitude for fractional tile coordinate fx, degrees. */
  public static double tileToLon(double fx, int zoom) { return fx / (1 << zoom) * 360.0 - 180.0; }

  /** Tile Y edge latitude for fractional tile coordinate fy, degrees. */
  public static double tileToLat(double fy, int zoom)
  {
    final double nn = Math.PI * (1.0 - 2.0 * fy / (1 << zoom));
    return Math.toDegrees(Math.atan(Math.sinh(nn)));
  }

  private static int clamp(double v, int n) { return clamp((int) Math.floor(v), n); }
  private static int clamp(int v, int n) { return Math.max(0, Math.min(n - 1, v)); }

  private static long key(int x, int y) { return ((long) x << 32) | (y & 0xFFFFFFFFL); }
  private static int unpackX(long k) { return (int) (k >>> 32); }
  private static int unpackY(long k) { return (int) (k & 0xFFFFFFFFL); }
}
