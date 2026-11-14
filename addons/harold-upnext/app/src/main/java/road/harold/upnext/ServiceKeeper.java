package road.harold.upnext;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.accessibility.AccessibilityManager;

/**
 * Keeps the add-on's background pieces switched on: the accessibility service (PlexProfileService: Plex's
 * profile picker AND the remote's volume buttons → the Edifiers), the now-playing listener, and Harold on the
 * mic button (AssistantGuard).
 *
 * Android switches the accessibility service off whenever this app is updated or force-stopped. It used to
 * come back only when Up Next was next opened, so after an update the volume buttons stopped reaching the
 * speakers until then (7 Nov 2026). Now it also runs straight after an update (Updated, MY_PACKAGE_REPLACED)
 * and when the listener reconnects. Needs WRITE_SECURE_SETTINGS (granted once over ADB); without it, nothing.
 */
final class ServiceKeeper {
    private ServiceKeeper() {}

    static void keep(Context c) {
        if (c.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") != PackageManager.PERMISSION_GRANTED) return;
        AssistantGuard.keep(c);
        String pkg = c.getPackageName();
        ContentResolver cr = c.getContentResolver();
        try {
            AccessibilityManager am = c.getSystemService(AccessibilityManager.class);
            boolean running = false;
            for (AccessibilityServiceInfo s : am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)) {
                if (s.getId().startsWith(pkg + "/")) running = true;
            }
            if (!running) {
                String me = pkg + "/.PlexProfileService";
                String others = without(Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), pkg);
                // After an update the entry can still be listed while nothing is bound; writing the list without
                // it and then with it makes Android bind the service again.
                Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, others);
                Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, others.isEmpty() ? me : others + ":" + me);
                Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1);
            }
            String listener = pkg + "/" + NowPlayingListener.class.getName();
            String listeners = Settings.Secure.getString(cr, "enabled_notification_listeners");
            if (listeners == null || !listeners.contains(listener)) {
                String l = listeners == null || listeners.isEmpty() || "null".equals(listeners) ? listener : listeners + ":" + listener;
                Settings.Secure.putString(cr, "enabled_notification_listeners", l);
            }
        } catch (SecurityException ignored) {
            // grant revoked: Plex shows its picker again, the volume buttons stay on the TV, the logger stays off
        }
    }

    private static String without(String list, String pkg) {
        StringBuilder out = new StringBuilder();
        if (list != null && !"null".equals(list)) {
            for (String entry : list.split(":")) {
                if (entry.isEmpty() || entry.startsWith(pkg + "/")) continue;
                if (out.length() > 0) out.append(':');
                out.append(entry);
            }
        }
        return out.toString();
    }

    /** Straight after this app is updated; and again a few seconds later, in case Android tidies up after us. */
    public static final class Updated extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            Context app = context.getApplicationContext();
            keep(app);
            PendingResult pending = goAsync();
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                keep(app);
                pending.finish();
            }, 5000);
        }
    }
}
