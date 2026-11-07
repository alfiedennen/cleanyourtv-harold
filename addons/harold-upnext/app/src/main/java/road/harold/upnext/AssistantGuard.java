package road.harold.upnext;

import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.os.Handler;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

/**
 * Keeps Harold as the TV's assistant, so the remote's mic button reaches him rather than Google.
 *
 * On 7 Nov 2026 the mic was found opening Google again: both secure settings (voice_interaction_service and
 * assistant) had been put back to Google's Katniss service, most likely by one of the Google app's silent
 * updates (it last updated 28 Oct). Nobody notices until the button is pressed, so this puts Harold back:
 * whenever Up Next opens, whenever the now-playing listener connects (boot, app update), and straight away if
 * either setting changes while the listener runs. Needs WRITE_SECURE_SETTINGS (granted once over ADB);
 * without it this does nothing.
 *
 * To hand the mic back to Google for good, revoke that permission first (or uninstall), or this will take it
 * back again.
 */
final class AssistantGuard {
    private static final String TAG = "HaroldAssistant";
    private static final String KEY_SERVICE = "voice_interaction_service";
    private static final String KEY_ASSISTANT = "assistant";
    private static final long MIN_GAP_MS = 10_000;   // never fight another writer more than once per 10 s
    private static long lastWrite;

    private AssistantGuard() {}

    static String component(Context c) {
        return c.getPackageName() + "/.HaroldVoiceService";
    }

    /** Puts Harold back in both settings if anything else is there. Returns true if it wrote. */
    static synchronized boolean keep(Context c) {
        if (c.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        String me = component(c);
        ContentResolver cr = c.getContentResolver();
        try {
            String service = Settings.Secure.getString(cr, KEY_SERVICE);
            String assistant = Settings.Secure.getString(cr, KEY_ASSISTANT);
            if (me.equals(service) && me.equals(assistant)) return false;
            long now = SystemClock.elapsedRealtime();
            if (lastWrite != 0 && now - lastWrite < MIN_GAP_MS) return false;
            lastWrite = now;
            Settings.Secure.putString(cr, KEY_SERVICE, me);
            Settings.Secure.putString(cr, KEY_ASSISTANT, me);
            Log.w(TAG, "assistant was " + assistant + " / " + service + "; put Harold back");
            return true;
        } catch (SecurityException e) {
            return false;   // grant revoked
        }
    }

    /** Watches both settings and puts Harold back the moment something else takes them. */
    static ContentObserver watch(Context c, final Handler handler) {
        final Context app = c.getApplicationContext();
        // A second change inside MIN_GAP_MS is skipped by keep(), so look again once the gap has passed.
        final Runnable recheck = new Runnable() {
            @Override
            public void run() {
                keep(app);
            }
        };
        ContentObserver o = new ContentObserver(handler) {
            @Override
            public void onChange(boolean selfChange) {
                keep(app);
                handler.removeCallbacks(recheck);
                handler.postDelayed(recheck, MIN_GAP_MS + 1_000);
            }
        };
        ContentResolver cr = app.getContentResolver();
        cr.registerContentObserver(Settings.Secure.getUriFor(KEY_SERVICE), false, o);
        cr.registerContentObserver(Settings.Secure.getUriFor(KEY_ASSISTANT), false, o);
        return o;
    }
}
