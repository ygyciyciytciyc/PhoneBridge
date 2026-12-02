import QtQuick
import QtQuick.Layouts
import Quickshell
import qs.AttachedPanels
import qs.StatusbarApp.BarTheme

AttachedPanel {
    id: panel
    required property LivePhoneBridge live
    required property VoicemailStore library
    panelKey:"phonebridge-live"; managedFocus:false
    isOpen:!!live.current && live.connected && (PanelState.bar?.barEnabled ?? true)
    bodyWidth:410; bodyHeight:content.implicitHeight+PanelState.clockDrop+31
    property string customGreeting:""
    property bool mailOpen:false
    readonly property bool muted:call.hfpRef?!!live.desktop.muted:live.handsetMuted
    property bool keypadOpen:false
    property string automaticAttempt:""
    readonly property var call: live.current || ({})
    readonly property var allowed: (call.capabilities||[]).concat(call.hfpRef ? (live.desktop.capabilities||[]) : [])
    function has(op){return !call.protected && allowed.includes(op)}
    onCallChanged: if((call.id||"") !== panel.lastId){customGreeting="";mailOpen=false;choose.visible=false;keypadOpen=false;lastId=call.id||""}
    property string lastId:""
    readonly property string autoId: live.voicemailDelay>0 && live.calls.length===1 && live.incoming
        && call.automaticVoicemailEligible && has("voicemail") && ["DESKTOP_READY","DESKTOP_EXCLUSIVE"].includes(live.status.route)
        ? call.id : ""
    function voicemail(automatic) {
        const g=(!automatic && library.lookup(customGreeting)) || library.forNumber(call.number)
        live.control("voicemail",{asset:g.asset,beep:library.beepFor(g),seconds:library.prefs.seconds,automatic})
    }
    function arm() {
        autoAnswer.stop()
        if(!autoId || automaticAttempt===autoId)return
        const remaining=Number(call.createdAt)+live.voicemailDelay*1000-Date.now()
        if(remaining < -2000)return
        autoAnswer.interval=Math.max(100,remaining);autoAnswer.start()
    }
    onAutoIdChanged: arm()
    Connections {target:live;function onVoicemailDelayChanged(){panel.arm()}}
    Timer {id:autoAnswer;onTriggered:{if(panel.autoId && panel.automaticAttempt!==panel.autoId){
        panel.automaticAttempt=panel.autoId;panel.voicemail(true)
    }}}
    Connections {target:live;function onPresentationRequested(callId){
        if(panel.visible && panel.isOpen && panel.call.id===callId && panel.reveal>.05)
            live.send({op:"presented",payload:{callId}})
        else {panel.waiting=callId;paintCheck.restart()}
    }}
    property string waiting:""
    Timer {id:paintCheck;interval:45;onTriggered:{
        if(panel.visible && panel.isOpen && panel.reveal>.05 && panel.call.id===panel.waiting)
            live.send({op:"presented",payload:{callId:panel.waiting}})
    }}
    ColumnLayout {
        id:content;anchors.fill:parent;spacing:7
        RowLayout {Layout.fillWidth:true
            PhoneText {Layout.fillWidth:true;text:panel.call.provider==="cellular"?"Samsung Phone":(panel.call.provider||"");color:Theme.muted;font.pixelSize:12}
            PhoneText {text: (panel.call.state||"").replace(/_/g," ");color:Theme.primary;font.pixelSize:12} }
        PhoneText {Layout.fillWidth:true;text:panel.call.contactName || panel.call.number || "Unknown caller";font.pixelSize:21;font.weight:Font.DemiBold}
        Image {Layout.fillWidth:true;Layout.preferredHeight:visible?170:0;visible:live.videoId===panel.call.id && !!live.videoSource;source:visible?live.videoSource:"";cache:false;fillMode:Image.PreserveAspectFit}
        RowLayout {visible:!!live.upgradeId && live.upgradeId===panel.call.id;Layout.fillWidth:true
            CallButton {text:"Receive video";onClicked:live.control("video.accept")}
            CallButton {text:"Keep voice";onClicked:live.control("video.reject")}
        }
        Repeater {model:live.calls.length>1?live.calls:[];delegate:CallButton {required property var modelData;text:modelData.contactName||modelData.number||modelData.state;onClicked:live.selectedId=modelData.id}}
        RowLayout {Layout.fillWidth:true
            CallButton {Layout.fillWidth:true;visible:live.incoming && panel.has("answer");text:"Answer";symbol:"phone";fill:"#237952";onClicked:live.control("answer")}
            CallButton {visible:live.incoming && panel.has("answer.video");text:"Receive video";onClicked:live.control("answer",{receiveVideo:true})}
            CallButton {Layout.fillWidth:true;visible:live.incoming && panel.has("reject");text:"Decline";symbol:"decline";fill:"#a72f50";onClicked:live.control("reject")}
            CallButton {visible:live.incoming && panel.has("voicemail");text:panel.mailOpen?"⌃":"⌄";accessibleLabel:"Voicemail options";onClicked:{panel.mailOpen=!panel.mailOpen;choose.visible=false}}
            CallButton {Layout.fillWidth:true;visible:!live.incoming && panel.has("hangup");text:"End call";symbol:"decline";fill:"#a72f50";onClicked:live.control("hangup")}
            CallButton {visible:panel.call.state==="ACTIVE" && panel.has("hold");text:"Hold";onClicked:live.control("hold")}
            CallButton {visible:panel.call.state==="HOLDING" && panel.has("resume");text:"Resume";onClicked:live.control("resume")}
        }
        RowLayout {Layout.fillWidth:true;visible:live.incoming && panel.mailOpen && panel.has("voicemail")
            CallButton {Layout.fillWidth:true;text:"Send to voicemail";symbol:"voicemail";onClicked:panel.voicemail(false)}
            CallButton {text:"Greeting";onClicked:choose.visible=!choose.visible}
        }
        ColumnLayout {id:choose;visible:false;Layout.fillWidth:true
            Repeater {model:choose.visible?library.greetings:[];delegate:CallButton {required property var modelData;Layout.fillWidth:true;text:modelData.name;onClicked:{panel.customGreeting=modelData.id;choose.visible=false}}}
        }
        RowLayout {Layout.fillWidth:true;visible:panel.call.state==="ACTIVE"
            CallButton {visible:panel.has("mute");text:panel.muted?"Unmute":"Mute";onClicked:live.control("mute",{muted:!panel.muted})}
            CallButton {visible:panel.has("dtmf");text:"Keypad";onClicked:panel.keypadOpen=!panel.keypadOpen}
            CallButton {visible:panel.has("conference") && live.calls.length===2;text:"Merge";onClicked:live.control("conference",{otherId:live.calls.find(c=>c.id!==panel.call.id).id})}
            CallButton {visible:panel.has("video.request");text:"Request video";onClicked:live.control("video.request")}
        }
        GridLayout {visible:panel.keypadOpen && panel.call.state==="ACTIVE";columns:3;Layout.fillWidth:true
            Repeater {model:"123456789*0#".split("");delegate:CallButton {required property string modelData;Layout.fillWidth:true;text:modelData;onClicked:live.control("dtmf",{tone:modelData})}}
        }
        RowLayout {Layout.fillWidth:true;visible:!live.incoming && panel.call.provider==="cellular" && panel.call.state==="ACTIVE"
            CallButton {visible:!!panel.call.hfpRef;text:"Use phone";onClicked:live.control("transfer.phone")}
            CallButton {text:"Use desktop";onClicked:live.control("transfer.desktop")}
            CallButton {visible:!!panel.call.hfpRef;text:"Take over";onClicked:live.control("takeover")}
        }
        PhoneText {visible:!!live.message;text:live.message;color:Theme.muted;Layout.fillWidth:true}
    }
}
