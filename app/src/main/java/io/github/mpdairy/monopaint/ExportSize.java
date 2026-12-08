package io.github.mpdairy.monopaint;

/**
 * The pixel size of Export Page's PNG, its PNG menu's rows (three, the owner, 2026-11-05): Social, 1080 on the page's short
 * side (never bigger than the page); Page, its own size, the notebook's copy's; High Res, twice it, drawn sharp ({@link
 * PngRender#png}); and Super Res, four times it, for a bigger print (the owner, 2026-11-24: "can we create an even higher
 * res version perhaps? like, super res?"; 2026-12-05: "bigger prints are most imp"): the PNG's only ({@link PageExport#sizes}),
 * its Layers file would run to gigabytes. Sizes keep each page's proportions.
 */
enum ExportSize {
    SOCIAL("Social", 1), PAGE("Page", 1), HIGH("High Res", 2), SUPER("Super Res", 4);

    /** Social's short side, px. */
    static final int SOCIAL_SIDE = 1080;
    /** High Res's export pixels a page pixel, and its sharp grid ({@link SharpView}). */
    static final int HIGH_SCALE = 2;
    /** The menu's word (docs/TEXT-STYLE.md). */
    final String label;
    /** Its export pixels a page pixel each way where it is drawn sharp (High Res and Super Res), else 1. */
    final int scale;

    ExportSize(String label, int scale) { this.label = label; this.scale = scale; }
    /** Whether its kept strokes are drawn again finer ({@link PngRender#high}). */
    boolean sharp() { return scale > 1; }

    /** {width, height} for a page of that size. */
    int[] of(int width, int height) {
        double factor = this != SOCIAL ? scale : Math.min(1, (double)SOCIAL_SIDE / Math.min(width, height));
        return new int[]{Math.max(1, (int)Math.round(width * factor)), Math.max(1, (int)Math.round(height * factor))};
    }
    /** Its row in the PNG menu for a page of that size: "Social, 1080 × 1444", "High Res, 3570 × 4774, sharp". */
    String words(int width, int height) {
        int[] size = of(width, height);
        return label + ", " + size[0] + " × " + size[1] + (sharp() ? ", sharp" : "");
    }
}
