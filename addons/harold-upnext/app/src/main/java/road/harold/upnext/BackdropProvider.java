package road.harold.upnext;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileNotFoundException;
import java.nio.file.Files;

/**
 * Read-only: the home screen's carousel pictures (Backdrops) for the launcher, which has no internet access.
 *
 *   content://road.harold.upnext.backdrops/list        rows (name, title, line), in the order to show them
 *   content://road.harold.upnext.backdrops/image/NAME  the JPEG
 *
 * Asking for the list starts a refresh when the pictures are stale; the launcher hears about new ones through
 * notifyChange on the list URI. Only film art from TMDB is served, so it's open to any app on the TV.
 */
public final class BackdropProvider extends ContentProvider {
    static final Uri LIST = Uri.parse("content://" + Backdrops.AUTHORITY + "/list");

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sortOrder) {
        if (!"list".equals(uri.getLastPathSegment())) return null;
        MatrixCursor out = new MatrixCursor(new String[]{"name", "title", "line"});
        Backdrops.refreshIfStale(getContext());
        try {
            File idx = Backdrops.index(getContext());
            if (idx.isFile()) {
                JSONArray a = new JSONArray(new String(Files.readAllBytes(idx.toPath()), "UTF-8"));
                for (int i = 0; i < a.length(); i++) {
                    JSONObject o = a.getJSONObject(i);
                    if (new File(Backdrops.dir(getContext()), o.optString("name")).isFile()) {
                        out.addRow(new Object[]{o.optString("name"), o.optString("title"), o.optString("line")});
                    }
                }
            }
        } catch (Exception ignored) {
            // an empty list: the launcher keeps its own wallpaper
        }
        out.setNotificationUri(getContext().getContentResolver(), LIST);
        return out;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        String name = uri.getLastPathSegment();
        if (!"r".equals(mode) || name == null || !name.matches("bd-[0-9a-f]{16}\\.jpg")) throw new FileNotFoundException(String.valueOf(uri));
        File f = new File(Backdrops.dir(getContext()), name);
        if (!f.isFile()) throw new FileNotFoundException(name);
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        return "list".equals(uri.getLastPathSegment()) ? "vnd.android.cursor.dir/vnd.road.harold.backdrop" : "image/jpeg";
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("read-only");
    }

    @Override
    public int delete(Uri uri, String selection, String[] args) {
        throw new UnsupportedOperationException("read-only");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] args) {
        throw new UnsupportedOperationException("read-only");
    }
}
