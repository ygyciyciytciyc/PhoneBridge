import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import qs.StatusbarApp.BarTheme

ColumnLayout {
    id: editor
    required property VoicemailStore library
    required property RingtoneAudio sound
    signal back()
    signal browse(string currentPath)
    property string editingId: ""
    property string source: "tts"
    property string beep: "inherit"
    property string asset: ""
    property real duration: 0
    property string preparedInput: ""
    property string afterPrepare: ""
    property bool confirmDelete: false
    property double began: 0
    property int elapsed: 0
    readonly property string input: source === "tts" ? script.text.trim() : source === "file" ? path.text.trim() : ""
    readonly property bool prepared: !!asset && (source === "mic" || preparedInput === input)
    readonly property bool canPrepare: source === "mic" ? prepared : !!input
    readonly property bool inCall: sound.session.hasCard
    function open(id) {
        release()
        editingId = id
        const g = library.lookup(id)
        source = g?.source || "tts"; nameField.text = g?.name || ""
        beep = g?.beep || "inherit"; script.text = g?.text || ""; path.text = g?.filename || ""
        asset = g?.asset || ""; duration = g?.duration || 0; preparedInput = input
        confirmDelete = false
        Qt.callLater(() => nameField.forceActiveFocus())
    }
    function release() {
        library.cancel()
        releaseAsset()
        afterPrepare = ""; editingId = ""; confirmDelete = false
    }
    function releaseAsset() {
        if (sound.auditioning) sound.stop()
        library.discard(asset)
        asset = ""; duration = 0; preparedInput = ""
    }
    function swapSource(value) {
        if (source === value) return
        library.cancel(); releaseAsset(); afterPrepare = ""; source = value
        const old = library.lookup(editingId)
        if (old?.source === source) {
            asset = old.asset; duration = old.duration
            preparedInput = source === "tts" ? old.text : (old.filename || "")
        }
    }
    function picked(file) { path.text = file; library.error = "" }
    function values() {
        return {name:nameField.text.trim(),source:source,text:source === "tts" ? input : "",
                filename:source === "file" ? input : "",beep:beep,asset:asset,duration:duration}
    }
    function finish(action) {
        if (action === "save") {
            if (library.put(editingId, values())) { asset = ""; editor.back() }
        } else if (action === "preview") {
            sound.previewGreeting(library.playback(values()))
        }
    }
    function use(action) {
        library.error = ""
        if (action === "preview" && sound.auditioning && sound.previewAsset === asset) { sound.stop(); return }
        if (prepared) { finish(action); return }
        if (!canPrepare || source === "mic") return
        if (sound.auditioning) sound.stop()
        afterPrepare = action; library.prepare(source,input)
    }
    function record() {
        if (library.recording) { library.finishRecording(); return }
        if (inCall || library.busy) return
        if (sound.auditioning) sound.stop()
        afterPrepare = ""; elapsed = 0; began = Date.now()
        library.prepare("mic","")
    }
    Connections {
        target: editor.library
        function onPrepared(key, length) {
            editor.releaseAsset()
            editor.asset = key; editor.duration = length; editor.preparedInput = editor.input
            const action = editor.afterPrepare; editor.afterPrepare = ""
            editor.finish(action)
        }
    }
    onInCallChanged: if (inCall && library.busy && source === "mic") {
        library.cancel(); library.error = "Recording stopped for the incoming call."
    }
    Timer { interval:200; repeat:true; running:editor.library.recording; onTriggered:editor.elapsed=Math.min(editor.library.prefs.seconds,Math.floor((Date.now()-editor.began)/1000)) }
    spacing: 9
    RowLayout {
        Layout.fillWidth:true; spacing:9
        CallButton { implicitWidth:29;implicitHeight:28;symbol:"back";accessibleLabel:"Back to voicemail";objectName:"editor-back";onClicked:editor.back() }
        PhoneText { Layout.fillWidth:true;text:editor.editingId ? "Edit greeting" : "New greeting";font.pixelSize:21;font.weight:Font.DemiBold }
        CallButton { visible:!!editor.editingId && !editor.confirmDelete; text:"Delete";implicitHeight:28;ink:"#ffb2be";objectName:"editor-delete";onClicked:editor.confirmDelete=true }
    }
    Rectangle {
        Layout.fillWidth:true; visible:editor.confirmDelete; implicitHeight:47; radius:9; color:"#412b39"
        RowLayout {
            anchors.fill:parent; anchors.margins:7
            PhoneText { Layout.fillWidth:true;wrapMode:Text.Wrap;text:"Delete this greeting and its caller assignments?";font.pixelSize:12 }
            CallButton { text:"Keep";implicitHeight:28;onClicked:editor.confirmDelete=false }
            CallButton { text:"Delete";fill:"#913d50";implicitHeight:28;objectName:"editor-delete-confirm";onClicked:{ editor.library.remove(editor.editingId);editor.back() } }
        }
    }
    PhoneField {
        id:nameField; Layout.fillWidth:true; placeholderText:"Greeting name"; maximumLength:64
        objectName:"greeting-name"; enabled:!editor.library.busy
    }
    RowLayout {
        Layout.fillWidth:true;spacing:5
        Repeater {
            model:[{key:"tts",name:"Text to speech",icon:"speech"},{key:"mic",name:"Microphone",icon:"mic"},{key:"file",name:"Audio file",icon:"folder"}]
            delegate: CallButton {
                required property var modelData
                text:modelData.name;symbol:modelData.icon;implicitHeight:31
                active:editor.source===modelData.key;fill:active?"#493859":"#2b2838";iconInk:Theme.primary
                enabled:!editor.library.busy;objectName:"greeting-source-"+modelData.key;onClicked:editor.swapSource(modelData.key)
            }
        }
        Item { Layout.fillWidth:true }
    }
    Rectangle {
        Layout.fillWidth:true; Layout.fillHeight:true; Layout.minimumHeight:87
        radius:10;color:"#222132";border.color:script.activeFocus && editor.source==="tts"?Theme.primary:"#464052"
        ScrollView {
            anchors.fill:parent;anchors.margins:6;visible:editor.source==="tts";clip:true
            TextArea {
                id:script;objectName:"greeting-script";Accessible.name:"Greeting text";placeholderText:"What should callers hear?"
                color:Theme.on_background;placeholderTextColor:Theme.muted;selectionColor:"#614981";selectedTextColor:"white"
                font.family:Theme.fontFamily;font.pixelSize:14;wrapMode:TextEdit.Wrap;selectByMouse:true;enabled:!editor.library.busy
                background:null
            }
        }
        ColumnLayout {
            anchors.fill:parent;anchors.margins:10;visible:editor.source==="file";spacing:5
            PhoneText { Layout.fillWidth:true;text:"Audio file";font.weight:Font.DemiBold }
            RowLayout {
                Layout.fillWidth:true;spacing:6
                PhoneField { id:path;Layout.fillWidth:true;placeholderText:"File path";objectName:"greeting-path";enabled:!editor.library.busy }
                CallButton { text:"Browse";symbol:"folder";objectName:"greeting-browse";enabled:!editor.library.busy;onClicked:editor.browse(path.text) }
            }
            PhoneText { Layout.fillWidth:true;text:"A copy is saved with the greeting.";font.pixelSize:12;color:Theme.muted }
            Item { Layout.fillHeight:true }
        }
        ColumnLayout {
            anchors.centerIn:parent;visible:editor.source==="mic";spacing:6
            CallButton {
                Layout.alignment:Qt.AlignHCenter;symbol:editor.library.recording?"stop":"mic"
                text:editor.library.recording?"Stop recording":editor.asset?"Record again":"Record greeting"
                fill:editor.library.recording?"#933e51":"#493954";objectName:"greeting-record"
                enabled:!editor.inCall && (!editor.library.busy || editor.library.recording)
                onClicked:editor.record()
            }
            PhoneText {
                Layout.alignment:Qt.AlignHCenter; color:Theme.muted; font.pixelSize:12
                text: editor.library.recording ? editor.library.book.duration(editor.elapsed)+" / "+editor.library.book.duration(editor.library.prefs.seconds)
                    : editor.asset ? "Recorded · "+editor.library.book.duration(Math.max(1,Math.round(editor.duration)))
                    : "Maximum "+editor.library.book.duration(editor.library.prefs.seconds)
            }
        }
    }
    RowLayout {
        Layout.fillWidth:true;spacing:5
        PhoneText { text:"Beep after greeting";Layout.fillWidth:true;color:Theme.muted }
        Repeater {
            model:[{key:"inherit",label:"Default"},{key:"on",label:"On"},{key:"off",label:"Off"}]
            delegate:CallButton {
                required property var modelData
                text:modelData.label;implicitHeight:27;active:editor.beep===modelData.key
                fill:active?"#453552":"#2b2838";iconInk:Theme.primary;objectName:"greeting-beep-"+modelData.key
                enabled:!editor.library.busy;onClicked:editor.beep=modelData.key
            }
        }
    }
    PhoneText {
        Layout.fillWidth:true;visible:!!text;wrapMode:Text.Wrap;font.pixelSize:12;color:editor.library.error?"#ffadb8":Theme.muted
        text:editor.library.error || (editor.library.busy && !editor.library.recording ? "Preparing audio…" :
             editor.sound.auditioning && editor.sound.previewAsset === editor.asset ? editor.sound.message :
             editor.inCall && editor.source === "mic" ? "Microphone recording is available after the call." : "")
    }
    RowLayout {
        Layout.fillWidth:true;spacing:6
        CallButton {
            text:editor.sound.auditioning && editor.sound.previewAsset===editor.asset ? "Stop preview" : "Preview"
            symbol:text==="Preview"?"play":"stop";objectName:"greeting-preview"
            enabled:!editor.library.busy && editor.canPrepare; onClicked:editor.use("preview")
        }
        Item { Layout.fillWidth:true }
        CallButton { text:"Cancel";objectName:"greeting-cancel";onClicked:editor.back() }
        CallButton {
            text:"Save greeting";symbol:"check";fill:"#654b83";objectName:"greeting-save"
            enabled:!!nameField.text.trim() && !editor.library.busy && editor.canPrepare
            onClicked:editor.use("save")
        }
    }
}
