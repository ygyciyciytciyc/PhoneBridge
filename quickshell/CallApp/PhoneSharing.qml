import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import qs.StatusbarApp.BarTheme

ColumnLayout {
    id: view
    required property LivePhoneBridge live
    property string section: "Files"
    readonly property var transfer: live.shareState
    readonly property var folder: transfer.folder || ({})
    readonly property var discovery: live.shareDiscovery
    readonly property var clip: live.clipboardState
    readonly property int clipRevision: clip?.revision ?? 0
    readonly property bool showClipboard: visible && section === "Clipboard" && serviceReady
    readonly property var clipTimes: [1, 60, 1440, 10080, 0]
    readonly property var clipLabels: ["1 minute", "1 hour", "1 day", "7 days", "Never"]
    property var clipRows: []
    property var clipDevices: []
    function loadClipboard() {
        if (showClipboard) clipDebounce.restart()
        else { clipDebounce.stop(); clipRows = []; clipDevices = [] }
    }
    onShowClipboardChanged: loadClipboard()
    onClipRevisionChanged: loadClipboard()
    Timer { id: clipDebounce; interval: 100; onTriggered: if (view.showClipboard) view.command("clipboard.history",{search:clipSearch.text}) }
    Connections {
        target: view.live
        ignoreUnknownSignals: true
        function onClipboardHistoryReceived(search, rows, devices) {
            if (view.showClipboard && search === clipSearch.text) { view.clipRows = rows; view.clipDevices = devices }
        }
    }
    readonly property bool enhanced: transfer.engine === "enhanced"
    readonly property var filePhones: transfer.phones || []
    property string chosenPhone: ""
    readonly property var receiver: filePhones.find(p => p.id === chosenPhone) || (filePhones.length === 1 ? filePhones[0] : null)
    readonly property bool fileReady: enhanced ? !!receiver : online
    readonly property bool serviceReady: !!transfer.phase
    readonly property bool online: serviceReady && live.connected
    readonly property string handset: online ? (live.status.model || "Connected phone") : "Phone offline"
    readonly property bool sending: transfer.phase === "Sending"
    readonly property bool receiving: transfer.phase === "Receiving"
    readonly property bool busy: sending || receiving || transfer.phase === "Preparing"
    readonly property bool finished: ["Sent","Received","Failed","Stopped","Cancelled","Unavailable"].includes(transfer.phase)
    readonly property var nearby: discovery.nearby || []
    readonly property bool canConnect: serviceReady && !online && !busy && !live.calls.length
    readonly property real doneBytes: Math.max(0,Number(transfer.transferredBytes ?? transfer.bytes ?? 0))
    readonly property real totalBytes: Number(transfer.totalBytes ?? -1)
    readonly property int percent: totalBytes > 0 ? Math.min(100,Math.floor(100*doneBytes/totalBytes)) : 0
    property string connectingId: ""
    property string editingTransfer: ""
    property string queuePhoneId: ""
    readonly property var queuePhones: transfer.queueDevices || []
    readonly property var queueRows: transfer.queue || []
    function queueDate(text: string): real {
        const parsed=Date.fromLocaleString(Qt.locale("C"),text,"yyyy-MM-dd HH:mm")
        return isNaN(parsed.getTime()) || Qt.formatDateTime(parsed,"yyyy-MM-dd HH:mm")!==text ? 0 : parsed.getTime()
    }
    spacing: 9

    function measure(value: real, units: var): string {
        let n = Math.max(0,value), i = 0
        while (n >= 1000 && i < units.length-1) { n /= 1000; ++i }
        return n.toLocaleString(Qt.locale(),"f",i > 0 && n < 100 ? 1 : 0) + " " + units[i]
    }
    function sizeText(n: real): string { return measure(n,["B","kB","MB","GB"]) }
    function rateText(n: real): string { return measure(n,["bit/s","kbit/s","Mbit/s","Gbit/s"]) }
    function nameBytes(s: string): int {
        let length=0
        for (const c of s) { const cp=c.codePointAt(0); length+=cp<128?1:cp<2048?2:cp<65536?3:4 }
        return length
    }
    function command(op: string, payload: var): void {
        if (!serviceReady) return
        live.sharingNotice = ""
        live.send({op:op,payload:payload || {}})
    }
    function deliverDrop(event: var): void {
        if (!enhanced || busy || !receiver || !event.hasUrls) return
        const urls = Array.from(event.urls, url => url.toString())
        if (!urls.length || !urls.every(url => url.startsWith("file:"))) return
        command("files.send",{urls:urls,phone:receiver.id})
        event.acceptProposedAction()
    }
    function selectSection(next: string): void {
        section=next
        scroller.contentY=0
        live.sharingNotice=""
    }
    onOnlineChanged: if (online) connectingId=""
    Connections {
        target: view.live
        function onSharingNoticeChanged() { if (view.live.sharingNotice && view.connectingId) view.connectingId="" }
    }
    Timer { id: connectionWait; interval: 18000; onTriggered: view.connectingId="" }

    component Card: Rectangle {
        id: card
        default property alias items: block.data
        implicitHeight: block.implicitHeight + 22
        Layout.fillWidth: true
        color: "#29283b"; border.color: "#484259"; radius: 11
        ColumnLayout {
            id: block
            anchors.left: parent.left; anchors.right: parent.right; anchors.top: parent.top
            anchors.leftMargin: 13; anchors.rightMargin: 13; anchors.topMargin: 11
            spacing: 8
        }
    }
    component Caption: PhoneText {
        Layout.fillWidth: true; color: Theme.muted; font.pixelSize: 12
        wrapMode: Text.WordWrap; elide: Text.ElideNone
    }
    component Title: PhoneText { Layout.fillWidth: true; font.pixelSize: 15; font.weight: Font.DemiBold }
    component Mark: Rectangle {
        required property string glyph
        implicitWidth: 31; implicitHeight: 31; radius: 9; color: "#42364f"
        CallIcon { anchors.centerIn: parent; width: 18; height: width; symbol: parent.glyph; ink: "#d9c0ff" }
    }
    RowLayout {
        Layout.fillWidth: true; spacing: 9
        PhoneText { text: "Sharing"; Layout.fillWidth:true; font.pixelSize: 21; font.weight: Font.DemiBold }
        Rectangle {
            implicitWidth: badge.implicitWidth+18; implicitHeight: 23; radius: 12
            Layout.maximumWidth: Math.max(96,view.width*0.52)
            color: view.online ? "#253f38" : "#343143"
            RowLayout {
                id: badge; anchors.fill: parent; anchors.leftMargin:9; anchors.rightMargin:9; spacing:6
                Rectangle { implicitWidth:6; implicitHeight:6; radius:3; color:view.online?"#83d8aa":"#afa6be" }
                PhoneText { Layout.fillWidth:true; text:view.online?view.handset:view.receiving?"Direct transfer":view.serviceReady?"Phone offline":"Service offline"; color:view.online?"#b6e7c9":"#d4cddd"; font.pixelSize:11 }
            }
        }
    }
    Rectangle {
        Layout.fillWidth: true; implicitHeight: 34; color: "#222132"; radius: 9
        RowLayout {
            anchors.fill: parent; anchors.margins:3; spacing:3
            Repeater {
                model: ["Files","Queue","Clipboard","Devices"]
                delegate: AbstractButton {
                    id: tab
                    required property string modelData
                    Layout.fillWidth:true; Layout.preferredWidth:1; Layout.fillHeight:true
                    Accessible.role:Accessible.PageTab; Accessible.name:modelData
                    objectName:"sharing-tab-"+modelData.toLowerCase(); hoverEnabled:true
                    focusPolicy:Qt.StrongFocus
                    onClicked:view.selectSection(modelData)
                    background: Rectangle {
                        radius:7; color:view.section===tab.modelData?"#53425f":tab.hovered?"#343043":"transparent"
                        border.width:tab.visualFocus || view.section===tab.modelData?1:0
                        border.color:tab.visualFocus?Theme.primary:"#735b80"
                    }
                    contentItem: PhoneText {
                        horizontalAlignment:Text.AlignHCenter; text:tab.modelData; font.pixelSize:12
                        font.weight:view.section===tab.modelData?Font.DemiBold:Font.Normal
                        color:view.section===tab.modelData?"#f5eafa":Theme.muted
                    }
                    HoverHandler { cursorShape:Qt.PointingHandCursor }
                }
            }
        }
    }
    Flickable {
        id: scroller; Layout.fillWidth:true; Layout.fillHeight:true
        clip:true; boundsBehavior:Flickable.StopAtBounds; flickableDirection:Flickable.VerticalFlick
        contentWidth:width; contentHeight: stack.implicitHeight
        ScrollBar.vertical: ScrollBar { policy:scroller.contentHeight>scroller.height?ScrollBar.AsNeeded:ScrollBar.AlwaysOff }
        ColumnLayout {
            id: stack
            width: scroller.width - (scroller.contentHeight>scroller.height?10:0); spacing:8
            Card {
                visible:view.section==="Queue"
                Title { text:view.editingTransfer?"Edit queued transfer":"Schedule files" }
                ComboBox {
                    id:queuePhone; Layout.fillWidth:true; Accessible.name:"Scheduled receiver"
                    model:view.queuePhones; textRole:"label"; valueRole:"id"; enabled:!view.editingTransfer
                    currentIndex:view.queuePhoneId?view.queuePhones.findIndex(p=>p.id===view.queuePhoneId):(view.queuePhones.length?0:-1)
                    displayText:currentIndex<0?"Choose a saved phone":currentText
                    onActivated:index=>view.queuePhoneId=view.queuePhones[index].id
                }
                RowLayout {
                    ComboBox { id:queueTime; Accessible.name:"Send time"; model:["When ready","At a time","Overnight"] }
                    ComboBox { id:queuePriority; Accessible.name:"Transfer priority"; model:["Low","Normal","High"];currentIndex:1 }
                }
                PhoneField {
                    id:queueAt; Layout.fillWidth:true; visible:queueTime.currentIndex===1
                    Accessible.name:"Scheduled date and time";placeholderText:"yyyy-MM-dd HH:mm"
                    text:Qt.formatDateTime(new Date(Date.now()+3600000),"yyyy-MM-dd HH:mm")
                }
                Caption { text:"Phone battery, charging, temperature, storage and network policies apply. Overnight uses the phone’s local window." }
                CallButton {
                    text:view.editingTransfer?"Save changes":"Choose files to queue";objectName:"queue-pick"
                    enabled:view.serviceReady && queuePhone.currentIndex>=0 && (queueTime.currentIndex!==1 || view.queueDate(queueAt.text)>Date.now())
                    onClicked:{
                        const editing=view.editingTransfer
                        view.command(editing?"files.queue.edit":"files.queue.pick",{id:editing,phone:queuePhone.currentValue,
                            timing:["ready","at","overnight"][queueTime.currentIndex],at:queueTime.currentIndex===1?view.queueDate(queueAt.text):0,
                            priority:["low","normal","high"][queuePriority.currentIndex]})
                        view.editingTransfer=""
                    }
                }
                CallButton { visible:!!view.editingTransfer;text:"Cancel edit";onClicked:view.editingTransfer="" }
                Caption { visible:!!view.transfer.queuePickerError;text:view.transfer.queuePickerError || "" }
            }
            Card {
                visible:view.section==="Queue"
                Title { text:"Queued transfers · "+view.queueRows.length }
                Repeater {
                    model:view.queueRows
                    delegate: ColumnLayout {
                        required property var modelData
                        Layout.fillWidth:true
                        Caption { text:modelData.title+(modelData.count>1?" + "+(modelData.count-1)+" more":"")+" → "+
                            (view.queuePhones.find(p=>p.id===modelData.phone)?.label || "Saved phone") }
                        Caption { text:modelData.priority+" · "+(modelData.timing==="at"?Qt.formatDateTime(new Date(modelData.at),"yyyy-MM-dd HH:mm"):modelData.timing)+
                            " · "+(modelData.review || (modelData.started?"Sending":modelData.waiting || "Queued")) }
                        RowLayout {
                            CallButton { text:"Edit"; visible:!modelData.started;onClicked:{
                                view.editingTransfer=modelData.id;view.queuePhoneId=modelData.phone
                                queueTime.currentIndex=["ready","at","overnight"].indexOf(modelData.timing)
                                queuePriority.currentIndex=["low","normal","high"].indexOf(modelData.priority)
                                if(modelData.at)queueAt.text=Qt.formatDateTime(new Date(modelData.at),"yyyy-MM-dd HH:mm")
                            } }
                            CallButton { text:"Retry";visible:!!modelData.review || !!modelData.retryAt;onClicked:view.command("files.queue.retry",{id:modelData.id}) }
                            CallButton { text:"Cancel";onClicked:{if(view.editingTransfer===modelData.id)view.editingTransfer="";view.command("files.queue.cancel",{id:modelData.id})} }
                        }
                    }
                }
            }
            Card {
                visible:view.section==="Files"
                Title { text:"File transfer engine" }
                RowLayout {
                    Repeater {
                        model: ["classic","enhanced"]
                        delegate: CallButton {
                            required property string modelData
                            objectName: "file-engine-"+modelData
                            text: modelData === "classic" ? "Classic" : "Enhanced"
                            active: (view.enhanced ? "enhanced" : "classic") === modelData
                            enabled: view.serviceReady && !view.busy
                            Accessible.role:Accessible.RadioButton; Accessible.checkable:true; Accessible.checked:active
                            onClicked: view.command("files.engine.set",{engine:modelData})
                        }
                    }
                }
                Caption { visible:view.enhanced; text:"Desktop IP: "+(view.transfer.addresses || []).join(", ") }
                CallButton { visible:view.enhanced; text:"Connect USB cable"; enabled:!view.busy
                    onClicked:view.command("files.usb",{}) }
                Caption { visible:view.enhanced && !!view.transfer.usbStatus; text:view.transfer.usbStatus || "" }
            }
            Card {
                visible:view.section==="Files" && view.enhanced
                Title { text:"Receiving phone" }
                Caption { visible:!view.filePhones.length; text:"Open Share on a paired phone with Enhanced enabled." }
                Repeater {
                    model:view.filePhones
                    delegate:CallButton {
                        required property var modelData
                        text:modelData.name; active:view.receiver?.id===modelData.id; enabled:!view.busy
                        onClicked:view.chosenPhone=modelData.id
                    }
                }
                Rectangle {
                    Layout.fillWidth:true; implicitHeight:52; radius:8
                    color:drop.containsDrag?"#53425f":"#242333"; border.color:drop.containsDrag?Theme.primary:"#595369"
                    Caption { anchors.centerIn:parent; text:"Drop files to send"; color:Theme.muted }
                    DropArea {
                        id:drop; anchors.fill:parent; enabled:view.fileReady && !view.busy
                        onDropped: event => view.deliverDrop(event)
                    }
                }
            }
            Card {
                visible:view.section==="Files"
                RowLayout {
                    Layout.fillWidth:true; spacing:9
                    Mark { glyph:view.receiving?"received":"sent" }
                    ColumnLayout {
                        Layout.fillWidth:true; spacing:2
                        Title { text:view.sending?"Sending files":view.receiving?"Receiving files":"Send files" }
                        Caption { text:view.busy?(view.transfer.method || "Wi-Fi Direct"):view.enhanced?(view.receiver?"Choose files for "+view.receiver.name+".":"Choose a receiving phone."):(view.online?"Choose files for "+view.handset+".":"Connect a saved phone over Wi-Fi Direct.") }
                    }
                    CallButton {
                        objectName:"sharing-send"; visible:view.fileReady && !view.busy
                        text:"Choose files…"; fill:"#644c7b"; onClicked:view.command("files.pick",view.enhanced?{phone:view.receiver.id}:{})
                    }
                    CallButton {
                        objectName:"sharing-find-phone"; visible:!view.enhanced && !view.online && !view.busy
                        text:"Find a phone"; enabled:view.serviceReady; fill:"#644c7b"; onClicked:view.selectSection("Devices")
                    }
                    CallButton {
                        objectName:"sharing-cancel-send"; visible:view.busy && view.transfer.canCancel===true
                        text:"Cancel"; onClicked:view.command("files.cancelSend",{})
                    }
                }
                ColumnLayout {
                    Layout.fillWidth:true; visible:view.busy; spacing:5
                    Rectangle {
                        Layout.fillWidth:true; implicitHeight:5; color:"#191925"; radius:3
                        Rectangle { height:parent.height; width:parent.width*view.percent/100; radius:3; color:"#c4a4e5" }
                    }
                    RowLayout {
                        Layout.fillWidth:true
                        Caption { text:view.totalBytes>=0 ? view.percent+"%  ·  "+view.sizeText(view.doneBytes)+" / "+view.sizeText(view.totalBytes) : "Waiting for file details…" }
                        PhoneText { text:view.rateText(Number(view.transfer.bitsPerSecond||0)); color:"#d9c0ff"; font.pixelSize:12 }
                    }
                }
                Caption {
                    visible:view.finished
                    text:(view.transfer.phase==="Failed"?"Transfer failed · ":"") + (view.transfer.message || view.transfer.phase || "")
                          + (["Sent","Received"].includes(view.transfer.phase)?"  ·  "+view.sizeText(view.doneBytes):"")
                }
            }
            Card {
                visible:view.section==="Files"
                Title { text:"Android folder" }
                Caption {
                    text:view.folder.mounted ? (view.folder.online ? view.folder.name : "Waiting for the paired phone over Wi-Fi Direct")
                         : view.folder.available ? view.folder.name + (view.folder.edit ? " · Read and edit" : " · Read only")
                         : view.online ? "On the phone, open Share and choose a folder to share with this desktop."
                         : "Connect the paired phone over Wi-Fi Direct."
                }
                Caption {
                    visible:!view.online && (!!view.folder.canConnect || !!view.folder.usingRadio)
                    text:view.folder.usingRadio ? "Finding the paired phone’s Wi-Fi Direct group…"
                         : "Use the PC’s Wi-Fi for the paired phone until you unmount. Your previous Wi-Fi connection resumes afterward."
                }
                CallButton {
                    visible:!view.online && !!view.folder.canConnect && !view.folder.usingRadio
                    objectName:"android-folder-connect"; text:"Use PC Wi-Fi for phone"; enabled:!view.busy
                    onClicked:view.command("files.mount.connect",{})
                }
                CallButton {
                    visible:!!view.folder.usingRadio && !view.folder.mounted
                    text:"Restore PC Wi-Fi"; onClicked:view.command("files.mount.stop",{})
                }
                TextEdit {
                    Layout.fillWidth:true; visible:!!view.folder.path; text:view.folder.path || ""
                    color:Theme.muted; font.pixelSize:12; readOnly:true; selectByMouse:true; wrapMode:TextEdit.WrapAnywhere
                    Accessible.name:"Linux mount path"
                }
                RowLayout {
                    CallButton { objectName:"android-folder-mount"; visible:!view.folder.mounted; text:"Mount folder"
                        enabled:!!view.folder.available && !view.folder.busy; onClicked:view.command("files.mount.start",{}) }
                    CallButton { objectName:"android-folder-open"; visible:!!view.folder.mounted; text:"Open folder"
                        enabled:!!view.folder.online; onClicked:view.command("files.mount.open",{}) }
                    CallButton {
                        id:openIn; visible:!!view.folder.mounted && (view.folder.browsers || []).length>0
                        text:"Open in…"; enabled:!!view.folder.online; onClicked:browsers.open()
                        Menu {
                            id:browsers; y:openIn.height
                            Repeater {
                                model:view.folder.browsers || []
                                delegate: MenuItem {
                                    required property string modelData
                                    text:modelData.charAt(0).toUpperCase()+modelData.slice(1)
                                    onTriggered:view.command("files.mount.open",{browser:modelData})
                                }
                            }
                        }
                    }
                    CallButton { visible:!!view.folder.mounted; text:"Unmount"; enabled:!view.folder.busy
                        onClicked:view.command("files.mount.stop",{}) }
                }
                RowLayout {
                    Layout.fillWidth:true
                    Caption { text:"Read cache" }
                    ComboBox {
                        id:cacheSize; objectName:"android-folder-cache"; Accessible.name:"Read cache size"
                        readonly property var sizes:[0,16,64,256]
                        model:["Off","16 MiB","64 MiB","256 MiB"]
                        currentIndex:sizes.indexOf(view.folder.cacheMiB ?? 16)
                        displayText:currentIndex >= 0 ? currentText : view.folder.cacheMiB + " MiB"
                        enabled:view.serviceReady
                        onActivated:index=>view.command("files.mount.cache",{mib:sizes[index]})
                    }
                }
                Caption { visible:!!view.folder.error; text:view.folder.error || "" }
            }
            Card {
                visible:view.section==="Files"
                Title { text:"Files per transfer" }
                Caption { text:"This PC allows "+(view.transfer.maxFiles ?? 256)+" files per transfer. The receiver’s limit also applies. Maximum total size is 1 TiB." }
                RowLayout { Layout.fillWidth:true
                    PhoneField {
                        id:limitField; objectName:"sharing-file-limit"; Layout.fillWidth:true; maximumLength:4
                        Accessible.name:"Maximum files per transfer"; placeholderText:"1–"+(view.transfer.maxFileLimit ?? 2048)
                        validator:IntValidator { bottom:1; top:view.transfer.maxFileLimit ?? 2048 }
                        onAccepted:if(saveLimit.enabled)saveLimit.clicked()
                    }
                    CallButton {
                        id:saveLimit; text:"Save limit"; objectName:"sharing-save-limit"
                        enabled:view.serviceReady && view.transfer.maxFiles!==undefined && limitField.acceptableInput && Number(limitField.text)!==view.transfer.maxFiles
                        onClicked:view.command("files.limit.set",{maxFiles:Number(limitField.text)})
                    }
                }
            }
            Card {
                visible:view.section==="Files" && !view.enhanced
                Title { text:"When devices move apart" }
                RowLayout { Layout.fillWidth:true
                    Caption { text:"Continue over a direct internet connection" }
                    CallButton { id:networkSwitch; objectName:"sharing-network-switch"; enabled:view.serviceReady
                        property bool selected:view.transfer.network?.enabled ?? true
                        text:selected?"On":"Off";active:selected;fill:selected?"#644c7b":"#373344";implicitHeight:29
                        accessibleLabel:"Continue files over the internet";Accessible.role:Accessible.CheckBox;Accessible.checkable:true;Accessible.checked:selected
                        onClicked:view.command("files.network.set",{enabled:!selected,mobile:view.transfer.network?.mobile || "ask"}) }
                }
                RowLayout { objectName:"sharing-data-policy";Layout.fillWidth:true;visible:view.transfer.network?.enabled ?? true;spacing:5
                    Caption { text:"Mobile or metered data" }
                    Repeater {
                        model:[{k:"ask",label:"Ask each time"},{k:"always",label:"Always"},{k:"block",label:"Never"}]
                        delegate:CallButton {
                            required property var modelData
                            objectName:"sharing-data-"+modelData.k;text:modelData.label;accessibleLabel:"Mobile data: "+modelData.label
                            active:(view.transfer.network?.mobile || "ask")===modelData.k
                            fill:active?"#594365":"#373344";implicitHeight:29;enabled:view.serviceReady
                            Accessible.role:Accessible.RadioButton;Accessible.checkable:true;Accessible.checked:active
                            onClicked:view.command("files.network.set",{enabled:true,mobile:modelData.k})
                        }
                    }
                }
            }
            Card {
                visible:view.section==="Files"
                RowLayout {
                    Layout.fillWidth:true; spacing:9
                    Mark { glyph:"folder" }
                    ColumnLayout { Layout.fillWidth:true; spacing:2
                        Title { text:"Received files" }
                        Caption { text:"Files go to their normal folders by type. Unfinished transfers stay in Downloads/PhoneBridge." } }
                    CallButton { objectName:"sharing-open-folder"; text:"Open folder"; enabled:view.serviceReady; onClicked:view.command("files.folder",{}) }
                }
            }
            Card {
                visible:view.section==="Clipboard"
                RowLayout {
                    Layout.fillWidth:true; spacing:9
                    Mark { glyph:"switch" }
                    ColumnLayout {
                        Layout.fillWidth:true; spacing:2
                        Title { text:"Clipboard access" }
                        Caption { text:!view.online?"Choose a saved phone to change its permission.":view.clip.allowed?"Allowed for "+view.handset+".":"Off for "+view.handset+"." }
                    }
                    CallButton {
                        objectName:"sharing-clipboard-allow"; text:view.clip.allowed?"Turn off":"Allow clipboard"
                        fill:view.clip.allowed?Theme.surface_container_high:"#644c7b"; enabled:view.online
                        onClicked:view.command("clipboard.allow",{enabled:!view.clip.allowed})
                    }
                }
                Repeater {
                    model: view.clipDevices.filter(d => !d.connected)
                    delegate: RowLayout {
                        required property var modelData
                        Layout.fillWidth: true
                        PhoneText { Layout.fillWidth: true; textFormat: Text.PlainText; text: parent.modelData.name || "Saved phone" }
                        CallButton {
                            text: parent.modelData.allowed ? "Turn off" : "Allow"
                            onClicked: view.command("clipboard.allow",{device:parent.modelData.id, enabled:!parent.modelData.allowed})
                        }
                    }
                }
            }
            Card {
                visible:view.section==="Clipboard"
                Title { text:view.clip.sync && view.online?"Two-way sync is active":"Two-way sync" }
                Caption { text:view.clip.sync && view.online ? "Clipboard sync is active for this phone. Background access follows the settings in Share." : "After allowing access here, open Share → Clipboard on the phone and start two-way auto-sync with this PC." }
                CallButton {
                    objectName:"sharing-clipboard-send"; text:"Send PC clipboard now"; symbol:"sent"
                    enabled:view.online && view.clip.sync===true && view.clip.allowed===true
                    onClicked:view.command("clipboard.push",{})
                }
            }
            Card {
                visible: view.section === "Clipboard"
                RowLayout {
                    Layout.fillWidth: true
                    Title { text: "PC clipboard history" }
                    CallButton { text: "Save current copy"; enabled: view.serviceReady; onClicked: view.command("clipboard.capture", {}) }
                }
                PhoneField {
                    id: clipSearch; objectName: "sharing-clipboard-search"; Layout.fillWidth: true
                    placeholderText: "Search text or filenames"; maximumLength: 256
                    onTextChanged: view.loadClipboard()
                }
                RowLayout {
                    Caption { text: "New entries expire after" }
                    ComboBox {
                        objectName: "sharing-clipboard-retention"; Accessible.name: "New entries expire after"
                        model: view.clipLabels; currentIndex: view.clipTimes.indexOf(view.clip.retentionMinutes ?? 1440)
                        onActivated: index => view.command("clipboard.retention", {minutes:view.clipTimes[index]})
                    }
                }
                Caption { visible: view.clipRows.length === 0; text: clipSearch.text ? "No matching entries." : "Clipboard history is empty." }
                Repeater {
                    model: view.clipRows
                    delegate: ColumnLayout {
                        id: entry; required property var modelData; Layout.fillWidth: true; spacing: 4
                        Caption { text: (entry.modelData.pinned ? "Pinned · " : "") + entry.modelData.format +
                                    (entry.modelData.expires ? " · Expires " + new Date(entry.modelData.expires).toLocaleString(Qt.locale(), Locale.ShortFormat) : "") }
                        PhoneText { Layout.fillWidth: true; textFormat: Text.PlainText; text: entry.modelData.title; maximumLineCount: 2; wrapMode: Text.Wrap; elide: Text.ElideRight }
                        Flow {
                            Layout.fillWidth: true; spacing: 4
                            CallButton { objectName:"clipboard-copy-"+entry.modelData.id; text: "Copy"; onClicked: view.command("clipboard.copy", {id:entry.modelData.id}) }
                            CallButton { objectName:"clipboard-pin-"+entry.modelData.id; text: entry.modelData.pinned ? "Unpin" : "Pin"; onClicked: view.command("clipboard.edit", {id:entry.modelData.id,pinned:!entry.modelData.pinned}) }
                            CallButton { text: "Expiry"; onClicked: expiryMenu.open()
                                Menu {
                                    id: expiryMenu
                                    Repeater {
                                        model: view.clipLabels
                                        delegate: MenuItem {
                                            required property int index; required property string modelData; text: modelData
                                            onTriggered: view.command("clipboard.edit", {id:entry.modelData.id,minutes:view.clipTimes[index]})
                                        }
                                    }
                                }
                            }
                            CallButton { objectName:"clipboard-delete-"+entry.modelData.id; text: "Delete"; onClicked: view.command("clipboard.edit", {id:entry.modelData.id,remove:true}) }
                        }
                    }
                }
            }
            Card {
                visible:view.section==="Devices"
                RowLayout {
                    Layout.fillWidth:true; spacing:9
                    Mark { glyph:"device" }
                    ColumnLayout {
                        Layout.fillWidth:true; spacing:2
                        Title { text:"Saved phones nearby" }
                        Caption { text:!view.serviceReady?"Desktop service unavailable":view.discovery.enabled?
                            (view.discovery.scanning?"Bluetooth discovery is on":"Waiting for Bluetooth discovery"):"Bluetooth discovery is off" }
                    }
                    CallButton {
                        objectName:"sharing-discovery"; text:view.discovery.enabled?"Turn off":"Turn on"
                        accessibleLabel:text+" Bluetooth discovery for saved phones"; enabled:view.serviceReady
                        onClicked:view.command("files.discovery.set",{enabled:!view.discovery.enabled})
                    }
                }
                Repeater {
                    model:view.nearby
                    delegate: RowLayout {
                        required property var modelData
                        Layout.fillWidth:true
                        PhoneText { Layout.fillWidth:true; text:modelData.name || "Saved phone"; font.pixelSize:13 }
                        CallButton {
                            objectName:"sharing-connect"; visible:!view.online; enabled:view.canConnect && view.connectingId===""
                            text:view.connectingId===modelData.id?"Connecting…":"Connect"; accessibleLabel:text+" to "+modelData.name+" over Wi-Fi Direct"
                            onClicked:{ view.connectingId=modelData.id; connectionWait.restart(); view.command("files.connect",{id:modelData.id}) }
                        }
                    }
                }
                Caption {
                    visible:!view.nearby.length
                    text:view.discovery.enabled ? "No saved phones nearby. Open Share on your phone or use the Wi-Fi Direct picker." : "Turn discovery on to find a saved phone without an NFC tap."
                }
                CallButton {
                    objectName:"sharing-wifi-picker"; text:"Wi-Fi Direct…"; symbol:"device"; enabled:view.canConnect && !view.connectingId
                    onClicked:view.command("p2p.choose",{})
                }
            }
            Card {
                visible:view.section==="Devices"
                Title { text:"This PC" }
                RowLayout {
                    Layout.fillWidth:true; spacing:6
                    PhoneField {
                        id: nameField; Layout.fillWidth:true; Layout.minimumWidth:45; maximumLength:48
                        objectName:"sharing-name"; Accessible.name:"PC sharing name"
                        placeholderText:view.live.desktop.shareName || "PC sharing name"
                        onAccepted:if(saveName.enabled)saveName.clicked()
                    }
                    CallButton {
                        id: saveName; objectName:"sharing-save-name"; text:"Save name"
                        enabled:view.serviceReady && !!nameField.text.trim() && view.nameBytes(nameField.text.trim())<=48 && nameField.text.trim()!==view.live.desktop.shareName
                        onClicked:view.command("files.name",{name:nameField.text.trim()})
                    }
                }
                Connections {
                    target:view.live
                    function onDesktopChanged() { if(nameField.text.trim()===view.live.desktop.shareName)nameField.clear() }
                }
            }
            Caption { visible:view.section==="Devices"; text:"Live location and NFC contact cards are shared between phones." }
            Caption { visible:!!view.live.sharingNotice; text:view.live.sharingNotice; color:"#e4c9f4"; Accessible.role:Accessible.StaticText }
        }
    }
}
