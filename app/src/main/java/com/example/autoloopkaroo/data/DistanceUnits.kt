package com.example.autoloopkaroo.data

import kotlin.math.roundToInt

/** The rider's distance unit on the Karoo (UserProfile), set by the controller: the settings show feet when true. */
object DistanceUnits {
    @Volatile var imperial = false

    /** A short distance of the settings (stored in metres): "120 m" or "394 ft". */
    fun short(m: Float, imperial: Boolean = this.imperial): String =
        if (imperial) "${(m * 3.28084f).roundToInt()} ft" else "${m.roundToInt()} m"
}
