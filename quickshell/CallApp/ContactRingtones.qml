import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import qs.StatusbarApp.BarTheme

ColumnLayout {
    id:view
    required property RingtoneAudio sound
    required property string number
    signal selected(string number)
    signal browse()
    signal back()
    readonly property var contact:sound.book.person(number)
    readonly property string file:sound.overrideFor(number)
    spacing:9
    RowLayout {
        Layout.fillWidth:true
        CallButton { implicitWidth:27;implicitHeight:27;symbol:"back";accessibleLabel:"Back";objectName:"tone-contact-back";onClicked:view.back() }
        PhoneText { Layout.fillWidth:true;text:"Contact ringtones";font.pixelSize:20;font.weight:Font.DemiBold }
    }
    ListView {
        Layout.fillWidth:true;Layout.fillHeight:true;clip:true;model:view.sound.book.contacts;spacing:2;ScrollBar.vertical:ScrollBar {}
        delegate:AbstractButton {
            id:row
            required property var modelData
            width:ListView.view.width;height:32;hoverEnabled:true;padding:0
            Accessible.name:modelData.name;objectName:"tone-contact-"+view.sound.book.key(modelData.number)
            onClicked:view.selected(modelData.number)
            background:Rectangle { radius:8;color:row.modelData.number===view.number?"#493a59":row.hovered?Theme.hover:"transparent";border.width:row.visualFocus?1:0;border.color:Theme.primary }
            contentItem:Item {
                RowLayout { anchors.fill:parent;anchors.leftMargin:8;anchors.rightMargin:8;spacing:8
                    ContactBadge { person:row.modelData;Layout.preferredWidth:24;Layout.preferredHeight:24 }
                    PhoneText { Layout.fillWidth:true;text:row.modelData.name }
                    PhoneText { text:view.sound.overrideFor(row.modelData.number)?"Custom":"Default";color:Theme.muted;font.pixelSize:11 }
                }
            }
        }
    }
    Rectangle { Layout.fillWidth:true;implicitHeight:1;color:"#474152" }
    PhoneText { Layout.fillWidth:true;text:view.contact?.name || view.number;font.weight:Font.DemiBold }
    RowLayout {
        Layout.fillWidth:true
        PhoneField { Layout.fillWidth:true;Layout.minimumWidth:30;implicitHeight:32;placeholderText:"Use the default ringtone";objectName:"contact-tone-path";text:view.file;onTextEdited:view.sound.assign(view.number,text) }
        CallButton { symbol:"folder";text:"Browse";implicitHeight:32;objectName:"contact-browse";onClicked:view.browse() }
    }
    RowLayout {
        Layout.fillWidth:true
        CallButton { text:"Use default";implicitHeight:29;enabled:!!view.file;objectName:"clear-contact-tone";onClicked:view.sound.assign(view.number,"") }
        Item { Layout.fillWidth:true }
        CallButton { symbol:view.sound.auditioning?"stop":"play";text:view.sound.auditioning?"Stop":"Preview";fill:"#614b7d";implicitHeight:29;objectName:"preview-contact-tone";enabled:!view.sound.session.voicemailStore.recording && (!!view.file || !["silent","phone"].includes(view.sound.prefs.source));onClicked:view.sound.preview(view.number) }
    }
    PhoneText { visible:!!view.sound.message;Layout.fillWidth:true;text:view.sound.message;color:Theme.primary;font.pixelSize:11 }
}
