import QtQuick

// The rail and the clock share one silhouette. The small extra canvas margin
// lets the curved lower edge cast a shadow without enlarging the input region.
Canvas {
    id: face
    required property real railHeight
    required property real wellWidth
    required property real drop
    required property real cornerRadius
    required property color rimTop
    required property color rimBottom
    required property real rimWidth
    readonly property int inset: 9

    onRailHeightChanged: requestPaint()
    onWellWidthChanged: requestPaint()
    onDropChanged: requestPaint()
    onCornerRadiusChanged: requestPaint()
    onRimTopChanged: requestPaint()
    onRimBottomChanged: requestPaint()
    onRimWidthChanged: requestPaint()
    onWidthChanged: requestPaint()
    onHeightChanged: requestPaint()

    onPaint: {
        const c = getContext("2d")
        c.reset()
        const x = inset + 0.75
        const y = 0
        const right = width - x
        const mid = width / 2
        const h = railHeight
        const half = wellWidth / 2
        const end = h + drop
        const r = Math.min(cornerRadius, h / 2)

        function outline() {
            c.beginPath()
            c.moveTo(x + r, y)
            c.lineTo(right - r, y)
            c.quadraticCurveTo(right, y, right, y + r)
            c.lineTo(right, h - r)
            c.quadraticCurveTo(right, h, right - r, h)
            c.lineTo(mid + half + 20, h)
            c.bezierCurveTo(mid + half * .84, h, mid + half * .67, end, mid, end)
            c.bezierCurveTo(mid - half * .67, end, mid - half * .84, h, mid - half - 20, h)
            c.lineTo(x + r, h)
            c.quadraticCurveTo(x, h, x, h - r)
            c.lineTo(x, y + r)
            c.quadraticCurveTo(x, y, x + r, y)
            c.closePath()
        }

        c.save()
        outline()
        c.shadowColor = "rgba(13,11,33,0.55)"
        c.shadowBlur = 7
        c.shadowOffsetY = 3
        const base = c.createLinearGradient(0, y, 0, end)
        base.addColorStop(0, "#55536d")
        base.addColorStop(.21, "#44435b")
        base.addColorStop(.78, "#333347")
        base.addColorStop(1, "#45405e")
        c.fillStyle = base
        c.fill()
        c.restore()

        c.save()
        outline()
        c.clip()
        const tint = c.createLinearGradient(x, 0, right, 0)
        tint.addColorStop(0, "rgba(107,128,203,0.31)")
        tint.addColorStop(.36, "rgba(32,40,72,0.12)")
        tint.addColorStop(.65, "rgba(44,40,74,0.10)")
        tint.addColorStop(1, "rgba(120,88,135,0.24)")
        c.fillStyle = tint
        c.fillRect(x, 0, right - x, end + 1)

        if (half > 0) {
            c.beginPath()
            c.moveTo(mid - half - 16, -1)
            c.bezierCurveTo(mid - half - 2, 0, mid - half, 8, mid - half, 18)
            c.lineTo(mid - half, h * .53)
            c.bezierCurveTo(mid - half, h + 1, mid - half * .60, end - 3, mid, end - 3)
            c.bezierCurveTo(mid + half * .60, end - 3, mid + half, h + 1, mid + half, h * .53)
            c.lineTo(mid + half, 18)
            c.bezierCurveTo(mid + half, 8, mid + half + 2, 0, mid + half + 16, -1)
            c.closePath()
            const well = c.createLinearGradient(0, 0, 0, end)
            well.addColorStop(0, "#252739")
            well.addColorStop(.72, "#1c1e30")
            well.addColorStop(1, "#39334f")
            c.fillStyle = well
            c.fill()
            const glint = c.createLinearGradient(mid - 32, 0, mid + 32, 0)
            glint.addColorStop(0, "#9878d7")
            glint.addColorStop(.5, "#e5cfff")
            glint.addColorStop(1, "#b395fa")
            c.beginPath()
            c.moveTo(mid - 30, end - 4.9)
            c.quadraticCurveTo(mid, end - .8, mid + 30, end - 4.9)
            c.lineTo(mid + 32, end - .8)
            c.quadraticCurveTo(mid, end + 3, mid - 32, end - .8)
            c.closePath()
            c.fillStyle = glint
            c.fill()
        }
        c.restore()
        if (rimWidth > 0) {
            outline()
            const rim = c.createLinearGradient(0, 0, 0, end)
            rim.addColorStop(0, rimTop.toString())
            rim.addColorStop(1, rimBottom.toString())
            c.strokeStyle = rim
            c.lineWidth = Math.min(3, rimWidth)
            c.stroke()
        }
    }
}
