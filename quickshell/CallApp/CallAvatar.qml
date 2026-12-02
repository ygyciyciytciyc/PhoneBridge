import QtQuick
import QtQuick.Shapes

Item {
    id: avatar
    property bool disc: true
    property color ink: "#c5c6e0"
    implicitWidth: 48; implicitHeight: 48
    Rectangle {
        anchors.fill: parent; radius: width/2; visible: avatar.disc
        gradient: Gradient { GradientStop { position: 0; color: "#525368" } GradientStop { position: 1; color: "#343549" } }
        border.color: "#675f798c"
    }
    Item {
        anchors.centerIn: parent; width: 48; height: 48; scale: Math.min(avatar.width,avatar.height)/48
        Shape {
            anchors.fill: parent
            ShapePath {
                strokeWidth: -1; fillColor: avatar.ink
                PathSvg { path: "M24 7 A7.5 7.5 0 1 1 24 22 A7.5 7.5 0 0 1 24 7 Z M10 36 C10 28 16.9 24.7 24 24.7 C31.1 24.7 38 28 38 36 Q38 38 36 38 H12 Q10 38 10 36 Z" }
            }
        }
    }
}
