// SPDX-FileCopyrightText: 2023-2026 Patrick Gaskin
// SPDX-License-Identifier: AGPL-3.0-or-later
package net.pgaskin.windy;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;
import android.view.SurfaceHolder;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public abstract class WindyWallpaperRenderer extends Thread {
    private static final String TAG = "WindyWallpaperRenderer";

    private static final int MIN_PAGES_TO_SWIPE = 4; // matches the original
    private static final int STATIC_FRAMES = 300;

    // Quantization of the day/night blend, i.e. how many times the colors are
    // updated over a whole transition. Animating is nearly free (it's one
    // uniform buffer write), but static mode has to do a f7ll render for each
    // step, so it make it much coarser.
    private static final float BLEND_STEP = 1.0f / 256;
    private static final float STATIC_BLEND_STEP = 1.0f / 24;
    private static final float BLEND_NOTIFY_STEP = 1.0f / 8; // for system colors

    private static final Set<WindyWallpaperRenderer> renderers = ConcurrentHashMap.newKeySet();

    /** Wakes all renders to check for texture/location updates. */
    static void wakeAll() {
        for (final WindyWallpaperRenderer renderer : renderers) {
            renderer.wake();
        }
    }

    /** Restarts all renderers, to see the current settings from a clean slate. */
    static void restartAll() {
        for (final WindyWallpaperRenderer renderer : renderers) {
            renderer.requestRestart();
        }
    }

    /** Called when the display configuration changes (e.g., fold/unfold), to re-read the size and density. */
    static void displayChangedAll() {
        for (final WindyWallpaperRenderer renderer : renderers) {
            renderer.displayChanged();
        }
    }

    private final Context context;
    private final SurfaceHolder holder;

    private volatile boolean running = true;
    private boolean active;
    private int themeIndex;
    private int pendingWidth, pendingHeight;
    private boolean resized;
    private int appliedWidth, appliedHeight; // last size given to the native renderer

    private float targetOffset; // [-1, 1]
    private float easedOffset;
    private boolean offsetDirty;

    private boolean locationFlowPending;
    private float[] lastLocation;
    private int rendererTheme = -1;
    private int windFieldSeq = -1;
    private int locationSeq = -1;
    private int customSeq = -1;
    private float customBlend = Float.NaN;
    private float notifiedBlend = Float.NaN;

    private volatile boolean staticMode;
    private volatile boolean settingsDirty;
    private boolean settled;
    private boolean restartPending;
    private boolean displayChanged;

    private final SharedPreferences.OnSharedPreferenceChangeListener settingsListener = (prefs, key) -> {
        settingsDirty = true;
        wake();
    };

    protected WindyWallpaperRenderer(String name, Context context, SurfaceHolder holder, int themeIndex, boolean active) {
        super(name);
        this.context = context;
        this.holder = holder;
        this.themeIndex = themeIndex;
        this.active = active;
        this.locationFlowPending = !Location.consentDone(context);
    }

    /** Target framerate. Easing is true during parallax animation. */
    protected abstract int fps(boolean easing);

    /** Reduce animation for battery saver mode. */
    protected boolean powerSave() {
        return false;
    }

    /** Whether the location may be refreshed (which may trigger the permission dialog). */
    protected boolean refreshLocation() {
        return false;
    }

    /** Whether to destroy the renderer while a static frame is showing. */
    protected boolean releaseWhenSettled() {
        return true;
    }

    protected void onColorsChanged() {
    }

    public synchronized void setActive(boolean active) {
        this.active = active;
        notifyAll();
    }

    public synchronized void setThemeIndex(int themeIndex) {
        this.themeIndex = themeIndex;
        notifyAll();
    }

    public synchronized void setSize(int width, int height) {
        Log.i(TAG, getName() + " setSize " + width + "x" + height);
        pendingWidth = width;
        pendingHeight = height;
        resized = true;
        notifyAll();
    }

    public synchronized void setOffset(float xOffset, float xOffsetStep) {
        if (staticMode) {
            return; // no parallax for static mode
        }
        // like the original
        final int steps = (int) (1.0f / xOffsetStep);
        final float stretch = Math.min(steps / (float) MIN_PAGES_TO_SWIPE, 1.0f);
        targetOffset = Math.max(-1.0f, Math.min(1.0f, (xOffset - 0.5f) * 2.0f * stretch));
        offsetDirty = true;
        notifyAll();
    }

    public synchronized void wake() {
        notifyAll();
    }

    /** Re-reads the density and forces a new static frame, even if no size callback arrives. */
    public synchronized void displayChanged() {
        displayChanged = true;
        settled = false;
        notifyAll();
    }

    public synchronized void requestRestart() {
        restartPending = true;
        settled = false; // static mode needs a new frame too
        notifyAll();
    }

    public void shutdown() {
        synchronized (this) {
            running = false;
            notifyAll();
        }
        try {
            join();
        } catch (InterruptedException ignored) {
        }
    }

    @Override
    public void run() {
        float dpiScale = context.getResources().getDisplayMetrics().density;
        final SharedPreferences prefs = Prefs.get(context);
        WindyWallpaperNative renderer = null;
        renderers.add(this);
        prefs.registerOnSharedPreferenceChangeListener(settingsListener);
        try {
            while (running) {
                final int theme;
                synchronized (this) {
                    while (running && !active) {
                        try {
                            wait();
                        } catch (InterruptedException ignored) {
                        }
                    }
                    if (!running) {
                        break;
                    }
                    theme = themeIndex;
                    settingsDirty = false; // clear before reading to avoid losing changes
                }

                if (staticMode != Prefs.staticMode(context)) {
                    staticMode = !staticMode;
                    settled = false;
                }

                if (staticMode && !stale()) {
                    awaitChange();
                    continue;
                }

                final long frameStart = System.nanoTime();

                // A size change (e.g., fold/unfold) recreates the native
                // renderer, since resizing the swapchain in place has been
                // seen to leave it at the old size (what a restart fixes).
                final boolean recreate;
                synchronized (this) {
                    recreate = renderer != null && resized && appliedWidth > 0
                            && (pendingWidth != appliedWidth || pendingHeight != appliedHeight);
                }
                if (recreate) {
                    Log.i(TAG, getName() + " surface size changed " + appliedWidth + "x" + appliedHeight
                            + " -> " + pendingWidth + "x" + pendingHeight + ", recreating renderer");
                }

                final boolean fresh = renderer == null || rendererTheme != theme || recreate;
                if (fresh) {
                    if (renderer != null) {
                        renderer.close();
                        renderer = null;
                    }
                    renderer = new WindyWallpaperNative(holder.getSurface(), theme, dpiScale);
                    renderer.setOffset(staticMode ? 0.0f : easedOffset);
                    rendererTheme = theme;
                    Prefs.setGpuModel(context, renderer.gpuModel()); // only writes if it changed
                    Prefs.setGpuDriver(context, renderer.gpuDriver());
                    settled = false;
                }

                synchronized (this) {
                    if (resized || displayChanged) {
                        // density can differ per display (e.g., foldables)
                        dpiScale = context.getResources().getDisplayMetrics().density;
                        renderer.setDpiScale(dpiScale);
                        displayChanged = false;
                    }
                    if (resized) {
                        renderer.resize(pendingWidth, pendingHeight);
                        appliedWidth = pendingWidth;
                        appliedHeight = pendingHeight;
                        resized = false;
                        settled = false;
                    }
                    if (restartPending) {
                        if (!fresh) {
                            renderer.restart(); // a new one starts clean anyway
                        }
                        restartPending = false;
                    }
                }

                applyCustomTheme(renderer, theme, fresh);

                // Only refresh the location when the wind texture changes,
                // since refreshing saves it, which bumps seq and would make a
                // static frame stale immediately.
                final boolean windFieldUpdated = windFieldSeq != WindField.currentSeq();
                if (windFieldUpdated || fresh) {
                    applyWindField(renderer);
                }
                applyLocation(renderer, windFieldUpdated || (fresh && lastLocation == null), fresh);

                if (staticMode) {
                    renderer.render(); // render the initial blank frame so it feels more responsive
                    renderer.skip(STATIC_FRAMES);
                    renderer.render();
                    settled = true;

                    final long shown = System.nanoTime();
                    if (releaseWhenSettled()) {
                        renderer.close();
                        renderer = null;
                    }
                    Log.i(TAG, getName() + " rendered static frame in " + (shown - frameStart) / 1000000L + "ms"
                            + " (+" + (System.nanoTime() - shown) / 1000000L + "ms cleanup)");

                    awaitChange();
                    continue;
                }

                boolean easing = false;
                synchronized (this) {
                    if (offsetDirty || Math.abs(targetOffset - easedOffset) > 0.001f) {
                        if (powerSave()) {
                            easedOffset = targetOffset;
                        } else {
                            easedOffset += (targetOffset - easedOffset) * 0.18f;
                            easing = Math.abs(targetOffset - easedOffset) > 0.001f;
                        }
                        renderer.setOffset(easedOffset);
                        offsetDirty = easing;
                    }
                }

                renderer.render();

                awaitFrame(frameStart, Prefs.limitFps(context, fps(easing)));
            }
        } catch (Throwable t) {
            Log.e(TAG, getName() + " render loop failed", t);
        } finally {
            prefs.unregisterOnSharedPreferenceChangeListener(settingsListener);
            renderers.remove(this);
            if (renderer != null) {
                renderer.close();
            }
        }
    }

    /** Whether the static-mode frame needs to be updated. */
    private synchronized boolean stale() {
        return !settled || resized || displayChanged
                || themeIndex != rendererTheme
                || windFieldSeq != WindField.currentSeq()
                || locationSeq != Location.currentSeq()
                || (themeIndex == Themes.CUSTOM
                    && (customSeq != CustomTheme.currentSeq() || customBlend != blend()));
    }

    /** Sleeps until the static-mode frame needs to be updated. */
    private synchronized void awaitChange() {
        if (!running || !active || settingsDirty || stale()) {
            return;
        }
        // the day/night blend changes on its own, so wake for the next step of
        // it (0 waits indefinitely, for when nothing is scheduled)
        long timeout = 0;
        if (themeIndex == Themes.CUSTOM) {
            final long next = CustomTheme.nextBlendChange(context, STATIC_BLEND_STEP);
            if (next != 0) {
                timeout = Math.max(next - System.currentTimeMillis(), 1);
            }
        }
        try {
            wait(timeout);
        } catch (InterruptedException ignored) {
        }
    }

    private void applyCustomTheme(WindyWallpaperNative renderer, int theme, boolean fresh) {
        if (theme != Themes.CUSTOM) {
            return;
        }
        final int seq = CustomTheme.currentSeq();
        final float blend = blend();
        if (!fresh && seq == customSeq && blend == customBlend) {
            return;
        }
        renderer.setCustom(CustomTheme.colorsAt(context, blend), CustomTheme.params(context));
        customSeq = seq;
        customBlend = blend;
        if (Float.isNaN(notifiedBlend)) {
            notifiedBlend = blend;
        } else if (Math.abs(blend - notifiedBlend) >= BLEND_NOTIFY_STEP
                || ((blend == 0.0f || blend == 1.0f) && blend != notifiedBlend)) {
            notifiedBlend = blend;
            onColorsChanged();
        }
    }

    /**
     * The current day/night blend, quantized so it isn't re-applied
     * continuously (and, in static mode, doesn't re-render a settled frame more
     * often than it's worth).
     */
    private float blend() {
        final float step = staticMode ? STATIC_BLEND_STEP : BLEND_STEP;
        return Math.round(CustomTheme.blend(context) / step) * step;
    }

    private void applyWindField(WindyWallpaperNative renderer) {
        final WindField.Snapshot snap = WindField.snapshot(context);
        renderer.setWindField(snap.rgba, snap.width, snap.height);
        windFieldSeq = snap.seq;
    }

    private void applyLocation(WindyWallpaperNative renderer, boolean refresh, boolean fresh) {
        if (!refreshLocation()) {
            refresh = false;
        } else if (locationFlowPending && Location.consentDone(context)) {
            locationFlowPending = false;
            refresh = true;
        }
        if (!refresh && !fresh && Location.currentSeq() == locationSeq) {
            return;
        }
        final float[] loc;
        if (refresh) {
            LocationConsentActivity.request(context);
            loc = Location.update(context);
        } else {
            loc = Location.saved(context);
        }
        locationSeq = Location.currentSeq();
        if (loc != null) {
            lastLocation = loc;
        }
        if (lastLocation != null) {
            renderer.setUserLocation(lastLocation[0], lastLocation[1]);
        }
    }

    private synchronized void awaitFrame(long frameStart, int fps) {
        final long remaining = 1000000000L / fps - (System.nanoTime() - frameStart);
        if (running && remaining > 0) {
            try {
                wait(remaining / 1000000L, (int) (remaining % 1000000L));
            } catch (InterruptedException ignored) {
            }
        }
    }
}
