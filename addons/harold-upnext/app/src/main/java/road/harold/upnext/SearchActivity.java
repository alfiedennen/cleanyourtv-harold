package road.harold.upnext;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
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
import java.net.URLEncoder;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Search and download from the TV (2026-11-07): the library page's search (harold.local/library, the
 * harold-curator app in the Harold Road repo, HomeMedia/harold-curator) rebuilt for the remote.
 *
 *   Press the remote's mic and say a title (no keyboard: Alfie wants voice only). The mic opens Harold's
 *   listening panel as usual, but while this screen is in front HaroldSession sends the audio to the hub's
 *   speech-to-text only (/api/tv/hear) and hands the words to voiceSearch() → films and shows from
 *   Radarr/Sonarr's lookup.
 *   A film:  added to Radarr if it isn't there, then "Let Radarr choose" or pick a release from the indexers.
 *   A show:  added to Sonarr if it isn't there, then a season → get the missing episodes automatically,
 *            choose a season pack, or get one episode (a release list if there's no good single).
 *
 * Everything goes through the curator's own API (/api/search, /api/add, /api/releases/…, /api/grab,
 * /api/episode-grab, /api/season-search, /api/trigger-search), reached through the hub's nginx, so it
 * behaves exactly like the web page: Compact HEVC profile (id 7), /data/Movies and /data/TV.
 * With nothing typed it shows what's downloading now. Back steps out one level at a time.
 *
 * Streaming (2026-11-14): once the results are in, the hub (POST /api/tv/where, backend/services/where.py)
 * says which of the house's services streams each one (JustWatch, TMDB as a fallback), and gives a Plex link
 * for what's in the library. A card shows the service, the detail line says "Streaming on …", and a film or
 * show opens with "Watch now" rows ("Play on Plex" first) that open the app on the title's page, the way Up
 * Next opens a Picked-for-you card.
 */
public final class SearchActivity extends Activity {
    private static final int ACCENT = Color.rgb(229, 160, 13);
    private static final int TEXT_DIM = Color.rgb(176, 176, 176);
    private static final int BG = Color.rgb(10, 10, 12);
    private static final int TILE = Color.rgb(34, 34, 38);
    private static final int GOOD = Color.rgb(120, 200, 120);
    private static final int BAD = Color.rgb(230, 110, 90);
    private static final int QUALITY_PROFILE = 7;   // Compact HEVC, the web page's default
    private static final int MAX_RELEASES = 40;

    private final ExecutorService io = Executors.newFixedThreadPool(4);
    private final Handler main = new Handler(Looper.getMainLooper());
    private final LruCache<String, Bitmap> images = new LruCache<String, Bitmap>(24 * 1024 * 1024) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return value.getByteCount();
        }
    };
    private final Map<String, JSONArray> releaseCache = new HashMap<>();
    private final Deque<Runnable> stack = new ArrayDeque<>();
    private Runnable current;
    private int screenSeq;           // bumps on every screen change; late answers for an old screen are dropped
    private int searchSeq;
    private String lib;
    private String hub;
    private Result screenFor;        // the film/show whose top screen is showing (to add Watch now late)

    private static volatile SearchActivity front;
    private TextView field;          // shows what was said
    private String spoken = "";
    private final TextView[] scopeButtons = new TextView[3];
    private String scope = "both";
    private TextView status, dTitle, dMeta, dBadge, dSummary;
    private FrameLayout content;
    private final List<Result> results = new ArrayList<>();
    private Result selected;
    private int selectedSeason = -1;
    private boolean focusFirstResult;
    private final Runnable runSearch = this::search;
    private final Runnable downloadsTick = new Runnable() {
        @Override
        public void run() {
            if (current == resultsScreen && query().isEmpty()) loadDownloads();
            main.postDelayed(this, 15_000);
        }
    };
    private final Runnable resultsScreen = this::showResults;

    static final class Result {
        String type, title, overview, poster, state;
        int year, runtime, tmdbId, tvdbId, episodeCount, episodeFileCount;
        Integer sonarrId, radarrId;
        double rating;
        String genre;
        boolean hasFile;
        List<Stream> streams;        // null until the hub has answered (or couldn't check this one)
        TextView chipView;

        String key() {
            return type + ":" + (tmdbId != 0 ? tmdbId : tvdbId) + ":" + title;
        }

        String whereKey() {
            return tmdbId != 0 ? ("tv".equals(type) ? "tv:" : "movie:") + tmdbId : null;
        }
    }

    /** One of our services that streams a title. url null: open the app itself (iPlayer has no title links). */
    static final class Stream {
        final String app, name, pkg, url, note;

        Stream(String app, String name, String pkg, String url, String note) {
            this.app = app;
            this.name = name;
            this.pkg = pkg;
            this.url = url;
            this.note = note;
        }

        /** Our own copy in Plex, as opposed to a streaming service. */
        boolean plex() {
            return "plex".equals(app);
        }
    }

    // ── Lifecycle ───────────────────────────────────────────────────────

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        lib = getString(R.string.library_url);
        hub = getString(R.string.hub_url);
        setContentView(buildLayout());
        current = resultsScreen;
        showResults();
        scopeButtons[0].requestFocus();
        // Opened with a title already (Up Next passes its "search" extra on): adb testing, or Harold later.
        String q = getIntent().getStringExtra("q");
        if (q != null && !q.trim().isEmpty()) voiceSearch(q);
    }

    // Visible (not merely resumed): the mic panel is a window over this one and may pause it.
    @Override
    protected void onStart() {
        super.onStart();
        front = this;
    }

    @Override
    protected void onStop() {
        if (front == this) front = null;
        super.onStop();
    }

    @Override
    protected void onResume() {
        super.onResume();
        main.removeCallbacks(downloadsTick);
        main.post(downloadsTick);
    }

    @Override
    protected void onPause() {
        main.removeCallbacks(downloadsTick);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        io.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (!stack.isEmpty()) {
            current = stack.pop();
            screenSeq++;
            // The list that had focus is gone, so Android parks focus on "Both"; put it back on the card.
            focusFirstResult = true;
            current.run();
            return;
        }
        super.onBackPressed();
    }

    /** Opens a deeper level; Back comes back to the one showing now. */
    private void go(Runnable screen) {
        stack.push(current);
        current = screen;
        screenSeq++;
        screen.run();
    }

    // ── Layout ──────────────────────────────────────────────────────────

    private View buildLayout() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(BG);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        FrameLayout.LayoutParams tp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START);
        tp.leftMargin = dp(48);
        tp.topMargin = dp(28);
        root.addView(top, tp);

        // No keyboard: the remote's mic fills this in (HaroldSession sends what it heard to voiceSearch).
        field = text("", 18, Color.WHITE, false);
        field.setSingleLine(true);
        field.setEllipsize(TextUtils.TruncateAt.END);
        field.setGravity(Gravity.CENTER_VERTICAL);
        field.setPadding(dp(18), 0, dp(18), 0);
        field.setBackground(pill(false));
        top.addView(field, new LinearLayout.LayoutParams(dp(420), dp(44)));
        showQuery();

        String[][] scopes = {{"both", "Both"}, {"tv", "TV"}, {"movie", "Film"}};
        for (int i = 0; i < scopes.length; i++) {
            final String id = scopes[i][0];
            TextView b = text(scopes[i][1], 15, Color.WHITE, true);
            b.setGravity(Gravity.CENTER);
            b.setFocusable(true);
            b.setClickable(true);
            b.setPadding(dp(16), 0, dp(16), 0);
            b.setOnFocusChangeListener((v, has) -> styleScope());
            b.setOnClickListener(v -> {
                scope = id;
                styleScope();
                stack.clear();
                current = resultsScreen;
                screenSeq++;
                focusFirstResult = false;
                main.removeCallbacks(runSearch);
                search();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40));
            lp.leftMargin = dp(i == 0 ? 20 : 8);
            top.addView(b, lp);
            scopeButtons[i] = b;
        }
        styleScope();

        status = text("", 13, TEXT_DIM, false);
        FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START);
        sp.leftMargin = dp(52);
        sp.topMargin = dp(84);
        root.addView(status, sp);

        LinearLayout detail = new LinearLayout(this);
        detail.setOrientation(LinearLayout.VERTICAL);
        FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(dp(640), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START);
        dlp.leftMargin = dp(48);
        dlp.topMargin = dp(112);
        root.addView(detail, dlp);
        dTitle = text("", 26, Color.WHITE, true);
        dTitle.setSingleLine(true);
        dTitle.setEllipsize(TextUtils.TruncateAt.END);
        detail.addView(dTitle);
        dMeta = text("", 14, Color.WHITE, false);
        dMeta.setPadding(0, dp(8), 0, 0);
        detail.addView(dMeta);
        dBadge = text("", 14, ACCENT, true);
        dBadge.setPadding(0, dp(6), 0, 0);
        detail.addView(dBadge);
        dSummary = text("", 13, TEXT_DIM, false);
        dSummary.setPadding(0, dp(6), 0, 0);
        dSummary.setMaxLines(2);
        dSummary.setEllipsize(TextUtils.TruncateAt.END);
        dSummary.setLineSpacing(0, 1.15f);
        detail.addView(dSummary);

        content = new FrameLayout(this);
        content.setClipChildren(false);
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        cp.topMargin = dp(236);
        root.addView(content, cp);
        return root;
    }

    private void styleScope() {
        String[] ids = {"both", "tv", "movie"};
        for (int i = 0; i < 3; i++) {
            TextView b = scopeButtons[i];
            boolean on = ids[i].equals(scope);
            GradientDrawable g = new GradientDrawable();
            g.setCornerRadius(dp(20));
            g.setColor(on ? Color.WHITE : TILE);
            if (b.hasFocus()) g.setStroke(dp(3), ACCENT);
            b.setBackground(g);
            b.setTextColor(on ? Color.BLACK : Color.WHITE);
        }
    }

    private GradientDrawable pill(boolean focused) {
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(22));
        g.setColor(TILE);
        g.setStroke(dp(focused ? 3 : 1), focused ? Color.WHITE : Color.rgb(70, 70, 76));
        return g;
    }

    private String query() {
        return spoken;
    }

    private void showQuery() {
        field.setText(spoken.isEmpty() ? "🎤  Press the mic on the remote and say a title" : "“" + spoken + "”");
        field.setTextColor(spoken.isEmpty() ? Color.rgb(150, 150, 150) : Color.WHITE);
    }

    /** What HaroldSession heard while this screen was in front: search for it, back at the results. */
    void voiceSearch(String heard) {
        // "Play The Muppet Christmas Carol." / "Search for The Bear please" → the title.
        spoken = heard.trim().replaceAll("[.?!]+$", "")
                .replaceAll("(?i)^(can you |could you |please )?(search( for)?|find( me)?|look( for| up)?|get( me)?|download|play|show( me)?|i want)\\s+", "")
                .replaceAll("(?i),?\\s+please$", "").trim();
        if (spoken.isEmpty()) spoken = heard.trim();
        showQuery();
        stack.clear();
        current = resultsScreen;
        screenSeq++;
        selected = null;
        focusFirstResult = true;
        main.removeCallbacks(runSearch);
        search();
    }

    /** The search screen while it's on screen (HaroldSession checks it when the mic is pressed). */
    static SearchActivity front() {
        return front;
    }

    // ── Search and results ─────────────────────────────────────────────

    private void search() {
        String q = query();
        int seq = ++searchSeq;
        if (q.isEmpty()) {
            results.clear();
            status.setText("");
            if (current == resultsScreen) showResults();
            return;
        }
        status.setText("Looking for “" + q + "”…");
        String sc = scope;
        io.execute(() -> {
            List<Result> found = new ArrayList<>();
            String err = null;
            try {
                JSONObject d = new JSONObject(http("GET", lib + "/api/search?q=" + enc(q) + "&type=" + sc, null, 30_000));
                JSONArray a = d.optJSONArray("results");
                for (int i = 0; a != null && i < a.length(); i++) found.add(fromSearch(a.getJSONObject(i)));
            } catch (Exception e) {
                err = "Search failed: " + e.getMessage();
            }
            String error = err;
            main.post(() -> {
                if (seq != searchSeq) return;
                results.clear();
                results.addAll(found);
                String what = "tv".equals(sc) ? " in TV" : "movie".equals(sc) ? " in films" : "";
                status.setText(error != null ? error
                        : found.isEmpty() ? "Nothing found for “" + q + "”" + what + ". Try saying it again."
                        : found.size() + " found" + what);
                if (current == resultsScreen) showResults();
                if (error == null && !found.isEmpty()) findStreams(seq, q, found);
            });
        });
    }

    /** Asks the hub which of our services streams each result; fills them in as the answer arrives. */
    private void findStreams(int seq, String q, List<Result> found) {
        JSONArray keys = new JSONArray();
        for (Result r : found) if (r.whereKey() != null) keys.put(r.whereKey());
        if (keys.length() == 0) return;
        io.execute(() -> {
            JSONObject where;
            try {
                String body = new JSONObject().put("q", q).put("keys", keys).toString();
                where = new JSONObject(http("POST", hub + "/api/tv/where", body, 25_000)).optJSONObject("where");
            } catch (Exception e) {
                return;   // no streaming info: the screen just doesn't mention it
            }
            if (where == null) return;
            JSONObject w = where;
            main.post(() -> {
                if (seq != searchSeq) return;
                for (Result r : found) {
                    JSONArray a = r.whereKey() != null ? w.optJSONArray(r.whereKey()) : null;
                    if (a == null) continue;
                    List<Stream> s = new ArrayList<>();
                    for (int i = 0; i < a.length(); i++) {
                        JSONObject o = a.optJSONObject(i);
                        if (o != null) s.add(new Stream(o.optString("app"), o.optString("name"), str(o, "package"), str(o, "url"), str(o, "note")));
                    }
                    r.streams = s;
                    styleChip(r);
                    if (selected == r && current == resultsScreen) setDetail(r);
                    // Its film/show screen is already open (OK pressed before the answer came): add Watch now.
                    if (screenFor == r && stack.size() == 1 && !s.isEmpty()) current.run();
                }
            });
        });
    }

    private Result fromSearch(JSONObject o) {
        Result r = new Result();
        r.type = o.optString("type");
        r.title = o.optString("title");
        r.year = o.optInt("year", 0);
        r.overview = str(o, "overview");
        String p = str(o, "poster");
        // The curator hands TMDB "original" posters (several MB); a TV row needs w342.
        r.poster = p != null ? p.replace("/t/p/original/", "/t/p/w342/") : null;
        r.rating = o.optDouble("rating", 0);
        r.runtime = o.optInt("runtime", 0);
        r.tmdbId = o.optInt("tmdbId", 0);
        r.tvdbId = o.optInt("tvdbId", 0);
        r.state = o.optString("libraryState", "new");
        r.hasFile = o.optBoolean("hasFile", false);
        r.episodeCount = o.optInt("episodeCount", 0);
        r.episodeFileCount = o.optInt("episodeFileCount", 0);
        r.sonarrId = o.isNull("sonarrId") || o.optInt("sonarrId", 0) == 0 ? null : o.optInt("sonarrId");
        r.radarrId = o.isNull("radarrId") || o.optInt("radarrId", 0) == 0 ? null : o.optInt("radarrId");
        JSONArray g = o.optJSONArray("genres");
        r.genre = g != null && g.length() > 0 ? g.optString(0) : null;
        return r;
    }

    private void showResults() {
        content.removeAllViews();
        if (query().isEmpty()) {
            setDetail(null);
            dTitle.setText("Search and download");
            dMeta.setText("Press the mic on the remote and say a film or show. OK on a result adds it to Radarr or Sonarr and lets you choose what to get.");
            loadDownloads();
            return;
        }
        if (results.isEmpty()) {
            setDetail(null);
            return;
        }
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        hs.setClipToPadding(false);
        LinearLayout line = new LinearLayout(this);
        line.setOrientation(LinearLayout.HORIZONTAL);
        line.setPadding(dp(48), dp(14), dp(48), dp(20));
        line.setClipToPadding(false);
        line.setClipChildren(false);
        hs.addView(line);
        View target = null, first = null;
        for (Result r : results) {
            View card = resultCard(r);
            line.addView(card);
            if (first == null) first = card;
            if (selected != null && selected.key().equals(r.key())) target = card;
        }
        content.addView(hs, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        View t = target != null ? target : first;
        if (focusFirstResult || !hasFocusInTop()) {
            // Search pressed on the keyboard, or coming Back from a film/show: focus goes to the cards.
            focusFirstResult = false;
            t.requestFocus();
        } else {
            // Still typing (or on Both/TV/Film): leave focus there, preview the first result.
            setDetail(target != null ? selected : results.get(0));
        }
    }

    private View resultCard(Result r) {
        int w = dp(118), h = dp(177);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setFocusable(true);
        card.setClickable(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, dp(18), 0);
        card.setLayoutParams(lp);

        FrameLayout art = new FrameLayout(this);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(8));
        bg.setColor(TILE);
        art.setBackground(bg);
        art.setClipToOutline(true);
        art.setLayoutParams(new LinearLayout.LayoutParams(w, h));
        TextView ph = text(r.title, 13, Color.rgb(140, 140, 140), true);
        ph.setGravity(Gravity.CENTER);
        ph.setPadding(dp(8), 0, dp(8), 0);
        art.addView(ph, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        ImageView img = new ImageView(this);
        img.setScaleType(ImageView.ScaleType.CENTER_CROP);
        art.addView(img, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        TextView c = text("", 11, Color.WHITE, true);
        c.setPadding(dp(6), dp(2), dp(6), dp(2));
        FrameLayout.LayoutParams chp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START);
        chp.setMargins(dp(6), dp(6), dp(6), 0);
        art.addView(c, chp);
        r.chipView = c;
        styleChip(r);
        GradientDrawable ring = new GradientDrawable();
        ring.setCornerRadius(dp(8));
        ring.setStroke(dp(3), Color.WHITE);
        ring.setColor(Color.TRANSPARENT);
        View focusRing = new View(this);
        focusRing.setBackground(ring);
        focusRing.setVisibility(View.INVISIBLE);
        art.addView(focusRing, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        card.addView(art);

        TextView title = text(r.title, 13, Color.rgb(220, 220, 220), true);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setPadding(dp(2), dp(8), dp(2), 0);
        card.addView(title);
        TextView sub = text((r.year > 0 ? r.year + " · " : "") + ("tv".equals(r.type) ? "TV" : "Film"), 12, TEXT_DIM, false);
        sub.setPadding(dp(2), dp(2), dp(2), 0);
        card.addView(sub);

        card.setOnFocusChangeListener((v, has) -> {
            focusRing.setVisibility(has ? View.VISIBLE : View.INVISIBLE);
            title.setTextColor(has ? Color.WHITE : Color.rgb(220, 220, 220));
            View row = (View) v.getParent();
            v.animate().scaleX(has ? 1.06f : 1f).scaleY(has ? 1.06f : 1f).setDuration(140)
                    .setUpdateListener(a -> row.invalidate()).start();
            if (has) {
                selected = r;
                setDetail(r);
            }
        });
        card.setOnClickListener(v -> {
            selected = r;
            selectedSeason = -1;
            if ("tv".equals(r.type)) go(() -> showScreen(r));
            else go(() -> movieScreen(r));
        });
        if (r.poster != null) {
            fetch(r.poster, 236, 354, bm -> {
                if (bm != null) {
                    img.setImageBitmap(bm);
                    ph.setVisibility(View.GONE);
                }
            });
        }
        return card;
    }

    private static String chip(Result r) {
        switch (r.state) {
            case "complete": return "In library";
            case "partial": return r.episodeFileCount + " of " + r.episodeCount;
            case "monitored-empty": return "Wanted";
            default: return null;
        }
    }

    /** The card's corner label: the library state if it's ours, else the first service that streams it. */
    private void styleChip(Result r) {
        TextView c = r.chipView;
        if (c == null) return;
        String inLib = chip(r);
        String s = null;
        List<Stream> on = services(r);
        if (inLib == null && !on.isEmpty()) s = on.get(0).name + (on.size() > 1 ? " +" + (on.size() - 1) : "");
        String label = inLib != null ? inLib : s;
        c.setVisibility(label != null ? View.VISIBLE : View.GONE);
        if (label == null) return;
        c.setText(label);
        GradientDrawable cb = new GradientDrawable();
        cb.setCornerRadius(dp(4));
        cb.setColor("complete".equals(r.state) ? Color.argb(220, 40, 110, 50)
                : inLib == null ? Color.argb(225, 30, 80, 150) : Color.argb(200, 0, 0, 0));
        c.setBackground(cb);
    }

    /** The streaming services that have it (Plex, our own copy, is the library badge's business). */
    private static List<Stream> services(Result r) {
        List<Stream> on = new ArrayList<>();
        for (int i = 0; r.streams != null && i < r.streams.size(); i++) if (!r.streams.get(i).plex()) on.add(r.streams.get(i));
        return on;
    }

    private static String streamNames(Result r) {
        List<String> n = new ArrayList<>();
        for (Stream s : services(r)) n.add(s.name);
        return TextUtils.join(", ", n);
    }

    private void setDetail(Result r) {
        if (r == null) {
            dTitle.setText("");
            dMeta.setText("");
            dBadge.setText("");
            dSummary.setText("");
            return;
        }
        dTitle.setText(r.title);
        List<String> meta = new ArrayList<>();
        meta.add("tv".equals(r.type) ? "TV" : "Film");
        if (r.year > 0) meta.add(String.valueOf(r.year));
        if (r.runtime > 0) meta.add("tv".equals(r.type) ? r.runtime + " min episodes" : runtime(r.runtime));
        if (r.genre != null) meta.add(r.genre);
        if (r.rating > 0) meta.add(String.format(Locale.UK, "★ %.1f", r.rating));
        dMeta.setText(TextUtils.join("  ·  ", meta));
        String b = badge(r);
        if (r.streams != null) {
            if (!services(r).isEmpty()) b += "  ·  Streaming on " + streamNames(r);
            else if (r.streams.isEmpty()) b += "  ·  Not on your services";   // (ours in Plex: the badge says so)
        }
        dBadge.setText(b);
        dSummary.setText(r.overview != null ? r.overview : "");
    }

    private static String badge(Result r) {
        switch (r.state) {
            case "complete": return "In the library";
            case "partial": return "In the library, " + r.episodeFileCount + " of " + r.episodeCount + " episodes";
            case "monitored-empty": return "Wanted, nothing downloaded yet";
            default: return "Not in the library";
        }
    }

    // ── Downloading now (nothing typed) ────────────────────────────────

    private void loadDownloads() {
        int seq = screenSeq;
        io.execute(() -> {
            List<String[]> rows = new ArrayList<>();
            String err = null;
            try {
                JSONObject d = new JSONObject(http("GET", lib + "/api/activity", null, 20_000));
                JSONArray t = d.optJSONArray("torrents");
                for (int i = 0; t != null && i < t.length(); i++) {
                    JSONObject o = t.getJSONObject(i);
                    if (!o.optBoolean("isDownloading", false) && !o.optBoolean("isPaused", false)) continue;
                    String name = o.optString("name");
                    if (name.matches("[0-9a-f]{40}")) name = "Starting a download";
                    int pct = (int) Math.round(o.optDouble("progress", 0) * 100);
                    long eta = o.optLong("eta", 0);
                    String line = pct + "%  ·  " + o.optString("stateLabel", "");
                    if (eta > 0 && eta < 8_640_000) line += "  ·  " + duration(eta) + " left";
                    rows.add(new String[]{name, line});
                }
            } catch (Exception e) {
                err = "Can't reach the library (" + e.getMessage() + ")";
            }
            String error = err;
            main.post(() -> {
                if (seq != screenSeq || current != resultsScreen || !query().isEmpty()) return;
                content.removeAllViews();
                LinearLayout list = newList(error != null ? error
                        : rows.isEmpty() ? "Nothing downloading right now" : "Downloading now");
                for (int i = 0; i < Math.min(rows.size(), 8); i++) infoRow(list, rows.get(i)[0], rows.get(i)[1]);
            });
        });
    }

    // ── A film ──────────────────────────────────────────────────────────

    private void movieScreen(Result r) {
        screenFor = r;
        setDetail(r);
        content.removeAllViews();
        boolean streams = r.streams != null && !r.streams.isEmpty();
        if (r.radarrId == null) {
            // Nothing is added until it's asked for: browsing a result never touches Radarr.
            LinearLayout list = newList(streams ? "Watch now" : "Not in the library yet");
            View watch = watchRows(list, r);
            if (watch != null) subHeading(list, "Not in the library yet");
            View add = actionRow(list, "Add to Radarr and find releases", "Then let Radarr choose, or pick a release yourself",
                    (row, sub) -> addToLibrary(r, sub, () -> movieScreen(r)));
            (watch != null ? watch : add).requestFocus();
            return;
        }
        LinearLayout list = newList(streams ? "Watch now" : "Get it");
        View watch = watchRows(list, r);
        if (watch != null) subHeading(list, "Get it");
        int id = r.radarrId;
        View auto = actionRow(list, "Let Radarr choose", "Searches the indexers and takes the best release for the profile",
                (row, sub) -> call(sub, "Asking Radarr…", "POST", "/api/trigger-search",
                        json("type", "movie", "id", id), 60_000, "Radarr is searching — it'll arrive in Plex when it's done."));
        (watch != null ? watch : auto).requestFocus();
        releases(list, "movie:" + id, "/api/releases/movie/" + id, rel -> json("kind", "movie", "guid", rel.optString("guid"),
                "indexerId", rel.optInt("indexerId"), "movieId", id));
    }

    /** "Watch on Netflix" etc., one per service that streams it. Returns the first row (to focus), or null. */
    private View watchRows(LinearLayout list, Result r) {
        if (r.streams == null || r.streams.isEmpty()) return null;
        View first = null;
        for (Stream s : r.streams) {
            String what = s.plex() ? "Play on Plex" : "Watch on " + s.name;
            String how = s.plex() ? (s.note != null ? "Opens Plex on " + s.note + ", where you are in " + r.title : "Opens Plex on " + r.title)
                    : s.url != null ? "Opens " + s.name + " on " + r.title : "Opens " + s.name + " — search for it there";
            View row = actionRow(list, what, how, (v, sub) -> openStream(s, sub));
            if (first == null) first = row;
        }
        return first;
    }

    /** Opens the app on the title's page, the way Up Next opens a Picked-for-you card. */
    private void openStream(Stream s, TextView sub) {
        try {
            Intent i;
            if (s.url == null) {
                i = s.pkg != null ? getPackageManager().getLeanbackLaunchIntentForPackage(s.pkg) : null;
                if (i == null && s.pkg != null) i = getPackageManager().getLaunchIntentForPackage(s.pkg);
                if (i == null) throw new ActivityNotFoundException();
            } else {
                i = new Intent(Intent.ACTION_VIEW, Uri.parse(s.url));
                if (s.pkg != null) i.setPackage(s.pkg);
                // Netflix ignores a title link from another app unless it carries source=30 (see OpenActivity).
                if ("com.netflix.ninja".equals(s.pkg)) i.putExtra("source", "30");
                // Plex in a fresh task, or Android may rebuild it from the link that first opened its task.
                if (s.plex()) i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK);
            }
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (ActivityNotFoundException | SecurityException e) {
            sub.setText("Couldn't open " + s.name + " on this TV");
            sub.setTextColor(BAD);
        }
    }

    private void subHeading(LinearLayout list, String s) {
        TextView h = text(s, 17, Color.WHITE, true);
        h.setPadding(dp(2), dp(18), 0, dp(10));
        list.addView(h);
    }

    /** Adds a film to Radarr or a show to Sonarr (the web page's "Add to library": Compact HEVC, no search). */
    private void addToLibrary(Result r, TextView sub, Runnable then) {
        if (sub.getTag() != null) return;
        sub.setTag("busy");
        boolean tv = "tv".equals(r.type);
        sub.setText("Adding to " + (tv ? "Sonarr" : "Radarr") + "…");
        sub.setTextColor(TEXT_DIM);
        int seq = screenSeq;
        io.execute(() -> {
            try {
                JSONObject body = new JSONObject().put("type", tv ? "tv" : "movie").put("qualityProfileId", QUALITY_PROFILE)
                        .put("rootFolderPath", tv ? "/data/TV" : "/data/Movies").put("title", r.title);
                if (r.tmdbId != 0) body.put("tmdbId", r.tmdbId);
                if (r.tvdbId != 0) body.put("tvdbId", r.tvdbId);
                if (r.year > 0) body.put("year", r.year);
                JSONObject a = new JSONObject(http("POST", lib + "/api/add", body.toString(), 60_000));
                int id = a.optInt("id");
                if (id == 0) throw new Exception("no id came back");
                main.post(() -> {
                    if (tv) r.sonarrId = id;
                    else r.radarrId = id;
                    r.state = "monitored-empty";
                    if (seq == screenSeq) then.run();
                });
            } catch (Exception e) {
                main.post(() -> {
                    sub.setTag(null);
                    sub.setText("Couldn't add it: " + e.getMessage() + "  (OK to try again)");
                    sub.setTextColor(BAD);
                });
            }
        });
    }

    // ── A show ──────────────────────────────────────────────────────────

    private void showScreen(Result r) {
        screenFor = r;
        setDetail(r);
        content.removeAllViews();
        boolean streams = r.streams != null && !r.streams.isEmpty();
        if (r.sonarrId == null) {
            LinearLayout list = newList(streams ? "Watch now" : "Not in the library yet");
            View watch = watchRows(list, r);
            if (watch != null) subHeading(list, "Not in the library yet");
            View add = actionRow(list, "Add to Sonarr and show the seasons", "Nothing downloads until you choose a season or episode",
                    (row, sub) -> addToLibrary(r, sub, () -> showScreen(r)));
            (watch != null ? watch : add).requestFocus();
            return;
        }
        LinearLayout list = newList(streams ? "Watch now" : "Seasons");
        View watch = watchRows(list, r);
        if (watch != null) {
            subHeading(list, "Seasons");
            watch.requestFocus();
        }
        int seq = screenSeq;
        int sid = r.sonarrId;
        View wait = infoRow(list, "Loading the episodes…", null);
        io.execute(() -> {
            try {
                JSONObject d = new JSONObject(http("GET", lib + "/api/episodes?seriesId=" + sid, null, 30_000));
                JSONArray seasons = d.optJSONArray("seasons");
                List<JSONObject> ordered = new ArrayList<>();
                for (int i = 0; seasons != null && i < seasons.length(); i++) ordered.add(seasons.getJSONObject(i));
                // Specials last.
                ordered.sort((a, b) -> {
                    int x = a.optInt("seasonNumber"), y = b.optInt("seasonNumber");
                    return x == 0 ? 1 : y == 0 ? -1 : Integer.compare(x, y);
                });
                main.post(() -> {
                    if (seq != screenSeq) return;
                    list.removeView(wait);
                    if (ordered.isEmpty()) {
                        infoRow(list, "Sonarr doesn't list any episodes yet", "Try again in a minute — it may still be fetching them.");
                        return;
                    }
                    View focus = null;
                    for (JSONObject s : ordered) {
                        int n = s.optInt("seasonNumber");
                        JSONObject c = s.optJSONObject("counts");
                        int have = c != null ? c.optInt("have") : 0, missing = c != null ? c.optInt("missing") : 0;
                        int unaired = c != null ? c.optInt("unaired") : 0, total = c != null ? c.optInt("total") : 0;
                        String line;
                        if (total == 0) line = "No episodes listed";
                        else if (missing == 0 && unaired == 0) line = "All " + total + " in the library";
                        else {
                            line = have + " of " + total + " in the library";
                            if (missing > 0) line += "  ·  " + missing + " missing";
                            if (unaired > 0) line += "  ·  " + unaired + " not out yet";
                        }
                        if (s.optBoolean("searching")) line += "  ·  searching now";
                        View row = actionRow(list, n == 0 ? "Specials" : "Season " + n, line,
                                (v, sub) -> {
                                    selectedSeason = n;
                                    go(() -> seasonScreen(r, sid, s));
                                });
                        if (focus == null || n == selectedSeason) focus = row;
                    }
                    // Watch now keeps focus, unless we're coming Back from a season.
                    if (watch == null || selectedSeason >= 0) focus.requestFocus();
                });
            } catch (Exception e) {
                main.post(() -> {
                    if (seq == screenSeq) setText(wait, "Couldn't load the episodes: " + e.getMessage(), null);
                });
            }
        });
    }

    private void seasonScreen(Result r, int sid, JSONObject season) {
        int n = season.optInt("seasonNumber");
        String name = n == 0 ? "Specials" : "Season " + n;
        setDetail(r);
        dBadge.setText(name);
        content.removeAllViews();
        LinearLayout list = newList(name);
        JSONObject c = season.optJSONObject("counts");
        int missing = c != null ? c.optInt("missing") : 0;
        View first = null;
        if (missing > 0) {
            first = actionRow(list, "Get the " + missing + " missing episode" + (missing == 1 ? "" : "s"),
                    "Sonarr searches for each and takes the best release",
                    (row, sub) -> call(sub, "Asking Sonarr…", "POST", "/api/season-search",
                            json("seriesId", sid, "seasonNumber", n), 60_000,
                            "Sonarr is searching — episodes arrive in Plex one by one."));
        }
        View packs = actionRow(list, "Choose a season pack…", "The whole season in one download, from the indexers",
                (row, sub) -> go(() -> releaseScreen(r, name + " · season packs", "season:" + sid + ":" + n,
                        "/api/releases/season/" + sid + "/" + n,
                        rel -> json("kind", "tv", "guid", rel.optString("guid"), "indexerId", rel.optInt("indexerId"),
                                "seriesId", sid, "seasonNumber", n))));
        if (first == null) first = packs;
        JSONArray eps = season.optJSONArray("episodes");
        for (int i = 0; eps != null && i < eps.length(); i++) {
            JSONObject e = eps.optJSONObject(i);
            int eid = e.optInt("id");
            String code = "E" + e.optInt("episodeNumber");
            String title = code + "   " + e.optString("title", "");
            String state = e.optString("state");
            if ("have".equals(state)) {
                infoRow(list, title, "In the library");
            } else if ("unaired".equals(state)) {
                String air = e.optString("airDateUtc", "");
                infoRow(list, title, air.length() >= 10 ? "Not out yet · " + air.substring(0, 10) : "Not out yet");
            } else {
                String sxe = String.format(Locale.UK, "S%02dE%02d", n, e.optInt("episodeNumber"));
                actionRow(list, title, e.optBoolean("searching") ? "Missing · searching now" : "Missing · OK to get it",
                        (row, sub) -> grabEpisode(r, sid, eid, sxe, sub));
            }
        }
        first.requestFocus();
    }

    /** The web page's "Grab" on an episode: a good single is taken straight away, otherwise choose a release. */
    private void grabEpisode(Result r, int sid, int eid, String sxe, TextView sub) {
        sub.setText("Looking for " + sxe + "… (up to a minute)");
        sub.setTextColor(TEXT_DIM);
        int seq = screenSeq;
        io.execute(() -> {
            try {
                JSONObject a = new JSONObject(http("POST", lib + "/api/episode-grab", json("episodeId", eid), 150_000));
                main.post(() -> {
                    if (seq != screenSeq) return;
                    if (a.optBoolean("grabbed")) {
                        String via = a.optString("indexer", "");
                        int seeds = a.optInt("seeders", 0);
                        sub.setText("✓ Downloading" + (via.isEmpty() ? "" : " · " + via) + (seeds > 0 ? " · " + seeds + " seeds" : ""));
                        sub.setTextColor(GOOD);
                    } else if (a.optBoolean("needsPicker")) {
                        sub.setText("No good single on its own — choose a release");
                        sub.setTextColor(ACCENT);
                        go(() -> releaseScreen(r, sxe, "episode:" + eid, "/api/releases/episode/" + eid,
                                rel -> json("kind", "tv", "guid", rel.optString("guid"), "indexerId", rel.optInt("indexerId"),
                                        "episodeId", eid)));
                    } else {
                        sub.setText("Not got: " + a.optString("reason", "nothing suitable"));
                        sub.setTextColor(BAD);
                    }
                });
            } catch (Exception e) {
                main.post(() -> {
                    if (seq != screenSeq) return;
                    sub.setText("Failed: " + e.getMessage());
                    sub.setTextColor(BAD);
                });
            }
        });
    }

    private void releaseScreen(Result r, String heading, String cacheKey, String path, GrabBody grab) {
        setDetail(r);
        dBadge.setText(heading);
        content.removeAllViews();
        LinearLayout list = newList(heading);
        releases(list, cacheKey, path, grab);
    }

    // ── Release lists ──────────────────────────────────────────────────

    interface GrabBody {
        String body(JSONObject release);
    }

    interface RowAction {
        void run(View row, TextView sub);
    }

    private void releases(LinearLayout list, String cacheKey, String path, GrabBody grab) {
        JSONArray cached = releaseCache.get(cacheKey);
        if (cached != null) {
            fillReleases(list, cached, grab);
            return;
        }
        View wait = infoRow(list, "Searching the indexers…", "This can take up to a minute");
        int seq = screenSeq;
        io.execute(() -> {
            try {
                JSONObject d = new JSONObject(http("GET", lib + path, null, 150_000));
                JSONArray rel = d.optJSONArray("releases");
                JSONArray found = rel != null ? rel : new JSONArray();
                main.post(() -> {
                    releaseCache.put(cacheKey, found);
                    if (seq != screenSeq) return;
                    list.removeView(wait);
                    fillReleases(list, found, grab);
                });
            } catch (Exception e) {
                main.post(() -> {
                    if (seq == screenSeq) setText(wait, "The indexer search failed", e.getMessage());
                });
            }
        });
    }

    private void fillReleases(LinearLayout list, JSONArray all, GrabBody grab) {
        List<JSONObject> ok = new ArrayList<>(), rejected = new ArrayList<>();
        for (int i = 0; i < all.length(); i++) {
            JSONObject o = all.optJSONObject(i);
            if (o == null) continue;
            (o.optBoolean("rejected") ? rejected : ok).add(o);
        }
        // Same "best fit" order as the web picker: acceptable first, then most seeders.
        ok.sort((a, b) -> Integer.compare(b.optInt("seeders"), a.optInt("seeders")));
        rejected.sort((a, b) -> Integer.compare(b.optInt("seeders"), a.optInt("seeders")));
        List<JSONObject> show = ok.isEmpty() ? rejected : ok;
        boolean focusFirst = !hasFocusedRow(list);
        if (all.length() == 0) {
            infoRow(list, "No releases found", "The indexers had nothing for this. Try again later, or a season pack.");
            return;
        }
        if (ok.isEmpty()) infoRow(list, "Nothing fits the quality profile", "These were all rejected; they can still be taken.");
        View first = null;
        for (int i = 0; i < Math.min(show.size(), MAX_RELEASES); i++) {
            JSONObject rel = show.get(i);
            View row = actionRow(list, releaseLine(rel), releaseDetail(rel), (v, sub) -> grabRelease(rel, grab, sub));
            if (rel.optBoolean("rejected")) row.setAlpha(0.6f);
            if (first == null) first = row;
        }
        if (!ok.isEmpty() && !rejected.isEmpty()) {
            infoRow(list, rejected.size() + " more rejected by the quality profile", "Pick them on harold.local/library if you need one.");
        }
        if (focusFirst && first != null) first.requestFocus();
    }

    private boolean hasFocusInTop() {
        for (TextView b : scopeButtons) if (b.hasFocus()) return true;
        return false;
    }

    private boolean hasFocusedRow(ViewGroup list) {
        View f = getCurrentFocus();
        while (f != null) {
            if (f == list) return true;
            f = f.getParent() instanceof View ? (View) f.getParent() : null;
        }
        return false;
    }

    private static String releaseLine(JSONObject r) {
        List<String> p = new ArrayList<>();
        String q = r.optString("quality", "");
        if (!q.isEmpty() && !"Unknown".equalsIgnoreCase(q)) p.add(q);
        String codec = r.optString("codec", "");
        if (!codec.isEmpty()) p.add(codec);
        double gb = r.optDouble("sizeGB", r.optLong("size", 0) / 1e9);
        p.add(gb >= 1 ? String.format(Locale.UK, "%.1f GB", gb) : String.format(Locale.UK, "%d MB", Math.round(gb * 1024)));
        p.add(String.format(Locale.UK, "%,d seeds", r.optInt("seeders")));
        String pack = r.optString("packType", "");
        if ("complete".equals(pack)) p.add("complete series");
        else if ("season".equals(pack)) p.add("season pack");
        return TextUtils.join("  ·  ", p);
    }

    private static String releaseDetail(JSONObject r) {
        List<String> p = new ArrayList<>();
        p.add(r.optString("title"));
        String ix = r.optString("indexer", "");
        if (!ix.isEmpty()) p.add(ix);
        int days = r.optInt("ageDays", 0), hours = r.optInt("ageHours", 0);
        if (days > 0) p.add(days + (days == 1 ? " day old" : " days old"));
        else if (hours > 0) p.add(hours + " h old");
        JSONArray rej = r.optJSONArray("rejections");
        if (r.optBoolean("rejected") && rej != null && rej.length() > 0) p.add("rejected: " + rej.optString(0));
        return TextUtils.join("  ·  ", p);
    }

    private void grabRelease(JSONObject rel, GrabBody grab, TextView sub) {
        call(sub, "Sending it to the downloader…", "POST", "/api/grab", grab.body(rel), 90_000, "✓ Downloading");
    }

    /** POST/GET an action and show how it went on the row's second line. */
    private void call(TextView sub, String working, String method, String path, String body, int timeout, String done) {
        if (sub.getTag() != null) return;   // "busy" or "done": a second press does nothing
        sub.setTag("busy");
        sub.setText(working);
        sub.setTextColor(TEXT_DIM);
        io.execute(() -> {
            try {
                http(method, lib + path, body, timeout);
                main.post(() -> {
                    sub.setTag("done");
                    sub.setText(done);
                    sub.setTextColor(GOOD);
                });
            } catch (Exception e) {
                main.post(() -> {
                    sub.setTag(null);
                    sub.setText("Failed: " + e.getMessage() + "  (OK to try again)");
                    sub.setTextColor(BAD);
                });
            }
        });
    }

    // ── List views ─────────────────────────────────────────────────────

    private LinearLayout newList(String heading) {
        ScrollView sv = new ScrollView(this);
        sv.setVerticalScrollBarEnabled(false);
        sv.setClipToPadding(false);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(dp(48), dp(6), dp(48), dp(120));
        list.setClipToPadding(false);
        list.setClipChildren(false);
        TextView h = text(heading, 17, Color.WHITE, true);
        h.setPadding(dp(2), 0, 0, dp(10));
        list.addView(h);
        sv.addView(list);
        content.addView(sv, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return list;
    }

    private void setHeading(LinearLayout list, String s) {
        ((TextView) list.getChildAt(0)).setText(s);
    }

    private View infoRow(LinearLayout list, String primary, String secondary) {
        LinearLayout row = rowShell(false);
        TextView a = text(primary, 15, Color.rgb(200, 200, 200), false);
        a.setSingleLine(true);
        a.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(a);
        TextView b = text(secondary != null ? secondary : "", 12, TEXT_DIM, false);
        b.setSingleLine(true);
        b.setEllipsize(TextUtils.TruncateAt.END);
        b.setPadding(0, dp(4), 0, 0);
        b.setVisibility(secondary != null ? View.VISIBLE : View.GONE);
        row.addView(b);
        list.addView(row);
        return row;
    }

    private void setText(View row, String primary, String secondary) {
        ViewGroup g = (ViewGroup) row;
        ((TextView) g.getChildAt(0)).setText(primary);
        TextView b = (TextView) g.getChildAt(1);
        b.setText(secondary != null ? secondary : "");
        b.setVisibility(secondary != null ? View.VISIBLE : View.GONE);
    }

    private View actionRow(LinearLayout list, String primary, String secondary, RowAction action) {
        LinearLayout row = rowShell(true);
        TextView a = text(primary, 15, Color.WHITE, true);
        a.setSingleLine(true);
        a.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(a);
        TextView b = text(secondary, 12, TEXT_DIM, false);
        b.setSingleLine(true);
        b.setEllipsize(TextUtils.TruncateAt.MARQUEE);
        b.setMarqueeRepeatLimit(-1);
        b.setPadding(0, dp(4), 0, 0);
        row.addView(b);
        row.setOnFocusChangeListener((v, has) -> {
            v.setBackground(rowBg(true, has));
            b.setSelected(has);   // long release names scroll while focused
            if (has) {
                ScrollView sv = (ScrollView) list.getParent();
                int y = v.getTop() - dp(60);
                sv.smoothScrollTo(0, Math.max(0, y));
            }
        });
        row.setOnClickListener(v -> action.run(v, b));
        list.addView(row);
        return row;
    }

    private LinearLayout rowShell(boolean focusable) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(14), dp(9), dp(14), dp(9));
        row.setFocusable(focusable);
        row.setClickable(focusable);
        row.setBackground(rowBg(focusable, false));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(860), ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(6);
        row.setLayoutParams(lp);
        return row;
    }

    private GradientDrawable rowBg(boolean focusable, boolean focused) {
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(8));
        g.setColor(focused ? Color.rgb(52, 52, 58) : focusable ? TILE : Color.rgb(20, 20, 23));
        if (focused) g.setStroke(dp(3), Color.WHITE);
        return g;
    }

    // ── HTTP and images ────────────────────────────────────────────────

    interface BitmapCallback {
        void done(Bitmap bm);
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
                byte[] b = bytes(url);
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(b, 0, b.length, bounds);
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inSampleSize = 1;
                while (bounds.outWidth / (o.inSampleSize * 2) >= w && bounds.outHeight / (o.inSampleSize * 2) >= h) {
                    o.inSampleSize *= 2;
                }
                o.inPreferredConfig = Bitmap.Config.RGB_565;
                bm = BitmapFactory.decodeByteArray(b, 0, b.length, o);
                if (bm != null) images.put(url, bm);
            } catch (Exception ignored) {
                // the title placeholder stays
            }
            Bitmap result = bm;
            main.post(() -> cb.done(result));
        });
    }

    private static byte[] bytes(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(5000);
        c.setReadTimeout(15000);
        try (InputStream in = c.getInputStream()) {
            return readAll(in);
        } finally {
            c.disconnect();
        }
    }

    /** One call to the curator. A failure carries the curator's own message (FastAPI's "detail"). */
    private static String http(String method, String url, String body, int timeout) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(6000);
        c.setReadTimeout(timeout);
        c.setRequestMethod(method);
        if (body != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            try (OutputStream out = c.getOutputStream()) {
                out.write(body.getBytes("UTF-8"));
            }
        }
        try {
            int code = c.getResponseCode();
            if (code >= 400) {
                String msg = "HTTP " + code;
                InputStream es = c.getErrorStream();
                if (es != null) {
                    String t = new String(readAll(es), "UTF-8");
                    try {
                        Object detail = new JSONObject(t).opt("detail");
                        if (detail != null) msg = String.valueOf(detail);
                    } catch (Exception notJson) {
                        if (!t.isEmpty()) msg = t.length() > 120 ? t.substring(0, 120) : t;
                    }
                }
                throw new Exception(msg);
            }
            try (InputStream in = c.getInputStream()) {
                return new String(readAll(in), "UTF-8");
            }
        } catch (java.net.SocketTimeoutException e) {
            throw new Exception("no answer in time");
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

    private static String json(Object... kv) {
        try {
            JSONObject o = new JSONObject();
            for (int i = 0; i + 1 < kv.length; i += 2) o.put((String) kv[i], kv[i + 1]);
            return o.toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    private static String str(JSONObject o, String k) {
        if (o.isNull(k)) return null;
        String s = o.optString(k, "");
        return s.isEmpty() || "null".equals(s) ? null : s;
    }

    private static String runtime(int min) {
        return min >= 60 ? (min / 60) + "h " + (min % 60 > 0 ? (min % 60) + "m" : "") : min + "m";
    }

    private static String duration(long s) {
        if (s >= 3600) return (s / 3600) + " h " + ((s % 3600) / 60) + " min";
        if (s >= 60) return (s / 60) + " min";
        return s + " s";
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
