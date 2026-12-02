import QtQuick
import qs.StatusbarApp.BarTheme

Item {
    id: root

    property var bars: []
    property var temperatures: []
    property bool showTemperatures: true
    property bool showTimes: true
    property real gap: 0.75
    property real intensityCeiling: 0

    readonly property real topBand: showTemperatures ? 10 : 1
    readonly property real bottomBand: showTimes ? 8 : 1
    readonly property real graphHeight: Math.max(3, height - topBand - bottomBand)
    readonly property real observedMax: {
        let m = 0
        for (let i = 0; i < bars.length; ++i)
            m = Math.max(m, Number(bars[i]?.rate ?? 0))
        return m
    }
    readonly property real scaleMax: {
        if (intensityCeiling > 0)
            return intensityCeiling
        const m = observedMax
        if (m <= 0.25) return 0.25
        if (m <= 0.5) return 0.5
        if (m <= 1) return 1
        if (m <= 2) return 2
        if (m <= 4) return 4
        if (m <= 8) return 8
        return Math.ceil(m / 5) * 5
    }
    readonly property real columnWidth: bars.length > 0
        ? Math.max(1, (width - gap * (bars.length - 1)) / bars.length)
        : 1

    // Extremely subtle hour guides so the 36 columns remain the main visual.
    Repeater {
        model: [0, 12, 24, 35]
        delegate: Rectangle {
            required property int index
            required property var modelData
            x: Math.min(root.width - 1, Number(modelData) * (root.columnWidth + root.gap))
            y: root.topBand
            width: 1
            height: root.graphHeight
            color: Theme.on_background
            opacity: index === 0 ? 0.13 : 0.07
        }
    }

    Repeater {
        model: root.bars
        delegate: Rectangle {
            required property int index
            required property var modelData

            readonly property real value: Math.max(0, Number(modelData?.rate ?? 0))
            width: root.columnWidth
            height: value <= 0
                ? 1
                : Math.max(2, root.graphHeight * Math.min(1, value / root.scaleMax))
            x: index * (root.columnWidth + root.gap)
            y: root.topBand + root.graphHeight - height
            radius: Math.min(1.5, width / 2)
            color: Theme.primary
            opacity: value <= 0 ? 0.13 : 0.34 + 0.66 * Math.min(1, value / root.scaleMax)
        }
    }

    Repeater {
        model: root.showTemperatures ? root.temperatures : []
        delegate: Text {
            required property int index
            required property var modelData
            text: Math.round(Number(modelData?.temp ?? 0)) + "°"
            color: Theme.on_background
            opacity: 0.88
            font.family: Theme.fontFamily
            font.pixelSize: 8
            font.bold: true
            x: {
                const n = Math.max(1, root.temperatures.length - 1)
                const raw = (root.width - width) * index / n
                return Math.max(0, Math.min(root.width - width, raw))
            }
            y: -1
        }
    }

    Repeater {
        model: root.showTimes ? ["now", "+1h", "+2h", "+3h"] : []
        delegate: Text {
            required property int index
            required property var modelData
            text: modelData
            color: Theme.on_background
            opacity: 0.48
            font.family: Theme.fontFamily
            font.pixelSize: 7
            x: {
                const raw = (root.width - width) * index / 3
                return Math.max(0, Math.min(root.width - width, raw))
            }
            y: root.height - height + 1
        }
    }
}
