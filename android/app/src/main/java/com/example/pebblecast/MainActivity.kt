package com.example.pebblecast

import android.os.Bundle
import android.util.Log
import android.view.Menu
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.cast.framework.CastButtonFactory
import com.google.android.gms.cast.framework.CastContext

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
 * Watch traffic does not depend on this Activity being open: commands arrive at
 * [PebbleListenerService]. What this Activity owns is the *push* side — [CastSessionObserver]
 * is registered only while the UI is started (README_ARCH.md §7), so unsolicited status
 * pushes stop when the user leaves. Making them survive in the background is a Phase 3
 * concern and needs a foreground service, not a leaked listener.
 */
class MainActivity : AppCompatActivity() {

    private val controller by lazy { CastController(applicationContext) }
    private val publisher by lazy { StatusPublisher(applicationContext, lifecycleScope) }
    private val observer by lazy {
        // lifecycleScope dispatches on the main thread, which is what the Cast reads inside
        // the observer require.
        CastSessionObserver(applicationContext, controller, publisher, lifecycleScope)
    }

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

        // Initialise early so discovery and any reconnection are already under way.
        // KNOWN GAP (not a guess — javap shows
        // `getSharedInstance(Context) throws IllegalStateException` in 21.2.0): on a device
        // with Google Play services missing or out of date this throws and crashes the app at
        // launch. Before shipping, gate it on GoogleApiAvailability and show a real message,
        // or use the `getSharedInstance(Context, Executor)` overload that returns a Task.
        @Suppress("DEPRECATION")   // see the note in CastController
        CastContext.getSharedInstance(this)
    }

    override fun onStart() {
        super.onStart()
        observer.start()
    }

    override fun onStop() {
        observer.stop()
        super.onStop()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main, menu)
        CastButtonFactory.setUpMediaRouteButton(
            applicationContext,
            menu,
            R.id.media_route_menu_item
        )
        return true
    }

    private fun onLoadClicked() {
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
                observer.requestPublish()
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
    }
}
