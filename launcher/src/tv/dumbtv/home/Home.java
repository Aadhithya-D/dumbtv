package tv.dumbtv.home;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.ActivityOptions;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.media.tv.TvInputManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.format.DateFormat;
import android.text.style.RelativeSizeSpan;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public final class Home extends Activity implements Shelf.Listener {
    /** How long Menu is held to open Options while the child lock is on. */
    static final long UNLOCK_MS = 3000;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final String APPSTORE = "com.amazon.venezia";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final ExecutorService colorIo = Executors.newSingleThreadExecutor();
    /** The Liquid Glass renders: on {@code io} they waited behind Top Shelf pictures and icons. */
    private final ExecutorService glassIo = Executors.newSingleThreadExecutor();
    /** Reachability checks and the speed test: they block for seconds, so they stay off {@code io}. */
    private final ExecutorService net = Executors.newSingleThreadExecutor();
    private final List<TextView> chips = new ArrayList<>();
    private LinearLayout capsule;
    private View capsuleSep;
    private TextView netChip, wallChip;
    private ConnectivityManager cm;
    private ConnectivityManager.NetworkCallback netWatch;
    /** One reachability check at a time; callbacks during one ask for a single re-run after it. */
    private boolean netOnline = true, netTesting, netChecking, netRecheck;
    private int netMbps = -1;
    private Config cfg;
    private TvInputManager tv;
    private int applied = -1, appsGeneration;
    /** Whether the home screen is the resumed activity; Guard reads it on the same main thread. */
    static boolean inFront;
    private boolean resumed, landed, unlockOpened;
    private String lastFocusedKind;
    private final Map<String, String> lastIds = new HashMap<>();
    private FrameLayout root;
    private LinearLayout column;
    private ImageView wallPrev, wall;
    private Bitmap wallBitmap;
    private int glassGeneration;
    private View shade;
    private View tint;
    private final Runnable wallRotate = this::rotateWallpaperTick;
    /** Aurora at the colour it is moving to, drawn small for the glass while the real one fades. */
    private final Aurora glassAurora = new Aurora();
    /**
     * Glass over Aurora already rendered, by colour and place: an app always gives Aurora the same
     * colour, so going back to one needs no rendering. Up to 12 dock + capsule pairs (about 4 MB).
     */
    private final Map<String, Bitmap[]> glassCache = new java.util.LinkedHashMap<String, Bitmap[]>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Bitmap[]> eldest) {
            return size() > 12;
        }
    };
    /** How long Aurora takes to change colour; the glass fades to its new picture in the same time. */
    private static final int COLOR_MS = 250;
    /** Spotlight: the focused app's colour as a glow in the top right, fading to near black. */
    private GradientDrawable glow;
    private LinearLayout spot;
    private TextView spotTitle;
    private FrameLayout.LayoutParams spotLp;
    /** Apple TV style: the aurora, the dimming over it once the grid slides up, and that state. */
    private final Aurora aurora = new Aurora();
    private View dim;
    private boolean expanded;
    /** Top Shelf: the focused app's titles above the apps, in Apple TV style. */
    private LinearLayout shelf, shelfStrip;
    private TextView spotDesc;
    private FrameLayout.LayoutParams shelfLp;
    private android.widget.HorizontalScrollView shelfScroll;
    /** Apple TV style: the line of apps in the dock's place; the lines above it slid off. */
    private int dockLine;
    private Tile shelfOwner;
    private String shelfKey = "";
    private LinearLayout line;
    private static final int SPOT_BASE = 0xFF0A0A0D;
    private LinearLayout head;
    private TextView clock, date;
    private Meter meter;
    private Row apps, allApps, inputs;
    private Hero hero;
    /** Options › Home position › Bottom: the empty stretch between the clock and the rows. */
    private View spacer;
    private int libraryGeneration;
    private Map<String, Long> recent = new HashMap<>();
    private Tile moving;
    private String wallKey;
    private String backgroundMode;
    private ValueAnimator colorAnimation;
    private int displayedColor, targetColor;
    private boolean tintWallpaper;
    /** Options › Icon pack and the picked icons as the tiles' art was last loaded for. UI thread. */
    private String artState = "";
    /** Icon packs read so far by package, null for one that would not load; io thread only. */
    private final Map<String, IconPack> packs = new HashMap<>();
    /** The installed icon packs, package -> name, read on io; UI thread. */
    private Map<String, String> iconPacks = new HashMap<>();

    private final BroadcastReceiver packages = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            Uri data = i.getData();
            String changed = data == null ? null : data.getSchemeSpecificPart();
            if (changed != null) {
                // Forget what was read from that package, a pack that would not load included:
                // a pack installed again while another was chosen must load when chosen.
                io.execute(() -> packs.remove(changed));
                loadIconPacks();
                if (artState.contains(changed)) {
                    for (Item it : apps.all) it.artRequested = false;
                }
            }
            loadApps(changed);
        }
    };

    private final BroadcastReceiver time = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            tick();
        }
    };

    private final TvInputManager.TvInputCallback inputWatch = new TvInputManager.TvInputCallback() {
        @Override
        public void onInputStateChanged(String id, int state) {
            loadInputs();
        }

        @Override
        public void onInputAdded(String id) {
            loadInputs();
        }

        @Override
        public void onInputRemoved(String id) {
            loadInputs();
        }

        @Override
        public void onInputUpdated(String id) {
            loadInputs();
        }
    };

    private final class Row {
        final String kind;
        final TextView title;
        final HorizontalScrollView scroll;
        final LinearLayout strip;
        final Grid grid;
        List<Item> all = new ArrayList<>();

        Row(String kind, String name, LinearLayout parent) {
            this.kind = kind;
            int edge = dp(56), bleed = dp(14);
            title = Ui.text(Home.this, 12, Ui.FAINT, Ui.MEDIUM);
            title.setText(name.toUpperCase(Locale.ROOT));
            title.setLetterSpacing(0.14f);
            title.setPadding(edge, dp(20), edge, dp(2));
            strip = new LinearLayout(Home.this);
            strip.setClipChildren(false);
            strip.setClipToPadding(false);
            strip.setPadding(bleed, dp(12), bleed, dp(8));
            scroll = new HorizontalScrollView(Home.this) {
                /** Keeps the focused tile centered, except near either end of the row. */
                @Override
                protected int computeScrollDeltaToGetChildRectOnScreen(Rect r) {
                    if (getChildCount() == 0) return 0;
                    int range = Math.max(0, getChildAt(0).getWidth() - (getWidth() - getPaddingLeft() - getPaddingRight()));
                    int target = Math.max(0, Math.min(range, r.centerX() - getWidth() / 2));
                    return target - getScrollX();
                }
            };
            scroll.setFocusable(false);
            scroll.setHorizontalScrollBarEnabled(false);
            scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
            scroll.setClipChildren(false);
            scroll.setClipToPadding(false);
            scroll.setPadding(edge - bleed, 0, edge - bleed, 0);
            scroll.addView(strip, new FrameLayout.LayoutParams(WRAP, WRAP));
            grid = new Grid(Home.this);
            grid.setPadding(edge, dp(12), edge, dp(8));
            parent.addView(title, new LinearLayout.LayoutParams(MATCH, WRAP));
            parent.addView(scroll, new LinearLayout.LayoutParams(MATCH, WRAP));
            parent.addView(grid, new LinearLayout.LayoutParams(MATCH, WRAP));
        }

        /** Whichever container currently holds the tiles, following Options › Layout. */
        ViewGroup tiles() {
            return "grid".equals(cfg.get(Config.LAYOUT)) ? grid : strip;
        }

        void setVisible(boolean on) {
            boolean gridMode = "grid".equals(cfg.get(Config.LAYOUT));
            title.setVisibility(on ? View.VISIBLE : View.GONE);
            scroll.setVisibility(on && !gridMode ? View.VISIBLE : View.GONE);
            grid.setVisibility(on && gridMode ? View.VISIBLE : View.GONE);
        }
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Ui.initFonts(this);
        Future<List<Item>> catalog = io.submit(() -> Catalog.apps(this));
        cfg = Config.get(this);
        Future<Map<String, Long>> times = recentFor(Catalog.APPS) == null ? null
                : io.submit(() -> Recent.times(this));
        tv = (TvInputManager) getSystemService(Context.TV_INPUT_SERVICE);
        setContentView(build());

        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_PACKAGE_ADDED);
        f.addAction(Intent.ACTION_PACKAGE_REMOVED);
        f.addAction(Intent.ACTION_PACKAGE_CHANGED);
        f.addDataScheme("package");
        registerReceiver(packages, f);
        Keeper.start(this);
        Shelf.setListener(this);
        if (tv != null) tv.registerCallback(inputWatch, ui);
        firstApps(catalog, times);
        loadInputs();
        loadIconPacks();
    }

    private void loadIconPacks() {
        io.execute(() -> {
            Map<String, String> found = IconPack.installed(getPackageManager());
            ui.post(() -> iconPacks = found);
        });
    }

    /**
     * Waits for the app list and loads the art of the tiles that fit on screen, so the first
     * frame is complete. After a cold start that frame is what people see first: loading in the
     * background drew the Inputs row alone, focused HDMI 1 for ~0.3 s, then popped the apps and
     * their banners in.
     */
    private void firstApps(Future<List<Item>> catalog, Future<Map<String, Long>> times) {
        artState = artState();
        try {
            apps.all = catalog.get();
            if (times != null) recent = times.get();
        } catch (ExecutionException e) {
            loadApps(null);
            return;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            loadApps(null);
            return;
        }
        int fit = getResources().getDisplayMetrics().widthPixels / (cardSize()[0] + dp(18)) + 1;
        boolean cornerIcon = "afterglow".equals(cfg.get(Config.TILE_STYLE));
        List<Item> first = new ArrayList<>();
        List<Runnable> jobs = new ArrayList<>();
        // A chosen icon pack is read by parsing its whole appfilter; the first frame does not wait
        // for that, and its tiles load their art as they are drawn, like every later tile.
        if (!IconPack.OFF.equals(cfg.get(IconPack.KEY, IconPack.OFF))) return;
        for (Item it : Catalog.visible(cfg, Catalog.APPS, apps.all, recentFor(Catalog.APPS))) {
            if (fit-- <= 0) break;
            first.add(it);
            jobs.add(artJob(it, cornerIcon));
        }
        try {
            io.submit(() -> {
                for (Runnable job : jobs) job.run();
            }).get();
        } catch (ExecutionException e) {
            return; // the tiles load their art as they are drawn
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        for (Item it : first) it.artRequested = true;
    }

    /** What the tiles' art depends on besides the apps themselves. */
    private String artState() {
        return cfg.get(IconPack.KEY, IconPack.OFF) + "|" + cfg.joined(IconPack.CHOSEN);
    }

    /** Loads one tile's art: the settings are read here, on the UI thread; run it on io. */
    private Runnable artJob(Item it, boolean cornerIcon) {
        String pack = cfg.get(IconPack.KEY, IconPack.OFF);
        String chosen = cfg.get(IconPack.CHOSEN + it.id, null);
        return () -> Catalog.art(getPackageManager(), it, cornerIcon, replacementArt(it, chosen, pack));
    }

    /**
     * The picture that replaces an app's own art: the icon picked for it from the chosen pack,
     * then the chosen pack's match. Null keeps the app's own. io thread only.
     */
    private Drawable replacementArt(Item it, String chosen, String pack) {
        if (IconPack.OWN.equals(chosen)) return null;
        IconPack p = iconPack(pack);
        if (p == null) return null;
        // A picked icon belongs to the pack it came from and only counts while that pack is the
        // chosen one: switching packs needs no tile fixed by hand, switching back restores it.
        String picked = IconMatch.picked(chosen, pack);
        Drawable d = picked == null ? null : p.picture(picked);
        return d != null ? d : p.drawable(it);
    }

    /** An icon pack by package, read once. io thread only. */
    private IconPack iconPack(String pkg) {
        if (!packs.containsKey(pkg)) {
            IconPack p = IconPack.load(getPackageManager(), pkg);
            packs.put(pkg, p);
            if (p != null) Keeper.note("icon pack " + pkg + ": " + p.size() + " apps");
        }
        return packs.get(pkg);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        inFront = true;
        Guard.arrived(this);
        Filter.wake(this);
        cfg.refresh();
        cfg.visited();
        if (cfg.version() != applied) apply();
        else background();
        refreshRecent();
        loadLibrary();
        hero.start();
        IntentFilter f = new IntentFilter(Intent.ACTION_TIME_TICK);
        f.addAction(Intent.ACTION_TIME_CHANGED);
        f.addAction(Intent.ACTION_TIMEZONE_CHANGED);
        registerReceiver(time, f);
        tick();
        startNetworkWatch();
        scheduleWallRotate();
        // Accounts with their own Continue Watching (Stremio, Jellyfin): fetched on return, at most every 30 s.
        if (tvStyle() && !"off".equals(cfg.get(Config.SHELF))) {
            net.execute(() -> Stremio.refresh(Shelf.dir(), false));
            net.execute(() -> Jellyfin.refresh(Shelf.dir(), false));
        }
    }

    @Override
    public void onEnterAnimationComplete() {
        Guard.shown();
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        inFront = false;
        hero.stop();
        stopColorAnimation();
        targetColor = 0;
        unregisterReceiver(time);
        stopNetworkWatch();
        ui.removeCallbacks(wallRotate);
        if (moving != null) stopMoving();
    }

    @Override
    protected void onDestroy() {
        unregisterReceiver(packages);
        if (tv != null) tv.unregisterCallback(inputWatch);
        io.shutdownNow();
        colorIo.shutdownNow();
        net.shutdownNow();
        super.onDestroy();
    }

    /**
     * Android 9 keeps a hidden window's GPU context (about 35 MB on this TV) unless memory is
     * critical. Dropping it while an app plays costs one context rebuild on the way back.
     */
    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level < TRIM_MEMORY_UI_HIDDEN || level >= TRIM_MEMORY_COMPLETE) return;
        try {
            Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
            Object global = wmg.getMethod("getInstance").invoke(null);
            wmg.getMethod("trimMemory", int.class).invoke(global, TRIM_MEMORY_COMPLETE);
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // not reachable on this build: the context simply stays
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (moving != null) stopMoving();
        if (resumed) focusFirst();
    }

    @Override
    public void onBackPressed() {
        // Apple TV style, on a lower line of apps or its shelf: back up to the first line, in the
        // same column, rather than all the way to the first app.
        View f = getCurrentFocus();
        Tile at = f instanceof Tile && f.getParent() == apps.grid ? (Tile) f
                : f instanceof ShelfCard && shelfOwner != null && shelfOwner.getParent() == apps.grid ? shelfOwner : null;
        if (tvStyle() && at != null && lineOf(at) > 0) {
            int cols = Math.max(1, apps.grid.fixedColumns);
            View top = apps.grid.getChildAt(apps.grid.indexOfChild(at) % cols);
            if (top != null) {
                top.requestFocus();
                return;
            }
        }
        focusFirst();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (moving == null) return super.dispatchKeyEvent(e);
        if (e.getAction() == KeyEvent.ACTION_DOWN) {
            switch (e.getKeyCode()) {
                case KeyEvent.KEYCODE_DPAD_LEFT:
                    shift(-1);
                    break;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    shift(1);
                    break;
                case KeyEvent.KEYCODE_DPAD_UP:
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    // In a grid, up and down move the tile a whole line; a strip has no lines.
                    if (moving.getParent() instanceof Grid) {
                        int cols = ((Grid) moving.getParent()).columns();
                        shift(e.getKeyCode() == KeyEvent.KEYCODE_DPAD_UP ? -cols : cols);
                    }
                    break;
                default:
                    stopMoving();
            }
        }
        return true;
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        if (code == KeyEvent.KEYCODE_MENU && locked()) {
            // Repeats keep arriving while the button is held; the first one past the hold opens it.
            if (e.getRepeatCount() == 0) {
                unlockOpened = false;
            } else if (!unlockOpened && e.getEventTime() - e.getDownTime() >= UNLOCK_MS) {
                unlockOpened = true;
                startActivity(new Intent(this, Options.class));
            }
            return true;
        }
        if (code == KeyEvent.KEYCODE_MENU) {
            View f = getCurrentFocus();
            if (f instanceof Tile) menu((Tile) f);
            else startActivity(new Intent(this, Options.class));
            return true;
        }
        if (code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE && e.getRepeatCount() == 0 && !locked()) {
            cfg.nextWallpaper();
            background();
            return true;
        }
        return super.onKeyDown(code, e);
    }

    /**
     * The scroll position for a focused rect {@code r}: the earliest of the top or a section
     * title that still shows the row holding {@code r} whole.
     */
    private int rowTarget(ScrollView page, Rect r) {
        View content = page.getChildAt(0);
        if (tvStyle() && apps.grid.getVisibility() == View.VISIBLE && apps.grid.getChildCount() > 0) {
            View first = apps.grid.getChildAt(0);
            int gridTop = topIn(apps.grid, content);
            int range = Math.max(0, content.getHeight() - page.getHeight());
            if (r.centerY() < gridTop + first.getBottom()) return 0;
            View last = apps.grid.getChildAt(apps.grid.getChildCount() - 1);
            int cols = Math.max(1, apps.grid.fixedColumns);
            if (r.centerY() < gridTop + last.getBottom() && apps.grid.getChildCount() > cols) {
                // A later line of apps takes the first line's place, one whole line at a time;
                // the column keeps a screen of room below for the last line to get there.
                int lineH = apps.grid.getChildAt(cols).getTop() - first.getTop();
                int line = Math.max(0, (r.centerY() - gridTop - first.getTop()) / Math.max(1, lineH));
                return Math.min(range, line * lineH);
            }
            int top = gridTop + first.getTop() - dp(48);
            int need = r.bottom + dp(48) - page.getHeight();
            return Math.max(0, Math.min(range, Math.max(top, need)));
        }
        List<int[]> rows = rowBlocks(content);
        int[] at = null;
        for (int[] b : rows) {
            if (r.centerY() >= b[0]) at = b;
        }
        if (at == null) return 0;
        int range = Math.max(0, content.getHeight() - page.getHeight());
        return Math.max(0, Math.min(range, stopFor(at, rows, page.getHeight())));
    }

    /**
     * Title top and strip bottom of each visible row, in {@code content}'s coordinates. In grid
     * mode every line of tiles is its own block (the first one starting at the row title), so
     * a grid taller than the screen still scrolls a whole line at a time.
     */
    private List<int[]> rowBlocks(View content) {
        List<int[]> rows = new ArrayList<>();
        for (Row row : rows()) {
            if (row.scroll.getVisibility() == View.VISIBLE) {
                rows.add(new int[] {topIn(row.title, content), topIn(row.scroll, content) + row.scroll.getHeight()});
            } else if (row.grid.getVisibility() == View.VISIBLE) {
                int gridTop = topIn(row.grid, content), lastTop = Integer.MIN_VALUE;
                for (int i = 0; i < row.grid.getChildCount(); i++) {
                    View t = row.grid.getChildAt(i);
                    if (t.getTop() == lastTop) continue;
                    int start = lastTop == Integer.MIN_VALUE ? topIn(row.title, content) : gridTop + t.getTop() - dp(12);
                    lastTop = t.getTop();
                    rows.add(new int[] {start, gridTop + t.getBottom() + dp(8)});
                }
            }
        }
        return rows;
    }

    /** The earliest of the top or a row title that shows the whole of {@code at}. */
    private static int stopFor(int[] at, List<int[]> rows, int height) {
        if (height >= at[1]) return 0;
        for (int[] b : rows) {
            if (b[0] <= at[0] && b[0] + height >= at[1]) return b[0];
        }
        return at[0];
    }

    /**
     * When the page is taller than the screen, pads its bottom just enough that every row's stop
     * is reachable. Otherwise the last stop is clamped and the clock above it shows half cut.
     */
    private void fitBottom(ScrollView page) {
        View content = page.getChildAt(0);
        if (content == null || page.getHeight() == 0) return;
        int base = dp(32), height = page.getHeight();
        if (tvStyle() && apps.grid.getChildCount() > 0) {
            // Room to slide the first line up to the top of the screen.
            int firstTop = topIn(apps.grid, content) + apps.grid.getChildAt(0).getTop();
            int natural = content.getHeight() - content.getPaddingBottom();
            int want = Math.max(dp(48), firstTop - dp(48) + height - natural);
            if (content.getPaddingBottom() != want) {
                content.setPadding(content.getPaddingLeft(), content.getPaddingTop(), content.getPaddingRight(), want);
            }
            return;
        }
        int natural = content.getHeight() - content.getPaddingBottom() + base;
        int want = base;
        if (natural > height) {
            int last = 0;
            List<int[]> rows = rowBlocks(content);
            for (int[] b : rows) last = Math.max(last, stopFor(b, rows, height));
            want = base + Math.max(0, last + height - natural);
        }
        if (content.getPaddingBottom() != want) {
            content.setPadding(content.getPaddingLeft(), content.getPaddingTop(), content.getPaddingRight(), want);
        }
    }

    /** {@code v}'s top edge in {@code content}'s coordinates. */
    private static int topIn(View v, View content) {
        int y = 0;
        while (v != null && v != content) {
            y += v.getTop();
            v = (View) v.getParent();
        }
        return y;
    }

    private View build() {
        root = new FrameLayout(this);
        wallPrev = new ImageView(this);
        wallPrev.setScaleType(ImageView.ScaleType.CENTER_CROP);
        root.addView(wallPrev, new FrameLayout.LayoutParams(MATCH, MATCH));
        wall = new ImageView(this);
        wall.setScaleType(ImageView.ScaleType.CENTER_CROP);
        root.addView(wall, new FrameLayout.LayoutParams(MATCH, MATCH));
        shade = new View(this);
        root.addView(shade, new FrameLayout.LayoutParams(MATCH, MATCH));
        tint = new View(this);
        root.addView(tint, new FrameLayout.LayoutParams(MATCH, MATCH));

        int screenW = getResources().getDisplayMetrics().widthPixels;
        int screenH = getResources().getDisplayMetrics().heightPixels;
        glow = new GradientDrawable();
        glow.setGradientType(GradientDrawable.RADIAL_GRADIENT);
        glow.setGradientCenter(0.78f, 0.12f);
        glow.setGradientRadius(screenW * 0.9f);
        glow.setColors(new int[] {SPOT_BASE, SPOT_BASE, SPOT_BASE});
        spot = new LinearLayout(this);
        spot.setOrientation(LinearLayout.VERTICAL);
        spot.setVisibility(View.GONE);
        spotTitle = Ui.text(this, 60, Ui.TEXT, android.graphics.Typeface.DEFAULT_BOLD);
        spotTitle.setLetterSpacing(-0.02f);
        spotTitle.setSingleLine(true);
        spot.addView(spotTitle);
        spotDesc = Ui.text(this, 14, Ui.MUTED, Ui.MEDIUM);
        spotDesc.setMaxLines(1);
        spotDesc.setEllipsize(android.text.TextUtils.TruncateAt.END);
        spotDesc.setLineSpacing(dp(2), 1f);
        spotDesc.setPadding(dp(2), dp(4), dp(200), 0);
        spotDesc.setVisibility(View.GONE);
        spot.addView(spotDesc);
        shelf = new LinearLayout(this);
        shelf.setOrientation(LinearLayout.VERTICAL);
        shelf.setClipChildren(false);
        shelf.setClipToPadding(false);
        shelf.setVisibility(View.GONE);
        // No heading over the cards, as on Apple TV: a pin carries its own mark. The shelf runs
        // from the top of the screen and darkens the wallpaper under it, so the focused card's
        // name stays readable on a busy picture; it fades with the shelf.
        shelf.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[] {0xB3000000, 0x8C000000, 0x59000000, 0x00000000}));
        shelfStrip = new LinearLayout(this) {
            /** Down returns to the app, Up goes to the buttons, and the ends hold the focus. */
            @Override
            public View focusSearch(View focused, int direction) {
                int i = indexOfChild(focused);
                if (direction == View.FOCUS_DOWN) {
                    if (shelfOwner != null && shelfOwner.getParent() != null) return shelfOwner;
                    return apps.tiles().getChildCount() > 0 ? apps.tiles().getChildAt(0) : focused;
                }
                if (direction == View.FOCUS_UP) {
                    // Below the first line, the line above comes before the buttons.
                    if (shelfOwner != null && shelfOwner.getParent() == apps.grid && lineOf(shelfOwner) > 0) {
                        int cols = Math.max(1, apps.grid.fixedColumns);
                        int above = apps.grid.indexOfChild(shelfOwner) - cols;
                        if (above >= 0) return apps.grid.getChildAt(above);
                    }
                    for (TextView c : chips) if (c.getVisibility() == View.VISIBLE) return c;
                    return focused;
                }
                if (direction == View.FOCUS_LEFT && i == 0) return focused;
                if (direction == View.FOCUS_RIGHT && i == getChildCount() - 1) return focused;
                return super.focusSearch(focused, direction);
            }
        };
        shelfStrip.setClipChildren(false);
        shelfStrip.setClipToPadding(false);
        // Room for a focused card's 8% growth and ring: the screen clips the shelf at its own
        // edges, so the cards sit SHELF_PAD in from them.
        shelfStrip.setPadding(dp(56), SHELF_PAD(), dp(56), SHELF_PAD());
        // Two cards fit across the screen and the next one's edge shows; the row scrolls for
        // the rest, as on Apple TV.
        shelfScroll = new android.widget.HorizontalScrollView(this);
        shelfScroll.setHorizontalScrollBarEnabled(false);
        shelfScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        shelfScroll.setClipChildren(false);
        shelfScroll.setClipToPadding(false);
        shelfScroll.setFocusable(false);
        shelfScroll.addView(shelfStrip, new FrameLayout.LayoutParams(WRAP, WRAP));
        shelf.addView(shelfScroll, new LinearLayout.LayoutParams(MATCH, WRAP));
        dim = new View(this);
        dim.setBackgroundColor(0x99000000);
        dim.setAlpha(0f);
        root.addView(dim, new FrameLayout.LayoutParams(MATCH, MATCH));
        spotLp = new FrameLayout.LayoutParams(MATCH, WRAP);
        spotLp.leftMargin = dp(56);
        spotLp.rightMargin = dp(56);
        spotLp.topMargin = Math.round(screenH * 0.25f);
        root.addView(spot, spotLp);
        shelfLp = new FrameLayout.LayoutParams(MATCH, WRAP);
        shelfLp.leftMargin = 0;
        shelfLp.rightMargin = 0;
        root.addView(shelf, shelfLp);

        ScrollView scroll = new ScrollView(this) {
            /** Scrolls in whole rows: the focused row shows complete, and a row starts at the top edge. */
            @Override
            protected int computeScrollDeltaToGetChildRectOnScreen(Rect r) {
                return rowTarget(this, r) - getScrollY();
            }

            @Override
            protected void onLayout(boolean changed, int l, int t, int r, int b) {
                super.onLayout(changed, l, t, r, b);
                fitBottom(this);
                // The header's height changes with Home style; place the first line after it.
                if (tvStyle()) post(Home.this::adjustAppRowPosition);
            }

            /**
             * Up and down only move the focus; scrolling follows it. Left to ScrollView, a press
             * with nothing focusable that way scrolls half a screen and leaves rows cut.
             */
            @Override
            public boolean executeKeyEvent(KeyEvent e) {
                switch (e.getKeyCode()) {
                    case KeyEvent.KEYCODE_DPAD_UP:
                    case KeyEvent.KEYCODE_DPAD_DOWN:
                    case KeyEvent.KEYCODE_PAGE_UP:
                    case KeyEvent.KEYCODE_PAGE_DOWN:
                    case KeyEvent.KEYCODE_SPACE:
                        return false;
                    default:
                        return super.executeKeyEvent(e);
                }
            }
        };
        scroll.setFocusable(false);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.setClipChildren(false);
        root.addView(scroll, new FrameLayout.LayoutParams(MATCH, MATCH));

        LinearLayout column = new LinearLayout(this) {
            @Override
            public View focusSearch(View focused, int direction) {
                if (direction == View.FOCUS_UP && focused instanceof Tile && focused.getParent() == apps.grid
                        && tvStyle() && shelf.getVisibility() == View.VISIBLE
                        && shelfStrip.getChildCount() > 0) {
                    // Apple TV: Up from the dock lands on the first card of the shelf.
                    shelfScroll.scrollTo(0, 0);
                    return shelfStrip.getChildAt(0);
                }
                // The library banner sits between the chips and the rows; Down from it
                // goes where Down from the chips goes without it.
                if (focused == hero && direction == View.FOCUS_UP) {
                    for (TextView c : chips) if (c.getVisibility() == View.VISIBLE) return c;
                }
                if (focused == hero && direction != View.FOCUS_DOWN) return focused;
                if (direction == View.FOCUS_DOWN && chips.contains(focused) && heroShown()) {
                    return hero;
                }
                if (direction == View.FOCUS_DOWN && chips.contains(focused)) {
                    for (Row row : rows()) {
                        ViewGroup tiles = row.tiles();
                        if (tiles.getVisibility() == View.VISIBLE && tiles.getChildCount() > 0) {
                            return tiles.getChildAt(0);
                        }
                    }
                }
                if (direction == View.FOCUS_DOWN && focused == hero) {
                    View remembered = rememberedTile(lastFocusedKind);
                    if (remembered != null) return remembered;
                    for (Row row : rows()) {
                        View below = nearest(row.tiles(), focused);
                        if (below != null) return below;
                    }
                }
                if (focused instanceof Tile
                        && focused.getParent() instanceof ViewGroup) {
                    Tile tile = (Tile) focused;
                    ViewGroup parent = (ViewGroup) tile.getParent();
                    int idx = parent.indexOfChild(tile);
                    int count = parent.getChildCount();
                    boolean grid = parent instanceof Grid;
                    int cols = grid ? ((Grid) parent).columns() : 1;

                    // Left and right wrap cleanly within the current visual row instead of
                    // dead-ending or jumping to another row.
                    if (direction == View.FOCUS_LEFT) {
                        boolean edge = grid ? idx % cols == 0 : idx == 0;
                        if (edge) {
                            int rowEnd = grid ? Math.min(((idx / cols) + 1) * cols - 1, count - 1) : count - 1;
                            return rowEnd > idx ? parent.getChildAt(rowEnd) : focused;
                        }
                    }
                    if (direction == View.FOCUS_RIGHT) {
                        boolean edge = grid
                                ? (idx + 1) % cols == 0 || idx == count - 1
                                : idx == count - 1;
                        if (edge) {
                            int rowStart = grid ? (idx / cols) * cols : 0;
                            return rowStart < idx ? parent.getChildAt(rowStart) : focused;
                        }
                    }

                    // Up from the first line of the apps row goes to the library banner.
                    if (direction == View.FOCUS_UP && Catalog.APPS.equals(tile.kind)
                            && heroShown() && !(grid && aboveInGrid(parent, tile))) {
                        return hero;
                    }

                    // Stay in a grid until its last/first line. Crossing a section restores
                    // that section's own last tile, even if the same app is also pinned above.
                    if (direction == View.FOCUS_DOWN) {
                        int target = grid ? belowInGrid(parent, tile) : -1;
                        if (target >= 0) return parent.getChildAt(target);
                        View below = adjacentTile(tile.kind, 1, focused);
                        return below != null ? below : focused;
                    }
                    if (direction == View.FOCUS_UP && !(grid && aboveInGrid(parent, tile))) {
                        View above = adjacentTile(tile.kind, -1, focused);
                        if (above != null) return above;
                        if (locked()) return focused;
                    }
                }
                View next = super.focusSearch(focused, direction);
                if (next == null && direction == View.FOCUS_UP && !chips.isEmpty()) {
                    int[] at = new int[2];
                    focused.getLocationOnScreen(at);
                    int x = at[0] + focused.getWidth() / 2;
                    TextView best = null;
                    int bestGap = Integer.MAX_VALUE;
                    for (TextView c : chips) {
                        c.getLocationOnScreen(at);
                        int gap = Math.abs(at[0] + c.getWidth() / 2 - x);
                        if (gap < bestGap) {
                            bestGap = gap;
                            best = c;
                        }
                    }
                    return best != null ? best : chips.get(0);
                }
                return next;
            }
        };
        column.setOrientation(LinearLayout.VERTICAL);
        column.setClipChildren(false);
        column.setClipToPadding(false);
        column.setPadding(0, dp(40), 0, dp(32));
        scroll.addView(column, new FrameLayout.LayoutParams(MATCH, WRAP));

        head = new LinearLayout(this);
        head.setClipChildren(false);
        head.setClipToPadding(false);
        head.setGravity(Gravity.TOP);
        head.setPadding(dp(56), 0, dp(56), dp(12));
        LinearLayout when = new LinearLayout(this);
        when.setOrientation(LinearLayout.VERTICAL);
        clock = Ui.text(this, 52, Ui.TEXT, Ui.LIGHT);
        clock.setFontFeatureSettings("tnum");
        date = Ui.text(this, 15, Ui.MUTED, Ui.MEDIUM);
        date.setPadding(dp(2), dp(8), 0, 0);
        line = new LinearLayout(this);
        line.setOrientation(LinearLayout.VERTICAL);
        line.addView(clock, new LinearLayout.LayoutParams(WRAP, WRAP));
        line.addView(date, new LinearLayout.LayoutParams(WRAP, WRAP));
        when.addView(line);
        meter = new Meter(this);
        meter.setWords(getString(R.string.meter_title), getString(R.string.meter_free),
                getString(R.string.meter_low));
        meter.setVisibility(View.GONE);
        LinearLayout.LayoutParams under = new LinearLayout.LayoutParams(WRAP, WRAP);
        under.topMargin = dp(12);
        under.leftMargin = dp(2);
        when.addView(meter, under);
        head.addView(when, new LinearLayout.LayoutParams(0, WRAP, 1f));
        capsule = new LinearLayout(this);
        capsule.setOrientation(LinearLayout.HORIZONTAL);
        capsule.setGravity(Gravity.CENTER_VERTICAL);
        capsule.setClipChildren(false);
        capsule.setClipToPadding(false);
        netChip = chip(getString(R.string.network_wifi), R.drawable.chip_wifi, R.drawable.chip_wifi_mark,
                v -> {
                    if (!netOnline || netMbps > 0) openNetworkSettings();
                    else runSpeedCheck();
                });
        netChip.setOnLongClickListener(v -> {
            openNetworkSettings();
            return true;
        });
        capsule.addView(netChip);
        wallChip = chip(getString(R.string.wallpaper_chip), R.drawable.chip_wallpaper, R.drawable.chip_wallpaper_mark,
                v -> {
                    cfg.nextWallpaper();
                    background();
                });
        capsule.addView(wallChip);
        capsuleSep = new View(this);
        capsuleSep.setBackgroundColor(0x22FFFFFF);
        LinearLayout.LayoutParams capSepLp = new LinearLayout.LayoutParams(dp(1), dp(16));
        capSepLp.leftMargin = dp(4);
        capSepLp.rightMargin = dp(4);
        capsule.addView(capsuleSep, capSepLp);
        capsule.addView(chip(getString(R.string.options), R.drawable.chip_options, R.drawable.chip_options_mark,
                v -> startActivity(new Intent(this, Options.class))));
        capsule.addView(chip(getString(R.string.settings), R.drawable.chip_settings, R.drawable.chip_settings_mark,
                v -> openSettings()));
        LinearLayout.LayoutParams capLp = new LinearLayout.LayoutParams(WRAP, WRAP);
        capLp.topMargin = dp(6);
        head.addView(capsule, capLp);
        column.addView(head, new LinearLayout.LayoutParams(MATCH, WRAP));
        // Home position › Bottom: the page fills the screen (setFillViewport), and this stretch
        // takes what the banner and the rows leave of it, so they sit on the bottom edge. When
        // they do not fit on one screen it gets nothing, and the page scrolls as with Top.
        spacer = new View(this);
        spacer.setVisibility(View.GONE);
        column.addView(spacer, new LinearLayout.LayoutParams(MATCH, 0, 1f));

        hero = new Hero(this, ui, io);
        hero.setOnClickListener(v -> hero.openCurrent());
        hero.setOnFocusChangeListener((v, has) -> {
            if (has) focusBackground(null);
        });
        LinearLayout.LayoutParams heroLp = new LinearLayout.LayoutParams(MATCH, dp(220));
        heroLp.leftMargin = dp(56);
        heroLp.rightMargin = dp(56);
        heroLp.topMargin = dp(2);
        column.addView(hero, heroLp);
        this.column = column;

        apps = new Row(Catalog.APPS, getString(R.string.row_apps), column);
        apps.grid.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (wallBitmap != null && (l != ol || t != ot || r != or || b != ob)) refreshLiquidGlass();
        });
        // The glass is drawn for the capsule's size: one chip fewer, and it is drawn again.
        capsule.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            boolean glass = wallBitmap != null || "aurora".equals(backgroundMode);
            if (glass && (r - l != or - ol || b - t != ob - ot)) refreshLiquidGlass();
        });
        allApps = new Row(Catalog.ALL_APPS, getString(R.string.row_all_apps), column);
        allApps.setVisible(false);
        inputs = new Row(Catalog.INPUTS, getString(R.string.row_inputs), column);
        return root;
    }

    /**
     * The index of the tile below {@code tile}, or -1 when it is in the last line. Only the
     * last line of a grid can be shorter than the others: a tile with no tile directly under
     * it takes the last tile of the line below, the nearest one in that line.
     */
    private static int belowInGrid(ViewGroup parent, Tile tile) {
        int cols = ((Grid) parent).columns();
        int index = parent.indexOfChild(tile), count = parent.getChildCount();
        if (index / cols >= (count - 1) / cols) return -1;
        return Math.min(index + cols, count - 1);
    }

    /** True when the grid has another line above {@code tile}. */
    private static boolean aboveInGrid(ViewGroup parent, Tile tile) {
        int cols = ((Grid) parent).columns();
        return parent.indexOfChild(tile) - cols >= 0;
    }

    /**
     * The child of {@code strip} horizontally closest to {@code from}, restricted to its top
     * visual row so a wrapped grid does not match a tile several rows further down.
     */
    private static View nearest(ViewGroup strip, View from) {
        int n = strip.getChildCount();
        if (n == 0) return null;
        int[] at = new int[2];
        from.getLocationOnScreen(at);
        int x = at[0] + from.getWidth() / 2;
        int[] ys = new int[n];
        int topY = Integer.MAX_VALUE;
        for (int i = 0; i < n; i++) {
            strip.getChildAt(i).getLocationOnScreen(at);
            ys[i] = at[1];
            topY = Math.min(topY, at[1]);
        }
        View best = null;
        int bestGap = Integer.MAX_VALUE;
        for (int i = 0; i < n; i++) {
            if (ys[i] != topY) continue;
            View c = strip.getChildAt(i);
            c.getLocationOnScreen(at);
            int gap = Math.abs(at[0] + c.getWidth() / 2 - x);
            if (gap < bestGap) {
                bestGap = gap;
                best = c;
            }
        }
        return best;
    }

    private boolean locked() {
        return "on".equals(cfg.get(Config.LOCK));
    }

    private boolean atBottom() {
        return "bottom".equals(cfg.get(Config.POSITION));
    }

    /**
     * A chip in the corner. Options › Chip style picks its look: the text chip (the default), or
     * a round icon button whose name shows next to the icon only while it has the focus, so the
     * corner stays quiet and the remote still says where OK goes. {@code shape} and
     * {@code mark} are the two layers {@link Ui#chipIcon} tints; {@link #apply} draws them.
     */
    private TextView chip(String label, int shape, int mark, View.OnClickListener click) {
        TextView v = Ui.text(this, 14, Ui.TEXT, Ui.MEDIUM);
        v.setTag(new int[] {shape, mark});
        v.setContentDescription(label);
        v.setGravity(Gravity.CENTER);
        v.setFocusable(true);
        v.setClickable(true);
        v.setOnClickListener(click);
        v.setOnFocusChangeListener((view, has) -> {
            chipLook(v, has);
            view.animate().scaleX(has ? 1.06f : 1f).scaleY(has ? 1.06f : 1f).setDuration(110).start();
            if (has) focusBackground(null);
            if (has) setExpanded(false, true);
        });
        chipLook(v, false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(WRAP, WRAP);
        lp.leftMargin = dp(10);
        lp.topMargin = dp(6);
        v.setLayoutParams(lp);
        chips.add(v);
        return v;
    }

    /** Whether the background is a picture from the wallpapers folder. */
    private boolean usesPicture() {
        String b = cfg.get(Config.BACKGROUND);
        return "image".equals(b) || "adaptive-tint".equals(b);
    }

    private boolean iconChips() {
        String v = cfg.get("chips", "");
        return v.isEmpty() ? tvStyle() : "icons".equals(v);
    }

    /** Text and padding for the chip style: the name always for text, on focus only for icons. */
    private void chipLook(TextView c, boolean focused) {
        if (c == netChip) {
            updateNetChipLook(focused);
            return;
        }
        if (!iconChips()) {
            c.setText(c.getContentDescription());
            c.setCompoundDrawablePadding(0);
            c.setPadding(dp(18), dp(9), dp(18), dp(9));
            return;
        }
        c.setText(focused ? c.getContentDescription() : "");
        c.setCompoundDrawablePadding(focused ? dp(8) : 0);
        c.setPadding(dp(9), dp(8), dp(focused ? 14 : 9), dp(8));
    }

    private void apply() {
        applied = cfg.version();
        int accent = cfg.accent();
        boolean tv = tvStyle();
        boolean icons = iconChips();
        if (icons) {
            capsule.setBackground(Ui.liquidGlass(0x36FFFFFF, 0x16FFFFFF, 0x50FFFFFF, dp(1), dp(999)));
            capsule.setPadding(dp(4), dp(4), dp(4), dp(4));
            capsuleSep.setVisibility(locked() ? View.GONE : View.VISIBLE);
        } else {
            capsule.setBackground(null);
            capsule.setPadding(0, 0, 0, 0);
            capsuleSep.setVisibility(View.GONE);
        }
        capsule.setVisibility(locked() ? View.GONE : View.VISIBLE);
        for (TextView c : chips) {
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) c.getLayoutParams();
            lp.leftMargin = (icons || c == netChip) ? dp(icons ? 2 : 0) : dp(10);
            lp.topMargin = 0;
            c.setLayoutParams(lp);
            c.setTextSize(tv ? 12 : 14);
            if (c == netChip) {
                updateNetChip();
                continue;
            }
            Ui.focusStyle(c, accent, icons ? 0x00000000 : (tv ? 0x1AFFFFFF : 0x14FFFFFF), dp(icons ? 20 : 18));
            int[] art = (int[]) c.getTag();
            c.setCompoundDrawablesRelative(icons ? Ui.chipIcon(getDrawable(art[0]), getDrawable(art[1]),
                    accent, dp(20)) : null, null, null, null);
            chipLook(c, c.isFocused());
            // Next wallpaper does nothing without a picture behind the page (Aurora, a colour).
            boolean idle = c == wallChip && !usesPicture();
            c.setVisibility(locked() || idle ? View.GONE : View.VISIBLE);
        }
        // Apple TV style keeps the top left clear; Classic shows the clock and date there.
        line.setVisibility(tv ? View.GONE : View.VISIBLE);
        // The shelf's log reader and pin page only run while Top Shelf is on (in Apple TV style).
        if (tv && !"off".equals(cfg.get(Config.SHELF))) Shelf.start(this);
        apps.grid.fixedColumns = tv ? Integer.parseInt(cfg.get(Config.COLUMNS)) : 0;
        // Apple TV style moves each line of apps up into the dock's place: the last line needs a
        // screen of room under it to get there.
        column.setPadding(column.getPaddingLeft(), columnTop(), column.getPaddingRight(),
                tv ? getResources().getDisplayMetrics().heightPixels : dp(32));
        if (!tv) setDockLine(0);
        apps.grid.tray = tv;
        if (!tv) {
            expanded = false;
            dim.setAlpha(0f);
        }
        meter.setVisibility("on".equals(cfg.get(Config.MEMORY)) ? View.VISIBLE : View.GONE);
        meter.setAccent(accent);
        hero.setAccent(accent);
        spacer.setVisibility(!tv && atBottom() ? View.VISIBLE : View.GONE);
        apps.title.setText(getString("on".equals(cfg.get(Config.ALL_APPS))
                ? R.string.row_pinned_apps : R.string.row_apps).toUpperCase(Locale.ROOT));
        String state = artState();
        if (!state.equals(artState)) {
            artState = state;
            for (Item it : apps.all) it.artRequested = false;
        }
        render(apps);
        render(allApps);
        render(inputs);
        background();
        tick();
        scheduleWallRotate();
    }

    /** Rebuilds the app list, keeping loaded art for every package except {@code changed}. */
    private void loadApps(String changed) {
        int generation = ++appsGeneration;
        io.execute(() -> {
            List<Item> list = Catalog.apps(this);
            ui.post(() -> {
                if (generation != appsGeneration || isDestroyed()) return;
                for (Item fresh : list) {
                    for (Item old : apps.all) {
                        if (old.id.equals(fresh.id) && !old.id.equals(changed) && old.artRequested) {
                            fresh.banner = old.banner;
                            fresh.icon = old.icon;
                            fresh.artRequested = true;
                            fresh.backgroundColor = old.backgroundColor;
                        }
                    }
                }
                apps.all = list;
                render(apps);
                render(allApps);
            });
        });
    }

    private boolean heroShown() {
        return hero.getVisibility() == View.VISIBLE && hero.hasEntries();
    }

    /** Reads the library folder off the UI thread; the banner hides while it has no titles. */
    private void loadLibrary() {
        int generation = ++libraryGeneration;
        boolean on = "on".equals(cfg.get(Config.LIBRARY));
        io.execute(() -> {
            List<Library.Entry> list = on ? Library.load(this, cfg) : new ArrayList<>();
            ui.post(() -> {
                if (generation != libraryGeneration || isDestroyed()) return;
                boolean was = heroShown();
                hero.setEntries(list);
                if (was && !heroShown()) focusFirst();
                // A shorter top keeps the clock, banner and apps row on one screen.
                column.setPadding(0, columnTop(), 0, column.getPaddingBottom());
                adjustAppRowPosition();
            });
        });
    }

    private void loadInputs() {
        inputs.all = Catalog.inputs(this, tv);
        render(inputs);
    }

    /** The last-used times to sort {@code kind} by, or null when it keeps the user's order. */
    private Map<String, Long> recentFor(String kind) {
        return Catalog.APPS.equals(kind) && "recent".equals(cfg.get(Config.ORDER)) ? recent : null;
    }

    /** With App order › Recently used, re-sorts the apps row on the way back home. */
    private void refreshRecent() {
        if (recentFor(Catalog.APPS) == null) return;
        io.execute(() -> {
            Map<String, Long> times = Recent.times(this);
            ui.post(() -> {
                if (isDestroyed() || recentFor(Catalog.APPS) == null) return;
                List<Item> before = Catalog.visible(cfg, Catalog.APPS, apps.all, recent);
                recent = times;
                if (!before.equals(Catalog.visible(cfg, Catalog.APPS, apps.all, recent))) render(apps);
            });
        });
    }

    private void render(Row row) {
        if (moving != null && moving.kind.equals(row.kind)) stopMoving();
        View focused = getCurrentFocus();
        String keep = focused instanceof Tile && ((Tile) focused).kind.equals(row.kind)
                ? ((Tile) focused).item.id : null;
        boolean gridMode = "grid".equals(cfg.get(Config.LAYOUT));
        ViewGroup target = gridMode ? row.grid : row.strip;
        row.strip.removeAllViews();
        row.grid.removeAllViews();

        boolean enabled = !Catalog.INPUTS.equals(row.kind) || "on".equals(cfg.get(Config.INPUTS));
        List<Item> shown = enabled ? Catalog.visible(cfg, row.kind,
                row == allApps ? apps.all : row.all, recentFor(row.kind))
                : new ArrayList<>();
        int[] size = cardSize();
        int w = size[0], h = Catalog.isApp(row.kind) ? size[1] : Math.round(size[1] * 0.56f);
        String labels = tvStyle() ? "never" : cfg.get(Config.LABELS);
        int accent = cfg.accent();
        int index = 0, restore = -1;
        for (Item it : shown) {
            Tile t = new Tile(this, it, row.kind, Catalog.label(cfg, it), w, h, labels, accent);
            t.setOnClickListener(v -> open((Tile) v));
            t.setOnFocusChangeListener((v, has) -> {
                if (has) {
                    Tile tile = (Tile) v;
                    lastFocusedKind = tile.kind;
                    lastIds.put(tile.kind, tile.item.id);
                    focusBackground(tile.item);
                    spotlight(tile);
                    if (tvStyle() && tile.getParent() == apps.grid) {
                        setDockLine(lineOf(tile));
                        setExpanded(false, true);
                        showShelf(tile);
                    } else if (tvStyle()) {
                        // Inputs and All apps below the grid: the whole page, dimmed, as before.
                        setExpanded(true, true);
                    }
                }
            });
            t.setOnLongClickListener(v -> {
                if (!locked()) menu((Tile) v);
                return true;
            });
            if (gridMode) {
                target.addView(t, new ViewGroup.LayoutParams(WRAP, WRAP));
            } else {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(WRAP, WRAP);
                lp.rightMargin = dp(18);
                target.addView(t, lp);
            }
            if (it.id.equals(keep)) restore = index;
            index++;
            if (Catalog.isApp(row.kind) && (!it.artRequested
                    || "afterglow".equals(cfg.get(Config.TILE_STYLE)) && it.icon == null)) loadArt(it);
        }
        row.setVisible(!shown.isEmpty());
        if (tvStyle() && row.title.getVisibility() == View.VISIBLE) row.title.setVisibility(View.INVISIBLE);
        if (row == apps && tvStyle()) setExpanded(expanded, false);
        adjustAppRowPosition();
        if (shown.isEmpty()) {
            // Nothing is left to come back to: forget the tile that used to be here.
            lastIds.remove(row.kind);
        }
        if (restore >= 0) {
            target.getChildAt(restore).requestFocus();
        } else if (keep != null && target.getChildCount() > 0) {
            target.getChildAt(0).requestFocus();
        } else if (getCurrentFocus() == null || !landed) {
            focusFirst();
        }
    }

    private boolean isInputsHidden() {
        if (inputs == null || !"on".equals(cfg.get(Config.INPUTS))) return true;
        return inputs.title.getVisibility() != View.VISIBLE;
    }

    private int appRowShift() {
        int titleH = apps.title.getHeight();
        if (titleH <= 0) {
            apps.title.measure(
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            titleH = apps.title.getMeasuredHeight();
        }
        if (titleH <= 0) titleH = dp(38);
        int scrollH = cardSize()[1] + dp(46);
        int desired = Math.round((titleH + scrollH) * 0.70f);

        int screenH = getResources().getDisplayMetrics().heightPixels;
        int headH = head != null && head.getHeight() > 0 ? head.getHeight() : 0;
        if (headH <= 0 && head != null) {
            head.measure(
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            headH = head.getMeasuredHeight();
        }
        if (headH <= 0) headH = dp(96);
        int maxShift = Math.max(0, screenH - dp(40) - headH - titleH - scrollH - dp(32));
        return Math.min(desired, maxShift);
    }

    private boolean tvStyle() {
        return "tv".equals(cfg.get(Config.STYLE));
    }

    /**
     * Space above the page. A shorter top keeps the clock, banner and apps row on one screen
     * with the library banner; Apple TV style puts its buttons higher, leaving the Top Shelf
     * the height for two large cards.
     */
    private int columnTop() {
        if (heroShown()) return dp(26);
        return tvStyle() ? dp(20) : dp(40);
    }

    /** Where Apple TV style's first line of apps sits on the home screen, as a share of its height. */
    private static final float TV_ROW = 0.62f;

    /**
     * The first line's top on screen. With Peek on it sits lower, so only the top
     * {@code dp(52)} of the next line (less the room a tile keeps for its name) shows above the bottom edge, as on Apple TV.
     */
    private int tvRowTop() {
        int screenH = getResources().getDisplayMetrics().heightPixels;
        if (!"on".equals(cfg.get(Config.PEEK))) return Math.round(screenH * TV_ROW);
        return Math.max(Math.round(screenH * 0.5f), screenH - dp(52) - dp(18) - cardSize()[1]);
    }

    /** The apps title's top margin that puts the first line of tiles at {@link #TV_ROW}. */
    private int tvShift() {
        int titleH = apps.title.getHeight();
        if (titleH <= 0) {
            apps.title.measure(View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            titleH = apps.title.getMeasuredHeight();
        }
        int headH = head.getHeight();
        if (headH <= 0) {
            head.measure(View.MeasureSpec.makeMeasureSpec(
                    getResources().getDisplayMetrics().widthPixels, View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            headH = head.getMeasuredHeight();
        }
        int firstTop = column.getPaddingTop() + headH + titleH + apps.grid.getPaddingTop();
        return Math.max(0, tvRowTop() - firstTop);
    }

    private int lineOf(Tile t) {
        int cols = Math.max(1, apps.grid.fixedColumns);
        return Math.max(0, apps.grid.indexOfChild(t)) / cols;
    }

    @Override
    public void shelfChanged(String pkg) {
        if (shelfOwner != null && shelfOwner.item.id.equals(pkg)) {
            shelfKey = "";
            showShelf(shelfOwner);
        }
    }

    private int SHELF_PAD() {
        return dp(12);
    }

    /** Wide enough that a focused card's 5% growth still leaves clear space beside it. */
    private int SHELF_GAP() {
        return dp(36);
    }

    /** Room between app tiles in Apple TV style, for the same reason. */
    private int TV_TILE_GAP() {
        return dp(30);
    }


    /** Fills the Top Shelf with {@code owner}'s titles, or hides it when the app has none. */
    private void showShelf(Tile owner) {
        if (!tvStyle() || "off".equals(cfg.get(Config.SHELF))) {
            shelf.setVisibility(View.GONE);
            return;
        }
        shelfOwner = owner;
        int cols = Math.max(1, apps.grid.fixedColumns);
        // The shelf scrolls, so it takes more than a screen's width of titles.
        List<Shelf.Entry> list = Shelf.hidden(cfg, owner.item.id)
                ? new ArrayList<>() : Shelf.forApp(owner.item.id, 10);
        StringBuilder key = new StringBuilder(owner.item.id);
        for (Shelf.Entry e : list) key.append('|').append(e.title).append(Shelf.pinned(e) ? "*" : "");
        if (key.toString().equals(shelfKey)) return;
        shelfKey = key.toString();
        View had = getCurrentFocus();
        String keepTitle = had instanceof ShelfCard && had.getParent() == shelfStrip ? ((ShelfCard) had).entry.title : null;
        shelfStrip.removeAllViews();
        if (list.isEmpty()) {
            shelf.animate().alpha(0f).setDuration(160).withEndAction(() -> {
                if (shelfStrip.getChildCount() == 0) shelf.setVisibility(View.GONE);
            }).start();
            return;
        }
        int[] size = shelfCardSize();
        int w = size[0], h = size[1];
        int color = owner.item.backgroundColor != 0 ? owner.item.backgroundColor : 0xFF2A2D35;
        int[] brand = BrandColors.forPackage(owner.item.id);
        if (owner.item.backgroundColor == 0 && brand != null) color = brand[0];
        for (Shelf.Entry e : list) {
            boolean pin = Shelf.pinned(e);
            ShelfCard card = new ShelfCard(this, e, w, h, color);
            card.pinned = pin;
            card.setOnClickListener(v -> openEntry(((ShelfCard) v).entry));
            card.setOnLongClickListener(v -> {
                shelfMenu((ShelfCard) v);
                return true;
            });
            card.setOnFocusChangeListener((v, has) -> {
                if (!has) return;
                Shelf.Entry x = ((ShelfCard) v).entry;
                setExpanded(false, true);
                // The focused card keeps its place at the left edge, as on Apple TV.
                shelfScroll.smoothScrollTo(Math.max(0, v.getLeft() - shelfStrip.getPaddingLeft()), 0);
                spotTitle.setText(x.title);
                String sub = x.subtitle == null || x.subtitle.isEmpty() ? x.description
                        : x.description.isEmpty() ? x.subtitle : x.subtitle + "  \u00b7  " + x.description;
                spotDesc.setText(sub);
                spotDesc.setVisibility(sub.isEmpty() ? View.GONE : View.VISIBLE);
            });
            card.setOnKeyListener((v, code, ev) -> {
                // Take the press as well as the release: Home opens Options on the press otherwise.
                if (code != KeyEvent.KEYCODE_MENU) return false;
                if (ev.getAction() == KeyEvent.ACTION_UP) shelfMenu((ShelfCard) v);
                return true;
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h + card.nameH);
            lp.rightMargin = SHELF_GAP();
            shelfStrip.addView(card, lp);
            // Pinning reorders the shelf; stay on the title that was pinned.
            if (e.title.equals(keepTitle)) card.post(card::requestFocus);
            io.execute(() -> {
                File f = Shelf.image(e);
                Bitmap b = f == null ? null : decode(f, w, h);
                if (b != null) ui.post(() -> card.setBitmap(b));
            });
        }
        shelfScroll.scrollTo(0, 0);
        int top = shelfBottom() - (2 * SHELF_PAD() + h + ShelfCard.nameHeight(this));
        if (shelfLp.topMargin != 0 || shelf.getPaddingTop() != top) {
            shelfLp.topMargin = 0;
            shelf.setLayoutParams(shelfLp);
            shelf.setPadding(shelfLp.leftMargin > 0 ? 0 : 0, Math.max(0, top), 0, dp(24));
        }
        shelf.setVisibility(View.VISIBLE);
        shelf.setAlpha(0f);
        shelf.animate().alpha(expanded ? 0f : 1f).setDuration(160).start();
    }

    private void openEntry(Shelf.Entry e) {
        // Recently watched from a media session has no link: open the app, whose own
        // Continue Watching usually leads.
        if (e.link == null || e.link.isEmpty()) {
            Intent launch = getPackageManager().getLeanbackLaunchIntentForPackage(e.pkg);
            if (launch == null) launch = getPackageManager().getLaunchIntentForPackage(e.pkg);
            if (launch != null) startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return;
        }
        Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(e.link)).setPackage(e.pkg)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(i);
        } catch (ActivityNotFoundException ex) {
            Intent launch = getPackageManager().getLeanbackLaunchIntentForPackage(e.pkg);
            if (launch != null) startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        }
    }

    private void shelfMenu(ShelfCard card) {
        if (locked()) return;
        boolean pin = Shelf.pinned(card.entry);
        new AlertDialog.Builder(this, Ui.DIALOG)
                .setTitle(card.entry.title)
                .setItems(new String[] {"Open", pin ? "Unpin" : "Pin to shelf", "Remove from Continue Watching"}, (d, which) -> {
                    if (which == 0) {
                        openEntry(card.entry);
                    } else if (which == 1) {
                        Shelf.pin(card.entry, !pin);
                        Toast.makeText(this, pin ? "Unpinned" : "Pinned", Toast.LENGTH_SHORT).show();
                    } else {
                        if (pin) Shelf.pin(card.entry, false);
                        Shelf.remove(card.entry);
                        Toast.makeText(this, "Removed", Toast.LENGTH_SHORT).show();
                    }
                })
                .show();
    }

    /**
     * Apple TV style: on the first line the rest of the grid is hidden (or peeks, with Peek on);
     * below it the page has slid up, the background dims and the big name gives way.
     */
    private void setExpanded(boolean on, boolean animate) {
        if (!tvStyle()) return;
        expanded = on;
        long d = animate ? 220 : 0;
        dim.animate().alpha(on ? 1f : 0f).setDuration(d).start();
        spot.animate().alpha(on ? 0f : 1f).setDuration(d).start();
        shelf.animate().alpha(on ? 0f : 1f).setDuration(d).start();
        boolean peek = "on".equals(cfg.get(Config.PEEK));
        int cols = Math.max(1, apps.grid.fixedColumns);
        for (int i = 0; i < apps.grid.getChildCount(); i++) {
            View t = apps.grid.getChildAt(i);
            int line = i / cols;
            // Expanded (Inputs below): every line. Otherwise the dock's line, and the next one
            // when Peek is on; the lines above have slid off the top.
            float rest = on ? 1f : line == dockLine ? 1f : line == dockLine + 1 && peek ? 1f : 0f;
            // Not t.animate(): the tile's own focus scale shares that animator and cancels it.
            if (animate && t.getAlpha() != rest) {
                android.animation.ObjectAnimator.ofFloat(t, View.ALPHA, rest).setDuration(d).start();
            } else if (!animate) {
                t.setAlpha(rest);
            }
        }
    }

    /** Apple TV style: which line of apps sits in the dock's place, its tray behind it. */
    private void setDockLine(int line) {
        if (line == dockLine) return;
        dockLine = line;
        apps.grid.trayLine = line;
        apps.grid.invalidate();
    }

    /** The shelf's lowest point: just above the dock's tray. */
    private int shelfBottom() {
        return tvRowTop() - dp(20);
    }

    /** Where the buttons at the top end: the shelf's cards stay below them. */
    private int headBottom() {
        int headH = head.getHeight();
        if (headH <= 0) {
            head.measure(View.MeasureSpec.makeMeasureSpec(
                    getResources().getDisplayMetrics().widthPixels, View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            headH = head.getMeasuredHeight();
        }
        return columnTop() + headH;
    }

    /**
     * Apple TV's Continue Watching cards: two across, the third showing only its edge so the
     * row reads as one that scrolls. As tall as fits between the buttons at the top and the
     * dock; narrower if that is short.
     */
    private int[] shelfCardSize() {
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int room = shelfBottom() - headBottom() - 2 * SHELF_PAD() - ShelfCard.nameHeight(this);
        int two = (screenW - dp(56) - 2 * SHELF_GAP() - dp(20)) / 2;
        int w = Math.min(two, Math.max(dp(160), room) * 16 / 9);
        return new int[] {w, w * 9 / 16};
    }

    private void adjustAppRowPosition() {
        if (apps == null || apps.title == null) return;
        ViewGroup.LayoutParams params = apps.title.getLayoutParams();
        if (!(params instanceof LinearLayout.LayoutParams)) return;
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) params;
        // The library banner takes that space when it shows, and so does All apps. With Home
        // position › Bottom the spacer already puts the apps on the bottom edge: the shift is
        // measured from the display, not the page, and could push them below it.
        int targetMargin = tvStyle() ? tvShift()
                : (!atBottom() && !"grid".equals(cfg.get(Config.LAYOUT)) && isInputsHidden()
                && !heroShown() && allApps.title.getVisibility() != View.VISIBLE) ? appRowShift() : 0;
        if (lp.topMargin != targetMargin) {
            lp.topMargin = targetMargin;
            apps.title.setLayoutParams(lp);
        }
    }

    private void loadArt(Item it) {
        it.artRequested = true;
        Runnable job = artJob(it, "afterglow".equals(cfg.get(Config.TILE_STYLE)));
        io.execute(() -> {
            job.run();
            ui.post(() -> {
                for (Row row : new Row[] {apps, allApps}) {
                    ViewGroup tiles = row.tiles();
                    for (int i = 0; i < tiles.getChildCount(); i++) tiles.getChildAt(i).invalidate();
                }
                if (focusedItem() == it) focusBackground(it);
            });
        });
    }

    private Item focusedItem() {
        View focused = getCurrentFocus();
        return focused instanceof Tile ? ((Tile) focused).item : null;
    }

    private void focusBackground(Item it) {
        String mode = cfg.get(Config.BACKGROUND);
        if (!resumed || !"adaptive".equals(mode) && !"adaptive-tint".equals(mode)
                && !"spotlight".equals(mode) && !"aurora".equals(mode)) return;
        if ("adaptive-tint".equals(mode) && !tintWallpaper) return;
        if (it != null && it.info != null && it.backgroundColor == 0 && !it.colorRequested
                && (it.banner != null || it.icon != null)) {
            it.colorRequested = true;
            colorIo.execute(() -> {
                int color = FocusColor.from(it.banner != null ? it.banner : it.icon);
                ui.post(() -> {
                    it.backgroundColor = color;
                    if (focusedItem() == it) focusBackground(it);
                });
            });
        }
        int color = it == null || it.backgroundColor == 0 ? FocusColor.FALLBACK : it.backgroundColor;
        if ("adaptive-tint".equals(mode)) color = FocusColor.tint(color);
        if (color == targetColor) return;
        targetColor = color;
        stopColorAnimation();
        boolean animate = Settings.Global.getFloat(getContentResolver(), "animator_duration_scale", 1f) != 0f;
        // The glass over Aurora is rendered at once from the colour Aurora is moving to, and fades
        // in alongside it, instead of after the fade had ended (it lagged by about half a second).
        if ("aurora".equals(backgroundMode)) refreshLiquidGlass(animate ? COLOR_MS : 0);
        if (!animate) {
            setAdaptiveColor(color);
            return;
        }
        colorAnimation = ValueAnimator.ofArgb(displayedColor, color);
        colorAnimation.setDuration(COLOR_MS);
        colorAnimation.addUpdateListener(a -> setAdaptiveColor((Integer) a.getAnimatedValue()));
        colorAnimation.start();
    }

    private void setAdaptiveColor(int color) {
        displayedColor = color;
        if ("adaptive-tint".equals(backgroundMode)) tint.setBackgroundColor(color);
        else if ("aurora".equals(backgroundMode)) {
            aurora.setColor(color);
        }
        else if ("spotlight".equals(backgroundMode)) {
            glow.setColors(new int[] {shade(color, 0.55f), shade(color, 0.2f), SPOT_BASE});
        } else root.setBackgroundColor(color);
    }

    /** The colour darkened to `f` of its brightness, opaque. */
    private static int shade(int color, float f) {
        return Color.rgb(Math.round(Color.red(color) * f), Math.round(Color.green(color) * f),
                Math.round(Color.blue(color) * f));
    }

    /** Spotlight's large name of the focused app, faded in when it changes. */
    private void spotlight(Tile t) {
        if (spot.getVisibility() != View.VISIBLE || !Catalog.isApp(t.kind)) return;
        spotDesc.setVisibility(View.GONE);
        CharSequence name = Catalog.label(cfg, t.item);
        if (name.toString().contentEquals(spotTitle.getText())) return;
        spotTitle.setText(name);
        spotTitle.setAlpha(0f);
        spotTitle.animate().alpha(1f).setDuration(160).start();
    }

    private void stopColorAnimation() {
        if (colorAnimation != null) {
            colorAnimation.cancel();
            colorAnimation = null;
        }
    }

    private int[] cardSize() {
        if (tvStyle()) {
            int cols = Integer.parseInt(cfg.get(Config.COLUMNS));
            int w = (getResources().getDisplayMetrics().widthPixels - 2 * dp(56) - (cols - 1) * TV_TILE_GAP()) / cols;
            return new int[] {w, w * 9 / 16};
        }
        switch (cfg.get(Config.TILES)) {
            case "small":
                return new int[] {dp(144), dp(81)};
            case "large":
                return new int[] {dp(224), dp(126)};
            default:
                return new int[] {dp(180), dp(101)};
        }
    }

    /**
     * The tile of {@code kind} that was focused last, or null when there is none left.
     */
    private View rememberedTile(String kind) {
        if (kind == null) return null;
        String id = lastIds.get(kind);
        if (id == null) return null;
        View v = findTile(kind, id);
        if (v == null) {
            // The tile is gone: the row was rebuilt without it.
            lastIds.remove(kind);
        }
        return v;
    }

    /** The tile with this id in the row of {@code kind}, or null when there is none. */
    private View findTile(String kind, String id) {
        if (kind == null || id == null) return null;
        Row row = row(kind);
        if (row == null || row.title.getVisibility() != View.VISIBLE) return null;
        ViewGroup tiles = row.tiles();
        for (int i = 0; i < tiles.getChildCount(); i++) {
            View v = tiles.getChildAt(i);
            if (v instanceof Tile
                    && ((Tile) v).kind.equals(kind)
                    && ((Tile) v).item.id.equals(id)) {
                return v;
            }
        }
        return null;
    }

    private Row[] rows() {
        return new Row[] {apps, allApps, inputs};
    }

    private Row row(String kind) {
        for (Row row : rows()) if (row.kind.equals(kind)) return row;
        return null;
    }

    /** The next nonempty section in this direction, skipping hidden sections. */
    private View adjacentTile(String kind, int step, View from) {
        Row[] sections = rows();
        for (int i = 0; i < sections.length; i++) {
            if (!sections[i].kind.equals(kind)) continue;
            for (int j = i + step; j >= 0 && j < sections.length; j += step) {
                Row next = sections[j];
                if (next.title.getVisibility() != View.VISIBLE) continue;
                View remembered = rememberedTile(next.kind);
                if (remembered != null) return remembered;
                View nearest = nearest(next.tiles(), from);
                if (nearest != null) return nearest;
            }
            break;
        }
        return null;
    }

    private void focusFirst() {
        View first = null;
        for (Row row : rows()) {
            row.scroll.scrollTo(0, 0);
            if (first == null) first = row.tiles().getChildAt(0);
        }
        landed = apps.tiles().getChildCount() > 0 || allApps.tiles().getChildCount() > 0;
        if (first == null) first = chips.get(0);
        first.requestFocus();
    }

    private void tick() {
        String mode = cfg.get(Config.CLOCK);
        boolean h24 = "24h".equals(mode) || "auto".equals(mode) && DateFormat.is24HourFormat(this);
        Date now = new Date();
        if (h24) {
            clock.setText(DateFormat.format("HH:mm", now));
        } else {
            SpannableString half = new SpannableString(" " + DateFormat.format("a", now));
            half.setSpan(new RelativeSizeSpan(0.36f), 0, half.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            clock.setText(DateFormat.format("h:mm", now));
            clock.append(half);
        }
        Locale locale = Locale.getDefault();
        date.setText(DateFormat.format(DateFormat.getBestDateTimePattern(locale, "EEEEdMMMM"), now));
        if (meter.getVisibility() == View.VISIBLE) {
            meter.update((android.app.ActivityManager) getSystemService(Context.ACTIVITY_SERVICE));
        }
        // hourly and time-of-day rotations change while the screen stays open; a no-op otherwise
        background();
        // A pin for set hours (the morning video) comes and goes on its own; unchanged, a no-op.
        if (shelfOwner != null && tvStyle() && !expanded && shelf != null) showShelf(shelfOwner);
    }

    private void background() {
        String mode = cfg.get(Config.BACKGROUND);
        boolean wasAurora = "aurora".equals(backgroundMode);
        boolean spotMode = "spotlight".equals(mode);
        // The big name sits above a single row of apps; a grid or All apps would run into it.
        boolean tv = tvStyle();
        boolean glowMode = spotMode || "aurora".equals(mode);
        spot.setVisibility(!tv && spotMode && !"grid".equals(cfg.get(Config.LAYOUT))
                && !"on".equals(cfg.get(Config.ALL_APPS)) ? View.VISIBLE : View.GONE);
        spotTitle.setTextSize(tv ? 30 : 44);
        int screenH = getResources().getDisplayMetrics().heightPixels;
        int spotTop = tv ? tvRowTop() - dp(84) : Math.round(screenH * 0.25f);
        if (spotLp.topMargin != spotTop) {
            spotLp.topMargin = spotTop;
            spot.setLayoutParams(spotLp);
        }
        Tile.focusScale = tv ? 1.1f : (spotMode ? 1.12f : 1.08f);
        Tile.focusRing = !tv;
        for (Row r : new Row[] {apps, allApps, inputs}) {
            if (r != null) r.grid.setHGap(tv ? TV_TILE_GAP() : dp(18));
        }
        boolean image = "image".equals(mode) || "adaptive-tint".equals(mode);
        File file = image ? cfg.wallpaper() : null;
        tintWallpaper = "adaptive-tint".equals(mode) && file != null;
        if ("adaptive".equals(mode)) {
            if (!mode.equals(backgroundMode)) {
                stopColorAnimation();
                targetColor = 0;
                root.setBackgroundColor(FocusColor.FALLBACK);
                displayedColor = FocusColor.FALLBACK;
                tint.setBackgroundColor(Color.TRANSPARENT);
            }
            backgroundMode = mode;
            focusBackground(focusedItem());
        } else if (glowMode) {
            if (!mode.equals(backgroundMode)) {
                stopColorAnimation();
                targetColor = 0;
                root.setBackgroundColor(spotMode ? SPOT_BASE : Aurora.BASE);
                tint.setBackground(spotMode ? glow : aurora);
                backgroundMode = mode;
                setAdaptiveColor(FocusColor.FALLBACK);
            }
            backgroundMode = mode;
            focusBackground(focusedItem());
            View f = getCurrentFocus();
            if (f instanceof Tile) spotlight((Tile) f);
        } else if ("adaptive-tint".equals(mode)) {
            root.setBackgroundColor(file == null ? cfg.background() : Color.BLACK);
            if (!mode.equals(backgroundMode) || file == null) {
                stopColorAnimation();
                targetColor = 0;
                tint.setBackgroundColor(Color.TRANSPARENT);
                displayedColor = Color.TRANSPARENT;
            }
            backgroundMode = mode;
            if (tintWallpaper) focusBackground(focusedItem());
        } else {
            stopColorAnimation();
            targetColor = 0;
            backgroundMode = mode;
            tint.setBackgroundColor(Color.TRANSPARENT);
            root.setBackgroundColor(cfg.background());
        }
        // The glass over Aurora samples Aurora itself; leaving it, the glass goes back to plain.
        if (wasAurora != "aurora".equals(backgroundMode)) refreshLiquidGlass();
        int dim = Integer.parseInt(cfg.get(Config.DIM));
        if (file == null) {
            shade.setBackgroundColor(Color.TRANSPARENT);
        } else {
            int mid = Math.round(dim * 255f / 100f);
            int top = Math.max(mid, 0x5C);
            int bot = Math.max(mid, 0x8F);
            GradientDrawable scrim = new GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    new int[] {Color.argb(top, 7, 10, 18), Color.argb(mid, 7, 10, 18),
                            Color.argb(mid, 7, 10, 18), Color.argb(bot, 7, 10, 18)});
            shade.setBackground(scrim);
        }
        String blur = cfg.get(Config.BLUR);
        String key = file == null ? null : file.getPath() + ":" + file.lastModified() + ":" + blur;
        if (key == null ? wallKey == null : key.equals(wallKey)) return;
        wallKey = key;
        if (file == null) {
            wallBitmap = null;
            wallPrev.setImageDrawable(null);
            wall.setImageDrawable(null);
            refreshLiquidGlass();
            return;
        }
        io.execute(() -> {
            Bitmap raw = decode(file, getResources().getDisplayMetrics().widthPixels,
                    getResources().getDisplayMetrics().heightPixels);
            Bitmap b = raw == null || "off".equals(blur) ? raw
                    : LiquidGlass.soften(raw, "frosted".equals(blur) ? 28 : 6);
            ui.post(() -> {
                if (!key.equals(wallKey) || b == null) return;
                wallBitmap = b;
                Drawable prev = wall.getDrawable();
                if (prev != null) {
                    wallPrev.setImageDrawable(prev);
                    wall.setAlpha(0f);
                    wall.setImageBitmap(b);
                    wall.animate().alpha(1f).setDuration(450).start();
                } else {
                    wall.setImageBitmap(b);
                }
                refreshLiquidGlass();
            });
        });
    }

    /** Rebuilds the real optical Liquid Glass bitmaps for the dock and top-right capsule. */
    private void refreshLiquidGlass() {
        refreshLiquidGlass(0);
    }

    /**
     * As {@link #refreshLiquidGlass()}; with {@code fadeMs} the new glass fades in over the old
     * within that time from now (the rest of it once rendering took its share), else it replaces it.
     */
    private void refreshLiquidGlass(int fadeMs) {
        final int gen = ++glassGeneration;
        final long started = android.os.SystemClock.uptimeMillis();
        final boolean overAurora = (wallBitmap == null || wallBitmap.isRecycled()) && "aurora".equals(backgroundMode);
        final int auroraColor = targetColor != 0 ? targetColor : displayedColor;
        Bitmap glassSource = wallBitmap != null && !wallBitmap.isRecycled() ? wallBitmap
                : overAurora ? auroraBitmap(auroraColor) : null;
        if (glassSource == null) {
            if (apps != null) apps.grid.setGlassBitmap(null);
            if (capsule != null && iconChips()) {
                capsule.setBackground(Ui.liquidGlass(0x36FFFFFF, 0x16FFFFFF, 0x50FFFFFF, dp(1), dp(999)));
            }
            return;
        }
        root.post(() -> {
            if (gen != glassGeneration || glassSource.isRecycled()) return;
            final Bitmap src = glassSource;
            final int sw = getResources().getDisplayMetrics().widthPixels;
            final int sh = getResources().getDisplayMetrics().heightPixels;
            final Rect dockRect = apps != null ? apps.grid.trayScreenRect() : null;
            final Rect capRect;
            if (capsule != null && iconChips() && capsule.getWidth() > 0 && capsule.getHeight() > 0) {
                int[] at = new int[2];
                capsule.getLocationOnScreen(at);
                capRect = new Rect(at[0], at[1], at[0] + capsule.getWidth(), at[1] + capsule.getHeight());
            } else {
                capRect = null;
            }
            final float dockR = dp(28);
            final float capR = capRect != null ? capRect.height() * 0.5f : dp(20);
            final String key = overAurora ? auroraColor + "|" + dockRect + "|" + capRect + "|" + sw + "x" + sh : null;
            final Bitmap[] cached = key != null ? glassCache.get(key) : null;
            Runnable render = () -> {
                Bitmap dockBmp = cached != null ? cached[0] : dockRect != null ? LiquidGlass.render(src, sw, sh, dockRect, dockR) : null;
                Bitmap capBmp = cached != null ? cached[1] : capRect != null ? LiquidGlass.render(src, sw, sh, capRect, capR) : null;
                ui.post(() -> {
                    if (key != null && cached == null) glassCache.put(key, new Bitmap[] {dockBmp, capBmp});
                    if (gen != glassGeneration) return;
                    // Whatever of the fade is left once rendering is done, but never a jump.
                    int fade = fadeMs <= 0 ? 0
                            : (int) Math.max(120, fadeMs - (android.os.SystemClock.uptimeMillis() - started));
                    if (apps != null) apps.grid.setGlassBitmap(dockBmp, fade);
                    if (capsule != null && iconChips() && capBmp != null) {
                        android.graphics.drawable.Drawable now = new android.graphics.drawable.BitmapDrawable(getResources(), capBmp);
                        android.graphics.drawable.Drawable was = capsule.getBackground();
                        if (fade > 0 && was != null) {
                            // The old glass stays whole underneath while the new one comes up over it.
                            if (was instanceof android.graphics.drawable.TransitionDrawable) {
                                android.graphics.drawable.TransitionDrawable t = (android.graphics.drawable.TransitionDrawable) was;
                                was = t.getDrawable(1);
                            }
                            android.graphics.drawable.TransitionDrawable t = new android.graphics.drawable.TransitionDrawable(
                                    new android.graphics.drawable.Drawable[] {was, now});
                            capsule.setBackground(t);
                            t.startTransition(fade);
                            // Then the new glass alone: the old one under it showed at its soft edge.
                            final android.graphics.drawable.Drawable end = now;
                            capsule.postDelayed(() -> {
                                if (capsule.getBackground() == t) capsule.setBackground(end);
                            }, fade + 32);
                        } else {
                            capsule.setBackground(now);
                        }
                    }
                });
            };
            if (cached != null) render.run();
            else glassIo.execute(render);
        });
    }

    /**
     * Aurora at {@code color} drawn small, for the glass to sample as it would a photo: the colour
     * Aurora ends on, so the glass can be made while Aurora is still fading to it.
     */
    private Bitmap auroraBitmap(int color) {
        int sw = getResources().getDisplayMetrics().widthPixels;
        int sh = getResources().getDisplayMetrics().heightPixels;
        if (aurora.getBounds().isEmpty()) aurora.setBounds(0, 0, sw, sh);
        glassAurora.setBounds(aurora.getBounds());
        glassAurora.setColor(color);
        Bitmap b = Bitmap.createBitmap(Math.max(1, sw / 4), Math.max(1, sh / 4), Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        c.scale(b.getWidth() / (float) glassAurora.getBounds().width(), b.getHeight() / (float) glassAurora.getBounds().height());
        c.translate(-glassAurora.getBounds().left, -glassAurora.getBounds().top);
        glassAurora.draw(c);
        return b;
    }

    private void scheduleWallRotate() {
        ui.removeCallbacks(wallRotate);
        if (!resumed) return;
        long ms = Config.rotateMs(cfg.get(Config.ROTATE));
        if (ms > 0) ui.postDelayed(wallRotate, ms);
    }

    private void rotateWallpaperTick() {
        if (!resumed) return;
        background();
        scheduleWallRotate();
    }

    private static Bitmap decode(File f, int w, int h) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(f.getPath(), o);
        o.inSampleSize = 1;
        while (o.outWidth / (o.inSampleSize * 2) >= w && o.outHeight / (o.inSampleSize * 2) >= h) {
            o.inSampleSize *= 2;
        }
        o.inJustDecodeBounds = false;
        return BitmapFactory.decodeFile(f.getPath(), o);
    }

    private void openNetworkSettings() {
        Intent wifi = new Intent(Settings.ACTION_WIFI_SETTINGS);
        if (wifi.resolveActivity(getPackageManager()) != null) {
            launch(wifi, null);
            return;
        }
        openSettings();
    }

    private void startNetworkWatch() {
        if (cm == null) cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        checkNetwork();
        if (cm == null || netWatch != null) return;
        netWatch = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network n) { ui.post(Home.this::checkNetwork); }
            @Override public void onLost(Network n) { ui.post(Home.this::checkNetwork); }
            @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities caps) {
                ui.post(Home.this::checkNetwork);
            }
        };
        try {
            cm.registerNetworkCallback(new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), netWatch);
        } catch (RuntimeException ignored) {
            netWatch = null;
        }
    }

    private void stopNetworkWatch() {
        if (cm != null && netWatch != null) {
            try {
                cm.unregisterNetworkCallback(netWatch);
            } catch (RuntimeException ignored) {}
            netWatch = null;
        }
    }

    /**
     * Checks physical transports (Wi-Fi / Ethernet / Cellular) rather than relying solely on the
     * active network so a local VPN such as personalDNSfilter does not mask a dropped Wi-Fi link.
     */
    private boolean hasPhysicalInternet() {
        if (cm == null) return true;
        try {
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities c = cm.getNetworkCapabilities(n);
                if (c == null || !c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue;
                if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                        || c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                        || c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                    return true;
                }
            }
            return false;
        } catch (RuntimeException ignored) {
            return true;
        }
    }

    private void checkNetwork() {
        boolean physical = hasPhysicalInternet();
        if (!physical) {
            netOnline = false;
            netTesting = false;
            netMbps = -1;
            if (netChip != null) updateNetChip();
            return;
        }
        // Physical link is up; verify real internet reachability in the background so a router
        // without internet still flips to Offline automatically without needing a click.
        if (netChip != null) updateNetChip();
        // Wi-Fi reports capability changes often; with no internet each check waits the full
        // timeout, so a burst of callbacks becomes one check now and at most one after it.
        if (netChecking) {
            netRecheck = true;
            return;
        }
        netChecking = true;
        net.execute(() -> {
            boolean reachable = false;
            try (java.net.Socket s = new java.net.Socket()) {
                s.connect(new java.net.InetSocketAddress("1.1.1.1", 443), 2500);
                reachable = true;
            } catch (Exception ignored) {
                reachable = false;
            }
            final boolean ok = reachable;
            ui.post(() -> {
                if (ok != netOnline) {
                    netOnline = ok;
                    if (!ok) {
                        netTesting = false;
                        netMbps = -1;
                    }
                    if (netChip != null) updateNetChip();
                }
                netChecking = false;
                if (netRecheck) {
                    netRecheck = false;
                    checkNetwork();
                }
            });
        });
    }

    private void updateNetChip() {
        if (netChip == null || cfg == null) return;
        boolean icons = iconChips();
        int accent = cfg.accent();
        int size = dp(20);
        if (!netOnline) {
            Ui.offlineStyle(netChip, dp(20), dp(1));
            netChip.setCompoundDrawablesRelative(icons ? Ui.chipIconColors(
                    getDrawable(R.drawable.chip_wifi_off), getDrawable(R.drawable.chip_wifi_off_mark),
                    0xFF141108, 0xFFFDE68A, 0xFFFBBF24, size) : null, null, null, null);
        } else {
            Ui.focusStyle(netChip, accent, icons ? 0x00000000 : (tvStyle() ? 0x1AFFFFFF : 0x14FFFFFF),
                    dp(icons ? 20 : 18));
            netChip.setCompoundDrawablesRelative(icons ? Ui.chipIcon(
                    getDrawable(R.drawable.chip_wifi), getDrawable(R.drawable.chip_wifi_mark),
                    accent, size) : null, null, null, null);
        }
        updateNetChipLook(netChip.isFocused());
        netChip.setVisibility(locked() ? View.GONE : View.VISIBLE);
    }

    private void updateNetChipLook(boolean focused) {
        if (netChip == null) return;
        if (!focused && !netTesting && netMbps > 0) netMbps = -1;
        boolean icons = iconChips();
        if (!netOnline) {
            String label = getString(focused ? R.string.network_offline_focus : R.string.network_offline);
            netChip.setText(label);
            netChip.setContentDescription(label);
            netChip.setCompoundDrawablePadding(icons ? dp(7) : 0);
            netChip.setPadding(dp(icons ? 10 : 14), dp(8), dp(icons ? 12 : 14), dp(8));
            return;
        }
        String label = netTesting ? getString(R.string.network_testing)
                : netMbps > 0 ? getString(R.string.network_mbps, netMbps)
                : getString(R.string.network_wifi);
        netChip.setContentDescription(label);
        if (!icons) {
            netChip.setText(label);
            netChip.setCompoundDrawablePadding(0);
            netChip.setPadding(dp(18), dp(9), dp(18), dp(9));
            return;
        }
        boolean showLabel = focused || netTesting;
        netChip.setText(showLabel ? label : "");
        netChip.setCompoundDrawablePadding(showLabel ? dp(7) : 0);
        netChip.setPadding(dp(9), dp(8), dp(showLabel ? 13 : 9), dp(8));
    }

    private void runSpeedCheck() {
        if (netTesting) return;
        netTesting = true;
        updateNetChip();
        net.execute(() -> {
            int mbps = -1;
            boolean ok = false;
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL("https://speed.cloudflare.com/__down?bytes=2000000").openConnection();
                conn.setConnectTimeout(4000);
                conn.setReadTimeout(4000);
                conn.setUseCaches(false);
                long start = System.nanoTime();
                long total = 0;
                byte[] buf = new byte[16384];
                try (InputStream in = conn.getInputStream()) {
                    for (int n; (n = in.read(buf)) > 0; ) {
                        total += n;
                        if (System.nanoTime() - start > 3_000_000_000L) break;
                    }
                }
                long elapsedNs = Math.max(1L, System.nanoTime() - start);
                if (total > 0) {
                    ok = true;
                    mbps = Math.max(1, (int) Math.round((total * 8.0) / (elapsedNs / 1e9) / 1_000_000.0));
                }
            } catch (Exception ignored) {
                ok = false;
            } finally {
                if (conn != null) conn.disconnect();
            }
            final boolean reached = ok;
            final int speed = mbps;
            ui.post(() -> {
                netTesting = false;
                if (reached) {
                    netOnline = true;
                    netMbps = speed;
                } else {
                    netOnline = false;
                    netMbps = -1;
                }
                updateNetChip();
            });
        });
    }

    /**
     * Fire OS answers the generic settings action with a stub that reopens Amazon's home, which
     * Guard then replaces with ours. The TV settings entry point opens the real settings screen,
     * except on Fire OS 6, where that page draws off the top of the screen: see FireSettings.
     */
    private void openSettings() {
        Intent tvSettings = new Intent(Intent.ACTION_MAIN)
                .addCategory("android.intent.category.LEANBACK_SETTINGS");
        if (FireSettings.applies(getPackageManager(), tvSettings)) {
            settingsList();
            return;
        }
        boolean found = tvSettings.resolveActivity(getPackageManager()) != null;
        launch(found ? tvSettings : new Intent(Settings.ACTION_SETTINGS), null);
    }

    private void settingsList() {
        List<Item> sections = FireSettings.sections(this);
        CharSequence[] labels = new CharSequence[sections.size()];
        for (int i = 0; i < labels.length; i++) labels[i] = sections.get(i).label;
        new AlertDialog.Builder(this, Ui.DIALOG)
                .setTitle(R.string.settings)
                .setItems(labels, (d, which) -> {
                    Item s = sections.get(which);
                    if (Guard.AMAZON.equals(s.id)) Guard.pause();
                    launch(new Intent(s.intent), null);
                })
                .show();
    }

    /**
     * On Fire OS 8, and on a Fire TV Cube on Fire OS 7, the Appstore's launcher entry opens
     * Amazon's home with its apps grid, which Guard then replaces with ours, so the tile seemed
     * to do nothing (#133). Its store screen is opened instead; where the entry works, it shows
     * that same screen.
     */
    private Intent appIntent(Item it) {
        if (APPSTORE.equals(it.id)) {
            Intent store = new Intent(Intent.ACTION_MAIN)
                    .setClassName(APPSTORE, APPSTORE + ".ade.ADEHomeActivity");
            if (store.resolveActivity(getPackageManager()) != null) return store;
        }
        return new Intent(it.intent);
    }

    private void open(Tile t) {
        if (Catalog.isApp(t.kind)) {
            launch(appIntent(t.item), t.item.id);
            return;
        }
        Intent own = Input.intent(this, cfg, t.item, Catalog.label(cfg, t.item));
        // The built-in screen goes on top of this one in the same task, so BACK returns here and
        // the HOME takeover's singleTask relaunch clears it. NEW_TASK | RESET_TASK_IF_NEEDED on an
        // activity of the task that is already in front only brings that task forward and starts
        // nothing (ActivityStarter.complyActivityFlags), so it is started plainly.
        if (own != null) startActivity(own);
        else launch(new Intent(t.item.intent), null);
    }

    private void launch(Intent i, String pkg) {
        if (Guard.AMAZON.equals(pkg)) Guard.pause();
        try {
            // No transition: on a warm start of an app with a trampoline activity, such as
            // Prime Video, the animation showed home again between the two (#169).
            startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED),
                    ActivityOptions.makeCustomAnimation(this, 0, 0).toBundle());
            if (pkg != null) Recent.opened(this, pkg);
        } catch (ActivityNotFoundException | SecurityException e) {
            Toast.makeText(this, R.string.could_not_open, Toast.LENGTH_SHORT).show();
        }
    }

    private void menu(Tile t) {
        if (locked()) return;
        if (Catalog.ALL_APPS.equals(t.kind)) {
            boolean pinned = Catalog.shown(cfg, Catalog.APPS, t.item);
            new AlertDialog.Builder(this, Ui.DIALOG)
                    .setTitle(Catalog.label(cfg, t.item))
                    .setItems(new String[] {getString(pinned ? R.string.tile_unpin : R.string.tile_pin),
                            getString(R.string.tile_rename), getString(R.string.tile_app_info)}, (d, which) -> {
                        if (which == 0) {
                            Catalog.setShown(cfg, Catalog.APPS, t.item, !pinned);
                            render(apps);
                            render(allApps);
                        } else if (which == 1) {
                            rename(t);
                        } else {
                            appInfo(t);
                        }
                    })
                    .show();
            return;
        }
        boolean app = Catalog.APPS.equals(t.kind);
        boolean pinning = app && "on".equals(cfg.get(Config.ALL_APPS));
        // Icon picks from the chosen pack, so it is only offered while that pack is installed.
        boolean icon = app && iconPacks.containsKey(cfg.get(IconPack.KEY, IconPack.OFF));
        List<Integer> menu = new ArrayList<>();
        menu.add(R.string.tile_move);
        menu.add(R.string.tile_rename);
        if (icon) menu.add(R.string.tile_icon);
        menu.add(pinning ? R.string.tile_unpin : R.string.tile_hide);
        // Top Shelf for this one app: off stops recording it and hides its shelf.
        boolean shelfOn = app && tvStyle() && !"off".equals(cfg.get(Config.SHELF));
        if (shelfOn) menu.add(Shelf.hidden(cfg, t.item.id) ? R.string.tile_shelf_on : R.string.tile_shelf_off);
        if (app) menu.add(R.string.tile_app_info);
        String[] actions = new String[menu.size()];
        for (int i = 0; i < actions.length; i++) actions[i] = getString(menu.get(i));
        new AlertDialog.Builder(this, Ui.DIALOG)
                .setTitle(Catalog.label(cfg, t.item))
                .setItems(actions, (d, which) -> {
                    switch (menu.get(which)) {
                        case R.string.tile_move:
                            if (t.getParent() == null) break;
                            if (app && recentFor(t.kind) != null) {
                                Toast.makeText(this, R.string.move_needs_order, Toast.LENGTH_LONG).show();
                                break;
                            }
                            moving = t;
                            t.setMoving(true);
                            break;
                        case R.string.tile_rename:
                            rename(t);
                            break;
                        case R.string.tile_icon:
                            startActivity(new Intent(this, IconPicker.class)
                                    .putExtra(IconPicker.APP, t.item.id)
                                    .putExtra(IconPicker.LABEL, Catalog.label(cfg, t.item).toString()));
                            break;
                        case R.string.tile_hide:
                        case R.string.tile_unpin:
                            Catalog.setShown(cfg, t.kind, t.item, false);
                            render(app ? apps : inputs);
                            Toast.makeText(this, pinning ? R.string.unpinned_toast : R.string.hidden_toast,
                                    Toast.LENGTH_SHORT).show();
                            break;
                        case R.string.tile_shelf_off:
                        case R.string.tile_shelf_on:
                            boolean off = menu.get(which) == R.string.tile_shelf_off;
                            Shelf.setHidden(cfg, t.item.id, off);
                            shelfKey = "";
                            showShelf(t);
                            Toast.makeText(this, off ? R.string.shelf_off_toast : R.string.shelf_on_toast,
                                    Toast.LENGTH_SHORT).show();
                            break;
                        default:
                            appInfo(t);
                    }
                })
                .show();
    }

    private void appInfo(Tile t) {
        launch(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", t.item.id, null)), null);
    }

    private void rename(Tile t) {
        EditText field = new EditText(this);
        field.setSingleLine();
        field.setText(Catalog.label(cfg, t.item));
        field.setSelectAllOnFocus(true);
        FrameLayout box = new FrameLayout(this);
        box.setPadding(dp(24), dp(8), dp(24), 0);
        box.addView(field);
        String key = "name." + t.item.id;
        AlertDialog d = new AlertDialog.Builder(this, Ui.DIALOG)
                .setTitle(R.string.rename_title)
                .setView(box)
                .setPositiveButton(R.string.save, (dialog, w) -> {
                    String name = field.getText().toString().trim();
                    cfg.set(key, name.equals(t.item.label.toString()) ? null : name);
                    apply();
                })
                .setNeutralButton(R.string.original, (dialog, w) -> {
                    cfg.set(key, null);
                    apply();
                })
                .setNegativeButton(R.string.cancel, null)
                .create();
        d.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        d.show();
    }

    private void shift(int by) {
        ViewGroup strip = (ViewGroup) moving.getParent();
        int from = strip.indexOfChild(moving), to = from + by;
        if (to < 0 || to >= strip.getChildCount()) return;
        ViewGroup.LayoutParams lp = moving.getLayoutParams();
        strip.removeViewAt(from);
        strip.addView(moving, to, lp);
        moving.requestFocus();
    }

    private void stopMoving() {
        Tile t = moving;
        moving = null;
        t.setMoving(false);
        ViewGroup strip = (ViewGroup) t.getParent();
        if (strip == null) return;
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < strip.getChildCount(); i++) ids.add(((Tile) strip.getChildAt(i)).item.id);
        Catalog.saveOrder(cfg, t.kind, ids);
        applied = cfg.version();
    }

    private int dp(float v) {
        return Ui.dp(this, v);
    }
}
