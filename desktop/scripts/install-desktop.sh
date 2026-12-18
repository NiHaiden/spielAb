#!/usr/bin/env bash
# Build a release and install Spielab for the current user: the app and
# spielab-cast in ~/.local/bin, the launcher entry and icon, and, on KDE
# Plasma, the "Spielab Cast" system tray widget.
#   ./scripts/install-desktop.sh            install or update
#   ./scripts/install-desktop.sh uninstall  remove everything this installed
set -euo pipefail
project_root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
bin_dir="${XDG_BIN_HOME:-$HOME/.local/bin}"
data_dir="${XDG_DATA_HOME:-$HOME/.local/share}"
app_id="dev.spielab.Spielab"
widget_id="dev.spielab.cast"

if [[ "${1:-}" == "uninstall" ]]; then
    systemctl --user stop "app-$app_id@cast.service" 2>/dev/null || true
    rm -f "$bin_dir/spielab" "$bin_dir/spielab-cast" \
        "$data_dir/applications/$app_id.desktop" \
        "$data_dir/icons/hicolor/scalable/apps/$app_id.svg"
    if command -v kpackagetool6 >/dev/null; then
        kpackagetool6 --type Plasma/Applet --remove "$widget_id" >/dev/null 2>&1 || true
    fi
    echo "Removed Spielab. Pairings in ~/.local/state/spielab were kept."
    exit 0
fi

cd "$project_root"
cargo build --release --locked --bins
install -Dm755 ../target/release/spielab "$bin_dir/spielab"
install -Dm755 ../target/release/spielab-cast "$bin_dir/spielab-cast"
install -Dm644 "packaging/$app_id.svg" "$data_dir/icons/hicolor/scalable/apps/$app_id.svg"
# Point Exec at the installed binary so the launcher works even when
# ~/.local/bin is not on the desktop session's PATH.
sed "s|^Exec=spielab$|Exec=$bin_dir/spielab|" "packaging/$app_id.desktop" \
    | install -Dm644 /dev/stdin "$data_dir/applications/$app_id.desktop"
command -v update-desktop-database >/dev/null && update-desktop-database "$data_dir/applications" || true
command -v gtk-update-icon-cache >/dev/null && gtk-update-icon-cache -q -t "$data_dir/icons/hicolor" || true

widget="packaging/plasma/$widget_id"
if command -v kpackagetool6 >/dev/null && [[ -d "$widget" ]]; then
    if kpackagetool6 --type Plasma/Applet --show "$widget_id" >/dev/null 2>&1; then
        kpackagetool6 --type Plasma/Applet --upgrade "$widget" >/dev/null
    else
        kpackagetool6 --type Plasma/Applet --install "$widget" >/dev/null
    fi
    echo "Installed the Spielab Cast tray widget. If it isn't in the system tray yet,"
    echo "right-click the tray → Configure System Tray → Entries → Spielab Cast: Always shown."
fi
echo "Installed Spielab to $bin_dir. Launch it from the app menu or KRunner."
