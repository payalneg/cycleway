#include "app/organicmaps/sdk/Framework.hpp"
#include "app/organicmaps/sdk/core/jni_helper.hpp"

#include "map/framework.hpp"

#include "indexer/classificator.hpp"
#include "indexer/data_source.hpp"
#include "indexer/feature.hpp"
#include "indexer/feature_data.hpp"
#include "indexer/scales.hpp"

#include "geometry/mercator.hpp"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <string>
#include <string_view>
#include <unordered_map>
#include <unordered_set>
#include <utility>
#include <vector>

namespace
{
constexpr uint16_t kExtent = 4096;
constexpr int32_t kCoordLimit = (1 << 20);
constexpr int32_t kClipMargin = 512;
constexpr size_t kMaxLinePoints = 64;
constexpr size_t kMaxPolyPoints = 48;
constexpr size_t kMaxRings = 4;
constexpr size_t kMaxStrings = 255;
constexpr size_t kMaxLabelBytes = 23;

constexpr uint8_t kLayerWater = 1;
constexpr uint8_t kLayerGreen = 2;
constexpr uint8_t kLayerBuilding = 3;
constexpr uint8_t kLayerRoad = 4;
constexpr uint8_t kLayerRail = 5;
constexpr uint8_t kLayerLabel = 6;
constexpr uint8_t kLayerWaterway = 7;

constexpr uint8_t kLabelPlace = 0;
constexpr uint8_t kLabelWater = 1;
constexpr uint8_t kLabelPark = 2;
constexpr uint8_t kLabelStreet = 3;

struct Pt
{
  int32_t x;
  int32_t y;
};

struct NvtFeature
{
  uint8_t geom = 0;  // 0 line, 1 polygon, 2 point
  uint8_t cls = 0;
  uint8_t flags = 0;
  uint8_t nameId = 0xFF;
  uint8_t rank = 0;
  std::vector<std::vector<Pt>> rings;
};

inline uint32_t ZigZag(int32_t v)
{
  return (static_cast<uint32_t>(v) << 1) ^ static_cast<uint32_t>(v >> 31);
}

inline void PutU16(std::vector<uint8_t> & out, uint16_t v)
{
  out.push_back(static_cast<uint8_t>(v & 0xFF));
  out.push_back(static_cast<uint8_t>((v >> 8) & 0xFF));
}

inline void PutU32(std::vector<uint8_t> & out, uint32_t v)
{
  out.push_back(static_cast<uint8_t>(v & 0xFF));
  out.push_back(static_cast<uint8_t>((v >> 8) & 0xFF));
  out.push_back(static_cast<uint8_t>((v >> 16) & 0xFF));
  out.push_back(static_cast<uint8_t>((v >> 24) & 0xFF));
}

inline void PutVarint(std::vector<uint8_t> & out, uint32_t v)
{
  while (v >= 0x80)
  {
    out.push_back(static_cast<uint8_t>((v & 0x7F) | 0x80));
    v >>= 7;
  }
  out.push_back(static_cast<uint8_t>(v));
}

inline int32_t ClampCoord(int32_t v)
{
  return std::clamp(v, -kCoordLimit + 1, kCoordLimit - 1);
}

// Truncate UTF-8 string cleanly on codepoint boundary to <= maxBytes.
std::string TruncateUtf8(std::string_view s, size_t maxBytes)
{
  if (s.size() <= maxBytes)
    return std::string(s);
  size_t len = maxBytes;
  while (len > 0 && (static_cast<uint8_t>(s[len]) & 0xC0) == 0x80)
    --len;
  return std::string(s.substr(0, len));
}

inline uint64_t PackPt(int32_t x, int32_t y)
{
  return (static_cast<uint64_t>(static_cast<uint32_t>(x)) << 32) | static_cast<uint32_t>(y);
}

inline bool OverlapsTile(int32_t minX, int32_t minY, int32_t maxX, int32_t maxY, int32_t margin = 0)
{
  return maxX >= -margin && minX <= static_cast<int32_t>(kExtent) + margin &&
         maxY >= -margin && minY <= static_cast<int32_t>(kExtent) + margin;
}

// Keep only contiguous runs of polyline segments that overlap the tile + margin.
// Cuts 10 km highways/rivers down to just the vertices near this tile without
// connecting disjoint exit/re-entry segments across the tile.
std::vector<std::vector<Pt>> ClipPolylineToTile(std::vector<Pt> const & in)
{
  std::vector<std::vector<Pt>> runs;
  if (in.size() < 2)
    return runs;
  std::vector<Pt> cur;
  for (size_t i = 0; i + 1 < in.size(); ++i)
  {
    Pt const & a = in[i];
    Pt const & b = in[i + 1];
    int32_t const x0 = std::min(a.x, b.x);
    int32_t const x1 = std::max(a.x, b.x);
    int32_t const y0 = std::min(a.y, b.y);
    int32_t const y1 = std::max(a.y, b.y);
    if (!OverlapsTile(x0, y0, x1, y1, kClipMargin))
    {
      if (cur.size() >= 2)
        runs.push_back(std::move(cur));
      cur.clear();
      continue;
    }
    if (cur.empty() || cur.back().x != a.x || cur.back().y != a.y)
      cur.push_back(a);
    cur.push_back(b);
  }
  if (cur.size() >= 2)
    runs.push_back(std::move(cur));
  return runs;
}

// Simplify a point sequence to at most maxPts by dropping near-duplicate points
// and evenly striding if still too long.
std::vector<Pt> SimplifyRing(std::vector<Pt> const & in, size_t maxPts, bool closed, int32_t minStep = 24)
{
  std::vector<Pt> out;
  out.reserve(std::min(in.size(), maxPts));
  for (auto const & p : in)
  {
    if (out.empty() || std::abs(p.x - out.back().x) + std::abs(p.y - out.back().y) >= minStep)
      out.push_back(p);
  }
  if (!in.empty() && !closed && !out.empty() && (out.back().x != in.back().x || out.back().y != in.back().y))
    out.push_back(in.back());
  if (closed && out.size() > 2 && out.front().x == out.back().x && out.front().y == out.back().y)
    out.pop_back();
  if (out.size() <= maxPts)
    return out;
  std::vector<Pt> decimated;
  decimated.reserve(maxPts);
  double const step = static_cast<double>(out.size() - 1) / static_cast<double>(maxPts - 1);
  for (size_t i = 0; i < maxPts; ++i)
  {
    size_t const idx = std::min(out.size() - 1, static_cast<size_t>(std::lround(i * step)));
    decimated.push_back(out[idx]);
  }
  return decimated;
}

// Reconstruct boundary rings from triangulated area mesh by cancelling shared
// opposite directed edges (A->B cancels B->A).
std::vector<std::vector<Pt>> ExtractBoundaryRings(std::vector<Pt> const & triPts)
{
  // Map directed edge (a, b) -> count. If (b, a) exists, decrement it instead.
  struct EdgeKey
  {
    uint64_t a, b;
    bool operator==(EdgeKey const & o) const { return a == o.a && b == o.b; }
  };
  struct EdgeHash
  {
    size_t operator()(EdgeKey const & k) const noexcept
    {
      return std::hash<uint64_t>{}(k.a) ^ (std::hash<uint64_t>{}(k.b) * 0x9E3779B97F4A7C15ULL);
    }
  };

  std::unordered_map<EdgeKey, int, EdgeHash> edges;
  edges.reserve(triPts.size());

  auto addEdge = [&](Pt const & p0, Pt const & p1)
  {
    uint64_t const a = PackPt(p0.x, p0.y);
    uint64_t const b = PackPt(p1.x, p1.y);
    if (a == b)
      return;
    EdgeKey const rev{b, a};
    auto it = edges.find(rev);
    if (it != edges.end())
    {
      if (--(it->second) == 0)
        edges.erase(it);
    }
    else
    {
      ++edges[EdgeKey{a, b}];
    }
  };

  for (size_t i = 0; i + 2 < triPts.size(); i += 3)
  {
    addEdge(triPts[i], triPts[i + 1]);
    addEdge(triPts[i + 1], triPts[i + 2]);
    addEdge(triPts[i + 2], triPts[i]);
  }

  // Build adjacency from remaining boundary edges.
  std::unordered_map<uint64_t, std::vector<uint64_t>> adj;
  adj.reserve(edges.size());
  for (auto const & kv : edges)
  {
    for (int c = 0; c < kv.second; ++c)
      adj[kv.first.a].push_back(kv.first.b);
  }

  std::vector<std::vector<Pt>> rings;
  for (auto & kv : adj)
  {
    while (!kv.second.empty() && rings.size() < kMaxRings)
    {
      uint64_t const start = kv.first;
      uint64_t curr = kv.second.back();
      kv.second.pop_back();

      std::vector<Pt> ring;
      ring.push_back({static_cast<int32_t>(start >> 32), static_cast<int32_t>(start & 0xFFFFFFFF)});
      size_t guard = 0;
      while (curr != start && guard++ < 4096)
      {
        ring.push_back({static_cast<int32_t>(curr >> 32), static_cast<int32_t>(curr & 0xFFFFFFFF)});
        auto it = adj.find(curr);
        if (it == adj.end() || it->second.empty())
          break;
        curr = it->second.back();
        it->second.pop_back();
      }
      if (ring.size() >= 3)
        rings.push_back(std::move(ring));
    }
  }
  return rings;
}

bool StartsWith(std::string_view s, std::string_view prefix)
{
  return s.size() >= prefix.size() && s.substr(0, prefix.size()) == prefix;
}

int ClassifyRoad(std::string_view name)
{
  if (!StartsWith(name, "highway-"))
    return -1;
  std::string_view const sub = name.substr(8);
  if (StartsWith(sub, "motorway") || StartsWith(sub, "trunk"))
    return 0;
  if (StartsWith(sub, "primary"))
    return 1;
  if (StartsWith(sub, "secondary") || StartsWith(sub, "tertiary"))
    return 2;
  if (StartsWith(sub, "residential") || StartsWith(sub, "unclassified") ||
      StartsWith(sub, "living_street") || sub == "road")
    return 3;
  if (StartsWith(sub, "service") || StartsWith(sub, "track"))
    return 4;
  if (StartsWith(sub, "cycleway"))
    return 6;
  if (StartsWith(sub, "footway") || StartsWith(sub, "path") || StartsWith(sub, "steps") ||
      StartsWith(sub, "pedestrian") || StartsWith(sub, "bridleway"))
    return 5;
  return -1;
}

int RoadDrawOrder(uint8_t cls)
{
  // Minor roads first, major roads on top (cycleway above footway/service).
  switch (cls)
  {
  case 5: return 0;
  case 4: return 1;
  case 6: return 2;
  case 3: return 3;
  case 2: return 4;
  case 1: return 5;
  case 0: return 6;
  default: return 0;
  }
}
}  // namespace

extern "C"
{
JNIEXPORT jbyteArray JNICALL
Java_app_organicmaps_sdk_Framework_nativeBuildVectorTile(JNIEnv * env, jclass, jint z, jint x, jint y)
{
  if (!g_framework || !g_framework->NativeFramework())
    return nullptr;
  if (z < 0 || z > 22)
    return nullptr;

  uint32_t const n = 1u << static_cast<uint32_t>(z);
  if (x < 0 || y < 0 || static_cast<uint32_t>(x) >= n || static_cast<uint32_t>(y) >= n)
    return nullptr;

  double const tileSize = 360.0 / static_cast<double>(n);
  double const minX = mercator::Bounds::kMinX + static_cast<double>(x) * tileSize;
  double const maxX = minX + tileSize;
  double const maxY = mercator::Bounds::kMaxY - static_cast<double>(y) * tileSize;
  double const minY = maxY - tileSize;

  // Slight query margin so features touching the edge are included.
  double const pad = tileSize * 0.04;
  m2::RectD const rect(std::max(mercator::Bounds::kMinX, minX - pad),
                       std::max(mercator::Bounds::kMinY, minY - pad),
                       std::min(mercator::Bounds::kMaxX, maxX + pad),
                       std::min(mercator::Bounds::kMaxY, maxY + pad));

  auto toTilePt = [&](m2::PointD const & p) -> Pt
  {
    int32_t const u = static_cast<int32_t>(std::lround((p.x - minX) / tileSize * kExtent));
    int32_t const v = static_cast<int32_t>(std::lround((maxY - p.y) / tileSize * kExtent));
    return {ClampCoord(u), ClampCoord(v)};
  };

  std::vector<NvtFeature> greenLayer;
  std::vector<NvtFeature> waterLayer;
  std::vector<NvtFeature> waterwayLayer;
  std::vector<NvtFeature> buildingLayer;
  std::vector<NvtFeature> roadLayer;
  std::vector<NvtFeature> railLayer;
  std::vector<NvtFeature> labelLayer;

  std::vector<std::string> strings;
  std::unordered_map<std::string, uint8_t> stringIndex;
  std::unordered_set<std::string> seenStreetLabels;

  auto internString = [&](std::string_view raw) -> uint8_t
  {
    if (raw.empty())
      return 0xFF;
    std::string s = TruncateUtf8(raw, kMaxLabelBytes);
    if (s.empty())
      return 0xFF;
    auto it = stringIndex.find(s);
    if (it != stringIndex.end())
      return it->second;
    if (strings.size() >= kMaxStrings)
      return 0xFF;
    uint8_t const id = static_cast<uint8_t>(strings.size());
    strings.push_back(s);
    stringIndex.emplace(std::move(s), id);
    return id;
  };

  auto addLabel = [&](uint8_t kind, uint8_t rank, Pt pt, std::string_view rawName,
                      uint8_t flags = 0)
  {
    if (pt.x < 64 || pt.x > kExtent - 64 || pt.y < 64 || pt.y > kExtent - 64)
      return;
    if (labelLayer.size() >= 24)
      return;
    uint8_t const nid = internString(rawName);
    if (nid == 0xFF)
      return;
    NvtFeature lf;
    lf.geom = 2;
    lf.cls = kind;
    lf.flags = flags;
    lf.nameId = nid;
    lf.rank = rank;
    lf.rings.push_back({pt});
    labelLayer.push_back(std::move(lf));
  };

  int const mwmScale = std::clamp(static_cast<int>(z), 0, scales::GetUpperScale());
  auto const & cl = classif();
  DataSource const & ds = g_framework->NativeFramework()->GetDataSource();

  ds.ForEachInRect(
      [&](FeatureType & ft)
      {
        feature::GeomType const geom = ft.GetGeomType();
        feature::TypesHolder const types(ft);

        int roadCls = -1;
        int railCls = -1;
        int waterwayCls = -1;
        bool isWater = false;
        bool isGreen = false;
        bool isBuilding = false;
        int placeRank = -1;

        for (uint32_t t : types)
        {
          std::string const name = cl.GetReadableObjectName(t);
          if (geom == feature::GeomType::Line)
          {
            int const rc = ClassifyRoad(name);
            if (rc >= 0 && (roadCls < 0 || RoadDrawOrder(static_cast<uint8_t>(rc)) >
                                               RoadDrawOrder(static_cast<uint8_t>(roadCls))))
              roadCls = rc;
            else if (StartsWith(name, "railway-tram"))
              railCls = 1;
            else if (StartsWith(name, "railway-rail") || StartsWith(name, "railway-light_rail"))
              railCls = 0;
            else if (StartsWith(name, "waterway-river"))
              waterwayCls = 0;
            else if (StartsWith(name, "waterway-stream") || StartsWith(name, "waterway-canal"))
              waterwayCls = 1;
          }
          else if (geom == feature::GeomType::Area)
          {
            if (name == "building" || StartsWith(name, "building-"))
              isBuilding = true;
            else if (StartsWith(name, "natural-water") || StartsWith(name, "waterway-riverbank") ||
                     StartsWith(name, "natural-coastline") || StartsWith(name, "landuse-reservoir") ||
                     StartsWith(name, "landuse-basin"))
              isWater = true;
            else if (StartsWith(name, "leisure-park") || StartsWith(name, "leisure-garden") ||
                     StartsWith(name, "leisure-nature_reserve") || StartsWith(name, "landuse-forest") ||
                     StartsWith(name, "landuse-grass") || StartsWith(name, "landuse-meadow") ||
                     StartsWith(name, "landuse-recreation_ground") || StartsWith(name, "natural-wood") ||
                     StartsWith(name, "natural-grassland") || StartsWith(name, "natural-scrub"))
              isGreen = true;
          }
          else if (geom == feature::GeomType::Point)
          {
            if (StartsWith(name, "place-city") || StartsWith(name, "place-town"))
              placeRank = 0;
            else if (StartsWith(name, "place-suburb") || StartsWith(name, "place-village") ||
                     StartsWith(name, "place-neighbourhood"))
              placeRank = 1;
          }
        }

        if (geom == feature::GeomType::Point)
        {
          if (placeRank >= 0)
          {
            std::string_view const label = ft.GetReadableName();
            if (!label.empty())
            {
              Pt pt{0, 0};
              bool hasPt = false;
              ft.ForEachPoint(
                  [&](m2::PointD const & p)
                  {
                    if (!hasPt)
                    {
                      pt = toTilePt(p);
                      hasPt = true;
                    }
                  },
                  mwmScale);
              if (hasPt)
                addLabel(kLabelPlace, static_cast<uint8_t>(placeRank), pt, label);
            }
          }
          return;
        }

        if (geom == feature::GeomType::Line)
        {
          // Skip minor paths at low zoom to keep coarse fallback tiles compact.
          if (roadCls == 5 && z < 17)
            roadCls = -1;
          if (roadCls == 4 && z < 16)
            roadCls = -1;
          if (roadCls == 3 && z < 15)
            roadCls = -1;
          if (roadCls < 0 && railCls < 0 && waterwayCls < 0)
            return;

          std::vector<Pt> rawPts;
          ft.ForEachPoint([&](m2::PointD const & p) { rawPts.push_back(toTilePt(p)); }, mwmScale);
          auto runs = ClipPolylineToTile(rawPts);
          for (auto & run : runs)
          {
            auto pts = SimplifyRing(run, kMaxLinePoints, false, 24);
            if (pts.size() < 2)
              continue;

            if (roadCls >= 0)
            {
              if (roadLayer.size() < 400)
              {
                std::string_view const rname = ft.GetReadableName();
                if (!rname.empty() && (roadCls <= 3 || roadCls == 6) && z >= 15)
                {
                  std::string key(rname);
                  if (seenStreetLabels.insert(key).second)
                  {
                    size_t const midIdx = pts.size() / 2;
                    Pt const mid = pts[midIdx];
                    size_t i0 = midIdx > 0 ? midIdx - 1 : 0;
                    size_t i1 = midIdx + 1 < pts.size() ? midIdx + 1 : pts.size() - 1;
                    while (i0 > 0)
                    {
                      int64_t const ddx = pts[i1].x - pts[i0].x;
                      int64_t const ddy = pts[i1].y - pts[i0].y;
                      if (ddx * ddx + ddy * ddy >= 256 * 256)
                        break;
                      --i0;
                    }
                    while (i1 + 1 < pts.size())
                    {
                      int64_t const ddx = pts[i1].x - pts[i0].x;
                      int64_t const ddy = pts[i1].y - pts[i0].y;
                      if (ddx * ddx + ddy * ddy >= 256 * 256)
                        break;
                      ++i1;
                    }
                    double const tdx = static_cast<double>(pts[i1].x - pts[i0].x);
                    double const tdy = static_cast<double>(pts[i1].y - pts[i0].y);
                    uint8_t angleFlag = 0;
                    if (tdx * tdx + tdy * tdy >= 16.0)
                    {
                      double const degD =
                          std::atan2(tdy, tdx) * (180.0 / 3.14159265358979323846);
                      int deg = static_cast<int>(std::lround(degD)) % 180;
                      if (deg < 0)
                        deg += 180;
                      angleFlag = static_cast<uint8_t>(deg + 1);
                    }
                    uint8_t const rank = static_cast<uint8_t>(3 + std::min(roadCls, 5));
                    addLabel(kLabelStreet, rank, mid, rname, angleFlag);
                  }
                }
                NvtFeature f;
                f.geom = 0;
                f.cls = static_cast<uint8_t>(roadCls);
                f.rings.push_back(std::move(pts));
                roadLayer.push_back(std::move(f));
              }
            }
            else if (waterwayCls >= 0)
            {
              if (waterwayLayer.size() < 120)
              {
                NvtFeature f;
                f.geom = 0;
                f.cls = static_cast<uint8_t>(waterwayCls);
                f.rings.push_back(std::move(pts));
                waterwayLayer.push_back(std::move(f));
              }
            }
            else if (railCls >= 0 && z >= 14)
            {
              if (railLayer.size() < 120)
              {
                NvtFeature f;
                f.geom = 0;
                f.cls = static_cast<uint8_t>(railCls);
                f.rings.push_back(std::move(pts));
                railLayer.push_back(std::move(f));
              }
            }
          }
          return;
        }

        if (geom == feature::GeomType::Area)
        {
          if (isBuilding && z < 16)
            isBuilding = false;
          if (!isBuilding && !isWater && !isGreen)
            return;
          if (isBuilding && buildingLayer.size() >= 250)
            return;
          if (isWater && waterLayer.size() >= 80)
            return;
          if (isGreen && greenLayer.size() >= 80)
            return;

          std::vector<Pt> triPts;
          ft.ForEachTriangle(
              [&](m2::PointD const & p0, m2::PointD const & p1, m2::PointD const & p2)
              {
                Pt const a = toTilePt(p0);
                Pt const b = toTilePt(p1);
                Pt const c = toTilePt(p2);
                int32_t const minTx = std::min({a.x, b.x, c.x});
                int32_t const maxTx = std::max({a.x, b.x, c.x});
                int32_t const minTy = std::min({a.y, b.y, c.y});
                int32_t const maxTy = std::max({a.y, b.y, c.y});
                if (!OverlapsTile(minTx, minTy, maxTx, maxTy, kClipMargin))
                  return;
                triPts.push_back(a);
                triPts.push_back(b);
                triPts.push_back(c);
              },
              mwmScale);
          if (triPts.size() < 3)
            return;

          auto rings = ExtractBoundaryRings(triPts);
          if (rings.empty())
            return;

          // Distribute point budget across rings (<= kMaxPolyPoints total).
          size_t const perRingMax = std::max<size_t>(3, kMaxPolyPoints / rings.size());
          NvtFeature f;
          f.geom = 1;
          f.cls = 0;
          size_t totalPts = 0;
          for (auto & r : rings)
          {
            auto simp = SimplifyRing(r, perRingMax, true, isBuilding ? 16 : 32);
            if (simp.size() < 3)
              continue;
            if (totalPts + simp.size() > kMaxPolyPoints)
              break;
            totalPts += simp.size();
            f.rings.push_back(std::move(simp));
            if (f.rings.size() >= kMaxRings)
              break;
          }
          if (f.rings.empty() || totalPts < 3)
            return;

          if (isWater || isGreen)
          {
            std::string_view const aname = ft.GetReadableName();
            if (!aname.empty())
            {
              m2::RectD const lim = ft.GetLimitRect(mwmScale);
              Pt const center = toTilePt(lim.Center());
              addLabel(isWater ? kLabelWater : kLabelPark, 2, center, aname);
            }
          }

          if (isBuilding)
            buildingLayer.push_back(std::move(f));
          else if (isWater)
            waterLayer.push_back(std::move(f));
          else if (isGreen)
            greenLayer.push_back(std::move(f));
        }
      },
      rect, mwmScale);

  // Sort roads so major roads paint on top of minor roads.
  std::stable_sort(roadLayer.begin(), roadLayer.end(), [](NvtFeature const & a, NvtFeature const & b)
                   { return RoadDrawOrder(a.cls) < RoadDrawOrder(b.cls); });

  struct LayerSpec
  {
    uint8_t id;
    std::vector<NvtFeature> const * feats;
  };
  std::vector<LayerSpec> layers;
  auto pushLayer = [&](uint8_t id, std::vector<NvtFeature> const & feats)
  {
    if (!feats.empty())
      layers.push_back({id, &feats});
  };
  pushLayer(kLayerGreen, greenLayer);
  pushLayer(kLayerWater, waterLayer);
  pushLayer(kLayerWaterway, waterwayLayer);
  pushLayer(kLayerBuilding, buildingLayer);
  pushLayer(kLayerRoad, roadLayer);
  pushLayer(kLayerRail, railLayer);
  pushLayer(kLayerLabel, labelLayer);

  // NVT1 requires layer_count >= 1; emit an empty road layer for blank tiles.
  if (layers.empty())
    layers.push_back({kLayerRoad, &roadLayer});

  std::vector<uint8_t> out;
  out.reserve(4096);

  // Header (16 bytes).
  out.push_back('N');
  out.push_back('V');
  out.push_back('T');
  out.push_back('1');
  out.push_back(1);  // version
  out.push_back(labelLayer.empty() ? 0 : 1);
  PutU16(out, kExtent);
  out.push_back(static_cast<uint8_t>(z));
  out.push_back(static_cast<uint8_t>(layers.size()));
  PutU16(out, static_cast<uint16_t>(strings.size()));
  PutU32(out, 0);  // reserved

  // String table.
  for (auto const & s : strings)
  {
    out.push_back(static_cast<uint8_t>(s.size()));
    out.insert(out.end(), s.begin(), s.end());
  }

  // Layers.
  for (auto const & l : layers)
  {
    out.push_back(l.id);
    uint16_t const fcount = static_cast<uint16_t>(std::min<size_t>(l.feats->size(), 65535));
    PutU16(out, fcount);
    for (uint16_t i = 0; i < fcount; ++i)
    {
      NvtFeature const & f = (*l.feats)[i];
      out.push_back(f.geom);
      out.push_back(f.cls);
      out.push_back(f.flags);
      out.push_back(f.nameId);
      out.push_back(f.rank);
      out.push_back(static_cast<uint8_t>(f.rings.size()));
      int32_t curX = 0;
      int32_t curY = 0;
      for (auto const & ring : f.rings)
      {
        PutU16(out, static_cast<uint16_t>(ring.size()));
        for (auto const & p : ring)
        {
          PutVarint(out, ZigZag(p.x - curX));
          PutVarint(out, ZigZag(p.y - curY));
          curX = p.x;
          curY = p.y;
        }
      }
    }
  }

  jbyteArray arr = env->NewByteArray(static_cast<jsize>(out.size()));
  if (!arr)
    return nullptr;
  env->SetByteArrayRegion(arr, 0, static_cast<jsize>(out.size()),
                          reinterpret_cast<jbyte const *>(out.data()));
  return arr;
}
}  // extern "C"
