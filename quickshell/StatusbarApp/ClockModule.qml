import Quickshell
import QtQuick
import qs.StatusbarApp.BarTheme

Item {
    id: clockFace
    property bool expanded: false
    property string timeFormat: "HH:mm"
    property bool focused: false
    implicitWidth: Math.max(time.implicitWidth, date.implicitWidth) + 10
    implicitHeight: expanded ? 58 : 44

    function activate(): void {
        Quickshell.execDetached(["qs", "ipc", "call", "calendar", "toggle"])
    }
    Accessible.role: Accessible.Button
    Accessible.name: time.text + ", " + date.text + ", calendar"
    Accessible.onPressAction: activate()
    SystemClock { id: clock; precision: SystemClock.Minutes }

    Rectangle {
        anchors.fill: parent
        anchors.margins: 7
        radius: 15
        color: hover.containsMouse ? "#204d4862" : "transparent"
        border.width: clockFace.focused ? 1 : 0
        border.color: Theme.primary
    }
    Column {
        anchors.centerIn: parent
        anchors.alignWhenCentered: false
        anchors.verticalCenterOffset: -3
        spacing: 0
        Text {
            id: time
            anchors.horizontalCenter: parent.horizontalCenter
            anchors.alignWhenCentered: false
            text: Qt.formatDateTime(clock.date, clockFace.timeFormat)
            color: Theme.on_background
            font.family: Theme.fontFamily
            font.pixelSize: clockFace.expanded ? 33 : 25
            font.weight: Font.DemiBold
            font.letterSpacing: -.8
            font.features: { "tnum": 1 }
        }
        Text {
            id: date
            visible: clockFace.expanded
            anchors.horizontalCenter: parent.horizontalCenter
            anchors.alignWhenCentered: false
            text: Qt.formatDateTime(clock.date, "ddd, d MMM")
            color: Theme.muted
            font.family: Theme.fontFamily
            font.pixelSize: 12
            font.weight: Font.Medium
        }
    }
    MouseArea {
        id: hover
        anchors.fill: parent
        hoverEnabled: true
        cursorShape: Qt.PointingHandCursor
        onClicked: clockFace.activate()
    }
}
