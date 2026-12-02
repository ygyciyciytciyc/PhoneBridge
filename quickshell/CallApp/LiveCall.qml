import QtQuick
import QtQuick.Layouts
import qs.StatusbarApp.BarTheme

ColumnLayout {
    id: live
    required property var session
    readonly property bool carrier: session instanceof BridgeCallCard
    property bool playing: true
    readonly property bool video: session.liveMode === "video"
    spacing: 10
    Item {
        visible: !live.video
        Layout.fillWidth: true; implicitHeight: portrait.implicitHeight
        ColumnLayout {
            id: portrait; width: parent.width
            anchors.horizontalCenter: parent.horizontalCenter; spacing: 4
            CallAvatar { Layout.alignment: Qt.AlignHCenter; Layout.preferredWidth: 59; Layout.preferredHeight: 59 }
            Text { Layout.fillWidth: true; horizontalAlignment: Text.AlignHCenter; elide: Text.ElideRight; textFormat: Text.PlainText; text: live.session.contact; color: Theme.on_background; font.family: Theme.fontFamily; font.pixelSize: 20; font.weight: Font.DemiBold }
            Text { Layout.alignment: Qt.AlignHCenter; text: live.session.elapsed; color: Theme.muted; font.family: Theme.fontFamily; font.pixelSize: 13; font.features: {"tnum":1} }
            CallMotion {
                Layout.alignment: Qt.AlignHCenter; kind: "live-voice"; animate: live.playing && !live.session.muted
                accent: live.session.muted ? Theme.muted : "#54dca6"; opacity: live.session.muted ? .45 : 1
            }
        }
    }
    Loader {
        Layout.fillWidth: true; Layout.preferredHeight: 141; visible: live.video
        active: live.video
        sourceComponent: live.carrier ? incomingVideo : previewVideo
    }
    Component { id: previewVideo; CallVideo { session: live.session; playing: live.playing } }
    Component { id: incomingVideo; Rectangle {
        color: Theme.surface_container_high; radius: 12
        Image { anchors.fill: parent; source:live.carrier ? live.session.videoSource : ""; fillMode: Image.PreserveAspectFit; cache:false }
        CallButton { anchors.centerIn:parent; visible:live.carrier && !live.session.videoSource
            enabled:live.carrier && live.session.has("video.display.start")
            text:enabled ? "Show caller on PC" : "Waiting for carrier video"
            onClicked:live.session.send("video.display.start") }
    }}
    RowLayout {
        Layout.fillWidth: true; visible: live.video; spacing: 9
        Text { Layout.fillWidth: true; elide: Text.ElideRight; textFormat: Text.PlainText; text: live.session.contact; font.family: Theme.fontFamily; font.pixelSize: 17; font.weight: Font.DemiBold; color: Theme.on_background }
        Text { text: live.session.elapsed; font.family: Theme.fontFamily; font.pixelSize: 13; color: Theme.muted; font.features: {"tnum":1} }
        Row {
            spacing: 3
            visible: !live.carrier
            Repeater {
                model: 4
                delegate: Rectangle {
                    id: signalBar
                    required property int index
                    width: 3; height: 5+index*3; y: 14-height; radius: 1.5; color: "#6bd9a7"
                    SequentialAnimation on opacity {
                        running: live.playing && live.video && signalBar.index > 1; loops: Animation.Infinite
                        NumberAnimation { to: .36; duration: 430 + signalBar.index*73; easing.type: Easing.InOutSine }
                        NumberAnimation { to: 1; duration: 570 + signalBar.index*42; easing.type: Easing.InOutSine }
                    }
                }
            }
        }
    }
    RowLayout {
        Layout.fillWidth: true; spacing: 6
        Repeater {
            model: live.video ? ["mute","camera","share","layout","more"] : ["mute","speaker","keypad","video","more"]
            delegate: CallButton {
                required property string modelData
                Layout.fillWidth: true; Layout.preferredWidth: 1
                enabled: !live.carrier || live.session.canControl(modelData)
                vertical: true; objectName: "control-" + modelData
                symbol: {
                    if (modelData === "mute") return live.session.muted ? "mic-off" : "mic"
                    if (modelData === "camera") return live.session.camera ? "video" : "video-off"
                    return modelData
                }
                text: ({mute: live.session.muted ? "Unmute" : "Mute", speaker:"Speaker", keypad:"Keypad", video:"Video",
                        camera:"Camera", share:"Share", layout:"Layout", more:"More"})[modelData]
                active: ({mute:live.session.muted, speaker:live.session.speaker, camera:!live.session.camera,
                          share:live.session.sharing, layout:live.session.swapped, keypad:live.session.toolsPage === "keypad",
                          more:live.session.toolsPage === "more"})[modelData] ?? false
                iconInk: active ? Theme.primary : Theme.on_background
                onClicked: live.session.control(modelData)
            }
        }
    }
    ColumnLayout {
        visible: live.session.toolsPage === "keypad"; Layout.fillWidth: true; spacing: 4
        RowLayout {
            Layout.fillWidth: true
            Text { Layout.fillWidth: true; text: live.session.digits || "Keypad"; color: Theme.on_background; font.family: Theme.fontFamily; font.pixelSize: 15; elide: Text.ElideLeft }
            CallButton { implicitWidth: 31; implicitHeight: 25; symbol: "backspace"; accessibleLabel: "Delete last digit"; onClicked: live.session.digits = live.session.digits.slice(0,-1) }
        }
        GridLayout {
            columns: 3; columnSpacing: 4; rowSpacing: 3; Layout.fillWidth: true
            Repeater {
                model: ["1","2","3","4","5","6","7","8","9","*","0","#"]
                delegate: CallButton {
                    required property string modelData
                    text: modelData; implicitHeight: 26; Layout.fillWidth: true
                    onClicked: { if (live.carrier) live.session.tone(modelData); else if (live.session.digits.length < 36) live.session.digits += modelData }
                }
            }
        }
    }
    RowLayout {
        visible: live.session.toolsPage === "more"; Layout.fillWidth: true; spacing: 7
        CallButton {
            enabled: !live.carrier || live.session.canControl(live.video ? "voice" : "video"); Layout.fillWidth: true; symbol: live.video ? "phone" : "video"; text: live.video ? "Switch to voice" : "Request video"
            onClicked: live.session.control(live.video ? "voice" : "video")
        }
        CallButton { Layout.fillWidth: true; symbol: "minus"; text: "Minimize"; onClicked: live.session.fold() }
    }
    RowLayout {
        Layout.fillWidth:true; visible:live.carrier && live.session.toolsPage==="more"
        CallButton {visible:live.carrier && live.session.has("transfer.desktop");text:"Use PC audio";onClicked:live.session.send("transfer.desktop")}
        CallButton {visible:live.carrier && live.session.call.audioRoute==="desktop" && live.session.has("transfer.phone");text:"Use phone audio";onClicked:live.session.send("transfer.phone")}
        CallButton {visible:live.carrier && live.session.has("hold");text:"Hold";onClicked:live.session.send("hold")}
        CallButton {visible:live.carrier && live.session.has("resume");text:"Resume";onClicked:live.session.send("resume")}
        CallButton {visible:live.carrier && live.session.has("conference") && live.session.live.calls.length===2;text:"Merge";onClicked:live.session.send("conference",{otherId:live.session.live.calls.find(c=>c.id!==live.session.callId).id})}
        CallButton {visible:live.carrier && live.session.has("video.display.stop");text:"Return video to phone";onClicked:live.session.send("video.display.stop")}
    }
    CallButton {
        enabled: !live.carrier || live.session.has("hangup")
        Layout.fillWidth: true; implicitHeight: 39; objectName: "end-live"
        text: "End call"; symbol: "end"; fill: "#b6374c"
        onClicked: live.session.endCall()
    }
}
