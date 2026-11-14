package com.gathin.tvhome;

import android.content.ContentResolver;
import android.content.Context;
import android.database.ContentObserver;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Wallpapers that another app on the TV provides (config.xml wallpaper_provider), copied into the launcher's own
 * files so WallpaperPlayer can play them like a theme's. The launcher has no INTERNET permission; the providing app
 * does the fetching and drawing, and this only copies finished pictures across a content provider.
 *
 * Files are named NN-NAME (NN the provider's order), so the copy sorts the way the provider listed them.
 */
final class ProviderWallpapers {
    interface Listener {
        void onPictures(List<File> pictures);
    }

    private static final String TAG = "TvHome.ProviderWall";
    private final Context context;
    private final String authority;
    private final File dir;
    private final ExecutorService copier = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private ContentObserver observer;
    private boolean syncing, again;

    ProviderWallpapers(Context context, String authority) {
        this.context = context.getApplicationContext();
        this.authority = authority;
        dir = new File(this.context.getFilesDir(), "provider-wallpapers");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
    }

    static String authority(Context context) {
        String a = context.getString(R.string.wallpaper_provider).trim();
        return a.isEmpty() ? null : a;
    }

    /** The pictures copied last time, in order: what Home opens with before the provider has answered. */
    List<File> cached() {
        return WallpaperRotation.images(dir);
    }

    /** Copies the provider's current pictures in the background, then tells the listener on the main thread. */
    void sync(Listener listener) {
        if (syncing) {
            again = true;
            return;
        }
        syncing = true;
        copier.execute(() -> {
            List<File> got = null;
            try {
                got = copy();
            } catch (Exception e) {
                Log.w(TAG, "Couldn't read " + authority + ": " + e);
            }
            List<File> result = got;
            main.post(() -> {
                syncing = false;
                if (result != null) listener.onPictures(result);
                if (again) {
                    again = false;
                    sync(listener);
                }
            });
        });
    }

    /** Listens for the provider's change notices while Home is visible (new pictures arrive after it refreshes). */
    void watch(Listener listener) {
        if (observer != null) return;
        observer = new ContentObserver(main) {
            @Override
            public void onChange(boolean selfChange) {
                sync(listener);
            }
        };
        try {
            context.getContentResolver().registerContentObserver(Uri.parse("content://" + authority + "/list"), false, observer);
        } catch (SecurityException e) {
            observer = null;
        }
    }

    void unwatch() {
        if (observer == null) return;
        context.getContentResolver().unregisterContentObserver(observer);
        observer = null;
    }

    void close() {
        unwatch();
        copier.shutdownNow();
    }

    /** null when the provider isn't there (app not installed): leave whatever is showing alone. */
    private List<File> copy() throws Exception {
        ContentResolver cr = context.getContentResolver();
        List<String> names = new ArrayList<>();
        try (Cursor c = cr.query(Uri.parse("content://" + authority + "/list"), new String[]{"name"}, null, null, null)) {
            if (c == null) return null;
            int col = c.getColumnIndex("name");
            while (col >= 0 && c.moveToNext() && names.size() < 99) {
                String n = c.getString(col);
                if (n != null && n.matches("[A-Za-z0-9._-]{1,80}") && !n.startsWith(".")) names.add(n);
            }
        }
        Set<String> want = new HashSet<>();
        for (int i = 0; i < names.size(); i++) {
            String file = String.format(Locale.ROOT, "%02d-%s", i + 1, names.get(i));
            want.add(file);
            File f = new File(dir, file);
            if (f.isFile() && f.length() > 0) continue;
            File tmp = new File(dir, file + ".part");
            try (InputStream in = cr.openInputStream(Uri.parse("content://" + authority + "/image/" + names.get(i)));
                 OutputStream out = new FileOutputStream(tmp)) {
                if (in == null) continue;
                byte[] buf = new byte[65536];
                int n;
                long total = 0;
                while ((n = in.read(buf)) > 0 && (total += n) <= 10 * 1024 * 1024) out.write(buf, 0, n);
            } catch (Exception e) {
                Log.w(TAG, "Skipping " + names.get(i) + ": " + e);
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                continue;
            }
            if (!tmp.renameTo(f)) //noinspection ResultOfMethodCallIgnored
                tmp.delete();
        }
        File[] all = dir.listFiles();
        for (int i = 0; all != null && i < all.length; i++) {
            //noinspection ResultOfMethodCallIgnored
            if (!want.contains(all[i].getName())) all[i].delete();
        }
        return WallpaperRotation.images(dir);
    }
}
