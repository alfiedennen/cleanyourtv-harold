package road.harold.upnext;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.SharedPreferences;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Answers "Who's watching?" so a card (or Harold) lands straight on the show: our profile in Plex, the first
 * profile in Disney+, Netflix and Prime (those last two via an OK press, see BLIND).
 *
 * The rewritten Plex TV app (2026.20) shows its picker on every launch, even with one Plex Home member, and
 * has no setting to skip it; Disney+, Netflix and Prime ask on every cold start. The config limits this
 * service to those four apps.
 * It only acts when an app has just come to the front, so "Switch Profile" from inside the app still shows
 * the picker and stays usable.
 */
public final class PlexProfileService extends AccessibilityService {
    private static final String PLEX = "com.plexapp.android";
    private static final String DISNEY = "com.disney.disneyplus";
    /** Events only arrive from the two apps, so "just came to the front" = the first event after a quiet spell. */
    private static final long QUIET_MS = 15_000;
    private static final long ARMED_MS = 20_000;
    /**
     * Netflix and Prime draw their pickers with no accessibility tree, but both focus the first profile, so
     * one OK answers them. We can't send a key from here, so the hub presses OK through Home Assistant (and
     * only if that app is still in front). They only ask on a cold start, and OK anywhere else would open
     * something, so we press only when the app's process has ended since we last saw it come to the front.
     * Value: how long after it comes to the front the picker is up (Netflix also starts its DRM token
     * service on a cold start; at 6 s our OK landed before its picker was drawn).
     */
    private static final Map<String, Long> BLIND = Map.of(
            "com.netflix.ninja", 12_000L, "com.amazon.amazonvideo.livingroom", 6_000L);
    private final Map<String, Long> lastSeen = new HashMap<>();
    private final Map<String, Long> armedUntil = new HashMap<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService net = Executors.newSingleThreadExecutor();
    private volatile String lastPackage;
    private EdifierVolume volume;

    @Override
    public void onAccessibilityEvent(AccessibilityEvent e) {
        CharSequence cs = e.getPackageName();
        if (cs == null) return;
        String pkg = cs.toString();
        long now = SystemClock.uptimeMillis();
        lastPackage = pkg;
        Long seen = lastSeen.put(pkg, now);
        boolean arrived = seen == null || now - seen > QUIET_MS;
        if (BLIND.containsKey(pkg)) {
            if (arrived && coldStart(pkg)) pressOkLater(pkg);
            return;
        }
        if (arrived) armedUntil.put(pkg, now + ARMED_MS);
        Long until = armedUntil.get(pkg);
        if (until == null || now > until) return;

        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null || !pkg.contentEquals(root.getPackageName() == null ? "" : root.getPackageName())) return;
        if (find(root, "watching", false) == null) return;
        AccessibilityNodeInfo target = PLEX.equals(pkg)
                // The Plex avatar carries the profile name as its description.
                ? find(root, getString(R.string.plex_profile), true)
                // Disney+ describes each avatar "Access <name>'s profile"; the clickable tile is its parent.
                : DISNEY.equals(pkg) ? clickable(leftmost(root, "Access ")) : null;
        if (target == null) return;
        armedUntil.put(pkg, 0L); // once per arrival
        Log.i("PlexProfile", pkg + ": picked " + target.getContentDescription());
        if (!target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) tap(target);
    }

    /** True if {@code pkg}'s process has ended since it last came to the front (or since the TV booted). */
    private boolean coldStart(String pkg) {
        SharedPreferences prefs = getSharedPreferences("arrivals", MODE_PRIVATE);
        long prev = prefs.getLong(pkg, 0);
        long wall = System.currentTimeMillis();
        prefs.edit().putLong(pkg, wall).apply();
        if (prev < wall - SystemClock.elapsedRealtime()) return true; // first time this boot
        try {
            List<ApplicationExitInfo> exits =
                    getSystemService(ActivityManager.class).getHistoricalProcessExitReasons(pkg, 0, 1);
            return !exits.isEmpty() && exits.get(0).getTimestamp() > prev;
        } catch (SecurityException e) {
            return false; // DUMP not granted: never guess
        }
    }

    private void pressOkLater(String pkg) {
        main.postDelayed(() -> {
            if (!pkg.equals(lastPackage)) return; // something else came to the front meanwhile
            Log.i("PlexProfile", pkg + ": cold start, asking the hub to press OK");
            String body = "{\"package\":\"" + pkg + "\"}";
            net.execute(() -> {
                try {
                    UpNextActivity.post(getString(R.string.hub_url) + "/api/tv/press-ok", body);
                } catch (Exception ignored) {
                    // hub down: the picker just waits for the remote
                }
            });
        }, BLIND.get(pkg));
    }

    /** The left-most node whose description starts with {@code prefix}: the first profile in the row. */
    private static AccessibilityNodeInfo leftmost(AccessibilityNodeInfo root, String prefix) {
        List<AccessibilityNodeInfo> out = new ArrayList<>();
        collect(root, prefix, out);
        AccessibilityNodeInfo best = null;
        Rect r = new Rect(), b = new Rect();
        for (AccessibilityNodeInfo n : out) {
            n.getBoundsInScreen(r);
            if (best == null || r.left < b.left) {
                best = n;
                b.set(r);
            }
        }
        return best;
    }

    private static void collect(AccessibilityNodeInfo n, String prefix, List<AccessibilityNodeInfo> out) {
        if (n == null) return;
        CharSequence d = n.getContentDescription();
        if (d != null && d.toString().startsWith(prefix)) out.add(n);
        for (int i = 0; i < n.getChildCount(); i++) collect(n.getChild(i), prefix, out);
    }

    private static AccessibilityNodeInfo clickable(AccessibilityNodeInfo n) {
        AccessibilityNodeInfo t = n;
        while (t != null && !t.isClickable()) t = t.getParent();
        return t != null ? t : n;
    }

    /** Depth-first: a node whose text contains {@code s}, or (exact) a focusable node described as {@code s}. */
    private static AccessibilityNodeInfo find(AccessibilityNodeInfo n, String s, boolean exact) {
        if (n == null) return null;
        if (exact) {
            CharSequence d = n.getContentDescription();
            if (d != null && s.contentEquals(d) && (n.isFocusable() || n.isClickable())) return n;
        } else {
            CharSequence t = n.getText();
            if (t != null && t.toString().contains(s)) return n;
        }
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo hit = find(n.getChild(i), s, exact);
            if (hit != null) return hit;
        }
        return null;
    }

    /** React Native views don't always honour ACTION_CLICK; a tap on the avatar always works. */
    private void tap(AccessibilityNodeInfo n) {
        Rect r = new Rect();
        n.getBoundsInScreen(r);
        Path p = new Path();
        p.moveTo(r.centerX(), r.centerY());
        dispatchGesture(new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p, 0, 60)).build(), null, null);
    }

    /** The remote's volume buttons → the Edifiers (EdifierVolume): this service is always running, so it hosts it. */
    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        volume = new EdifierVolume(this);
        volume.start();
    }

    @Override
    public void onDestroy() {
        if (volume != null) volume.stop();
        super.onDestroy();
    }

    @Override
    public void onInterrupt() {
    }
}
