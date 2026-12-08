package io.github.mpdairy.monopaint;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;

/**
 * Export Page's PNG at Social or High Res ({@link ExportSize}; Page is the notebook's copy's, {@link NotebookExport#png}):
 * Social the page's greys shrunk by area; High Res drawn sharp a strip at a time (the rest laid smooth, {@link #between}) and deflated as it comes ({@link Png}),
 * so a page twice the Manta's never needs a whole picture of ints. A page with second ink in colour, as the notebook's
 * copy is ({@link NotebookExport#inks}). Pure Java.
 */
final class PngRender {
    /** A PNG grey's nearest of the panel's 16 ({@link GrayPalette#VALUES} as {@link DotPattern#exportGray} shows them). */
    static final int[] PANEL = new int[256];
    static {
        for (int g = 0; g < 256; g++) {
            int best = 255;
            for (int tone : GrayPalette.VALUES) { int e = DotPattern.exportGray(tone); if (Math.abs(e - g) < Math.abs(best - g)) best = e; }
            PANEL[g] = best;
        }
    }
    private PngRender() { }

    /**
     * {@code page}'s (a stack flattened, {@link NotebookExport#flatten}) PNG at {@code size}, as Export Page writes it: its
     * guides when {@code guides}, its magnets by {@code tiles} (null: none), its page's {@code key} ({@link NotebookExport#KEY}); its print size the page's (the dpi scaled).
     */
    static byte[] png(ToneDocument.Snapshot page, ExportSize size, Magnets.Tiles tiles, boolean guides, long key) throws IOException { return png(page, size, tiles, guides, key, false); }
    /**
     * As above; with {@code panel}, each grey the nearest of the panel's 16 ({@link #panel}): the Fridge's (the owner,
     * 2026-11-21: "16 greys, like tablet"), where a wash's faint ripples, lost among the tablet's dots, showed as rings.
     */
    static byte[] png(ToneDocument.Snapshot page, ExportSize size, Magnets.Tiles tiles, boolean guides, long key, boolean panel) throws IOException {
        int[] out = size.of(page.width, page.height);
        int dpi = (int) Math.round(NotebookExport.DPI * (double) out[0] / page.width);
        if (!size.sharp()) {
            PagePicture.Composite composite = PagePicture.Composite.of(page, guides, 0);
            byte[] inks = NotebookExport.inks(composite, page), greys = NotebookExport.greys(composite, page, tiles, inks);
            if (out[0] != page.width || out[1] != page.height) {
                if (inks != null) inks = shrink(inks, greys, page.width, page.height, out[0], out[1]);
                greys = shrink(greys, page.width, page.height, out[0], out[1]);
            }
            if (panel) for (int i = 0; i < greys.length; i++) greys[i] = (byte) PANEL[greys[i] & 255];
            return NotebookExport.png(greys, inks, page.ink, out[0], out[1], key, dpi, null);
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        high(bytes, page, size.scale, true, tiles, guides, key, null);
        return bytes.toByteArray();
    }
    /**
     * {@code page}'s High Res PNG ({@link #high}, twice the page at 600 dpi): its Vector Ink lines drawn sharp in it when
     * {@code lines}, else their layers as their pixels (the PDF's picture, {@link NotebookExport#vectorPng}, hides its
     * vector layers on {@code page} first and draws them over it), carrying {@code vectors} (null: none) as {@link NotebookExport#png} does.
     */
    static byte[] high(ToneDocument.Snapshot page, boolean lines, Magnets.Tiles tiles, boolean guides, long key, byte[] vectors) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        high(bytes, page, ExportSize.HIGH_SCALE, lines, tiles, guides, key, vectors);
        return bytes.toByteArray();
    }
    /** As above at {@code k} export pixels a page pixel ({@link ExportSize#scale}: Super Res's 4, at 1200 dpi), written into {@code out} as it is drawn: a Super Res file is never held whole. */
    static void high(OutputStream out, ToneDocument.Snapshot page, int k, boolean lines, Magnets.Tiles tiles, boolean guides, long key, byte[] vectors) throws IOException {
        boolean colour = PagePicture.Composite.inked(page);
        Png png = new Png(out, page.width * k, page.height * k, NotebookExport.DPI * k, key, vectors, colour ? page.ink : -1);
        // The page as a ToneDocument: its kept strokes (its Replay log) and Vector Ink's lines, read in place.
        ToneDocument doc = strokes(page);
        High high = High.of(page, doc, k, lines ? VectorInk.sharpLayers(doc, 0, null) : 0, SharpView.kept(doc, new java.util.IdentityHashMap<>()), tiles, guides, colour);
        try { for (int ty = 0; ty < high.strips(); ty++) high.strip(ty, high.drawn(ty), png); }
        finally { high.close(); }
        png.finish();
    }
    /** Where High Res's rows go as they are drawn. */
    interface Strips {
        /** The first {@code count} rows of {@code greys} (the picture's width each, the grey in the low byte, second ink's share of it in the next). */
        void rows(int[] greys, int count) throws IOException;
    }
    /** Whether {@code page} holds a kept dry stroke High Res draws sharp ({@link SharpView#kept}); else at 2 × it is only its pixels laid smooth ({@link #between}). */
    static boolean sharp(ToneDocument.Snapshot page) { return !SharpView.kept(strokes(page), new java.util.HashMap<>()).isEmpty(); }
    /**
     * {@code page} as a page for High Res's kept strokes and Vector Ink's lines. A see-through stack flattened holds up to
     * four pages' layers, more than a page may (GitHub issue 1: "Invalid layer count", its copies failed); its Replay log
     * is its bottom page's, whose layers come first, so the layers past a page's most are left to their pixels doubled.
     */
    static ToneDocument strokes(ToneDocument.Snapshot page) {
        return page.layers.size() <= ToneDocument.MAX_LAYERS ? new ToneDocument(page) : new ToneDocument(page, new java.util.ArrayList<>(page.layers.subList(0, ToneDocument.MAX_LAYERS)));
    }

    /** {@code greys} ({@code width × height}, a byte a pixel) shrunk to {@code w × h}: each pixel the mean of the page area under it. */
    static byte[] shrink(byte[] greys, int width, int height, int w, int h) { return shrink(greys, null, width, height, w, h); }
    /** As above, each of {@code values} weighed by its pixel's darkness in {@code greys} (null: all alike): second ink's shares, shrunk as their colour is. */
    static byte[] shrink(byte[] values, byte[] greys, int width, int height, int w, int h) {
        PsdWriter.Rows shrunk = shrunk((y, g, a) -> {
            System.arraycopy(values, y * width, g, 0, width);
            if (greys == null) java.util.Arrays.fill(a, (byte) 255); else for (int x = 0; x < width; x++) a[x] = (byte) (255 - (greys[y * width + x] & 255));
        }, width, height, w, h);
        byte[] out = new byte[w * h], g = new byte[w], a = new byte[w];
        for (int oy = 0; oy < h; oy++) { shrunk.row(oy, g, a); System.arraycopy(g, 0, out, oy * w, w); }
        return out;
    }
    /**
     * {@code rows} (a {@code width × height} layer, greys and coverages) shrunk to {@code w × h} a row at a time (Social's
     * Layers copy, and its PNG): each pixel's coverage the mean of the page area under it, its grey the mean of the greys
     * there weighed by their coverage. Rows asked in order, each page row read about once.
     */
    static PsdWriter.Rows shrunk(PsdWriter.Rows rows, int width, int height, int w, int h) {
        double sx = (double) width / w, sy = (double) height / h;
        double[] inked = new double[width], covered = new double[width];
        byte[] g1 = new byte[width], a1 = new byte[width];
        int[] at = {-1};
        return (oy, g, a) -> {
            java.util.Arrays.fill(inked, 0); java.util.Arrays.fill(covered, 0);
            double y0 = oy * sy, y1 = (oy + 1) * sy;
            for (int y = (int) y0; y < Math.min(height, (int) Math.ceil(y1)); y++) {
                double wy = Math.min(y + 1, y1) - Math.max(y, y0);
                if (wy <= 0) continue;
                if (y != at[0]) { at[0] = y; java.util.Arrays.fill(g1, (byte) 0); java.util.Arrays.fill(a1, (byte) 0); rows.row(y, g1, a1); }
                for (int x = 0; x < width; x++) { double c = wy * (a1[x] & 255); covered[x] += c; inked[x] += c * (g1[x] & 255); }
            }
            for (int ox = 0; ox < w; ox++) {
                double x0 = ox * sx, x1 = (ox + 1) * sx, v = 0, c = 0;
                for (int x = (int) x0; x < Math.min(width, (int) Math.ceil(x1)); x++) {
                    double wx = Math.min(x + 1, x1) - Math.max(x, x0);
                    if (wx > 0) { v += wx * inked[x]; c += wx * covered[x]; }
                }
                a[ox] = (byte) Math.max(0, Math.min(255, (int) Math.round(c / ((x1 - x0) * (y1 - y0)))));
                g[ox] = c > 0 ? (byte) Math.max(0, Math.min(255, (int) Math.round(v / c))) : 0;
            }
        };
    }

    /**
     * High Res's points between the page's pixels (the owner, 2026-12-05, of the parts High Res only doubled: "yes sure
     * good ! make those changes"): {@code rows} rows of {@code src}, {@code w} wide, at {@code k} points to a pixel into
     * {@code out}, each point the mean of the four pixels around it by its nearness to their centres, times {@code 4 k²}
     * (the caller divides: {@link #BETWEEN}). {@code src} holds the row above first and the row below last (the page's
     * edge row again at its edge). A pixel takes only from pixels of its own {@code kind} (the same layout; null: all
     * alike), so a sharp stroke or a guide keeps its edge and lends none to the paper beside it.
     */
    static void between(int[] src, byte[] kind, int w, int rows, int k, int[] out) {
        int ow = w * k, full = 2 * k;
        for (int r = 0; r < rows; r++) for (int j = 0; j < k; j++) {
            int n = 2 * j + 1 - k, wy = Math.abs(n), row = (r + 1) * w, other = row + (n < 0 ? -w : w), o = (r * k + j) * ow;
            for (int x = 0; x < w; x++) {
                int c = src[row + x], own = kind == null ? 0 : kind[row + x], v = kind == null || kind[other + x] == own ? src[other + x] : c;
                for (int q = 0; q < k; q++) {
                    int m = 2 * q + 1 - k, wx = Math.abs(m), nx = Math.max(0, Math.min(w - 1, x + (m < 0 ? -1 : 1)));
                    int h = kind == null || kind[row + nx] == own ? src[row + nx] : c, d = kind == null || kind[other + nx] == own ? src[other + nx] : c;
                    out[o + x * k + q] = (full - wy) * ((full - wx) * c + wx * h) + wy * ((full - wx) * v + wx * d);
                }
            }
        }
    }
    /** What {@link #between}'s points are times: {@code 4 k²} at High Res's k. */
    static final int BETWEEN = 4 * ExportSize.HIGH_SCALE * ExportSize.HIGH_SCALE;

    /** Each tone as the copies' grey ({@link DotPattern#exportGray}); and each grey's nearest tone. */
    private static final int[] CALIBRATED = new int[256], TONE = new int[256];
    static {
        for (int g = 0; g < 256; g++) CALIBRATED[g] = DotPattern.exportGray(g);
        for (int g = 0; g < 256; g++) for (int t = 0, best = 256; t < 256; t++) if (Math.abs(CALIBRATED[t] - g) < best) { best = Math.abs(CALIBRATED[t] - g); TONE[g] = t; }
    }

    /**
     * High Res drawn a strip at a time ({@link #strip}), each {@link SharpView#strip(int)} page px tall: about {@code page.width
     * × k × STRIP × k} ints at once (Super Res the same: its strips are shorter). The PNG draws every strip in turn; the Layers copy its merged image, strip by strip
     * beside its layers, sharing what their strokes drew ({@code drawn}, {@link SharpView#drawn}).
     */
    static final class High {
        private final ToneDocument page;
        /** Its points a page pixel; a strip's page rows; what {@link #between}'s points are times. */
        private final int k, side, unit, without, pw, ph, w;
        private final byte[] raw, shown, inks, ruled;
        private final java.util.List<SharpView.Kept> kept;
        /** The coverage of each plane shown that holds kept strokes; a strip's greys with the rows next to it and each pixel's kind ({@link #between}); second ink's share of each point. */
        private final byte[][] dry;
        private final int[] near, share;
        private final byte[] kind;
        private final VectorInk.Stacked lines;
        private final int[] band, before;
        private final byte[] cover;
        private final long[] work;

        /**
         * {@code page}'s High Res ({@code doc} it as a ToneDocument, {@code kept} its kept strokes, {@link SharpView#kept};
         * {@code without} the layers drawn from their Vector Ink lines): its composite and, where {@code colour}, second
         * ink's shares; its work told to {@link ExportProgress}.
         */
        static High of(ToneDocument.Snapshot page, ToneDocument doc, int without, java.util.List<SharpView.Kept> kept, Magnets.Tiles tiles, boolean guides, boolean colour) {
            return of(page, doc, ExportSize.HIGH_SCALE, without, kept, tiles, guides, colour);
        }
        /** As above at {@code k} points a page pixel. */
        static High of(ToneDocument.Snapshot page, ToneDocument doc, int k, int without, java.util.List<SharpView.Kept> kept, Magnets.Tiles tiles, boolean guides, boolean colour) {
            int w = page.width, h = page.height;
            PagePicture.Composite under = PagePicture.Composite.of(page, guides, without);
            byte[] raw = new byte[w * h];
            int[] row = new int[w];
            for (int y = 0; y < h; y++) { under.row(y, row); for (int x = 0; x < w; x++) raw[y * w + x] = (byte) row[x]; }
            byte[] inks = colour ? NotebookExport.inks(under, page) : null, shown = NotebookExport.greys(under, page, tiles, inks);
            return new High(doc, k, without, raw, shown, inks, kept, guides && page.paperPixels == null ? page.guides : null);
        }
        /**
         * {@code page} at k × its pixels ({@code raw}, a byte each), its kept dry strokes drawn finer where they show
         * ({@link SharpView#strip}), then those layers' Vector Ink lines, each in its place ({@link VectorInk#stacked}),
         * then calibrated; where {@code shown} (the copy's greys of that composite, magnets on) holds something over it,
         * that pixel as it is there. Each pixel's second-ink share ({@code inks}, {@link NotebookExport#inks}; null: none)
         * goes with it, less under a line. The rest of the page's pixels are laid smooth ({@link #between}, as the
         * copy's greys: a tone's grey is steep in the darks, and between tones a line's edge came out heavier), a pixel
         * drawn finer and one of {@code ruled} (the template's guides as the page shows them; null: none) each a kind of
         * its own: a sharp stroke lends the paper beside it nothing, a guide keeps its edge.
         */
        High(ToneDocument page, int k, int without, byte[] raw, byte[] shown, byte[] inks, java.util.List<SharpView.Kept> kept, byte[] ruled) {
            this.page = page; this.k = k; side = SharpView.strip(k); unit = 4 * k * k; this.without = without; this.raw = raw; this.shown = shown; this.inks = inks; this.kept = kept; this.ruled = ruled;
            pw = page.width; ph = page.height; w = pw * k;
            // The planes the page shows that hold kept strokes: their coverage, read in place.
            byte[][] t = new byte[ToneDocument.STACK + 3][], a = new byte[ToneDocument.STACK + 3][];
            int count = page.visibleLayers(t, a, new int[ToneDocument.STACK + 3], null, 0, null, null, without);
            java.util.Set<byte[]> planes = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            for (SharpView.Kept s : kept) {
                ToneDocument.Layer plane = page.addressed(s.plane);
                for (int i = 0; plane != null && i < count; i++) if (t[i] == plane.tones) planes.add(a[i]);
            }
            dry = planes.toArray(new byte[0][]);
            near = new int[pw * (side + 2)];
            kind = kept.isEmpty() && ruled == null ? null : new byte[near.length];
            share = inks == null ? null : new int[w * side * k];
            lines = without == 0 ? null : VectorInk.stacked(page, without, 0, null, page::lines, null);
            band = new int[w * side * k];
            cover = lines == null ? null : new byte[band.length];
            before = lines == null || inks == null ? null : new int[band.length];
            work = new long[strips()];
            for (int ty = 0; ty < work.length; ty++) ExportProgress.add(work[ty] = SharpView.work(kept, side, ty, ph));
        }
        /** Its strips, top to bottom. */
        int strips() { return (ph + side - 1) / side; }
        /** Strips' strokes being drawn ahead on the helpers ({@link SharpView#prefetch}), by strip; the helpers, made at the first. */
        private final java.util.Map<Integer, java.util.concurrent.Future<java.util.Map<java.util.List<Object>, SharpStrokes.GridPage>>> ahead = new java.util.HashMap<>();
        private java.util.concurrent.ExecutorService helpers;
        /**
         * Strip {@code ty}'s strokes drawn again ({@link SharpView#drawn}'s), as far as the helpers have them (what they
         * couldn't, out of memory say, is drawn in its turn), the next strips' started on them: the Manta's four cores
         * at once, a strip each, the page the same as on one (GitHub issue 1).
         */
        java.util.Map<java.util.List<Object>, SharpStrokes.GridPage> drawn(int ty) {
            if (Cores.HELPERS > 0 && Cores.shared && !kept.isEmpty()) {
                if (helpers == null) helpers = java.util.concurrent.Executors.newFixedThreadPool(Cores.HELPERS, r -> { Thread t = new Thread(r, "High Res strips"); t.setDaemon(true); return t; });
                for (int next = ty; next <= ty + Cores.HELPERS && next < strips(); next++) {
                    int at = next;
                    if (!ahead.containsKey(at)) ahead.put(at, helpers.submit(() -> {
                        java.util.Map<java.util.List<Object>, SharpStrokes.GridPage> d = new java.util.HashMap<>();
                        try { SharpView.prefetch(page, kept, k, side, at, d); } catch (RuntimeException | OutOfMemoryError e) { d.clear(); }
                        return d;
                    }));
                }
            }
            java.util.concurrent.Future<java.util.Map<java.util.List<Object>, SharpStrokes.GridPage>> f = ahead.remove(ty);
            if (f != null) try { return f.get(); } catch (Exception e) { /* drawn in its turn */ }
            return new java.util.HashMap<>();
        }
        /** The helpers let go. */
        void close() { if (helpers != null) helpers.shutdownNow(); helpers = null; ahead.clear(); }
        /** Strip {@code ty}'s rows into {@code png}, its strokes drawn again through {@code drawn} (kept for whoever draws the same strip's). */
        void strip(int ty, java.util.Map<java.util.List<Object>, SharpStrokes.GridPage> drawn, Strips png) throws IOException {
            int top = ty * side, h = Math.min(side, ph - top) * k;
            short[] fine;
            // A strip whose strokes can't be drawn again (out of memory, say) goes as its pixels laid smooth: the copy is still made (GitHub issue 1).
            try { fine = SharpView.strip(page, kept, k, side, ty, without, drawn); } catch (RuntimeException | OutOfMemoryError e) { fine = null; ExportProgress.fellBack(top, h / k, e); }
            int paper = page.paperTone();
            // The strip's pixels and the rows next to it, each one's kind: a guide's, and one drawn finer below (in the
            // rows next to the strip, drawn in another's turn, any mark of a plane holding kept strokes).
            for (int r = -1, wholeAt = w * side * k; r <= h / k; r++) for (int x = 0, i = Math.max(0, Math.min(ph - 1, top + r)) * pw, at = (r + 1) * pw; x < pw; x++, i++, at++) {
                near[at] = CALIBRATED[raw[i] & 255];
                if (kind == null) continue;
                int is = ruled != null && (ruled[i] & 255) < paper ? 2 : 0;
                if (r < 0 || r >= h / k) { for (byte[] plane : dry) if (plane[i] != 0) { is |= 1; break; } }
                else if (fine != null && fine[wholeAt + r * pw + x] == (raw[i] & 255)) is |= 1;
                kind[at] = (byte) is;
            }
            between(near, kind, pw, h / k, k, band);
            // Second ink's share of a point: its ink between the pixels as its darkness is.
            if (share != null) {
                for (int r = -1; r <= h / k; r++) for (int x = 0, i = Math.max(0, Math.min(ph - 1, top + r)) * pw, at = (r + 1) * pw; x < pw; x++, i++, at++) near[at] = (255 - CALIBRATED[raw[i] & 255]) * (inks[i] & 255);
                between(near, kind, pw, h / k, k, share);
                for (int i = 0; i < w * h; i++) { int dark = 255 * unit - band[i]; share[i] = dark <= 0 ? 0 : Math.min(255, (share[i] + dark / 2) / dark); }
            }
            // Each point as a tone again, for what is drawn over it (a pixel's own where nothing changed).
            for (int r = 0; r < h; r++) for (int c = 0, row = (top + r / k) * pw, i = r * w; c < w; c++, i++) {
                int grey = (band[i] + unit / 2) / unit, tone = raw[row + c / k] & 255;
                band[i] = grey == CALIBRATED[tone] ? tone : TONE[grey];
            }
            // Where the strip holds a finer point and the pixel shows what it was drawn over ({@link SharpView#over}'s rule).
            if (fine != null) for (int r = 0, wholeAt = w * side * k; r < h; r++) for (int c = 0, row = (top + r / k) * pw; c < w; c++) {
                int v = fine[r * w + c];
                if (v >= 0 && fine[wholeAt + r / k * pw + c / k] == (raw[row + c / k] & 255)) { band[r * w + c] = 0xff000000 | v * 0x010101; if (share != null) share[r * w + c] = inks[row + c / k] & 255; }
            }
            if (before != null) System.arraycopy(band, 0, before, 0, w * h);
            if (lines != null) lines.over(k, 0, 0, 0, top * k, w, h, band, cover);
            for (int r = 0; r < h; r++) for (int c = 0, row = (top + r / k) * pw; c < w; c++) {
                int i = row + c / k, at = r * w + c, s = shown[i] & 255, v = band[at] & 255, f = inks == null ? 0 : inks[i] & 255;
                if (s == CALIBRATED[raw[i] & 255]) {
                    if (share != null) f = share[at];
                    s = CALIBRATED[v];
                    // shortcut: a line over second ink counts as black ink (a lighter one clears it), and a sharp dry stroke's subpixels take their page pixel's share (a first-ink one over a second-ink wash has tinted edges); give Vector Ink and the sharp tiles inks of their own if either shows.
                    int was = before == null ? v : before[at] & 255;
                    if (f != 0 && v != was) f = v > was ? 0 : f * (255 - was) * v / (was * (255 - v));
                }
                band[at] = s | f << 8;
            }
            png.rows(band, h);
            ExportProgress.step(work[ty]);
        }
    }

    /**
     * An 8-bit grey PNG written row by row as the rows come (a page's pHYs and tEXt, {@link NotebookExport#about}), its rows
     * deflated into IDAT chunks of 64 KB; or, for a page with second ink, an RGB one in its notebook's ink, as {@link NotebookExport#png}'s.
     */
    static final class Png implements Strips {
        private final OutputStream out;
        private final int width, ink;
        private final Deflater deflater = new Deflater();
        private final DeflaterOutputStream rows;
        private final byte[] line;

        /** With {@code vectors} (null: none) in its {@link NotebookExport#VECTORS} chunk; in notebook ink {@code ink} (-1: grey, no second ink). */
        Png(OutputStream out, int width, int height, int dpi, long crc, byte[] vectors, int ink) throws IOException {
            this.out = out; this.width = width; this.ink = ink; line = new byte[1 + width * (ink < 0 ? 1 : 3)];
            out.write(NotebookExport.SIGNATURE);
            byte[] header = new byte[13];
            put(header, 0, width); put(header, 4, height);
            header[8] = 8; header[9] = (byte) (ink < 0 ? 0 : 2);  // 8-bit grey, or RGB
            NotebookExport.chunk(out, "IHDR", header);
            NotebookExport.about(out, dpi, ink < 0 ? crc : NotebookExport.inkKey(crc, ink));
            if (vectors != null) NotebookExport.chunk(out, NotebookExport.VECTORS, vectors);
            rows = new DeflaterOutputStream(new Idat(out), deflater, 1 << 16);
        }
        /** The first {@code count} rows of {@code greys} ({@code width} each, the grey in the low byte, second ink's share in the next), each filtered by its left neighbour (Sub). */
        @Override public void rows(int[] greys, int count) throws IOException {
            line[0] = 1;
            int rgb = SecondInk.rgb(ink);
            int[] left = new int[3];
            for (int r = 0; r < count; r++) {
                int was = 0;
                java.util.Arrays.fill(left, 0);
                if (ink >= 0) for (int x = 0, i = r * width; x < width; x++, i++) for (int c = 0; c < 3; c++) {
                    int v = NotebookExport.channel(greys[i] & 255, greys[i] >> 8 & 255, rgb >> 16 - 8 * c & 255);
                    line[3 * x + c + 1] = (byte) (v - left[c]); left[c] = v;
                }
                else for (int x = 0, i = r * width; x < width; x++, i++) { int g = greys[i] & 255; line[x + 1] = (byte) (g - was); was = g; }
                rows.write(line, 0, line.length);
            }
        }
        /** The last IDAT and the end; {@code out} is left open. */
        void finish() throws IOException {
            rows.finish(); rows.flush(); deflater.end();
            NotebookExport.chunk(out, "IEND", new byte[0]);
        }
        private static void put(byte[] b, int at, int v) { b[at] = (byte) (v >>> 24); b[at + 1] = (byte) (v >>> 16); b[at + 2] = (byte) (v >>> 8); b[at + 3] = (byte) v; }
        /** The deflated rows as IDAT chunks, one each time its buffer fills, the rest at {@link #flush}. */
        private static final class Idat extends OutputStream {
            private final OutputStream out;
            private final byte[] buffer = new byte[1 << 16];
            private int used;
            Idat(OutputStream out) { this.out = out; }
            @Override public void write(int b) throws IOException { write(new byte[]{(byte) b}, 0, 1); }
            @Override public void write(byte[] b, int off, int len) throws IOException {
                while (len > 0) {
                    int n = Math.min(len, buffer.length - used);
                    System.arraycopy(b, off, buffer, used, n);
                    used += n; off += n; len -= n;
                    if (used == buffer.length) flush();
                }
            }
            @Override public void flush() throws IOException { if (used > 0) { NotebookExport.chunk(out, "IDAT", java.util.Arrays.copyOf(buffer, used)); used = 0; } }
        }
    }
}
