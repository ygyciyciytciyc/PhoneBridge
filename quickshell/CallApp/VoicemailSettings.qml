import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import qs.StatusbarApp.BarTheme

ColumnLayout {
    id: view
    required property VoicemailStore library
    required property RingtoneAudio sound
    signal back()
    signal edit(string greetingId)
    property bool defaultsPage: false
    spacing: 9
    RowLayout {
        Layout.fillWidth: true; spacing: 9
        CallButton { implicitWidth: 29; implicitHeight: 28; symbol:"back"; accessibleLabel:"Back to settings"; objectName:"vm-back"; onClicked:view.back() }
        PhoneText { Layout.fillWidth: true; text:"Voicemail"; font.pixelSize:21; font.weight:Font.DemiBold }
        CallButton { visible:!view.defaultsPage; text:"New greeting"; symbol:"add"; fill:"#614980"; objectName:"vm-new"; onClicked:view.edit("") }
    }
    RowLayout {
        Layout.fillWidth: true; spacing: 5
        Repeater {
            model: ["Greetings","Caller defaults"]
            delegate: CallButton {
                required property string modelData
                required property int index
                text: modelData; implicitHeight: 30; active: view.defaultsPage === (index === 1)
                fill: active ? "#453552" : "#292737"; iconInk: Theme.primary
                objectName: index === 1 ? "vm-defaults" : "vm-library"
                onClicked: { if (view.sound.auditioning) view.sound.stop(); view.defaultsPage = index === 1 }
            }
        }
        Item { Layout.fillWidth: true }
    }
    VoicemailDefaults { visible: view.defaultsPage; Layout.fillWidth:true; Layout.fillHeight:true; library:view.library }
    ColumnLayout {
        visible: !view.defaultsPage; Layout.fillWidth: true; Layout.fillHeight: true; spacing: 7
        ListView {
            id: rows; Layout.fillWidth: true; Layout.fillHeight: true; clip: true; spacing: 4
            model: view.library.greetings; boundsBehavior: Flickable.StopAtBounds; ScrollBar.vertical: ScrollBar {}
            delegate: Rectangle {
                id: row
                required property var modelData
                width: rows.width; height: 48; radius: 9; color: "#292737"
                RowLayout {
                    anchors.fill: parent; anchors.leftMargin: 10; anchors.rightMargin: 8; spacing: 9
                    Rectangle {
                        implicitWidth:30; implicitHeight:30; radius:8; color:"#393044"
                        CallIcon { anchors.centerIn:parent; width:16; height:16; ink:Theme.primary; symbol:({mic:"mic",file:"music",tts:"speech"})[row.modelData.source] || "voicemail" }
                    }
                    ColumnLayout {
                        Layout.fillWidth:true; spacing:1
                        PhoneText { Layout.fillWidth:true; text:row.modelData.name; font.pixelSize:14; font.weight:Font.DemiBold }
                        PhoneText {
                            Layout.fillWidth:true; font.pixelSize:11; color:Theme.muted
                            text: (({mic:"Microphone",file:"Audio file",tts:"Text to speech"})[row.modelData.source] || "Greeting")
                                + " · " + view.library.book.duration(Math.max(1,Math.round(row.modelData.duration)))
                                + (view.library.prefs.globalId === row.modelData.id ? " · Global fallback" : "")
                        }
                    }
                    CallButton {
                        implicitWidth:32; implicitHeight:30
                        symbol:view.sound.previewAsset === row.modelData.asset ? "stop" : "play"; enabled:!view.library.recording
                        accessibleLabel: (symbol === "stop" ? "Stop " : "Preview ") + row.modelData.name
                        objectName:"vm-preview-"+row.modelData.id
                        onClicked:view.sound.previewGreeting(view.library.playback(row.modelData))
                    }
                    CallButton {
                        visible: row.modelData.id !== "generic"; implicitWidth:32; implicitHeight:30
                        symbol:"edit"; accessibleLabel:"Edit "+row.modelData.name; objectName:"vm-edit-"+row.modelData.id
                        onClicked:view.edit(row.modelData.id)
                    }
                }
            }
        }
        Rectangle { Layout.fillWidth:true; height:1; color:"#484052" }
        RowLayout {
            Layout.fillWidth:true; spacing:7
            PhoneText { text:"Recording limit"; font.weight:Font.Medium }
            PhoneField {
                id:limit; Layout.preferredWidth:55; implicitHeight:30; maximumLength:3
                horizontalAlignment:TextInput.AlignHCenter; leftPadding:3; rightPadding:3
                text:String(view.library.prefs.seconds); Accessible.name:"Maximum microphone recording duration in seconds"
                validator:IntValidator {bottom:1;top:600}
                inputMethodHints:Qt.ImhDigitsOnly; objectName:"vm-seconds"
                onTextEdited:if (acceptableInput) view.library.setSeconds(Number(text))
                onEditingFinished:text=String(view.library.prefs.seconds)
            }
            PhoneText { text:"sec"; color:Theme.muted }
            Item { Layout.fillWidth:true }
            CallButton {
                text:"Beep after greeting"; symbol:view.library.prefs.beep ? "check" : "minus"; active:view.library.prefs.beep
                implicitHeight:31; objectName:"vm-beep"; Accessible.role:Accessible.CheckBox; Accessible.checked:active
                onClicked:view.library.write({beep:!view.library.prefs.beep})
            }
        }
        PhoneText {
            visible: !!view.sound.message && (view.sound.auditioning || view.sound.message.includes("could not play"))
            Layout.fillWidth:true; text:view.sound.message; font.pixelSize:11; color:Theme.muted
        }
    }
}
