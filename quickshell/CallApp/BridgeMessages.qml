import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import qs.StatusbarApp.BarTheme
ColumnLayout {
    id: page
    required property LivePhoneBridge live
    property string replyId:""
    property string replyAction:""
    PhoneText {text:"Phone notifications";font.pixelSize:18;font.weight:Font.DemiBold}
    PhoneText {visible:!live.notices.length;text:live.connected?"No shared notifications":"PhoneBridge is disconnected";color:Theme.muted}
    ListView {Layout.fillWidth:true;Layout.fillHeight:true;clip:true;model:live.notices;spacing:8
        delegate:ColumnLayout {required property var modelData;id:note;width:ListView.view.width
            PhoneText {text:note.modelData.app||"";color:Theme.primary}
            PhoneText {text:note.modelData.title||"Notification";Layout.fillWidth:true;font.weight:Font.DemiBold}
            PhoneText {text:note.modelData.text||"";Layout.fillWidth:true;wrapMode:Text.WordWrap}
            Flow {Layout.fillWidth:true;spacing:4
                Repeater {model:note.modelData.actions||[];delegate:CallButton {required property var modelData;text:modelData.label;onClicked:{
                    if(modelData.reply){page.replyId=note.modelData.id;page.replyAction=modelData.id;reply.text=""}
                    else live.action("notification.action",{id:note.modelData.id,action:modelData.id})
                }}}
                CallButton {visible:note.modelData.dismissible;text:"Dismiss";onClicked:live.action("notification.dismiss",{id:note.modelData.id})}
            }
        }
    }
    RowLayout {visible:!!page.replyId;Layout.fillWidth:true
        TextField {id:reply;Layout.fillWidth:true;placeholderText:"Reply"}
        CallButton {text:"Send";enabled:!!reply.text.trim();onClicked:{live.action("notification.reply",{id:page.replyId,action:page.replyAction,text:reply.text});page.replyId=""}}
    }
}
