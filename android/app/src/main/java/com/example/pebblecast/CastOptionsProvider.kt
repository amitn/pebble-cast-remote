package com.example.pebblecast

import android.content.Context
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.OptionsProvider
import com.google.android.gms.cast.framework.SessionProvider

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
            .build()

    // No custom SessionProvider: only Cast sessions, no other route type.
    override fun getAdditionalSessionProviders(context: Context): List<SessionProvider>? = null
}
