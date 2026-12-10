// SPDX-FileCopyrightText: 2026 Patrick Gaskin
// SPDX-License-Identifier: AGPL-3.0-or-later
package net.pgaskin.windy;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.WallpaperInfo;
import android.app.WallpaperManager;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.MenuItem;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.Toolbar;

import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity {
    private static final String TAG = "MainActivity";

    private static final int REQUEST_SET_WALLPAPER = 1;
    private static final int COLOR_SUN_ACTIVE = 0xFFF5C451;

    private WindyWallpaperView preview;
    private HorizontalScrollView themeScroll;
    private LinearLayout themeList;
    private CustomThemeView customTheme;

    private View scheduleBar;
    private TextView scheduleDayName;
    private TextView scheduleNightName;
    private SeekBar schedulePreviewSeek;

    private MenuItem scheduleItem;
    private MenuItem customizeItem;

    private final List<ThemeChip> chips = new ArrayList<>();
    private int selectedChip = 0;
    private boolean scheduleMode;

    // Strictly one Day and one Night chip at all times (never KIND_NEW_CUSTOM).
    private int dayChipIndex = -1;
    private int nightChipIndex = -1;
    // Remembered across consecutive taps on the same chip so tapping an
    // unassigned chip twice sets it to Night without losing the previous Day.
    private int lastTappedChip = -1;
    private int previousDayChip = -1;

    private final Runnable customThemeListener = this::refreshCustomThumbnails;

    private static final class ThemeChip {
        static final int KIND_BUILTIN = 0;
        static final int KIND_PRESET = 1;
        static final int KIND_NEW_CUSTOM = 2;

        final int kind;
        final int themeIndex; // valid for KIND_BUILTIN; Themes.CUSTOM for others
        final CustomTheme.Preset preset; // non-null for KIND_PRESET

        View card;
        ImageView image;
        View badge;
        View badgeSun;
        View badgeMoon;

        ThemeChip(int kind, int themeIndex, CustomTheme.Preset preset) {
            this.kind = kind;
            this.themeIndex = themeIndex;
            this.preset = preset;
        }

        boolean canSchedule() {
            return kind != KIND_NEW_CUSTOM;
        }

        String displayName(Activity activity) {
            if (kind == KIND_BUILTIN) {
                return Themes.get(themeIndex).name;
            }
            if (kind == KIND_PRESET) {
                return preset.name;
            }
            return activity.getString(R.string.schedule_new_custom);
        }

        String contentDescription(Activity activity) {
            if (kind == KIND_BUILTIN) {
                return Themes.get(themeIndex).label;
            }
            return displayName(activity);
        }

        String serviceClass() {
            return Themes.get(kind == KIND_BUILTIN ? themeIndex : Themes.CUSTOM).service;
        }

        Schedule.Slot toSlot(Activity activity) {
            if (kind == KIND_BUILTIN) {
                return Schedule.slotForTheme(themeIndex);
            }
            if (kind == KIND_PRESET) {
                return Schedule.slotForPreset(preset);
            }
            return Schedule.slotForCustom(activity);
        }

        boolean matchesSlot(Schedule.Slot slot) {
            if (slot == null || !canSchedule()) {
                return false;
            }
            if (kind == KIND_BUILTIN) {
                return slot.matchesTheme(themeIndex);
            }
            if (kind == KIND_PRESET) {
                return slot.matchesPreset(preset.name);
            }
            return false;
        }

        boolean sameIdentity(ThemeChip other) {
            if (other == null || kind != other.kind) {
                return false;
            }
            if (kind == KIND_BUILTIN) {
                return themeIndex == other.themeIndex;
            }
            if (kind == KIND_PRESET) {
                return preset.name.equals(other.preset.name);
            }
            return true;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.main_activity);

        preview = findViewById(R.id.preview);
        themeScroll = findViewById(R.id.theme_scroll);
        themeList = findViewById(R.id.theme_list);
        customTheme = findViewById(R.id.custom_theme);

        scheduleBar = findViewById(R.id.schedule_bar);
        scheduleDayName = findViewById(R.id.schedule_day_name);
        scheduleNightName = findViewById(R.id.schedule_night_name);
        schedulePreviewSeek = findViewById(R.id.schedule_preview_seek);

        customTheme.setOnPresetsChangedListener(this::onPresetsChanged);

        final Toolbar toolbar = findViewById(R.id.toolbar);
        toolbar.inflateMenu(R.menu.main);
        scheduleItem = toolbar.getMenu().findItem(R.id.action_schedule);
        customizeItem = toolbar.getMenu().findItem(R.id.action_customize);
        toolbar.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == R.id.action_settings) {
                startActivity(new Intent(this, SettingsActivity.class));
                return true;
            }
            if (item.getItemId() == R.id.action_customize) {
                showCustomizeDialog();
                return true;
            }
            if (item.getItemId() == R.id.action_schedule) {
                toggleScheduleMode();
                return true;
            }
            return false;
        });

        findViewById(R.id.set_wallpaper).setOnClickListener(v -> setAsWallpaper());

        findViewById(R.id.schedule_day_chip).setOnClickListener(v -> jumpToScheduleChip(dayChipIndex, 0));
        findViewById(R.id.schedule_night_chip).setOnClickListener(v -> jumpToScheduleChip(nightChipIndex, 100));
        schedulePreviewSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser) {
                    applySchedulePreviewBlend(progress / 100f);
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });

        applyInsets(toolbar);
        applySystemBarAppearance();

        scheduleMode = Schedule.enabled(this);
        rebuildChips(null, null);
        initRolesFromSavedSchedule();
        selectInitialChip();
        refreshScheduleUi();
    }

    @Override
    protected void onStart() {
        super.onStart();
        CustomTheme.addListener(customThemeListener);
        refreshCustomThumbnails();
    }

    @Override
    protected void onStop() {
        super.onStop();
        CustomTheme.removeListener(customThemeListener);
    }

    @Override
    protected void onResume() {
        super.onResume();
        preview.setPaused(false);
        // sync schedule toggle in case it was changed in Settings
        final boolean savedSchedule = Schedule.enabled(this);
        if (savedSchedule != scheduleMode) {
            scheduleMode = savedSchedule;
            if (scheduleMode) {
                initRolesFromSavedSchedule();
            }
            refreshScheduleUi();
        } else if (scheduleMode) {
            refreshScheduleBar();
        }
        // ask about the wind data first, then about the location (like the
        // wallpaper does when it's started from the picker)
        if (Prefs.dataConsentPending(this)) {
            WindFieldConsentActivity.request(this);
        } else {
            LocationConsentActivity.request(this);
            Location.update(this);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        preview.setPaused(true);
    }

    private void applyInsets(Toolbar toolbar) {
        // preview is edge-to-edge, toolbars are inset
        findViewById(R.id.root).setOnApplyWindowInsetsListener((v, insets) -> {
            final Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            toolbar.setPadding(bars.left, bars.top, bars.right, 0);
            themeScroll.setPadding(bars.left, themeScroll.getPaddingTop(), bars.right, bars.bottom);
            customTheme.setPadding(bars.left, customTheme.getPaddingTop(), bars.right, 0);
            return insets;
        });
    }

    private void applySystemBarAppearance() {
        final WindowInsetsController controller = getWindow().getInsetsController();
        if (controller == null) {
            return;
        }
        // the status bar is over the preview, the navigation bar is over the theme selector
        final boolean night = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        controller.setSystemBarsAppearance(
                night ? 0 : WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
    }

    private int initialThemeIndex() {
        final WallpaperInfo info = WallpaperManager.getInstance(this).getWallpaperInfo();
        if (info != null && getPackageName().equals(info.getPackageName())) {
            for (Themes.Entry theme : Themes.ALL) {
                if (theme.service.equals(info.getServiceName())) {
                    return theme.index;
                }
            }
        }
        return Prefs.themeIndex(this);
    }

    private void selectInitialChip() {
        if (scheduleMode && isValidScheduleIndex(dayChipIndex) && isValidScheduleIndex(nightChipIndex)) {
            selectChip(dayChipIndex, false);
            final float currentBlend = Schedule.state(this).night;
            schedulePreviewSeek.setProgress(Math.round(currentBlend * 100f));
            applySchedulePreviewBlend(currentBlend);
            return;
        }
        final int initial = initialThemeIndex();
        int target = 0;
        if (initial == Themes.CUSTOM) {
            target = findPresetOrNewChip(CustomTheme.presetName(this));
        } else {
            for (int i = 0; i < chips.size(); i++) {
                if (chips.get(i).kind == ThemeChip.KIND_BUILTIN && chips.get(i).themeIndex == initial) {
                    target = i;
                    break;
                }
            }
        }
        selectChip(target, false);
    }

    private int findPresetOrNewChip(String presetName) {
        if (presetName != null && !presetName.isEmpty()) {
            for (int i = 0; i < chips.size(); i++) {
                final ThemeChip chip = chips.get(i);
                if (chip.kind == ThemeChip.KIND_PRESET && presetName.equals(chip.preset.name)) {
                    return i;
                }
            }
        }
        return chips.size() - 1; // NEW_CUSTOM is always last
    }

    private void rebuildChips(ThemeChip prevDay, ThemeChip prevNight) {
        chips.clear();
        themeList.removeAllViews();

        for (final Themes.Entry theme : Themes.ALL) {
            if (theme.index == Themes.CUSTOM) {
                continue; // custom presets + "+" chip live at the end of the bar
            }
            chips.add(new ThemeChip(ThemeChip.KIND_BUILTIN, theme.index, null));
        }
        for (final CustomTheme.Preset preset : CustomTheme.presets(this)) {
            chips.add(new ThemeChip(ThemeChip.KIND_PRESET, Themes.CUSTOM, preset));
        }
        chips.add(new ThemeChip(ThemeChip.KIND_NEW_CUSTOM, Themes.CUSTOM, null));

        if (prevDay != null || prevNight != null) {
            dayChipIndex = findChipIndex(prevDay);
            nightChipIndex = findChipIndex(prevNight);
            ensureValidScheduleIndices();
        }
        lastTappedChip = -1;
        previousDayChip = -1;

        final LayoutInflater inflater = getLayoutInflater();
        for (int i = 0; i < chips.size(); i++) {
            final int position = i;
            final ThemeChip chip = chips.get(i);
            final View card = inflater.inflate(R.layout.theme_card, themeList, false);
            final ImageView image = card.findViewById(R.id.theme_image);
            final View addIcon = card.findViewById(R.id.theme_add_icon);
            image.setClipToOutline(true);

            if (chip.kind == ThemeChip.KIND_BUILTIN) {
                image.setImageResource(Themes.get(chip.themeIndex).thumbnail);
                addIcon.setVisibility(View.GONE);
            } else if (chip.kind == ThemeChip.KIND_PRESET) {
                image.setImageDrawable(gradientDrawable(chip.preset.colors));
                addIcon.setVisibility(View.GONE);
            } else {
                image.setImageDrawable(gradientDrawable(CustomTheme.colors(this)));
                addIcon.setVisibility(View.VISIBLE);
            }

            ((TextView) card.findViewById(R.id.theme_name)).setText(chip.displayName(this));
            card.setContentDescription(chip.contentDescription(this));
            card.setOnClickListener(v -> onChipClicked(position));

            chip.card = card;
            chip.image = image;
            chip.badge = card.findViewById(R.id.theme_badge);
            chip.badgeSun = card.findViewById(R.id.badge_sun);
            chip.badgeMoon = card.findViewById(R.id.badge_moon);
            themeList.addView(card);
        }
    }

    private int findChipIndex(ThemeChip target) {
        if (target == null) {
            return -1;
        }
        for (int i = 0; i < chips.size(); i++) {
            if (chips.get(i).sameIdentity(target)) {
                return i;
            }
        }
        return -1;
    }

    private void onPresetsChanged() {
        final ThemeChip prevDay = isValidScheduleIndex(dayChipIndex) ? chips.get(dayChipIndex) : null;
        final ThemeChip prevNight = isValidScheduleIndex(nightChipIndex) ? chips.get(nightChipIndex) : null;
        rebuildChips(prevDay, prevNight);
        final int target = findPresetOrNewChip(CustomTheme.presetName(this));
        selectChip(target, true);
        refreshScheduleUi();
        if (scheduleMode) {
            persistSchedule();
        }
    }

    private void onChipClicked(int index) {
        selectChip(index, true);
        if (!scheduleMode) {
            return;
        }
        final ThemeChip chip = chips.get(index);
        if (!chip.canSchedule()) {
            // "+" (New) must be saved as a named preset before it can be
            // assigned as Day or Night; just open the custom editor for it.
            lastTappedChip = -1;
            previousDayChip = -1;
            return;
        }
        assignTappedChip(index);
        refreshScheduleUi();
        persistSchedule();
    }

    /**
     * Cycles a tapped chip through Day -> Night -> Both while always keeping
     * strictly one Day and one Night chip assigned.
     *
     * Tapping an unassigned chip once makes it Day (remembering the previous
     * Day chip); tapping that same chip a second time switches it to Night and
     * restores the previous Day chip, so you can set Night with two quick taps
     * without losing your Day selection.
     */
    private void assignTappedChip(int index) {
        ensureValidScheduleIndices();
        final boolean isDay = index == dayChipIndex;
        final boolean isNight = index == nightChipIndex;

        if (!isDay && !isNight) {
            // 1st tap on an unassigned chip -> Day (remember previous Day).
            previousDayChip = dayChipIndex;
            lastTappedChip = index;
            dayChipIndex = index;
        } else if (isDay && !isNight) {
            // 2nd tap -> Night. If this was a consecutive tap after stealing
            // Day, restore the previous Day chip; otherwise swap Day & Night.
            if (index == lastTappedChip && isValidScheduleIndex(previousDayChip) && previousDayChip != index) {
                dayChipIndex = previousDayChip;
                nightChipIndex = index;
            } else {
                final int oldNight = nightChipIndex;
                nightChipIndex = index;
                dayChipIndex = isValidScheduleIndex(oldNight) ? oldNight : index;
            }
            lastTappedChip = index;
            previousDayChip = -1;
        } else if (isNight && !isDay) {
            // 3rd tap -> Both (Day & Night on the same theme).
            dayChipIndex = index;
            nightChipIndex = index;
            lastTappedChip = -1;
            previousDayChip = -1;
        } else {
            // Already Both -> keep it valid; user can tap any other chip to split.
            lastTappedChip = -1;
            previousDayChip = -1;
        }
    }

    private void selectChip(int index, boolean animate) {
        if (index < 0 || index >= chips.size()) {
            return;
        }
        selectedChip = index;
        final ThemeChip chip = chips.get(index);
        if (chip.kind == ThemeChip.KIND_PRESET) {
            CustomTheme.loadPreset(this, chip.preset.name);
        } else if (chip.kind == ThemeChip.KIND_NEW_CUSTOM) {
            if (!CustomTheme.presetName(this).isEmpty()) {
                CustomTheme.setPresetName(this, "");
            }
        }

        Prefs.setThemeIndex(this, chip.themeIndex);
        preview.setThemeIndex(chip.themeIndex);

        for (int i = 0; i < chips.size(); i++) {
            chips.get(i).card.setSelected(i == index);
        }

        final boolean custom = chip.kind != ThemeChip.KIND_BUILTIN;
        customTheme.setActive(custom, animate);
        if (custom) {
            customTheme.refresh();
        }
        customizeItem.setVisible(!custom);

        final View card = chip.card;
        themeScroll.post(() -> {
            final int x = card.getLeft() - (themeScroll.getWidth() - card.getWidth()) / 2;
            if (animate) {
                themeScroll.smoothScrollTo(x, 0);
            } else {
                themeScroll.scrollTo(x, 0);
            }
        });
    }

    private void toggleScheduleMode() {
        scheduleMode = !scheduleMode;
        lastTappedChip = -1;
        previousDayChip = -1;
        if (scheduleMode) {
            initRolesFromSavedSchedule();
            refreshScheduleUi();
            final float t = Schedule.state(this).night;
            schedulePreviewSeek.setProgress(Math.round(t * 100f));
            applySchedulePreviewBlend(t);
        } else {
            Schedule.setEnabled(this, false);
            refreshScheduleUi();
            selectChip(selectedChip, false);
        }
    }

    private void initRolesFromSavedSchedule() {
        dayChipIndex = -1;
        nightChipIndex = -1;
        final Schedule.Slot day = Schedule.day(this);
        final Schedule.Slot night = Schedule.night(this);
        for (int i = 0; i < chips.size(); i++) {
            final ThemeChip chip = chips.get(i);
            if (dayChipIndex < 0 && chip.matchesSlot(day)) {
                dayChipIndex = i;
            }
            if (nightChipIndex < 0 && chip.matchesSlot(night)) {
                nightChipIndex = i;
            }
        }
        ensureValidScheduleIndices();
    }

    private boolean isValidScheduleIndex(int index) {
        return index >= 0 && index < chips.size() && chips.get(index).canSchedule();
    }

    private void ensureValidScheduleIndices() {
        if (!isValidScheduleIndex(dayChipIndex)) {
            dayChipIndex = isValidScheduleIndex(selectedChip) ? selectedChip : firstSchedulableIndex(-1);
        }
        if (!isValidScheduleIndex(nightChipIndex)) {
            final int alt = firstSchedulableIndex(dayChipIndex);
            nightChipIndex = alt >= 0 ? alt : dayChipIndex;
        }
    }

    private int firstSchedulableIndex(int exclude) {
        for (int i = 0; i < chips.size(); i++) {
            if (i != exclude && chips.get(i).canSchedule()) {
                return i;
            }
        }
        return -1;
    }

    private void refreshScheduleUi() {
        final Drawable icon = scheduleItem.getIcon();
        if (icon != null) {
            icon.mutate().setTint(scheduleMode ? COLOR_SUN_ACTIVE : Color.WHITE);
        }
        for (int i = 0; i < chips.size(); i++) {
            final ThemeChip chip = chips.get(i);
            final boolean isDay = scheduleMode && i == dayChipIndex;
            final boolean isNight = scheduleMode && i == nightChipIndex;
            chip.badge.setVisibility((isDay || isNight) ? View.VISIBLE : View.GONE);
            chip.badgeSun.setVisibility(isDay ? View.VISIBLE : View.GONE);
            chip.badgeMoon.setVisibility(isNight ? View.VISIBLE : View.GONE);
        }
        scheduleBar.setVisibility(scheduleMode ? View.VISIBLE : View.GONE);
        if (scheduleMode) {
            refreshScheduleBar();
        }
    }

    private void refreshScheduleBar() {
        ensureValidScheduleIndices();
        scheduleDayName.setText(isValidScheduleIndex(dayChipIndex) ? chips.get(dayChipIndex).displayName(this) : "—");
        scheduleNightName.setText(isValidScheduleIndex(nightChipIndex) ? chips.get(nightChipIndex).displayName(this) : "—");
        final boolean valid = isValidScheduleIndex(dayChipIndex) && isValidScheduleIndex(nightChipIndex);
        schedulePreviewSeek.setEnabled(valid);
        schedulePreviewSeek.setAlpha(valid ? 1.0f : 0.4f);
    }

    private void jumpToScheduleChip(int index, int progress) {
        if (isValidScheduleIndex(index)) {
            selectChip(index, true);
        }
        schedulePreviewSeek.setProgress(progress);
        applySchedulePreviewBlend(progress / 100f);
    }

    private void applySchedulePreviewBlend(float t) {
        if (!isValidScheduleIndex(dayChipIndex) || !isValidScheduleIndex(nightChipIndex)) {
            return;
        }
        final Schedule.State blended = Schedule.blend(
                this,
                chips.get(dayChipIndex).toSlot(this),
                chips.get(nightChipIndex).toSlot(this),
                t);
        preview.setPreviewColors(blended.colors, blended.params);
    }

    private void persistSchedule() {
        if (!isValidScheduleIndex(dayChipIndex) || !isValidScheduleIndex(nightChipIndex)) {
            return;
        }
        Schedule.setDay(this, chips.get(dayChipIndex).toSlot(this));
        Schedule.setNight(this, chips.get(nightChipIndex).toSlot(this));
    }

    private void refreshCustomThumbnails() {
        final int[] colors = CustomTheme.colors(this);
        final String activePreset = CustomTheme.presetName(this);
        for (final ThemeChip chip : chips) {
            if (chip.kind == ThemeChip.KIND_NEW_CUSTOM) {
                chip.image.setImageDrawable(gradientDrawable(colors));
            } else if (chip.kind == ThemeChip.KIND_PRESET && chip.preset.name.equals(activePreset)) {
                chip.image.setImageDrawable(gradientDrawable(colors));
            }
        }
    }

    private static GradientDrawable gradientDrawable(int[] colors) {
        return new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{
                0xFF000000 | colors[CustomTheme.COLOR_BG1],
                0xFF000000 | colors[CustomTheme.COLOR_BG2],
        });
    }

    private void showCustomizeDialog() {
        final ThemeChip chip = chips.get(selectedChip);
        if (chip.kind != ThemeChip.KIND_BUILTIN) {
            return;
        }
        final Themes.Entry theme = Themes.get(chip.themeIndex);
        new AlertDialog.Builder(this)
                .setTitle(R.string.customize)
                .setMessage(getString(R.string.customize_message, theme.name))
                .setPositiveButton(R.string.customize_continue, (dialog, which) -> {
                    CustomTheme.setPresetName(this, "");
                    CustomTheme.set(this, CustomTheme.themeColors(theme.index), CustomTheme.themeParams(theme.index), true);
                    selectChip(chips.size() - 1, true);
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void setAsWallpaper() {
        final String serviceName;
        if (scheduleMode) {
            ensureValidScheduleIndices();
            final ThemeChip dayChip = chips.get(dayChipIndex);
            final ThemeChip nightChip = chips.get(nightChipIndex);
            if (dayChipIndex == nightChipIndex) {
                // Both day and night assigned to the same theme -> single theme mode.
                Schedule.setEnabled(this, false);
                if (dayChip.kind == ThemeChip.KIND_PRESET) {
                    CustomTheme.loadPreset(this, dayChip.preset.name);
                }
                serviceName = dayChip.serviceClass();
            } else {
                Schedule.setDay(this, dayChip.toSlot(this));
                Schedule.setNight(this, nightChip.toSlot(this));
                Schedule.setEnabled(this, true);
                serviceName = Themes.get(Themes.CUSTOM).service;
            }
        } else {
            Schedule.setEnabled(this, false);
            serviceName = chips.get(selectedChip).serviceClass();
        }

        final Intent intent = new Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER);
        intent.putExtra(WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT, new ComponentName(this, serviceName));
        try {
            startActivityForResult(intent, REQUEST_SET_WALLPAPER);
        } catch (ActivityNotFoundException ex) {
            Log.w(TAG, "no live wallpaper preview activity, opening the chooser: " + ex);
            try {
                startActivityForResult(new Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER), REQUEST_SET_WALLPAPER);
            } catch (ActivityNotFoundException ex1) {
                Log.e(TAG, "no live wallpaper chooser either: " + ex1);
                Toast.makeText(this, R.string.set_wallpaper_failed, Toast.LENGTH_LONG).show();
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_SET_WALLPAPER && resultCode == RESULT_OK) {
            Log.i(TAG, "wallpaper was set, closing");
            finish();
        }
    }
}
