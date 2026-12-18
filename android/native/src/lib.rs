//! JNI entry points for `dev.spielab.android.Native`. Calls block the calling
//! Java thread, so the app makes them off its main thread. Failures surface as
//! `java.io.IOException`.
use airplay_core::Device;
use airplay_discovery::{Discovery, ServiceBrowser};
use anyhow::{Context, Result, ensure};
use jni::{
    JNIEnv,
    objects::{JByteArray, JByteBuffer, JClass, JString},
    sys::{JNI_FALSE, JNI_TRUE, jboolean, jint, jstring},
};
use spielab_core::{
    media::{AUDIO_PACKET_BYTES, Silence, VideoFrame},
    mirror::MirrorSession,
    pairing::{self, ControlSession, CredentialStore},
    settings::LatencyMode,
};
use std::{
    collections::HashMap,
    future::Future,
    net::SocketAddr,
    sync::{Mutex, OnceLock},
    time::Duration,
};
use tokio::{
    runtime::Runtime,
    sync::{mpsc, oneshot},
    task::JoinHandle,
};

struct App {
    store: CredentialStore,
    devices: HashMap<String, Device>,
    /// The receiver chosen in `connect`, kept so sharing can restart after a stop.
    selected: Option<Device>,
    /// Holds the connection between `connect` and `pair` (the code is tied to it).
    control: Option<ControlSession>,
}

struct Mirror {
    video: mpsc::Sender<VideoFrame>,
    audio: Option<mpsc::Sender<Vec<u8>>>,
    stop: Option<oneshot::Sender<()>>,
    done: Option<JoinHandle<Result<()>>>,
}

static RUNTIME: OnceLock<Runtime> = OnceLock::new();
static APP: OnceLock<tokio::sync::Mutex<App>> = OnceLock::new();
static MIRROR: Mutex<Option<Mirror>> = Mutex::new(None);

fn runtime() -> Result<&'static Runtime> {
    RUNTIME.get().context("Native.init was not called")
}

fn block<T>(future: impl Future<Output = Result<T>>) -> Result<T> {
    runtime()?.block_on(future)
}

fn app() -> Result<&'static tokio::sync::Mutex<App>> {
    APP.get().context("Native.init was not called")
}

fn id(device: &Device) -> String {
    device.id.to_mac_string()
}

fn describe(device: &Device, store: &CredentialStore) -> serde_json::Value {
    serde_json::json!({
        "id": id(device),
        "name": device.name,
        "model": device.model,
        "address": device.socket_addr().map(|a| a.to_string()),
        "paired": matches!(store.load(device), Ok(Some(_))),
    })
}

fn init(state: String) -> Result<()> {
    if APP.get().is_some() {
        return Ok(());
    }
    #[cfg(target_os = "android")]
    logcat::redirect_stderr();
    let runtime = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .enable_all()
        .build()?;
    let _ = RUNTIME.set(runtime);
    let _ = APP.set(tokio::sync::Mutex::new(App {
        store: CredentialStore::new(state.into())?,
        devices: HashMap::new(),
        selected: None,
        control: None,
    }));
    Ok(())
}

fn discover(seconds: u64) -> Result<String> {
    block(async {
        let browser = ServiceBrowser::new()?;
        let mut found = browser.scan(Duration::from_secs(seconds)).await?;
        found.sort_by(|a, b| a.name.cmp(&b.name));
        let mut app = app()?.lock().await;
        let list: Vec<_> = found.iter().map(|d| describe(d, &app.store)).collect();
        for device in found {
            app.devices.insert(id(&device), device);
        }
        Ok(serde_json::Value::Array(list).to_string())
    })
}

fn add_by_address(host: String, port: i32) -> Result<String> {
    let port = u16::try_from(port).ok().filter(|p| *p > 0).context("Invalid port")?;
    block(async {
        let addr = tokio::net::lookup_host((host.as_str(), port))
            .await
            .context("Unknown host")?
            .find(SocketAddr::is_ipv4)
            .context("Host has no IPv4 address")?;
        let device = pairing::probe(addr).await?;
        let mut app = app()?.lock().await;
        let description = describe(&device, &app.store);
        app.devices.insert(id(&device), device);
        Ok(description.to_string())
    })
}

/// True when the receiver shows a code that must be passed to `pair`.
fn connect(device_id: String) -> Result<bool> {
    block(async {
        let mut app = app()?.lock().await;
        if let Some(mut old) = app.control.take() {
            let _ = old.transport.close().await;
        }
        let device = app
            .devices
            .get(&device_id)
            .context("Unknown receiver; search again")?
            .clone();
        app.selected = Some(device.clone());
        let (control, pin_required) = ControlSession::connect(device, &app.store).await?;
        app.control = Some(control);
        Ok(pin_required)
    })
}

fn pair(pin: String) -> Result<()> {
    block(async {
        let mut app = app()?.lock().await;
        let App { store, control, .. } = &mut *app;
        let control = control.as_mut().context("Select a receiver first")?;
        let credentials = control.pair(&pin).await?;
        store.save(&control.device, &credentials)
    })
}

fn start(width: i32, height: i32, latency: i32, audio: bool) -> Result<()> {
    ensure!(MIRROR.lock().unwrap().is_none(), "Already sharing");
    ensure!(
        (2..=3840).contains(&width) && (2..=2160).contains(&height) && width % 2 == 0 && height % 2 == 0,
        "Invalid video size"
    );
    let latency = usize::try_from(latency)
        .ok()
        .and_then(|i| LatencyMode::ALL.get(i).copied())
        .context("Invalid playback buffer")?;
    let mirror = block(async {
        let mut app = app()?.lock().await;
        if let Some(mut old) = app.control.take() {
            let _ = old.transport.close().await;
        }
        // Receivers may close a control connection left idle while the user
        // grants capture permission, so mirror over a fresh, verified one.
        let device = app.selected.clone().context("Connect to a receiver first")?;
        let (mut control, pin_required) = ControlSession::connect(device, &app.store).await?;
        anyhow::ensure!(!pin_required, "Pair with this receiver again");
        let mut session =
            MirrorSession::setup_with_latency(&mut control, width as u32, height as u32, latency)
                .await?;
        let (video, video_frames) = mpsc::channel(4);
        let (audio, audio_frames) = match audio {
            true => {
                let (sender, receiver) = mpsc::channel(16);
                (Some(sender), Some(receiver))
            }
            false => (None, None),
        };
        let (stop, stopped) = oneshot::channel();
        let done = tokio::spawn(async move {
            let streaming = async {
                match audio_frames {
                    Some(audio) => session.run(&mut control, video_frames, audio, |_| {}).await,
                    None => {
                        session
                            .run(&mut control, video_frames, Silence::new(), |_| {})
                            .await
                    }
                }
            };
            let result = tokio::select! {
                result = streaming => result,
                _ = stopped => Ok(()),
            };
            drop(session);
            // End mirroring on the receiver too, so it returns to its home screen.
            let _ = control.stop_mirroring().await;
            let _ = control.transport.close().await;
            result
        });
        Ok(Mirror {
            video,
            audio,
            stop: Some(stop),
            done: Some(done),
        })
    })?;
    *MIRROR.lock().unwrap() = Some(mirror);
    Ok(())
}

/// Blocks until the session ends. None after `stop`, else the error.
fn await_end() -> Result<Option<String>> {
    let done = MIRROR.lock().unwrap().as_mut().and_then(|m| m.done.take());
    let Some(done) = done else {
        return Ok(None);
    };
    let result = runtime()?.block_on(done);
    *MIRROR.lock().unwrap() = None;
    Ok(match result {
        Ok(Ok(())) => None,
        Ok(Err(error)) => Some(format!("{error:#}")),
        Err(error) => Some(error.to_string()),
    })
}

fn stop() {
    if let Some(stop) = MIRROR.lock().unwrap().as_mut().and_then(|m| m.stop.take()) {
        let _ = stop.send(());
    }
}

fn disconnect() -> Result<()> {
    stop();
    block(async {
        let mut app = app()?.lock().await;
        app.selected = None;
        if let Some(mut old) = app.control.take() {
            let _ = old.transport.close().await;
        }
        Ok(())
    })
}

fn throwing<'l, T>(
    env: &mut JNIEnv<'l>,
    fallback: T,
    call: impl FnOnce(&mut JNIEnv<'l>) -> Result<T>,
) -> T {
    call(env).unwrap_or_else(|error| {
        let _ = env.throw_new("java/io/IOException", format!("{error:#}"));
        fallback
    })
}

fn string(env: &mut JNIEnv, value: &JString) -> Result<String> {
    Ok(env.get_string(value)?.into())
}

fn boolean(value: bool) -> jboolean {
    if value { JNI_TRUE } else { JNI_FALSE }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_spielab_android_Native_setup<'l>(
    mut env: JNIEnv<'l>,
    _: JClass<'l>,
    state: JString<'l>,
) {
    throwing(&mut env, (), |env| init(string(env, &state)?));
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_spielab_android_Native_discover<'l>(
    mut env: JNIEnv<'l>,
    _: JClass<'l>,
    seconds: jint,
) -> jstring {
    throwing(&mut env, std::ptr::null_mut(), |env| {
        let json = discover(seconds.clamp(1, 30) as u64)?;
        Ok(env.new_string(json)?.into_raw())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_spielab_android_Native_addByAddress<'l>(
    mut env: JNIEnv<'l>,
    _: JClass<'l>,
    host: JString<'l>,
    port: jint,
) -> jstring {
    throwing(&mut env, std::ptr::null_mut(), |env| {
        let json = add_by_address(string(env, &host)?, port)?;
        Ok(env.new_string(json)?.into_raw())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_spielab_android_Native_connect<'l>(
    mut env: JNIEnv<'l>,
    _: JClass<'l>,
    device_id: JString<'l>,
) -> jboolean {
    throwing(&mut env, JNI_FALSE, |env| {
        Ok(boolean(connect(string(env, &device_id)?)?))
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_spielab_android_Native_pair<'l>(
    mut env: JNIEnv<'l>,
    _: JClass<'l>,
    pin: JString<'l>,
) {
    throwing(&mut env, (), |env| pair(string(env, &pin)?));
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_spielab_android_Native_start<'l>(
    mut env: JNIEnv<'l>,
    _: JClass<'l>,
    width: jint,
    height: jint,
    latency: jint,
    audio: jboolean,
) {
    throwing(&mut env, (), |_| start(width, height, latency, audio != JNI_FALSE));
}

/// One encoder output buffer: an Annex-B access unit or the SPS/PPS config.
/// False once the session has ended.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_spielab_android_Native_pushVideo<'l>(
    mut env: JNIEnv<'l>,
    _: JClass<'l>,
    buffer: JByteBuffer<'l>,
    offset: jint,
    size: jint,
) -> jboolean {
    throwing(&mut env, JNI_FALSE, |env| {
        let address = env.get_direct_buffer_address(&buffer)?;
        let capacity = env.get_direct_buffer_capacity(&buffer)?;
        let (offset, size) = (offset as usize, size as usize);
        ensure!(
            offset.checked_add(size).is_some_and(|end| end <= capacity),
            "Video buffer out of bounds"
        );
        // SAFETY: the range was checked against the direct buffer's capacity,
        // and MediaCodec keeps the buffer alive until it is released after this call.
        let packet = unsafe { std::slice::from_raw_parts(address.add(offset), size) }.to_vec();
        let frame = VideoFrame::from_packet(packet)?;
        let sender = MIRROR.lock().unwrap().as_ref().map(|m| m.video.clone());
        Ok(boolean(sender.is_some_and(|s| s.blocking_send(frame).is_ok())))
    })
}

/// 352 stereo frames of 16-bit PCM at 44.1 kHz. False once the session has ended.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_spielab_android_Native_pushAudio<'l>(
    mut env: JNIEnv<'l>,
    _: JClass<'l>,
    pcm: JByteArray<'l>,
) -> jboolean {
    throwing(&mut env, JNI_FALSE, |env| {
        let pcm = env.convert_byte_array(&pcm)?;
        ensure!(pcm.len() == AUDIO_PACKET_BYTES, "Expected {AUDIO_PACKET_BYTES} PCM bytes");
        let sender = MIRROR
            .lock()
            .unwrap()
            .as_ref()
            .and_then(|m| m.audio.clone());
        Ok(boolean(sender.is_some_and(|s| s.blocking_send(pcm).is_ok())))
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_spielab_android_Native_awaitEnd<'l>(
    mut env: JNIEnv<'l>,
    _: JClass<'l>,
) -> jstring {
    throwing(&mut env, std::ptr::null_mut(), |env| match await_end()? {
        Some(error) => Ok(env.new_string(error)?.into_raw()),
        None => Ok(std::ptr::null_mut()),
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_spielab_android_Native_stop<'l>(_: JNIEnv<'l>, _: JClass<'l>) {
    stop();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_spielab_android_Native_disconnect<'l>(
    mut env: JNIEnv<'l>,
    _: JClass<'l>,
) {
    throwing(&mut env, (), |_| disconnect());
}

/// Android discards stderr, where the shared code logs stream diagnostics.
#[cfg(target_os = "android")]
mod logcat {
    use std::{
        ffi::{CString, c_char, c_int},
        io::{BufRead, BufReader},
        os::fd::FromRawFd,
    };

    #[link(name = "log")]
    unsafe extern "C" {
        fn __android_log_write(priority: c_int, tag: *const c_char, text: *const c_char) -> c_int;
    }

    pub fn redirect_stderr() {
        let mut fds = [0; 2];
        // SAFETY: plain descriptor calls; the read end is owned by the File below.
        let reader = unsafe {
            if libc::pipe(fds.as_mut_ptr()) != 0 || libc::dup2(fds[1], 2) == -1 {
                return;
            }
            libc::close(fds[1]);
            std::fs::File::from_raw_fd(fds[0])
        };
        std::thread::spawn(move || {
            for line in BufReader::new(reader).lines().map_while(Result::ok) {
                let text = CString::new(line).unwrap_or_default();
                // SAFETY: both pointers are valid NUL-terminated strings.
                unsafe { __android_log_write(4, c"Spielab".as_ptr(), text.as_ptr()) };
            }
        });
    }
}
