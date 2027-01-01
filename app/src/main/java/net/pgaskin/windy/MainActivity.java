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
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Insets;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.Toolbar;

public class MainActivity extends Activity {
    private static final String TAG = "MainActivity";

    private static final int REQUEST_SET_WALLPAPER = 1;

    private WindyWallpaperView preview;
    private View floatingControls;
    private View setWallpaperButton;
    private View dayNightPreview;
    private HorizontalScrollView themeScroll;
    private LinearLayout themeList;
    private int themeIndex;

    private MenuItem customizeItem;
    private CustomThemeView customTheme;
    private ImageView customCardImage;
    private final Runnable customThemeListener = this::refreshCustomCard;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.main_activity);

        preview = findViewById(R.id.preview);
        floatingControls = findViewById(R.id.floating_controls);
        setWallpaperButton = findViewById(R.id.set_wallpaper);
        dayNightPreview = findViewById(R.id.daynight_preview);
        themeScroll = findViewById(R.id.theme_scroll);
        themeList = findViewById(R.id.theme_list);
        customTheme = findViewById(R.id.custom_theme);

        final Toolbar toolbar = findViewById(R.id.toolbar);
        toolbar.inflateMenu(R.menu.main);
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
            return false;
        });

        setWallpaperButton.setOnClickListener(v -> setAsWallpaper());
        customTheme.bindPreview(
                findViewById(R.id.preview_slider),
                findViewById(R.id.preview_day),
                findViewById(R.id.preview_night),
                this::refreshDayNightUi);

        applyInsets(toolbar);
        applySystemBarAppearance();

        themeIndex = initialThemeIndex();
        buildThemeCards();
        selectTheme(themeIndex, false);
    }

    @Override
    protected void onStart() {
        super.onStart();
        CustomTheme.addListener(customThemeListener);
        refreshCustomCard();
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
        customTheme.setPaused(false);
        refreshDayNightUi();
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
        customTheme.setPaused(true);
    }

    private void applyInsets(Toolbar toolbar) {
        // preview is edge-to-edge, toolbars are inset
        findViewById(R.id.root).setOnApplyWindowInsetsListener((v, insets) -> {
            final Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            toolbar.setPadding(bars.left, bars.top, bars.right, 0);
            floatingControls.setPadding(bars.left, 0, bars.right, 0);
            customTheme.setPadding(bars.left, customTheme.getPaddingTop(), bars.right, 0);
            themeScroll.setPadding(bars.left, themeScroll.getPaddingTop(), bars.right, bars.bottom);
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

    private void buildThemeCards() {
        final LayoutInflater inflater = getLayoutInflater();
        for (Themes.Entry theme : Themes.ALL) {
            final View card = inflater.inflate(R.layout.theme_card, themeList, false);
            final ImageView image = card.findViewById(R.id.theme_image);
            image.setImageResource(theme.thumbnail);
            image.setClipToOutline(true);
            if (theme.index == Themes.CUSTOM) {
                customCardImage = image; // shows the picked colors instead
            }
            ((TextView) card.findViewById(R.id.theme_name)).setText(theme.name);
            card.setContentDescription(theme.label);
            card.setOnClickListener(v -> selectTheme(theme.index, true));
            themeList.addView(card);
        }
    }

    private void selectTheme(int index, boolean animate) {
        selectTheme(index, animate, CustomTheme.VARIANT_AUTO);
    }

    private void selectTheme(int index, boolean animate, int customVariant) {
        themeIndex = index;
        Prefs.setThemeIndex(this, index);
        preview.setThemeIndex(index);
        for (int i = 0; i < themeList.getChildCount(); i++) {
            themeList.getChildAt(i).setSelected(i == index);
        }
        final boolean custom = index == Themes.CUSTOM;
        customTheme.setActive(custom, animate, customVariant);
        customizeItem.setVisible(!custom); // it copies the shown theme into the custom one
        refreshDayNightUi();
        final View card = themeList.getChildAt(index);
        themeScroll.post(() -> {
            final int x = card.getLeft() - (themeScroll.getWidth() - card.getWidth()) / 2;
            if (animate) {
                themeScroll.smoothScrollTo(x, 0);
            } else {
                themeScroll.scrollTo(x, 0);
            }
        });
    }

    private void refreshDayNightUi() {
        final boolean custom = themeIndex == Themes.CUSTOM;
        final boolean dayNight = DayNight.enabled(this);
        dayNightPreview.setVisibility(custom && dayNight ? View.VISIBLE : View.GONE);

        final ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) setWallpaperButton.getLayoutParams();
        final int marginBottom = Math.round((custom && dayNight ? 12 : 24) * getResources().getDisplayMetrics().density);
        if (lp.bottomMargin != marginBottom) {
            lp.bottomMargin = marginBottom;
            setWallpaperButton.setLayoutParams(lp);
        }
    }

    private void refreshCustomCard() {
        if (customCardImage == null) {
            return;
        }
        if (DayNight.enabled(this)) {
            final int[] day = CustomTheme.colors(this, CustomTheme.VARIANT_DAY);
            final int[] night = CustomTheme.colors(this, CustomTheme.VARIANT_NIGHT);
            customCardImage.setImageDrawable(new SplitGradientDrawable(
                    0xFF000000 | day[CustomTheme.COLOR_BG1],
                    0xFF000000 | day[CustomTheme.COLOR_BG2],
                    0xFF000000 | night[CustomTheme.COLOR_BG1],
                    0xFF000000 | night[CustomTheme.COLOR_BG2],
                    getResources().getDisplayMetrics().density));
        } else {
            final int[] colors = CustomTheme.colors(this, CustomTheme.VARIANT_DAY);
            customCardImage.setImageDrawable(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{
                    0xFF000000 | colors[CustomTheme.COLOR_BG1],
                    0xFF000000 | colors[CustomTheme.COLOR_BG2],
            }));
        }
    }

    private void showCustomizeDialog() {
        final Themes.Entry theme = Themes.get(themeIndex);
        if (!DayNight.enabled(this)) {
            new AlertDialog.Builder(this)
                    .setTitle(R.string.customize)
                    .setMessage(getString(R.string.customize_message, theme.name))
                    .setPositiveButton(R.string.customize_continue, (dialog, which) -> {
                        CustomTheme.setPresetName(this, "");
                        CustomTheme.setAllVariants(this, CustomTheme.themeColors(theme.index), CustomTheme.themeParams(theme.index), true);
                        selectTheme(Themes.CUSTOM, true);
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
            return;
        }
        final CharSequence[] choices = {
                getString(R.string.customize_day),
                getString(R.string.customize_night),
                getString(R.string.customize_both),
        };
        new AlertDialog.Builder(this)
                .setTitle(getString(R.string.customize_variant_message, theme.name))
                .setItems(choices, (dialog, which) -> {
                    final int[] colors = CustomTheme.themeColors(theme.index);
                    CustomTheme.setPresetName(this, "");
                    if (which == 0) {
                        CustomTheme.setColors(this, CustomTheme.VARIANT_DAY, colors, true);
                        selectTheme(Themes.CUSTOM, true, CustomTheme.VARIANT_DAY);
                    } else if (which == 1) {
                        CustomTheme.setColors(this, CustomTheme.VARIANT_NIGHT, colors, true);
                        selectTheme(Themes.CUSTOM, true, CustomTheme.VARIANT_NIGHT);
                    } else {
                        CustomTheme.setAllVariants(this, colors, CustomTheme.themeParams(theme.index), true);
                        selectTheme(Themes.CUSTOM, true);
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void setAsWallpaper() {
        final Themes.Entry theme = Themes.get(themeIndex);
        final Intent intent = new Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER);
        intent.putExtra(WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT, new ComponentName(this, theme.service));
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

    /** Diagonal split gradient thumbnail for custom themes with day/night enabled. */
    private static final class SplitGradientDrawable extends Drawable {
        private final int dayTop, dayBottom;
        private final int nightTop, nightBottom;
        private final Paint dayPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint nightPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dividerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path nightClip = new Path();

        SplitGradientDrawable(int dayTop, int dayBottom, int nightTop, int nightBottom, float density) {
            this.dayTop = dayTop;
            this.dayBottom = dayBottom;
            this.nightTop = nightTop;
            this.nightBottom = nightBottom;
            dividerPaint.setColor(0x73FFFFFF);
            dividerPaint.setStrokeWidth(density);
        }

        @Override
        protected void onBoundsChange(Rect bounds) {
            super.onBoundsChange(bounds);
            dayPaint.setShader(new LinearGradient(
                    0, bounds.top, 0, bounds.bottom, dayTop, dayBottom, Shader.TileMode.CLAMP));
            nightPaint.setShader(new LinearGradient(
                    0, bounds.top, 0, bounds.bottom, nightTop, nightBottom, Shader.TileMode.CLAMP));
            nightClip.reset();
            nightClip.moveTo(bounds.right, bounds.top);
            nightClip.lineTo(bounds.right, bounds.bottom);
            nightClip.lineTo(bounds.left, bounds.bottom);
            nightClip.close();
        }

        @Override
        public void draw(Canvas canvas) {
            final Rect b = getBounds();
            canvas.drawRect(b, dayPaint);
            canvas.save();
            canvas.clipPath(nightClip);
            canvas.drawRect(b, nightPaint);
            canvas.restore();
            canvas.drawLine(b.left, b.bottom, b.right, b.top, dividerPaint);
        }

        @Override
        public void setAlpha(int alpha) {
            dayPaint.setAlpha(alpha);
            nightPaint.setAlpha(alpha);
            dividerPaint.setAlpha(Math.round(alpha * (0x73 / 255.0f)));
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
            dayPaint.setColorFilter(colorFilter);
            nightPaint.setColorFilter(colorFilter);
        }

        @Override
        public int getOpacity() {
            return PixelFormat.OPAQUE;
        }
    }
}
