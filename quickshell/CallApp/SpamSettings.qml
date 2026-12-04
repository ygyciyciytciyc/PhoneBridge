import QtQuick
import QtQuick.Controls
import QtQuick.Dialogs
import QtQuick.Layouts
import qs.StatusbarApp.BarTheme

ColumnLayout {
    id: view
    required property LivePhoneBridge live
    signal back()
    readonly property bool available: live.connected && live.capabilities.spamManagement === true
    property var policy: null
    property string pending: ""
    property string notice: ""
    property string preview: ""
    property int section: 0
    readonly property bool ready: available && policy !== null && !pending
    readonly property var kinds: ["allow", "block", "prefix", "wildcard"]
    readonly property var titles: ["Allow number", "Block exact number", "Block prefix", "Block wildcard"]
    readonly property var modes: ["Warn", "Block known spam", "Block high risk"]

    function send(op, payload) {
        if (!available || pending) return
        pending = op
        notice = ""
        live.send({op: op, payload: payload || {}})
    }
    function refresh() {
        if (visible && available && !pending) send("spam.get")
    }
    onAvailableChanged: {
        policy = null; pending = ""; notice = ""; preview = ""
        Qt.callLater(refresh)
    }
    onVisibleChanged: if (visible) Qt.callLater(refresh)
    Component.onCompleted: Qt.callLater(refresh)
    Connections {
        target: view.live
        function onSpamEvent(event, data) {
            if (!view.available) return
            if (event === "spam.state") view.policy = data
            else if (event === "spam.preview") view.preview = data.description || ""
            else if (event === "result" && data.operation === view.pending) {
                view.pending = ""
                view.notice = data.ok ? (data.operation === "spam.importFile" ? "List imported." : "") : (data.reason || "The phone could not complete this action.")
            }
        }
    }

    FileDialog {
        id: file
        title: "Import community list"
        nameFilters: ["Caller databases (*.txt *.csv *.json)", "All files (*)"]
        onAccepted: {
            view.pending = "spam.importFile"; view.notice = ""
            view.live.send({op: "spam.importFile", url: selectedFile.toString()})
        }
    }
    Dialog {
        id: removal
        property string sourceName: ""
        title: "Remove " + sourceName + "?"
        modal: true
        standardButtons: Dialog.Yes | Dialog.Cancel
        anchors.centerIn: parent
        onAccepted: view.send("spam.removeSource", {name: sourceName})
    }
    RowLayout {
        Layout.fillWidth: true
        CallButton { symbol: "chevron"; text: "Back"; onClicked: view.back() }
        PhoneText { Layout.fillWidth: true; text: "Spam protection"; font.pixelSize: 21; font.weight: Font.DemiBold }
        CallButton { text: "Refresh"; enabled: view.available && !view.pending; onClicked: view.refresh() }
    }
    PhoneText {
        Layout.fillWidth: true; wrapMode: Text.Wrap
        visible: !!text
        text: !view.live.connected ? "Connect your paired phone to manage its spam protection."
            : !view.available ? "Enable desktop calling in Companion and select the updated PhoneBridge Phone as the default dialer."
            : view.pending === "spam.importFile" ? "Importing list on the phone…" : view.notice
        color: Theme.muted
    }
    RowLayout {
        visible: view.available
        Repeater {
            model: ["Screening", "Number rules", "Community lists"]
            delegate: CallButton {
                required property int index
                required property string modelData
                text: modelData; active: view.section === index; onClicked: view.section = index
            }
        }
    }
    ScrollView {
        id: scroller
        Layout.fillWidth: true; Layout.fillHeight: true; clip: true
        contentWidth: availableWidth
        visible: view.available && view.policy !== null
        ColumnLayout {
            width: scroller.availableWidth; spacing: 8
            ColumnLayout {
                Layout.fillWidth: true; visible: view.section === 0
                PhoneText { text: "Reputation-based blocking"; font.weight: Font.DemiBold }
                ComboBox {
                    objectName: "spam-mode"; model: view.modes; enabled: view.ready
                    currentIndex: view.modes.indexOf(view.policy?.options.spamMode || "Warn")
                    Accessible.name: "Spam protection mode"
                    onActivated: i => view.send("spam.option", {key: "spamMode", value: view.modes[i]})
                }
                Repeater {
                    model: [["blockPrivate","Reject private or withheld callers"],["blockUnknown","Reject numbers outside contacts"],
                            ["trustContacts","Always allow saved contacts"],["allowRepeat","Allow a second call within 15 minutes"]]
                    delegate: CheckBox {
                        required property var modelData
                        objectName: "spam-" + modelData[0]; text: modelData[1]
                        checked: !!view.policy?.options[modelData[0]]
                        enabled: view.ready && (modelData[0] !== "allowRepeat" || !!view.policy?.options.blockUnknown)
                        nextCheckState: () => checkState
                        onClicked: view.send("spam.option", {key: modelData[0], value: !checked})
                    }
                }
                PhoneText { visible: view.policy?.contactsAccess === false; text: "Grant contacts access on the phone to enable contact rules."; wrapMode: Text.Wrap; Layout.fillWidth: true }
                RowLayout {
                    Layout.fillWidth: true
                    PhoneField { id: checkNumber; objectName: "spam-check-number"; Layout.fillWidth: true; placeholderText: "Phone number to check"; onTextChanged: view.preview = "" }
                    CallButton { objectName: "spam-check"; text: "Check number"; enabled: view.ready && !!checkNumber.text.trim(); onClicked: view.send("spam.check", {number: checkNumber.text}) }
                }
                PhoneText { visible: !!view.preview; text: view.preview; wrapMode: Text.Wrap; Layout.fillWidth: true }
            }
            ColumnLayout {
                visible: view.section === 1; Layout.fillWidth: true
                ComboBox { id: kind; objectName: "spam-rule-type"; model: view.titles; Accessible.name: "Rule type" }
                RowLayout {
                    Layout.fillWidth: true
                    PhoneField { id: pattern; objectName: "spam-rule-value"; Layout.fillWidth: true; placeholderText: kind.currentIndex === 3 ? "Pattern, e.g. +1202???01*" : kind.currentIndex === 2 ? "Prefix, e.g. +1202" : "Phone number" }
                    CallButton { objectName: "spam-add-rule"; text: "Add rule"; enabled: view.ready && !!pattern.text.trim(); onClicked: view.send("spam.rule", {kind: view.kinds[kind.currentIndex], value: pattern.text, add: true}) }
                }
                PhoneText { text: "Allowlisted numbers take priority. * matches any digits and ? matches one."; Layout.fillWidth: true; wrapMode: Text.Wrap; color: Theme.muted }
                Repeater {
                    model: view.policy?.rules || []
                    delegate: RowLayout {
                        required property var modelData
                        Layout.fillWidth: true
                        PhoneText { Layout.fillWidth: true; text: view.titles[view.kinds.indexOf(modelData.kind)] + "  " + modelData.value }
                        CallButton { text: "Remove"; enabled: view.ready; onClicked: view.send("spam.rule", {kind: modelData.kind, value: modelData.value, add: false}) }
                    }
                }
            }
            ColumnLayout {
                visible: view.section === 2; Layout.fillWidth: true
                CallButton { text: "Import community list"; enabled: view.ready; onClicked: file.open() }
                PhoneText { text: "TXT, CSV or JSON, up to 8 MiB. Import the same filename to replace its entries."; Layout.fillWidth: true; wrapMode: Text.Wrap; color: Theme.muted }
                Repeater {
                    model: view.policy?.sources || []
                    delegate: RowLayout {
                        required property var modelData
                        Layout.fillWidth: true
                        PhoneText { Layout.fillWidth: true; text: modelData.name + " · " + modelData.count + " numbers"; elide: Text.ElideMiddle }
                        CallButton { text: "Remove"; enabled: view.ready; onClicked: { removal.sourceName = modelData.name; removal.open() } }
                    }
                }
            }
        }
    }
    Item { Layout.fillHeight: true; visible: !view.policy || !view.available }
}
