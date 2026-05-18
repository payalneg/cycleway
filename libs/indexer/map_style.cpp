#include "indexer/map_style.hpp"

#include "base/assert.hpp"

MapStyle const kDefaultMapStyle = MapStyleGMapsLight;

MapStyle MapStyleFromSettings(std::string const & str)
{
  // MapStyleMerged is service style. It's unavailable for users.
  if (str == "MapStyleDefaultLight")
    return MapStyleDefaultLight;
  else if (str == "MapStyleDefaultDark")
    return MapStyleDefaultDark;
  else if (str == "MapStyleVehicleLight")
    return MapStyleVehicleLight;
  else if (str == "MapStyleVehicleDark")
    return MapStyleVehicleDark;
  else if (str == "MapStyleOutdoorsLight")
    return MapStyleOutdoorsLight;
  else if (str == "MapStyleOutdoorsDark")
    return MapStyleOutdoorsDark;
  else if (str == "MapStyleGMapsLight")
    return MapStyleGMapsLight;
  else if (str == "MapStyleGMapsDark")
    return MapStyleGMapsDark;
  else if (str == "MapStyleCartoDBLight")
    return MapStyleCartoDBLight;
  else if (str == "MapStyleCartoDBDark")
    return MapStyleCartoDBDark;
  else if (str == "MapStyleMonoLight")
    return MapStyleMonoLight;
  else if (str == "MapStyleMonoDark")
    return MapStyleMonoDark;
  else if (str == "MapStyleNeonLight")
    return MapStyleNeonLight;
  else if (str == "MapStyleNeonDark")
    return MapStyleNeonDark;

  return kDefaultMapStyle;
}

std::string MapStyleToString(MapStyle mapStyle)
{
  switch (mapStyle)
  {
  case MapStyleDefaultDark: return "MapStyleDefaultDark";
  case MapStyleDefaultLight: return "MapStyleDefaultLight";
  case MapStyleMerged: return "MapStyleMerged";
  case MapStyleVehicleDark: return "MapStyleVehicleDark";
  case MapStyleVehicleLight: return "MapStyleVehicleLight";
  case MapStyleOutdoorsDark: return "MapStyleOutdoorsDark";
  case MapStyleOutdoorsLight: return "MapStyleOutdoorsLight";
  case MapStyleGMapsLight: return "MapStyleGMapsLight";
  case MapStyleGMapsDark: return "MapStyleGMapsDark";
  case MapStyleCartoDBLight: return "MapStyleCartoDBLight";
  case MapStyleCartoDBDark: return "MapStyleCartoDBDark";
  case MapStyleMonoLight: return "MapStyleMonoLight";
  case MapStyleMonoDark: return "MapStyleMonoDark";
  case MapStyleNeonLight: return "MapStyleNeonLight";
  case MapStyleNeonDark: return "MapStyleNeonDark";

  case MapStyleCount: break;
  }
  ASSERT(false, ());
  return std::string();
}

std::string DebugPrint(MapStyle mapStyle)
{
  return MapStyleToString(mapStyle);
}

bool MapStyleIsDark(MapStyle mapStyle)
{
  for (auto const darkStyle : {MapStyleDefaultDark, MapStyleVehicleDark, MapStyleOutdoorsDark, MapStyleGMapsDark,
                               MapStyleCartoDBDark, MapStyleMonoDark, MapStyleNeonDark})
    if (mapStyle == darkStyle)
      return true;
  return false;
}

MapStyle GetDarkMapStyleVariant(MapStyle mapStyle)
{
  if (MapStyleIsDark(mapStyle) || mapStyle == MapStyleMerged)
    return mapStyle;

  switch (mapStyle)
  {
  case MapStyleDefaultLight: return MapStyleDefaultDark;
  case MapStyleVehicleLight: return MapStyleVehicleDark;
  case MapStyleOutdoorsLight: return MapStyleOutdoorsDark;
  case MapStyleGMapsLight: return MapStyleGMapsDark;
  case MapStyleCartoDBLight: return MapStyleCartoDBDark;
  case MapStyleMonoLight: return MapStyleMonoDark;
  case MapStyleNeonLight: return MapStyleNeonDark;
  default: CHECK(false, ()); return MapStyleDefaultDark;
  }
}

MapStyle GetLightMapStyleVariant(MapStyle mapStyle)
{
  if (!MapStyleIsDark(mapStyle))
    return mapStyle;

  switch (mapStyle)
  {
  case MapStyleDefaultDark: return MapStyleDefaultLight;
  case MapStyleVehicleDark: return MapStyleVehicleLight;
  case MapStyleOutdoorsDark: return MapStyleOutdoorsLight;
  case MapStyleGMapsDark: return MapStyleGMapsLight;
  case MapStyleCartoDBDark: return MapStyleCartoDBLight;
  case MapStyleMonoDark: return MapStyleMonoLight;
  case MapStyleNeonDark: return MapStyleNeonLight;
  default: CHECK(false, ()); return MapStyleDefaultLight;
  }
}
