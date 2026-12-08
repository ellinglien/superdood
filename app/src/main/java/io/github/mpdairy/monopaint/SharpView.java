package io.github.mpdairy.monopaint;

import java.util.ArrayList;
import java.util.List;

/**
 * Sharp dry brushes when zoomed (docs/superpowers/specs/2026-11-04-vector-dry-brushes-design.md sections 5 and 6): the
 * page in tiles of {@link #TILE} page pixels, each drawn {@code k} points to a pixel on a thread of its own at the
 * lowest priority, kept until the page changes there. A tile reads what it needs from the page when asked
 * ({@link #want}, on the page's thread) and draws off it. The screen shows the page's pixels until a tile is ready
 * (the host shows it then, {@code ready}); the owner, 2026-11-04: "1 yes".
 *
 * <p>The match (section 5): for each plane holding kept strokes ({@link SharpStrokes}), its kept strokes drawn again at
 * 1 to a pixel over white; a page pixel is drawn finer only where every such plane holds there exactly what that gives,
 * and the screen showed the page's own composite there ({@code shown}: no Lasso piece, guide or mark over it). There the
 * tile is the page composed again point by point (the {@link ToneDocument#visibleLayers} the screen composes, by its
 * arithmetic), each kept plane at its finer drawing; elsewhere it leaves the screen as it is (−1). Whatever else touched
 * a plane (a smudge, light over dark, what a White mark sank under it, another tablet's marks, the Lasso, the eraser's
 * bite) shows as pixels, in the order it was drawn. Pure: no Android.
 */
final class SharpView {
    /** A tile's side, page px. */
    static final int TILE = 64;
    /** High Res's strip, page px tall ({@link #strip}): a stroke is drawn again once a strip it crosses. */
    static final int STRIP = 4 * TILE;
    /**
     * A strip's rows at grid {@code k}: High Res's {@link #STRIP}; a finer grid's fewer, so a strip holds the points High
     * Res's does (Super Res, {@link ExportSize#SUPER}: a strip's strokes are drawn into eight bytes a point and more, four
     * strips at once, and at half High Res's rows a busy page's strip ran out of the Manta's 512 MB).
     */
    static int strip(int k) { return k <= 2 ? STRIP : Math.max(TILE / 4, STRIP * 4 / (k * k)); }
    /** The most points the tiles kept hold together, any grid (two bytes each: 24 MB), the least used going first: a screen's at any zoom fits. */
    static final int MOST_POINTS = 12 << 20;
    private long points;
    /** A tile that leaves the screen as it is (nothing kept sharp there). */
    static final short[] NONE = new short[0];

    /**
     * Where a tile drawn at grid {@code k} keeps page pixel ({@code x}, {@code y})'s composite as the screen showed it
     * (−1: not drawn finer): a tile is laid on the screen only where the page's pixel still shows that, so whatever is
     * shown over the page since (the pen's ring, a Lasso piece) stays.
     */
    static int whole(int k, int x, int y) { return TILE * k * TILE * k + y * TILE + x; }

    /** The grid a view at {@code scale} screen px to a page px draws at: 0 at 125% and under (the page's pixels), else 2, 4 or 8 (from 400%). */
    static int stepFor(double scale) { return scale <= 1.25 ? 0 : scale <= 2 ? 2 : scale <= 4 ? 4 : 8; }

    /** Reads the screen's raster (plain greys) over page px {@code x, y, w × h} into {@code out}, row by row, on the page's thread. */
    interface Shown { void greys(int x, int y, int w, int h, int[] out); }

    private final java.util.function.Consumer<int[]> ready;
    /** Tiles drawn, by key ({@link #key}): the newest used last. */
    private final java.util.LinkedHashMap<Long, short[]> tiles = new java.util.LinkedHashMap<>(64, .75f, true);
    /** Each tile's count of changes, its key's: a tile drawn before the latest is dropped. */
    private final java.util.HashMap<Long, Integer> changes = new java.util.HashMap<>();
    private final java.util.HashSet<Long> asked = new java.util.HashSet<>();
    private int epoch;
    /** The grid the view draws at now; tiles of another wait or are dropped. */
    private volatile int now;
    private final java.util.concurrent.LinkedBlockingDeque<Job> jobs = new java.util.concurrent.LinkedBlockingDeque<>();
    private final java.util.Map<StrokeLog.Entry, Object> laid = java.util.Collections.synchronizedMap(new java.util.IdentityHashMap<>());
    private Thread worker;

    /** {@code ready} hears of each tile drawn, its page rectangle {left, top, right, bottom} exclusive, on the drawing thread. */
    SharpView(java.util.function.Consumer<int[]> ready) { this.ready = ready; }

    private static long key(int k, int tx, int ty) { return (long) k << 48 | (long) (ty & 0xffffff) << 24 | (tx & 0xffffff); }

    /** The tile at grid {@code k} holding page pixel column {@code tx}, row {@code ty} (in tiles), or null not drawn yet ({@link #NONE}: nothing sharp). */
    synchronized short[] tile(int k, int tx, int ty) { return tiles.get(key(k, tx, ty)); }
    /** Whether any tile of grid {@code k} over page px {@code x0..x1, y0..y1} (exclusive) holds something sharp. */
    synchronized boolean shows(int k, int x0, int y0, int x1, int y1) {
        for (int ty = Math.floorDiv(y0, TILE); ty * TILE < y1; ty++) for (int tx = Math.floorDiv(x0, TILE); tx * TILE < x1; tx++) {
            short[] t = tiles.get(key(k, tx, ty));
            if (t != null && t != NONE) return true;
        }
        return false;
    }

    /** The page changed over {@code rect} (page px, {left, top, right, bottom}, exclusive): its tiles are drawn again when next wanted. */
    synchronized void changed(int[] rect) {
        if (rect == null) return;
        for (int ty = Math.floorDiv(rect[1] - 1, TILE); ty * TILE <= rect[3]; ty++) for (int tx = Math.floorDiv(rect[0] - 1, TILE); tx * TILE <= rect[2]; tx++)
            for (int k = 2; k <= 8; k <<= 1) {
                long key = key(k, tx, ty);
                short[] t = tiles.remove(key);
                if (t != null) points -= t.length;
                asked.remove(key); changes.merge(key, 1, Integer::sum);
            }
    }
    /** Another page, or the whole page changed: every tile goes. */
    synchronized void clear() { tiles.clear(); points = 0; asked.clear(); changes.clear(); jobs.clear(); epoch++; }

    /**
     * The view shows page px {@code x0..x1, y0..y1} (exclusive) at grid {@code k} ({@link #stepFor}; 0: none): each tile
     * there not drawn nor on its way is read from {@code page} now and drawn on the worker, the screen as {@code shown}
     * gives it, the layers as the screen composes them ({@code ghost}, {@code layerSteps}, {@code without}: {@link
     * ToneDocument#visibleLayers}). Tiles with no kept stroke over them are {@link #NONE} at once. On the page's thread.
     */
    void want(ToneDocument page, int k, int x0, int y0, int x1, int y1, GhostPlane.Planes ghost, int layerSteps, int without, Shown shown) {
        now = k;
        if (k == 0) { jobs.clear(); return; }
        List<Kept> kept = kept(page);
        x0 = Math.max(0, x0); y0 = Math.max(0, y0); x1 = Math.min(page.width, x1); y1 = Math.min(page.height, y1);
        for (int ty = y0 / TILE; ty * TILE < y1; ty++) for (int tx = x0 / TILE; tx * TILE < x1; tx++) {
            long key = key(k, tx, ty);
            int stamp;
            synchronized (this) {
                if (tiles.containsKey(key) || asked.contains(key)) continue;
                stamp = changes.getOrDefault(key, 0);
            }
            Area area = area(page, kept, k, tx, ty, ghost, layerSteps, without, shown);
            if (area == null) { synchronized (this) { put(key, NONE); } continue; }
            synchronized (this) { asked.add(key); }
            jobs.addLast(new Job(key, stamp, epoch, area));
            start();
        }
    }
    /** Tile {@code tx, ty} at grid {@code k} as {@link #want} reads it, or null where no kept stroke lies over it. */
    private static Area area(ToneDocument page, List<Kept> kept, int k, int tx, int ty, GhostPlane.Planes ghost, int layerSteps, int without, Shown shown) {
        int x = tx * TILE, y = ty * TILE, w = Math.min(TILE, page.width - x), h = Math.min(TILE, page.height - y);
        List<Kept> here = new ArrayList<>();
        for (Kept s : kept) if (s.box[0] < x + w && s.box[2] > x && s.box[1] < y + h && s.box[3] > y) here.add(s);
        return here.isEmpty() ? null : Area.of(page, k, x, y, w, h, here, ghost, layerSteps, without, shown);
    }
    /**
     * High Res's PNG ({@link PngRender#high}): strip {@code sy} ({@link #STRIP} page px tall, the page's width) drawn
     * finer, its kept strokes ({@code kept}, {@link #kept}) over it each drawn once ({@link #render}), or null where
     * nothing in it is: a stroke crossing the page was drawn again in every tile its box covers (a page of long ruled
     * lines took minutes on the Manta: GitHub issue 1).
     */
    /**
     * Strip {@code sy}'s work for {@link ExportProgress} ({@code height} the page's): a strip's own (doubled and written)
     * as 2000 samples of stroke, and the samples of each of {@code kept} over it, drawn again there.
     */
    static long work(List<Kept> kept, int sy, int height) { return work(kept, STRIP, sy, height); }
    /** As above, of strips {@code side} page px tall. */
    static long work(List<Kept> kept, int side, int sy, int height) {
        int y = sy * side, h = Math.min(side, height - y);
        long work = 2000;
        for (Kept s : kept) if (s.box[1] < y + h && s.box[3] > y) work += s.e.size();
        return work;
    }
    /**
     * Strip {@code sy}'s kept strokes drawn again into {@code drawn}, plane by plane, at 1 and {@code k} to a pixel, as
     * {@link #strip} and High Res's Layers draw them ({@link #drawn}'s keys): on a helper, ahead of the strip's turn.
     */
    static void prefetch(ToneDocument page, List<Kept> kept, int k, int side, int sy, java.util.Map<List<Object>, SharpStrokes.GridPage> drawn) {
        int y = sy * side, h = Math.min(side, page.height - y);
        java.util.Map<byte[], List<Kept>> planes = new java.util.IdentityHashMap<>();
        List<byte[]> order = new ArrayList<>();
        for (Kept s : kept) {
            if (!(s.box[1] < y + h && s.box[3] > y && s.box[0] < page.width && s.box[2] > 0)) continue;
            ToneDocument.Layer plane = page.addressed(s.plane);
            if (plane == null) continue;
            List<Kept> on = planes.get(plane.tones);
            if (on == null) { planes.put(plane.tones, on = new ArrayList<>()); order.add(plane.tones); }
            on.add(s);
        }
        for (byte[] t : order) for (int at : new int[]{1, k}) drawn(0, y, page.width, h, page.width, page.height, planes.get(t), at, drawn);
    }
    static short[] strip(ToneDocument page, List<Kept> kept, int k, int sy, int without, java.util.Map<List<Object>, SharpStrokes.GridPage> drawn) { return strip(page, kept, k, STRIP, sy, without, drawn); }
    /** As above, of strips {@code side} page px tall ({@link #strip(int)}). */
    static short[] strip(ToneDocument page, List<Kept> kept, int k, int side, int sy, int without, java.util.Map<List<Object>, SharpStrokes.GridPage> drawn) {
        int y = sy * side, h = Math.min(side, page.height - y);
        List<Kept> here = new ArrayList<>();
        for (Kept s : kept) if (s.box[1] < y + h && s.box[3] > y && s.box[0] < page.width && s.box[2] > 0) here.add(s);
        if (here.isEmpty()) return null;
        short[] out = render(Area.of(page, k, 0, y, page.width, h, here, null, 0, without, null), page.width, side, drawn);
        return out == NONE ? null : out;
    }
    /**
     * The tiles at grid {@code k} over {@code inner}, raster px {@code x, y, w × h} (plain greys), page point (px, py) at
     * ({@code px * scale + ox}, {@code py * scale + oy}): each raster pixel the grid point its centre falls on, where a
     * tile holds one and the raster's pixel there shows what the tile was drawn over ({@link #whole}); else as it is. The
     * zoomed screen's ({@code ViewportBitmap}) and High Res's.
     */
    void over(int k, double scale, double ox, double oy, int x, int y, int w, int h, int[] inner) {
        int side = TILE * k; short[] tile = null; int at = Integer.MIN_VALUE;
        for (int row = 0; row < h; row++) {
            int fy = (int) Math.floor((y + row + .5 - oy) / scale * k), ty = Math.floorDiv(fy, side);
            for (int col = 0; col < w; col++) {
                int fx = (int) Math.floor((x + col + .5 - ox) / scale * k), tx = Math.floorDiv(fx, side);
                int key = ty * 65536 + tx;
                if (key != at) { at = key; tile = tile(k, tx, ty); }
                if (tile == null || tile == NONE) continue;
                int lx = fx - tx * side, ly = fy - ty * side, v = tile[ly * side + lx];
                // Only where the raster's pixel shows what the tile was drawn over (not the pen's ring, a Lasso piece, a magnet).
                if (v >= 0 && tile[whole(k, lx / k, ly / k)] == (inner[row * w + col] & 255)) inner[row * w + col] = 0xff000000 | v * 0x010101;
            }
        }
    }
    private void put(long key, short[] t) {
        short[] was = tiles.put(key, t);
        points += t.length - (was == null ? 0 : was.length);
        for (java.util.Iterator<short[]> it = tiles.values().iterator(); points > MOST_POINTS && it.hasNext(); ) { points -= it.next().length; it.remove(); }
    }
    private synchronized void start() {
        if (worker != null) return;
        worker = new Thread(this::work, "Inkwash sharp tiles");
        worker.setDaemon(true); worker.setPriority(Thread.MIN_PRIORITY);
        worker.start();
    }
    private void work() {
        Cores.quiet(true);
        try {
            while (true) {
                // The newest asked first: what the view shows now.
                Job j = jobs.takeLast();
                if (j.area.k != now) { synchronized (this) { asked.remove(j.key); } continue; }
                short[] t = render(j.area);
                boolean fresh;
                synchronized (this) {
                    asked.remove(j.key);
                    fresh = j.epoch == epoch && changes.getOrDefault(j.key, 0) == j.stamp;
                    if (fresh) put(j.key, t);
                }
                if (fresh && t != NONE) ready.accept(new int[]{j.area.x, j.area.y, j.area.x + j.area.w, j.area.y + j.area.h});
            }
        } catch (InterruptedException stop) { Thread.currentThread().interrupt(); }
    }
    private static final class Job {
        final long key; final int stamp, epoch; final Area area;
        Job(long key, int stamp, int epoch, Area area) { this.key = key; this.stamp = stamp; this.epoch = epoch; this.area = area; }
    }

    /**
     * A kept stroke on the page shown: its entry, its brush as laid, where it can lay anything, the plane it lies on
     * ({@link ToneDocument#address}). Or what the Lasso did to a plane's kept strokes ({@link #moved}: its placing's entry, no brush).
     */
    static final class Kept {
        final StrokeLog.Entry e; final SharpStrokes.Laid laid; final int[] box; final int plane;
        /** The Lasso's cut or laid piece, else null. */
        final Moved moved;
        /** Its widest reach, page px, once drawn ({@link SharpStrokes#cull}); −1 before. */
        volatile int widest = -1;
        Kept(StrokeLog.Entry e, SharpStrokes.Laid laid, int[] box) { this.e = e; this.laid = laid; this.box = box; plane = e.plane; moved = null; }
        Kept(StrokeLog.Entry e, int plane, int[] box, Moved moved) { this.e = e; laid = null; this.box = box; this.plane = plane; this.moved = moved; }
    }
    /**
     * The Lasso carrying kept strokes (the spec's section 5; the owner, 2026-12-05, asked whether copying or moving turns
     * everything to pixels: "maybe that's the next thing"; 2026-12-06, of straight moves and copies first: "yes"). A
     * piece's pixels are its plane's inside the loop when lifted, laid as a sheet where it was put ({@link LassoPlanes});
     * so are its kept strokes': those drawn before the lift, drawn again where they were at any grid, the points inside
     * the loop taken ({@code from} null: the cut) or laid {@code dx, dy} page px on ({@link SharpStrokes.GridPage#lay}),
     * in their place among the plane's strokes. At 1 to a pixel that is the page's own arithmetic, so the match holds;
     * finer, the loop cuts between a pixel's points.
     */
    static final class Moved {
        /** The loop, {@code x, y} pairs, page px ({@link StrokeLog.Entry#loop}). */
        private final float[] loop;
        /** The loop's box, page px {left, top, right, bottom}. */
        private final int[] box;
        private final int dx, dy;
        /** The piece's plane's strokes before its lift: the first {@code count} of {@code from} lying on {@code plane}; null: a cut. */
        private final List<Kept> from; private final int count, plane;
        Moved(float[] loop, int[] box, int dx, int dy, List<Kept> from, int count, int plane) { this.loop = loop; this.box = box; this.dx = dx; this.dy = dy; this.from = from; this.count = count; this.plane = plane; }
        /** Done to {@code page}, grid {@code k}'s points of page px {@code x, y, w × h}. */
        void on(int x, int y, int w, int h, int pageWidth, int pageHeight, int k, SharpStrokes.GridPage page) {
            // What of the piece, where it was lifted, lands in the area.
            int x0 = Math.max(0, Math.max(box[0], x - dx)), y0 = Math.max(0, Math.max(box[1], y - dy));
            int x1 = Math.min(pageWidth, Math.min(box[2], x + w - dx)), y1 = Math.min(pageHeight, Math.min(box[3], y + h - dy));
            if (x0 >= x1 || y0 >= y1) return;
            SharpStrokes.GridPage piece = null;
            if (from != null) {
                List<Kept> there = new ArrayList<>();
                for (int i = 0; i < count; i++) { Kept s = from.get(i); if (s.plane == plane && s.box[0] < x1 && s.box[2] > x0 && s.box[1] < y1 && s.box[3] > y0) there.add(s); }
                if (there.isEmpty()) return;
                piece = draw(x0, y0, x1 - x0, y1 - y0, pageWidth, pageHeight, there, k);
            }
            float[] crossings = new float[loop.length / 2];
            int across = (x1 - x0) * k;
            for (int row = 0; row < (y1 - y0) * k; row++) {
                int found = FloatingSelection.crossings(loop, loop.length / 2, y0 + (row + .5f) / k, crossings), pair = 0;
                int to = ((y0 + dy - y) * k + row) * page.width + (x0 + dx - x) * k;
                for (int col = 0; col < across; col++) {
                    float px = x0 + (col + .5f) / k;
                    while (pair < found && crossings[pair] <= px) pair++;
                    if (pair % 2 == 0) continue;
                    if (piece == null) page.lift(to + col); else page.lay(to + col, piece, row * across + col);
                }
            }
        }
    }
    /** The page's kept strokes as its Undo step stands, in the order drawn; their brushes worked out once. */
    List<Kept> kept(ToneDocument page) { return kept(page, laid); }
    /** As above, the brushes worked out kept in {@code laid} (a host without the view's thread: the browser's); the Lasso's pieces among them ({@link Moved}). */
    static List<Kept> kept(ToneDocument page, java.util.Map<StrokeLog.Entry, Object> laid) {
        List<Kept> out = new ArrayList<>();
        List<StrokeLog.Entry> log = page.replay();
        // How many of {@code out} came before each lift.
        java.util.Map<StrokeLog.Entry, Integer> before = null;
        for (int i = 0; i < log.size(); i++) {
            StrokeLog.Entry e = log.get(i);
            if (e.lifted() != null && !out.isEmpty()) { if (before == null) before = new java.util.IdentityHashMap<>(); before.put(e, out.size()); }
            if (e.kind == StrokeLog.PLACE && before != null && e.place.back > 0 && e.place.back <= i) moved(e, log.get(i - e.place.back), before, out);
            if (!e.sharp()) continue;
            Object k = laid.get(e);
            if (k == null) {
                SharpStrokes.Laid l = SharpStrokes.Laid.of(e, page.surface);
                k = l == null ? Boolean.FALSE : new Kept(e, l, SharpStrokes.box(e, l.r));
                laid.put(e, k);
            }
            if (k instanceof Kept) out.add((Kept) k);
        }
        return out;
    }
    /**
     * Placing {@code e} of the piece {@code lift} took, added to {@code out} for each plane of the lift's layers with kept
     * strokes before it: its cut, and the piece laid on the same plane.
     * shortcut: only a piece put down at its own size and unturned (its pixels land whole, {@link
     * FloatingSelection#align}), and on the layers it came off; resized, turned or laid on other layers its strokes show
     * as pixels, as before. Those need a looser match than the page's bytes: the next step, if moved marks still come
     * out soft.
     */
    private static void moved(StrokeLog.Entry e, StrokeLog.Entry lift, java.util.Map<StrokeLog.Entry, Integer> before, List<Kept> out) {
        StrokeLog.Lifted l = lift.lifted();
        Integer count = before.get(lift);
        StrokeLog.Place p = e.place;
        if (l == null || count == null) return;
        float fx = p.centerX - l.w / 2f - l.x, fy = p.centerY - l.h / 2f - l.y;
        int dx = Math.round(fx), dy = Math.round(fy);
        boolean drop = p.drop && p.scale == 1 && p.angle == 0 && fx == dx && fy == dy;
        float[] loop = lift.loop();
        int[] box = {Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE};
        for (int i = 0; i < loop.length; i += 2) {
            box[0] = Math.min(box[0], (int) Math.floor(loop[i])); box[2] = Math.max(box[2], (int) Math.ceil(loop[i]));
            box[1] = Math.min(box[1], (int) Math.floor(loop[i + 1])); box[3] = Math.max(box[3], (int) Math.ceil(loop[i + 1]));
        }
        java.util.Set<Integer> planes = new java.util.LinkedHashSet<>();
        for (int i = 0; i < count; i++) { int layer = out.get(i).plane & 15; if (layer == l.wash || layer == l.ink) planes.add(out.get(i).plane); }
        for (int plane : planes) {
            if (p.cut) out.add(new Kept(e, plane, box, new Moved(loop, box, 0, 0, null, 0, plane)));
            if (drop) out.add(new Kept(e, plane, new int[]{box[0] + dx, box[1] + dy, box[2] + dx, box[3] + dy}, new Moved(loop, box, dx, dy, out, count, plane)));
        }
    }

    /**
     * What a tile is drawn from, read from the page on its thread: page px {@code x, y, w × h} at grid {@code k}; the
     * layers the screen composes there, each its tones and coverage copied, its opacity, and which are planes with kept
     * strokes (their strokes over the tile, in the order drawn); the screen's greys there (null: not compared); the paper.
     */
    static final class Area {
        final int k, x, y, w, h, pageWidth, pageHeight, paper, count;
        final byte[][] tones, alpha; final int[] opacity;
        /** Per layer: its kept strokes over the tile, or null for a layer that has none. */
        final List<List<Kept>> strokes;
        final int[] shown;
        private Area(ToneDocument page, int k, int x, int y, int w, int h, List<Kept> here, GhostPlane.Planes ghost, int layerSteps, int without, Shown screen) {
            this.k = k; this.x = x; this.y = y; this.w = w; this.h = h; pageWidth = page.width; pageHeight = page.height; paper = page.paperTone();
            byte[][] t = new byte[ToneDocument.STACK + 3][], a = new byte[ToneDocument.STACK + 3][];
            int[] o = new int[ToneDocument.STACK + 3];
            count = page.visibleLayers(t, a, o, ghost == null ? null : ghost.under, layerSteps, ghost == null ? null : ghost.overTones, ghost == null ? null : ghost.overAlpha, without);
            tones = new byte[count][]; alpha = new byte[count][]; opacity = java.util.Arrays.copyOf(o, count);
            strokes = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                tones[i] = new byte[w * h]; alpha[i] = new byte[w * h];
                for (int r = 0; r < h; r++) { System.arraycopy(t[i], (y + r) * page.width + x, tones[i], r * w, w); System.arraycopy(a[i], (y + r) * page.width + x, alpha[i], r * w, w); }
                List<Kept> on = null;
                for (Kept s : here) {
                    ToneDocument.Layer plane = page.addressed(s.plane);
                    if (plane != null && plane.tones == t[i]) { if (on == null) on = new ArrayList<>(); on.add(s); }
                }
                strokes.add(on);
            }
            if (screen == null) shown = null;
            else { shown = new int[w * h]; screen.greys(x, y, w, h, shown); }
        }
        static Area of(ToneDocument page, int k, int x, int y, int w, int h, List<Kept> here, GhostPlane.Planes ghost, int layerSteps, int without, Shown shown) {
            return new Area(page, k, x, y, w, h, here, ghost, layerSteps, without, shown);
        }
    }

    /**
     * Tile {@code a} drawn: {@code (TILE k)²} greys, row by row, −1 where the screen is left as it is, then ({@link #whole})
     * each page pixel's composite where it is drawn finer; {@link #NONE} where nothing in it is.
     */
    static short[] render(Area a) { return render(a, TILE, TILE, null); }
    /**
     * As above, laid out {@code across × down} page px ({@code TILE} square, or a strip's: {@link #strip}): its points
     * {@code across × k} a row, {@code down × k} rows, then each page pixel's composite {@code across} a row.
     */
    static short[] render(Area a, int across, int down, java.util.Map<List<Object>, SharpStrokes.GridPage> drawn) {
        int w = a.w, h = a.h, k = a.k, n = w * h;
        boolean[] matched = new boolean[n];
        java.util.Arrays.fill(matched, true);
        SharpStrokes.GridPage[] fine = new SharpStrokes.GridPage[a.count];
        boolean any = false;
        for (int i = 0; i < a.count; i++) {
            List<Kept> on = a.strokes.get(i);
            if (on == null) continue;
            SharpStrokes.GridPage once = drawn(a.x, a.y, a.w, a.h, a.pageWidth, a.pageHeight, on, 1, drawn);
            boolean some = false;
            byte[] t = a.tones[i], al = a.alpha[i];
            for (int p = 0; p < n; p++) {
                if (!holds(once, p, t[p] & 255, al[p] & 255)) matched[p] = false; else if (once.alpha(p) > 0) some = true;
            }
            if (!some) continue;
            fine[i] = drawn(a.x, a.y, a.w, a.h, a.pageWidth, a.pageHeight, on, k, drawn);
            any = true;
        }
        if (!any) return NONE;
        // The tile's points row by row, a whole tile's side (a tile at the page's edge leaves the rest −1); the planes' drawings the grid's.
        // Then each page pixel's composite as the screen showed it ({@link #WHOLE}).
        int side = across * k, gw = w * k, wholeAt = side * down * k;
        short[] out = new short[wholeAt + across * down];
        java.util.Arrays.fill(out, (short) -1);
        boolean laid = false;
        for (int py = 0; py < h; py++) for (int px = 0; px < w; px++) {
            int p = py * w + px;
            if (!matched[p]) continue;
            // The pixel as the screen composed it: where it shows something else, it stays.
            int whole = a.paper;
            for (int i = 0; i < a.count; i++) whole = over(whole, a.tones[i][p] & 255, a.alpha[i][p] & 255, a.opacity[i]);
            if (a.shown != null && a.shown[p] != whole) continue;
            if (!finer(fine, a, p, px, py, gw)) continue;
            out[wholeAt + py * across + px] = (short) whole;
            for (int j = 0; j < k; j++) for (int q = 0; q < k; q++) {
                int f = (py * k + j) * gw + px * k + q, v = a.paper;
                for (int i = 0; i < a.count; i++) {
                    if (fine[i] != null) v = over(v, fine[i].raw(f), fine[i].alpha(f), a.opacity[i]);
                    else v = over(v, a.tones[i][p] & 255, a.alpha[i][p] & 255, a.opacity[i]);
                }
                out[(py * k + j) * side + px * k + q] = (short) v;
            }
            laid = true;
        }
        return laid ? out : NONE;
    }
    /** Whether page pixel {@code p} (column {@code px}, row {@code py}) of {@code a} has a kept stroke's mark at 1 to a pixel or at any of its points. */
    private static boolean finer(SharpStrokes.GridPage[] fine, Area a, int p, int px, int py, int gw) {
        int k = a.k;
        for (int i = 0; i < a.count; i++) {
            if (fine[i] == null) continue;
            if ((a.alpha[i][p] & 255) > 0) return true;
            for (int j = 0; j < k; j++) for (int q = 0; q < k; q++) if (fine[i].alpha((py * k + j) * gw + px * k + q) > 0) return true;
        }
        return false;
    }
    /** The native composite's step ({@code layers.h} over, {@link ToneDocument#compositeTones}): {@code tone} at {@code alpha}, {@code opacity} percent, over {@code value}. */
    private static int over(int value, int tone, int alpha, int opacity) {
        int c = (alpha * opacity + 50) / 100;
        return (tone * c + value * (255 - c) + 127) / 255;
    }
    /** Whether a plane pixel of {@code tone} at {@code alpha} holds just what its kept strokes lay over white there ({@code once}'s point {@code p}, drawn at 1 to a pixel): its coverage, and its raw tone where it has any. */
    static boolean holds(SharpStrokes.GridPage once, int p, int tone, int alpha) { int cover = once.alpha(p); return alpha == cover && (cover == 0 || tone == once.raw(p)); }
    /** Area {@code a}'s kept strokes {@code on} (one plane's) drawn again at {@code k} to a pixel over white: its points row by row. */
    static SharpStrokes.GridPage drawn(Area a, List<Kept> on, int k) { return drawn(a.x, a.y, a.w, a.h, a.pageWidth, a.pageHeight, on, k); }
    /** As above, over page px {@code x, y, w × h} of a {@code pageWidth × pageHeight} page: High Res's Layers copy too. */
    static SharpStrokes.GridPage drawn(int x, int y, int w, int h, int pageWidth, int pageHeight, List<Kept> on, int k) { return drawn(x, y, w, h, pageWidth, pageHeight, on, k, null); }
    /**
     * As above, kept in {@code drawn} (null: none) by where, the strokes and {@code k}, and taken from it when there: a
     * High Res Layers copy's layers and its merged image draw the same strip's strokes once (read only, after).
     */
    static SharpStrokes.GridPage drawn(int x, int y, int w, int h, int pageWidth, int pageHeight, List<Kept> on, int k, java.util.Map<List<Object>, SharpStrokes.GridPage> drawn) {
        if (drawn == null) return draw(x, y, w, h, pageWidth, pageHeight, on, k);
        List<Object> key = java.util.Arrays.asList(x, y, w, h, k, new ArrayList<>(on));
        SharpStrokes.GridPage page = drawn.get(key);
        if (page == null) drawn.put(key, page = draw(x, y, w, h, pageWidth, pageHeight, on, k));
        return page;
    }
    private static SharpStrokes.GridPage draw(int x, int y, int w, int h, int pageWidth, int pageHeight, List<Kept> on, int k) {
        // A doubled print's second pass comes from its marks beside the area: drawn that much wider, on the page, then cut.
        int m = 0;
        for (Kept s : on) if (s.laid != null) m = Math.max(m, SharpStrokes.margin(s.laid.r));
        if (m > 0) {
            int left = Math.max(0, x - m), top = Math.max(0, y - m);
            return lay(left, top, Math.min(pageWidth, x + w + m) - left, Math.min(pageHeight, y + h + m) - top, pageWidth, pageHeight, on, k).part((x - left) * k, (y - top) * k, w * k, h * k);
        }
        return lay(x, y, w, h, pageWidth, pageHeight, on, k);
    }
    private static SharpStrokes.GridPage lay(int x, int y, int w, int h, int pageWidth, int pageHeight, List<Kept> on, int k) {
        FineGrid grid = FineGrid.over(k, x, y, w, h, pageWidth, pageHeight);
        SharpStrokes.GridPage page = new SharpStrokes.GridPage(grid.width, grid.height);
        // Each stroke's paper (the page's surface, or with none the brush's own), read at the grid's points, kept across the strokes.
        java.util.Map<BrushTexture, StrokePaper> papers = new java.util.EnumMap<>(BrushTexture.class);
        for (Kept s : on) {
            if (s.moved != null) { s.moved.on(x, y, w, h, pageWidth, pageHeight, k, page); continue; }
            StrokePaper paper = s.laid.r == null ? null : papers.computeIfAbsent(s.laid.r.paper, t -> new StrokePaper(t).on(grid));
            int wide = SharpStrokes.draw(s.e, s.laid, paper, grid, page, SharpStrokes.cull(s.widest));
            if (s.widest < 0) s.widest = wide;
        }
        return page;
    }
}
