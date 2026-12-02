import Quickshell
import QtQuick

// Opens the application launcher.
BarButton {
    label: "Launcher"
    iconSrc: "../shared/icons/launcher.svg"
    onClicked: {
        Quickshell.execDetached(["bash", "-c",
            Quickshell.env("HOME") + "/.config/hypr/scripts/launcher.sh"])
    }
}
