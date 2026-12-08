package tv.dumbtv.home;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Top Shelf: what each app says you are watching, and the titles you pinned.
 *
 * Apps built with Amazon's Fire TV Integration SDK hand their Continue Watching list to the
 * SDK, which uploads it to Amazon and also writes it to the system log under the tag
 * {@code FTVIntegrationSDK}. This reads that log (READ_LOGS, granted over adb) and keeps the
 * latest list per app in {@code shelf.json}, so the shelf survives a reboot. Pins are copies of
 * entries the person chose to keep, with their picture saved next to them.
 *
 * <p>Apps without that SDK still say what they play through their media session; {@link Recorder}
 * hands those titles to {@link #played}, kept per app as the shelf's Recently watched.
 */
final class Shelf {
    static final class Entry {
        String pkg, id, title, subtitle = "", description = "", link, image;
        /** What the card says above the details, when the source knows better ("Up Next"). */
        String status = "";
        /**
         * A pin for set days and hours only: {@code days} holds Calendar weekdays ("23456" is
         * Monday to Friday; empty is every day), {@code from}/{@code to} minutes since midnight
         * (-1: all day). A window may run past midnight (22:00 to 02:00).
         */
        String days = "";
        int from = -1, to = -1;

        boolean scheduled() {
            return !days.isEmpty() || from >= 0;
        }

        /** Whether a scheduled pin is due at {@code now}; an unscheduled one always is. */
        boolean dueAt(java.util.Calendar now) {
            if (!days.isEmpty() && days.indexOf((char) ('0' + now.get(java.util.Calendar.DAY_OF_WEEK))) < 0) return false;
            if (from < 0 || to < 0) return true;
            int m = now.get(java.util.Calendar.HOUR_OF_DAY) * 60 + now.get(java.util.Calendar.MINUTE);
            return from <= to ? m >= from && m < to : m >= from || m < to;
        }
        long progress, duration, watched;

        JSONObject json() throws org.json.JSONException {
            return new JSONObject().put("pkg", pkg).put("id", id).put("title", title)
                    .put("subtitle", subtitle).put("description", description).put("link", link)
                    .put("image", image == null ? "" : image).put("progress", progress)
                    .put("duration", duration).put("watched", watched).put("status", status)
                    .put("days", days).put("from", from).put("to", to);
        }

        static Entry from(JSONObject o) {
            Entry e = new Entry();
            e.pkg = o.optString("pkg");
            e.id = o.optString("id");
            e.title = o.optString("title");
            e.subtitle = o.optString("subtitle");
            e.description = o.optString("description");
            e.link = o.optString("link");
            e.image = o.optString("image");
            if (e.image.isEmpty()) e.image = null;
            e.progress = o.optLong("progress");
            e.duration = o.optLong("duration");
            e.watched = o.optLong("watched");
            e.status = o.optString("status");
            e.days = o.optString("days");
            e.from = o.optInt("from", -1);
            e.to = o.optInt("to", -1);
            return e;
        }
    }

    interface Listener {
        void shelfChanged(String pkg);
    }

    private static final String TAG = "FTVIntegrationSDK";
    private static final Pattern INVOKED = Pattern.compile("function: (\\w+) invoked by package: ([\\w.]+)");
    private static final Pattern ITEM = Pattern.compile("AmazonContinueWatchingItem\\((.*)\\)\\)?\\s*$");
    private static final Pattern META = Pattern.compile("AmazonContinueWatchingItemMetadata\\((.*?)(?:\\)\\)?)?\\s*$");
    private static final String[] KEYS = {"opaqueId", "title", "description", "shortDescription", "deeplinkUri",
        "locale", "tileImage", "heroImage", "maturityRatingSystem", "maturityRating", "statusFlags",
        "releaseYear", "progressMs", "durationMs", "seasonNumber", "episodeNumber", "episodeTitle", "actors",
        "directors", "isOriginal", "removeIntentUri", "lastWatchedTimestampMs", "genres", "contentType",
        "isNextEpisodeInSeries", "playbackUri", "launchUri"};
    private static final Pattern KEY;

    static {
        StringBuilder alt = new StringBuilder();
        for (String k : KEYS) alt.append(alt.length() == 0 ? "" : "|").append(k);
        KEY = Pattern.compile("(?:^|, )(" + alt + ")=");
    }

    private static final Map<String, List<Entry>> watching = new HashMap<>();
    /** What {@link Recorder} saw each app play, newest first. */
    private static final Map<String, List<Entry>> played = new HashMap<>();
    private static final int PLAYED_MAX = 12;
    private static final Map<String, Map<String, long[]>> watchedAt = new HashMap<>();
    private static final List<Entry> pins = new ArrayList<>();
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static Listener listener;
    private static File dir;
    private static boolean started, opened;
    /** The app's private folder, which no other app can read: where account keys live. */
    private static File secrets;

    private Shelf() {}

    /** Loads the saved shelf; once per process. {@link Recorder} needs only this. */
    static synchronized void open(Context c) {
        if (opened) return;
        opened = true;
        // Next to home.conf, so it can be backed up and read with adb like the settings.
        File ext = c.getExternalFilesDir(null);
        dir = ext != null ? ext : c.getFilesDir();
        secrets = c.getFilesDir();
        for (String name : SECRETS) secret(name);
        if (ext != null && !new File(ext, "shelf.json").isFile() && new File(c.getFilesDir(), "shelf.json").isFile()) {
            new File(c.getFilesDir(), "shelf.json").renameTo(new File(ext, "shelf.json"));
        }
        load();
    }

    /** Keys and sign-ins for TMDB, Stremio and Jellyfin. */
    private static final String[] SECRETS = {"tmdb.key", "stremio.auth", "jellyfin.json"};

    /**
     * A key file, from the app's private folder. On Android 9 the shared folder next to
     * shelf.json can be read by any app with storage permission, so a key copied there over
     * adb is moved into the private folder the first time it is read, and its shared copy
     * deleted. Returns the private file (it may not exist).
     */
    static synchronized File secret(String name) {
        if (secrets == null) return null;
        File priv = new File(secrets, name);
        File shared = dir == null || dir.equals(secrets) ? null : new File(dir, name);
        if (shared != null && shared.isFile()) {
            File part = new File(secrets, name + ".part");
            try (InputStream in = new java.io.FileInputStream(shared); OutputStream out = new FileOutputStream(part)) {
                byte[] buf = new byte[8192];
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            } catch (Exception e) {
                part.delete();
                return priv;
            }
            if (part.renameTo(priv)) shared.delete();
        }
        return priv;
    }

    /**
     * A Zee5 episode's card is its show's: the show's name as the title, the episode's beneath it.
     * Network on the first episode of a show. Whether it changed {@code e}.
     */
    private static boolean named(Entry e) {
        if (!Zee5.PKG.equals(e.pkg) || e.title == null) return false;
        String name = Zee5.name(dir(), Zee5.show(e.link, e.image));
        if (name == null || name.equals(e.title)) return false;
        e.subtitle = e.title;
        e.title = name;
        return true;
    }

    /** Gives saved titles without a picture one from TMDB. Network: not on the UI thread. */
    static void enrich() {
        List<Entry> missing = new ArrayList<>();
        boolean renamed = false;
        synchronized (Shelf.class) {
            for (List<Entry> list : played.values()) {
                for (Entry e : list) {
                    if (e.image == null || SunNxt.PKG.equals(e.pkg) && e.link == null) missing.add(e);
                }
            }
        }
        // Zee5 cards saved with the episode's name: the network outside the lock, then the change in it.
        List<Entry> zee5;
        synchronized (Shelf.class) {
            List<Entry> list = played.get(Zee5.PKG);
            zee5 = list == null ? new ArrayList<>() : new ArrayList<>(list);
        }
        for (Entry e : zee5) {
            String name = Zee5.name(dir(), Zee5.show(e.link, e.image));
            if (name == null || name.equals(e.title)) continue;
            synchronized (Shelf.class) {
                e.subtitle = e.title;
                e.title = name;
            }
            renamed = true;
        }
        if (renamed) {
            synchronized (Shelf.class) {
                save();
            }
            changed(Zee5.PKG);
        }
        boolean any = false;
        for (Entry e : missing) {
            if (SunNxt.PKG.equals(e.pkg) && e.link == null) {
                String had = e.link;
                SunNxt.enrich(dir(), e);
                if (e.link != null && !e.link.equals(had)) {
                    any = true;
                    changed(e.pkg);
                    continue;
                }
            }
            if (e.image != null) continue;
            String img = Tmdb.backdrop(dir(), e.title);
            if (img == null) continue;
            synchronized (Shelf.class) {
                e.image = img;
            }
            any = true;
            changed(e.pkg);
        }
        if (any) {
            synchronized (Shelf.class) {
                save();
            }
        }
    }

    static synchronized File dir() {
        return dir;
    }

    /** Where shelf pictures are kept. */
    static synchronized File imageDir() {
        return dir == null ? null : new File(dir, "shelf-img");
    }

    /** Loads the saved shelf and starts following the log; once per process. */
    static synchronized void start(Context c) {
        if (started) return;
        started = true;
        open(c);
        PinServer.start(c);
        Thread t = new Thread(Shelf::follow, "shelf-log");
        t.setDaemon(true);
        t.start();
    }

    static synchronized void setListener(Listener l) {
        listener = l;
    }

    /** Pins for {@code pkg} first, newest first, then what it says you are watching; at most {@code max}. */
    static synchronized List<Entry> forApp(String pkg, int max) {
        List<Entry> out = new ArrayList<>();
        Set<String> titles = new HashSet<>();
        java.util.Calendar now = java.util.Calendar.getInstance();
        // Pins for this hour first (a morning video), then the other pins.
        for (int i = pins.size() - 1; i >= 0 && out.size() < max; i--) {
            Entry e = pins.get(i);
            if (e.pkg.equals(pkg) && e.scheduled() && e.dueAt(now)) {
                out.add(e);
                titles.add(e.title);
            }
        }
        for (int i = pins.size() - 1; i >= 0 && out.size() < max; i--) {
            Entry e = pins.get(i);
            if (e.pkg.equals(pkg) && !e.scheduled()) {
                out.add(e);
                titles.add(e.title);
            }
        }
        List<Entry> list = watching.get(pkg);
        if (list != null) {
            for (Entry e : list) {
                if (out.size() >= max) break;
                if (titles.add(e.title)) out.add(e);
            }
        }
        list = played.get(pkg);
        if (list != null) {
            for (Entry e : list) {
                if (out.size() >= max) break;
                if (titles.add(e.title)) out.add(e);
            }
        }
        return out;
    }

    /**
     * Apps whose playback is not recorded: Hotstar names only the episode ("S1 E1 …"), never
     * the show, so its cards could neither be named nor given a picture.
     */
    static final java.util.Set<String> UNRECORDED = new HashSet<>(java.util.Arrays.asList("in.startv.hotstar"));

    /** Top Shelf switched off for one app from its tile menu: home.conf shelf.off.<package>. */
    static boolean hidden(Config cfg, String pkg) {
        return cfg != null && "1".equals(cfg.get("shelf.off." + pkg, ""));
    }

    static void setHidden(Config cfg, String pkg, boolean off) {
        cfg.set("shelf.off." + pkg, off ? "1" : "");
    }

    /** Drops what was recorded for apps that are no longer recorded. */
    static void forgetUnrecorded() {
        boolean any = false;
        synchronized (Shelf.class) {
            for (String pkg : UNRECORDED) any |= played.remove(pkg) != null;
            if (any) save();
        }
        if (any) for (String pkg : UNRECORDED) changed(pkg);
    }

    /**
     * Takes a title off Continue Watching. Recorded titles stay off until they play again;
     * a list from an account (Netflix, Stremio, Jellyfin) shows it again if that app still does.
     */
    static void remove(Entry e) {
        synchronized (Shelf.class) {
            for (Map<String, List<Entry>> lists : java.util.Arrays.asList(played, watching)) {
                List<Entry> list = lists.get(e.pkg);
                if (list == null) continue;
                for (int i = list.size() - 1; i >= 0; i--) if (samePlayed(list.get(i), e)) list.remove(i);
            }
            save();
        }
        changed(e.pkg);
    }

    /** An app's whole Continue Watching from its account (Stremio), replacing the last one. */
    static void watching(String pkg, List<Entry> list) {
        // Pictures first (this runs off the UI thread), so the cards show them at once.
        for (Entry e : list) image(e);
        synchronized (Shelf.class) {
            watching.put(pkg, new ArrayList<>(list));
            save();
        }
        changed(pkg);
    }

    /** A title an app played, from {@link Recorder}: moves to the front of that app's list. */
    static void played(Entry e) {
        if (e == null || e.pkg == null || e.title == null) return;
        // No picture from the app: TMDB's backdrop for the title, when a key is set (network,
        // so this runs on the Recorder's own thread; answers are cached).
        // Sun NXT: its own id (a link straight to the title) and its own cover, by title.
        if (e.link == null) SunNxt.enrich(dir(), e);
        named(e);
        if (e.image == null) e.image = Tmdb.backdrop(dir(), e.title);
        boolean pictured = image(e) != null;
        synchronized (Shelf.class) {
            List<Entry> list = played.get(e.pkg);
            if (list == null) played.put(e.pkg, list = new ArrayList<>());
            for (int i = list.size() - 1; i >= 0; i--) {
                Entry old = list.get(i);
                if (!samePlayed(old, e)) continue;
                // A later update without a picture, or with one that would not download (another
                // episode of the same show), keeps the one already saved.
                if (e.image == null || !pictured && saved(old)) e.image = old.image;
                list.remove(i);
            }
            list.add(0, e);
            while (list.size() > PLAYED_MAX) list.remove(list.size() - 1);
            save();
        }
        changed(e.pkg);
    }

    /** Every pin, oldest first. */
    static synchronized List<Entry> allPins() {
        return new ArrayList<>(pins);
    }

    static synchronized boolean pinned(Entry e) {
        for (Entry p : pins) if (same(p, e)) return true;
        return false;
    }

    /**
     * One card on Recently watched: the same title, or for Zee5 any episode of the same show, so
     * the show's card is its latest episode and opens that.
     */
    static boolean samePlayed(Entry a, Entry b) {
        if (!a.pkg.equals(b.pkg)) return false;
        if (Zee5.PKG.equals(a.pkg)) {
            String x = Zee5.show(a.link, a.image), y = Zee5.show(b.link, b.image);
            if (x != null && y != null) return x.equals(y);
        }
        return a.title.equals(b.title);
    }

    /** Recently watched newest first, one card per {@link #samePlayed} (lists saved before that). */
    static boolean dedupePlayed(List<Entry> list) {
        boolean any = false;
        for (int i = 0; i < list.size(); i++) {
            for (int j = list.size() - 1; j > i; j--) {
                if (samePlayed(list.get(i), list.get(j))) {
                    Entry newer = list.get(i), older = list.remove(j);
                    if (!saved(newer) && saved(older)) newer.image = older.image;
                    any = true;
                }
            }
        }
        return any;
    }

    /** Apps give a title a new opaque id each time, so a pin is matched by app and title. */
    private static boolean same(Entry a, Entry b) {
        return a.pkg.equals(b.pkg) && a.title.equals(b.title);
    }

    /** One pin: the same title on other days or hours (Vishnu Sahasranamam on Monday and on Saturday) is another. */
    private static boolean samePin(Entry a, Entry b) {
        return same(a, b) && a.days.equals(b.days) && a.from == b.from && a.to == b.to;
    }

    static synchronized void pin(Entry e, boolean on) {
        for (int i = pins.size() - 1; i >= 0; i--) {
            Entry p = pins.get(i);
            if (samePin(p, e)) pins.remove(i);
        }
        // Its own copy: a card on Recently watched changes later (its picture, its name).
        if (on) pins.add(Entry.from(entryJson(e)));
        savePins();
        changed(e.pkg);
    }

    private static JSONObject entryJson(Entry e) {
        try {
            return e.json();
        } catch (org.json.JSONException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** Whether {@code e}'s picture is already saved on the TV; never downloads. */
    static boolean saved(Entry e) {
        if (e.image == null || dir == null) return false;
        if (e.image.startsWith("file:")) return new File(e.image.substring(5)).length() > 0;
        return new File(new File(dir, "shelf-img"), Integer.toHexString(e.image.hashCode()) + ".jpg").length() > 0;
    }

    /** The saved picture for {@code e}, downloading it first if needed; null when offline. Not on the UI thread. */
    static File image(Entry e) {
        if (e.image == null || dir == null) return null;
        if (e.image.startsWith("file:")) {
            File local = new File(e.image.substring(5));
            return local.length() > 0 ? local : null;
        }
        File cache = new File(dir, "shelf-img");
        File f = new File(cache, Integer.toHexString(e.image.hashCode()) + ".jpg");
        if (f.length() > 0) return f;
        cache.mkdirs();
        HttpURLConnection http = null;
        try {
            http = (HttpURLConnection) new URL(e.image).openConnection();
            http.setConnectTimeout(5000);
            http.setReadTimeout(8000);
            File part = new File(cache, f.getName() + ".part");
            try (InputStream in = http.getInputStream(); OutputStream out = new FileOutputStream(part)) {
                byte[] buf = new byte[16384];
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            }
            return part.renameTo(f) ? f : null;
        } catch (Exception ex) {
            return null;
        } finally {
            if (http != null) http.disconnect();
        }
    }

    // ---- the log ----

    private static void follow() {
        while (true) {
            Process p = null;
            try {
                p = new ProcessBuilder("logcat", "-v", "raw", "-s", TAG + ":I").redirectErrorStream(true).start();
                BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
                String fn = null, pkg = null;
                List<Entry> meta = null;
                for (String line; (line = r.readLine()) != null; ) {
                    Matcher m = INVOKED.matcher(line);
                    if (m.find()) {
                        fn = m.group(1);
                        pkg = m.group(2);
                        meta = "setContinueWatchingItemMetadata".equals(fn) ? new ArrayList<>() : null;
                        if ("setContinueWatchingItems".equals(fn)) {
                            synchronized (Shelf.class) {
                                watchedAt.put(pkg, new HashMap<>());
                            }
                        }
                        continue;
                    }
                    if (pkg == null) continue;
                    Matcher meta1 = META.matcher(line);
                    if (meta1.find() && meta != null) {
                        Entry e = parse(pkg, fields(meta1.group(1)));
                        // Android cuts a log message at about 4 KB, so a long list often never
                        // reaches its closing "))": keep each title as soon as it is read.
                        if (e != null) {
                            meta.add(e);
                            commit(pkg, new ArrayList<>(meta));
                        }
                        if (line.trim().endsWith("))")) meta = null;
                        continue;
                    }
                    Matcher item = ITEM.matcher(line);
                    if (item.find() && "setContinueWatchingItems".equals(fn)) {
                        Map<String, String> f = fields(item.group(1));
                        synchronized (Shelf.class) {
                            Map<String, long[]> at = watchedAt.get(pkg);
                            if (at != null && f.get("opaqueId") != null) {
                                at.put(f.get("opaqueId"), new long[] {number(f.get("lastWatchedTimestampMs")),
                                    number(f.get("progressMs")), number(f.get("durationMs"))});
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
                // no READ_LOGS yet, or logcat went away: try again later
            } finally {
                if (p != null) p.destroy();
            }
            try {
                Thread.sleep(60_000);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private static Map<String, String> fields(String body) {
        Map<String, String> out = new HashMap<>();
        Matcher m = KEY.matcher(body);
        String key = null;
        int start = 0;
        while (m.find()) {
            if (key != null) out.put(key, body.substring(start, m.start()));
            key = m.group(1);
            start = m.end();
        }
        if (key != null) out.put(key, body.substring(start));
        return out;
    }

    private static Entry parse(String pkg, Map<String, String> f) {
        String id = f.get("opaqueId"), title = f.get("title"), link = f.get("deeplinkUri");
        if (id == null || title == null || link == null || "null".equals(link)) return null;
        Entry e = new Entry();
        e.pkg = pkg;
        e.id = id;
        e.title = title;
        e.link = link;
        String desc = f.get("description");
        e.description = desc == null || "null".equals(desc) ? "" : desc;
        e.image = imageUri(f.get("tileImage"));
        if (e.image == null) e.image = imageUri(f.get("heroImage"));
        e.progress = number(f.get("progressMs"));
        e.duration = number(f.get("durationMs"));
        long season = number(f.get("seasonNumber")), episode = number(f.get("episodeNumber"));
        String ep = f.get("episodeTitle");
        StringBuilder sub = new StringBuilder();
        if (season > 0 && episode > 0) sub.append("S").append(season).append(" E").append(episode);
        if (ep != null && !"null".equals(ep) && !ep.isEmpty()) sub.append(sub.length() > 0 ? " · " : "").append(ep);
        e.subtitle = sub.toString();
        return e;
    }

    private static String imageUri(String image) {
        if (image == null) return null;
        Matcher m = Pattern.compile("imageUri=([^,)\\s]+)").matcher(image);
        return m.find() ? m.group(1) : null;
    }

    private static long number(String s) {
        if (s == null) return 0;
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static void commit(String pkg, List<Entry> meta) {
        if (pkg == null || meta == null || meta.isEmpty()) return;
        synchronized (Shelf.class) {
            Map<String, long[]> at = watchedAt.get(pkg);
            if (at != null) {
                for (Entry e : meta) {
                    long[] w = at.get(e.id);
                    if (w == null) continue;
                    e.watched = w[0];
                    // A title cut off by the log's size limit loses its own progress fields.
                    if (e.duration == 0) {
                        e.progress = w[1];
                        e.duration = w[2];
                    }
                }
            }
            List<Entry> sorted = new ArrayList<>(meta);
            // Most recently watched first; entries the app gave no time for keep their order after.
            Collections.sort(sorted, (a, b) -> Long.compare(b.watched, a.watched));
            watching.put(pkg, sorted);
            save();
        }
        changed(pkg);
    }

    private static void changed(String pkg) {
        main.post(() -> {
            Listener l;
            synchronized (Shelf.class) {
                l = listener;
            }
            if (l != null) l.shelfChanged(pkg);
        });
    }

    // ---- shelf.json ----

    /**
     * shelf.json (what apps say you watch, rewritten all the time) and pins.json (your pins,
     * written only when you pin or unpin), each falling back to the copy saved before it
     * ({@code .bak}) when it is missing, empty or unreadable. The TV's USB power is cut with the
     * TV, and a file saved just before can come back empty.
     */
    private static void load() {
        JSONObject root = readKept("shelf.json");
        JSONObject saved = readKept(PINS);
        if (root != null) {
            // Each part on its own, and each title on its own: one bad entry costs only itself.
            lists(root.optJSONObject("watching"), watching);
            lists(root.optJSONObject("played"), played);
            for (List<Entry> list : played.values()) {
                list.sort((x, y) -> Long.compare(y.watched, x.watched));
                dedupePlayed(list);
                // Zee5 cards saved before episodes opened their show's page (or with no link at all).
                for (Entry e : list) {
                    if (!Zee5.PKG.equals(e.pkg)) continue;
                    String link = Zee5.link(e.id, e.image);
                    if (link != null) e.link = link;
                }
            }
        }
        // Pins saved in shelf.json before they had their own file move to pins.json once.
        boolean moved = saved == null && root != null && root.optJSONArray("pins") != null;
        JSONArray p = saved != null ? saved.optJSONArray("pins") : root != null ? root.optJSONArray("pins") : null;
        for (int i = 0; p != null && i < p.length(); i++) {
            try {
                pins.add(Entry.from(p.getJSONObject(i)));
            } catch (Exception ignored) {
                // skip this one pin
            }
        }
        // Twice, so pins.json has its .bak from the start; then shelf.json without them.
        if (moved && savePins() && savePins()) save();
    }

    /** Your pins, apart from the shelf apps keep rewriting, so those writes never put them at risk. */
    private static final String PINS = "pins.json";

    /**
     * {@code name} in the shelf folder, or its {@code .bak}. A file that is unreadable but not
     * empty is kept aside as {@code .broken} first, in case it holds what the copy lacks.
     */
    private static JSONObject readKept(String name) {
        File f = new File(dir, name);
        JSONObject root = read(f);
        if (root == null && f.length() > 0) f.renameTo(new File(dir, name + ".broken"));
        return root != null ? root : read(new File(dir, name + ".bak"));
    }

    /** A saved file, or null when it is missing, empty or not JSON. */
    private static JSONObject read(File f) {
        if (!f.isFile() || f.length() == 0) return null;
        try (InputStream in = new java.io.FileInputStream(f)) {
            byte[] b = new byte[(int) f.length()];
            int off = 0;
            for (int n; off < b.length && (n = in.read(b, off, b.length - off)) > 0; ) off += n;
            return new JSONObject(new String(b, 0, off, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return null;
        }
    }

    private static void lists(JSONObject src, Map<String, List<Entry>> into) {
        if (src == null) return;
        for (java.util.Iterator<String> it = src.keys(); it.hasNext(); ) {
            String pkg = it.next();
            JSONArray a = src.optJSONArray(pkg);
            List<Entry> list = new ArrayList<>();
            for (int i = 0; a != null && i < a.length(); i++) {
                try {
                    list.add(Entry.from(a.getJSONObject(i)));
                } catch (Exception ignored) {
                    // skip this one title
                }
            }
            into.put(pkg, list);
        }
    }

    /** What apps say you watch, to shelf.json; the pins are in {@link #savePins}. */
    private static void save() {
        if (dir == null) return;
        try {
            JSONObject w = new JSONObject();
            for (Map.Entry<String, List<Entry>> e : watching.entrySet()) {
                JSONArray a = new JSONArray();
                for (Entry x : e.getValue()) a.put(x.json());
                w.put(e.getKey(), a);
            }
            JSONObject pl = new JSONObject();
            for (Map.Entry<String, List<Entry>> e : played.entrySet()) {
                JSONArray a = new JSONArray();
                for (Entry x : e.getValue()) a.put(x.json());
                pl.put(e.getKey(), a);
            }
            write("shelf.json", new JSONObject().put("watching", w).put("played", pl));
        } catch (Exception ignored) {
            // keep going; the next change writes it again
        }
    }

    /** The pins, to pins.json; only when they change. Whether it was written. */
    private static boolean savePins() {
        if (dir == null) return false;
        try {
            JSONArray p = new JSONArray();
            for (Entry x : pins) p.put(x.json());
            write(PINS, new JSONObject().put("pins", p));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Replaces {@code name} with {@code root}, keeping the previous one as {@code .bak}. The new
     * file is on the disk before the rename: /data is ext4 with noauto_da_alloc, so a rename of
     * unsynced data left an empty shelf.json when the power went, and the pins with it.
     */
    private static void write(String name, JSONObject root) throws java.io.IOException {
        File part = new File(dir, name + ".part"), f = new File(dir, name);
        try (FileOutputStream out = new FileOutputStream(part)) {
            out.write(root.toString().getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
        if (f.length() > 0 && !f.renameTo(new File(dir, name + ".bak"))) throw new java.io.IOException("keep " + name);
        if (!part.renameTo(f)) throw new java.io.IOException("write " + name);
    }
}
