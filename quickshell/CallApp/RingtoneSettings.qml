import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import qs.StatusbarApp.BarTheme

ColumnLayout {
    id:view
    required property RingtoneAudio sound
    signal back()
    signal browse()
    signal manageContacts()
    readonly property bool wide: width >= 585
    spacing: 8

    component Caption: PhoneText { font.pixelSize:12; color:Theme.muted }
    component Option: AbstractButton {
        id: opt
        required property string prefKey
        required property string title
        required property RingtoneAudio audio
        implicitHeight:28; Layout.fillWidth:true; padding:0; hoverEnabled:true
        Accessible.role:Accessible.CheckBox; Accessible.name:title; Accessible.checked:!!audio.prefs[prefKey]
        objectName:"option-"+prefKey
        onClicked:audio.setPref(prefKey,!audio.prefs[prefKey])
        background:Rectangle { radius:6; color:opt.visualFocus || opt.hovered ? Theme.hover : "transparent" }
        contentItem:Item {
            RowLayout {
                anchors.fill:parent; spacing:8
                Rectangle {
                    implicitWidth:16; implicitHeight:16; radius:5
                    color:opt.audio.prefs[opt.prefKey] ? "#775b9c" : "#29283b"; border.color:opt.audio.prefs[opt.prefKey] ? Theme.primary : "#656078"
                    CallIcon { anchors.centerIn:parent; visible:!!opt.audio.prefs[opt.prefKey];width:12;height:12;symbol:"check" }
                }
                PhoneText { text:opt.title; Layout.fillWidth:true; font.pixelSize:12 }
            }
        }
        HoverHandler { cursorShape:Qt.PointingHandCursor }
    }
    component Level: Slider {
        id: control
        Layout.fillWidth:true; implicitHeight:20; from:0; stepSize:1; padding:2
        background:Rectangle {
            x:control.leftPadding; y:control.topPadding+(control.availableHeight-height)/2
            width:control.availableWidth; height:4; radius:2; color:"#474256"
            Rectangle { width:parent.width*control.visualPosition; height:parent.height; radius:2; color:Theme.primary }
        }
        handle:Rectangle {
            x:control.leftPadding+control.visualPosition*(control.availableWidth-width); y:control.topPadding+(control.availableHeight-height)/2
            width:13;height:13;radius:7;color:control.pressed?"#efe4ff":"#c5a5f2"
            border.width:control.visualFocus?2:0;border.color:"#ffffff"
        }
    }
    RowLayout {
        Layout.fillWidth:true; spacing:8
        CallButton { symbol:"back"; accessibleLabel:"Back to settings"; implicitWidth:28;implicitHeight:28;objectName:"ring-back";onClicked:view.back() }
        PhoneText { Layout.fillWidth:true;text:"Ringtone & sound";font.pixelSize:21;font.weight:Font.DemiBold }
        CallButton {
            symbol:view.sound.auditioning?"stop":"play";text:view.sound.auditioning?"Stop":"Preview";fill:"#614b7d";implicitHeight:30;objectName:"preview-tone"
            enabled:!view.sound.session.voicemailStore.recording && !view.sound.quietProfile
            onClicked:view.sound.preview("")
        }
    }
    Flickable {
        id:scroll; Layout.fillWidth:true; Layout.fillHeight:true; contentWidth:width;contentHeight:settings.implicitHeight
        clip:true;boundsBehavior:Flickable.StopAtBounds; ScrollBar.vertical:ScrollBar {}
        GridLayout {
            id:settings; width:scroll.width-8; columns:view.wide?2:1;columnSpacing:17;rowSpacing:10
            ColumnLayout {
                Layout.alignment:Qt.AlignTop; Layout.preferredWidth:view.wide?222:1;Layout.fillWidth:!view.wide;spacing:4
                Caption { text:"Ringtone source";Layout.bottomMargin:2 }
                Repeater {
                    model:view.sound.sources
                    delegate:AbstractButton {
                        id:src
                        required property var modelData
                        readonly property bool chosen:view.sound.prefs.source===modelData.key
                        Layout.fillWidth:true;implicitHeight:44;padding:0;hoverEnabled:true
                        Accessible.role:Accessible.RadioButton;Accessible.name:modelData.name;Accessible.checked:chosen
                        objectName:"source-"+modelData.key;onClicked:view.sound.setPref("source",modelData.key)
                        background:Rectangle { radius:9;color:src.chosen?"#44354f":src.hovered?"#343043":"#2a293c";border.color:src.chosen||src.visualFocus?"#9a77b7":"#3e3a4d" }
                        contentItem:Item {
                            RowLayout {
                                anchors.fill:parent;anchors.leftMargin:10;anchors.rightMargin:10;spacing:8
                                CallIcon { symbol:src.modelData.icon;ink:src.chosen?Theme.primary:Theme.muted;Layout.preferredWidth:16;Layout.preferredHeight:16 }
                                ColumnLayout {
                                    Layout.fillWidth:true;spacing:1
                                    PhoneText { Layout.fillWidth:true;text:src.modelData.name;font.pixelSize:13;font.weight:Font.DemiBold }
                                    Caption { Layout.fillWidth:true;text:src.modelData.caption;font.pixelSize:11 }
                                }
                                Rectangle { implicitWidth:13;implicitHeight:13;radius:7;color:"transparent";border.color:src.chosen?Theme.primary:"#827a91"
                                    Rectangle { anchors.centerIn:parent;width:7;height:7;radius:4;color:Theme.primary;visible:src.chosen } }
                            }
                        }
                        HoverHandler { cursorShape:Qt.PointingHandCursor }
                    }
                }
            }
            ColumnLayout {
                Layout.fillWidth:true;Layout.preferredWidth:330;Layout.alignment:Qt.AlignTop;spacing:6
                PhoneText {
                    visible:view.sound.prefs.source==="phone" || view.sound.prefs.source==="silent"
                    Layout.fillWidth:true; wrapMode:Text.Wrap;elide:Text.ElideNone;color:Theme.muted
                    text:view.sound.prefs.source==="phone"?(view.sound.sharedTone ? "Using the ringtone shared by your phone." : "Waiting for a ringtone from your phone."):"Incoming calls and call sounds are silent."
                }
                ColumnLayout {
                    visible:view.sound.prefs.source==="local";Layout.fillWidth:true;spacing:4
                    Caption { text:"Local audio file" }
                    RowLayout {
                        Layout.fillWidth:true;spacing:4
                        PhoneField { id:path;Layout.fillWidth:true;Layout.minimumWidth:30;implicitHeight:31;placeholderText:"Path to an audio file";objectName:"ring-path";text:view.sound.prefs.localPath;onTextEdited:view.sound.setPref("localPath",text) }
                        CallButton { implicitHeight:31;symbol:"folder";text:"Browse";objectName:"browse-ring";onClicked:view.browse() }
                    }
                }
                ColumnLayout {
                    visible:view.sound.prefs.source==="pear";Layout.fillWidth:true;spacing:4
                    Caption { text:"Song or playlist URL" }
                    PhoneField { Layout.fillWidth:true;implicitHeight:31;placeholderText:"https://music.youtube.com/…";objectName:"pear-url";text:view.sound.prefs.pearUrl;onTextEdited:view.sound.setPref("pearUrl",text);onAccepted:view.sound.prepare() }
                    RowLayout {
                        CallButton { implicitHeight:26;text:"Use current Pear track";symbol:"disc";iconSize:13;objectName:"pear-current";onClicked:view.sound.usePearTrack() }
                        CallButton { implicitHeight:26;text:"Search"; onClicked:pearSearch.visible=!pearSearch.visible }
                        CallButton { implicitHeight:26;text:"Prepare";objectName:"pear-prepare";enabled:!!view.sound.prefs.pearUrl.trim();onClicked:view.sound.prepare() }
                    }
                    RowLayout {
                        Caption { Layout.fillWidth:true;text:"Start at" }
                        PhoneText { text:Math.floor(view.sound.prefs.start/60)+":"+String(view.sound.prefs.start%60).padStart(2,"0");font.features:{"tnum":1} }
                    }
                    ColumnLayout {
                        id: pearSearch; visible:false; Layout.fillWidth:true; spacing:3
                        PhoneField { id:pearQuery; Layout.fillWidth:true; implicitHeight:28; placeholderText:"Search Pear tracks"; onAccepted:view.sound.searchPear(text) }
                        Repeater {
                            model:view.sound.pearResults.slice(0,3)
                            delegate: CallButton {
                                required property var modelData
                                Layout.fillWidth:true; implicitHeight:27; text:modelData.title
                                onClicked:{view.sound.setPref("pearUrl",modelData.url);view.sound.pearResults=[];pearSearch.visible=false;view.sound.prepare()}
                            }
                        }
                    }
                    Level { to:4 * 60;value:view.sound.prefs.start;Accessible.name:"Pear start time in seconds";objectName:"start-slider";onMoved:view.sound.setPref("start",Math.round(value)) }
                    Caption { Layout.fillWidth:true;wrapMode:Text.Wrap;elide:Text.ElideNone;text:view.sound.prepMessage || "Fallback · Built-in ringtone";font.pixelSize:11 }
                }
                ColumnLayout {
                    visible:view.sound.prefs.source!=="silent";Layout.fillWidth:true;spacing:3
                    Rectangle { visible:["pear","local","phone"].includes(view.sound.prefs.source);Layout.fillWidth:true;implicitHeight:1;color:"#474152";Layout.topMargin:3;Layout.bottomMargin:3 }
                    RowLayout {
                        PhoneText { Layout.fillWidth:true;text:"Ringtone volume";font.weight:Font.DemiBold }
                        PhoneText { text:view.sound.prefs.volume+"%";font.features:{"tnum":1};color:Theme.primary }
                    }
                    Level { to:100;value:view.sound.prefs.volume;Accessible.name:"Ringtone volume";objectName:"volume-slider";onMoved:view.sound.setPref("volume",Math.round(value)) }
                    Caption { text:"Ring through";Layout.topMargin:4 }
                    Flow {
                        Layout.fillWidth:true;spacing:4
                        Repeater {
                            model:[{k:"auto",label:"Automatic"},{k:"headphones",label:"Headphones"},{k:"speakers",label:"Speakers"},{k:"both",label:"Both"}]
                            delegate:CallButton {
                                required property var modelData
                                implicitHeight:26;text:modelData.label;active:view.sound.prefs.output===modelData.k;iconInk:Theme.primary
                                fill:active?"#574469":"#302f43";objectName:"route-"+modelData.k;onClicked:view.sound.setPref("output",modelData.k)
                            }
                        }
                    }
                    Option { audio:view.sound;prefKey:"fade";title:"Gradually increase ringtone volume" }
                    RowLayout {
                        Layout.fillWidth:true;spacing:3
                        Option { audio:view.sound;prefKey:"contacts";title:"Respect individual contact ringtones" }
                        CallButton { implicitWidth:28;implicitHeight:25;symbol:"chevron";iconSize:13;accessibleLabel:"Manage contact ringtones";objectName:"manage-ringtones";onClicked:view.manageContacts() }
                    }
                }
                Rectangle { Layout.fillWidth:true;implicitHeight:1;color:"#474152";Layout.topMargin:3 }
                Caption { text:"Media playback" }
                Option { audio:view.sound;prefKey:"pause";title:"Pause music during calls" }
                Option { audio:view.sound;prefKey:"resume";title:"Resume music after calls" }
            }
        }
    }
    Caption {
        visible:!!view.sound.message;Layout.fillWidth:true;wrapMode:Text.Wrap;maximumLineCount:2
        text:view.sound.message;color:Theme.primary;font.pixelSize:11
    }
}
