import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import Quickshell.Wayland
import qs.AttachedPanels
import qs.StatusbarApp.BarTheme

AttachedPanel {
    id: phone
    required property CallSession session
    required property PhoneBook book
    required property RingtoneAudio sound
    required property LivePhoneBridge live
    Connections { target: phone.live; function onConnectedChanged() {if(phone.live.connected){phone.selectedNumber="";phone.selectedName=""}} }
    property string editingContact: ""
    property string contactReturn: "ringtone"
    property string fileReturn: "ringtone"
    function openContactTones(number,previous) {
        editingContact=book.person(number)?.number || book.contacts[0]?.number || ""; contactReturn=previous; page="contact-tones"
    }
    function chooseFile(previous, path) {
        fileReturn=previous
        fileBrowser.openAt(previous==="greeting-editor" ? path : previous==="contact-tones" ? sound.overrideFor(editingContact) : sound.prefs.localPath)
        page="tone-files"
    }
    function leaveAudition() { if (sound.auditioning) { sound.stop(); sound.message="" } }
    readonly property bool editingGreeting: page === "greeting-editor" || (page === "tone-files" && fileReturn === "greeting-editor")
    onEditingGreetingChanged: if (!editingGreeting) greetingEditor.release()
    onPageChanged: leaveAudition()
    Connections { target:phone; function onIsOpenChanged() { if(phone.isOpen && phone.page === "keypad") keypad.resetDraft(); if(!phone.isOpen) { phone.leaveAudition(); if (phone.editingGreeting) phone.page = "voicemail-settings" } } }
    property string page: "keypad"
    property string selectedNumber: ""
    property string selectedName: ""
    property string shownReminder: ""
    property var due: null
    readonly property var party: book.target(selectedNumber, selectedName)
    readonly property bool narrow: width < 620
    panelKey: "phone-companion"
    readonly property bool wideSettings: ["voicemail-settings","greeting-editor"].includes(page)
    bodyWidth: page === "ringtone" || wideSettings ? 872 : 718
    bodyHeight: wideSettings ? 530 : page === "ringtone" ? ({pear: 565, local: 463})[sound.prefs.source] ?? 426 : 426
    WlrLayershell.keyboardFocus: WlrKeyboardFocus.OnDemand
    signal dialRequested(string mode, var party)
    signal ringRequested(var party)
    function dial(mode, number, name) {
        if (book.dialable(number)) dialRequested(mode,book.target(number,name || (book.key(number) === book.key(selectedNumber) ? selectedName : "")))
    }
    function quick(number, name) { selectedNumber = number; selectedName = name || ""; page = "quick" }
    function startAdd(number) {
        addName.text = ""; addNumber.text = number; page = "add"
        Qt.callLater(() => addName.forceActiveFocus())
    }
    function saveContact() {
        if (!book.saveContact(addName.text, addNumber.text)) return
        selectedNumber = addNumber.text; selectedName = addName.text; contactView.search = ""; page = "contacts"
    }
    function checkReminders() {
        const next = book.reminders.find(r => r.at <= Date.now())
        due = next || null
        if (!next || next.id === shownReminder || session.hasCard || PanelState.current) return
        shownReminder = next.id; quick(next.number,next.name); open()
    }
    Timer { interval: 1000; repeat: true; running: phone.book.reminders.length > 0; onTriggered: phone.checkReminders() }
    Connections { target: phone.book; function onRemindersChanged() { Qt.callLater(phone.checkReminders) } }

    ColumnLayout {
        anchors.fill: parent; spacing: 10
        RowLayout {
            Layout.fillWidth: true; spacing: 10
            Rectangle {
                implicitWidth: 33; implicitHeight: 33; radius: 11; color: "#443851"
                CallIcon { anchors.centerIn: parent; width: 18; height: width; symbol: "device"; ink: "#d8bcff" }
            }
            PhoneText { Layout.fillWidth: true; text: "Phone companion"; font.pixelSize: 20; font.weight: Font.DemiBold }
            CallButton { implicitHeight: 28; text: phone.live.connected?"Connected":"Pair phone"; symbol:"device"; onClicked:{phone.page="bridge";if(!phone.live.connected)phone.live.pair()} }
            CallButton { implicitHeight: 28; symbol: "layout"; text: "Call previews"; iconSize: 13; iconInk: Theme.primary; objectName: "open-previews"; onClicked: PanelState.show("call-picker") }
            CallButton { implicitWidth: 27; implicitHeight: 27; symbol: "close"; iconSize: 15; fill: "transparent"; objectName: "close-companion"; accessibleLabel: "Close phone companion"; onClicked: phone.close() }
        }
        Rectangle { Layout.fillWidth: true; implicitHeight: 1; color: "#484355" }
        PhoneText {Layout.fillWidth:true;visible:!!phone.live.message && phone.page!=="bridge";text:phone.live.message;color:Theme.muted}
        RowLayout {
            visible: !!phone.due; Layout.fillWidth: true; spacing: 7
            CallIcon { symbol: "calendar"; ink: Theme.primary; Layout.preferredWidth: 16; Layout.preferredHeight: 16 }
            PhoneText { Layout.fillWidth: true; text: phone.due ? "Call reminder · " + (phone.due.name || phone.due.number) : "" }
            CallButton {
                text: "Call"; implicitHeight: 26; symbol: "phone"; fill: "#237952"; enabled: !phone.session.hasCard
                onClicked: { const r = phone.due; phone.book.removeReminder(r.id); phone.dial("voice",r.number,r.name) }
            }
            CallButton { implicitWidth: 25; implicitHeight: 25; symbol: "close"; accessibleLabel: "Dismiss reminder"; onClicked: phone.book.removeReminder(phone.due.id) }
        }
        Item {
            id: panes; Layout.fillWidth: true; Layout.fillHeight: true
            readonly property int gutter: phone.narrow ? 8 : 15
            ColumnLayout {
                id: sidebar
                anchors.left: parent.left; anchors.top: parent.top; anchors.bottom: parent.bottom
                width: phone.narrow ? 36 : 131; spacing: 4
                Repeater {
                    model: [{key:"recents",label:"Recents",icon:"history"},{key:"contacts",label:"Contacts",icon:"contacts"},
                            {key:"keypad",label:"Keypad",icon:"keypad"},{key:"voicemail",label:"Voicemail",icon:"voicemail"},{key:"messages",label:"Messages",icon:"chat"},{key:"settings",label:"Settings",icon:"settings"}]
                    delegate: AbstractButton {
                        id: nav
                        required property var modelData
                        readonly property bool current: phone.page === modelData.key || (modelData.key === "settings" && ["ringtone","contact-tones","tone-files","voicemail-settings","greeting-editor"].includes(phone.page)) || (modelData.key === "contacts" && (phone.page === "quick" || phone.page === "add"))
                        Layout.fillWidth: true; implicitHeight: 35; padding: 0; hoverEnabled: true
                        Accessible.name: modelData.label; Accessible.role: Accessible.PageTab
                        objectName: "nav-" + modelData.key
                        onClicked: { if (modelData.key === "recents") { recentView.search = ""; recentView.filter = "All" }; phone.page = modelData.key }
                        background: Rectangle {
                            radius: 9; border.width: nav.current || nav.visualFocus ? 1 : 0
                            border.color: nav.visualFocus ? Theme.primary : "#6c557f"
                            gradient: Gradient {
                                orientation: Gradient.Horizontal
                                GradientStop { position: 0; color: nav.current ? "#58426e" : nav.hovered ? "#393548" : "transparent" }
                                GradientStop { position: 1; color: nav.current ? "#443551" : nav.hovered ? "#332f40" : "transparent" }
                            }
                        }
                        contentItem: Item {
                            RowLayout {
                                anchors.fill: parent; anchors.leftMargin: phone.narrow ? 9 : 11; anchors.rightMargin: 7; spacing: 9
                                CallIcon { Layout.preferredWidth: 17; Layout.preferredHeight: 17; symbol: nav.modelData.icon; ink: nav.current ? "#ebd9ff" : Theme.muted }
                                PhoneText { visible: !phone.narrow; Layout.fillWidth: true; text: nav.modelData.label; font.weight: nav.current ? Font.DemiBold : Font.Normal }
                            }
                        }
                        ToolTip.visible: phone.narrow && hovered; ToolTip.text: modelData.label
                        HoverHandler { cursorShape: Qt.PointingHandCursor }
                    }
                }
                Item { Layout.fillHeight: true }
                RowLayout {
                    Layout.fillWidth: true; spacing: 7
                    Rectangle {
                        implicitWidth: 27; implicitHeight: 32; color: "#343044"; radius: 8
                        CallIcon { anchors.centerIn: parent; width: 15; height: 19; symbol: "device"; ink: Theme.muted }
                    }
                    ColumnLayout {
                        visible: !phone.narrow; Layout.fillWidth: true; spacing: 1
                        PhoneText { text: "Galaxy S26 Ultra"; font.pixelSize: 12; font.weight: Font.Medium }
                        PhoneText { text: "Local preview"; font.pixelSize: 11; color: Theme.primary }
                    }
                }
            }
            Rectangle { id: sidebarEdge; x: sidebar.width + panes.gutter; width: 1; height: parent.height; color: "#454153" }
            Item {
                anchors.left: sidebarEdge.right; anchors.leftMargin: panes.gutter
                anchors.right: parent.right; anchors.top: parent.top; anchors.bottom: parent.bottom
                ColumnLayout {
                    anchors.fill:parent;visible:phone.page==="settings";spacing:12
                    PhoneText { text:"Settings";font.pixelSize:21;font.weight:Font.DemiBold }
                    Repeater {
                        model: [
                            {page:"ringtone",label:"Ringtone",icon:"bell"},
                            {page:"voicemail-settings",label:"Voicemail",icon:"voicemail"}
                        ]
                        delegate: AbstractButton {
                            id: setting
                            required property var modelData
                            Layout.fillWidth:true; implicitHeight:58; padding:0; hoverEnabled:true
                            Accessible.name:modelData.label; objectName:"settings-"+(modelData.page==="ringtone"?"ringtone":"voicemail")
                            onClicked:phone.page=modelData.page
                            background:Rectangle { radius:11;color:setting.hovered?"#393449":"#2d2b3d";border.color:setting.visualFocus?Theme.primary:"#4a4358" }
                            contentItem:Item {
                                RowLayout { anchors.fill:parent;anchors.margins:11;spacing:10
                                    CallIcon { symbol:setting.modelData.icon;ink:Theme.primary;Layout.preferredWidth:19;Layout.preferredHeight:19 }
                                    ColumnLayout { Layout.fillWidth:true;spacing:1
                                        PhoneText { text:setting.modelData.label;font.pixelSize:15;font.weight:Font.DemiBold }
                                        PhoneText { Layout.fillWidth:true;text:setting.modelData.page==="ringtone"?phone.sound.sourceName:"Global fallback · "+phone.session.voicemailStore.fallback().name;color:Theme.muted;font.pixelSize:12 }
                                    }
                                    CallIcon { symbol:"chevron";ink:Theme.muted;Layout.preferredWidth:16;Layout.preferredHeight:16 }
                                }
                            }
                        }
                    }
                    Item { Layout.fillHeight:true }
                }
                VoicemailSettings {
                    anchors.fill:parent; visible:phone.page==="voicemail-settings"; library:phone.session.voicemailStore; sound:phone.sound
                    onBack:phone.page="settings"
                    onEdit:id=>{ greetingEditor.open(id); phone.page="greeting-editor" }
                }
                GreetingEditor {
                    id:greetingEditor; anchors.fill:parent; visible:phone.page==="greeting-editor"
                    library:phone.session.voicemailStore; sound:phone.sound
                    onBack:phone.page="voicemail-settings"; onBrowse:path=>phone.chooseFile("greeting-editor",path)
                }
                RingtoneSettings {
                    anchors.fill:parent;visible:phone.page==="ringtone";sound:phone.sound
                    onBack:phone.page="settings";onBrowse:phone.chooseFile("ringtone")
                    onManageContacts:phone.openContactTones(phone.selectedNumber,"ringtone")
                }
                ContactRingtones {
                    anchors.fill:parent;visible:phone.page==="contact-tones";sound:phone.sound;number:phone.editingContact
                    onSelected:number=>phone.editingContact=number;onBrowse:phone.chooseFile("contact-tones");onBack:phone.page=phone.contactReturn
                }
                RingtoneFiles {
                    id:fileBrowser;anchors.fill:parent;visible:phone.page==="tone-files"
                    onChosen:path=>{
                        if(phone.fileReturn==="greeting-editor") greetingEditor.picked(path)
                        else if(phone.fileReturn==="contact-tones") phone.sound.assign(phone.editingContact,path)
                        else phone.sound.setPref("localPath",path)
                        phone.page=phone.fileReturn
                    }
                    onCancel:phone.page=phone.fileReturn
                }
                PhoneDialPad {
                    id: keypad; anchors.fill: parent; visible: phone.page === "keypad"
                    fallbackNumber: phone.book.history.find(row => row.direction === "outgoing" && phone.book.dialable(row.number))?.number || ""
                    prefix: "keypad"; book: phone.book; available: !phone.session.hasCard
                    onDial: (mode,number) => phone.dial(mode,number)
                    onAddRequested: number => phone.startAdd(number)
                }
                BridgeMessages { anchors.fill:parent; visible:phone.page==="messages"; live:phone.live }
                BridgeMailbox { anchors.fill:parent; visible:phone.page==="voicemail" && (phone.live.connected || phone.live.mailbox.length>0); live:phone.live }
                ColumnLayout {
                    anchors.fill:parent;visible:phone.page==="bridge"
                    PhoneText {text:phone.live.connected?"PhoneBridge connected":"Pair PhoneBridge";font.pixelSize:20;font.weight:Font.DemiBold}
                    PhoneText {Layout.fillWidth:true;wrapMode:Text.WordWrap;text:phone.live.connected
                        ? [phone.live.status.wifiStandard || "Direct Wi-Fi",phone.live.status.wifiFrequencyMHz ? phone.live.status.wifiFrequencyMHz+" MHz" : ""].filter(x=>x).join(" · ")
                        : "Find nearby desktops in Companion, then choose the phone here. A new phone also needs the pairing code.";color:Theme.muted}
                    Image {Layout.alignment:Qt.AlignHCenter;Layout.fillHeight:true;Layout.fillWidth:true;visible:!!phone.live.qr;source:phone.live.qr;fillMode:Image.PreserveAspectFit;cache:false}
                    RowLayout {
                        CallButton {text:"Send files";visible:phone.live.connected;onClicked:phone.live.send({op:"files.pick"})}
                        CallButton {text:"Wi-Fi Direct";onClicked:phone.live.send({op:"p2p.choose"})}
                        CallButton {text:"Pairing code";onClicked:phone.live.pair()}
                        CallButton {visible:!!phone.live.qr;text:"Hide";onClicked:phone.live.qr=""}
                    }
                    RowLayout {
                        visible: phone.live.connected
                        PhoneText { text: "Call audio"; color: Theme.muted }
                        ComboBox {
                            id: voicePhone
                            Layout.fillWidth: true
                            Accessible.name: "Bluetooth phone for PC call audio"
                            model: [{name:"Phone audio only", address:""}].concat(phone.live.voice.phones || [])
                            textRole: "name"
                            valueRole: "address"
                            currentIndex: Math.max(0, model.findIndex(item => item.address === (phone.live.voice.bound || "")))
                            enabled: !phone.live.calls.length
                            onActivated: phone.live.send({op:"voice.bind",payload:{address:currentValue}})
                        }
                    }
                    PhoneText {
                        Layout.fillWidth: true
                        visible: phone.live.connected && !!phone.live.voice.bound
                        text: phone.live.desktop.voiceActive ? "Bluetooth call audio active" :
                              phone.live.desktop.hfp ? "Bluetooth hands-free connected" : "Waiting for Bluetooth hands-free"
                        color: Theme.muted
                    }
                    CheckBox {
                        visible: phone.live.connected
                        text: "Allow clipboard with this phone"
                        checked: phone.live.clipboardState.allowed === true
                        onClicked: phone.live.send({op:"clipboard.allow",payload:{enabled:checked}})
                    }
                    CallButton {
                        visible: phone.live.clipboardState.sync === true
                        text: "Send PC clipboard now"
                        onClicked: phone.live.send({op:"clipboard.push"})
                    }
                    CheckBox {
                        text: "Bluetooth discovery for saved phones"
                        checked: phone.live.shareDiscovery.enabled === true
                        onClicked: phone.live.send({op:"files.discovery.set",payload:{enabled:checked}})
                    }
                    Repeater {
                        model: phone.live.shareDiscovery.nearby || []
                        delegate: RowLayout {
                            required property var modelData
                            PhoneText { Layout.fillWidth:true; text:modelData.name + " · Nearby over Bluetooth"; color:Theme.muted }
                            CallButton { visible:!phone.live.connected; text:"Connect over Wi-Fi Direct"
                                onClicked:phone.live.send({op:"files.connect",payload:{id:modelData.id}}) }
                        }
                    }
                    PhoneText {Layout.fillWidth:true;visible:!!phone.live.shareState.message;text:phone.live.shareState.message || "";color:Theme.muted}
                    RowLayout {
                        TextField {id:shareName;Layout.fillWidth:true;placeholderText:phone.live.desktop.shareName || "CachyOS";maximumLength:48}
                        CallButton {text:"Save sharing name";enabled:shareName.text.trim().length>0;onClicked:{phone.live.send({op:"files.name",payload:{name:shareName.text.trim()}});shareName.clear()}}
                    }
                    PhoneText {Layout.fillWidth:true;text:phone.live.message;color:Theme.muted}
                }
                PhoneContacts {
                    id: contactView; anchors.fill: parent; visible: phone.page === "contacts"; book: phone.book; selectedNumber: phone.selectedNumber
                    available: !phone.session.hasCard; onSelected: number => { phone.selectedNumber = number; phone.selectedName = "" }
                    onQuick: number => phone.quick(number); onDial: (mode,number) => phone.dial(mode,number)
                }
                ColumnLayout {
                    anchors.fill: parent; visible: phone.page === "quick"; spacing: 9
                    RowLayout {
                        Layout.fillWidth: true
                        CallButton { symbol: "back"; implicitWidth: 25; implicitHeight: 25; accessibleLabel: "Back to contacts"; objectName: "quick-back"; onClicked: phone.page = "contacts" }
                        PhoneText { Layout.fillWidth: true; text: "Quick actions"; font.pixelSize: 19; font.weight: Font.DemiBold }
                        CallButton { visible:!!phone.book.person(phone.selectedNumber);symbol:"bell";text:"Ringtone";implicitHeight:26;objectName:"quick-ringtone";onClicked:phone.openContactTones(phone.selectedNumber,"quick") }
                    }
                    PhoneQuick {
                        Layout.fillWidth: true; Layout.fillHeight: true; book: phone.book; party: phone.party; available: !phone.session.hasCard
                        onDial: (mode,number) => phone.dial(mode,number)
                        onRing: number => phone.ringRequested(phone.book.target(number,phone.selectedName))
                        onHistoryRequested: number => { recentView.filter = "All"; recentView.search = number; phone.page = "recents" }
                    }
                }
                PhoneHistory {
                    id: recentView; anchors.fill: parent; visible: phone.page === "recents"; book: phone.book; available: !phone.session.hasCard
                    onQuick: (number,name) => phone.quick(number,name); onDial: (mode,number,name) => phone.dial(mode,number,name)
                }
                PhoneHistory {
                    anchors.fill: parent; visible: phone.page === "voicemail" && !phone.live.connected && !phone.live.mailbox.length; book: phone.book; available: !phone.session.hasCard; mailOnly: true
                    onQuick: (number,name) => phone.quick(number,name); onDial: (mode,number,name) => phone.dial(mode,number,name)
                }
                ColumnLayout {
                    anchors.fill: parent; visible: phone.page === "add"; spacing: 9
                    PhoneText { text: "Add contact"; font.pixelSize: 21; font.weight: Font.DemiBold }
                    PhoneText { text: "Name"; color: Theme.muted }
                    PhoneField { id: addName; Layout.fillWidth: true; placeholderText: "Contact name"; objectName: "new-name"; maximumLength: 80; onAccepted: phone.saveContact() }
                    PhoneText { text: "Phone number"; color: Theme.muted }
                    PhoneField { id: addNumber; Layout.fillWidth: true; placeholderText: "Number"; maximumLength: 48; onAccepted: phone.saveContact() }
                    PhoneText { visible: !!phone.book.person(addNumber.text); text: "This number is already in Contacts."; color: Theme.primary }
                    Item { Layout.fillHeight: true }
                    RowLayout {
                        Layout.fillWidth: true
                        CallButton { text: "Cancel"; onClicked: phone.page = "keypad" }
                        Item { Layout.fillWidth: true }
                        CallButton {
                            text: "Save contact"; symbol: "check"; fill: "#674d87"; objectName: "save-contact"
                            enabled: !!addName.text.trim() && phone.book.dialable(addNumber.text) && !phone.book.person(addNumber.text)
                            onClicked: phone.saveContact()
                        }
                    }
                }
            }
        }
    }
}
