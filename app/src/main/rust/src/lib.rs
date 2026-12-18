#![cfg(target_os = "android")]

use std::ptr::NonNull;
use std::time::Instant;

use jni::EnvUnowned;
use jni::errors::LogErrorAndDefault;
use jni::objects::{JByteArray, JClass, JFloatArray, JIntArray, JObject, JString};
use jni::sys::{jfloat, jint, jlong, jstring};

use raw_window_handle::{
    AndroidDisplayHandle, AndroidNdkWindowHandle, RawDisplayHandle, RawWindowHandle,
};
use windy_wallpaper_core::{
    BlendSpace, Config, Renderer, Style, Theme, ThemeColors, ThemeParams, ThemeSource, generate,
    mix_colors_in,
};

// must match net.pgaskin.windy.CustomTheme
const COLOR_SLOW: usize = 0;
const COLOR_FAST: usize = 1;
const COLOR_BG1: usize = 2;
const COLOR_BG2: usize = 3;
const COLOR_COUNT: usize = 4;

const PARAM_LINE_HALF_WIDTH: usize = 0;
const PARAM_PARTICLE_OPACITY: usize = 1;
const PARAM_ALPHA_DECAY: usize = 2;
const PARAM_WIND_SPEED: usize = 3;
const PARAM_COUNT: usize = 4;

struct State {
    surface: wgpu::Surface<'static>,
    _window: ndk::native_window::NativeWindow, // MUST be below surface so it outlives it (drop is top-to-bottom)
    surface_config: wgpu::SurfaceConfiguration,
    device: wgpu::Device,
    queue: wgpu::Queue,
    renderer: Renderer,
    dpi_scale: f32,
    line_half_width_dp: f32, // unscaled, so it can be re-applied when the density changes
    gpu_model: String,
    gpu_driver: String,
    last_frame: Instant,
    needs_reconfigure: bool,
    _instance: wgpu::Instance, // MUST be last so it outlives everything else
}

impl State {
    fn new(
        window: ndk::native_window::NativeWindow,
        theme_index: usize,
        dpi_scale: f32,
    ) -> Result<State, String> {
        let width = window.width().max(1) as u32;
        let height = window.height().max(1) as u32;

        let instance = wgpu::Instance::new(wgpu::InstanceDescriptor {
            // vulkan is available on API 24+
            backends: wgpu::Backends::VULKAN,
            ..wgpu::InstanceDescriptor::new_without_display_handle()
        });

        let raw_window_handle = {
            let ptr = NonNull::new(window.ptr().as_ptr() as *mut _)
                .ok_or_else(|| "ANativeWindow pointer is null".to_string())?;
            RawWindowHandle::AndroidNdk(AndroidNdkWindowHandle::new(ptr))
        };
        let raw_display_handle = RawDisplayHandle::Android(AndroidDisplayHandle::new());
        let surface = unsafe {
            instance
                .create_surface_unsafe(wgpu::SurfaceTargetUnsafe::RawHandle {
                    raw_display_handle: Some(raw_display_handle),
                    raw_window_handle,
                })
                .map_err(|e| format!("create surface from ANativeWindow: {}", e))?
        };

        // prefer vulkan since wgpu allocates MUCH more memory and is less
        // efficient on gles
        let adapter = pollster::block_on(instance.enumerate_adapters(wgpu::Backends::VULKAN))
            .into_iter()
            .find(|a| a.is_surface_supported(&surface))
            .ok_or_else(|| "no suitable gpu adapter".to_string())?;
        let adapter_info = adapter.get_info();
        log::info!("using gpu adapter: {:?}", adapter_info);

        let (device, queue) = pollster::block_on(adapter.request_device(&wgpu::DeviceDescriptor {
            label: Some("windy.device"),
            required_features: wgpu::Features::empty(),
            // keep downlevel_defaults for wider compatibility, but increase the
            // texture limits since max_texture_dimension_2d is too low for most
            // displays
            required_limits: wgpu::Limits::downlevel_defaults().using_resolution(adapter.limits()),
            // use smaller allocations to save memory
            memory_hints: wgpu::MemoryHints::MemoryUsage,
            ..Default::default()
        }))
        .map_err(|e| format!("failed to create device: {}", e))?;

        let caps = surface.get_capabilities(&adapter);
        // prefer non-srgb to avoid linearizing colors and washing them out
        let format = caps
            .formats
            .iter()
            .copied()
            .find(|f| !f.has_srgb_suffix())
            .unwrap_or(caps.formats[0]);
        let surface_config = wgpu::SurfaceConfiguration {
            usage: wgpu::TextureUsages::RENDER_ATTACHMENT,
            format,
            width,
            height,
            present_mode: wgpu::PresentMode::AutoVsync,
            alpha_mode: caps.alpha_modes[0],
            color_space: wgpu::SurfaceColorSpace::Auto,
            view_formats: vec![],
            desired_maximum_frame_latency: 2,
        };
        surface.configure(&device, &surface_config);

        let theme = Theme::ALL.get(theme_index).copied().unwrap_or(Theme::BLUE);
        let mut config = Config::with_theme(&theme);

        let line_half_width_dp = config.line_half_width;
        config.line_half_width = scale_line_half_width(line_half_width_dp, dpi_scale);

        let renderer = Renderer::new(&device, &queue, format, config, width, height);
        Ok(State {
            surface,
            _window: window,
            surface_config,
            device,
            queue,
            renderer,
            dpi_scale,
            line_half_width_dp,
            gpu_model: adapter_info.name,
            // wgpu uses "?" if the driver doesn't report it
            gpu_driver: Some(adapter_info.driver_info)
                .filter(|s| s != "?")
                .unwrap_or_default(),
            last_frame: Instant::now(),
            needs_reconfigure: false,
            _instance: instance,
        })
    }

    fn resize(&mut self, width: u32, height: u32) {
        let width = width.max(1);
        let height = height.max(1);
        if width == self.surface_config.width && height == self.surface_config.height {
            return;
        }
        self.surface_config.width = width;
        self.surface_config.height = height;
        self.surface.configure(&self.device, &self.surface_config);
        self.renderer.resize(&self.device, width, height);
    }

    fn set_dpi_scale(&mut self, dpi_scale: f32) {
        if dpi_scale <= 0.0 || (dpi_scale - self.dpi_scale).abs() < 1e-3 {
            return;
        }
        self.dpi_scale = dpi_scale;
        let mut config = self.renderer.config().clone();
        config.line_half_width = scale_line_half_width(self.line_half_width_dp, dpi_scale);
        self.renderer.set_config(&self.device, config);
    }

    fn render(&mut self) {
        let now = Instant::now();
        let dt = (now - self.last_frame).as_secs_f32();
        self.last_frame = now;

        // The window can change size (e.g., folding/unfolding a foldable)
        // without us getting a timely (or any) resize from Java, so also
        // follow the real size of the native window.
        let (win_w, win_h) = (self._window.width(), self._window.height());
        if win_w > 0 && win_h > 0 {
            self.resize(win_w as u32, win_h as u32);
        }

        use wgpu::CurrentSurfaceTexture;
        let frame = match self.surface.get_current_texture() {
            CurrentSurfaceTexture::Success(f) => f,
            CurrentSurfaceTexture::Suboptimal(f) => {
                // the swapchain no longer matches the surface: draw this
                // frame, then reconfigure so we don't stay at a stale size
                self.needs_reconfigure = true;
                f
            }
            CurrentSurfaceTexture::Outdated | CurrentSurfaceTexture::Lost => {
                self.surface.configure(&self.device, &self.surface_config);
                return;
            }
            other => {
                log::warn!("surface unavailable: {other:?}");
                return;
            }
        };
        let view = frame
            .texture
            .create_view(&wgpu::TextureViewDescriptor::default());
        self.renderer.render(&self.device, &self.queue, &view, dt);
        self.queue.present(frame);
        if std::mem::take(&mut self.needs_reconfigure) {
            log::warn!("surface suboptimal, reconfiguring");
            self.surface.configure(&self.device, &self.surface_config);
        }
    }
}

/// SAFETY: handle must be from `nativeCreate` before `nativeDestroy` on a
/// single thread
unsafe fn state<'a>(handle: jlong) -> &'a mut State {
    unsafe { &mut *(handle as *mut State) }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_net_pgaskin_windy_WindyWallpaperNative_nativeCreate(
    mut env: EnvUnowned,
    _class: JClass,
    surface: JObject,
    theme_index: jint,
    dpi_scale: jfloat,
) -> jlong {
    // warn to avoid flooding logcat with wgpu-core per-frame logs
    android_logger::init_once(
        android_logger::Config::default()
            .with_max_level(log::LevelFilter::Warn)
            .with_tag("WindyNative"),
    );

    let env_raw = env.as_raw();
    env.with_env(|inner_env| -> Result<jlong, jni::errors::Error> {
        let window = unsafe {
            ndk::native_window::NativeWindow::from_surface(env_raw.cast(), surface.as_raw())
        };
        let Some(window) = window else {
            inner_env.throw_new(
                jni::strings::JNIString::from("java/lang/RuntimeException"),
                jni::strings::JNIString::from("failed to get ANativeWindow from Surface"),
            )?;
            return Ok(0);
        };
        match State::new(window, theme_index.max(0) as usize, dpi_scale as f32) {
            Ok(state) => Ok(Box::into_raw(Box::new(state)) as jlong),
            Err(e) => {
                inner_env.throw_new(
                    jni::strings::JNIString::from("java/lang/RuntimeException"),
                    jni::strings::JNIString::from(e),
                )?;
                Ok(0)
            }
        }
    })
    .resolve::<LogErrorAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_net_pgaskin_windy_WindyWallpaperNative_nativeResize(
    _env: EnvUnowned,
    _class: JClass,
    handle: jlong,
    width: jint,
    height: jint,
) {
    if handle == 0 {
        return;
    }
    unsafe { state(handle) }.resize(width.max(0) as u32, height.max(0) as u32);
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_net_pgaskin_windy_WindyWallpaperNative_nativeSetDpiScale(
    _env: EnvUnowned,
    _class: JClass,
    handle: jlong,
    dpi_scale: jfloat,
) {
    if handle == 0 {
        return;
    }
    unsafe { state(handle) }.set_dpi_scale(dpi_scale as f32);
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_net_pgaskin_windy_WindyWallpaperNative_nativeRender(
    _env: EnvUnowned,
    _class: JClass,
    handle: jlong,
) {
    if handle == 0 {
        return;
    }
    unsafe { state(handle) }.render();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_net_pgaskin_windy_WindyWallpaperNative_nativeSkip(
    _env: EnvUnowned,
    _class: JClass,
    handle: jlong,
    frames: jint,
) {
    if handle == 0 {
        return;
    }
    let st = unsafe { state(handle) };
    st.renderer
        .skip(&st.device, &st.queue, frames.max(0) as u32);
    st.last_frame = Instant::now(); // don't count the skipped time as frame time
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_net_pgaskin_windy_WindyWallpaperNative_nativeRestart(
    _env: EnvUnowned,
    _class: JClass,
    handle: jlong,
) {
    if handle == 0 {
        return;
    }
    let st = unsafe { state(handle) };
    st.renderer.restart(&st.device);
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_net_pgaskin_windy_WindyWallpaperNative_nativeSetOffset(
    _env: EnvUnowned,
    _class: JClass,
    handle: jlong,
    offset: jfloat,
) {
    if handle == 0 {
        return;
    }
    unsafe { state(handle) }
        .renderer
        .set_offset_x(offset as f32);
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_net_pgaskin_windy_WindyWallpaperNative_nativeSetCustom(
    mut env: EnvUnowned,
    _class: JClass,
    handle: jlong,
    colors: JIntArray,
    params: JFloatArray,
) {
    if handle == 0 {
        return;
    }
    let st = unsafe { state(handle) };
    env.with_env(|env| {
        // with_env catches panics
        let mut colors_buf = [0 as jint; COLOR_COUNT];
        let mut params_buf = [0 as jfloat; PARAM_COUNT];
        colors.get_region(env, 0, &mut colors_buf)?;
        params.get_region(env, 0, &mut params_buf)?;

        let mut config = st.renderer.config().clone();
        config.slow_wind_color = unpack_argb(colors_buf[COLOR_SLOW]);
        config.fast_wind_color = unpack_argb(colors_buf[COLOR_FAST]);
        config.bg_color1 = unpack_argb(colors_buf[COLOR_BG1]);
        config.bg_color2 = unpack_argb(colors_buf[COLOR_BG2]);
        st.line_half_width_dp = params_buf[PARAM_LINE_HALF_WIDTH];
        config.line_half_width = scale_line_half_width(st.line_half_width_dp, st.dpi_scale);
        config.particle_opacity = params_buf[PARAM_PARTICLE_OPACITY];
        config.alpha_decay = params_buf[PARAM_ALPHA_DECAY];
        config.wind_speed = params_buf[PARAM_WIND_SPEED];
        st.renderer.set_config(&st.device, config); // note: the colors are instant, but the params ease
        Ok::<(), jni::errors::Error>(()) // leave unchanged on error
    })
    .resolve::<LogErrorAndDefault>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_net_pgaskin_windy_WindyWallpaperNative_nativeSetUserLocation(
    _env: EnvUnowned,
    _class: JClass,
    handle: jlong,
    lng: jfloat,
    lat: jfloat,
) {
    if handle == 0 {
        return;
    }
    unsafe { state(handle) }
        .renderer
        .set_user_location(lng as f32, lat as f32);
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_net_pgaskin_windy_WindyWallpaperNative_nativeSetWindField(
    mut env: EnvUnowned,
    _class: JClass,
    handle: jlong,
    rgba: JByteArray,
    width: jint,
    height: jint,
) {
    if handle == 0 {
        return;
    }
    let st = unsafe { state(handle) };
    env.with_env(|env| {
        // with_env catches panics
        let bytes = env.convert_byte_array(&rgba)?;
        st.renderer.set_wind_field(
            &st.device,
            &st.queue,
            width.max(0) as u32,
            height.max(0) as u32,
            &bytes,
        );
        Ok::<(), jni::errors::Error>(()) // leave unchanged on error
    })
    .resolve::<LogErrorAndDefault>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_net_pgaskin_windy_WindyWallpaperNative_nativeGpuModel<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass,
    handle: jlong,
) -> jstring {
    if handle == 0 {
        return std::ptr::null_mut();
    }
    let st = unsafe { state(handle) };
    env.with_env(|env| -> Result<JString<'local>, jni::errors::Error> {
        env.new_string(&st.gpu_model) // returns null on error
    })
    .resolve::<LogErrorAndDefault>()
    .into_raw()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_net_pgaskin_windy_WindyWallpaperNative_nativeGpuDriver<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass,
    handle: jlong,
) -> jstring {
    if handle == 0 {
        return std::ptr::null_mut();
    }
    let st = unsafe { state(handle) };
    env.with_env(|env| -> Result<JString<'local>, jni::errors::Error> {
        env.new_string(&st.gpu_driver) // returns null on error
    })
    .resolve::<LogErrorAndDefault>()
    .into_raw()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_net_pgaskin_windy_WindyWallpaperNative_nativeDestroy(
    _env: EnvUnowned,
    _class: JClass,
    handle: jlong,
) {
    if handle == 0 {
        return;
    }
    drop(unsafe { Box::from_raw(handle as *mut State) });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_net_pgaskin_windy_WindyWallpaperNative_nativeThemeColor(
    _env: EnvUnowned,
    _class: JClass,
    theme_index: jint,
    component: jint,
) -> jint {
    let theme = Theme::ALL
        .get(theme_index.max(0) as usize)
        .copied()
        .unwrap_or(Theme::BLUE);
    let rgba = match component.max(0) as usize {
        COLOR_SLOW => theme.colors.slow_wind_color,
        COLOR_FAST => theme.colors.fast_wind_color,
        // alpha doesn't affect the other colors
        COLOR_BG2 => opaque(theme.colors.bg_color2),
        _ => opaque(theme.colors.bg_color1), // COLOR_BG1 and anything unknown
    };
    pack_argb(rgba)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_net_pgaskin_windy_WindyWallpaperNative_nativeThemeTint(
    _env: EnvUnowned,
    _class: JClass,
    theme_index: jint,
) -> jint {
    let theme = Theme::ALL
        .get(theme_index.max(0) as usize)
        .copied()
        .unwrap_or(Theme::BLUE);
    let [r, g, b] = theme.wallpaper_color();
    pack_argb([r, g, b, 1.0])
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_net_pgaskin_windy_WindyWallpaperNative_nativeCustomTint(
    mut env: EnvUnowned,
    _class: JClass,
    colors: JIntArray,
) -> jint {
    env.with_env(|env| {
        // with_env catches panics
        let colors = theme_colors(env, &colors)?;
        let [r, g, b] = colors.wallpaper_color();
        Ok::<jint, jni::errors::Error>(pack_argb([r, g, b, 1.0]))
    })
    .resolve::<LogErrorAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_net_pgaskin_windy_WindyWallpaperNative_nativeGenerateColors<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass,
    seed: jint,
    style: jint,
) -> jni::sys::jintArray {
    env.with_env(|env| -> Result<JIntArray<'local>, jni::errors::Error> {
        // with_env catches panics
        let [r, g, b, _] = unpack_argb(seed);
        let style = Style::ALL
            .get(style.max(0) as usize)
            .unwrap_or(&Style::PLAIN);
        let colors = generate([r, g, b], style);
        let mut packed = [0 as jint; COLOR_COUNT];
        packed[COLOR_SLOW] = pack_argb(colors.slow_wind_color);
        packed[COLOR_FAST] = pack_argb(colors.fast_wind_color);
        packed[COLOR_BG1] = pack_argb(colors.bg_color1);
        packed[COLOR_BG2] = pack_argb(colors.bg_color2);
        let array = env.new_int_array(COLOR_COUNT)?;
        array.set_region(env, 0, &packed)?;
        Ok(array)
    })
    .resolve::<LogErrorAndDefault>()
    .into_raw()
}

/// Blends two sets of colors (indexed by `COLOR_*`) perceptually, where `t` is
/// 0 for `a` and 1 for `b`. `space` is 0 for OKLab, 1 for OKLCH. Returns null
/// on failure.
#[unsafe(no_mangle)]
pub extern "system" fn Java_net_pgaskin_windy_WindyWallpaperNative_nativeBlendColors<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass,
    a: JIntArray,
    b: JIntArray,
    t: jfloat,
    space: jint,
) -> jni::sys::jintArray {
    env.with_env(|env| -> Result<JIntArray<'local>, jni::errors::Error> {
        // with_env catches panics
        let space = match space {
            1 => BlendSpace::Oklch,
            _ => BlendSpace::Oklab,
        };
        let mixed = mix_colors_in(
            &theme_colors(env, &a)?,
            &theme_colors(env, &b)?,
            t as f32,
            space,
        );
        let mut packed = [0 as jint; COLOR_COUNT];
        packed[COLOR_SLOW] = pack_argb(mixed.slow_wind_color);
        packed[COLOR_FAST] = pack_argb(mixed.fast_wind_color);
        packed[COLOR_BG1] = pack_argb(mixed.bg_color1);
        packed[COLOR_BG2] = pack_argb(mixed.bg_color2);
        let array = env.new_int_array(COLOR_COUNT)?;
        array.set_region(env, 0, &packed)?;
        Ok(array)
    })
    .resolve::<LogErrorAndDefault>()
    .into_raw()
}

fn theme_colors(env: &mut jni::Env, colors: &JIntArray) -> Result<ThemeColors, jni::errors::Error> {
    let mut buf = [0 as jint; COLOR_COUNT];
    colors.get_region(env, 0, &mut buf)?;
    Ok(ThemeColors {
        slow_wind_color: unpack_argb(buf[COLOR_SLOW]),
        fast_wind_color: unpack_argb(buf[COLOR_FAST]),
        bg_color1: unpack_argb(buf[COLOR_BG1]),
        bg_color2: unpack_argb(buf[COLOR_BG2]),
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_net_pgaskin_windy_WindyWallpaperNative_nativeThemeParam(
    _env: EnvUnowned,
    _class: JClass,
    theme_index: jint,
    param: jint,
) -> jfloat {
    let theme = Theme::ALL
        .get(theme_index.max(0) as usize)
        .copied()
        .unwrap_or(Theme::BLUE);
    let config = Config::with_theme(&theme);
    let value = match param.max(0) as usize {
        PARAM_LINE_HALF_WIDTH => config.line_half_width, // dp, scaled when applied
        PARAM_PARTICLE_OPACITY => config.particle_opacity,
        PARAM_ALPHA_DECAY => config.alpha_decay,
        _ => config.wind_speed, // PARAM_WIND_SPEED and anything unknown
    };
    value as jfloat
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_net_pgaskin_windy_WindyWallpaperNative_nativeCoordinateBounds<
    'local,
>(
    mut env: EnvUnowned<'local>,
    _class: JClass,
    lng: jfloat,
    lat: jfloat,
    aspect: jfloat,
) -> jni::sys::jfloatArray {
    env.with_env(|env| -> Result<JFloatArray<'local>, jni::errors::Error> {
        // with_env catches panics
        // the window size isn't a theme param, so all configs are the same
        let bounds = Config::default().coordinate_bounds(lng, lat, aspect);
        let array = env.new_float_array(bounds.len())?;
        array.set_region(env, 0, &bounds)?;
        Ok(array)
    })
    .resolve::<LogErrorAndDefault>()
    .into_raw()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_net_pgaskin_windy_WindyWallpaperNative_nativeThemeSource<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass,
    name: JString<'local>,
    colors: JIntArray,
    params: JFloatArray,
) -> jstring {
    env.with_env(|env| -> Result<JString<'local>, jni::errors::Error> {
        // with_env catches panics
        let name = name.try_to_string(env)?;
        let mut params_buf = [0 as jfloat; PARAM_COUNT];
        params.get_region(env, 0, &mut params_buf)?;

        let source = ThemeSource {
            name: &name,
            colors: theme_colors(env, &colors)?,
            params: ThemeParams {
                line_half_width: params_buf[PARAM_LINE_HALF_WIDTH], // dp, like the theme
                particle_opacity: params_buf[PARAM_PARTICLE_OPACITY],
                alpha_decay: params_buf[PARAM_ALPHA_DECAY],
                wind_speed: params_buf[PARAM_WIND_SPEED],
            },
        };
        env.new_string(source.to_string()) // returns null on error
    })
    .resolve::<LogErrorAndDefault>()
    .into_raw()
}

// keep it density-independent for custom themes too
fn scale_line_half_width(value: f32, dpi_scale: f32) -> f32 {
    (value * dpi_scale).max(1.0)
}

/// `[r, g, b, a]` from `[0,1]` to packed `0xAARRGGBB`.
fn pack_argb(rgba: [f32; 4]) -> jint {
    let to8 = |c: f32| ((c.clamp(0.0, 1.0) * 255.0).round() as i32) & 0xff;
    (to8(rgba[3]) << 24) | (to8(rgba[0]) << 16) | (to8(rgba[1]) << 8) | to8(rgba[2])
}

/// Packed `0xAARRGGBB` to `[r, g, b, a]` from `[0,1]`.
fn unpack_argb(argb: jint) -> [f32; 4] {
    let at = |shift: u32| ((argb >> shift) & 0xff) as f32 / 255.0;
    [at(16), at(8), at(0), at(24)]
}

fn opaque(rgba: [f32; 4]) -> [f32; 4] {
    [rgba[0], rgba[1], rgba[2], 1.0]
}
