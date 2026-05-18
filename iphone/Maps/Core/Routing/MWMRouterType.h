// Bicycle-only fork: the enum still lists every legacy case so existing Swift switch statements
// keep compiling, but the MWMCoreRouterType bridge collapses every value to Bicycle on the
// C++ side. UI surfaces that picked a non-bicycle type are hidden at the call sites.
typedef NS_ENUM(NSUInteger, MWMRouterType) {
  MWMRouterTypeVehicle,
  MWMRouterTypePedestrian,
  MWMRouterTypePublicTransport,
  MWMRouterTypeBicycle,
  MWMRouterTypeRuler,
};
