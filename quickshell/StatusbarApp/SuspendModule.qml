import Quickshell
import QtQuick

// Suspend / sleep button
BarButton {
    label: "Suspend"
    iconSrc: "../shared/icons/suspend.svg"

    onClicked: {
        Quickshell.execDetached([
            Quickshell.env("HOME") + "/.config/ml4w/scripts/ml4w-power",
            "-s"
        ])
    }
}
