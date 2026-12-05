import QtQuick
import QtQuick.Controls
import QtCore
import QtQuick.Layouts
import qs.StatusbarApp.BarTheme
ColumnLayout {
    id: page
    required property LivePhoneBridge live
    property string replyId:""
    property string replyAction:""
    Settings {
        id: draft
        category: "sms-composer"
        location: StandardPaths.writableLocation(StandardPaths.GenericDataLocation) + "/quickshell/phone-companion.ini"
        property string recipients: ""
        property string body: ""
    }
    property bool pending: false
    property string feedback: ""
    RowLayout {
        Layout.fillWidth: true
        PhoneText {text:"Messages";font.pixelSize:18;font.weight:Font.DemiBold;Layout.fillWidth:true}
        CallButton {text:"Compose SMS";objectName:"compose-sms";onClicked:{ page.feedback=""; composer.open() }}
    }
    Dialog {
        id: composer; title: "Compose SMS"; anchors.centerIn: Overlay.overlay; modal: true
        width: Math.min(410,page.width-8)
        closePolicy: page.pending ? Popup.NoAutoClose : Popup.CloseOnEscape
        contentItem: ColumnLayout {
            Label { text:"Recipients" }
            TextField { id: addresses; objectName:"sms-recipients"; Layout.fillWidth:true; maximumLength:1000
                placeholderText:"Phone numbers, separated by commas"; text:draft.recipients; onTextEdited:draft.recipients=text }
            Label { text:"Message" }
            ScrollView { Layout.fillWidth:true; Layout.preferredHeight:100
                TextArea { id:body;objectName:"sms-body";wrapMode:TextEdit.Wrap;text:draft.body;onTextChanged:{if(text.length>8000)remove(8000,length);draft.body=text} }
            }
            Label { Layout.fillWidth:true;wrapMode:Text.Wrap
                text:page.feedback || (!page.live.connected ? "Draft saved on this PC. Connect the phone to continue."
                    : !page.live.capabilities.smsDrafts ? "Enable Desktop SMS drafts in Companion → Messages on the phone."
                    : "The phone will show a notification to review and send this SMS.") }
            RowLayout {
                Button { text:"Close";enabled:!page.pending;onClicked:composer.close() }
                Button { text:page.pending ? "Sending draft…" : "Review on phone";objectName:"sms-review"
                    enabled:!page.pending && page.live.connected && !!page.live.capabilities.smsDrafts && !!draft.body.trim() && !!draft.recipients.trim()
                    onClicked:{page.pending=true;page.feedback="";page.live.send({op:"sms.compose",payload:{recipients:draft.recipients,body:draft.body}})}
                }
            }
        }
        Connections {
            target:page.live
            function onSmsDraftFinished(ok,reason) {
                page.pending=false
                page.feedback=ok ? "Draft ready. Tap the PhoneBridge notification on your phone." : (reason || "The phone could not receive this draft.")
            }
            function onConnectedChanged(){ if(!page.live.connected) page.pending=false }
        }
    }
    PhoneText {text:"Phone notifications";font.weight:Font.DemiBold}
    PhoneText {visible:!live.notices.length;text:live.connected?"No shared notifications":"PhoneBridge is disconnected";color:Theme.muted}
    ListView {Layout.fillWidth:true;Layout.fillHeight:true;clip:true;model:live.notices;spacing:8
        delegate:ColumnLayout {required property var modelData;id:note;width:ListView.view.width
            PhoneText {text:[note.modelData.deviceName,note.modelData.app].filter(Boolean).join(" · ");color:Theme.primary}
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
