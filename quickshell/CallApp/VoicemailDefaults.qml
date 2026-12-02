import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import qs.StatusbarApp.BarTheme

ColumnLayout {
    id: view
    required property VoicemailStore library
    property string number: ""
    readonly property string normalized: library.book.key(number)
    readonly property string assigned: normalized ? library.prefs.assignments[normalized] || "" : library.prefs.globalId
    readonly property var rows: {
        const people = library.book.contacts.slice()
        const known = people.map(p => library.book.key(p.number))
        for (const n of Object.keys(library.prefs.assignments)) {
            if (!known.includes(n)) people.push({name:"",number:n})
        }
        if (normalized && !people.some(p => library.book.key(p.number) === normalized))
            people.push({name:"",number:number})
        return [{name:"Global fallback",number:""}].concat(people)
    }
    spacing: 9
    RowLayout {
        Layout.fillWidth: true; spacing: 6
        PhoneField {
            id: input; Layout.fillWidth: true; placeholderText: "Assign a phone number"; maximumLength: 64
            objectName: "vm-number"; onAccepted: if (view.library.book.dialable(text)) { view.number = text.trim(); clear() }
        }
        CallButton {
            text:"Choose"; objectName:"vm-choose-number"; enabled:view.library.book.dialable(input.text)
            onClicked:{ view.number = input.text.trim(); input.clear() }
        }
    }
    RowLayout {
        Layout.fillWidth: true; Layout.fillHeight: true; spacing: 12
        ListView {
            id: people; Layout.preferredWidth: view.width * .42; Layout.fillHeight: true
            clip: true; model: view.rows; spacing: 2; boundsBehavior: Flickable.StopAtBounds
            ScrollBar.vertical: ScrollBar {}
            delegate: AbstractButton {
                id: person
                required property var modelData
                readonly property string digits: view.library.book.key(modelData.number)
                readonly property bool current: view.normalized === digits
                width: people.width; height: 45; hoverEnabled: true; padding: 0
                objectName: "vm-caller-" + (digits || "global"); Accessible.name: modelData.name || modelData.number
                onClicked: view.number = modelData.number
                background: Rectangle {
                    radius: 8; color: person.current ? "#3d334d" : person.hovered ? Theme.hover : "transparent"
                    border.width: person.visualFocus ? 1 : 0; border.color: Theme.primary
                }
                contentItem: Item {
                    RowLayout {
                        anchors.fill: parent; anchors.leftMargin: 8; anchors.rightMargin: 8; spacing: 9
                        CallIcon { Layout.preferredWidth: 17; Layout.preferredHeight: 17; symbol: person.digits ? "contacts" : "voicemail"; ink: person.current ? Theme.primary : Theme.muted }
                        ColumnLayout {
                            Layout.fillWidth: true; spacing: 1
                            PhoneText { Layout.fillWidth: true; text: person.modelData.name || person.modelData.number; font.weight: Font.Medium }
                            PhoneText { Layout.fillWidth: true; text: person.modelData.name && person.digits ? person.modelData.number : person.digits ? view.library.forNumber(person.digits).name : "Unassigned & unknown callers"; font.pixelSize: 11; color: Theme.muted }
                        }
                    }
                }
            }
        }
        Rectangle { Layout.fillHeight: true; width: 1; color: "#484052" }
        ColumnLayout {
            Layout.fillWidth: true; Layout.fillHeight: true; spacing: 6
            PhoneText {
                Layout.fillWidth: true; font.weight: Font.DemiBold; font.pixelSize: 15
                text: view.number ? (view.library.book.person(view.number)?.name || view.number) : "Global fallback"
            }
            ListView {
                id: choices; Layout.fillWidth: true; Layout.fillHeight: true
                model: (view.normalized ? [{id:"",name:"Use global fallback"}] : []).concat(view.library.greetings)
                clip: true; spacing: 2; boundsBehavior: Flickable.StopAtBounds
                ScrollBar.vertical: ScrollBar {}
                delegate: GreetingOption {
                    required property var modelData
                    width: choices.width; label: modelData.name; selected: view.assigned === modelData.id
                    note: modelData.id === "" ? view.library.fallback().name : ""
                    objectName: "vm-default-" + (modelData.id || "inherit")
                    onClicked: if (view.normalized) view.library.assign(view.number,modelData.id); else view.library.setGlobal(modelData.id)
                }
            }
        }
    }
}
