// SPDX-FileCopyrightText: 2026 Patrick Gaskin
// SPDX-License-Identifier: AGPL-3.0-or-later
package net.pgaskin.windy;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

public final class CustomTheme {
    private static final String TAG = "CustomTheme";

    public static final class ColorSpec {
        public final int label; // human-readable
        public final boolean hasAlpha;

        private ColorSpec(int label, boolean hasAlpha) {
            this.label = label;
            this.hasAlpha = hasAlpha;
        }
    }

    // do not change the order or add more values (it must match native and saved prefs)
    public static final int COLOR_SLOW = 0;
    public static final int COLOR_FAST = 1;
    public static final int COLOR_BG1 = 2;
    public static final int COLOR_BG2 = 3;

    public static final ColorSpec[] COLORS = { // [COLOR_*]
            new ColorSpec(R.string.custom_color_slow, true),
            new ColorSpec(R.string.custom_color_fast, true),
            new ColorSpec(R.string.custom_color_bg1, false), // alpha doesn't affect the other colors
            new ColorSpec(R.string.custom_color_bg2, false),
    };

    public static final int COLOR_COUNT = COLORS.length;

    public static final class ParamSpec {
        public final String key; // pref key name
        public final int label; // human-readable
        public final float min, max;
        public final int steps;
        public final int decimals;
        public final boolean logScale; // trail decay only really matters near 1.0

        private ParamSpec(String key, int label, float min, float max, int steps, int decimals, boolean logScale) {
            this.key = key;
            this.label = label;
            this.min = min;
            this.max = max;
            this.steps = steps;
            this.decimals = decimals;
            this.logScale = logScale;
        }

        /** The value at a slider position. */
        public float value(int progress) {
            final float fraction = progress / (float) steps;
            if (logScale) {
                final double lo = Math.log1p(-min);
                final double hi = Math.log1p(-max);
                return (float) (1.0 - Math.exp(lo + (hi - lo) * fraction));
            }
            return min + (max - min) * fraction;
        }

        /** The slider position for a value. */
        public int progress(float value) {
            final double fraction;
            if (logScale) {
                final double lo = Math.log1p(-min);
                final double hi = Math.log1p(-max);
                fraction = (Math.log1p(-Math.min(value, 0.999999)) - lo) / (hi - lo);
            } else {
                fraction = (value - min) / (max - min);
            }
            return Math.round((float) (Math.max(0.0, Math.min(fraction, 1.0)) * steps));
        }

        /** The value text. */
        public String text(float value) {
            return String.format(Locale.getDefault(), "%." + decimals + "f", value);
        }
    }

    // do not change the order or the keys (it must match native and saved prefs)
    public static final int PARAM_LINE_HALF_WIDTH = 0;
    public static final int PARAM_PARTICLE_OPACITY = 1;
    public static final int PARAM_ALPHA_DECAY = 2;
    public static final int PARAM_WIND_SPEED = 3;

    public static final ParamSpec[] PARAMS = { // [PARAM_*]
            new ParamSpec("line_half_width", R.string.param_line_width, 0.25f, 4.0f, 75, 2, false),
            new ParamSpec("particle_opacity", R.string.param_opacity, 0.0f, 2.0f, 100, 2, false),
            new ParamSpec("alpha_decay", R.string.param_trail_decay, 0.95f, 0.9999f, 500, 4, true),
            new ParamSpec("wind_speed", R.string.param_wind_speed, 0.0f, 0.5f, 100, 3, false),
    };

    public static final int PARAM_COUNT = PARAMS.length;

    /** Only affects color, not other params. Day is the default. */
    public static final int VARIANT_DAY = 0;
    public static final int VARIANT_NIGHT = 1;
    public static final int VARIANT_COUNT = 2;
    public static final int VARIANT_AUTO = -1; // schedule

    private static final int MAX_PRESETS = 32;
    private static final int MAX_NAME_LENGTH = 40;

    private static final String JSON_COLORS = "colors";
    private static final String JSON_NIGHT_SUFFIX = "_night";

    private static final AtomicInteger seq = new AtomicInteger();
    private static final Set<Runnable> listeners = ConcurrentHashMap.newKeySet();

    private static volatile int[][] colors; // [VARIANT_*][COLOR_*], immutable once set
    private static volatile float[] params; // [PARAM_*], shared by every variant

    // temporary, only for editor preview
    private static volatile int editVariant = VARIANT_AUTO;
    private static volatile float blendOverride = Float.NaN;

    private CustomTheme() {
    }

    public static int currentSeq() {
        return seq.get();
    }

    // ---- raw per-variant values ----

    private static int[][] allColorsInternal(Context context) {
        int[][] current = colors;
        if (current == null) {
            synchronized (CustomTheme.class) {
                current = colors;
                if (current == null) {
                    final SharedPreferences prefs = Prefs.get(context);
                    final int[] day = parseColors(prefs.getString(Prefs.KEY_CUSTOM_COLORS, null), themeColors(Themes.CUSTOM));
                    // night is day until saved
                    final int[] night = parseColors(prefs.getString(Prefs.KEY_CUSTOM_COLORS_NIGHT, null), day);
                    current = new int[][]{day, night};
                    colors = current;
                }
            }
        }
        return current;
    }

    private static float[] paramsInternal(Context context) {
        float[] current = params;
        if (current == null) {
            synchronized (CustomTheme.class) {
                current = params;
                if (current == null) {
                    current = loadParams(Prefs.get(context), themeParams(Themes.CUSTOM));
                    params = current;
                }
            }
        }
        return current;
    }

    /** The raw colors of one variant, ignoring the schedule. */
    public static int[] colors(Context context, int variant) {
        return allColorsInternal(context)[variant].clone();
    }

    public static int color(Context context, int variant, int component) {
        return allColorsInternal(context)[variant][component];
    }

    /** The params, which every variant shares. */
    public static float[] params(Context context) {
        return paramsInternal(context).clone();
    }

    public static float param(Context context, int param) {
        return paramsInternal(context)[param];
    }

    /** Every variant's raw colors, indexed by {@code VARIANT_*} then {@code COLOR_*}. */
    private static int[][] allColors(Context context) {
        final int[][] all = allColorsInternal(context);
        return new int[][]{all[VARIANT_DAY].clone(), all[VARIANT_NIGHT].clone()};
    }

    // ---- the blended values actually rendered ----

    /**
     * How much of the night variant is currently mixed in, from 0 (day) to 1
     * (night). Always 0 when the schedule is off.
     */
    public static float blend(Context context) {
        if (!DayNight.enabled(context)) {
            return 0.0f;
        }
        final float override = blendOverride;
        if (!Float.isNaN(override)) {
            return override;
        }
        final int edit = editVariant;
        if (edit != VARIANT_AUTO) {
            return edit == VARIANT_NIGHT ? 1.0f : 0.0f;
        }
        return DayNight.state(context, System.currentTimeMillis(), 1.0f).fraction;
    }

    public static long nextBlendChange(Context context, float step) {
        if (!DayNight.enabled(context) || editVariant != VARIANT_AUTO
                || !Float.isNaN(blendOverride)) {
            return 0;
        }
        return DayNight.state(context, System.currentTimeMillis(), step).changeAt;
    }

    public static int[] colorsAt(Context context, float blend) {
        final int[][] all = allColorsInternal(context);
        if (!(blend > 0.0f)) {
            return all[VARIANT_DAY].clone();
        }
        if (blend >= 1.0f) {
            return all[VARIANT_NIGHT].clone();
        }
        final int[] mixed = WindyWallpaperNative.mixColors(all[VARIANT_DAY], all[VARIANT_NIGHT], blend);
        if (mixed != null) {
            return mixed;
        }
        return all[blend < 0.5f ? VARIANT_DAY : VARIANT_NIGHT].clone();
    }

    public static int[] colors(Context context) {
        return colorsAt(context, blend(context));
    }

    public static int currentVariant(Context context) {
        if (!DayNight.enabled(context)) {
            return VARIANT_DAY;
        }
        return DayNight.state(context, System.currentTimeMillis(), 1.0f).fraction >= 0.5f
                ? VARIANT_NIGHT
                : VARIANT_DAY;
    }

    public static void setBlendOverride(float blend) {
        blendOverride = blend; // NaN to reset
        WindyWallpaperRenderer.wakeAll();
        // note: we don't update seq or listeners since this is only for the editor
    }

    /** Whether the blend is currently being driven by hand. */
    public static boolean blendOverridden() {
        return !Float.isNaN(blendOverride);
    }

    public static void setEditVariant(int variant) {
        final int next = variant >= 0 && variant < VARIANT_COUNT ? variant : VARIANT_AUTO;
        if (editVariant != next) {
            editVariant = next;
            notifyChanged();
        }
    }

    public static int[] themeColors(int themeIndex) {
        final int[] result = new int[COLOR_COUNT];
        for (int i = 0; i < COLOR_COUNT; i++) {
            result[i] = WindyWallpaperNative.themeColor(themeIndex, i);
        }
        return result;
    }

    public static float[] themeParams(int themeIndex) {
        final float[] result = new float[PARAM_COUNT];
        for (int i = 0; i < PARAM_COUNT; i++) {
            result[i] = WindyWallpaperNative.themeParam(themeIndex, i);
        }
        return result;
    }

    // ---- updates ----

    /**
     * Replaces one variant's colors, applying them to the active renderers.
     * When persist is false the change is only kept in memory (for live updates
     * while a color is being picked), call {@link #persist} to save it.
     */
    public static void setColors(Context context, int variant, int[] next, boolean persist) {
        checkColors(next);
        // the inner arrays are immutable once published, so only the replaced
        // slots need copying
        final int[][] all = allColorsInternal(context).clone();
        final int[] copy = next.clone();
        all[variant] = copy;
        // keep the unseeded night variant mirroring day until day/night is
        // enabled, so later enabling doesn't resurrect stale day colors
        if (variant == VARIANT_DAY && !hasSavedNight(context)) {
            all[VARIANT_NIGHT] = copy;
        }
        colors = all;
        commit(context, persist);
    }

    public static void setColor(Context context, int variant, int color, int argb, boolean persist) {
        final int[] next = colors(context, variant);
        if (next[color] == argb) {
            return;
        }
        next[color] = argb;
        setColors(context, variant, next, persist);
    }

    /** Replaces the params, which every variant shares. */
    public static void setParams(Context context, float[] next, boolean persist) {
        checkParams(next);
        params = next.clone();
        commit(context, persist);
    }

    public static void setParam(Context context, int param, float value, boolean persist) {
        final float[] next = params(context);
        if (next[param] == value) {
            return;
        }
        next[param] = value;
        setParams(context, next, persist);
    }

    /** Replaces every variant's colors and the params at once, e.g. for a preset. */
    public static void setAll(Context context, int[][] nextColors, float[] nextParams, boolean persist) {
        if (nextColors != null) {
            final int[][] all = new int[VARIANT_COUNT][];
            for (int v = 0; v < VARIANT_COUNT; v++) {
                checkColors(nextColors[v]);
                all[v] = nextColors[v].clone();
            }
            colors = all;
        }
        if (nextParams != null) {
            checkParams(nextParams);
            params = nextParams.clone();
        }
        commit(context, persist);
    }

    /** Sets every variant to the same colors. */
    public static void setAllVariants(Context context, int[] nextColors, float[] nextParams, boolean persist) {
        setAll(context, nextColors == null ? null : new int[][]{nextColors, nextColors}, nextParams, persist);
    }

    /** Copies one variant's colors onto the other. */
    public static void copyVariant(Context context, int from, int to) {
        if (from == to) {
            return;
        }
        final int[][] all = allColorsInternal(context);
        if (Arrays.equals(all[from], all[to])) {
            return;
        }
        setColors(context, to, all[from], true);
    }

    /** Swaps the day and night variants' colors. */
    public static void swapVariants(Context context) {
        final int[][] all = allColorsInternal(context);
        if (Arrays.equals(all[VARIANT_DAY], all[VARIANT_NIGHT])) {
            return;
        }
        setAll(context, new int[][]{all[VARIANT_NIGHT], all[VARIANT_DAY]}, null, true);
    }

    private static void commit(Context context, boolean persist) {
        if (persist) {
            persist(context);
        }
        notifyChanged();
    }

    private static void checkColors(int[] value) {
        if (value == null || value.length != COLOR_COUNT) {
            throw new IllegalArgumentException("expected " + COLOR_COUNT + " colors");
        }
    }

    private static void checkParams(float[] value) {
        if (value == null || value.length != PARAM_COUNT) {
            throw new IllegalArgumentException("expected " + PARAM_COUNT + " params");
        }
    }

    private static boolean hasSavedNight(Context context) {
        return DayNight.enabled(context) || Prefs.get(context).contains(Prefs.KEY_CUSTOM_COLORS_NIGHT);
    }

    public static void persist(Context context) {
        final SharedPreferences.Editor edit = Prefs.get(context).edit();
        final int[][] currentColors = allColorsInternal(context);
        edit.putString(Prefs.KEY_CUSTOM_COLORS, formatColors(currentColors[VARIANT_DAY]));
        if (hasSavedNight(context)) {
            edit.putString(Prefs.KEY_CUSTOM_COLORS_NIGHT, formatColors(currentColors[VARIANT_NIGHT]));
        }
        final float[] currentParams = paramsInternal(context);
        for (int i = 0; i < PARAM_COUNT; i++) {
            edit.putFloat(Prefs.KEY_CUSTOM_PARAM_PREFIX + PARAMS[i].key, currentParams[i]);
        }
        edit.apply();
    }

    /**
     * Writes out the night variant if it has never been saved, mirroring the
     * current day colors so later day edits stop overwriting night.
     */
    public static void seedNight(Context context) {
        if (!Prefs.get(context).contains(Prefs.KEY_CUSTOM_COLORS_NIGHT)) {
            final int[][] all = allColorsInternal(context).clone();
            all[VARIANT_NIGHT] = all[VARIANT_DAY];
            colors = all;
            Prefs.get(context).edit()
                    .putString(Prefs.KEY_CUSTOM_COLORS_NIGHT, formatColors(all[VARIANT_NIGHT]))
                    .apply();
        }
    }

    private static float[] loadParams(SharedPreferences prefs, float[] fallback) {
        final float[] result = fallback.clone();
        for (int i = 0; i < PARAM_COUNT; i++) {
            result[i] = prefs.getFloat(Prefs.KEY_CUSTOM_PARAM_PREFIX + PARAMS[i].key, result[i]);
        }
        return result;
    }

    public static void addListener(Runnable listener) {
        listeners.add(listener);
    }

    public static void removeListener(Runnable listener) {
        listeners.remove(listener);
    }

    /**
     * Broadcasts a change that isn't in the colors themselves: the day/night
     * schedule, which decides how they are blended.
     */
    public static void scheduleChanged() {
        notifyChanged();
    }

    private static void notifyChanged() {
        seq.incrementAndGet();
        WindyWallpaperRenderer.wakeAll();
        if (!listeners.isEmpty()) {
            new Handler(Looper.getMainLooper()).post(() -> {
                for (final Runnable listener : listeners) {
                    listener.run();
                }
            });
        }
    }

    public static final class Preset {
        public final String name;
        public final int[][] colors; // [VARIANT_*][COLOR_*]
        public final float[] params; // [PARAM_*], shared by every variant

        Preset(String name, int[][] colors, float[] params) {
            this.name = name;
            this.colors = colors;
            this.params = params;
        }

        /**
         * Whether the current colors and params still match this preset.
         */
        public boolean matches(Context context) {
            return Arrays.deepEquals(colors, allColors(context))
                    && Arrays.equals(params, params(context));
        }
    }

    public static List<Preset> presets(Context context) {
        final List<Preset> presets = new ArrayList<>();
        final String saved = Prefs.get(context).getString(Prefs.KEY_CUSTOM_PRESETS, null);
        if (saved == null || saved.isEmpty()) {
            return presets;
        }
        try {
            final JSONArray arr = new JSONArray(saved);
            for (int i = 0; i < arr.length(); i++) {
                final JSONObject obj = arr.getJSONObject(i);
                final String name = obj.optString("name", "").trim();
                if (name.isEmpty()) {
                    continue;
                }
                // presets saved before the params or the night variant existed
                // fall back to the defaults and to the day variant respectively
                final int[] dayColors = parseColors(obj.optString(JSON_COLORS, null), themeColors(Themes.CUSTOM));
                final int[] nightColors = parseColors(obj.optString(JSON_COLORS + JSON_NIGHT_SUFFIX, null), dayColors);
                final float[] params = themeParams(Themes.CUSTOM);
                for (int p = 0; p < PARAM_COUNT; p++) {
                    params[p] = (float) obj.optDouble(PARAMS[p].key, params[p]);
                }
                presets.add(new Preset(name, new int[][]{dayColors, nightColors}, params));
            }
        } catch (JSONException ex) {
            Log.w(TAG, "ignoring corrupt presets: " + ex);
        }
        return presets;
    }

    public static Preset preset(Context context, String name) {
        for (final Preset preset : presets(context)) {
            if (preset.name.equals(name)) {
                return preset;
            }
        }
        return null;
    }

    public static void savePreset(Context context, String name) {
        name = normalizeName(name);
        if (name.isEmpty()) {
            return;
        }
        final Preset current = new Preset(name, allColors(context), params(context));
        final List<Preset> presets = presets(context);
        boolean replaced = false;
        for (int i = 0; i < presets.size(); i++) {
            if (presets.get(i).name.equals(name)) {
                presets.set(i, current);
                replaced = true;
                break;
            }
        }
        if (!replaced) {
            while (presets.size() >= MAX_PRESETS) {
                presets.remove(0);
            }
            presets.add(current);
        }
        writePresets(context, presets, name);
    }

    public static void deletePreset(Context context, String name) {
        final List<Preset> presets = presets(context);
        boolean removed = false;
        for (int i = 0; i < presets.size(); i++) {
            if (presets.get(i).name.equals(name)) {
                presets.remove(i);
                removed = true;
                break;
            }
        }
        if (removed) {
            writePresets(context, presets, name.equals(presetName(context)) ? "" : presetName(context));
        }
    }

    public static void loadPreset(Context context, String name) {
        final Preset preset = preset(context, name);
        if (preset == null) {
            return;
        }
        Prefs.get(context).edit().putString(Prefs.KEY_CUSTOM_PRESET, preset.name).apply();
        setAll(context, preset.colors, preset.params, true);
    }

    public static String presetName(Context context) {
        return Prefs.get(context).getString(Prefs.KEY_CUSTOM_PRESET, "");
    }

    public static void setPresetName(Context context, String name) {
        Prefs.get(context).edit().putString(Prefs.KEY_CUSTOM_PRESET, normalizeName(name)).apply();
    }

    public static String normalizeName(String name) {
        name = name == null ? "" : name.trim();
        return name.length() > MAX_NAME_LENGTH ? name.substring(0, MAX_NAME_LENGTH).trim() : name;
    }

    private static void writePresets(Context context, List<Preset> presets, String selected) {
        final JSONArray arr = new JSONArray();
        try {
            for (final Preset preset : presets) {
                final JSONObject obj = new JSONObject();
                obj.put("name", preset.name);
                obj.put(JSON_COLORS, formatColors(preset.colors[VARIANT_DAY]));
                obj.put(JSON_COLORS + JSON_NIGHT_SUFFIX, formatColors(preset.colors[VARIANT_NIGHT]));
                for (int p = 0; p < PARAM_COUNT; p++) {
                    obj.put(PARAMS[p].key, (double) preset.params[p]);
                }
                arr.put(obj);
            }
        } catch (JSONException ex) {
            Log.e(TAG, "failed to save presets", ex);
            return;
        }
        final SharedPreferences.Editor edit = Prefs.get(context).edit();
        edit.putString(Prefs.KEY_CUSTOM_PRESETS, arr.toString());
        edit.putString(Prefs.KEY_CUSTOM_PRESET, selected);
        edit.apply();
    }

    /**
     * Renders the current colors and params as a {@code Theme} for
     * core/src/config.rs, named after the selected preset, if any. With the
     * day/night schedule on, both variants are rendered.
     */
    public static String toRustCode(Context context) {
        final String name = presetName(context);
        final int[][] currentColors = allColorsInternal(context);
        final float[] currentParams = paramsInternal(context);
        if (!DayNight.enabled(context)) {
            return WindyWallpaperNative.themeSource(name, currentColors[VARIANT_DAY], currentParams);
        }
        return WindyWallpaperNative.themeSource(name.isEmpty() ? "Day" : name + " day",
                currentColors[VARIANT_DAY], currentParams)
                + "\n"
                + WindyWallpaperNative.themeSource(name.isEmpty() ? "Night" : name + " night",
                currentColors[VARIANT_NIGHT], currentParams);
    }

    private static String formatColors(int[] colors) {
        final StringBuilder sb = new StringBuilder();
        for (final int color : colors) {
            if (sb.length() != 0) {
                sb.append(',');
            }
            sb.append(String.format(Locale.ROOT, "%08x", color));
        }
        return sb.toString();
    }

    private static int[] parseColors(String saved, int[] fallback) {
        final int[] result = fallback.clone();
        if (saved == null || saved.isEmpty()) {
            return result;
        }
        final String[] parts = saved.split(",", -1);
        for (int i = 0; i < COLOR_COUNT && i < parts.length; i++) {
            try {
                result[i] = (int) Long.parseLong(parts[i].trim(), 16);
            } catch (NumberFormatException ex) {
                Log.w(TAG, "ignoring invalid saved color " + parts[i]);
            }
        }
        return result;
    }
}
