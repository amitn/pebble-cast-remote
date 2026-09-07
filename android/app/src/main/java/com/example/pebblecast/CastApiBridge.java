package com.example.pebblecast;

import com.google.android.gms.cast.Cast;
import com.google.android.gms.cast.RemoteMediaPlayer;
import com.google.android.gms.common.api.GoogleApiClient;
import com.google.android.gms.common.api.PendingResult;
import com.google.android.gms.common.api.Status;

import java.io.IOException;

/**
 * The one Java file in this module, and it exists for a Kotlin/Java interop wart rather than
 * for a design reason.
 *
 * {@code com.google.android.gms.cast.Cast} declares both a nested interface {@code CastApi}
 * and a static field of that type with the same name. In a Kotlin expression {@code
 * Cast.CastApi} resolves to the *classifier*, so {@code Cast.CastApi.getVolume(client)} fails
 * with "Unresolved reference: getVolume" — the field is unreachable. Java resolves the field,
 * which is why every Cast sample Google publishes is written this way and compiles.
 *
 * So: a thin static bridge, no logic. Everything interesting stays in {@link DeviceLink}.
 * Each method mirrors one {@code Cast.CastApi} call, with the checked exceptions the SDK
 * declares left to propagate — {@code DeviceLink} wraps them in {@code runCatching}.
 *
 * <p>Note the deliberate absence of {@code stopApplication}. Stopping the receiver would end
 * the session this whole feature exists to leave alone; only {@code leaveApplication} belongs
 * here, so the wrong one cannot be reached by accident.
 */
final class CastApiBridge {

    private CastApiBridge() {
    }

    static double getVolume(GoogleApiClient client) {
        return Cast.CastApi.getVolume(client);
    }

    static void setVolume(GoogleApiClient client, double level) throws IOException {
        Cast.CastApi.setVolume(client, level);
    }

    static boolean isMute(GoogleApiClient client) {
        return Cast.CastApi.isMute(client);
    }

    static void setMute(GoogleApiClient client, boolean mute) throws IOException {
        Cast.CastApi.setMute(client, mute);
    }

    /** No application id: joins whatever is already running, launching nothing. */
    static PendingResult<Cast.ApplicationConnectionResult> joinApplication(GoogleApiClient client) {
        return Cast.CastApi.joinApplication(client);
    }

    /** Leaves the receiver application running. Never {@code stopApplication}. */
    static PendingResult<Status> leaveApplication(GoogleApiClient client) {
        return Cast.CastApi.leaveApplication(client);
    }

    static void setMediaCallbacks(GoogleApiClient client, RemoteMediaPlayer player)
            throws IOException {
        Cast.CastApi.setMessageReceivedCallbacks(client, RemoteMediaPlayer.NAMESPACE, player);
    }

    static void removeMediaCallbacks(GoogleApiClient client) throws IOException {
        Cast.CastApi.removeMessageReceivedCallbacks(client, RemoteMediaPlayer.NAMESPACE);
    }
}
