package road.harold.upnext;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.SystemClock;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Answers "Who's watching?" so a card (or Harold) lands straight on the show: our profile in Plex, the first
 * profile in Disney+.
 *
 * The rewritten Plex TV app (2026.20) shows its picker on every launch, even with one Plex Home member, and
 * has no setting to skip it; Disney+ asks on every cold start. The config limits this service to those two
 * apps (Netflix draws its UI on a video surface with no accessibility tree, so it can't be answered here).
 * It only acts when an app has just come to the front, so "Switch Profile" from inside the app still shows
 * the picker and stays usable.
 */
public final class PlexProfileService extends AccessibilityService {
    private static final String PLEX = "com.plexapp.android";
    private static final String DISNEY = "com.disney.disneyplus";
    /** Events only arrive from the two apps, so "just came to the front" = the first event after a quiet spell. */
    private static final long QUIET_MS = 15_000;
    private static final long ARMED_MS = 20_000;
    private final Map<String, Long> lastSeen = new HashMap<>();
    private final Map<String, Long> armedUntil = new HashMap<>();

    @Override
    public void onAccessibilityEvent(AccessibilityEvent e) {
        CharSequence cs = e.getPackageName();
        if (cs == null) return;
        String pkg = cs.toString();
        long now = SystemClock.uptimeMillis();
        Long seen = lastSeen.put(pkg, now);
        if (seen == null || now - seen > QUIET_MS) armedUntil.put(pkg, now + ARMED_MS);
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

    @Override
    public void onInterrupt() {
    }
}
