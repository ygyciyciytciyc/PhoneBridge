import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import qs.StatusbarApp.BarTheme

ColumnLayout {
    id: pad
    required property PhoneBook book
    required property string prefix
    property bool compact: false
    property bool available: true
    property string fallbackNumber: ""
    property alias number: field.text
    readonly property var matched: book.person(number)
    property bool editingNumber: false
    readonly property string offeredNumber: !editingNumber ? fallbackNumber : ""
    readonly property string destination: number.trim() || offeredNumber
    function resetDraft() { field.clear(); editingNumber = false }
    signal dial(string mode, string number)
    signal addRequested(string number)
    spacing: compact ? 5 : 8
    function insertDigit(digit) {
        editingNumber = true
        const start = field.selectionStart >= 0 ? field.selectionStart : field.cursorPosition
        const end = field.selectionEnd >= 0 ? field.selectionEnd : start
        if (field.length - (end-start) >= field.maximumLength) return
        field.remove(start, end)
        field.insert(start, digit); field.cursorPosition = start + digit.length
    }
    function erase() {
        const a = field.selectionStart, b = field.selectionEnd
        if (a !== b) { field.remove(a,b); field.cursorPosition = a }
        else if (field.cursorPosition > 0) {
            const pos = field.cursorPosition
            field.remove(pos-1,pos); field.cursorPosition = pos-1
        }
    }
    RowLayout {
        Layout.fillWidth: true; spacing: 6
        PhoneText { Layout.fillWidth: true; text: pad.compact ? "Quick keypad" : "Keypad"; font.pixelSize: pad.compact ? 15 : 21; font.weight: Font.DemiBold }
        PhoneText { visible: !!pad.matched && !pad.compact; text: pad.matched?.name || ""; Layout.maximumWidth: pad.width*.55; color: Theme.primary; font.pixelSize: 13 }
        CallButton {
            visible: !pad.compact && !pad.matched; implicitHeight: 27; symbol: "add"; iconSize: 13; text: "Add contact"; objectName: "add-contact"
            enabled: pad.book.dialable(pad.number)
            onClicked: pad.addRequested(pad.number)
        }
    }
    Item {
        Layout.fillWidth: true; implicitHeight: pad.compact ? 34 : 46
        PhoneField {
            id: field; anchors.fill: parent; rightPadding: 38
            font.pixelSize: pad.compact ? 14 : 22; font.features: {"tnum":1}
            placeholderText: pad.offeredNumber || (pad.compact ? "Enter number" : "Enter a number")
            onTextEdited: pad.editingNumber = true
            objectName: pad.prefix + "-number"; maximumLength: 48
            validator: RegularExpressionValidator { regularExpression: /[+0-9*#(). \-\/]*/ }
            onAccepted: if (pad.available && pad.book.dialable(pad.destination)) pad.dial("voice",pad.destination)
        }
        CallButton {
            anchors.right: parent.right; anchors.rightMargin: 5; anchors.verticalCenter: parent.verticalCenter
            implicitWidth: 30; implicitHeight: 26; fill: "transparent"; symbol: "backspace"; iconSize: 16
            enabled: !!field.text; accessibleLabel: "Delete digit"; objectName: pad.prefix + "-erase"; onClicked: pad.erase()
        }
    }
    GridLayout {
        Layout.fillWidth: true; Layout.fillHeight: true; Layout.minimumHeight: 96
        columns: 3; columnSpacing: pad.compact ? 4 : 7; rowSpacing: pad.compact ? 4 : 6
        Repeater {
            model: ["1","2","3","4","5","6","7","8","9","*","0","#"]
            delegate: AbstractButton {
                id: keyButton
                required property string modelData
                required property int index
                readonly property string letters: ["","ABC","DEF","GHI","JKL","MNO","PQRS","TUV","WXYZ","","+",""][index]
                property bool held: false
                Layout.fillWidth: true; Layout.fillHeight: true; Layout.preferredWidth: 1; Layout.preferredHeight: 1
                Layout.minimumHeight: pad.compact ? 22 : 29
                padding: 0; hoverEnabled: true; focusPolicy: Qt.StrongFocus
                Accessible.name: modelData === "0" ? "0, hold for plus" : modelData
                objectName: pad.prefix + "-key-" + modelData
                onPressed: held = false
                onPressAndHold: if (modelData === "0") { held = true; pad.insertDigit("+") }
                onClicked: if (!held) pad.insertDigit(modelData)
                background: Rectangle {
                    radius: pad.compact ? 7 : 10
                    color: keyButton.down ? "#4c405e" : keyButton.hovered ? "#3d3a50" : "#302f43"
                    border.color: keyButton.visualFocus ? Theme.primary : "#413e54"
                    Behavior on color { ColorAnimation { duration: 85 } }
                }
                contentItem: Item {
                    Column {
                        anchors.centerIn: parent; spacing: 0
                        PhoneText { anchors.horizontalCenter: parent.horizontalCenter; text: keyButton.modelData; font.pixelSize: pad.compact ? 16 : 20; font.weight: Font.Medium }
                        PhoneText { visible: !pad.compact && !!keyButton.letters; anchors.horizontalCenter: parent.horizontalCenter; text: keyButton.letters; font.pixelSize: 9; font.letterSpacing: 1; color: Theme.muted }
                    }
                }
                HoverHandler { cursorShape: Qt.PointingHandCursor }
            }
        }
    }
    PhoneDialActions {
        Layout.fillWidth: true; Layout.topMargin: pad.compact ? 1 : 3
        compact: pad.compact; prefix: pad.prefix; enabled: pad.available && pad.book.dialable(pad.destination)
        onDial: mode => pad.dial(mode, pad.destination)
    }
}
