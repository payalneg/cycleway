package app.organicmaps.vesc

import app.organicmaps.R
import app.organicmaps.sdk.Router

/**
 * The vehicle a route is built for, as the rider thinks of it.
 *
 * Organic Maps only has three routing profiles: car, bicycle and on foot. A
 * motorcycle rides the same roads as a car, so it shares the car profile; the
 * separate entry exists because "car" is the wrong word on a bike dashboard,
 * and because it is the default here.
 */
enum class VescVehicle(val router: Router, val labelRes: Int) {
    MOTORCYCLE(Router.Vehicle, R.string.vesc_vehicle_motorcycle),
    CAR(Router.Vehicle, R.string.vesc_vehicle_car),
    BICYCLE(Router.Bicycle, R.string.vesc_vehicle_bicycle),
    PEDESTRIAN(Router.Pedestrian, R.string.vesc_vehicle_pedestrian),
    ;

    companion object {
        /** The default for a dashboard that lives on a two-wheeler. */
        val DEFAULT = MOTORCYCLE

        @JvmStatic
        fun byName(name: String?): VescVehicle? = entries.firstOrNull { it.name == name }

        /** The pick that matches a routing profile, for keeping both in step. */
        @JvmStatic
        fun of(router: Router): VescVehicle = when (router) {
            Router.Bicycle -> BICYCLE
            Router.Pedestrian -> PEDESTRIAN
            else -> CAR
        }
    }
}
