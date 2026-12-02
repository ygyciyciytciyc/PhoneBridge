import QtQuick
import QtQuick.Layouts
import qs.StatusbarApp.BarTheme

Flickable {
    id: wing
    required property var sections
    required property var components
    required property bool expanded
    signal modulesChanged()
    implicitWidth: cards.implicitWidth
    contentWidth: Math.max(width, cards.implicitWidth)
    contentHeight: height
    flickableDirection: Flickable.HorizontalFlick
    boundsBehavior: Flickable.StopAtBounds
    interactive: contentWidth > width + 1
    clip: true

    function modules(): var {
        const result = []
        for (let i = 0; i < sectionRepeater.count; ++i) {
            const card = sectionRepeater.itemAt(i)
            if (!card) continue
            for (let j = 0; j < card.slots.count; ++j) {
                const slot = card.slots.itemAt(j)
                if (slot && slot.shown) result.push(slot.module)
            }
        }
        return result
    }

    function reveal(item): void {
        if (!interactive || !item) return
        let ancestor = item
        while (ancestor && ancestor !== contentItem) ancestor = ancestor.parent
        if (!ancestor) return
        const x = item.mapToItem(contentItem, 0, 0).x
        if (x < contentX) contentX = Math.max(0, x - 5)
        else if (x + item.width > contentX + width)
            contentX = Math.min(contentWidth - width, x + item.width - width + 5)
    }

    RowLayout {
        id: cards
        width: wing.contentWidth
        height: wing.height
        spacing: 6
        Repeater {
            id: sectionRepeater
            model: wing.sections
            delegate: Rectangle {
                id: card
                required property var modelData
                property alias slots: slotRepeater
                readonly property string kind: modelData.kind
                readonly property bool feature: kind === "weather" || kind === "ytmusic"
                readonly property bool stretch: feature || ["financialalerts", "timers", "updates", "system", "swaync"].includes(kind)
                readonly property int pad: feature ? 2 : kind === "lock" || kind === "swaync" ? 4 : 7
                implicitWidth: cells.implicitWidth + 2 * pad
                implicitHeight: Math.min(wing.height - 4, feature ? 49 : 40)
                Layout.fillWidth: stretch
                Layout.minimumWidth: implicitWidth
                Layout.maximumWidth: stretch ? Infinity : implicitWidth
                Layout.alignment: Qt.AlignVCenter
                visible: cells.implicitWidth > 0
                radius: Math.min(15, height / 2)
                gradient: Gradient {
                    GradientStop { position: 0; color: "#e52a2c40" }
                    GradientStop { position: 1; color: "#ef202132" }
                }
                border.width: 1
                border.color: "#32898aa5"

                RowLayout {
                    id: cells
                    anchors.fill: parent
                    anchors.leftMargin: card.pad
                    anchors.rightMargin: card.pad
                    spacing: card.kind === "system" ? 2 : 0
                    Repeater {
                        id: slotRepeater
                        model: card.modelData.entries
                        delegate: Item {
                            id: slot
                            required property int index
                            required property var modelData
                            readonly property string key: modelData.key
                            property alias module: loader.item
                            readonly property bool shown: !!module && module.collapsed !== true
                                && (wing.expanded || modelData.pinned)
                            readonly property bool divider: index > 0 && (card.kind === "timers"
                                || (card.kind === "system" && (key === "systemtray" || key === "power")))
                            readonly property int indent: divider ? 9 : 0
                            visible: shown
                            implicitWidth: module ? module.implicitWidth + indent : 0
                            implicitHeight: module ? module.implicitHeight : 0
                            Layout.fillWidth: card.stretch
                            Layout.minimumWidth: implicitWidth
                            Layout.alignment: Qt.AlignVCenter
                            onShownChanged: wing.modulesChanged()

                            Rectangle {
                                visible: slot.divider
                                x: 3
                                anchors.verticalCenter: parent.verticalCenter
                                width: 1
                                height: 15
                                color: "#565c5c77"
                            }
                            Loader {
                                id: loader
                                x: slot.indent
                                width: Math.max(0, slot.width - x)
                                height: item ? item.implicitHeight : 0
                                anchors.verticalCenter: parent.verticalCenter
                                sourceComponent: wing.components[slot.key] || null
                                onLoaded: wing.modulesChanged()
                            }
                        }
                    }
                }
            }
        }
    }
    Rectangle {
        parent: wing
        visible: wing.interactive
        anchors.bottom: parent.bottom
        height: 2
        radius: 1
        x: wing.visibleArea.xPosition * wing.width
        width: wing.visibleArea.widthRatio * wing.width
        color: Theme.primary
        opacity: .65
    }
}
