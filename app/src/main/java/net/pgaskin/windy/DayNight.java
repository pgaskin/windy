// SPDX-FileCopyrightText: 2026 Patrick Gaskin
// SPDX-License-Identifier: AGPL-3.0-or-later
package net.pgaskin.windy;

import android.content.Context;

import java.util.Calendar;
import java.util.TimeZone;

public final class DayNight {
    public static final int MODE_SUN = 0; // sunrise/sunset for saved location
    public static final int MODE_CUSTOM = 1; // fixed times

    public static final int DEFAULT_MODE = MODE_SUN;
    public static final int DEFAULT_DAY_MINUTE = 7 * 60; // 07:00
    public static final int DEFAULT_NIGHT_MINUTE = 19 * 60; // 19:00
    public static final int DEFAULT_TRANSITION = 60; // minutes

    private static final long MINUTE_MS = 60 * 1000L;
    private static final long DAY_MS = 24 * 60 * MINUTE_MS;

    private static final long RECHECK_MS = 6 * 60 * MINUTE_MS; // when no pending switch (e.g., polar day/night)
    private static final long MIN_STEP_MS = 5 * 1000L; // while transitioning
    private static final int MAX_EVENTS = 3 * 2; // 3 days of sunrise/sunset
    private static final long MAX_CACHE_MS = 60 * MINUTE_MS; // not too long because DST

    private static final double SUN_ANGLE = -0.833;

    private static final double DEG = Math.PI / 180.0;

    private DayNight() {
    }

    public static final class State {
        public final float fraction; // 0..1 (day..night)
        public final long changeAt; // next millisecond time for step, or 0

        private State(float fraction, long changeAt) {
            this.fraction = Math.max(0.0f, Math.min(1.0f, fraction));
            this.changeAt = changeAt;
        }
    }

    public static boolean enabled(Context context) {
        return Prefs.get(context).getBoolean(Prefs.KEY_DAY_NIGHT, false);
    }

    public static int mode(Context context) {
        final int mode = Prefs.get(context).getInt(Prefs.KEY_DAY_NIGHT_MODE, DEFAULT_MODE);
        return mode == MODE_CUSTOM ? MODE_CUSTOM : MODE_SUN;
    }

    public static int dayMinute(Context context) {
        return minute(context, Prefs.KEY_DAY_NIGHT_DAY, DEFAULT_DAY_MINUTE);
    }

    public static int nightMinute(Context context) {
        return minute(context, Prefs.KEY_DAY_NIGHT_NIGHT, DEFAULT_NIGHT_MINUTE);
    }

    public static int transition(Context context) {
        final int minutes = Prefs.get(context).getInt(Prefs.KEY_DAY_NIGHT_TRANSITION, DEFAULT_TRANSITION);
        return Math.max(0, Math.min(minutes, (int) (12 * 60)));
    }

    public static void save(Context context, boolean enabled, int mode, int dayMinute, int nightMinute, int transition) {
        Prefs.get(context).edit()
                .putBoolean(Prefs.KEY_DAY_NIGHT, enabled)
                .putInt(Prefs.KEY_DAY_NIGHT_MODE, mode == MODE_CUSTOM ? MODE_CUSTOM : MODE_SUN)
                .putInt(Prefs.KEY_DAY_NIGHT_DAY, wrapMinute(dayMinute))
                .putInt(Prefs.KEY_DAY_NIGHT_NIGHT, wrapMinute(nightMinute))
                .putInt(Prefs.KEY_DAY_NIGHT_TRANSITION, Math.max(0, transition))
                .apply();
    }

    public static void setEnabled(Context context, boolean enabled) {
        Prefs.get(context).edit().putBoolean(Prefs.KEY_DAY_NIGHT, enabled).apply();
    }

    private static int minute(Context context, String key, int def) {
        return wrapMinute(Prefs.get(context).getInt(key, def));
    }

    private static int wrapMinute(int minute) {
        return ((minute % (24 * 60)) + 24 * 60) % (24 * 60);
    }

    public static boolean hasLocation(Context context) {
        return Location.saved(context) != null;
    }

    private static final class Schedule {
        // inputs
        final int mode;
        final int dayMinute, nightMinute;
        final int locationSeq;
        final String timeZoneId;
        final long validFrom, validUntil;

        final long[] times; // ascending
        final float[] targets;
        final float constant; // e.g., for polar day/night

        Schedule(int mode, int dayMinute, int nightMinute, int locationSeq, String timeZoneId,
                 long validFrom, long validUntil, long[] times, float[] targets, float constant) {
            this.mode = mode;
            this.dayMinute = dayMinute;
            this.nightMinute = nightMinute;
            this.locationSeq = locationSeq;
            this.timeZoneId = timeZoneId;
            this.validFrom = validFrom;
            this.validUntil = validUntil;
            this.times = times;
            this.targets = targets;
            this.constant = constant;
        }

        boolean valid(Context context, long time) {
            return time >= validFrom && time < validUntil
                    && mode == mode(context)
                    && dayMinute == dayMinute(context)
                    && nightMinute == nightMinute(context)
                    && locationSeq == Location.currentSeq()
                    && timeZoneId.equals(TimeZone.getDefault().getID());
        }
    }

    private static volatile Schedule schedule;

    private static Schedule schedule(Context context, long time) {
        final Schedule cached = schedule;
        if (cached != null && cached.valid(context, time)) {
            return cached;
        }
        final Schedule built = build(context, time);
        schedule = built;
        return built;
    }

    private static Schedule build(Context context, long time) {
        final int mode = mode(context);
        final int dayMinute = dayMinute(context), nightMinute = nightMinute(context);
        final int locationSeq = Location.currentSeq();
        final String timeZoneId = TimeZone.getDefault().getID();
        final float[] location = Location.saved(context);

        final long[] buf = new long[MAX_EVENTS];
        final float[] targetBuf = new float[MAX_EVENTS];
        int count = 0;
        float constant = 0.0f;

        if (mode == MODE_SUN && location != null) {
            final double lng = location[0], lat = location[1];
            final Sun today = sun(lat, lng, time, 0);
            if (today.rise == 0) {
                constant = today.up ? 0.0f : 1.0f; // the sun doesn't rise or set today
            } else {
                for (int cycle = -1; cycle <= 1; cycle++) {
                    final Sun sun = sun(lat, lng, time, cycle);
                    if (sun.rise != 0) {
                        count = add(buf, targetBuf, count, sun.rise, 0.0f);
                        count = add(buf, targetBuf, count, sun.set, 1.0f);
                    }
                }
            }
        } else if (dayMinute != nightMinute) { // nothing to switch between
            final Calendar cal = Calendar.getInstance();
            for (int offset = -1; offset <= 1; offset++) {
                cal.setTimeInMillis(time + offset * DAY_MS);
                count = add(buf, targetBuf, count, atMinute(cal, dayMinute), 0.0f);
                count = add(buf, targetBuf, count, atMinute(cal, nightMinute), 1.0f);
            }
        }

        if (count == 0) {
            return new Schedule(mode, dayMinute, nightMinute, locationSeq, timeZoneId,
                    time, time + RECHECK_MS, new long[0], new float[0], constant);
        }

        final long[] times = new long[count + 2];
        final float[] targets = new float[count + 2];
        System.arraycopy(buf, 0, times, 1, count);
        System.arraycopy(targetBuf, 0, targets, 1, count);
        times[0] = times[1] - DAY_MS;
        targets[0] = 1.0f - targets[1];
        times[count + 1] = times[count] + DAY_MS;
        targets[count + 1] = 1.0f - targets[count];

        final long from = Math.max(times[1], time - MAX_CACHE_MS);
        final long until = Math.min(times[count], time + MAX_CACHE_MS);
        return new Schedule(mode, dayMinute, nightMinute, locationSeq, timeZoneId,
                from, until, times, targets, constant);
    }

    public static State state(Context context, long time, float step) {
        if (!enabled(context)) {
            return new State(0.0f, 0);
        }
        final Schedule schedule = schedule(context, time);
        final long[] times = schedule.times;
        final float[] targets = schedule.targets;
        if (times.length < 2) {
            return new State(schedule.constant, time + RECHECK_MS);
        }

        int prev = 0;
        for (int i = 0; i < times.length && times[i] <= time; i++) {
            prev = i;
        }
        if (prev == times.length - 1) {
            return new State(targets[prev], time + RECHECK_MS); // past everything we computed
        }
        final int next = prev + 1;

        final long ramp = Math.max(0, Math.min(transition(context) * MINUTE_MS, times[next] - times[prev]));
        final long start = times[next] - ramp;
        if (time < start) {
            return new State(targets[prev], start); // waiting for the transition
        }
        if (ramp <= 0) {
            return new State(targets[prev], times[next]); // instant switchover
        }
        final float fraction = targets[prev]
                + (targets[next] - targets[prev]) * ((time - start) / (float) ramp);
        final long stepMs = Math.max(MIN_STEP_MS, (long) (ramp * Math.max(step, 1.0f / 4096)));
        return new State(fraction, Math.min(time + stepMs, times[next]));
    }

    /** For display only, null if none. */
    public static long[] switchTimes(Context context, long time, int mode, int dayMinute, int nightMinute) {
        if (mode == MODE_SUN) {
            final float[] location = Location.saved(context);
            if (location == null) {
                return null;
            }
            final Sun sun = sun(location[1], location[0], time, 0);
            return sun.rise != 0 ? new long[]{sun.rise, sun.set} : null;
        }
        final Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(time);
        return new long[]{atMinute(cal, wrapMinute(dayMinute)), atMinute(cal, wrapMinute(nightMinute))};
    }

    /** For display only, null if none. */
    public static long[] switchTimes(Context context, long time) {
        final int mode = mode(context) == MODE_SUN && hasLocation(context) ? MODE_SUN : MODE_CUSTOM;
        return switchTimes(context, time, mode, dayMinute(context), nightMinute(context));
    }

    private static int add(long[] times, float[] targets, int count, long time, float target) {
        int at = count;
        while (at > 0 && times[at - 1] > time) {
            at--;
        }
        if (at > 0 && times[at - 1] == time) {
            return count;
        }
        System.arraycopy(times, at, times, at + 1, count - at);
        System.arraycopy(targets, at, targets, at + 1, count - at);
        times[at] = time;
        targets[at] = target;
        return count + 1;
    }

    private static long atMinute(Calendar day, int minute) {
        final Calendar cal = (Calendar) day.clone();
        cal.set(Calendar.HOUR_OF_DAY, 0);
        cal.set(Calendar.MINUTE, 0);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        cal.add(Calendar.MINUTE, minute); // so it follows DST changes
        return cal.getTimeInMillis();
    }

    private static final class Sun {
        final long rise, set; // 0 if none for day
        final boolean up; // only meaningful if no rise

        private Sun(long rise, long set, boolean up) {
            this.rise = rise;
            this.set = set;
            this.up = up;
        }
    }

    private static Sun sun(double lat, double lng, long time, int cycle) {
        // https://en.wikipedia.org/wiki/Sunrise_equation
        // https://gml.noaa.gov/grad/solcalc/calcdetails.html
        final double jd = time / (double) DAY_MS + 2440587.5; // julian date
        // the solar day whose transit is nearest, then step whole days from it
        final double n = Math.round(jd - 2451545.0 - 0.0009 + lng / 360.0) + cycle;
        final double mean = n + 0.0009 - lng / 360.0; // mean solar time

        final double anomaly = (357.5291 + 0.98560028 * mean) % 360.0; // solar mean anomaly
        final double center = 1.9148 * Math.sin(anomaly * DEG)
                + 0.0200 * Math.sin(2 * anomaly * DEG)
                + 0.0003 * Math.sin(3 * anomaly * DEG);
        final double ecliptic = (anomaly + center + 180.0 + 102.9372) % 360.0; // ecliptic longitude
        final double transit = 2451545.0 + mean
                + 0.0053 * Math.sin(anomaly * DEG)
                - 0.0069 * Math.sin(2 * ecliptic * DEG); // solar noon

        final double sinDecl = Math.sin(ecliptic * DEG) * Math.sin(23.4397 * DEG);
        final double cosDecl = Math.sqrt(1.0 - sinDecl * sinDecl);
        final double cosHour = (Math.sin(SUN_ANGLE * DEG) - Math.sin(lat * DEG) * sinDecl)
                / (Math.cos(lat * DEG) * cosDecl);
        if (Double.isNaN(cosHour) || cosHour >= 1.0) {
            return new Sun(0, 0, false); // polar night
        }
        if (cosHour <= -1.0) {
            return new Sun(0, 0, true); // polar day
        }
        final double hour = Math.acos(cosHour) / DEG / 360.0; // in days
        return new Sun(millis(transit - hour), millis(transit + hour), true);
    }

    private static long millis(double julian) {
        return Math.round((julian - 2440587.5) * DAY_MS);
    }
}
