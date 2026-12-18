/*
 * Spielab Cast: start and stop screen casting from the Plasma system tray.
 * The cast itself runs as a transient systemd user service (spielab-cast), so
 * it survives this widget being closed and stops cleanly on SIGTERM.
 * SPDX-License-Identifier: GPL-2.0-only
 */
import QtQuick
import QtQuick.Layouts
import org.kde.plasma.plasmoid
import org.kde.plasma.core as PlasmaCore
import org.kde.plasma.components as PlasmaComponents3
import org.kde.plasma.extras as PlasmaExtras
import org.kde.plasma.plasma5support as P5Support
import org.kde.kirigami as Kirigami

PlasmoidItem {
    id: root

    // xdg-desktop-portal reads the app ID from "app-<id>@<instance>" units,
    // so the screen picker names Spielab and remembered screens stay tied to it.
    readonly property string unit: "app-dev.spielab.Spielab@cast.service"
    readonly property string findBin: 'B="$(command -v spielab-cast || echo "$HOME/.local/bin/spielab-cast")"; '
    readonly property string statusFile: '"$XDG_RUNTIME_DIR/spielab-cast.status"'

    property var receivers: []
    property bool scanning: false
    property bool scannedOnce: false
    property string scanError: ""
    property string unitState: "inactive"
    property string castState: ""
    property string castMessage: ""

    readonly property bool running: unitState === "active" || unitState === "activating"
                                    || unitState === "deactivating"
    readonly property bool casting: running && castState === "casting"
    readonly property bool failed: !running && castState === "error"
    readonly property string selectedName: Plasmoid.configuration.receiver

    Plasmoid.icon: "dev.spielab.Spielab"
    Plasmoid.status: PlasmaCore.Types.ActiveStatus
    toolTipMainText: i18n("Spielab Cast")
    toolTipSubText: running ? castMessage
                  : failed ? castMessage
                  : selectedName ? i18n("Click to cast to %1", selectedName)
                  : i18n("Cast your screen to a TV")

    function shq(text) {
        return "'" + String(text).replace(/'/g, "'\\''") + "'";
    }

    P5Support.DataSource {
        id: shell
        engine: "executable"
        connectedSources: []
        property var callbacks: ({})
        onNewData: (source, data) => {
            const callback = callbacks[source];
            delete callbacks[source];
            disconnectSource(source);
            if (callback) {
                callback(data["exit code"], data["stdout"] || "", data["stderr"] || "");
            }
        }
        function run(command, callback) {
            callbacks[command] = callback;
            connectSource(command);
        }
    }

    function refreshStatus() {
        shell.run("systemctl --user is-active " + unit + "; cat " + statusFile + " 2>/dev/null",
                  (code, out) => {
            const lines = out.split("\n");
            unitState = (lines[0] || "inactive").trim();
            castState = (lines[1] || "").trim();
            castMessage = (lines[2] || "").trim();
        });
    }

    function scan() {
        scanning = true;
        scanError = "";
        shell.run(findBin + '"$B" list', (code, out, err) => {
            scanning = false;
            scannedOnce = true;
            if (code !== 0) {
                scanError = err.trim() || i18n("Could not look for TVs");
                return;
            }
            try {
                receivers = JSON.parse(out);
            } catch (e) {
                scanError = i18n("Unexpected output from spielab-cast");
                return;
            }
            const paired = receivers.filter(r => r.paired);
            if (!selectedName && paired.length === 1) {
                Plasmoid.configuration.receiver = paired[0].name;
            }
        });
    }

    // pick: show the desktop picker (screens and app windows) instead of
    // reusing the last choice.
    function start(pick) {
        if (!selectedName || running) {
            return;
        }
        let args = " start " + shq(selectedName) + " --quality=" + Plasmoid.configuration.quality;
        if (Plasmoid.configuration.extend) {
            args += " --extend";
        } else if (pick) {
            args += " --pick";
        }
        castState = "finding";
        castMessage = i18n("Looking for %1…", selectedName);
        unitState = "activating";
        shell.run(findBin + "rm -f " + statusFile + "; systemctl --user reset-failed " + unit
                  + " 2>/dev/null; systemd-run --user --collect --quiet --unit=" + unit
                  + ' "$B"' + args, (code, out, err) => {
            if (code !== 0) {
                unitState = "inactive";
                castState = "error";
                castMessage = err.trim() || i18n("Could not start casting");
            }
            refreshStatus();
        });
    }

    function stop() {
        shell.run("systemctl --user stop " + unit, () => refreshStatus());
    }

    function openApp() {
        shell.run("kstart --application dev.spielab.Spielab", () => {});
    }

    Timer {
        interval: (root.expanded || root.running) ? 1000 : 5000
        repeat: true
        running: true
        triggeredOnStart: true
        onTriggered: root.refreshStatus()
    }

    onExpandedChanged: {
        if (expanded && !scannedOnce && !scanning) {
            scan();
        }
    }

    fullRepresentation: PlasmaExtras.Representation {
        Layout.minimumWidth: Kirigami.Units.gridUnit * 18
        Layout.preferredWidth: Kirigami.Units.gridUnit * 20
        Layout.preferredHeight: Kirigami.Units.gridUnit * 20
        collapseMarginsHint: true

        header: PlasmaExtras.PlasmoidHeading {
            RowLayout {
                anchors.fill: parent
                Kirigami.Heading {
                    Layout.fillWidth: true
                    Layout.leftMargin: Kirigami.Units.smallSpacing
                    level: 1
                    text: i18n("Cast Screen")
                }
                PlasmaComponents3.ToolButton {
                    icon.name: "view-refresh"
                    enabled: !root.scanning && !root.running
                    onClicked: root.scan()
                    PlasmaComponents3.ToolTip.text: i18n("Look for TVs again")
                    PlasmaComponents3.ToolTip.visible: hovered
                    Accessible.name: PlasmaComponents3.ToolTip.text
                }
                PlasmaComponents3.ToolButton {
                    icon.name: "dev.spielab.Spielab"
                    onClicked: root.openApp()
                    PlasmaComponents3.ToolTip.text: i18n("Open Spielab (pair a new TV, more settings)")
                    PlasmaComponents3.ToolTip.visible: hovered
                    Accessible.name: PlasmaComponents3.ToolTip.text
                }
            }
        }

        contentItem: ColumnLayout {
            spacing: Kirigami.Units.smallSpacing

            Kirigami.InlineMessage {
                Layout.fillWidth: true
                visible: root.running || root.failed
                type: root.failed ? Kirigami.MessageType.Error
                    : root.casting ? Kirigami.MessageType.Positive
                    : Kirigami.MessageType.Information
                text: root.castMessage
            }

            PlasmaComponents3.ScrollView {
                Layout.fillWidth: true
                Layout.fillHeight: true

                ListView {
                    id: list
                    model: root.receivers
                    clip: true
                    spacing: Kirigami.Units.smallSpacing
                    delegate: PlasmaComponents3.ItemDelegate {
                        required property var modelData
                        width: ListView.view.width
                        icon.name: "video-television"
                        text: modelData.name
                        highlighted: modelData.name === root.selectedName
                        enabled: modelData.paired && !root.running
                        onClicked: Plasmoid.configuration.receiver = modelData.name
                        PlasmaComponents3.ToolTip.text: modelData.paired ? ""
                            : i18n("Pair this TV in the Spielab app first")
                        PlasmaComponents3.ToolTip.visible: hovered && !modelData.paired
                    }

                    PlasmaExtras.PlaceholderMessage {
                        anchors.centerIn: parent
                        width: parent.width - Kirigami.Units.gridUnit * 2
                        visible: list.count === 0
                        iconName: root.scanError ? "dialog-error" : "video-television"
                        text: root.scanning ? i18n("Looking for TVs…")
                            : root.scanError ? root.scanError
                            : i18n("No AirPlay TVs found")
                        explanation: root.scanning || root.scanError ? ""
                            : i18n("Turn the TV on and make sure it's on the same network.")
                    }
                }
            }

            RowLayout {
                Layout.fillWidth: true
                enabled: !root.running
                PlasmaComponents3.Label {
                    text: i18n("Quality:")
                }
                PlasmaComponents3.ComboBox {
                    Layout.fillWidth: true
                    textRole: "text"
                    valueRole: "value"
                    model: [
                        { text: i18n("720p / 30 · lowest bandwidth"), value: "720p30" },
                        { text: i18n("1080p / 30 · sharp text"), value: "1080p30" },
                        { text: i18n("1080p / 60 · smooth motion"), value: "1080p60" },
                    ]
                    Component.onCompleted: currentIndex = indexOfValue(Plasmoid.configuration.quality)
                    onActivated: Plasmoid.configuration.quality = currentValue
                }
            }

            PlasmaComponents3.CheckBox {
                Layout.fillWidth: true
                enabled: !root.running
                text: i18n("Extend: add a new virtual screen instead of mirroring")
                checked: Plasmoid.configuration.extend
                onToggled: Plasmoid.configuration.extend = checked
            }

            RowLayout {
                Layout.fillWidth: true
                PlasmaComponents3.Button {
                    visible: !root.running && !Plasmoid.configuration.extend
                    enabled: castButton.enabled
                    icon.name: "window"
                    text: i18n("Choose what to share…")
                    onClicked: root.start(true)
                    PlasmaComponents3.ToolTip.text: i18n("Pick a whole screen or a single app window, then cast")
                    PlasmaComponents3.ToolTip.visible: hovered
                }
                Item { Layout.fillWidth: true }
                PlasmaComponents3.Button {
                    id: castButton
                    icon.name: root.running ? "media-playback-stop" : "media-playback-start"
                    text: root.running ? i18n("Stop") : i18n("Cast")
                    enabled: root.running || (root.selectedName !== "" && !root.scanning
                             && root.receivers.some(r => r.name === root.selectedName && r.paired))
                    onClicked: root.running ? root.stop() : root.start(false)
                    PlasmaComponents3.ToolTip.text: root.running ? "" : i18n("Share what you chose last time")
                    PlasmaComponents3.ToolTip.visible: hovered && !root.running
                }
            }
        }
    }
}
