//! Headless casting for desktop integrations such as the Plasma widget.
//!
//!   spielab-cast list                 Receivers on the network, as JSON
//!   spielab-cast start NAME [options] Cast until SIGTERM/SIGINT or the receiver stops
//!   spielab-cast forget-screen        Show the desktop picker again next time
//!
//! Options for start: --quality=720p30|1080p30|1080p60, --latency=50|100|500,
//! --extend (virtual display; always asks), --pick (ignore the remembered screen).
//!
//! Progress goes to $XDG_RUNTIME_DIR/spielab-cast.status: a state on the first
//! line (finding, choosing, connecting, casting, stopped, error), then a
//! human-readable message.
use airplay_discovery::{Discovery, ServiceBrowser};
use anyhow::{Context, Result, bail};
use spielab::{
    capture::ScreenCapture,
    media::{AudioCapture, VideoCapture, VideoEncoder},
    mirror::MirrorSession,
    pairing::{ControlSession, CredentialStore},
    settings::{CaptureMode, LatencyMode, VideoQuality, state_directory},
};
use std::{path::PathBuf, time::Duration};
use tokio::signal::unix::{SignalKind, signal};

const SCAN: Duration = Duration::from_secs(5);
const TOKEN_FILE: &str = "screen-restore-token";

#[tokio::main]
async fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let result = match args.first().map(String::as_str) {
        Some("list") => list().await,
        Some("start") => match Options::parse(&args[1..]) {
            Ok(options) => {
                match start(options).await {
                    Ok(()) => {
                        status("stopped", "Casting stopped");
                        Ok(())
                    }
                    // Closing the desktop picker is a choice, not a failure.
                    Err(error) if picker_cancelled(&error) => {
                        status("stopped", "Sharing cancelled");
                        Ok(())
                    }
                    Err(error) => {
                        status("error", &format!("{error:#}"));
                        Err(error)
                    }
                }
            }
            Err(error) => Err(error),
        },
        Some("forget-screen") => forget_screen(),
        _ => Err(anyhow::anyhow!(
            "Usage: spielab-cast list | start NAME [--quality=720p30|1080p30|1080p60] \
             [--latency=50|100|500] [--extend] [--pick] | forget-screen"
        )),
    };
    if let Err(error) = result {
        eprintln!("spielab-cast: {error:#}");
        std::process::exit(1);
    }
}

struct Options {
    name: String,
    quality: VideoQuality,
    latency: LatencyMode,
    mode: CaptureMode,
    pick: bool,
}

impl Options {
    fn parse(args: &[String]) -> Result<Self> {
        let mut options = Options {
            name: String::new(),
            quality: VideoQuality::High,
            latency: LatencyMode::Interactive,
            mode: CaptureMode::Mirror,
            pick: false,
        };
        for arg in args {
            if let Some(value) = arg.strip_prefix("--quality=") {
                options.quality = match value {
                    "720p30" => VideoQuality::Efficient,
                    "1080p30" => VideoQuality::High,
                    "1080p60" => VideoQuality::Smooth,
                    _ => bail!("Unknown quality: {value}"),
                };
            } else if let Some(value) = arg.strip_prefix("--latency=") {
                options.latency = match value {
                    "50" => LatencyMode::Interactive,
                    "100" => LatencyMode::Responsive,
                    "500" => LatencyMode::Buffered,
                    _ => bail!("Unknown latency: {value}"),
                };
            } else if arg == "--extend" {
                options.mode = CaptureMode::Extend;
            } else if arg == "--pick" {
                options.pick = true;
            } else if arg.starts_with("--") {
                bail!("Unknown option: {arg}");
            } else if options.name.is_empty() {
                options.name = arg.clone();
            } else {
                bail!("Unexpected argument: {arg}");
            }
        }
        anyhow::ensure!(!options.name.is_empty(), "Name the receiver to cast to");
        Ok(options)
    }
}

fn picker_cancelled(error: &anyhow::Error) -> bool {
    error.chain().any(|cause| {
        matches!(
            cause.downcast_ref::<ashpd::Error>(),
            Some(ashpd::Error::Response(
                ashpd::desktop::ResponseError::Cancelled
            ))
        )
    })
}

/// Writes the status file atomically so readers never see a partial update.
fn status(state: &str, message: &str) {
    let Some(dir) = std::env::var_os("XDG_RUNTIME_DIR") else {
        return;
    };
    let path = PathBuf::from(dir).join("spielab-cast.status");
    let temporary = path.with_extension("status.tmp");
    if std::fs::write(&temporary, format!("{state}\n{message}\n")).is_ok() {
        let _ = std::fs::rename(&temporary, &path);
    }
    eprintln!("{state}: {message}");
}

async fn list() -> Result<()> {
    let store = CredentialStore::new(state_directory()?)?;
    let mut devices = ServiceBrowser::new()?.scan(SCAN).await?;
    devices.sort_by(|a, b| a.name.cmp(&b.name));
    let entries: Vec<_> = devices
        .iter()
        .map(|device| {
            serde_json::json!({
                "name": device.name,
                "model": device.model,
                "paired": matches!(store.load(device), Ok(Some(_))),
            })
        })
        .collect();
    println!("{}", serde_json::to_string(&entries)?);
    Ok(())
}

fn token_path() -> Result<PathBuf> {
    Ok(state_directory()?.join(TOKEN_FILE))
}

fn forget_screen() -> Result<()> {
    match std::fs::remove_file(token_path()?) {
        Err(error) if error.kind() != std::io::ErrorKind::NotFound => Err(error.into()),
        _ => Ok(()),
    }
}

fn save_token(token: &str) -> Result<()> {
    use std::{io::Write, os::unix::fs::OpenOptionsExt};
    let path = token_path()?;
    let temporary = path.with_extension("tmp");
    let mut file = std::fs::OpenOptions::new()
        .write(true)
        .create(true)
        .truncate(true)
        .mode(0o600)
        .open(&temporary)?;
    file.write_all(token.as_bytes())?;
    std::fs::rename(temporary, path)?;
    Ok(())
}

async fn start(options: Options) -> Result<()> {
    let mut terminate = signal(SignalKind::terminate())?;
    let mut interrupt = signal(SignalKind::interrupt())?;
    let store = CredentialStore::new(state_directory()?)?;

    status("finding", &format!("Looking for {}…", options.name));
    let device = ServiceBrowser::new()?
        .scan(SCAN)
        .await?
        .into_iter()
        .find(|device| device.name == options.name)
        .with_context(|| format!("{} is not on the network. Is it on?", options.name))?;
    let credentials = store
        .load(&device)?
        .with_context(|| format!("Pair {} in the Spielab app first", options.name))?;

    let saved = if options.pick {
        None
    } else {
        std::fs::read_to_string(token_path()?).ok()
    };
    status(
        "choosing",
        if saved.is_some() {
            "Opening the remembered screen…"
        } else {
            "Single-click one screen or window, then press Share"
        },
    );
    let (screen, token) = tokio::select! {
        selected = ScreenCapture::select_restorable(options.mode, saved.as_deref()) => selected?,
        _ = terminate.recv() => return Ok(()),
        _ = interrupt.recv() => return Ok(()),
    };
    if let Some(token) = token {
        // Not fatal: the picker just shows again next time.
        if let Err(error) = save_token(&token) {
            eprintln!("Could not remember the selected screen: {error:#}");
        }
    }

    status("connecting", &format!("Connecting to {}…", options.name));
    let config = options.quality.config();
    let encoder = VideoEncoder::detect(config).await;
    let mut control = ControlSession::open(device).await?;
    let result = async {
        control.verify(&credentials).await?;
        let mut mirror = MirrorSession::setup_with_latency(
            &mut control,
            config.width,
            config.height,
            options.latency,
        )
        .await?;
        let video = VideoCapture::start_with_encoder(Some(&screen), config, &encoder)?;
        let audio = AudioCapture::start()?;
        let casting = format!(
            "Casting to {} · {} · {}",
            options.name,
            options.quality.label(),
            encoder.label()
        );
        tokio::select! {
            result = mirror.run(&mut control, video, audio, |frames| {
                if frames == 1 {
                    status("casting", &casting);
                }
            }) => result,
            _ = terminate.recv() => Ok(()),
            _ = interrupt.recv() => Ok(()),
        }
    }
    .await;
    // End mirroring on the receiver too, so the TV returns to its home screen.
    let _ = control.stop_mirroring().await;
    let _ = control.transport.close().await;
    let _ = screen.close().await;
    result
}
