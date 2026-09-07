package com.example.pebblecast

import android.content.Context
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.OptionsProvider
import com.google.android.gms.cast.framework.SessionProvider
import com.google.android.gms.cast.framework.media.CastMediaOptions

/**
 * Cast configuration, per README_ARCH.md §6.3.
 *
 * Found by name via the OPTIONS_PROVIDER_CLASS_NAME meta-data in AndroidManifest.xml, so it
 * is never constructed from this source — renaming or moving it breaks Cast at runtime, not
 * at compile time.
 *
 * The MVP uses the **Default Media Receiver**: it plays standard media URLs over the media
 * namespace with no Cast Developer Console registration. A custom Web Receiver (and its own
 * application ID) is only needed for authentication, custom receiver UI, DRM, or
 * application-specific messages — none of which this remote does.
 */
class CastOptionsProvider : OptionsProvider {

    override fun getCastOptions(context: Context): CastOptions =
        CastOptions.Builder()
            .setReceiverApplicationId(
                CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID
            )
            // Lets the framework rejoin a session this app owns after a transient network
            // drop, which is what makes step 9 of README_ARCH.md §11's end-to-end test pass.
            .setEnableReconnectionService(true)
            // Without this block the SDK's default CastMediaOptions applies, which enables a
            // media notification posted by MediaNotificationService from a `mediaPlayback`
            // foreground service. Since API 34 that service type requires
            // FOREGROUND_SERVICE_MEDIA_PLAYBACK; this app declares only
            // FOREGROUND_SERVICE_CONNECTED_DEVICE, and the SDK does not catch the
            // SecurityException that startForeground() then throws — so the *first media
            // load* killed the process on a Pixel 10 Pro (Android 17, API 37). The watch
            // still appeared to work, because every AppMessage re-binds
            // PebbleListenerService and restarts the process, which hides the crash.
            //
            // StatusPushService already owns an ongoing notification for exactly this
            // session (README_ARCH.md §9), so the SDK's second one buys nothing here. Turning
            // it off keeps the permission set unchanged rather than adding an FGS type this
            // app has no other use for.
            .setCastMediaOptions(
                CastMediaOptions.Builder()
                    .setNotificationOptions(null)
                    .setMediaSessionEnabled(false)
                    .build()
            )
            .build()

    // No custom SessionProvider: only Cast sessions, no other route type.
    override fun getAdditionalSessionProviders(context: Context): List<SessionProvider>? = null
}
