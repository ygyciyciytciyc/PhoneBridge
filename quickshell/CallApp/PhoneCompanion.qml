import QtQuick
import Quickshell
import Quickshell.Wayland
import qs.AttachedPanels

AttachedPanel {
    id: panel
    required property CallSession session
    required property PhoneBook book
    required property RingtoneAudio sound
    required property LivePhoneBridge live
    property alias page: content.page
    signal dialRequested(string mode, var party)
    signal ringRequested(var party)
    panelKey: "phone-companion"
    bodyWidth: content.implicitWidth
    bodyHeight: content.implicitHeight
    WlrLayershell.keyboardFocus: WlrKeyboardFocus.OnDemand

    CompanionView {
        id: content
        anchors.fill: parent
        session: panel.session
        book: panel.book
        sound: panel.sound
        live: panel.live
        narrow: panel.width < 620
        isOpen: panel.isOpen
        panelBusy: !!PanelState.current
        onOpenRequested: panel.open()
        onCloseRequested: panel.close()
        onPreviewsRequested: PanelState.show("call-picker")
        onBackupsRequested: Quickshell.execDetached([Quickshell.env("HOME") + "/.local/bin/phonebridge-backups"])
        onRemoteRequested: Quickshell.execDetached([Quickshell.env("HOME") + "/.local/bin/phonebridge-remote"])
        onDialRequested: (mode, party) => panel.dialRequested(mode, party)
        onRingRequested: party => panel.ringRequested(party)
    }
}
