import Quickshell
import Quickshell.Io
import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import qs.CustomTheme

Item {
    id: root

    implicitWidth: 24
    implicitHeight: 24

    property bool collapsed: false
    property bool focused: false

    // Lets StatusbarWindow keep the pill expanded while
    // this popup is open.
    property bool popupOpen: popup.visible

    property string selectedType: "engine"
    property string selectedValue: "830029696"

    property int wallpaperVolume: 100

    property var videoWallpapers: []

    property string controller:
        Quickshell.env("HOME")
        + "/.config/ml4w/scripts/wallpaper-engine-control.fish"


    // ========================================================
    // WALLPAPER ENGINE ITEMS
    // ========================================================

    readonly property var engineWallpapers: [
        {
            "type": "engine",
            "id": "830029696",
            "name": "Default"
        },
        {
            "type": "engine",
            "id": "1214148605",
            "name": "Wallpaper 2"
        },
        {
            "type": "engine",
            "id": "1607205505",
            "name": "Wallpaper 3"
        },
        {
            "type": "engine",
            "id": "1932579816",
            "name": "Wallpaper 4"
        },
        {
            "type": "engine",
            "id": "3459421095",
            "name": "Wallpaper 5"
        },
        {
            "type": "engine",
            "id": "3521701418",
            "name": "Wallpaper 6"
        }
    ]


    readonly property var allWallpapers:
        engineWallpapers.concat(videoWallpapers)


    // ========================================================
    // OPEN / CLOSE
    // ========================================================

    function activate(): void {
        popup.visible = !popup.visible

        if (popup.visible) {
            statusProcess.exec([
                root.controller,
                "status"
            ])

            videosProcess.exec([
                root.controller,
                "videos"
            ])
        }
    }


    // ========================================================
    // TOP BAR ICON
    // ========================================================

    Rectangle {
        anchors.fill: parent

        radius: width / 2

        color: Theme.primary

        opacity:
            root.focused || iconHover.hovered
            ? 0.16
            : 0

        Behavior on opacity {
            NumberAnimation {
                duration: 120
            }
        }
    }


    Image {
        anchors.centerIn: parent

        width: 20
        height: 20

        source: "../shared/icons/wallpaper.svg"

        fillMode: Image.PreserveAspectFit
        smooth: true
    }


    HoverHandler {
        id: iconHover
    }


    MouseArea {
        anchors.fill: parent

        cursorShape: Qt.PointingHandCursor

        onClicked: root.activate()
    }


    // ========================================================
    // STATUS
    // ========================================================

    Process {
        id: statusProcess

        stdout: StdioCollector {
            onStreamFinished: {
                let output = this.text.trim()
                let values = output.split("\t")

                if (values.length < 3)
                    return

                root.selectedType = values[0]
                root.selectedValue = values[1]

                let volume = parseInt(values[2])

                if (!isNaN(volume)) {
                    root.wallpaperVolume = volume
                    volumeSlider.value = volume
                }
            }
        }
    }


    // ========================================================
    // LOAD PERMANENT VIDEO INDEX
    // ========================================================

    Process {
        id: videosProcess

        stdout: StdioCollector {
            onStreamFinished: {
                let text = this.text.trim()
                let videos = []

                if (text !== "") {
                    let lines = text.split("\n")

                    for (let i = 0; i < lines.length; ++i) {
                        let path = lines[i].trim()

                        if (path === "")
                            continue

                        let parts = path.split("/")
                        let filename = parts[parts.length - 1]

                        let prettyName =
                            filename.replace(/\.(mp4|m4v)$/i, "")

                        videos.push({
                            "type": "video",
                            "path": path,
                            "name": prettyName
                        })
                    }
                }

                root.videoWallpapers = videos
            }
        }
    }


    // ========================================================
    // FILE PICKER
    // ========================================================

    Process {
        id: filePickerProcess

        stdout: StdioCollector {
            onStreamFinished: {
                let path = this.text.trim()

                if (path === "")
                    return

                addVideoProcess.exec([
                    root.controller,
                    "add-video",
                    path
                ])
            }
        }
    }


    // ========================================================
    // ADD VIDEO
    // ========================================================

    Process {
        id: addVideoProcess

        stdout: StdioCollector {
            onStreamFinished: {
                let path = this.text.trim()

                if (path === "")
                    return

                // Refresh permanent list.
                videosProcess.exec([
                    root.controller,
                    "videos"
                ])

                // Select and immediately play newly-added file.
                root.selectedType = "video"
                root.selectedValue = path

                Quickshell.execDetached([
                    root.controller,
                    "set-video",
                    path
                ])
            }
        }
    }


    // ========================================================
    // POPUP
    // ========================================================

    PopupWindow {
        id: popup

        visible: false

        width: 380
        height: 440

        color: "transparent"

        // Clicking outside dismisses it.
        grabFocus: true

        // Attach directly underneath the status bar icon.
        anchor.item: root

        anchor.edges:
            Edges.Bottom | Edges.Right

        anchor.gravity:
            Edges.Bottom | Edges.Left

        anchor.margins.bottom: 10


        Rectangle {
            anchors.fill: parent

            radius: 12

            color: Theme.background

            border.width: 2
            border.color: Theme.primary


            ColumnLayout {
                anchors.fill: parent
                anchors.margins: 16

                spacing: 10


                // ============================================
                // HEADER
                // ============================================

                RowLayout {
                    Layout.fillWidth: true


                    Text {
                        text: "Wallpaper Engine"

                        color: Theme.primary

                        font.family: Theme.fontFamily
                        font.pixelSize: 17
                        font.bold: true
                    }


                    Item {
                        Layout.fillWidth: true
                    }


                    Text {
                        id: closeText

                        text: "×"

                        color: Theme.primary
                        font.pixelSize: 22


                        MouseArea {
                            anchors.fill: parent
                            anchors.margins: -8

                            cursorShape:
                                Qt.PointingHandCursor

                            onClicked:
                                popup.visible = false
                        }
                    }
                }


                Rectangle {
                    Layout.fillWidth: true
                    Layout.preferredHeight: 1

                    color: Theme.primary
                    opacity: 0.35
                }


                // ============================================
                // AUDIO
                // ============================================

                RowLayout {
                    Layout.fillWidth: true


                    Text {
                        text: "Wallpaper audio"

                        color: Theme.primary

                        font.family: Theme.fontFamily
                        font.pixelSize: 14
                    }


                    Item {
                        Layout.fillWidth: true
                    }


                    Text {
                        text:
                            Math.round(volumeSlider.value)
                            + "%"

                        color: Theme.primary

                        font.family: Theme.fontFamily
                        font.pixelSize: 14
                    }
                }


                Slider {
                    id: volumeSlider

                    Layout.fillWidth: true

                    from: 0
                    to: 100
                    stepSize: 1

                    value: root.wallpaperVolume


                    onMoved: {
                        root.wallpaperVolume =
                            Math.round(value)
                    }


                    // Apply once when slider is released so
                    // Wallpaper Engine / mpvpaper doesn't restart
                    // continuously while dragging.
                    onPressedChanged: {
                        if (!pressed) {
                            let newVolume =
                                Math.round(value)

                            root.wallpaperVolume =
                                newVolume

                            Quickshell.execDetached([
                                root.controller,
                                "volume",
                                newVolume.toString()
                            ])
                        }
                    }


                    background: Rectangle {
                        x:
                            volumeSlider.leftPadding

                        y:
                            volumeSlider.topPadding
                            + volumeSlider.availableHeight / 2
                            - height / 2

                        width:
                            volumeSlider.availableWidth

                        height: 6

                        radius: 3

                        color: Theme.background

                        border.width: 1
                        border.color: Theme.primary


                        Rectangle {
                            width:
                                volumeSlider.visualPosition
                                * parent.width

                            height: parent.height

                            radius: parent.radius

                            color: Theme.primary
                        }
                    }


                    handle: Rectangle {
                        x:
                            volumeSlider.leftPadding
                            + volumeSlider.visualPosition
                            * (
                                volumeSlider.availableWidth
                                - width
                            )

                        y:
                            volumeSlider.topPadding
                            + volumeSlider.availableHeight / 2
                            - height / 2

                        implicitWidth: 16
                        implicitHeight: 16

                        radius: 8

                        color: Theme.primary
                    }
                }


                Rectangle {
                    Layout.fillWidth: true
                    Layout.preferredHeight: 1

                    color: Theme.primary
                    opacity: 0.35
                }


                // ============================================
                // LIST TITLE
                // ============================================

                RowLayout {
                    Layout.fillWidth: true


                    Text {
                        text: "Wallpaper"

                        color: Theme.primary

                        font.family: Theme.fontFamily
                        font.pixelSize: 14
                        font.bold: true
                    }


                    Item {
                        Layout.fillWidth: true
                    }


                    Text {
                        text:
                            root.allWallpapers.length
                            + " available"

                        color: Theme.primary
                        opacity: 0.55

                        font.family: Theme.fontFamily
                        font.pixelSize: 11
                    }
                }


                // ============================================
                // SCROLLABLE WALLPAPER LIST
                // ============================================

                ListView {
                    id: wallpaperList

                    Layout.fillWidth: true
                    Layout.fillHeight: true

                    clip: true

                    spacing: 6

                    model: root.allWallpapers

                    boundsBehavior:
                        Flickable.StopAtBounds


                    ScrollBar.vertical: ScrollBar {
                        policy: ScrollBar.AsNeeded

                        contentItem: Rectangle {
                            implicitWidth: 4

                            radius: 2

                            color: Theme.primary
                            opacity: 0.65
                        }

                        background: Item {}
                    }


                    // ========================================
                    // WALLPAPER ITEM
                    // ========================================

                    delegate: Rectangle {
                        required property var modelData

                        width:
                            wallpaperList.width
                            - 10

                        height: 38

                        radius: 8


                        property bool selected:
                            modelData.type === "engine"
                            ? (
                                root.selectedType
                                    === "engine"
                                &&
                                root.selectedValue
                                    === modelData.id
                            )
                            : (
                                root.selectedType
                                    === "video"
                                &&
                                root.selectedValue
                                    === modelData.path
                            )


                        color:
                            wallpaperMouse.containsMouse
                            ? Theme.primary
                            : "transparent"


                        border.width:
                            selected ? 1 : 0

                        border.color:
                            Theme.primary


                        RowLayout {
                            anchors.fill: parent

                            anchors.leftMargin: 10
                            anchors.rightMargin: 10

                            spacing: 8


                            Text {
                                text:
                                    parent.parent.selected
                                    ? "●"
                                    : "○"

                                color:
                                    wallpaperMouse.containsMouse
                                    ? Theme.background
                                    : Theme.primary

                                font.pixelSize: 11
                            }


                            Text {
                                text: modelData.name

                                Layout.fillWidth: true

                                elide:
                                    Text.ElideRight

                                color:
                                    wallpaperMouse.containsMouse
                                    ? Theme.background
                                    : Theme.primary

                                font.family:
                                    Theme.fontFamily

                                font.pixelSize: 14

                                font.bold:
                                    parent.parent.selected
                            }


                            Text {
                                text:
                                    modelData.type === "engine"
                                    ? modelData.id
                                    : "VIDEO"

                                color:
                                    wallpaperMouse.containsMouse
                                    ? Theme.background
                                    : Theme.primary

                                opacity: 0.70

                                font.family:
                                    Theme.fontFamily

                                font.pixelSize: 11
                            }
                        }


                        MouseArea {
                            id: wallpaperMouse

                            anchors.fill: parent

                            hoverEnabled: true

                            cursorShape:
                                Qt.PointingHandCursor


                            onClicked: {
                                if (
                                    modelData.type
                                    === "engine"
                                ) {
                                    root.selectedType =
                                        "engine"

                                    root.selectedValue =
                                        modelData.id

                                    Quickshell.execDetached([
                                        root.controller,
                                        "set",
                                        modelData.id
                                    ])
                                } else {
                                    root.selectedType =
                                        "video"

                                    root.selectedValue =
                                        modelData.path

                                    Quickshell.execDetached([
                                        root.controller,
                                        "set-video",
                                        modelData.path
                                    ])
                                }
                            }
                        }
                    }


                    // ========================================
                    // ADD VIDEO — ALWAYS LAST ITEM
                    // ========================================

                    footer: Rectangle {
                        width:
                            wallpaperList.width
                            - 10

                        height: 52

                        color: "transparent"


                        Rectangle {
                            anchors {
                                left: parent.left
                                right: parent.right
                                bottom: parent.bottom
                            }

                            height: 40

                            radius: 8

                            color:
                                addFileMouse.containsMouse
                                ? Theme.primary
                                : "transparent"

                            border.width: 1
                            border.color: Theme.primary


                            RowLayout {
                                anchors.fill: parent

                                anchors.leftMargin: 12
                                anchors.rightMargin: 12

                                spacing: 9


                                Text {
                                    text: "+"

                                    color:
                                        addFileMouse.containsMouse
                                        ? Theme.background
                                        : Theme.primary

                                    font.family:
                                        Theme.fontFamily

                                    font.pixelSize: 20
                                    font.bold: true
                                }


                                Text {
                                    text: "Add video file…"

                                    color:
                                        addFileMouse.containsMouse
                                        ? Theme.background
                                        : Theme.primary

                                    font.family:
                                        Theme.fontFamily

                                    font.pixelSize: 14
                                    font.bold: true
                                }


                                Item {
                                    Layout.fillWidth: true
                                }


                                Text {
                                    text: "MP4 / M4V"

                                    color:
                                        addFileMouse.containsMouse
                                        ? Theme.background
                                        : Theme.primary

                                    opacity: 0.70

                                    font.family:
                                        Theme.fontFamily

                                    font.pixelSize: 11
                                }
                            }


                            MouseArea {
                                id: addFileMouse

                                anchors.fill: parent

                                hoverEnabled: true

                                cursorShape:
                                    Qt.PointingHandCursor


                                onClicked: {
                                    filePickerProcess.exec([
                                        "zenity",
                                        "--file-selection",
                                        "--title=Add video wallpaper",
                                        "--file-filter=Video wallpapers | *.mp4 *.m4v"
                                    ])
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
