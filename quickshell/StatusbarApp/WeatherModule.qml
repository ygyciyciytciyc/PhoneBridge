import Quickshell
import QtQuick
import QtQuick.Layouts
import qs.StatusbarApp.BarTheme
import "weather"
import qs.AttachedPanels
import Quickshell.Io

Item {
    id: root
    property bool compact: false
    property bool focused: false
    readonly property bool menuOpen: PanelState.current === "weather"
    implicitWidth: compact ? 202 : 268
    implicitHeight: 43
    readonly property var current: weather.ready ? weather.data.current : null
    readonly property var hourly: weather.ready ? (weather.data.temp_anchors || []) : []
    readonly property string glyph: {
        if (!current) return "·"
        const code = current.code
        if (code === 0) return current.is_day ? "󰖙" : "󰖔"
        if (code === 1 || code === 2) return current.is_day ? "󰖕" : "󰼱"
        if (code === 3) return "󰖐"
        if (code === 45 || code === 48) return "󰖑"
        if ((code >= 71 && code <= 77) || code === 85 || code === 86) return "󰖘"
        if (code >= 95) return "󰖓"
        return "󰖗"
    }
    function degrees(value): string {
        return value === undefined || value === null ? "–" : Math.round(value) + "°"
    }
    function activate(): void {
        PanelState.toggle("weather")
    }
    onMenuOpenChanged: if (menuOpen) weather.ensureFresh(true)
    Accessible.role: Accessible.Button
    Accessible.name: current ? current.summary + ", " + degrees(current.temp) + ", forecast" : "Weather"
    Accessible.onPressAction: activate()
    WeatherService { id: weather }
    Rectangle {
        anchors.fill: parent
        radius: 12
        color: mouse.containsMouse || root.menuOpen ? Theme.hover : "transparent"
        border.width: root.focused ? 1 : 0
        border.color: Theme.primary
    }
    RowLayout {
        anchors.fill: parent
        anchors.leftMargin: root.compact ? 6 : 12
        anchors.rightMargin: root.compact ? 5 : 12
        spacing: root.compact ? 4 : 7
        Text {
            text: root.glyph
            color: Theme.on_background
            font.family: "FiraCode Nerd Font"
            font.pixelSize: root.compact ? 22 : 29
        }
        Text {
            text: root.degrees(root.current?.temp)
            color: Theme.on_background
            font.family: Theme.fontFamily
            font.weight: Font.Bold
            font.pixelSize: root.compact ? 19 : 23
        }
        Row {
            spacing: 4
            Text {
                text: "↑ " + root.degrees(root.current?.max)
                color: Theme.muted
                font.family: Theme.fontFamily
                font.pixelSize: 11
                font.weight: Font.DemiBold
            }
            Text {
                text: root.current ? "↓ " + root.current.pop + "%" : "–%"
                color: Theme.sky
                font.family: Theme.fontFamily
                font.pixelSize: 11
                font.weight: Font.DemiBold
            }
        }
        Rectangle { Layout.preferredWidth: 1; Layout.preferredHeight: 25; color: "#575f5f7c" }
        Item {
            Layout.fillWidth: true
            Layout.fillHeight: true
            Row {
                anchors.centerIn: parent
                width: parent.width
                Repeater {
                    model: ["now", "+1h", "+2h", "+3h"]
                    Column {
                        required property int index
                        required property string modelData
                        width: parent.width / 4
                        spacing: 0
                        Text {
                            anchors.horizontalCenter: parent.horizontalCenter
                            text: root.degrees(root.hourly[index]?.temp)
                            color: Theme.on_background
                            font.family: Theme.fontFamily
                            font.weight: Font.DemiBold
                            font.pixelSize: root.compact ? 11 : 13
                        }
                        Text {
                            anchors.horizontalCenter: parent.horizontalCenter
                            text: parent.modelData
                            color: Theme.muted
                            font.family: Theme.fontFamily
                            font.pixelSize: root.compact ? 9 : 10
                        }
                    }
                }
            }
            PrecipitationStrip {
                anchors.left: parent.left
                anchors.right: parent.right
                anchors.bottom: parent.bottom
                anchors.bottomMargin: 1
                height: 7
                gap: .45
                bars: weather.data.strip ?? []
                showTimes: false
                showTemperatures: false
            }
        }
    }
    MouseArea {
        id: mouse
        anchors.fill: parent
        hoverEnabled: true
        cursorShape: Qt.PointingHandCursor
        onClicked: root.activate()
    }
    WeatherPopup {
        weatherData: weather.data
        loading: weather.loading
        onRetryRequested: weather.refresh(true)
    }
    IpcHandler {
        target: "weather"
        function open(): void { PanelState.show("weather") }
        function close(): void { PanelState.dismiss("weather") }
        function toggle(): void { root.activate() }
    }
}
