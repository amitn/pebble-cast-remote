package com.example.pebblecast

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * Keeps STATUS pushes flowing to the watch when the phone UI is gone.
 *
 * ## Why this exists
 * Inbound commands were never the problem: the Pebble/Core host app *binds*
 * [PebbleListenerService], so a button press on the watch reaches this process whether or not
 * anyone is looking at the phone. The **push** side was the gap. [CastSessionObserver] used to
 * be owned by [MainActivity] and registered only between `onStart` and `onStop`, so the moment
 * the user pocketed the phone, a track change, a pause from another remote, or a session ending
 * on the receiver stopped reaching the watch — the watch then showed confidently stale
 * metadata, which README_ARCH.md §12 lists as a named failure mode.
 *
 * This service now owns that observer, and it is the **only** owner (see [MainActivity]): two
 * registered observers would mean two `SessionManagerListener`s, two `RemoteMediaClient.Callback`s
 * and two AppMessages per Cast event on a Bluetooth link whose whole budget is a few hundred
 * bytes.
 *
 * ## Lifecycle — deliberately tied to the WATCH app, not to the phone app
 * README_ARCH.md §9: publish while the watch app is open, and stop when it closes.
 *
 *  * **Start:** `PebbleListenerService.onAppOpened` (the watch app came to the foreground on the
 *    watch), and [MainActivity.onStart] as a fallback for the case below.
 *  * **Stop:** `PebbleListenerService.onAppClosed`, and `onDestroy` when the listener service
 *    itself goes away. Nothing keeps this running "just in case": a foreground service that
 *    outlives the watch app is a battery complaint with a notification attached.
 *
 * `START_NOT_STICKY` for the same reason — if the system kills the process, the watch app being
 * open again is what should bring this back, not the service restarting into a world where
 * nobody is listening.
 *
 * ## VERIFY: starting a foreground service from the background
 * `onAppOpened` arrives while the process may be entirely in the background, and API 31+ refuses
 * `startForegroundService` from the background unless an exemption applies. Being bound by the
 * Pebble/Core host app may or may not qualify (a companion-device exemption exists, but it is the
 * *companion manager* app — Pebble/Core — that holds it, not this app). Both the start and the
 * `startForeground` call are therefore wrapped: a refusal is logged and the service stops itself
 * cleanly instead of taking the crash. The degradation is "no background pushes on that phone",
 * and opening the phone app (a visible app is unambiguously allowed to start one) recovers it.
 * This needs a device to settle; see app/README.md.
 */
class StatusPushService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val controller by lazy { CastController(applicationContext) }
    private val publisher by lazy { StatusPublisher(applicationContext, scope) }

    /**
     * Created lazily and only once Cast has been confirmed usable: constructing it is harmless,
     * but `start()` touches `CastContext`, which throws without Play services.
     */
    private var observer: CastSessionObserver? = null

    override fun onBind(intent: Intent?): IBinder? = null   // started, never bound

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // FIRST, before anything that can fail or return early: a service launched with
        // startForegroundService() that does not call startForeground() within a few seconds is
        // killed with a RemoteServiceException. If the promotion itself is refused, stopping
        // immediately is what keeps that promise instead of crashing.
        if (!promoteToForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }

        // The castAvailable guard from MainActivity, enforced here too. A phone without usable
        // Play services must not start Cast work from a service either — CastSessionObserver's
        // first act is CastContext.getSharedInstance, which throws on exactly those phones.
        if (!CastAvailability.isAvailable(applicationContext)) {
            Log.w(TAG, "Cast unavailable; not starting the status observer")
            stopSelf()
            return START_NOT_STICKY
        }

        startObserver()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopObserver()
        scope.cancel()
        instance = null
        super.onDestroy()
    }

    // ---------------------------------------------------------------- observer ownership

    /** Idempotent: a second `onStartCommand` (a second `onAppOpened`) must not double-register. */
    private fun startObserver() {
        if (observer != null) return
        val created = CastSessionObserver(applicationContext, controller, publisher, scope)
        // Cast initialisation can still fail for a reason the availability probe cannot see
        // (a disabled Play services module, a transient init failure). Losing background pushes
        // is acceptable; crashing a foreground service is not.
        runCatching { created.start() }
            .onSuccess { observer = created }
            .onFailure { error ->
                Log.w(TAG, "Cast observer failed to start: ${error.message}")
                stopSelf()
            }
    }

    private fun stopObserver() {
        observer?.let { runCatching { it.stop() } }
        observer = null
    }

    // ---------------------------------------------------------------- foreground notification

    /**
     * @return true if this service is now in the foreground.
     *
     * `POST_NOTIFICATIONS` (runtime, API 33+) is deliberately NOT checked here. A denied
     * notification permission hides the notification; it does not stop the foreground service
     * from running, and the pushes this service exists for keep working. Gating on the
     * permission would turn a cosmetic denial into a functional outage.
     */
    private fun promoteToForeground(): Boolean = runCatching {
        createChannel()
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // API 34+ requires a type; API 29+ accepts this overload, so there is no reason to
            // wait until 34 to be explicit about what this service is for.
            //
            // VERIFY: on API 34+ this type additionally requires the app to hold one permission
            // from a prerequisite list; CHANGE_NETWORK_STATE is declared in the manifest for that
            // and the list is quoted there. Wrong list -> SecurityException here, caught below.
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }.onFailure { error ->
        // SecurityException (the API 34+ prerequisite permission for connectedDevice),
        // ForegroundServiceStartNotAllowedException (API 31+ background start), or an OEM
        // surprise. Caught by type name rather than by class so this compiles on every API level.
        Log.w(TAG, "Could not enter the foreground: ${error::class.java.simpleName}: ${error.message}")
    }.isSuccess

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        // IMPORTANCE_LOW: visible in the shade because a foreground service must be, but silent
        // and never a heads-up. Nobody wants a buzz because their watch app opened.
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.fgs_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.fgs_channel_description)
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            // IMMUTABLE is mandatory from API 31 and correct everywhere: nothing may rewrite
            // this intent.
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this).setPriority(Notification.PRIORITY_LOW)
        }

        return builder
            .setContentTitle(getString(R.string.fgs_notification_title))
            // Says what it is doing, not just that it is running: an ongoing notification the
            // user cannot explain is an uninstall waiting to happen.
            .setContentText(getString(R.string.fgs_notification_text))
            // A framework drawable, so this module needs no icon resources of its own. Replace
            // with a real monochrome app icon before any release.
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentIntent(open)
            .setOngoing(true)
            .setShowWhen(false)
            .build()
    }

    companion object {
        private const val TAG = "StatusPushService"
        private const val CHANNEL_ID = "watch_status_push"
        private const val NOTIFICATION_ID = 1001

        /**
         * The running instance, or null. Held only so [requestPublish] can reach the one live
         * observer; cleared in `onDestroy`, so it never outlives the service it points at.
         */
        @Volatile
        private var instance: StatusPushService? = null

        /** True while the push observer is registered — used to avoid a redundant start. */
        val isRunning: Boolean get() = instance != null

        /**
         * Start pushing. Safe to call repeatedly: a second start is a second `onStartCommand` on
         * the same instance, and [startObserver] is idempotent.
         *
         * Never throws. An API 31+ background-start refusal is logged and the push side simply
         * stays off — see the class KDoc.
         */
        fun start(context: Context) {
            if (!CastAvailability.isAvailable(context)) return
            val intent = Intent(context, StatusPushService::class.java)
            // VERIFY: API 31+ can refuse this outright when the process is in the background
            // (see the class KDoc). Never allowed to throw out of onAppOpened.
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }.onFailure { error ->
                Log.w(TAG, "Could not start the push service: ${error::class.java.simpleName}")
            }
        }

        /** Stop pushing. A no-op if it was never started. */
        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, StatusPushService::class.java)) }
                .onFailure { error -> Log.w(TAG, "stopService failed: ${error.message}") }
        }

        /**
         * Ask the live observer for a publish (rate-limited and conflated on its side). A no-op
         * when nothing is running, which is the honest answer: with the watch app closed there is
         * nobody to tell.
         */
        fun requestPublish() {
            instance?.observer?.requestPublish()
        }
    }
}
