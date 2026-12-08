package io.github.mpdairy.monopaint;

/** Bounded page magnification and translation in view pixels. */
final class CanvasViewport {
    float zoom = 1, fitScale = 1, x, y;
    private boolean heldLayout, untouched = true, filled;
    /**
     * Zen Mode: the page covers the whole screen, no room round it, and a pinch never shows any (the owner, 2026-10-29:
     * "zen mode... we need to [limit] the min zoom so that no background will show"; both ways up).
     */
    boolean cover;
    /**
     * The browser (the owner, 2026-11-01, on an iPad: "the lower part is obscured.. full canvas view on the web?"): the
     * whole page fitted to any screen, either way up, past 100% on a large one, and a pinch out stops at that fit.
     */
    boolean whole;
    /**
     * The browser on a desktop (the owner, 2026-11-05: "having the browser be zoomed to full width (for desktop), with
     * maybe a way to scroll down"): with {@link #whole}, a window wider than tall fills its width, its top showing, as
     * sideways on the Manta; a pinch out reaches the whole page ({@link #minZoom}).
     */
    boolean wide;
    /**
     * The page bar hidden (the menu's Page Bar; Zen Mode has {@link #cover}): fitted, an upright page fills the room's
     * height, a little of its sides cropped (the owner, 2026-11-06; the Manta's 1785 x 2387 page at 103%, 1841 x 2462,
     * 28 px off each side), and a pinch out stops there, as sideways.
     */
    boolean tall;
    private float width, height, pageWidth, pageHeight;

    void configure(float width, float height, float pageWidth, float pageHeight) {
        float heldScale=scale();
        this.width=width; this.height=height;
        this.pageWidth=pageWidth; this.pageHeight=pageHeight;
        // Turned sideways, an upright page fills the width, its top showing, a finger pans down (the owner, 2026-10-28: "if
        // it's horizontal i want the top part of the page to show... and vertical it should fit perfectly"), past 100% if
        // that's what fills it ("that % should be the max percent, whatever it is").
        filled=cover || (!whole || wide) && fillsWidth(width,height,pageWidth,pageHeight);
        fitScale=cover ? Math.max(width/pageWidth,height/pageHeight) : filled ? width/pageWidth : tall ? height/pageHeight
                : Math.min(whole ? Float.MAX_VALUE : 1,Math.min(width/pageWidth,height/pageHeight));
        // Fitted (the owner, 2026-10-26: "let's make it fit neatly in both"): the whole page, centred in this view, the
        // room the bars leave, fitted again whenever that room changes (Zen Mode, a turn) until a pinch or pan.
        if(untouched) { zoom=1; x=Math.round((width-pageWidth*fitScale)/2); y=filled ? 0 : Math.round((height-pageHeight*fitScale)/2); return; }
        if(cover)heldLayout=false;
        zoom=heldLayout ? heldScale/fitScale : Math.max(minZoom(),Math.min(8/fitScale,zoom));
        if(!heldLayout)clamp();
    }
    float scale() { return fitScale*zoom; }
    /** A view wider than tall showing an upright page: fitted to the width, not whole. */
    static boolean fillsWidth(float width, float height, float pageWidth, float pageHeight) { return width>height && pageHeight>pageWidth; }
    /**
     * How far a pinch out goes past the fitted page, of its size there: a step back, to look at the page whole (the
     * owner, 2026-12-07, after Procreate: "i often liked zooming out more than the page size, to take a step back and look
     * at the gestalt of the page.. can we add a feature to allow zooming out a little bit?"). About what sideways shows
     * of an upright page.
     */
    static final float STEP_BACK = .6f;
    /**
     * A pinch out stops a step back from the fitted page ({@link #STEP_BACK}; till 2026-12-07 at 100%, the owner's rule
     * of 2026-10-29), the page centred in the room. Sideways, the width filled, it goes down to the whole page (the owner,
     * 2026-11-10: "when it's horizontal, we should allow the user to zoom down to fit the full page"), as a desktop's
     * browser ({@link #wide}); Zen Mode never shows room ({@link #cover}), and the browser's whole page stays the least.
     */
    float minZoom() { return across() ? Math.min(1,height*pageWidth/(width*pageHeight)) : filled || whole ? 1 : STEP_BACK; }
    /** The width filled, the whole page a pinch out away: sideways on the tablet, a desktop's browser. */
    private boolean across() { return filled && !cover; }
    int percent() { return Math.round(scale()*100); }
    /** Back to the fitted view ({@link #configure}). */
    void reset() { heldLayout=false; zoom=1; x=y=0; untouched=true; }
    /** Still fitted: no pan, zoom or chrome change since the reset. */
    boolean untouched() { return untouched; }
    /**
     * 100% placement where the artwork began, for MonoPaint's Expand canvas ({@code FullscreenController}): the far
     * edges on the canvas edges away from the bars, right or left (by hand), and the top.
     */
    float homeX(boolean leftHanded) { return leftHanded?0:width-pageWidth; }
    float homeY() { return 0; }
    void actualSize(boolean leftHanded) { hold(1,homeX(leftHanded),homeY()); }
    /** Retain the exact view while chrome changes around it. */
    void hold(float scale,float x,float y) { heldLayout=true; untouched=false; zoom=scale/fitScale; this.x=x; this.y=y; }
    void gesture(float factor, float oldX, float oldY, float newX, float newY) {
        if(!Float.isFinite(factor) || factor<=0) return;
        // A hidden bar may leave a previously fitted page below the new fit scale.
        // Panning must not unexpectedly magnify it; pinch out or reset to adopt the new fit.
        float next=Math.max(Math.min(minZoom(),zoom),Math.min(8/fitScale,zoom*factor));
        // The browser: a pinch out to the whole page is the whole page again, centred and kept through a turn.
        if(whole && !filled && !heldLayout && next<=1) { reset(); configure(width,height,pageWidth,pageHeight); return; }
        heldLayout=next<minZoom(); untouched=false;
        float ratio=next/zoom;
        x=newX-(oldX-x)*ratio; y=newY-(oldY-y)*ratio; zoom=next;
        clamp();
        // Zoomed out past the width filled, or a step back from the fit: the page centred whichever way it is smaller than the view.
        if(across()||zoom<1) {
            float w=pageWidth*scale(), h=pageHeight*scale();
            if(w<width)x=Math.round((width-w)/2);
            if(h<height)y=Math.round((height-h)/2);
        }
    }
    private void clamp() {
        x=Math.max(Math.min(0,width-pageWidth*scale()),Math.min(Math.max(0,width-pageWidth*scale()),x));
        y=Math.max(Math.min(0,height-pageHeight*scale()),Math.min(Math.max(0,height-pageHeight*scale()),y));
    }
}
