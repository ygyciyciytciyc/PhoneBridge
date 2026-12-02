import QtQuick
import QtQuick.Layouts
import qs.StatusbarApp.BarTheme

ColumnLayout {
    required property LivePhoneBridge live
    spacing:9
    PhoneText {text:"Voicemail";font.pixelSize:20;font.weight:Font.DemiBold}
    PhoneText {visible:!live.mailbox.length;text:"No recorded messages";color:Theme.muted}
    ListView {
        Layout.fillWidth:true;Layout.fillHeight:true;clip:true;spacing:7
        model:live.mailbox
        delegate:RowLayout {
            required property var modelData
            width:ListView.view.width
            ColumnLayout {Layout.fillWidth:true
                PhoneText {text:modelData.name||modelData.number||"Unknown caller"}
                PhoneText {text:new Date(modelData.at).toLocaleString()+" · "+modelData.seconds+" s";font.pixelSize:12;color:Theme.muted}
            }
            CallButton {text:"Listen";onClicked:live.send({op:"mailbox.play",payload:{id:modelData.id}})}
        }
    }
    CallButton {visible:live.mailbox.length>0;text:"Stop playback";onClicked:live.send({op:"mailbox.stop"})}
    onVisibleChanged:if(!visible && live)live.send({op:"mailbox.stop"})
}
