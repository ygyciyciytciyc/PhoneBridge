pragma Singleton
import QtQuick

QtObject {
    property var bar: null
    property real railBottom: 61
    property real clockWidth: 130
    property real clockDrop: 13
    property string current: ""
    property var topPanel: null
    property var callCard: null
    function show(key): void { current = key }
    function dismiss(key): void { if (current === key) current = "" }
    function toggle(key): void { current = current === key ? "" : key }
}
