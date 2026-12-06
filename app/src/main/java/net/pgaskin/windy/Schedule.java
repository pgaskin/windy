// SPDX-FileCopyrightText: 2026 Patrick Gaskin
// SPDX-License-Identifier: AGPL-3.0-or-later
package net.pgaskin.windy;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.util.Log;

import java.util.Calendar;
import java.util.Locale;

/**
 * Day/night theme scheduling: smoothly fades between a "day" and a "night"
 * theme, either at manually set times or by following the system dark mode.
 *
 * While enabled, every Windy wallpaper renders the scheduled colors (through
 * the custom theme path in the renderer) no matter which theme it was set as.
 */
public final class Schedule {
    private static final String TAG = "Schedule";

    public static final int TRIGGER_TIMES = 0;
    public static final int TRIGGER_SYSTEM = 1;
    public static final int TRIGGER_SUN = 2;

    public static final int SPACE_OKLAB = 0;
    public static final int SPACE_OKLCH = 1;

    public static final int DEFAULT_DAY_START = 7 * 60; // minutes after midnight
    public static final int DEFAULT_NIGHT_START = 19 * 60;
    public static final int DEFAULT_FADE = 30; // minutes

    private static final int MINUTES_PER_DAY = 24 * 60;
    private static final int STEPS = 64; // quantization of the blend (the renderer only updates when it changes)

    private Schedule() {
    }

    /** A theme assigned to the day or night slot. */
    public static final class Slot {
        /** Index into {@link Themes#ALL} for a built-in theme, or -1 for a custom theme/preset. */
        public final int themeIndex;
        /** Saved custom preset name, or null if built-in or unsaved custom. */
        public final String presetName;
        public final String label;
        public final int[] colors;
        public final float[] params;

        private Slot(int themeIndex, String presetName, String label, int[] colors, float[] params) {
            this.themeIndex = themeIndex;
            this.presetName = presetName;
            this.label = label;
            this.colors = colors;
            this.params = params;
        }

        static Slot theme(int index) {
            final Themes.Entry theme = Themes.get(index);
            return new Slot(theme.index, null, theme.name, CustomTheme.themeColors(theme.index), CustomTheme.themeParams(theme.index));
        }

        static Slot preset(CustomTheme.Preset preset) {
            return new Slot(-1, preset.name, preset.name, preset.colors.clone(), preset.params.clone());
        }

        static Slot custom(String label, int[] colors, float[] params) {
            return new Slot(-1, null, label, colors.clone(), params.clone());
        }

        public boolean isBuiltIn() {
            return themeIndex >= 0;
        }

        public boolean isPreset() {
            return themeIndex < 0 && presetName != null && !presetName.isEmpty();
        }

        public boolean matchesTheme(int index) {
            return themeIndex >= 0 && themeIndex == index;
        }

        public boolean matchesPreset(String name) {
            return isPreset() && presetName.equals(name);
        }

        public boolean matchesUnsavedCustom() {
            return themeIndex < 0 && !isPreset();
        }

        String serialize() {
            if (themeIndex >= 0) {
                return "t:" + Themes.get(themeIndex).service;
            }
            final StringBuilder sb = new StringBuilder(isPreset() ? "p:" : "c:");
            for (int i = 0; i < colors.length; i++) {
                sb.append(i == 0 ? "" : ",").append(String.format(Locale.ROOT, "%08x", colors[i]));
            }
            sb.append('|');
            for (int i = 0; i < params.length; i++) {
                sb.append(i == 0 ? "" : ",").append(params[i]);
            }
            return sb.append('|').append((isPreset() ? presetName : label).replace('|', ' ')).toString();
        }

        static Slot parse(Context context, String s) {
            if (s != null) {
                try {
                    if (s.startsWith("t:")) {
                        for (final Themes.Entry theme : Themes.ALL) {
                            if (theme.service.equals(s.substring(2))) {
                                return theme(theme.index);
                            }
                        }
                    } else if (s.startsWith("p:") || s.startsWith("c:")) {
                        final boolean isPreset = s.startsWith("p:");
                        final String[] parts = s.substring(2).split("\\|", 3);
                        final String[] c = parts[0].split(",");
                        final String[] p = parts[1].split(",");
                        final String name = parts.length > 2 ? parts[2] : "";
                        if (isPreset && !name.isEmpty()) {
                            final CustomTheme.Preset live = CustomTheme.preset(context, name);
                            if (live != null) {
                                return preset(live);
                            }
                        }
                        if (c.length == CustomTheme.COLOR_COUNT && p.length == CustomTheme.PARAM_COUNT) {
                            final int[] colors = new int[c.length];
                            final float[] params = new float[p.length];
                            for (int i = 0; i < c.length; i++) {
                                colors[i] = (int) Long.parseLong(c[i], 16);
                            }
                            for (int i = 0; i < p.length; i++) {
                                params[i] = Float.parseFloat(p[i]);
                            }
                            return new Slot(-1, isPreset && !name.isEmpty() ? name : null, name, colors, params);
                        }
                    }
                } catch (RuntimeException ex) {
                    Log.w(TAG, "ignoring invalid saved slot " + s, ex);
                }
            }
            return null;
        }
    }

    /** What to render right now. */
    public static final class State {
        public final int[] colors;
        public final float[] params;
        /** Changes whenever the colors or params would. */
        public final int key;
        /** Blend towards night, 0 (day) to 1 (night). */
        public final float night;
        /** How long until the state could next change on its own, or Long.MAX_VALUE if only settings or the system can. */
        public final long nextChangeMillis;

        State(int[] colors, float[] params, int key, float night, long nextChangeMillis) {
            this.colors = colors;
            this.params = params;
            this.key = key;
            this.night = night;
            this.nextChangeMillis = nextChangeMillis;
        }
    }

    public static boolean enabled(Context context) {
        return Prefs.get(context).getBoolean(Prefs.KEY_SCHEDULE_ENABLED, false);
    }

    public static void setEnabled(Context context, boolean enabled) {
        Prefs.get(context).edit().putBoolean(Prefs.KEY_SCHEDULE_ENABLED, enabled).apply();
        WindyWallpaperRenderer.wakeAll();
    }

    public static int trigger(Context context) {
        final int v = intPref(context, Prefs.KEY_SCHEDULE_TRIGGER, TRIGGER_SUN);
        if (v == TRIGGER_SYSTEM) {
            return TRIGGER_SYSTEM;
        }
        if (v == TRIGGER_TIMES) {
            return TRIGGER_TIMES;
        }
        return TRIGGER_SUN;
    }

    public static void setTrigger(Context context, int trigger) {
        Prefs.get(context).edit().putString(Prefs.KEY_SCHEDULE_TRIGGER, String.valueOf(trigger)).apply();
        WindyWallpaperRenderer.wakeAll();
    }

    public static int colorSpace(Context context) {
        return intPref(context, Prefs.KEY_SCHEDULE_COLOR_SPACE, SPACE_OKLAB) == SPACE_OKLCH
                ? SPACE_OKLCH : SPACE_OKLAB;
    }

    public static void setColorSpace(Context context, int space) {
        Prefs.get(context).edit().putString(Prefs.KEY_SCHEDULE_COLOR_SPACE, String.valueOf(space)).apply();
        WindyWallpaperRenderer.wakeAll();
    }

    public static int dayStart(Context context) {
        return minutes(intPref(context, Prefs.KEY_SCHEDULE_DAY_START, DEFAULT_DAY_START));
    }

    public static int nightStart(Context context) {
        return minutes(intPref(context, Prefs.KEY_SCHEDULE_NIGHT_START, DEFAULT_NIGHT_START));
    }

    public static void setTimes(Context context, int dayStart, int nightStart) {
        Prefs.get(context).edit()
                .putInt(Prefs.KEY_SCHEDULE_DAY_START, minutes(dayStart))
                .putInt(Prefs.KEY_SCHEDULE_NIGHT_START, minutes(nightStart))
                .apply();
        WindyWallpaperRenderer.wakeAll();
    }

    public static int fadeMinutes(Context context) {
        return Math.max(0, intPref(context, Prefs.KEY_SCHEDULE_FADE, DEFAULT_FADE));
    }

    public static void setFadeMinutes(Context context, int minutes) {
        Prefs.get(context).edit().putString(Prefs.KEY_SCHEDULE_FADE, String.valueOf(Math.max(0, minutes))).apply();
        WindyWallpaperRenderer.wakeAll();
    }

    public static Slot day(Context context) {
        final Slot slot = Slot.parse(context, Prefs.get(context).getString(Prefs.KEY_SCHEDULE_DAY, null));
        return slot != null ? slot : defaultSlot("Blue", 0);
    }

    public static Slot night(Context context) {
        final Slot slot = Slot.parse(context, Prefs.get(context).getString(Prefs.KEY_SCHEDULE_NIGHT, null));
        return slot != null ? slot : defaultSlot("Midnight", 1);
    }

    public static void setDay(Context context, Slot slot) {
        Prefs.get(context).edit().putString(Prefs.KEY_SCHEDULE_DAY, slot.serialize()).apply();
        WindyWallpaperRenderer.wakeAll();
    }

    public static void setNight(Context context, Slot slot) {
        Prefs.get(context).edit().putString(Prefs.KEY_SCHEDULE_NIGHT, slot.serialize()).apply();
        WindyWallpaperRenderer.wakeAll();
    }

    /** Assigns a built-in theme. */
    public static Slot slotForTheme(int themeIndex) {
        return Slot.theme(themeIndex);
    }

    /** Assigns a saved custom preset. */
    public static Slot slotForPreset(CustomTheme.Preset preset) {
        return Slot.preset(preset);
    }

    /** Assigns a copy of the current unsaved custom theme. */
    public static Slot slotForCustom(Context context) {
        final String preset = CustomTheme.presetName(context);
        if (!preset.isEmpty()) {
            final CustomTheme.Preset p = CustomTheme.preset(context, preset);
            if (p != null) {
                return Slot.preset(p);
            }
        }
        return Slot.custom(Themes.get(Themes.CUSTOM).name,
                CustomTheme.colors(context), CustomTheme.params(context));
    }

    private static Slot defaultSlot(String name, int fallback) {
        for (final Themes.Entry theme : Themes.ALL) {
            if (theme.index != Themes.CUSTOM && theme.name.equals(name)) {
                return Slot.theme(theme.index);
            }
        }
        return Slot.theme(fallback);
    }

    private static int minutes(int value) {
        return ((value % MINUTES_PER_DAY) + MINUTES_PER_DAY) % MINUTES_PER_DAY;
    }

    private static int intPref(Context context, String key, int def) {
        final SharedPreferences prefs = Prefs.get(context);
        try {
            final String s = prefs.getString(key, null);
            return s != null ? Integer.parseInt(s) : def;
        } catch (ClassCastException ex) {
            return prefs.getInt(key, def);
        } catch (NumberFormatException ex) {
            Log.w(TAG, "ignoring invalid " + key);
            return def;
        }
    }

    public static boolean systemNight(Context context) {
        return (context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }

    /** Blends two slots at fraction {@code t} (0 = day, 1 = night) using the configured color space. */
    public static State blend(Context context, Slot day, Slot night, float t) {
        return buildState(day, night, t, colorSpace(context), Long.MAX_VALUE);
    }

    /** The current state, from the saved settings. */
    public static State state(Context context) {
        return state(context, System.currentTimeMillis());
    }

    /** The state at a time (for the saved settings). */
    public static State state(Context context, long nowMillis) {
        final Slot day = day(context);
        final Slot night = night(context);

        final float blend;
        long next = Long.MAX_VALUE;
        final int mode = trigger(context);
        if (mode == TRIGGER_SYSTEM) {
            blend = systemNight(context) ? 1.0f : 0.0f;
        } else {
            final Calendar cal = Calendar.getInstance();
            cal.setTimeInMillis(nowMillis);
            final double minuteOfDay = cal.get(Calendar.HOUR_OF_DAY) * 60.0 + cal.get(Calendar.MINUTE)
                    + cal.get(Calendar.SECOND) / 60.0 + cal.get(Calendar.MILLISECOND) / 60000.0;
            final int fade = fadeMinutes(context);
            final int startDay;
            final int startNight;
            if (mode == TRIGGER_SUN) {
                final int[] sun = sunTimes(context, cal);
                if (sun != null) {
                    // Center the transition on sunrise/sunset so dusk and dawn
                    // begin before and finish after the sun crosses the horizon.
                    startDay = minutes(sun[0] - fade / 2);
                    startNight = minutes(sun[1] - fade / 2);
                } else {
                    startDay = DEFAULT_DAY_START;
                    startNight = DEFAULT_NIGHT_START;
                }
            } else {
                startDay = dayStart(context);
                startNight = nightStart(context);
            }
            final double[] result = timesBlend(minuteOfDay, startDay, startNight, fade);
            blend = (float) result[0];
            next = (long) (result[1] * 60000.0);
        }

        final int q = Math.round(blend * STEPS);
        return buildState(day, night, q / (float) STEPS, colorSpace(context), next);
    }

    private static State buildState(Slot day, Slot night, float t, int space, long next) {
        t = Math.max(0f, Math.min(1f, t));
        final int[] colors;
        final float[] params;
        if (t <= 0f) {
            colors = day.colors.clone();
            params = day.params.clone();
        } else if (t >= 1f) {
            colors = night.colors.clone();
            params = night.params.clone();
        } else {
            final int[] mixed = WindyWallpaperNative.blendColors(day.colors, night.colors, t, space);
            colors = mixed != null ? mixed : (t < 0.5f ? day.colors.clone() : night.colors.clone());
            params = new float[CustomTheme.PARAM_COUNT];
            for (int i = 0; i < params.length; i++) {
                params[i] = day.params[i] + (night.params[i] - day.params[i]) * t;
            }
        }

        int key = 17;
        for (final int c : colors) {
            key = key * 31 + c;
        }
        for (final float p : params) {
            key = key * 31 + Float.floatToIntBits(p);
        }
        return new State(colors, params, key, t, next);
    }

    /**
     * The blend towards night (0-1, eased) at a time of day, and the minutes
     * until it next changes by a visible step (or until the next transition
     * starts, if it's steady).
     */
    static double[] timesBlend(double minuteOfDay, int dayStart, int nightStart, int fade) {
        if (dayStart == nightStart) {
            return new double[]{0.0, MINUTES_PER_DAY}; // no night
        }
        // a fade can't be longer than the shortest period between the two
        final int toNight = minutes(nightStart - dayStart);
        final int toDay = MINUTES_PER_DAY - toNight;
        final double f = Math.min(fade, Math.min(toNight, toDay));

        final double sinceNight = mod(minuteOfDay - nightStart);
        final double sinceDay = mod(minuteOfDay - dayStart);

        if (f > 0 && sinceNight < f) {
            return new double[]{ease(sinceNight / f), Math.max(f / STEPS, 1.0 / 60.0)};
        }
        if (f > 0 && sinceDay < f) {
            return new double[]{1.0 - ease(sinceDay / f), Math.max(f / STEPS, 1.0 / 60.0)};
        }
        final boolean isNight = sinceNight < sinceDay; // whichever started most recently
        final double untilNight = mod(nightStart - minuteOfDay);
        final double untilDay = mod(dayStart - minuteOfDay);
        // (a hard switch has an exact boundary: wake up just after it)
        return new double[]{isNight ? 1.0 : 0.0, Math.max(Math.min(untilNight, untilDay), 1.0 / 60.0)};
    }

    private static double mod(double minutes) {
        final double m = minutes % MINUTES_PER_DAY;
        return m < 0 ? m + MINUTES_PER_DAY : m;
    }

    /**
     * Computes today's local sunrise and sunset times in minutes after midnight
     * from the saved location using the NOAA solar position equations, or null
     * if no location is saved or at extreme polar latitudes.
     */
    public static int[] sunTimes(Context context) {
        return sunTimes(context, Calendar.getInstance());
    }

    static int[] sunTimes(Context context, Calendar cal) {
        final float[] loc = Location.saved(context);
        if (loc == null) {
            return null;
        }
        return sunTimes(cal, loc[1], loc[0]); // Location.saved returns {lng, lat}
    }

    static int[] sunTimes(Calendar cal, double latDeg, double lngDeg) {
        final int dayOfYear = cal.get(Calendar.DAY_OF_YEAR);
        final int daysInYear = cal.getActualMaximum(Calendar.DAY_OF_YEAR);
        final double gamma = 2.0 * Math.PI / daysInYear * (dayOfYear - 1);
        final double eqTime = 229.18 * (0.000075
                + 0.001868 * Math.cos(gamma)
                - 0.032077 * Math.sin(gamma)
                - 0.014615 * Math.cos(2.0 * gamma)
                - 0.040849 * Math.sin(2.0 * gamma));
        final double decl = 0.006918
                - 0.399912 * Math.cos(gamma)
                + 0.070257 * Math.sin(gamma)
                - 0.006758 * Math.cos(2.0 * gamma)
                + 0.000907 * Math.sin(2.0 * gamma)
                - 0.002697 * Math.cos(3.0 * gamma)
                + 0.00148 * Math.sin(3.0 * gamma);

        final double latRad = Math.toRadians(latDeg);
        final double cosHa = Math.cos(Math.toRadians(90.833)) / (Math.cos(latRad) * Math.cos(decl))
                - Math.tan(latRad) * Math.tan(decl);
        if (cosHa > 1.0 || cosHa < -1.0 || Double.isNaN(cosHa)) {
            return null; // polar night or midnight sun
        }
        final double haDeg = Math.toDegrees(Math.acos(cosHa));
        final double tzOffsetMinutes = cal.getTimeZone().getOffset(cal.getTimeInMillis()) / 60000.0;
        final int sunrise = minutes((int) Math.round(720.0 - 4.0 * (lngDeg + haDeg) - eqTime + tzOffsetMinutes));
        final int sunset = minutes((int) Math.round(720.0 - 4.0 * (lngDeg - haDeg) - eqTime + tzOffsetMinutes));
        return new int[]{sunrise, sunset};
    }

    private static double ease(double x) { // smoothstep
        x = Math.max(0.0, Math.min(1.0, x));
        return x * x * (3.0 - 2.0 * x);
    }
}
