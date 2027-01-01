// SPDX-FileCopyrightText: 2026 Patrick Gaskin
// SPDX-License-Identifier: AGPL-3.0-or-later
package net.pgaskin.windy;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.AlertDialog;
import android.app.TimePickerDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.format.DateFormat;
import android.util.AttributeSet;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;

public class CustomThemeView extends LinearLayout {
    private static final long SLIDE_DURATION = 150;

    private static final long TRANSITION_DURATION = 250; // when switching day/night tabs
    private static final long TRANSITION_INTERVAL = 16; // ~1 frame

    private final ColorSwatchView[] swatches = new ColorSwatchView[CustomTheme.COLOR_COUNT];
    private final Runnable customThemeListener = this::refreshColors;

    private Spinner presetSpinner;
    private View presetDelete;
    private View presetCode;

    private View variantBar;
    private View variantDay;
    private View variantNight;
    private TextView variantDayLabel;
    private TextView variantNightLabel;
    private TextView variantDayTime;
    private TextView variantNightTime;
    private View variantMore;
    private View dayNightButton;

    private SeekBar previewSlider;
    private Runnable onDayNightChanged;

    // note: not a ValueAnimator since we don't want the system animation scale to.apply here
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable transitionStep = this::stepTransition;
    private boolean transitioning;
    private long transitionStart;
    private float transitionFrom, transitionTo;
    private int variant = CustomTheme.VARIANT_DAY;

    private boolean active; // not the visibility, which lags the slide out
    private boolean paused; // app backgrounded
    private ValueAnimator slide;

    public CustomThemeView(Context context, AttributeSet attrs) {
        super(context, attrs);
        setOrientation(VERTICAL);
        inflate(context, R.layout.custom_theme, this); // so the children are always ours

        presetSpinner = findViewById(R.id.preset_spinner);
        presetDelete = findViewById(R.id.preset_delete);

        variantBar = findViewById(R.id.variant_bar);
        variantDay = findViewById(R.id.variant_day);
        variantNight = findViewById(R.id.variant_night);
        variantDayLabel = findViewById(R.id.variant_day_label);
        variantNightLabel = findViewById(R.id.variant_night_label);
        variantDayTime = findViewById(R.id.variant_day_time);
        variantNightTime = findViewById(R.id.variant_night_time);
        variantMore = findViewById(R.id.variant_more);

        variantDay.setOnClickListener(v -> selectVariant(CustomTheme.VARIANT_DAY, true));
        variantNight.setOnClickListener(v -> selectVariant(CustomTheme.VARIANT_NIGHT, true));
        variantMore.setOnClickListener(v -> showDayNightMenu());
        findViewById(R.id.custom_advanced).setOnClickListener(v -> showAdvancedDialog());

        final LinearLayout swatchList = findViewById(R.id.swatch_list);
        final LayoutInflater inflater = LayoutInflater.from(context);
        for (int i = 0; i < CustomTheme.COLOR_COUNT; i++) {
            final int color = i;
            final View item = inflater.inflate(R.layout.custom_swatch, swatchList, false);
            final String label = getContext().getString(CustomTheme.COLORS[color].label);
            swatches[color] = item.findViewById(R.id.swatch_color);
            ((TextView) item.findViewById(R.id.swatch_label)).setText(label);
            item.setContentDescription(label);
            item.setOnClickListener(v -> pickColor(color, label));
            swatchList.addView(item);
        }

        // pushes the action buttons to the far edge whenever the row fits without scrolling
        swatchList.addView(new View(context), new LinearLayout.LayoutParams(0, 0, 1.0f));

        final View generate = inflater.inflate(R.layout.custom_generate, swatchList, false);
        generate.setOnClickListener(v -> showGenerateDialog());
        swatchList.addView(generate);

        dayNightButton = inflater.inflate(R.layout.custom_daynight, swatchList, false);
        dayNightButton.setOnClickListener(v -> showDayNightDialog(true));
        swatchList.addView(dayNightButton);

        presetSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                final Object item = parent.getItemAtPosition(position);
                final String name = item == null ? "" : item.toString();
                // ignore the placeholder and the selection we just applied
                // (setSelection notifies again when the spinner is laid out)
                if (!name.isEmpty() && !name.equals(CustomTheme.presetName(getContext()))
                        && CustomTheme.preset(getContext(), name) != null) {
                    stopTransition();
                    CustomTheme.loadPreset(getContext(), name);
                    refresh();
                }
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });

        findViewById(R.id.preset_save).setOnClickListener(v -> showSavePresetDialog());
        presetDelete.setOnClickListener(v -> showDeletePresetDialog());

        presetCode = findViewById(R.id.preset_code);
        presetCode.setOnClickListener(v -> showCodeDialog());
    }

    public void bindPreview(SeekBar slider, View dayButton, View nightButton, Runnable onDayNightChanged) {
        this.previewSlider = slider;
        this.onDayNightChanged = onDayNightChanged;

        dayButton.setOnClickListener(v -> selectVariant(CustomTheme.VARIANT_DAY, true));
        nightButton.setOnClickListener(v -> selectVariant(CustomTheme.VARIANT_NIGHT, true));
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!fromUser || !DayNight.enabled(getContext())) {
                    return;
                }
                transitioning = false;
                handler.removeCallbacks(transitionStep);
                CustomTheme.setBlendOverride(progress / (float) seekBar.getMax());
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
                transitioning = false;
                handler.removeCallbacks(transitionStep);
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                // hold intermediate midpoints so the user can inspect them,
                // dropping the override only if they landed back on the pinned variant
                final float blend = seekBar.getProgress() / (float) seekBar.getMax();
                final float pinned = variant == CustomTheme.VARIANT_NIGHT ? 1.0f : 0.0f;
                if (Math.abs(blend - pinned) < 0.001f && CustomTheme.blendOverridden()) {
                    CustomTheme.setBlendOverride(Float.NaN);
                }
            }
        });
        syncPreviewSlider(variant == CustomTheme.VARIANT_NIGHT ? 1.0f : 0.0f);
    }

    private void showDayNightDialog(boolean enabling) {
        final Context context = getContext();
        final View container = LayoutInflater.from(context).inflate(R.layout.dialog_daynight, null);

        final Spinner mode = container.findViewById(R.id.daynight_mode);
        final View times = container.findViewById(R.id.daynight_times);
        final View dayCard = container.findViewById(R.id.daynight_day_card);
        final View nightCard = container.findViewById(R.id.daynight_night_card);
        final TextView dayTime = container.findViewById(R.id.daynight_day_time);
        final TextView nightTime = container.findViewById(R.id.daynight_night_time);
        final Spinner transition = container.findViewById(R.id.daynight_transition);
        final TextView status = container.findViewById(R.id.daynight_status);

        final int[] transitions = context.getResources().getIntArray(R.array.day_night_transition_values);
        final int[] picked = {DayNight.dayMinute(context), DayNight.nightMinute(context)};

        mode.setAdapter(spinnerAdapter(context, R.array.day_night_mode_entries));
        transition.setAdapter(spinnerAdapter(context, R.array.day_night_transition_entries));
        mode.setSelection(DayNight.mode(context));
        transition.setSelection(nearest(transitions, DayNight.transition(context)));

        final Runnable refreshDialog = () -> {
            final int selected = mode.getSelectedItemPosition();
            final boolean noLocation = selected == DayNight.MODE_SUN && !DayNight.hasLocation(context);
            times.setVisibility(selected == DayNight.MODE_CUSTOM || noLocation ? View.VISIBLE : View.GONE);
            dayTime.setText(formatMinute(context, picked[0]));
            nightTime.setText(formatMinute(context, picked[1]));
            if (selected == DayNight.MODE_SUN) {
                status.setVisibility(View.VISIBLE);
                status.setText(noLocation
                        ? context.getString(R.string.day_night_no_location)
                        : sunSummary(context, DayNight.switchTimes(context, System.currentTimeMillis(),
                                selected, picked[0], picked[1])));
            } else {
                status.setVisibility(View.GONE);
            }
        };

        mode.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                refreshDialog.run();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        dayCard.setOnClickListener(v -> pickTime(context, picked, 0, refreshDialog));
        nightCard.setOnClickListener(v -> pickTime(context, picked, 1, refreshDialog));
        refreshDialog.run();

        new AlertDialog.Builder(context)
                .setTitle(enabling ? R.string.day_night_enable_title : R.string.day_night_schedule_title)
                .setView(container)
                .setPositiveButton(enabling ? R.string.enable : R.string.save, (d, which) -> {
                    DayNight.save(context, true, mode.getSelectedItemPosition(),
                            picked[0], picked[1], transitions[transition.getSelectedItemPosition()]);
                    onScheduleSaved();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        CustomTheme.addListener(customThemeListener); // the colors also change from the dialogs
        refreshCurrent();
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        CustomTheme.removeListener(customThemeListener);
        stopTransition();
        CustomTheme.setEditVariant(CustomTheme.VARIANT_AUTO); // stop pinning the preview
    }

    public void setActive(boolean active, boolean animate) {
        setActive(active, animate, CustomTheme.VARIANT_AUTO);
    }

    public void setActive(boolean active, boolean animate, int initialVariant) {
        final boolean changed = this.active != active;
        if (!active) {
            stopTransition();
        }
        if (active && initialVariant >= 0 && initialVariant < CustomTheme.VARIANT_COUNT) {
            variant = initialVariant;
        } else if (changed && active) {
            // start on whichever variant is showing at the moment
            variant = CustomTheme.currentVariant(getContext());
        }
        this.active = active;
        applyEditVariant();
        if (active) {
            refresh();
            syncPreviewSlider(variant() == CustomTheme.VARIANT_NIGHT ? 1.0f : 0.0f);
        }
        if (!changed) {
            return;
        }
        if (slide != null) {
            slide.cancel(); // leaves it at whatever height it got to
            slide = null;
        }
        if (!animate) {
            setVisibility(active ? VISIBLE : GONE);
            setFixedHeight(ViewGroup.LayoutParams.WRAP_CONTENT);
            return;
        }
        setVisibility(VISIBLE); // it can only have a height while it's shown
        slide = ValueAnimator.ofInt(getHeight(), active ? expandedHeight() : 0);
        slide.setDuration(SLIDE_DURATION);
        slide.setInterpolator(new DecelerateInterpolator());
        slide.addUpdateListener(a -> setFixedHeight((int) a.getAnimatedValue()));
        slide.addListener(new AnimatorListenerAdapter() {
            private boolean cancelled;

            @Override
            public void onAnimationCancel(Animator a) {
                cancelled = true;
            }

            @Override
            public void onAnimationEnd(Animator a) {
                if (cancelled) {
                    return;
                }
                slide = null;
                if (!CustomThemeView.this.active) {
                    setVisibility(GONE);
                }
                setFixedHeight(ViewGroup.LayoutParams.WRAP_CONTENT);
            }
        });
        slide.start();
    }

    private int expandedHeight() {
        final View parent = (View) getParent();
        final int width = parent.getWidth() - parent.getPaddingLeft() - parent.getPaddingRight();
        measure(MeasureSpec.makeMeasureSpec(Math.max(width, 0), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        return getMeasuredHeight();
    }

    private void setFixedHeight(int height) {
        final ViewGroup.LayoutParams params = getLayoutParams();
        if (params.height != height) {
            params.height = height;
            setLayoutParams(params); // requests a layout, which moves the button
        }
    }

    public void refresh() {
        refreshCurrent();
        refreshPresets();
    }

    private int variant() {
        return DayNight.enabled(getContext()) ? variant : CustomTheme.VARIANT_DAY;
    }

    /**
     * Releases the override while the app is in the background, so the live
     * wallpaper goes back to following the schedule.
     */
    public void setPaused(boolean paused) {
        this.paused = paused;
        if (paused) {
            stopTransition();
        }
        applyEditVariant();
        if (!paused && active) {
            refreshCurrent(); // the schedule will have moved on
            syncPreviewSlider(variant() == CustomTheme.VARIANT_NIGHT ? 1.0f : 0.0f);
        }
    }

    /**
     * Pins the previews to the variant being edited while the panel is open and
     * in front of the user, so you see what you're changing rather than the
     * current time of day.
     */
    private void applyEditVariant() {
        CustomTheme.setEditVariant(active && !paused && DayNight.enabled(getContext())
                ? variant : CustomTheme.VARIANT_AUTO);
    }

    private void selectVariant(int next, boolean animate) {
        if (!DayNight.enabled(getContext())) {
            variant = CustomTheme.VARIANT_DAY;
            applyEditVariant();
            stopTransition();
            refreshCurrent();
            return;
        }
        final float to = next == CustomTheme.VARIANT_NIGHT ? 1.0f : 0.0f;
        final float from = CustomTheme.blendOverridden()
                ? CustomTheme.blend(getContext())
                : (variant == CustomTheme.VARIANT_NIGHT ? 1.0f : 0.0f);

        if (!animate || Math.abs(to - from) < 0.001f) {
            variant = next;
            applyEditVariant(); // set the target before dropping the override
            stopTransition();
            refreshCurrent();
            syncPreviewSlider(to);
            return;
        }

        CustomTheme.setBlendOverride(from);
        variant = next;
        applyEditVariant();
        refreshCurrent();

        transitionFrom = from;
        transitionTo = to;
        transitionStart = SystemClock.uptimeMillis();
        transitioning = true;
        handler.removeCallbacks(transitionStep);
        handler.postDelayed(transitionStep, TRANSITION_INTERVAL);
    }

    private void stepTransition() {
        if (!transitioning) {
            return;
        }
        final long elapsed = SystemClock.uptimeMillis() - transitionStart;
        if (elapsed >= TRANSITION_DURATION) {
            stopTransition();
            syncPreviewSlider(transitionTo);
            return;
        }
        final float t = elapsed / (float) TRANSITION_DURATION;
        final float eased = t * t * (3.0f - 2.0f * t); // smoothstep
        final float blend = transitionFrom + (transitionTo - transitionFrom) * eased;
        CustomTheme.setBlendOverride(blend);
        syncPreviewSlider(blend);
        handler.postDelayed(transitionStep, TRANSITION_INTERVAL);
    }

    private void stopTransition() {
        transitioning = false;
        handler.removeCallbacks(transitionStep);
        if (CustomTheme.blendOverridden()) {
            CustomTheme.setBlendOverride(Float.NaN);
        }
        syncPreviewSlider(variant() == CustomTheme.VARIANT_NIGHT ? 1.0f : 0.0f);
    }

    private void syncPreviewSlider(float blend) {
        if (previewSlider == null) {
            return;
        }
        final int progress = Math.round(Math.max(0.0f, Math.min(1.0f, blend)) * previewSlider.getMax());
        if (previewSlider.getProgress() != progress) {
            previewSlider.setProgress(progress);
        }
    }

    private void showDayNightMenu() {
        final PopupMenu menu = new PopupMenu(getContext(), variantMore);
        menu.inflate(R.menu.daynight);
        menu.getMenu().findItem(R.id.action_daynight_copy).setTitle(
                variant() == CustomTheme.VARIANT_DAY
                        ? R.string.day_night_copy_night_to_day
                        : R.string.day_night_copy_day_to_night);
        menu.setOnMenuItemClickListener(item -> {
            final int id = item.getItemId();
            if (id == R.id.action_daynight_schedule) {
                showDayNightDialog(false);
                return true;
            }
            if (id == R.id.action_daynight_copy) {
                stopTransition();
                final int to = variant();
                final int from = to == CustomTheme.VARIANT_DAY ? CustomTheme.VARIANT_NIGHT : CustomTheme.VARIANT_DAY;
                CustomTheme.copyVariant(getContext(), from, to);
                updatePresetSelection();
                return true;
            }
            if (id == R.id.action_daynight_swap) {
                stopTransition();
                CustomTheme.swapVariants(getContext());
                updatePresetSelection();
                return true;
            }
            if (id == R.id.action_daynight_disable) {
                DayNight.setEnabled(getContext(), false);
                onScheduleSaved();
                return true;
            }
            return false;
        });
        menu.show();
    }

    private void refreshCurrent() {
        refreshDayNight();
        refreshColors();
    }

    private void refreshColors() {
        final int[] colors = CustomTheme.colors(getContext(), variant());
        for (int i = 0; i < swatches.length; i++) {
            swatches[i].setColor(colors[i]);
        }
    }

    private void refreshDayNight() {
        final boolean enabled = DayNight.enabled(getContext());
        variantBar.setVisibility(enabled ? VISIBLE : GONE);
        dayNightButton.setVisibility(enabled ? GONE : VISIBLE);
        if (!enabled) {
            return;
        }
        final boolean isDay = variant() == CustomTheme.VARIANT_DAY;
        markVariant(variantDay, variantDayLabel, isDay);
        markVariant(variantNight, variantNightLabel, !isDay);

        final long[] times = DayNight.switchTimes(getContext(), System.currentTimeMillis());
        if (times != null) {
            final java.text.DateFormat format = DateFormat.getTimeFormat(getContext());
            variantDayTime.setText(format.format(new Date(times[0])));
            variantNightTime.setText(format.format(new Date(times[1])));
            variantDayTime.setVisibility(VISIBLE);
            variantNightTime.setVisibility(VISIBLE);
        } else {
            variantDayTime.setVisibility(GONE);
            variantNightTime.setVisibility(GONE);
        }
    }

    private static void markVariant(View tab, TextView label, boolean selected) {
        tab.setSelected(selected);
        label.setTypeface(null, selected ? Typeface.BOLD : Typeface.NORMAL);
    }

    private void refreshPresets() {
        final List<CustomTheme.Preset> presets = CustomTheme.presets(getContext());
        final String selected = CustomTheme.presetName(getContext());
        final List<String> items = new ArrayList<>();
        if (selected.isEmpty()) {
            items.add(getContext().getString(presets.isEmpty() ? R.string.preset_none : R.string.preset_unsaved));
        }
        for (final CustomTheme.Preset preset : presets) {
            items.add(preset.name);
        }

        final ArrayAdapter<String> adapter = new ArrayAdapter<>(getContext(), android.R.layout.simple_spinner_item, items);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        presetSpinner.setAdapter(adapter);
        presetSpinner.setSelection(Math.max(items.indexOf(selected), 0));
        presetDelete.setEnabled(!selected.isEmpty());
        presetCode.setVisibility(Prefs.developerMode(getContext()) ? VISIBLE : GONE);
    }

    private void updatePresetSelection() {
        final String name = CustomTheme.presetName(getContext());
        if (!name.isEmpty()) {
            final CustomTheme.Preset preset = CustomTheme.preset(getContext(), name);
            if (preset == null || !preset.matches(getContext())) {
                CustomTheme.setPresetName(getContext(), "");
            }
        }
        refreshPresets();
    }

    private void pickColor(int color, String label) {
        stopTransition(); // snap back from any scrubbed midpoint so the preview matches the picker
        final int variant = variant();
        final int initial = CustomTheme.color(getContext(), variant, color);
        ColorPickerDialog.show(getContext(), label, initial, CustomTheme.COLORS[color].hasAlpha,
                picked -> CustomTheme.setColor(getContext(), variant, color, picked, false), // live preview
                picked -> {
                    CustomTheme.setColor(getContext(), variant, color, picked, true);
                    updatePresetSelection();
                });
    }

    private void showAdvancedDialog() {
        final float[] initial = CustomTheme.params(getContext());
        final SeekBar[] sliders = new SeekBar[CustomTheme.PARAM_COUNT];
        final TextView[] values = new TextView[CustomTheme.PARAM_COUNT];

        final LayoutInflater inflater = LayoutInflater.from(getContext());
        final LinearLayout container = (LinearLayout) inflater.inflate(R.layout.dialog_advanced, null);

        final View title = inflater.inflate(R.layout.dialog_advanced_title, null);
        title.findViewById(R.id.param_restart).setOnClickListener(v -> WindyWallpaperRenderer.restartAll());

        for (int i = 0; i < CustomTheme.PARAM_COUNT; i++) {
            final int param = i;
            final View row = inflater.inflate(R.layout.custom_param, container, false);
            final CustomTheme.ParamSpec spec = CustomTheme.PARAMS[param];
            ((TextView) row.findViewById(R.id.param_label)).setText(spec.label);
            values[param] = row.findViewById(R.id.param_value);
            sliders[param] = row.findViewById(R.id.param_slider);
            sliders[param].setMax(spec.steps);
            sliders[param].setProgress(spec.progress(initial[param]));
            values[param].setText(spec.text(initial[param]));
            sliders[param].setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override
                public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                    final float value = spec.value(progress);
                    values[param].setText(spec.text(value));
                    if (fromUser) {
                        CustomTheme.setParam(getContext(), param, value, false); // live preview
                    }
                }

                @Override
                public void onStartTrackingTouch(SeekBar seekBar) {
                }

                @Override
                public void onStopTrackingTouch(SeekBar seekBar) {
                }
            });
            container.addView(row);
        }

        final boolean[] accepted = {false};
        final AlertDialog dialog = new AlertDialog.Builder(getContext())
                .setCustomTitle(title)
                .setView(container)
                .setPositiveButton(R.string.save, (d, which) -> {
                    accepted[0] = true;
                    CustomTheme.persist(getContext());
                    updatePresetSelection();
                })
                .setNeutralButton(R.string.reset, null) // set below so it doesn't dismiss it
                .setNegativeButton(android.R.string.cancel, null)
                .setOnDismissListener(d -> {
                    if (!accepted[0]) {
                        CustomTheme.setParams(getContext(), initial, false); // undo the live preview
                    }
                })
                .create();

        final Window window = dialog.getWindow();
        if (window != null) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND); // don't dim the wallpaper being previewed
        }
        dialog.show();
        dialog.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener(v -> {
            final float[] defaults = CustomTheme.themeParams(Themes.CUSTOM);
            CustomTheme.setParams(getContext(), defaults, false);
            for (int i = 0; i < CustomTheme.PARAM_COUNT; i++) {
                sliders[i].setProgress(CustomTheme.PARAMS[i].progress(defaults[i]));
            }
        });
    }

    private void showGenerateDialog() {
        stopTransition();
        final int variant = variant();
        final int[] initial = CustomTheme.colors(getContext(), variant);

        final LayoutInflater inflater = LayoutInflater.from(getContext());
        final View container = inflater.inflate(R.layout.dialog_generate, null);
        final ColorPickerView picker = container.findViewById(R.id.generate_color);
        final Spinner style = container.findViewById(R.id.generate_style);

        final ArrayAdapter<String> styles = new ArrayAdapter<>(
                getContext(), android.R.layout.simple_spinner_item, Styles.ALL);
        styles.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        style.setAdapter(styles);

        picker.setAlphaEnabled(false);
        picker.setColor(WindyWallpaperNative.customTint(initial)); // the current colors' own tint

        final Runnable generate = () -> {
            final int[] colors = WindyWallpaperNative.generateColors(picker.getColor(), style.getSelectedItemPosition());
            if (colors != null) {
                CustomTheme.setColors(getContext(), variant, colors, false); // live preview
            }
        };
        picker.setOnColorChangedListener(color -> generate.run());
        style.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                generate.run(); // also runs when the spinner is first added, showing the theme
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });

        final boolean[] accepted = {false};
        final AlertDialog dialog = new AlertDialog.Builder(getContext())
                .setTitle(R.string.generate_title)
                .setView(container)
                .setPositiveButton(R.string.save, (d, which) -> {
                    accepted[0] = true;
                    CustomTheme.persist(getContext());
                    updatePresetSelection();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .setOnDismissListener(d -> {
                    if (!accepted[0]) {
                        CustomTheme.setColors(getContext(), variant, initial, false); // undo the live preview
                    }
                })
                .create();

        final Window window = dialog.getWindow();
        if (window != null) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND); // don't dim the wallpaper being previewed
        }
        dialog.show();
    }

    private void onScheduleSaved() {
        stopTransition();
        if (DayNight.enabled(getContext())) {
            CustomTheme.seedNight(getContext()); // stop mirroring the day colors
        } else {
            variant = CustomTheme.VARIANT_DAY;
        }
        applyEditVariant();
        CustomTheme.scheduleChanged();
        refresh();
        if (onDayNightChanged != null) {
            onDayNightChanged.run();
        }
    }

    private void showCodeDialog() {
        final String code = CustomTheme.toRustCode(getContext());

        final int padding = Math.round(20 * getResources().getDisplayMetrics().density);
        final TextView text = new TextView(getContext());
        text.setText(code);
        text.setTypeface(Typeface.MONOSPACE);
        text.setTextIsSelectable(true);
        text.setHorizontallyScrolling(true);
        text.setPadding(padding, padding / 2, padding, 0);

        final HorizontalScrollView scroll = new HorizontalScrollView(getContext());
        scroll.addView(text);

        new AlertDialog.Builder(getContext())
                .setTitle(R.string.code)
                .setView(scroll)
                .setPositiveButton(R.string.copy, (dialog, which) -> {
                    final ClipboardManager clipboard = getContext().getSystemService(ClipboardManager.class);
                    clipboard.setPrimaryClip(ClipData.newPlainText(getContext().getString(R.string.code), code));
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                        Toast.makeText(getContext(), R.string.copied, Toast.LENGTH_SHORT).show(); // it's shown by the system after this
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void showSavePresetDialog() {
        final EditText input = new EditText(getContext());
        input.setSingleLine();
        input.setHint(R.string.preset_name);
        final String current = CustomTheme.presetName(getContext());
        input.setText(current.isEmpty()
                ? getContext().getString(R.string.preset_default_name, CustomTheme.presets(getContext()).size() + 1)
                : current);
        input.selectAll();

        final int padding = Math.round(20 * getResources().getDisplayMetrics().density);
        final LinearLayout container = new LinearLayout(getContext());
        container.setPadding(padding, padding / 2, padding, 0);
        container.addView(input, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        new AlertDialog.Builder(getContext())
                .setTitle(R.string.save_preset_title)
                .setView(container)
                .setPositiveButton(R.string.save, (dialog, which) -> {
                    final String name = CustomTheme.normalizeName(input.getText().toString());
                    if (!name.isEmpty()) {
                        CustomTheme.savePreset(getContext(), name);
                        refreshPresets();
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void showDeletePresetDialog() {
        final String name = CustomTheme.presetName(getContext());
        if (name.isEmpty()) {
            return;
        }
        new AlertDialog.Builder(getContext())
                .setTitle(R.string.delete_preset)
                .setMessage(getContext().getString(R.string.delete_preset_message, name))
                .setPositiveButton(R.string.delete, (dialog, which) -> {
                    CustomTheme.deletePreset(getContext(), name);
                    refreshPresets();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private static String sunSummary(Context context, long[] times) {
        if (times == null) {
            return context.getString(R.string.day_night_status_polar);
        }
        final java.text.DateFormat format = DateFormat.getTimeFormat(context);
        return context.getString(R.string.day_night_status_sun,
                format.format(new Date(times[0])), format.format(new Date(times[1])));
    }

    private static ArrayAdapter<String> spinnerAdapter(Context context, int entries) {
        final ArrayAdapter<String> adapter = new ArrayAdapter<>(context,
                android.R.layout.simple_spinner_item, context.getResources().getStringArray(entries));
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        return adapter;
    }

    private static void pickTime(Context context, int[] picked, int index, Runnable after) {
        new TimePickerDialog(context, (view, hour, minute) -> {
            picked[index] = hour * 60 + minute;
            after.run();
        }, picked[index] / 60, picked[index] % 60, DateFormat.is24HourFormat(context)).show();
    }

    private static String formatMinute(Context context, int minute) {
        final Calendar cal = Calendar.getInstance();
        cal.set(Calendar.HOUR_OF_DAY, minute / 60);
        cal.set(Calendar.MINUTE, minute % 60);
        cal.set(Calendar.SECOND, 0);
        return DateFormat.getTimeFormat(context).format(cal.getTime());
    }

    private static int nearest(int[] values, int value) {
        int best = 0;
        for (int i = 1; i < values.length; i++) {
            if (Math.abs(values[i] - value) < Math.abs(values[best] - value)) {
                best = i;
            }
        }
        return best;
    }
}
