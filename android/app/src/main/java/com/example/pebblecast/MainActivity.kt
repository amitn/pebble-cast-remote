package com.example.pebblecast

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Menu
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.gms.cast.framework.CastButtonFactory
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability

/**
 * The phone-side UI. It does three things and no more (README_ARCH.md §6.4, §10):
 *
 *  1. initialises `CastContext` early, so discovery is running before the user looks for the
 *     Cast button;
 *  2. hosts the **standard** Cast button, which is how the user picks a receiver. Device
 *     selection is never automatic and never happens on the watch (README_ARCH.md §13: never
 *     auto-connect to the first device discovered);
 *  3. loads test media, because the Cast SDK can only reliably control a session this app
 *     owns — the companion has to put something playable on the receiver before the watch
 *     has anything to remote-control.
 *
 * Watch traffic does not depend on this Activity being open. Commands arrive at
 * [PebbleListenerService], which the Pebble/Core host app binds; unsolicited status pushes are
 * owned by [StatusPushService], which registers [CastSessionObserver] for exactly as long as the
 * watch app is open (README_ARCH.md §9).
 *
 * **This Activity deliberately owns no observer of its own.** It used to register one between
 * `onStart` and `onStop`, and that is now the service's job alone — two observers would mean two
 * `SessionManagerListener`s and two AppMessages per Cast event. What is left here is a fallback
 * start: API 31+ can refuse a foreground service started from the background, and a visible
 * Activity is unambiguously allowed to start one, so if the watch app is open and the push
 * service is not running, opening this screen repairs it.
 */
class MainActivity : AppCompatActivity() {

    private val controller by lazy { CastController(applicationContext) }

    /**
     * False when Google Play services is missing or too old. Every Cast entry point is gated
     * on this: `CastContext.getSharedInstance` throws in that situation (javap confirms
     * `throws IllegalStateException` in 21.2.0), and so does `CastButtonFactory`. The app
     * stays usable-but-inert rather than crashing at launch, which is what a Pebble user with
     * a de-Googled or ancient phone would otherwise hit.
     */
    private var castAvailable = false

    private lateinit var urlField: EditText
    private lateinit var titleField: EditText
    private lateinit var statusLabel: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        urlField = findViewById(R.id.media_url)
        titleField = findViewById(R.id.media_title)
        statusLabel = findViewById(R.id.status_label)

        findViewById<Button>(R.id.load_button).setOnClickListener { onLoadClicked() }

        // Initialise early so discovery and any reconnection are already under way — but
        // only if Play services can actually support it. `getSharedInstance(Context)` throws
        // IllegalStateException when Play services is missing or out of date, so calling it
        // unguarded crashes such a device at launch.
        requestNotificationPermissionIfNeeded()

        castAvailable = initialiseCast()
        if (!castAvailable) {
            statusLabel.text = getString(R.string.error_cast_unavailable)
            findViewById<Button>(R.id.load_button).isEnabled = false
        }
    }

    /**
     * Asks once for `POST_NOTIFICATIONS` (a runtime permission from API 33) so that
     * [StatusPushService]'s ongoing notification is actually visible.
     *
     * **Nothing depends on the answer.** A denial hides that notification; the foreground service
     * still runs and status still reaches the watch. There is no result callback and no retry
     * here on purpose: re-asking a user who said no is the behaviour that gets an app muted.
     */
    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        runCatching {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
        }.onFailure { error ->
            Log.w(TAG, "Notification permission request failed: ${error.message}")
        }
    }

    /**
     * @return true if [CastContext] initialised. Never throws: a phone that cannot cast is a
     * supported state here, not a crash.
     */
    private fun initialiseCast(): Boolean {
        // The same probe [StatusPushService] uses, so the phone UI and the background pushes
        // can never disagree about whether this device can cast.
        val status = CastAvailability.playServicesStatus(this)
        if (status != ConnectionResult.SUCCESS) {
            Log.w(TAG, "Google Play services unavailable (status=$status); Cast disabled")
            val availability = GoogleApiAvailability.getInstance()
            // Offers the user the install/update/enable path when there is one. This is the one
            // thing an Activity can do that the service cannot, which is why the dialog stays
            // here and only the probe is shared.
            if (availability.isUserResolvableError(status)) {
                availability.getErrorDialog(this, status, REQUEST_PLAY_SERVICES)?.show()
            }
            return false
        }
        return runCatching {
            @Suppress("DEPRECATION")   // see the note in CastController
            CastContext.getSharedInstance(this)
        }.onFailure { error ->
            Log.w(TAG, "CastContext failed to initialise: ${error.message}")
        }.isSuccess
    }

    /**
     * Fallback start only — see the class KDoc. The service's real trigger is the watch app
     * opening; this covers the case where that start was refused because the process was in the
     * background at the time (API 31+). No watch app open means nothing to push to, so nothing
     * starts.
     */
    override fun onStart() {
        super.onStart()
        if (castAvailable && WatchLink.appOpen && !StatusPushService.isRunning) {
            StatusPushService.start(applicationContext)
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main, menu)
        // CastButtonFactory reaches into CastContext, so it throws on the same phones.
        if (!castAvailable) {
            menu.findItem(R.id.media_route_menu_item)?.isVisible = false
            return true
        }
        CastButtonFactory.setUpMediaRouteButton(
            applicationContext,
            menu,
            R.id.media_route_menu_item
        )
        return true
    }

    private fun onLoadClicked() {
        if (!castAvailable) {
            toast(getString(R.string.error_cast_unavailable))
            return
        }
        val url = urlField.text.toString().trim()
        val title = titleField.text.toString().trim().ifEmpty { getString(R.string.default_title) }

        // The receiver fetches the media itself, over the network, independently of this
        // phone (README_ARCH.md §13). Plain HTTP would be cleartext on the user's LAN and is
        // refused here rather than failing obscurely at the receiver.
        if (!url.startsWith("https://", ignoreCase = true)) {
            toast(getString(R.string.error_https_required))
            return
        }

        val result = controller.loadMedia(url, title)
        result
            .onSuccess {
                // "Requested", not "playing": the load is asynchronous and the receiver may
                // still reject the URL, the MIME type, or the DRM. The truthful answer
                // arrives through the Cast callback and goes to the watch as a STATUS.
                statusLabel.text = getString(R.string.status_load_requested)
                // Reaches the observer only if the push service is live, i.e. only if the watch
                // app is open. With it closed there is nobody to tell, and this is a no-op.
                StatusPushService.requestPublish()
            }
            .onFailure { error ->
                // Never log or display the URL itself: it may be signed (README_ARCH.md §13).
                Log.w(TAG, "Media load rejected locally: ${error.message}")
                statusLabel.text = getString(R.string.status_load_failed)
                toast(error.message ?: getString(R.string.status_load_failed))
            }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private companion object {
        const val TAG = "MainActivity"
        const val REQUEST_PLAY_SERVICES = 9000
        const val REQUEST_NOTIFICATIONS = 9001
    }
}
