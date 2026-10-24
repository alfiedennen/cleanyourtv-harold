package road.harold.upnext;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The remote's volume buttons → the Edifier speakers.
 *
 * The TV sends sound to the Edifiers over optical at a fixed level, so its own volume does nothing ("volume
 * can't be controlled on optical"), and this TCL handles the volume keys before any app or accessibility
 * service can see them. What it still does is move the music stream's volume number, and Android announces
 * every change (android.media.VOLUME_CHANGED_ACTION, with the old and new value). So: up → the hub sends the
 * Edifiers' volume-up IR code through Home Assistant, down → volume down.
 *
 * The number stops at 0 and the maximum, where a press no longer changes it, so once the presses stop it's put
 * back in the middle, ready for the next ones; that change of our own is ignored. If the TV's own speakers
 * were ever used instead of the Edifiers, this would set their volume to half — they aren't, here.
 */
final class EdifierVolume extends BroadcastReceiver {
    private static final String ACTION = "android.media.VOLUME_CHANGED_ACTION";
    private static final long RECENTRE_AFTER_MS = 1500;

    private final Context ctx;
    private final AudioManager audio;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService net = Executors.newSingleThreadExecutor();
    private final String hub;
    private int ownValue = -1;
    private long ownUntil;
    private final Runnable recentre;

    EdifierVolume(Context ctx) {
        this.ctx = ctx;
        audio = ctx.getSystemService(AudioManager.class);
        hub = ctx.getString(R.string.hub_url);
        recentre = () -> {
            int mid = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) / 2;
            if (audio.getStreamVolume(AudioManager.STREAM_MUSIC) == mid) return;
            ownValue = mid;
            ownUntil = SystemClock.uptimeMillis() + 1000;
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, mid, 0);
        };
    }

    void start() {
        ctx.registerReceiver(this, new IntentFilter(ACTION));
        main.post(recentre);
    }

    void stop() {
        main.removeCallbacks(recentre);
        try {
            ctx.unregisterReceiver(this);
        } catch (IllegalArgumentException ignored) {
            // never registered
        }
    }

    @Override
    public void onReceive(Context c, Intent i) {
        if (i.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1) != AudioManager.STREAM_MUSIC) return;
        int value = i.getIntExtra("android.media.EXTRA_VOLUME_STREAM_VALUE", -1);
        int prev = i.getIntExtra("android.media.EXTRA_PREV_VOLUME_STREAM_VALUE", -1);
        if (value < 0 || prev < 0 || value == prev) return;
        if (value == ownValue && SystemClock.uptimeMillis() < ownUntil) {
            ownValue = -1;      // our own re-centring
            return;
        }
        String body = "{\"dir\":\"" + (value > prev ? "up" : "down") + "\"}";
        net.execute(() -> {
            try {
                UpNextActivity.post(hub + "/api/tv/volume", body);
            } catch (Exception ignored) {
                // hub down: this press is lost, the next one tries again
            }
        });
        main.removeCallbacks(recentre);
        main.postDelayed(recentre, RECENTRE_AFTER_MS);
    }
}
