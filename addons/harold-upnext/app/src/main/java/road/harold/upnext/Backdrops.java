package road.harold.upnext;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The home screen's wallpaper carousel (2026-11-14): one finished 1920x1080 picture for each card in Up Next's
 * Picked for you and Worth getting rows, from the hub's GET /api/tv/upnext.
 *
 * Each picture is the title's TMDB backdrop, shaded where the launcher draws over it (the clock top left, the
 * dock at the bottom), with the title's logo top right under the launcher's buttons and a small line under it
 * ("PICKED FOR YOU · ON PLEX"). They're drawn here, not in the launcher, because the launcher has no internet
 * access by design; it reads the finished pictures through BackdropProvider and plays them every few seconds.
 *
 * Kept in files/backdrops with index.json (the order to show them in). Refreshed when the launcher asks and the
 * index is older than STALE_MS, or when Up Next opens; a picture already drawn for the same card is kept.
 */
final class Backdrops {
    static final String AUTHORITY = "road.harold.upnext.backdrops";
    private static final String TAG = "UpNext.Backdrops";
    private static final long STALE_MS = 20 * 60_000L;
    private static final int W = 1920, H = 1080;
    private static final int MAX_PER_ROW = 8;
    private static final ExecutorService worker = Executors.newSingleThreadExecutor();
    private static final AtomicBoolean running = new AtomicBoolean();

    private Backdrops() {
    }

    static File dir(Context c) {
        File d = new File(c.getFilesDir(), "backdrops");
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return d;
    }

    static File index(Context c) {
        return new File(dir(c), "index.json");
    }

    /** Refreshes in the background when the pictures are older than maxAgeMs (or there are none yet). */
    static void refreshIfOlder(Context context, long maxAgeMs) {
        Context app = context.getApplicationContext();
        File idx = index(app);
        if (idx.isFile() && System.currentTimeMillis() - idx.lastModified() < maxAgeMs) return;
        if (!running.compareAndSet(false, true)) return;
        worker.execute(() -> {
            try {
                refresh(app);
            } catch (Exception e) {
                Log.w(TAG, "refresh failed: " + e);
            } finally {
                running.set(false);
            }
        });
    }

    static void refreshIfStale(Context context) {
        refreshIfOlder(context, STALE_MS);
    }

    private static void refresh(Context c) throws Exception {
        String hub = c.getString(R.string.hub_url);
        JSONObject up = new JSONObject(new String(get(hub + "/api/tv/upnext?limit=12"), "UTF-8"));
        JSONArray rows = up.optJSONArray("rows");
        JSONArray index = new JSONArray();
        Set<String> keep = new HashSet<>();
        keep.add("index.json");
        File dir = dir(c);
        for (String[] row : new String[][]{{"tonight", "PICKED FOR YOU"}, {"get", "WORTH GETTING"}}) {
            JSONArray items = null;
            for (int i = 0; rows != null && i < rows.length(); i++) {
                JSONObject r = rows.getJSONObject(i);
                if (row[0].equals(r.optString("id"))) items = r.optJSONArray("items");
            }
            int n = 0;
            for (int i = 0; items != null && i < items.length() && n < MAX_PER_ROW; i++) {
                JSONObject it = items.getJSONObject(i);
                String backdrop = str(it, "backdrop");
                if ("refresh".equals(it.optString("action")) || backdrop == null || !backdrop.startsWith("https://")) continue;
                String title = it.optString("title");
                String badge = "tonight".equals(row[0]) ? str(it, "badge") : null;
                String line = badge != null ? row[1] + "  ·  " + badge.toUpperCase(Locale.UK) : row[1];
                String logo = str(it, "logo");
                String name = "bd-" + sha1(backdrop + "|" + logo + "|" + line + "|" + title).substring(0, 16) + ".jpg";
                File f = new File(dir, name);
                if (!f.isFile() || f.length() == 0) {
                    try {
                        draw(f, backdrop, logo, title, line);
                    } catch (Exception e) {
                        Log.w(TAG, "skipping " + title + ": " + e);
                        continue;
                    }
                }
                keep.add(name);
                index.put(new JSONObject().put("name", name).put("title", title).put("line", line));
                n++;
            }
        }
        File tmp = new File(dir, "index.json.tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(index.toString().getBytes("UTF-8"));
        }
        if (!tmp.renameTo(index(c))) throw new Exception("couldn't write the index");
        File[] files = dir.listFiles();
        for (int i = 0; files != null && i < files.length; i++) {
            //noinspection ResultOfMethodCallIgnored
            if (!keep.contains(files[i].getName())) files[i].delete();
        }
        c.getContentResolver().notifyChange(BackdropProvider.LIST, null);
        Log.i(TAG, "backdrops: " + index.length());
    }

    /** The picture: backdrop covering the screen, the launcher's areas shaded, logo (or title) and line top right. */
    private static void draw(File out, String backdropUrl, String logoUrl, String title, String line) throws Exception {
        byte[] b = get(backdropUrl);
        Bitmap bg = BitmapFactory.decodeByteArray(b, 0, b.length);
        if (bg == null) throw new Exception("backdrop didn't decode");
        Bitmap pic = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(pic);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        float s = Math.max(W / (float) bg.getWidth(), H / (float) bg.getHeight());
        float bw = bg.getWidth() * s, bh = bg.getHeight() * s;
        c.drawBitmap(bg, null, new RectF((W - bw) / 2, (H - bh) / 2, (W + bw) / 2, (H + bh) / 2), p);
        bg.recycle();

        c.drawColor(Color.argb(77, 0, 0, 0));                                   // everything, a little
        shade(c, 0, 0, W * 0.62f, H * 0.42f, Color.argb(165, 0, 0, 0), true);   // the clock and greeting, top left
        shade(c, W * 0.48f, 0, W, H * 0.60f, Color.argb(175, 0, 0, 0), false);  // where the logo goes, top right
        Paint dock = new Paint();
        dock.setShader(new LinearGradient(0, H * 0.42f, 0, H, Color.TRANSPARENT, Color.argb(200, 0, 0, 0), Shader.TileMode.CLAMP));
        c.drawRect(0, H * 0.42f, W, H, dock);                                    // the dock and tiles

        float right = W * 0.955f, top = H * 0.205f, maxW = W * 0.30f, maxH = H * 0.16f;
        float bottom;
        Bitmap logo = null;
        if (logoUrl != null) {
            try {
                byte[] lb = get(logoUrl);
                logo = BitmapFactory.decodeByteArray(lb, 0, lb.length);
            } catch (Exception ignored) {
                // the title in text instead
            }
        }
        if (logo != null) {
            float k = Math.min(maxW / logo.getWidth(), maxH / logo.getHeight());
            float lw = logo.getWidth() * k, lh = logo.getHeight() * k;
            Paint shadow = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            shadow.setShadowLayer(18, 0, 3, Color.argb(170, 0, 0, 0));
            c.drawBitmap(logo, null, new RectF(right - lw, top, right, top + lh), shadow);
            bottom = top + lh;
            logo.recycle();
        } else {
            Paint t = text(64, true, Color.WHITE);
            String shown = title;
            while (t.measureText(shown) > maxW * 1.25f && shown.length() > 4) shown = shown.substring(0, shown.length() - 2).trim();
            if (!shown.equals(title)) shown += "…";
            c.drawText(shown, right - t.measureText(shown), top + 64, t);
            bottom = top + 80;
        }
        Paint l = text(26, true, Color.argb(225, 255, 255, 255));
        l.setLetterSpacing(0.14f);
        c.drawText(line, right - l.measureText(line), bottom + 52, l);

        File tmp = new File(out.getPath() + ".tmp");
        try (FileOutputStream fo = new FileOutputStream(tmp)) {
            pic.compress(Bitmap.CompressFormat.JPEG, 86, fo);
        }
        pic.recycle();
        if (!tmp.renameTo(out)) throw new Exception("couldn't save");
    }

    /** A soft dark patch: full strength at the edge it's anchored to (left or right), fading across and down. */
    private static void shade(Canvas c, float l, float t, float r, float b, int color, boolean fromLeft) {
        int w = Math.max(1, Math.round(r - l)), h = Math.max(1, Math.round(b - t));
        Bitmap mask = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas m = new Canvas(mask);
        Paint across = new Paint();
        across.setShader(new LinearGradient(fromLeft ? 0 : w, 0, fromLeft ? w : 0, 0, color, Color.TRANSPARENT, Shader.TileMode.CLAMP));
        m.drawRect(0, 0, w, h, across);
        Paint down = new Paint();   // keeps the top, fades it out downwards
        down.setShader(new LinearGradient(0, 0, 0, h, Color.BLACK, Color.TRANSPARENT, Shader.TileMode.CLAMP));
        down.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_IN));
        m.drawRect(0, 0, w, h, down);
        c.drawBitmap(mask, null, new Rect(Math.round(l), Math.round(t), Math.round(l) + w, Math.round(t) + h), null);
        mask.recycle();
    }

    private static Paint text(int px, boolean bold, int color) {
        Paint t = new Paint(Paint.ANTI_ALIAS_FLAG);
        t.setTextSize(px);
        t.setColor(color);
        t.setTypeface(Typeface.create("sans-serif-medium", bold ? Typeface.BOLD : Typeface.NORMAL));
        t.setShadowLayer(10, 0, 2, Color.argb(190, 0, 0, 0));
        return t;
    }

    private static byte[] get(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(6000);
        c.setReadTimeout(20000);
        try {
            if (c.getResponseCode() >= 400) throw new Exception("HTTP " + c.getResponseCode() + " for " + url);
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                return out.toByteArray();
            }
        } finally {
            c.disconnect();
        }
    }

    private static String str(JSONObject o, String k) {
        if (o.isNull(k)) return null;
        String s = o.optString(k, "");
        return s.isEmpty() || "null".equals(s) ? null : s;
    }

    private static String sha1(String s) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-1").digest(s.getBytes("UTF-8"));
        StringBuilder h = new StringBuilder();
        for (byte x : d) h.append(String.format(Locale.ROOT, "%02x", x));
        return h.toString();
    }
}
