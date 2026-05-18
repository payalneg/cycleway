#include "app/organicmaps/sdk/core/jni_helper.hpp"

#include "app/organicmaps/sdk/Framework.hpp"

#include "indexer/map_style.hpp"

extern "C"
{
JNIEXPORT void Java_app_organicmaps_sdk_Router_nativeSet(JNIEnv *, jclass, jint /*routerType*/)
{
  // Bicycle-only fork: ignore the Java-side value and always set Bicycle.
  frm()->GetRoutingManager().SetRouter(routing::RouterType::Bicycle);
}

JNIEXPORT jint Java_app_organicmaps_sdk_Router_nativeGet(JNIEnv *, jclass)
{
  return static_cast<jint>(routing::RouterType::Bicycle);
}

JNIEXPORT jint Java_app_organicmaps_sdk_Router_nativeGetLastUsed(JNIEnv *, jclass)
{
  return static_cast<jint>(routing::RouterType::Bicycle);
}

JNIEXPORT jint Java_app_organicmaps_sdk_Router_nativeGetBest(JNIEnv *, jclass, jdouble, jdouble, jdouble, jdouble)
{
  return static_cast<jint>(routing::RouterType::Bicycle);
}
}
