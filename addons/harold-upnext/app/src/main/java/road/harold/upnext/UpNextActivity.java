package road.harold.upnext;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.tv.TvContract;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityManager;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Up Next for the living-room TV (v2, 2026-10-23): one screen, a hero area on top and up to four rows.
 *
 *   Continue watching — everything part-watched or with a next episode, from Plex (the Harold Road
 *       hub, /api/tv/upnext) AND every other app's Android Watch Next entries, ONE card per show,
 *       most recent first. That ordering is what Apple TV / Google TV / Netflix / Plex converge on;
 *       v1 split Plex by type and left other apps in provider order, so last night's show came last.
 *   Tonight           — Harold's recommendations, each with a one-line reason (shown in the hero).
 *   Ready to watch    — just arrived in the library.
 *   Coming soon       — wanted but not released yet.
 *
 * Cards are 16:9 stills with a progress bar and a label saying what OK will do ("Resume · 21 min left",
 * "Next · S2 E9"). The hero shows the focused card's backdrop, logo, details and synopsis. Long-press
 * OK hides a card until that show has something new. Plain views, no libraries; nothing runs in the
 * background except NowPlayingListener (a separate service that logs what plays in any app).
 */
public final class UpNextActivity extends Activity {
    // Not in the public SDK constants (it is a TvProvider permission), but grantable: pm grant ... READ_TV_LISTINGS
    private static final String READ_TV_LISTINGS = "android.permission.READ_TV_LISTINGS";
    private static final int ACCENT = Color.rgb(229, 160, 13);
    private static final int TEXT_DIM = Color.rgb(176, 176, 176);
    private static final long REFRESH_MS = 2 * 60 * 1000;
    // Same rule as the hub's Plex rows: Continue keeps the last six weeks, older go to "Left part-way".
    private static final long STALE_MS = 45L * 24 * 3600 * 1000;

    private final ExecutorService io = Executors.newFixedThreadPool(4);
    private final Handler main = new Handler(Looper.getMainLooper());
    private final LruCache<String, Bitmap> images = new LruCache<String, Bitmap>(40 * 1024 * 1024) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return value.getByteCount();
        }
    };
    private String hub;
    private SharedPreferences prefs;

    private ImageView heroImage;
    private ImageView heroLogo;
    private TextView heroTitle;
    private TextView heroMeta;
    private TextView heroSummary;
    private TextView heroReason;
    private TextView status;
    private ScrollView rowsScroll;
    private LinearLayout rowsBox;
    private Item heroItem;
    private String focusKey;          // keeps focus on the same card across refreshes
    private boolean loading;
    private final Map<String, Integer> rowPos = new java.util.HashMap<>();   // row id → last focused card
    private final Runnable heroUpdate = this::showHero;
    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            load();
            main.postDelayed(this, REFRESH_MS);
        }
    };

    static final class Item {
        String key;          // show identity, for de-duplication and dismissal
        String source;       // plex | pick | an app package
        String kind, title, subtitle, badge, summary, reason, meta;
        String still, backdrop, logo;
        String link, pkg, action;
        String ratingKey;
        double progress;
        long lastViewed;
        boolean fromWatchNext;
    }

    static final class Row {
        final String id, title;
        final List<Item> items = new ArrayList<>();

        Row(String id, String title) {
            this.id = id;
            this.title = title;
        }
    }

    // ── Lifecycle ───────────────────────────────────────────────────────

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        hub = getString(R.string.hub_url);
        prefs = getSharedPreferences("upnext", MODE_PRIVATE);
        setContentView(buildLayout());
        if (checkSelfPermission(READ_TV_LISTINGS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{READ_TV_LISTINGS}, 1);
        }
        openSearchFrom(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        openSearchFrom(intent);
    }

    /** am start -n road.harold.upnext/.UpNextActivity --es search "the bear": opens search with that title. */
    private void openSearchFrom(Intent intent) {
        String q = intent != null ? intent.getStringExtra("search") : null;
        if (q != null && !q.trim().isEmpty()) {
            startActivity(new Intent(this, SearchActivity.class).putExtra("q", q));
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Coming back to Up Next starts at the first card, like Google TV and Apple TV; only the
        // two-minute refresh while it's on screen keeps focus where it was.
        focusKey = null;
        rowPos.clear();
        rowsScroll.scrollTo(0, 0);
        keepServicesOn();
        main.removeCallbacks(refresh);
        main.post(refresh);
    }

    @Override
    protected void onPause() {
        main.removeCallbacks(refresh);
        super.onPause();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        load();
    }

    @Override
    protected void onDestroy() {
        io.shutdownNow();
        super.onDestroy();
    }

    // ── Layout ──────────────────────────────────────────────────────────

    private View buildLayout() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.rgb(10, 10, 12));

        // Hero backdrop: the right two-thirds of the top of the screen, fading into the page.
        heroImage = new ImageView(this);
        heroImage.setScaleType(ImageView.ScaleType.CENTER_CROP);
        FrameLayout.LayoutParams hp = new FrameLayout.LayoutParams(dp(640), dp(360), Gravity.TOP | Gravity.END);
        root.addView(heroImage, hp);
        View fadeLeft = new View(this);
        fadeLeft.setBackground(new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{Color.rgb(10, 10, 12), Color.argb(200, 10, 10, 12), Color.argb(0, 10, 10, 12)}));
        root.addView(fadeLeft, new FrameLayout.LayoutParams(dp(420), dp(360), Gravity.TOP | Gravity.END) {{
            rightMargin = dp(640 - 420 + 220);
        }});
        View fadeLeftSolid = new View(this);
        fadeLeftSolid.setBackgroundColor(Color.rgb(10, 10, 12));
        root.addView(fadeLeftSolid, new FrameLayout.LayoutParams(dp(320), dp(360), Gravity.TOP | Gravity.START));
        View fadeBottom = new View(this);
        fadeBottom.setBackground(new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
                new int[]{Color.rgb(10, 10, 12), Color.argb(170, 10, 10, 12), Color.argb(0, 10, 10, 12)}));
        root.addView(fadeBottom, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(200), Gravity.TOP) {{
            topMargin = dp(170);
        }});

        // Hero text, inside the 5% safe area.
        LinearLayout heroText = new LinearLayout(this);
        heroText.setOrientation(LinearLayout.VERTICAL);
        FrameLayout.LayoutParams tp = new FrameLayout.LayoutParams(dp(470), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START);
        tp.leftMargin = dp(48);
        tp.topMargin = dp(34);
        root.addView(heroText, tp);
        heroLogo = new ImageView(this);
        heroLogo.setAdjustViewBounds(true);
        heroLogo.setScaleType(ImageView.ScaleType.FIT_START);
        heroLogo.setMaxHeight(dp(66));
        heroLogo.setMaxWidth(dp(300));
        heroText.addView(heroLogo, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        heroTitle = text("", 30, Color.WHITE, true);
        heroTitle.setMaxLines(2);
        heroTitle.setEllipsize(TextUtils.TruncateAt.END);
        heroText.addView(heroTitle);
        heroMeta = text("", 14, Color.WHITE, false);
        heroMeta.setPadding(0, dp(10), 0, 0);
        heroText.addView(heroMeta);
        heroReason = text("", 15, ACCENT, true);
        heroReason.setPadding(0, dp(8), 0, 0);
        heroReason.setMaxLines(2);
        heroText.addView(heroReason);
        heroSummary = text("", 14, TEXT_DIM, false);
        heroSummary.setPadding(0, dp(8), 0, 0);
        heroSummary.setMaxLines(3);
        heroSummary.setEllipsize(TextUtils.TruncateAt.END);
        heroSummary.setLineSpacing(0, 1.15f);
        heroText.addView(heroSummary);

        // Search and download (SearchActivity): top right, Up from the first row reaches it.
        TextView search = text("Search & download", 14, Color.WHITE, true);
        search.setGravity(Gravity.CENTER);
        search.setFocusable(true);
        search.setClickable(true);
        search.setPadding(dp(18), 0, dp(18), 0);
        search.setBackground(searchPill(false));
        search.setOnFocusChangeListener((v, has) -> {
            v.setBackground(searchPill(has));
            search.setTextColor(has ? Color.BLACK : Color.WHITE);
            if (has) rowsScroll.smoothScrollTo(0, 0);
        });
        search.setOnClickListener(v -> startActivity(new Intent(this, SearchActivity.class)));
        // Down from the button: back to the first row, on the card you were on there.
        search.setOnKeyListener((v, keyCode, e) -> {
            if (keyCode != android.view.KeyEvent.KEYCODE_DPAD_DOWN || rowsBox.getChildCount() == 0) return false;
            if (e.getAction() != android.view.KeyEvent.ACTION_DOWN) return true;
            View first = rowsBox.getChildAt(0);
            ViewGroup line = lineOf(first);
            if (line == null || line.getChildCount() == 0) return false;
            Integer want = rowPos.get(first.getTag());
            line.getChildAt(want != null ? Math.min(want, line.getChildCount() - 1) : 0).requestFocus();
            return true;
        });
        FrameLayout.LayoutParams qp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(38), Gravity.TOP | Gravity.END);
        qp.rightMargin = dp(48);
        qp.topMargin = dp(22);
        root.addView(search, qp);

        status = text("", 13, TEXT_DIM, false);
        FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END);
        sp.rightMargin = dp(48);
        sp.topMargin = dp(70);
        root.addView(status, sp);

        // Rows: the lower part of the screen, scrolling under the hero.
        rowsScroll = new RowsScroll(this);
        rowsScroll.setVerticalScrollBarEnabled(false);
        rowsScroll.setSmoothScrollingEnabled(true);
        rowsBox = new LinearLayout(this);
        rowsBox.setOrientation(LinearLayout.VERTICAL);
        rowsBox.setClipChildren(false);
        rowsBox.setPadding(0, 0, 0, dp(140));
        rowsScroll.addView(rowsBox);
        FrameLayout.LayoutParams rp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        rp.topMargin = dp(232);
        root.addView(rowsScroll, rp);
        return root;
    }

    /**
     * The rows' vertical scrolling is ours: the focused row's title sits at the top (scrollToRow). A plain
     * ScrollView also chases focus itself (scroll just enough to show the card, its own Up/Down handling),
     * and the two fought: quick presses left a row's title cut off, and Android's geometric focus search
     * skipped a row scrolled out of sight (Up from Ready to watch landed on Search & download). So it never
     * scrolls by itself, and Up/Down move exactly one row (moveRow).
     */
    final class RowsScroll extends ScrollView {
        RowsScroll(android.content.Context c) {
            super(c);
        }

        @Override
        protected int computeScrollDeltaToGetChildRectOnScreen(android.graphics.Rect rect) {
            return 0;
        }

        @Override
        public boolean executeKeyEvent(android.view.KeyEvent e) {
            int k = e.getKeyCode();
            if (k == android.view.KeyEvent.KEYCODE_DPAD_UP || k == android.view.KeyEvent.KEYCODE_DPAD_DOWN) {
                return e.getAction() == android.view.KeyEvent.ACTION_DOWN
                        && moveRow(k == android.view.KeyEvent.KEYCODE_DPAD_DOWN ? 1 : -1);
            }
            return super.executeKeyEvent(e);
        }
    }

    /** A row's cards keep a margin from the screen edge when it scrolls to show one (the grown card was cut off). */
    final class RowLine extends HorizontalScrollView {
        RowLine(android.content.Context c) {
            super(c);
        }

        @Override
        protected int computeScrollDeltaToGetChildRectOnScreen(android.graphics.Rect rect) {
            android.graphics.Rect r = new android.graphics.Rect(rect);
            r.inset(-dp(48), 0);
            return super.computeScrollDeltaToGetChildRectOnScreen(r);
        }
    }

    /**
     * Up/Down: the row above or below, on the card last focused in that row (as Google TV does), or its
     * first. Up from the top row is left to Android, which finds Search & download.
     */
    private boolean moveRow(int dir) {
        View row = getCurrentFocus();
        while (row != null && row.getParent() != rowsBox) {
            row = row.getParent() instanceof View ? (View) row.getParent() : null;
        }
        if (row == null) return false;
        int ri = rowsBox.indexOfChild(row) + dir;
        if (ri < 0) return false;
        if (ri >= rowsBox.getChildCount()) return true;   // nothing below: stay put
        View target = rowsBox.getChildAt(ri);
        ViewGroup line = lineOf(target);
        if (line == null || line.getChildCount() == 0) return true;
        Integer want = rowPos.get(target.getTag());
        int idx = want != null ? Math.min(want, line.getChildCount() - 1) : 0;
        line.getChildAt(idx).requestFocus();
        return true;
    }

    private static ViewGroup lineOf(View rowView) {
        if (!(rowView instanceof ViewGroup) || ((ViewGroup) rowView).getChildCount() < 2) return null;
        View hs = ((ViewGroup) rowView).getChildAt(1);
        return hs instanceof ViewGroup && ((ViewGroup) hs).getChildCount() > 0 ? (ViewGroup) ((ViewGroup) hs).getChildAt(0) : null;
    }

    /**
     * Brings a row's title to the top. After a reload (hiding a suggestion, New suggestions, the two-minute
     * refresh) the rows are new and not laid out yet, so their top is 0: scrolling then sent the page to the
     * top while focus stayed on the row (Alfie, 7 Nov). Those wait for the layout and jump there directly.
     */
    private void scrollToRow(View rowView) {
        if (rowView.isLaidOut()) {
            rowsScroll.smoothScrollTo(0, rowView.getTop());
            return;
        }
        rowView.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                v.removeOnLayoutChangeListener(this);
                rowsScroll.scrollTo(0, v.getTop());
            }
        });
    }

    private GradientDrawable searchPill(boolean focused) {
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(19));
        g.setColor(focused ? Color.WHITE : Color.argb(170, 34, 34, 38));
        g.setStroke(dp(focused ? 0 : 1), Color.rgb(90, 90, 96));
        return g;
    }

    // ── Data ────────────────────────────────────────────────────────────

    private void load() {
        if (loading) return;
        loading = true;
        io.execute(() -> {
            List<Row> rows = new ArrayList<>();
            String err = null;
            try {
                rows.addAll(fetchHubRows());
            } catch (Exception e) {
                err = "Can't reach the Harold Road hub";
            }
            mergeWatchNext(rows);
            String error = err;
            main.post(() -> {
                loading = false;
                show(rows, error);
            });
        });
    }

    private List<Row> fetchHubRows() throws Exception {
        JSONObject d = new JSONObject(new String(get(hub + "/api/tv/upnext"), "UTF-8"));
        List<Row> rows = new ArrayList<>();
        JSONArray jr = d.optJSONArray("rows");
        for (int i = 0; jr != null && i < jr.length(); i++) {
            JSONObject r = jr.getJSONObject(i);
            Row row = new Row(r.optString("id"), r.optString("title"));
            JSONArray items = r.optJSONArray("items");
            for (int j = 0; items != null && j < items.length(); j++) {
                Item it = fromHub(items.getJSONObject(j));
                if (!dismissed(it)) {
                    row.items.add(it);
                } else if ("pick".equals(it.source)) {
                    // Hidden here before the hub kept a record of hidden suggestions (or while it was
                    // unreachable): tell it now, so the recommender stops offering it.
                    try {
                        post(hub + "/api/tv/dismiss", new JSONObject().put("show_key", it.key).put("last_viewed", 0).toString());
                    } catch (Exception ignored) {
                        // next load tries again
                    }
                }
            }
            rows.add(row);
        }
        return rows;
    }

    private Item fromHub(JSONObject o) {
        Item it = new Item();
        it.source = o.optString("source", "plex");
        it.kind = str(o, "kind");
        it.title = o.optString("title");
        it.subtitle = str(o, "subtitle");
        it.badge = str(o, "badge");
        it.summary = str(o, "summary");
        it.reason = str(o, "reason");
        it.still = url(str(o, "still"), str(o, "poster"));
        it.backdrop = url(str(o, "backdrop"), it.still);
        it.logo = url(str(o, "logo"), null);
        it.link = str(o, "deep_link");
        it.pkg = str(o, "package");
        it.action = str(o, "action");
        it.ratingKey = str(o, "rating_key");
        it.progress = o.optDouble("progress", 0);
        it.lastViewed = o.optLong("last_viewed", 0);
        String sk = str(o, "show_key");
        it.key = (it.source.equals("plex") ? "plex:" : "") + (sk != null ? sk : norm(it.title));
        List<String> meta = new ArrayList<>();
        if (o.optBoolean("stretch", false)) meta.add("A bit different");
        if (it.badge != null && !"pick".equals(it.source)) meta.add(it.badge);
        String service = str(o, "service");
        if (service != null) meta.add(service);
        if (!o.isNull("year") && o.optInt("year", 0) > 0) meta.add(String.valueOf(o.optInt("year")));
        JSONArray g = o.optJSONArray("genres");
        if (g != null && g.length() > 0) meta.add(g.optString(0));
        if (!o.isNull("runtime_min") && o.optInt("runtime_min", 0) > 0) {
            int rt = o.optInt("runtime_min");
            boolean series = "tv".equals(it.kind) || "episode".equals(it.kind) || "season".equals(it.kind);
            meta.add(series ? rt + " min episodes" : runtime(rt));
        }
        it.meta = TextUtils.join("  ·  ", meta);
        if ("pick".equals(it.source) && it.badge == null) it.badge = service;
        return it;
    }

    /**
     * Fold every other app's Watch Next entries into the Continue row: one card per show, the most
     * recently watched first, whatever app it lives in. Needs READ_TV_LISTINGS (docs/watch-next.md);
     * only rows the publishing app marked searchable are visible to us. Watchlist entries get their
     * own row at the end.
     */
    private void mergeWatchNext(List<Row> rows) {
        Row cont = null;
        for (Row r : rows) if ("continue".equals(r.id)) cont = r;
        if (cont == null) {
            cont = new Row("continue", "Continue watching");
            rows.add(0, cont);
        }
        Row saved = new Row("saved", "Saved in your apps");
        if (checkSelfPermission(READ_TV_LISTINGS) == PackageManager.PERMISSION_GRANTED) {
            // No selection: without ACCESS_ALL_EPG_DATA a selection throws (docs/watch-next.md).
            try (Cursor c = getContentResolver().query(TvContract.WatchNextPrograms.CONTENT_URI, null, null, null, null)) {
                while (c != null && c.moveToNext()) {
                    Item it = fromWatchNext(c);
                    if (it == null) continue;
                    int type = intCol(c, TvContract.WatchNextPrograms.COLUMN_WATCH_NEXT_TYPE, 0);
                    (type == TvContract.WatchNextPrograms.WATCH_NEXT_TYPE_WATCHLIST ? saved : cont).items.add(it);
                }
            } catch (Exception ignored) {
                // a provider hiccup just leaves the other apps out this time
            }
        }
        // One card per show (an app may publish both the episode you stopped and the next one; Plex and
        // an app may both have the same show) — keep the most recent.
        Map<String, Item> best = new LinkedHashMap<>();
        for (Item it : cont.items) {
            if (dismissed(it)) continue;
            String k = norm(it.title);
            Item have = best.get(k);
            if (have == null || it.lastViewed > have.lastViewed) best.put(k, it);
        }
        cont.items.clear();
        long cutoff = System.currentTimeMillis() - STALE_MS;
        List<Item> old = new ArrayList<>();
        for (Item it : best.values()) {
            if (it.lastViewed > 0 && it.lastViewed < cutoff) old.add(it);
            else cont.items.add(it);
        }
        cont.items.sort((a, b) -> Long.compare(b.lastViewed, a.lastViewed));
        if (cont.items.isEmpty()) rows.remove(cont);
        if (!old.isEmpty()) {
            Row stale = null;
            for (Row r : rows) if ("stale".equals(r.id)) stale = r;
            if (stale == null) {
                stale = new Row("stale", "Left part-way");
                rows.add(stale);
            }
            stale.items.addAll(old);
            stale.items.sort((a, b) -> Long.compare(b.lastViewed, a.lastViewed));
        }
        saved.items.removeIf(this::dismissed);
        if (!saved.items.isEmpty()) rows.add(saved);
    }

    private Item fromWatchNext(Cursor c) {
        String title = strCol(c, TvContract.WatchNextPrograms.COLUMN_TITLE);
        String link = strCol(c, TvContract.WatchNextPrograms.COLUMN_INTENT_URI);
        if (title == null || link == null) return null;
        Item it = new Item();
        it.fromWatchNext = true;
        it.pkg = strCol(c, TvContract.WatchNextPrograms.COLUMN_PACKAGE_NAME);
        it.source = it.pkg;
        it.title = title;
        it.link = link;
        it.key = it.pkg + ":" + norm(title);
        String ep = strCol(c, TvContract.WatchNextPrograms.COLUMN_EPISODE_TITLE);
        String season = strCol(c, TvContract.WatchNextPrograms.COLUMN_SEASON_DISPLAY_NUMBER);
        String episode = strCol(c, TvContract.WatchNextPrograms.COLUMN_EPISODE_DISPLAY_NUMBER);
        String code = season != null && episode != null ? "S" + season + " E" + episode : null;
        it.subtitle = code != null ? code + (ep != null ? " · " + ep : "") : ep;
        String thumb = strCol(c, TvContract.WatchNextPrograms.COLUMN_THUMBNAIL_URI);
        String poster = strCol(c, TvContract.WatchNextPrograms.COLUMN_POSTER_ART_URI);
        it.still = thumb != null ? thumb : poster;
        it.backdrop = poster != null ? poster : thumb;
        it.summary = strCol(c, TvContract.WatchNextPrograms.COLUMN_SHORT_DESCRIPTION);
        long pos = longCol(c, TvContract.WatchNextPrograms.COLUMN_LAST_PLAYBACK_POSITION_MILLIS);
        long dur = longCol(c, TvContract.WatchNextPrograms.COLUMN_DURATION_MILLIS);
        it.progress = dur > 0 ? (double) pos / dur : 0;
        it.lastViewed = longCol(c, TvContract.WatchNextPrograms.COLUMN_LAST_ENGAGEMENT_TIME_UTC_MILLIS);
        int type = intCol(c, TvContract.WatchNextPrograms.COLUMN_WATCH_NEXT_TYPE, 0);
        // Finished, really: Google's rule is that the end credits count as watched, but Disney+ leaves
        // things at "Resume · 2 min left". Don't offer to resume the credits.
        if (type == TvContract.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE
                && (it.progress >= 0.95 || (dur >= 15 * 60_000 && dur - pos <= 3 * 60_000))) return null;
        if (type == TvContract.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE) {
            long left = dur > 0 ? Math.round((dur - pos) / 60000.0) : 0;
            it.badge = left > 0 ? "Resume · " + left + " min left" : "Resume";
        } else if (type == TvContract.WatchNextPrograms.WATCH_NEXT_TYPE_NEXT) {
            it.badge = code != null ? "Next · " + code : "Next episode";
        } else if (type == TvContract.WatchNextPrograms.WATCH_NEXT_TYPE_NEW) {
            it.badge = "New episode";
        }
        List<String> meta = new ArrayList<>();
        if (it.badge != null) meta.add(it.badge);
        meta.add(appName(it.pkg));
        it.meta = TextUtils.join("  ·  ", meta);
        return it;
    }

    // ── Views ───────────────────────────────────────────────────────────

    private void show(List<Row> rows, String error) {
        String keepFocus = focusKey;
        rowsBox.removeAllViews();
        int total = 0;
        View focusTarget = null, first = null;
        for (Row r : rows) {
            if (r.items.isEmpty()) continue;
            total += r.items.size();
            LinearLayout rowView = new LinearLayout(this);
            rowView.setOrientation(LinearLayout.VERTICAL);
            rowView.setClipChildren(false);
            rowView.setClipToPadding(false);
            TextView t = text(r.title, 17, Color.WHITE, true);
            t.setPadding(dp(48), dp(6), 0, dp(2));
            rowView.addView(t);
            rowView.setTag(r.id);
            HorizontalScrollView hs = new RowLine(this);
            hs.setHorizontalScrollBarEnabled(false);
            hs.setClipToPadding(false);
            LinearLayout line = new LinearLayout(this);
            line.setOrientation(LinearLayout.HORIZONTAL);
            line.setPadding(dp(48), dp(12), dp(48), dp(20));
            // The focused card grows past its slot; don't let the row trim it (the first card's left edge
            // and the label under it were being cut off).
            line.setClipToPadding(false);
            line.setClipChildren(false);
            hs.addView(line);
            for (Item it : r.items) {
                View card = card(it, rowView, r.id);
                line.addView(card);
                if (first == null) first = card;
                if (keepFocus != null && keepFocus.equals(it.key + "|" + r.id)) focusTarget = card;
            }
            rowView.addView(hs);
            rowsBox.addView(rowView);
        }
        status.setText(error != null ? error : "");
        if (total == 0) {
            heroItem = null;
            heroTitle.setText(error != null ? "Up Next" : "All caught up");
            heroMeta.setText("");
            heroSummary.setText(error != null ? "" : "Nothing in progress. Ask Harold what to watch tonight.");
            heroReason.setText("");
            heroLogo.setImageDrawable(null);
            heroImage.setImageDrawable(null);
            return;
        }
        View target = focusTarget != null ? focusTarget : first;
        if (target != null) target.requestFocus();
    }

    private View card(Item it, View rowView, String rowId) {
        int w = dp(208), h = dp(117);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setFocusable(true);
        card.setClickable(true);
        card.setLongClickable(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, dp(20), 0);
        card.setLayoutParams(lp);

        FrameLayout art = new FrameLayout(this);
        GradientDrawable artBg = new GradientDrawable();
        artBg.setCornerRadius(dp(8));
        artBg.setColor(Color.rgb(34, 34, 38));
        art.setBackground(artBg);
        art.setClipToOutline(true);
        art.setLayoutParams(new LinearLayout.LayoutParams(w, h));
        ImageView img = new ImageView(this);
        img.setScaleType(ImageView.ScaleType.CENTER_CROP);
        art.addView(img, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // Placeholder title on the tile until (or unless) the picture arrives.
        TextView ph = text(it.title, 14, Color.rgb(140, 140, 140), true);
        ph.setGravity(Gravity.CENTER);
        ph.setPadding(dp(8), 0, dp(8), 0);
        art.addView(ph, 0, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        String chip = it.fromWatchNext ? appName(it.pkg) : "pick".equals(it.source) ? it.badge : null;
        if (chip != null) {
            TextView c = text(chip, 11, Color.WHITE, true);
            GradientDrawable cb = new GradientDrawable();
            cb.setCornerRadius(dp(4));
            cb.setColor(Color.argb(190, 0, 0, 0));
            c.setBackground(cb);
            c.setPadding(dp(6), dp(2), dp(6), dp(2));
            FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START);
            cp.setMargins(dp(6), dp(6), 0, 0);
            art.addView(c, cp);
        }
        if (it.progress > 0.01) {
            View track = new View(this);
            track.setBackgroundColor(Color.argb(150, 0, 0, 0));
            art.addView(track, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4), Gravity.BOTTOM));
            View bar = new View(this);
            bar.setBackgroundColor(ACCENT);
            art.addView(bar, new FrameLayout.LayoutParams((int) (w * Math.min(1, it.progress)), dp(4), Gravity.BOTTOM | Gravity.START));
        }
        GradientDrawable ring = new GradientDrawable();
        ring.setCornerRadius(dp(8));
        ring.setStroke(dp(3), Color.WHITE);
        ring.setColor(Color.TRANSPARENT);
        View focusRing = new View(this);
        focusRing.setBackground(ring);
        focusRing.setVisibility(View.INVISIBLE);
        art.addView(focusRing, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        card.addView(art);

        TextView title = text(it.title, 14, Color.WHITE, true);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setPadding(dp(2), dp(8), dp(2), 0);
        card.addView(title);
        String sub = it.badge != null && !"pick".equals(it.source) ? it.badge : it.subtitle;
        TextView st = text(sub != null ? sub : "", 12, it.badge != null && it.badge.startsWith("Next") || "New episode".equals(it.badge) ? ACCENT : TEXT_DIM, false);
        st.setSingleLine(true);
        st.setEllipsize(TextUtils.TruncateAt.END);
        st.setPadding(dp(2), dp(2), dp(2), 0);
        card.addView(st);

        card.setOnFocusChangeListener((v, has) -> {
            focusRing.setVisibility(has ? View.VISIBLE : View.INVISIBLE);
            title.setTextColor(has ? Color.WHITE : Color.rgb(220, 220, 220));
            // The grown card draws past its own bounds; on this TV that strip is only repainted if
            // the row is invalidated, otherwise the outline shows on one side only.
            View row = (View) v.getParent();
            v.animate().scaleX(has ? 1.06f : 1f).scaleY(has ? 1.06f : 1f).setDuration(140)
                    .setUpdateListener(a -> row.invalidate()).start();
            if (has) {
                heroItem = it;
                focusKey = it.key + "|" + rowId;
                rowPos.put(rowId, row instanceof ViewGroup ? ((ViewGroup) row).indexOfChild(v) : 0);
                main.removeCallbacks(heroUpdate);
                main.postDelayed(heroUpdate, 120);
                scrollToRow(rowView);
            }
        });
        card.setOnClickListener(v -> open(it));
        HoldToHide hold = "refresh".equals(it.action) ? null : new HoldToHide(it, card, st, sub != null ? sub : "");
        card.setOnKeyListener((v, keyCode, e) -> {
            // The ends of a row stop: Android would otherwise carry on into whichever row has a card further
            // that way (Right past "New suggestions" landed in Continue watching).
            if (e.getAction() == android.view.KeyEvent.ACTION_DOWN && v.getParent() instanceof ViewGroup) {
                ViewGroup line = (ViewGroup) v.getParent();
                int idx = line.indexOfChild(v);
                if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_RIGHT && idx == line.getChildCount() - 1) return true;
                if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_LEFT && idx == 0) return true;
            }
            return hold != null && hold.onKey(v, keyCode, e);
        });
        load(it.still, img, ph, 416, 234);
        return card;
    }

    /**
     * OK on a card: a quick press opens it; holding it shrinks and fades the card over two seconds ("Keep
     * holding to hide") and hides it at the end. Letting go earlier springs it back — time to change your mind.
     */
    private final class HoldToHide implements View.OnKeyListener {
        private static final long SHOW_AFTER_MS = 350;   // a normal press never starts the animation
        private static final long HIDE_AFTER_MS = 2000;
        private final Item it;
        private final View card;
        private final TextView label;
        private final String labelText;
        private long down;
        private boolean hidden;
        private final Runnable shrink;
        private final Runnable hide;

        HoldToHide(Item it, View card, TextView label, String labelText) {
            this.it = it;
            this.card = card;
            this.label = label;
            this.labelText = labelText;
            shrink = () -> {
                label.setText("Keep holding to hide");
                card.animate().scaleX(0.6f).scaleY(0.6f).alpha(0.3f).setDuration(HIDE_AFTER_MS - SHOW_AFTER_MS)
                        .setUpdateListener(a -> {
                            View r = (View) card.getParent();
                            if (r != null) r.invalidate();
                        }).start();
            };
            hide = () -> {
                hidden = true;
                dismiss(it, card);
            };
        }

        @Override
        public boolean onKey(View v, int keyCode, android.view.KeyEvent e) {
            if (keyCode != android.view.KeyEvent.KEYCODE_DPAD_CENTER && keyCode != android.view.KeyEvent.KEYCODE_ENTER) {
                return false;
            }
            if (e.getAction() == android.view.KeyEvent.ACTION_DOWN) {
                if (e.getRepeatCount() == 0) {
                    down = e.getEventTime();
                    hidden = false;
                    main.postDelayed(shrink, SHOW_AFTER_MS);
                    main.postDelayed(hide, HIDE_AFTER_MS);
                }
                return true;
            }
            if (e.getAction() == android.view.KeyEvent.ACTION_UP) {
                main.removeCallbacks(shrink);
                main.removeCallbacks(hide);
                if (hidden) return true;
                label.setText(labelText);
                card.animate().cancel();
                card.animate().scaleX(1.06f).scaleY(1.06f).alpha(1f).setDuration(160).start();
                if (e.getEventTime() - down < SHOW_AFTER_MS) open(it);
                return true;
            }
            return true;
        }
    }

    private void showHero() {
        Item it = heroItem;
        if (it == null) return;
        heroTitle.setText(it.title);
        heroMeta.setText(it.meta != null ? it.meta : "");
        heroReason.setText(it.reason != null ? it.reason : "");
        heroReason.setVisibility(it.reason != null ? View.VISIBLE : View.GONE);
        // With a reason line there's room for two lines of synopsis before the first row.
        heroSummary.setMaxLines(it.reason != null ? 2 : 3);
        String sum = it.summary;
        if (it.subtitle != null && !"pick".equals(it.source) && it.subtitle.contains("·")) {
            sum = it.subtitle + (sum != null && !sum.isEmpty() ? " — " + sum : "");
        }
        heroSummary.setText(sum != null ? sum : "");
        heroLogo.setImageDrawable(null);
        heroLogo.setVisibility(View.GONE);
        heroTitle.setVisibility(View.VISIBLE);
        if (it.logo != null) {
            fetch(it.logo, 600, 240, bm -> {
                if (heroItem != it || bm == null) return;
                heroLogo.setImageBitmap(bm);
                heroLogo.setVisibility(View.VISIBLE);
                heroTitle.setVisibility(View.GONE);
            });
        }
        String bd = it.backdrop != null ? it.backdrop : it.still;
        if (bd == null) {
            heroImage.animate().alpha(0f).setDuration(150).start();
            return;
        }
        fetch(bd, 1280, 720, bm -> {
            if (heroItem != it) return;
            if (bm == null) {
                // No picture for this one: fade the last card's out rather than leave it behind the new title.
                heroImage.animate().alpha(0f).setDuration(150).start();
                return;
            }
            heroImage.setAlpha(0f);
            heroImage.setImageBitmap(bm);
            heroImage.animate().alpha(1f).setDuration(220).start();
        });
    }

    // ── Actions ─────────────────────────────────────────────────────────

    private void open(Item it) {
        if ("refresh".equals(it.action)) {
            askForNewSuggestions(it);
            return;
        }
        if ("get".equals(it.action) || "soon".equals(it.action)) {
            request(it);
            return;
        }
        if (it.link == null) {
            // A service with no title link (iPlayer answers none): open the app itself.
            Intent launch = it.pkg != null ? getPackageManager().getLeanbackLaunchIntentForPackage(it.pkg) : null;
            if (launch == null && it.pkg != null) launch = getPackageManager().getLaunchIntentForPackage(it.pkg);
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(launch);
            }
            return;
        }
        try {
            Intent i;
            if (it.fromWatchNext) {
                i = Intent.parseUri(it.link, Intent.URI_INTENT_SCHEME);
            } else {
                i = new Intent(Intent.ACTION_VIEW, Uri.parse(it.link));
                if ("plex".equals(it.source) || it.link.startsWith("plex://")) {
                    i.setPackage("com.plexapp.android");
                    // A fresh task, or Android may rebuild Plex from the link that first opened its task and
                    // drop this one (see OpenActivity).
                    i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK);
                } else if (it.pkg != null) {
                    i.setPackage(it.pkg);
                }
                // Netflix ignores a title link from another app unless it carries source=30 (see OpenActivity).
                if ("com.netflix.ninja".equals(it.pkg) || it.link.contains("netflix.com/")) i.putExtra("source", "30");
            }
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (ActivityNotFoundException | java.net.URISyntaxException | SecurityException e) {
            status.setText("Couldn't open " + it.title);
        }
    }

    /** A Worth getting / Coming soon pick: ask the hub to fetch it via Radarr/Sonarr. */
    private void request(Item it) {
        heroReason.setVisibility(View.VISIBLE);
        heroReason.setText("Asking for " + it.title + "…");
        io.execute(() -> {
            String msg;
            try {
                JSONObject body = new JSONObject().put("key", it.key).put("title", it.title);
                JSONObject r = new JSONObject(new String(post(hub + "/api/tv/get", body.toString()), "UTF-8"));
                msg = r.optString("message", "Asked for it.");
            } catch (Exception e) {
                msg = "Couldn't ask for it — the hub didn't answer.";
            }
            String m = msg;
            main.post(() -> {
                if (heroItem == it) heroReason.setText(m);
            });
        });
    }

    /** "New suggestions" at the end of Picked for you / Worth getting: Harold picks a new set for that row
     *  only (key "pick:refresh:<row>"); the two-minute refresh while Up Next is on screen brings it in. */
    private void askForNewSuggestions(Item it) {
        String row = it.key.substring(it.key.lastIndexOf(':') + 1);
        heroReason.setVisibility(View.VISIBLE);
        heroReason.setText("Asking Harold…");
        io.execute(() -> {
            String msg;
            try {
                JSONObject r = new JSONObject(new String(post(hub + "/api/tv/refresh",
                        new JSONObject().put("row", row).toString()), "UTF-8"));
                msg = r.optString("message", "Asked Harold for new suggestions.");
            } catch (Exception e) {
                msg = "Couldn't ask — the hub didn't answer.";
            }
            String m = msg;
            main.post(() -> {
                heroReason.setText(m);
                load();
            });
        });
    }

    private void dismiss(Item it, View card) {
        prefs.edit().putLong("dismissed:" + it.key, Math.max(it.lastViewed, 1)).apply();
        ViewGroup line = (ViewGroup) card.getParent();
        int idx = line.indexOfChild(card);
        line.removeView(card);
        View next = line.getChildAt(Math.min(idx, line.getChildCount() - 1));
        if (next != null) {
            next.requestFocus();
        } else {
            // That was the row's last card: drop the row and carry on in the one below (or above).
            View rowView = (View) line.getParent().getParent();
            int ri = rowsBox.indexOfChild(rowView);
            rowsBox.removeView(rowView);
            View r = rowsBox.getChildAt(Math.min(ri, rowsBox.getChildCount() - 1));
            if (r instanceof ViewGroup && ((ViewGroup) r).getChildCount() > 1) {
                ViewGroup otherLine = (ViewGroup) ((ViewGroup) ((ViewGroup) r).getChildAt(1)).getChildAt(0);
                if (otherLine.getChildCount() > 0) otherLine.getChildAt(0).requestFocus();
            }
        }
        boolean plex = "plex".equals(it.source) && it.key.startsWith("plex:");
        boolean pick = "pick".equals(it.source);
        status.setText("Hidden: " + it.title + (pick ? " (won't be suggested again)" : " (until there's something new)"));
        if (plex || pick) {
            // A suggestion hidden here is never suggested again (the hub tells the recommender), and the
            // next spare suggestion steps into its place when the row reloads.
            io.execute(() -> {
                try {
                    JSONObject body = new JSONObject().put("show_key", plex ? it.key.substring(5) : it.key)
                            .put("rating_key", it.ratingKey).put("last_viewed", it.lastViewed);
                    post(hub + "/api/tv/dismiss", body.toString());
                    if (pick) main.post(this::load);
                } catch (Exception ignored) {
                    // the local record still hides it here
                }
            });
        }
    }

    private boolean dismissed(Item it) {
        long when = prefs.getLong("dismissed:" + it.key, 0);
        return when > 0 && it.lastViewed <= when;
    }

    // ── Background services ────────────────────────────────────────────

    /**
     * Android drops our accessibility service (the profile-picker helper) whenever this app is updated or
     * force-stopped, and the notification listener (NowPlayingListener) the same way. Put them back each
     * time Up Next opens; needs a one-off pm grant road.harold.upnext android.permission.WRITE_SECURE_SETTINGS,
     * otherwise this does nothing.
     */
    private void keepServicesOn() {
        if (checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") != PackageManager.PERMISSION_GRANTED) return;
        AssistantGuard.keep(this);   // the mic button: Google's updates take it back (7 Nov 2026)
        ContentResolver cr = getContentResolver();
        try {
            AccessibilityManager am = (AccessibilityManager) getSystemService(ACCESSIBILITY_SERVICE);
            boolean running = false;
            for (AccessibilityServiceInfo s : am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)) {
                if (s.getId().startsWith(getPackageName() + "/")) running = true;
            }
            if (!running) {
                String me = getPackageName() + "/.PlexProfileService";
                String others = without(Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES));
                // After an update the entry can still be listed while nothing is bound; writing the list without
                // it and then with it makes Android bind the service again.
                Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, others);
                Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, others.isEmpty() ? me : others + ":" + me);
                Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1);
            }
            String listener = getPackageName() + "/" + NowPlayingListener.class.getName();
            String listeners = Settings.Secure.getString(cr, "enabled_notification_listeners");
            if (listeners == null || !listeners.contains(listener)) {
                String l = listeners == null || listeners.isEmpty() || "null".equals(listeners) ? listener : listeners + ":" + listener;
                Settings.Secure.putString(cr, "enabled_notification_listeners", l);
            }
        } catch (SecurityException ignored) {
            // grant revoked: Plex shows its picker again and the logger stays off
        }
    }

    private String without(String list) {
        StringBuilder out = new StringBuilder();
        if (list != null && !"null".equals(list)) {
            for (String entry : list.split(":")) {
                if (entry.isEmpty() || entry.startsWith(getPackageName() + "/")) continue;
                if (out.length() > 0) out.append(':');
                out.append(entry);
            }
        }
        return out.toString();
    }

    // ── Images and HTTP ────────────────────────────────────────────────

    interface BitmapCallback {
        void done(Bitmap bm);
    }

    private void load(String url, ImageView into, View placeholder, int w, int h) {
        if (url == null) return;
        fetch(url, w, h, bm -> {
            if (bm == null) return;
            into.setImageBitmap(bm);
            placeholder.setVisibility(View.GONE);
        });
    }

    private void fetch(String url, int w, int h, BitmapCallback cb) {
        Bitmap cached = images.get(url);
        if (cached != null) {
            cb.done(cached);
            return;
        }
        io.execute(() -> {
            Bitmap bm = null;
            try {
                byte[] b = url.startsWith("content://") || url.startsWith("android.resource://")
                        ? readUri(url) : get(url);
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(b, 0, b.length, bounds);
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inSampleSize = 1;
                while (bounds.outWidth / (o.inSampleSize * 2) >= w && bounds.outHeight / (o.inSampleSize * 2) >= h) {
                    o.inSampleSize *= 2;
                }
                if (!url.contains("fmt=png")) o.inPreferredConfig = Bitmap.Config.RGB_565;
                bm = BitmapFactory.decodeByteArray(b, 0, b.length, o);
                if (bm != null) images.put(url, bm);
            } catch (Exception ignored) {
                // a missing picture just leaves the placeholder
            }
            Bitmap result = bm;
            main.post(() -> cb.done(result));
        });
    }

    private byte[] readUri(String uri) throws Exception {
        try (InputStream in = getContentResolver().openInputStream(Uri.parse(uri))) {
            return readAll(in);
        }
    }

    private static byte[] get(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(5000);
        c.setReadTimeout(10000);
        try (InputStream in = c.getInputStream()) {
            return readAll(in);
        } finally {
            c.disconnect();
        }
    }

    static byte[] post(String url, String json) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(5000);
        c.setReadTimeout(15000);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        try (OutputStream out = c.getOutputStream()) {
            out.write(json.getBytes("UTF-8"));
        }
        try (InputStream in = c.getInputStream()) {
            return readAll(in);
        } finally {
            c.disconnect();
        }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toByteArray();
    }

    // ── Small helpers ──────────────────────────────────────────────────

    private String url(String u, String fallback) {
        if (u == null) return fallback;
        return u.startsWith("/") ? hub + u : u;
    }

    private static String str(JSONObject o, String k) {
        if (o.isNull(k)) return null;
        String s = o.optString(k, "");
        return s.isEmpty() || "null".equals(s) ? null : s;
    }

    private static String strCol(Cursor c, String col) {
        int i = c.getColumnIndex(col);
        if (i < 0 || c.isNull(i)) return null;
        String s = c.getString(i);
        return s == null || s.isEmpty() ? null : s;
    }

    private static long longCol(Cursor c, String col) {
        int i = c.getColumnIndex(col);
        return i < 0 || c.isNull(i) ? 0 : c.getLong(i);
    }

    private static int intCol(Cursor c, String col, int dflt) {
        int i = c.getColumnIndex(col);
        return i < 0 || c.isNull(i) ? dflt : c.getInt(i);
    }

    static String norm(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim();
    }

    private static String runtime(int min) {
        return min >= 60 ? (min / 60) + "h " + (min % 60 > 0 ? (min % 60) + "m" : "") : min + "m";
    }

    static String appName(String pkg) {
        if (pkg == null) return "";
        switch (pkg) {
            case "com.netflix.ninja": return "Netflix";
            case "com.disney.disneyplus": return "Disney+";
            case "com.amazon.amazonvideo.livingroom": return "Prime Video";
            case "com.apple.atve.androidtv.appletv": return "Apple TV";
            case "bbc.iplayer.android": return "iPlayer";
            case "com.channel4.ondemand": return "Channel 4";
            case "com.google.android.youtube.tv": return "YouTube";
            case "com.plexapp.android": return "Plex";
            default: return pkg.substring(pkg.lastIndexOf('.') + 1);
        }
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setIncludeFontPadding(false);
        if (bold) t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return t;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
