#pragma once

#include <string>

enum MapStyle
{
  MapStyleDefaultLight = 0,
  MapStyleDefaultDark = 1,
  MapStyleMerged = 2,
  MapStyleVehicleLight = 3,
  MapStyleVehicleDark = 4,
  MapStyleOutdoorsLight = 5,
  MapStyleOutdoorsDark = 6,
  MapStyleGMapsLight = 7,
  MapStyleGMapsDark = 8,
  MapStyleCartoDBLight = 9,
  MapStyleCartoDBDark = 10,
  MapStyleMonoLight = 11,
  MapStyleMonoDark = 12,
  MapStyleNeonLight = 13,
  MapStyleNeonDark = 14,
  // Add new map style here

  // Specifies number of MapStyle enum values, must be last
  MapStyleCount
};

extern MapStyle const kDefaultMapStyle;

extern MapStyle MapStyleFromSettings(std::string const & str);
extern std::string MapStyleToString(MapStyle mapStyle);
extern std::string DebugPrint(MapStyle mapStyle);
extern bool MapStyleIsDark(MapStyle mapStyle);
extern MapStyle GetDarkMapStyleVariant(MapStyle mapStyle);
extern MapStyle GetLightMapStyleVariant(MapStyle mapStyle);
