import Quickshell
import QtQuick

// Locks the session using the same action as the PowerApp lock button.
BarButton {
    label: "Lock PC"
    implicitWidth: 37
    implicitHeight: 36
    iconSize: 21
    iconSrc: "../shared/icons/lock.svg"

    onClicked: {
        Quickshell.execDetached(["bash", "-c",
            Quickshell.env("HOME") + "/.config/ml4w/scripts/ml4w-power -l"])
    }
}
