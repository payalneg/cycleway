# VESC Display head unit

This fork adds a BLE link to the **ESP32-P4 VESC Display** — the bike head unit
with an 800×480 panel that shows the dashboard and the navigation screen. The
phone keeps doing what it is good at (routing, map data, GPS); the head unit
draws the map, the route line and the next turn from what the phone sends.

Scope: **navigation only**, but self-contained: pairing (find / forget / link
state) and the "send navigation" switch are in Navigator's own Settings → VESC
Display, so it works without the companion app installed. Notification and media
forwarding, the bike battery, firmware updates, files and the LISP editor live in
**VESC Display Settings**; the same settings screen has a button that opens it.

## What it does

While a route is being followed, with the phone's screen off and in a pocket:

- `ROUTE` — the active route line, sent once per route (and again when the
  route is rebuilt). The C++ side hands it out through
  `Framework.nativeGetRoutePolyline()`; it is decimated to at most 2000 points
  and streamed as 1e7 fixed-point lat/lon pairs.
- `GUIDE` — the next manoeuvre, distance to it, distance and time left, once a
  second straight from the same `RoutingInfo` the phone's own guidance shows.
- `VIEW` — position, heading, speed and zoom, twice a second, but only while
  the head unit says its navigator screen is the one being looked at.
- A destination tapped on the panel (`DEST`) is routed from the rider's
  position; guidance starts automatically because the panel has no Start
  button.
- Zoom picked with the panel's own buttons (`ZOOM`) is remembered and applied.

The ground itself is not sent: the head unit composes the map from the vector
package on its microSD card (`STATE` bit 1). Without that package the panel
still shows the line and the manoeuvre, just no streets underneath.

## Transport type

The route screen's picker has **motorcycle**, car, pedestrian, transit,
bicycle and ruler. Organic Maps has no motorcycle profile — a motorcycle rides
the roads a car may ride, so both cells set `Router.Vehicle`; the pick is
remembered in `VescSettings` so the right cell stays checked. The pairing
screen lists the same four everyday types (motorcycle / car / bicycle / on
foot): choosing one there sets the router and re-plans the route on screen.
Either way the choice is applied at start-up, so a rider does not re-pick it on
every launch.

## How it is wired

```
MwmActivity (start/stop navigation)
        |
NavigationService / VescLinkService (both LocationListeners)
        |  Location + RoutingInfo (every fix, screen off included)
        v
app.organicmaps.vesc.VescNavFeed  ──►  VescLink  ──►  GATT (NAV-CTRL / NAV-DATA)
        │  nativeGetRoutePolyline()                     │
        └────────── Framework (JNI, C++) ◄──────────────┘
```

| File | Role |
|---|---|
| `vesc/VescUuids.kt` | NotifBridge UUIDs, head unit's advertised name |
| `vesc/VescProtocol.kt` | NAV opcodes, frame builders, STATE/ACK/DEST parsers |
| `vesc/VescLink.kt` | Scan/connect, one-GATT-op queue, MTU, reconnect, route streaming |
| `vesc/VescLinkService.kt` | Foreground service (`connectedDevice`) that owns the link |
| `vesc/VescNavFeed.kt` | RoutingInfo/Location → VIEW/GUIDE/ROUTE; DEST → route |
| `vesc/VescSettings.kt` | Saved head unit address, zoom, switches |
| `vesc/VescPermissions.kt` | Android 12+ BLUETOOTH_SCAN/CONNECT request |
| `sdk/.../Framework.java` | `nativeGetRoutePolyline()` |
| `sdk/src/main/cpp/.../Framework.cpp` | its JNI implementation |

The protocol is defined by the firmware: `main/ble_nav.h` in
`payalneg/esp32p4-android-auto`. Both sides must be changed together.

## Permissions

`BLUETOOTH_SCAN` (with `neverForLocation`), `BLUETOOTH_CONNECT` and
`FOREGROUND_SERVICE_CONNECTED_DEVICE` are declared in the app manifest and
allowed in `allowedPermissions` in `android/app/build.gradle`, which is checked
against the built APK. On Android 12+ they are requested on the first launch of
the map screen; the link starts as soon as the grant lands.

## Finding the head unit

The firmware advertises the Nordic UART service and its GAP name
(`SuperVESCDisplay`) in the scan response. The first scan filtered on that
service UUID pairs with the matching name and stores its address; later starts
connect straight to it. There is no pairing screen yet (stage 3).

## Build

```bash
cd android
./gradlew assembleFdroidDebug -Parm64      # or assembleGoogleDebug
```

NDK 29 is what the project pins (`propNdkVersion` in
`android/gradle.properties`); NDK 28.2 also compiles the app but is not the
supported toolchain. The C++ core is built by `:sdk:externalNativeBuildDebug`
and takes a while on the first run.

Two Windows-specific gotchas, both unrelated to this feature:

- A plain `git clone` checks the repo's symlinks out as text files (151 of
  them, mostly `values-*/strings.xml`), and `aapt2` then fails with *Content is
  not allowed in prolog*. Enable Developer Mode and `git config core.symlinks
  true` **before** cloning, or replace each of those files with a copy of its
  target.
- `3party/boost` is a submodule whose 171 libraries are submodules themselves;
  `git submodule update --init --recursive --depth 1` inside it puts the sources
  in place. The build then expects headers under `3party/boost/boost`, which
  upstream creates with `b2 headers` as a symlink tree — on a machine without
  symlink privileges, merge `libs/*/include/boost` into that directory with
  real copies instead.

## What this app deliberately does not do

Navigator is the riding app: routing, the map and the BLE feed that puts the
line, the turn and the position on the panel. It pairs the display itself
(Settings → VESC Display), so it does not depend on the companion app.

The head unit's *service* side — notification and media forwarding, the bike
battery, firmware updates over Wi-Fi/BLE/USB, the file manager, the LISP editor,
the ESP32-C3 helper — lives in **VESC Display Settings**. The button at the bottom
of the pairing screen opens it; without it Navigator still routes and guides.

That split has one firmware consequence worth knowing: NotifBridge has a single
writer binding and navigator writes preempt it (`bridge_bind` in
`main/notif_bridge.c`). While Navigator is actively feeding the panel, Lite's
notification writes come back with `INSUFFICIENT_AUTHOR`; they resume about five
seconds after navigation stops. Use Lite for maintenance and Navigator for the
ride.

Brightness and rotation are not on either app's list: they are set on the display
itself and there is no BLE characteristic for them.
