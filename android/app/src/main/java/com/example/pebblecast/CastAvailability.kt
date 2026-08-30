package com.example.pebblecast

import android.content.Context
import android.util.Log
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability

/**
 * The one place that answers "can this phone cast at all?".
 *
 * `CastContext.getSharedInstance(Context)` is declared `throws IllegalStateException` (javap,
 * 21.2.0) and does exactly that when Google Play services is missing, disabled or too old — a
 * de-Googled or ancient phone. Every Cast entry point in this module is gated on this check:
 * [MainActivity] (button, observer, load), and now [StatusPushService] too, because a
 * foreground service that crashes on start is worse than no background pushes.
 *
 * This is not "decision logic" of the kind protocol.md §11 keeps in the protocol module: it is
 * a platform capability probe, which by definition cannot live in a pure-JVM build.
 */
object CastAvailability {

    /** The raw `ConnectionResult` status, for the caller that wants to offer a resolution. */
    fun playServicesStatus(context: Context): Int =
        GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context)

    /**
     * True when Cast may be touched. Never throws — a phone that cannot cast is a supported
     * state in this app, not a crash.
     */
    fun isAvailable(context: Context): Boolean {
        val status = runCatching { playServicesStatus(context) }
            .getOrElse { error ->
                Log.w(TAG, "Play services availability check failed: ${error.message}")
                return false
            }
        if (status != ConnectionResult.SUCCESS) {
            Log.w(TAG, "Google Play services unavailable (status=$status); Cast disabled")
            return false
        }
        return true
    }

    private const val TAG = "CastAvailability"
}
