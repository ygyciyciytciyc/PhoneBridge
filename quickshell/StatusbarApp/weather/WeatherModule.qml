import QtQuick
import QtQuick.Layouts

Item {
    id: root

    // Sized to replace the visual mass of ML4W workspaces 1-10.
    implicitWidth: 320
    implicitHeight: 30

    property color foreground: "white"
    property color muted: Qt.rgba(foreground.r, foreground.g, foreground.b, 0.58)
    property color accent: "#8ab4f8"
    property color hoverSurface: Qt.rgba(foreground.r, foreground.g, foreground.b, 0.10)
    property color popupSurface: "#181818"
    property color popupCard: "#222222"
    property string fontFamily: "sans-serif"
    // Same convention used by ML4W modules for keyboard selection/highlight.
    property bool active: false

    signal activated()

    WeatherService { id: weather }

    function trigger() {
        if (weather.ready)
            weatherPopup.toggle()
        else
            weather.refresh(true)
        activated()
    }

    Rectangle {
        anchors.fill: parent
        radius: 15
        color: mouse.containsMouse || root.active || weatherPopup.visible
            ? root.hoverSurface
            : "transparent"

        Behavior on color { ColorAnimation { duration: 140 } }
    }

    RowLayout {
        anchors.fill: parent
        anchors.leftMargin: 8
        anchors.rightMargin: 7
        spacing: 7

        Text {
            text: weather.ready ? Math.round(Number(weather.data?.current?.temp ?? 0)) + "°" : "--°"
            color: root.foreground
            font.family: root.fontFamily
            font.pixelSize: 13
            font.bold: true
            Layout.alignment: Qt.AlignVCenter
        }

        Text {
            text: weather.ready ? (weather.data?.current?.pop ?? 0) + "%" : "--%"
            color: root.accent
            font.family: root.fontFamily
            font.pixelSize: 10
            font.bold: true
            Layout.alignment: Qt.AlignVCenter
        }

        PrecipitationStrip {
            Layout.fillWidth: true
            Layout.fillHeight: true
            Layout.minimumWidth: 220
            bars: weather.data?.strip ?? []
            temperatures: weather.data?.temp_anchors ?? []
            foreground: root.foreground
            muted: root.muted
            rainColor: root.accent
            gap: 1
        }
    }

    MouseArea {
        id: mouse
        anchors.fill: parent
        hoverEnabled: true
        cursorShape: Qt.PointingHandCursor
        onClicked: root.trigger()
    }

    Keys.onReturnPressed: root.trigger()
    Keys.onEnterPressed: root.trigger()
    Keys.onSpacePressed: root.trigger()

    WeatherPopup {
        id: weatherPopup
        anchorItem: root
        weatherData: weather.data
        foreground: root.foreground
        muted: root.muted
        surface: root.popupSurface
        card: root.popupCard
        accent: root.accent
        fontFamily: root.fontFamily
    }
}
