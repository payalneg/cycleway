package app.organicmaps.routing;

import androidx.annotation.NonNull;
import app.organicmaps.sdk.routing.RouteMarkType;

public interface RoutingBottomMenuListener
{
  void onUseMyPositionAsStart();
  void onSearchRoutePoint(@NonNull RouteMarkType type);
  void onRoutingStart();
  void onManageRouteOpen();
  void onSendMapToDevice();
  /** Debug: render the corridor + overview and show a preview without sending over BLE. */
  void onPreviewMapToDevice();
  /** Debug: start navigation and simulate riding along the route (toggle). */
  void onSimulateRide();
}
