import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

Dialog {
    id: dialog
    required property LivePhoneBridge live
    property string mode
    property var party: ({})
    property string deviceId: ""
    property string simId: ""
    readonly property var online: live.devices.filter(d => d.connected && d.canDial!==false)
    readonly property var chosen: online.find(d => d.id === deviceId)
    readonly property var lines: [{id:"",label:"Phone default"}].concat((chosen?.sim || []).map(s => ({
        id: String(s.id), label: "SIM " + (Number(s.slot)+1) + (s.carrier ? " · "+s.carrier : "")
    })))
    signal confirmed(string mode, var party)
    function choose(callMode, target) {
        mode=callMode; party=target
        deviceId=(online.find(d => d.selected) || online[0])?.id || ""
        simId=""; open()
    }
    width: Math.min(parent ? parent.width - 20 : 300, 320)
    implicitWidth: 320; padding: 16
    palette.windowText: "#f2edf8"; palette.text: "#f2edf8"; palette.buttonText: "#f2edf8"
    palette.window: "#2d2b3d"; palette.button: "#443c53"; palette.base: "#302c40"
    palette.highlight: "#795c91"; palette.highlightedText: "#ffffff"
    background: Rectangle { color: "#2d2b3d"; radius: 12; border.color: "#8b719f" }
    header: PhoneText { text: dialog.title; topPadding: 14; leftPadding: 16; font.pixelSize: 18; font.weight: Font.DemiBold }
    anchors.centerIn: parent; modal: true; title: "Place call"
    contentItem: ColumnLayout {
        spacing: 7
        Label { text: dialog.party.number || "" }
        Label { text: "Phone" }
        ComboBox {
            objectName: "outgoing-phone"; Layout.fillWidth: true; textRole: "label"; model: dialog.online
            currentIndex: dialog.online.findIndex(d => d.id===dialog.deviceId)
            onActivated: index => { dialog.deviceId=dialog.online[index].id; dialog.simId="" }
        }
        Label { text: "SIM" }
        ComboBox {
            objectName: "outgoing-sim"; Layout.fillWidth: true; textRole: "label"; model: dialog.lines
            currentIndex: dialog.lines.findIndex(s => s.id===dialog.simId)
            onActivated: index => dialog.simId=dialog.lines[index].id
        }
        Label { visible: !dialog.chosen; text: "Choose a connected phone with desktop calling enabled." }
        RowLayout {
            Item { Layout.fillWidth: true }
            Button { text: "Cancel"; onClicked: dialog.reject() }
            Button { objectName: "confirm-dial"; text: "Call"; enabled: !!dialog.chosen && dialog.lines.some(s => s.id===dialog.simId)
                onClicked: {
                    const target=Object.assign({},dialog.party,{deviceId:dialog.deviceId})
                    if(dialog.simId)target.simId=dialog.simId
                    dialog.accept(); dialog.confirmed(dialog.mode,target)
                } }
        }
    }
}
