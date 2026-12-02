import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import QtCore
import Qt.labs.folderlistmodel
import qs.StatusbarApp.BarTheme

ColumnLayout {
    id: view
    property url folder: StandardPaths.writableLocation(StandardPaths.HomeLocation)
    signal chosen(string path)
    signal cancel()
    function path(url) { return decodeURIComponent(String(url).replace(/^file:\/\//,"")) }
    function openAt(file) {
        const name = String(file || "")
        folder = name.startsWith("/") && name.lastIndexOf("/") > 0 ? "file://" + name.slice(0,name.lastIndexOf("/")).split("/").map(encodeURIComponent).join("/") : StandardPaths.writableLocation(StandardPaths.HomeLocation)
    }
    spacing: 8
    RowLayout {
        Layout.fillWidth: true
        CallButton { implicitWidth: 29; implicitHeight: 28; symbol:"back"; accessibleLabel:"Cancel file selection"; objectName:"files-back"; onClicked:view.cancel() }
        PhoneText { Layout.fillWidth: true; text:"Choose an audio file"; font.pixelSize:20; font.weight:Font.DemiBold }
        CallButton { symbol:"up"; text:"Up"; implicitHeight:28; enabled:!!files.parentFolder.toString(); onClicked:view.folder=files.parentFolder }
        CallButton { text:"Home"; implicitHeight:28; onClicked:view.folder=StandardPaths.writableLocation(StandardPaths.HomeLocation) }
    }
    PhoneText { Layout.fillWidth:true; text:view.path(view.folder); color:Theme.muted; elide:Text.ElideLeft }
    FolderListModel {
        id:files; folder:view.folder; showDirsFirst:true; showDotAndDotDot:false; caseSensitive:false
        nameFilters:["*.mp3","*.wav","*.flac","*.ogg","*.oga","*.opus","*.m4a","*.aac","*.aif","*.aiff"]
    }
    ListView {
        Layout.fillWidth:true; Layout.fillHeight:true; clip:true; model:files; spacing:2; boundsBehavior:Flickable.StopAtBounds
        ScrollBar.vertical:ScrollBar {}
        delegate:AbstractButton {
            id:row
            required property string fileName
            required property bool fileIsDir
            required property url fileUrl
            width:ListView.view.width; height:32; padding:0; hoverEnabled:true
            Accessible.name:fileName; objectName:"file-"+fileName
            onClicked: if(fileIsDir) view.folder=fileUrl; else view.chosen(view.path(fileUrl))
            background: Rectangle { radius:7; color:row.hovered || row.visualFocus ? Theme.hover : "transparent" }
            contentItem: Item {
                RowLayout {
                    anchors.fill:parent; anchors.leftMargin:8; spacing:9
                    CallIcon { symbol:row.fileIsDir?"folder":"music"; ink:row.fileIsDir?Theme.muted:Theme.primary; Layout.preferredWidth:16;Layout.preferredHeight:16 }
                    PhoneText { Layout.fillWidth:true; text:row.fileName }
                }
            }
        }
        PhoneText { anchors.centerIn:parent; visible:files.status===FolderListModel.Ready && !files.count; text:"No audio files in this folder"; color:Theme.muted }
    }
}
