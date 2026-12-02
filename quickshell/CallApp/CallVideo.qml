import QtQuick
import qs.StatusbarApp.BarTheme

Rectangle {
    id: video
    required property CallSession session
    property bool playing: true
    implicitHeight: 140; radius: 12
    color: "#302a53"
    // The test video feeds are rendered locally. The two frames can exchange positions.
    Canvas {
        anchors.fill: parent
        onWidthChanged: requestPaint()
        onHeightChanged: requestPaint()
        onPaint: {
            const c = getContext("2d"); c.reset()
            const w = width, h = height, r = video.radius
            c.beginPath(); c.moveTo(r,0); c.lineTo(w-r,0); c.quadraticCurveTo(w,0,w,r)
            c.lineTo(w,h-r); c.quadraticCurveTo(w,h,w-r,h); c.lineTo(r,h)
            c.quadraticCurveTo(0,h,0,h-r); c.lineTo(0,r); c.quadraticCurveTo(0,0,r,0); c.clip()
            const base = c.createLinearGradient(0,0,w,h)
            base.addColorStop(0,"#664899"); base.addColorStop(.55,"#443580"); base.addColorStop(1,"#303a7b")
            c.fillStyle=base; c.fillRect(0,0,w,h)
            const wave = c.createLinearGradient(0,0,w,h)
            wave.addColorStop(0,"#9c71df"); wave.addColorStop(.7,"#6550ab"); wave.addColorStop(1,"#5759a2")
            c.fillStyle=wave; c.beginPath(); c.moveTo(0,h*.76)
            c.bezierCurveTo(w*.34,h*.8,w*.42,h*.10,w*.65,0)
            c.lineTo(0,0); c.closePath(); c.fill()
            c.fillStyle="rgba(41,36,105,.43)"; c.beginPath(); c.moveTo(0,h*.35)
            c.bezierCurveTo(w*.27,h*.07,w*.49,h*.97,w*.76,h*.63)
            c.bezierCurveTo(w*.9,h*.46,w*.96,h*.44,w,h*.44)
            c.lineTo(w,h); c.lineTo(0,h); c.closePath(); c.fill()
        }
    }
    Rectangle {
        anchors.fill: parent; radius: video.radius; color: "#b08bf3"; opacity: .02
        SequentialAnimation on opacity {
            running: video.playing && video.visible; loops: Animation.Infinite
            NumberAnimation { to: .14; duration: 2050; easing.type: Easing.InOutSine }
            NumberAnimation { to: .02; duration: 2300; easing.type: Easing.InOutSine }
        }
    }
    CallAvatar {
        anchors.centerIn: parent; width: 64; height: width; disc: false; ink: "#c5b5ea"
        visible: !video.session.swapped || video.session.camera
    }
    CallIcon { anchors.centerIn: parent; visible: video.session.swapped && !video.session.camera; symbol: "video-off"; ink: "#d7caef"; width: 30; height: width }
    Text {
        x: 10; y: 8; text: video.session.sharing ? "Sharing preview" : video.session.swapped ? "You" : ""
        font.family: Theme.fontFamily; font.pixelSize: 12; color: "#f6f1ff"
    }
    Rectangle {
        anchors.right: parent.right; anchors.bottom: parent.bottom; anchors.margins: 7
        width: 64; height: 45; radius: 9; color: "#df25243c"; border.color: "#695c8b"
        CallAvatar { anchors.centerIn: parent; width: 34; height: width; visible: video.session.swapped || video.session.camera }
        CallIcon { anchors.centerIn: parent; width: 18; height: width; ink: Theme.muted; symbol: "video-off"; visible: !video.session.swapped && !video.session.camera }
    }
}
