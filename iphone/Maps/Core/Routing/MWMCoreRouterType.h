#import "MWMRouterType.h"

#include "routing/router.hpp"

// Bicycle-only fork: only one router type exists. The MWMRouterType aliases (Vehicle/Pedestrian/
// PublicTransport/Ruler) collapse to MWMRouterTypeBicycle in MWMRouterType.h.
static inline routing::RouterType coreRouterType(MWMRouterType /*type*/)
{
  return routing::RouterType::Bicycle;
}

static inline MWMRouterType routerType(routing::RouterType /*type*/)
{
  return MWMRouterTypeBicycle;
}
