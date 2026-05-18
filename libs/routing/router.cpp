#include "routing/router.hpp"

namespace routing
{
std::string ToString(RouterType type)
{
  switch (type)
  {
  case RouterType::Bicycle: return "bicycle";
  case RouterType::Count: return "count";
  }
  ASSERT(false, ());
  return "Error";
}

RouterType FromString(std::string const & /*str*/)
{
  // Only bicycle routing is supported. Legacy values ("vehicle", "pedestrian", "transit",
  // "ruler") from previously saved settings are silently migrated to Bicycle.
  return RouterType::Bicycle;
}

std::string DebugPrint(RouterType type)
{
  return ToString(type);
}
}  //  namespace routing
