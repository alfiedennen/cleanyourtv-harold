package road.harold.upnext;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;

/**
 * A relay for links Home Assistant can't send as they are.
 *
 * HA's Android TV Remote integration can only send a plain link, but Netflix ignores a title link unless the
 * intent also carries the extra source=30 (what JustWatch's own TV links add); without it Netflix opens on
 * its home screen. So Harold sends haroldroad://open?url=<link>&pkg=<package>&source=<value> and this
 * activity starts the real intent with the extra, then gets out of the way.
 *
 * fresh=1 starts the app in a new task. Plex needs it: Android keeps Plex's task with the link that first
 * opened it, and when Plex's process has been closed it rebuilds the screen from that old link and drops
 * the new one — a Phony card opened the Paris Hilton documentary someone had opened days before.
 */
public final class OpenActivity extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Uri in = getIntent().getData();
        String url = in != null ? in.getQueryParameter("url") : null;
        if (url != null) {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            String pkg = in.getQueryParameter("pkg");
            if (pkg != null) i.setPackage(pkg);
            String source = in.getQueryParameter("source");
            if (source != null) i.putExtra("source", source);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if ("1".equals(in.getQueryParameter("fresh"))) i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK);
            try {
                startActivity(i);
            } catch (ActivityNotFoundException | SecurityException ignored) {
                // nothing to open it with: just leave the TV where it was
            }
        }
        finish();
    }
}
