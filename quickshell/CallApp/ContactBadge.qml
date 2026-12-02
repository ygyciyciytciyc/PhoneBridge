import QtQuick
import qs.StatusbarApp.BarTheme

Rectangle {
    id: badge
    required property var person
    readonly property var colors: ["#675382", "#815867", "#415c77", "#56655d", "#86684c", "#64618a"]
    readonly property var inks: ["#f0e2ff", "#ffdae6", "#d9ecff", "#ddf7e7", "#ffecd3", "#e7e3ff"]
    readonly property int tone: person?.tone ?? 0
    readonly property string initials: (person?.name || "").trim().split(/\s+/).filter(Boolean).map(s => s[0]).filter((s,i,a) => !i || i===a.length-1).join("").toUpperCase()
    implicitWidth: 32; implicitHeight: 32; radius: width/2
    gradient: Gradient {
        GradientStop { position: 0; color: badge.colors[badge.tone] }
        GradientStop { position: 1; color: Qt.darker(badge.colors[badge.tone], 1.34) }
    }
    border.width: 1; border.color: Qt.alpha(badge.inks[tone], .2)
    PhoneText { anchors.centerIn: parent; text: badge.initials; font.pixelSize: Math.round(badge.width*.34); font.weight: Font.DemiBold; color: badge.inks[badge.tone] }
    CallIcon { visible: !badge.initials; anchors.centerIn: parent; width: parent.width*.45; height: width; symbol: "contacts"; ink: badge.inks[badge.tone] }
}
