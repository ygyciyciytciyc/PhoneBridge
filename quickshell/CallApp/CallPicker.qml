import QtQuick
import qs.AttachedPanels

AttachedPanel {
    id: panel
    required property CallSession session
    signal chosen(string key)
    panelKey: "call-picker"
    bodyWidth: 450
    bodyHeight: 318
    CallPickerView {
        anchors.fill: parent
        session: panel.session
        onChosen: key => panel.chosen(key)
        onBackRequested: PanelState.show("phone-companion")
        onCloseRequested: panel.close()
    }
}
