import QtQuick
import qs.AttachedPanels

Canvas {
    id: face
    readonly property int shoulder: 26
    readonly property real clockWidth: PanelState.clockWidth
    readonly property real clockDrop: PanelState.clockDrop
    property bool notch: true
    property bool connectorOnly: false
    onWidthChanged: requestPaint()
    onHeightChanged: requestPaint()
    onClockWidthChanged: requestPaint()
    onClockDropChanged: requestPaint()
    onPaint: {
        const c = getContext("2d")
        c.reset()
        const mid = width / 2
        const half = clockWidth / 2
        const left = shoulder, right = width - shoulder
        const bottom = height - (connectorOnly ? 0 : Math.min(height / 4, 7))
        const drop = notch ? Math.min(clockDrop, bottom * .6) : 0
        const flare = Math.min(28, bottom * (connectorOnly ? 1 : .55))
        const r = connectorOnly ? 0 : Math.min(22, bottom - flare)
        function sides() {
            c.moveTo(width, 0)
            c.bezierCurveTo(right + 7, 0, right, flare / 2, right, flare)
            c.lineTo(right, bottom - r)
            c.quadraticCurveTo(right, bottom, right - r, bottom)
            c.lineTo(left + r, bottom)
            c.quadraticCurveTo(left, bottom, left, bottom - r)
            c.lineTo(left, flare)
            c.bezierCurveTo(left, flare / 2, left - 7, 0, 0, 0)
        }
        c.beginPath()
        sides()
        c.lineTo(mid - half - 20, 0)
        c.bezierCurveTo(mid - half * .84, 0, mid - half * .67, drop, mid, drop)
        c.bezierCurveTo(mid + half * .67, drop, mid + half * .84, 0, mid + half + 20, 0)
        c.lineTo(width,0)
        c.closePath()
        const fill = c.createLinearGradient(0,0,0,Math.max(33,bottom))
        fill.addColorStop(0, "#323246")
        fill.addColorStop(Math.min(.96, 32/Math.max(34,bottom)), "#262639")
        fill.addColorStop(1, connectorOnly ? "#262639" : "#1d1e30")
        c.fillStyle = fill
        c.shadowBlur = 5; c.shadowOffsetY = 3; c.shadowColor = "rgba(12,10,26,.42)"
        c.fill()
        c.shadowBlur = 0; c.shadowOffsetY = 0; c.shadowColor = "transparent"
        c.beginPath()
        if (connectorOnly) {
            c.moveTo(width,0); c.bezierCurveTo(right+7,0,right,flare/2,right,flare); c.lineTo(right,bottom)
            c.moveTo(left,bottom); c.lineTo(left,flare); c.bezierCurveTo(left,flare/2,left-7,0,0,0)
        } else sides()
        c.lineWidth = 1
        c.strokeStyle = "#68657f"
        c.stroke()
    }
}
