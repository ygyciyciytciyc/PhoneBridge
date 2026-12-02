import QtQuick
import QtQuick.Shapes

Item {
    id: motion
    required property string kind
    property color accent: "#4ed8a1"
    property bool animate: true
    readonly property bool wave: kind === "incoming-voice" || kind === "live-voice"
    readonly property bool ring: kind.startsWith("outgoing-")
    readonly property bool live: kind === "live-voice"
    implicitWidth: live ? 150 : 34; implicitHeight: live ? 33 : 34
    Row {
        anchors.centerIn: parent; visible: motion.wave; spacing: motion.live ? 3 : 2
        Repeater {
            model: motion.wave ? (motion.live ? 19 : 6) : 0
            delegate: Rectangle {
                id: bar
                required property int index
                readonly property real envelope: motion.live ? 1 - Math.abs(index-9)/11 : 1 - Math.abs(index-2.5)/4
                readonly property real peak: Math.max(5, (motion.live ? 31 : 25) * envelope * (.62 + .38 * Math.abs(Math.sin(index*2.17 + .6))))
                width: motion.live ? 3.2 : 3.5; radius: width/2
                height: 3 + peak * level
                property real level: .64
                anchors.verticalCenter: parent.verticalCenter; color: motion.accent
                opacity: .48 + envelope*.5
                SequentialAnimation on level {
                    running: motion.animate && motion.visible && motion.wave; loops: Animation.Infinite
                    NumberAnimation { to: .22; duration: 220 + bar.index%4*51; easing.type: Easing.InOutSine }
                    NumberAnimation { to: 1; duration: 285 + bar.index%5*43; easing.type: Easing.InOutSine }
                }
            }
        }
    }
    Item {
        anchors.centerIn: parent; width: 32; height: width; visible: motion.ring || motion.kind === "request-sent"
        Rectangle { anchors.fill: parent; visible: motion.ring; radius: width/2; color: "transparent"; border.width: 3; border.color: "#414157" }
        Shape {
            anchors.fill: parent; visible: motion.ring
            ShapePath {
                strokeWidth: 3; strokeColor: motion.accent; fillColor: "transparent"; capStyle: ShapePath.RoundCap
                PathSvg { path: "M16 1.6 A14.4 14.4 0 0 1 30.4 16" }
            }
        }
        Repeater {
            model: motion.kind === "request-sent" ? 9 : 0
            delegate: Rectangle {
                required property int index
                width: 3.4; height: width; radius: width/2; color: motion.accent; opacity: .25+.75*index/8
                x: 14.3 + 12*Math.cos(index*Math.PI*2/9); y: 14.3 + 12*Math.sin(index*Math.PI*2/9)
            }
        }
        RotationAnimator on rotation {
            running: parent.visible && motion.animate && motion.visible
            from: 0; to: 360; duration: 1100; loops: Animation.Infinite
        }
    }
    Item {
        anchors.centerIn: parent; width: 33; height: width
        visible: motion.kind === "incoming-video" || motion.kind === "request-received"
        Rectangle {
            anchors.centerIn: parent; width: 31; height: width; radius: 11; color: motion.accent
            property real phase: 0
            scale: .8 + .5*phase; opacity: .2*(1-phase)
            NumberAnimation on phase { running: parent.visible && motion.animate && motion.visible; from: 0; to: 1; duration: 1300; loops: Animation.Infinite }
        }
        CallIcon { anchors.horizontalCenter: parent.horizontalCenter; y: motion.kind === "request-received" ? 0 : 4; width: 26; height: width; ink: motion.accent; symbol: "video" }
        CallIcon { visible: motion.kind === "request-received"; anchors.horizontalCenter: parent.horizontalCenter; y: 21; width: 17; height: 14; ink: motion.accent; symbol: "switch" }
    }
}
