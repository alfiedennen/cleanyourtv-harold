package road.harold.upnext;

import android.content.ComponentName;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.service.notification.NotificationListenerService;

import org.json.JSONObject;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Logs what plays in ANY app on the TV to the Harold Road hub (/api/tv/nowplaying), so the household
 * watch history covers Netflix, Disney+, iPlayer and the rest, not just Plex.
 *
 * Every app that plays video publishes a MediaSession (that's how Google Assistant and the remote's
 * play/pause find it); a notification listener is the sanctioned way for another app to read them.
 * Enabled with `cmd notification allow_listener road.harold.upnext/road.harold.upnext.NowPlayingListener`
 * (UpNextActivity re-enables it after an update). The hub decides what counts as watched (5 minutes,
 * or near the end); this only reports: on every play/pause/title change, and once a minute while playing.
 */
public final class NowPlayingListener extends NotificationListenerService
        implements MediaSessionManager.OnActiveSessionsChangedListener {
    private static final long TICK_MS = 60_000;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService net = Executors.newSingleThreadExecutor();
    private final Map<MediaSession.Token, MediaController> controllers = new HashMap<>();
    private final Map<MediaSession.Token, MediaController.Callback> callbacks = new HashMap<>();
    private final Map<String, Long> lastSent = new HashMap<>();
    private MediaSessionManager sessions;
    private String hub;
    private android.database.ContentObserver assistantWatch;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            for (MediaController c : controllers.values()) {
                PlaybackState ps = c.getPlaybackState();
                if (ps != null && ps.getState() == PlaybackState.STATE_PLAYING) report(c, true);
            }
            main.postDelayed(this, TICK_MS);
        }
    };

    @Override
    public void onListenerConnected() {
        hub = getString(R.string.hub_url);
        // This listener is the add-on's always-running piece, so it also keeps Harold on the mic button.
        ServiceKeeper.keep(this);   // also the volume service, which an update switches off
        if (assistantWatch == null) assistantWatch = AssistantGuard.watch(this, main);
        sessions = getSystemService(MediaSessionManager.class);
        ComponentName me = new ComponentName(this, NowPlayingListener.class);
        try {
            sessions.addOnActiveSessionsChangedListener(this, me, main);
            onActiveSessionsChanged(sessions.getActiveSessions(me));
        } catch (SecurityException e) {
            return; // not (yet) an enabled listener
        }
        main.removeCallbacks(tick);
        main.postDelayed(tick, TICK_MS);
    }

    @Override
    public void onListenerDisconnected() {
        main.removeCallbacks(tick);
        if (assistantWatch != null) {
            getContentResolver().unregisterContentObserver(assistantWatch);
            assistantWatch = null;
        }
        if (sessions != null) sessions.removeOnActiveSessionsChangedListener(this);
        for (Map.Entry<MediaSession.Token, MediaController> e : controllers.entrySet()) {
            MediaController.Callback cb = callbacks.get(e.getKey());
            if (cb != null) e.getValue().unregisterCallback(cb);
        }
        controllers.clear();
        callbacks.clear();
    }

    @Override
    public void onActiveSessionsChanged(List<MediaController> list) {
        Map<MediaSession.Token, MediaController> now = new HashMap<>();
        if (list != null) for (MediaController c : list) now.put(c.getSessionToken(), c);
        // Drop sessions that went away. Don't keep following them: Disney+ leaves its session saying
        // "playing" after you stop and marks it inactive instead, so the tick would count time nobody watched.
        for (MediaSession.Token t : new java.util.ArrayList<>(controllers.keySet())) {
            if (!now.containsKey(t)) {
                MediaController.Callback cb = callbacks.remove(t);
                MediaController old = controllers.remove(t);
                if (old != null && cb != null) old.unregisterCallback(cb);
            }
        }
        // Watch new ones.
        for (Map.Entry<MediaSession.Token, MediaController> e : now.entrySet()) {
            if (controllers.containsKey(e.getKey())) continue;
            MediaController c = e.getValue();
            MediaController.Callback cb = new MediaController.Callback() {
                @Override
                public void onPlaybackStateChanged(PlaybackState state) {
                    report(c, false);
                }

                @Override
                public void onMetadataChanged(MediaMetadata metadata) {
                    report(c, false);
                }
            };
            c.registerCallback(cb, main);
            controllers.put(e.getKey(), c);
            callbacks.put(e.getKey(), cb);
            report(c, false);
        }
    }

    private void report(MediaController c, boolean fromTick) {
        MediaMetadata md = c.getMetadata();
        if (md == null) return;
        String title = first(md, MediaMetadata.METADATA_KEY_TITLE, MediaMetadata.METADATA_KEY_DISPLAY_TITLE);
        if (title == null) return;
        PlaybackState ps = c.getPlaybackState();
        boolean playing = ps != null && ps.getState() == PlaybackState.STATE_PLAYING;
        String pkg = c.getPackageName();
        // Callbacks can fire several times a second (buffering, position updates): one report per
        // state per 20 seconds is plenty, the tick covers the rest.
        String sig = pkg + "|" + title + "|" + playing;
        long now = SystemClock.elapsedRealtime();
        Long last = lastSent.get(sig);
        if (!fromTick && last != null && now - last < 20_000) return;
        lastSent.put(sig, now);
        try {
            JSONObject o = new JSONObject();
            o.put("package", pkg);
            o.put("title", title);
            String sub = first(md, MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, MediaMetadata.METADATA_KEY_ARTIST,
                    MediaMetadata.METADATA_KEY_ALBUM);
            if (sub != null && !sub.equals(title)) o.put("subtitle", sub);
            o.put("playing", playing);
            long dur = md.getLong(MediaMetadata.METADATA_KEY_DURATION);
            if (dur > 0) o.put("duration_ms", dur);
            if (ps != null) {
                long pos = ps.getPosition();
                if (playing && ps.getLastPositionUpdateTime() > 0) {
                    pos += (long) ((now - ps.getLastPositionUpdateTime()) * ps.getPlaybackSpeed());
                }
                if (pos >= 0) o.put("position_ms", pos);
            }
            // What each app actually publishes varies; the hub logs this the first time it sees a title.
            JSONObject raw = new JSONObject();
            for (String k : md.keySet()) {
                Object v = k.endsWith("DURATION") || k.endsWith("NUMBER") || k.endsWith("YEAR") || k.endsWith("COUNT")
                        ? (Object) md.getLong(k) : md.getString(k);
                if (v != null) raw.put(k.replace("android.media.metadata.", ""), v);
            }
            o.put("raw", raw);
            String body = o.toString();
            net.execute(() -> {
                try {
                    UpNextActivity.post(hub + "/api/tv/nowplaying", body);
                } catch (Exception ignored) {
                    // the hub being down just loses this report; the next tick resends
                }
            });
        } catch (Exception ignored) {
            // malformed metadata from some app: skip it
        }
    }

    private static String first(MediaMetadata md, String... keys) {
        for (String k : keys) {
            String s = md.getString(k);
            if (s != null && !s.trim().isEmpty()) return s.trim();
        }
        return null;
    }
}
