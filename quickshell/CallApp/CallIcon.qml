import QtQuick
import QtQuick.Shapes

Item {
    id: icon
    required property string symbol
    property bool filled: false
    property color ink: "#f6f5ff"
    implicitWidth: 20; implicitHeight: 20
    readonly property var paths: ({
        "phone": "M5 3.5 Q4 3.4 3.4 4.5 C.6 10 13.8 23.2 19.5 20.7 Q21 20 21 18.8 L21 16.7 Q21 16.2 20.4 16 L16.4 14.4 Q15.8 14.2 15.4 14.7 L13.9 16.2 Q10 14 7.7 10.1 L9.3 8.6 Q9.9 8.1 9.6 7.4 L8.1 3.8 Q8 3.4 7.4 3.4 Z",
        "end": "M2.5 13.1 C5.7 6.9 18.3 6.9 21.5 13.1 L21 16.4 L16.6 16.1 L16.1 13.4 Q12 11.6 7.9 13.4 L7.4 16.1 L3 16.4 Z",
        "video": "M3 5.5 H14.4 Q16 5.5 16 7 V17 Q16 18.5 14.4 18.5 H3.8 Q2.5 18.5 2.5 17 V7 Q2.5 5.5 3.8 5.5 Z M16 10 L21.5 6.7 V17.4 L16 14",
        "video-off": "M3 3 L21 21 M5.5 5.5 H14 Q16 5.5 16 7 V10 L21 7 V17 M16 16.5 V17 Q16 18.5 14.5 18.5 H4 Q2.5 18.5 2.5 17 V7.5",
        "device": "M7.5 2.5 H16.5 Q18 2.5 18 4 V20 Q18 21.5 16.5 21.5 H7.5 Q6 21.5 6 20 V4 Q6 2.5 7.5 2.5 Z M10.5 18.4 H13.5",
        "edit": "M4 20 L8.6 19 L20 7.6 L16.4 4 L5 15.4 Z M14.5 6 L18 9.5",
        "speech": "M3 4.5 H21 V16 H10 L5.5 20 V16 H3 Z M7.5 9 H16.5 M7.5 12 H13.5",
        "voicemail": "M6.5 16.7 A4.7 4.7 0 1 1 6.5 7.3 A4.7 4.7 0 0 1 6.5 16.7 H17.5 A4.7 4.7 0 1 0 17.5 7.3 A4.7 4.7 0 0 0 17.5 16.7",
        "received": "M18 5 L6 17 M6 8.6 V17.8 H15.2",
        "sent": "M6 17 L18 5 M9.3 5 H18.2 V13.8",
        "down": "M5.5 9 L12 15 L18.5 9",
        "up": "M5.5 15 L12 9 L18.5 15",
        "close": "M6.5 6.5 L17.5 17.5 M17.5 6.5 L6.5 17.5",
        "minus": "M5 12 H19",
        "expand": "M14 4 H20 V10 M20 4 L13.3 10.7 M10 20 H4 V14 M4 20 L10.7 13.3",
        "mic": "M9 5.5 A3 3 0 0 1 15 5.5 V12 A3 3 0 0 1 9 12 Z M5.5 11.5 V12 A6.5 6.5 0 0 0 18.5 12 V11.5 M12 18.5 V21.5 M9 21.5 H15",
        "mic-off": "M3 3 L21 21 M9.1 5.9 A3 3 0 0 1 15 5.5 V11.5 M9 9 V12 A3 3 0 0 0 14 14 M5.5 11.5 V12 A6.5 6.5 0 0 0 16.8 16.4 M18.1 14.3 Q18.5 13.3 18.5 11.5 M12 18.5 V21.5 M9 21.5 H15",
        "speaker": "M3 9 H7 L12 5 V19 L7 15 H3 Z M15.5 8.5 Q19 12 15.5 15.5 M18 5.5 Q24 12 18 18.5",
        "keypad": "M5 5 h.45 M12 5 h.45 M19 5 h.45 M5 12 h.45 M12 12 h.45 M19 12 h.45 M5 19 h.45 M12 19 h.45 M19 19 h.45",
        "more": "M4 12 h.45 M12 12 h.45 M20 12 h.45",
        "share": "M3 4.5 H21 V16.8 H3 Z M12 17 V20 M7.5 20 H16.5",
        "layout": "M3.5 3.5 H10 V10 H3.5 Z M14 3.5 H20.5 V10 H14 Z M3.5 14 H10 V20.5 H3.5 Z M14 14 H20.5 V20.5 H14 Z",
        "switch": "M3 8 H19 L15 4 M21 16 H5 L9 20",
        "history": "M4 10 A8.5 8.5 0 1 1 5 17 M4 4.5 V10 H9.5 M12 7 V12 L15.5 14",
        "contacts": "M15.5 7.5 A3.5 3.5 0 1 1 8.5 7.5 A3.5 3.5 0 1 1 15.5 7.5 M4.5 20 V18.5 C4.5 12.5 19.5 12.5 19.5 18.5 V20 Z",
        "search": "M16.5 10.5 A6 6 0 1 1 4.5 10.5 A6 6 0 1 1 16.5 10.5 M15 15 L21 21",
        "star": "M12 2.8 L14.9 8.6 L21.5 9.5 L16.7 14.2 L17.9 20.8 L12 17.7 L6.1 20.8 L7.2 14.2 L2.5 9.5 L9.1 8.6 Z",
        "add": "M12 4.5 V19.5 M4.5 12 H19.5",
        "chevron": "M9 5 L16 12 L9 19",
        "back": "M15 5 L8 12 L15 19",
        "calendar": "M4 5.5 H20 V20 H4 Z M4 10 H20 M8 3 V7 M16 3 V7 M8 14 H12",
        "settings": "M9 3 H15 L15.6 5.5 L18 6.8 L20.4 6 L22 9 L20.2 11 V13 L22 15 L20.4 18 L18 17.2 L15.6 18.5 L15 21 H9 L8.4 18.5 L6 17.2 L3.6 18 L2 15 L3.8 13 V11 L2 9 L3.6 6 L6 6.8 L8.4 5.5 Z M15.2 12 A3.2 3.2 0 1 1 8.8 12 A3.2 3.2 0 1 1 15.2 12",
        "music": "M9 17 V5 L20 3 V15 M9 9 L20 7 M9 17 A3.1 2.4 0 1 1 2.8 17 A3.1 2.4 0 1 1 9 17 M20 15 A3.1 2.4 0 1 1 13.8 15 A3.1 2.4 0 1 1 20 15",
        "disc": "M22 12 A10 10 0 1 1 2 12 A10 10 0 1 1 22 12 M14.5 12 A2.5 2.5 0 1 1 9.5 12 A2.5 2.5 0 1 1 14.5 12 M6 9 Q7 6 10 5",
        "bell-off": "M3 3 L21 21 M5 10 V13 L3.5 17 H16 M8 5 A6 6 0 0 1 18 10 V13 M10 20 Q12 22 14 20",
        "play": "M7 4.5 L20 12 L7 19.5 Z",
        "stop": "M6 6 H18 V18 H6 Z",
        "folder": "M3 7 V5 H10 L12 8 H21 V19 H3 Z",
        "bell": "M4 17 L6.5 14 V9 A5.5 5.5 0 0 1 17.5 9 V14 L20 17 Z M10 20 Q12 22 14 20",
        "check": "M4.5 12.5 L9 17 L19.5 6.5",
        "backspace": "M9 5 H21 V19 H9 L2.5 12 Z M11 9 L17 15 M17 9 L11 15"
    })
    Item {
        width: 24; height: 24; anchors.centerIn: parent
        scale: Math.min(icon.width, icon.height) / 24
        Shape {
            anchors.fill: parent
            ShapePath {
                strokeColor: icon.ink
                strokeWidth: ["more","keypad"].includes(icon.symbol) ? 3.4 : 1.8
                fillColor: icon.filled ? icon.ink : "transparent"; capStyle: ShapePath.RoundCap; joinStyle: ShapePath.RoundJoin
                PathSvg { path: icon.paths[icon.symbol] ?? "" }
            }
        }
    }
}
