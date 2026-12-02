import Quickshell
import Quickshell.Hyprland
import QtQuick
import QtQuick.Layouts
import qs.StatusbarApp.BarTheme
import qs.AttachedPanels

AttachedPanel {
    id: popup
    panelKey: "weather"
    bodyWidth: hasForecast ? 790 : 360
    bodyHeight: hasForecast ? 484 : 120
    required property var weatherData
    required property bool loading
    readonly property bool hasForecast: !!weatherData?.current
    signal retryRequested()

    function hm(iso) {
        if (!iso || iso.length < 5)
            return "--:--"
        const d = new Date(iso)
        if (!isNaN(d.getTime()))
            return Qt.formatTime(d, "HH:mm")
        return iso.slice(-5)
    }

    function dayName(iso) {
        const d = new Date(iso + "T12:00:00")
        return Qt.formatDate(d, "ddd")
    }

    function generatedTime() {
        return popup.hm(popup.weatherData?.generated ?? "")
    }

    RowLayout {
        anchors.fill: parent
        visible: !popup.hasForecast
        spacing: 12
        ColumnLayout {
            Layout.fillWidth: true
            Text { text: "Weather"; color: Theme.on_background; font.family: Theme.fontFamily; font.pixelSize: 20; font.weight: Font.DemiBold }
            Text { text: popup.loading ? "Loading forecast…" : "Forecast unavailable"; color: Theme.muted; font.family: Theme.fontFamily; font.pixelSize: 14 }
        }
        PanelButton { glyph: "⟳"; label: "Retry forecast"; visible: !popup.loading; onClicked: popup.retryRequested() }
    }
    ColumnLayout {
        visible: popup.hasForecast
        anchors.fill: parent
        spacing: 10

        RowLayout {
            Layout.fillWidth: true
            spacing: 16

            ColumnLayout {
                Layout.preferredWidth: 194
                spacing: 2

                Text {
                    text: popup.weatherData?.location ?? "Weather"
                    color: Theme.on_background
                    font.family: Theme.fontFamily
                    font.pixelSize: 14
                    font.bold: true
                }

                RowLayout {
                    spacing: 7
                    Text {
                        text: popup.weatherData?.current?.symbol ?? "•"
                        color: Theme.primary
                        font.family: Theme.fontFamily
                        font.pixelSize: 30
                    }
                    Text {
                        text: Math.round(Number(popup.weatherData?.current?.temp ?? 0)) + "°"
                        color: Theme.on_background
                        font.family: Theme.fontFamily
                        font.pixelSize: 42
                        font.bold: true
                    }
                }

                Text {
                    text: popup.weatherData?.current?.summary ?? ""
                    color: Theme.on_background
                    opacity: 0.65
                    font.family: Theme.fontFamily
                    font.pixelSize: 10
                }

                Text {
                    text: "feels " + Math.round(Number(popup.weatherData?.current?.feels ?? 0)) + "°   "
                          + Math.round(Number(popup.weatherData?.current?.min ?? 0)) + "° / "
                          + Math.round(Number(popup.weatherData?.current?.max ?? 0)) + "°"
                    color: Theme.on_background
                    opacity: 0.55
                    font.family: Theme.fontFamily
                    font.pixelSize: 9
                }
            }

            Rectangle {
                Layout.fillWidth: true
                Layout.preferredHeight: 126
                radius: 14
                color: Theme.surface_container

                ColumnLayout {
                    anchors.fill: parent
                    anchors.margins: 10
                    spacing: 3

                    RowLayout {
                        Layout.fillWidth: true
                        Text {
                            text: "3h precipitation"
                            color: Theme.on_background
                            font.family: Theme.fontFamily
                            font.pixelSize: 10
                            font.bold: true
                        }
                        Item { Layout.fillWidth: true }
                        Text {
                            text: (popup.weatherData?.next3h?.rain ?? 0) + " mm   ·   peak "
                                  + (popup.weatherData?.next3h?.peak_rate ?? 0) + " mm/h"
                            color: Theme.on_background
                            opacity: 0.55
                            font.family: Theme.fontFamily
                            font.pixelSize: 10
                        }
                    }

                    PrecipitationStrip {
                        Layout.fillWidth: true
                        Layout.fillHeight: true
                        bars: popup.weatherData?.strip ?? []
                        temperatures: popup.weatherData?.temp_anchors ?? []
                        gap: 2
                    }
                }
            }
        }

        RowLayout {
            Layout.fillWidth: true
            spacing: 7

            Repeater {
                model: [
                    ["☂", (popup.weatherData?.current?.pop ?? 0) + "%"],
                    ["↗", (popup.weatherData?.current?.wind ?? 0) + " " + (popup.weatherData?.current?.wind_dir ?? "")],
                    ["↯", (popup.weatherData?.current?.gust ?? 0) + " km/h"],
                    ["◌", (popup.weatherData?.current?.humidity ?? 0) + "%"],
                    ["↕", (popup.weatherData?.current?.pressure ?? 0) + " hPa"],
                    ["UV", String(popup.weatherData?.current?.uv ?? 0)]
                ]

                delegate: Rectangle {
                    required property var modelData
                    Layout.fillWidth: true
                    Layout.preferredHeight: 38
                    radius: 8
                    color: Theme.surface_container

                    Row {
                        anchors.centerIn: parent
                        spacing: 5
                        Text {
                            text: modelData[0]
                            color: Theme.primary
                            font.family: Theme.fontFamily
                            font.pixelSize: modelData[0] === "UV" ? 9 : 12
                            font.bold: true
                        }
                        Text {
                            text: modelData[1]
                            color: Theme.on_background
                            font.family: Theme.fontFamily
                            font.pixelSize: 9
                            font.bold: true
                        }
                    }
                }
            }
        }

        Rectangle {
            Layout.fillWidth: true
            Layout.preferredHeight: 96
            radius: 14
            color: Theme.surface_container

            RowLayout {
                anchors.fill: parent
                anchors.margins: 8
                spacing: 2

                Repeater {
                    model: (popup.weatherData?.hourly ?? []).slice(0, 12)
                    delegate: ColumnLayout {
                        required property var modelData
                        Layout.fillWidth: true
                        spacing: 1

                        Text {
                            Layout.alignment: Qt.AlignHCenter
                            text: popup.hm(modelData.time)
                            color: Theme.on_background
                            opacity: 0.45
                            font.family: Theme.fontFamily
                            font.pixelSize: 9
                        }
                        Text {
                            Layout.alignment: Qt.AlignHCenter
                            text: modelData.symbol
                            color: Theme.primary
                            font.family: Theme.fontFamily
                            font.pixelSize: 13
                        }
                        Text {
                            Layout.alignment: Qt.AlignHCenter
                            text: Math.round(Number(modelData.temp)) + "°"
                            color: Theme.on_background
                            font.family: Theme.fontFamily
                            font.pixelSize: 10
                            font.bold: true
                        }
                        Text {
                            Layout.alignment: Qt.AlignHCenter
                            text: modelData.pop + "%"
                            color: Theme.primary
                            opacity: 0.8
                            font.family: Theme.fontFamily
                            font.pixelSize: 9
                        }
                    }
                }
            }
        }

        Rectangle {
            Layout.fillWidth: true
            Layout.fillHeight: true
            radius: 14
            color: Theme.surface_container

            RowLayout {
                anchors.fill: parent
                anchors.margins: 10
                spacing: 14

                ColumnLayout {
                    Layout.fillWidth: true
                    Layout.fillHeight: true
                    spacing: 2

                    Repeater {
                        model: (popup.weatherData?.daily ?? []).slice(0, 7)
                        delegate: RowLayout {
                            required property var modelData
                            Layout.fillWidth: true

                            Text {
                                Layout.preferredWidth: 31
                                text: popup.dayName(modelData.date)
                                color: Theme.on_background
                                font.family: Theme.fontFamily
                                font.pixelSize: 9
                                font.bold: true
                            }
                            Text {
                                Layout.preferredWidth: 22
                                text: modelData.symbol
                                color: Theme.primary
                                font.family: Theme.fontFamily
                                font.pixelSize: 12
                            }
                            Text {
                                Layout.preferredWidth: 61
                                text: Math.round(Number(modelData.min)) + "°  " + Math.round(Number(modelData.max)) + "°"
                                color: Theme.on_background
                                font.family: Theme.fontFamily
                                font.pixelSize: 9
                            }
                            Text {
                                Layout.preferredWidth: 46
                                text: "☂ " + modelData.pop + "%"
                                color: Theme.primary
                                font.family: Theme.fontFamily
                                font.pixelSize: 10
                            }
                            Item { Layout.fillWidth: true }
                            Text {
                                text: modelData.rain + " mm"
                                color: Theme.on_background
                                opacity: 0.5
                                font.family: Theme.fontFamily
                                font.pixelSize: 10
                            }
                        }
                    }
                }

                Rectangle {
                    Layout.preferredWidth: 1
                    Layout.fillHeight: true
                    color: Theme.on_background
                    opacity: 0.10
                }

                ColumnLayout {
                    Layout.preferredWidth: 176
                    Layout.fillHeight: true
                    spacing: 7

                    Text {
                        text: "sunrise   " + popup.hm(popup.weatherData?.current?.sunrise ?? "")
                        color: Theme.on_background
                        font.family: Theme.fontFamily
                        font.pixelSize: 9
                    }
                    Text {
                        text: "sunset    " + popup.hm(popup.weatherData?.current?.sunset ?? "")
                        color: Theme.on_background
                        font.family: Theme.fontFamily
                        font.pixelSize: 9
                    }
                    Text {
                        text: "3h rain   " + (popup.weatherData?.next3h?.rain ?? 0) + " mm"
                        color: Theme.on_background
                        font.family: Theme.fontFamily
                        font.pixelSize: 9
                    }
                    Text {
                        text: "3h chance " + (popup.weatherData?.next3h?.max_pop ?? 0) + "%"
                        color: Theme.on_background
                        font.family: Theme.fontFamily
                        font.pixelSize: 9
                    }
                    Text {
                        readonly property var firstRain: popup.weatherData?.next3h?.first_rain_min
                        text: firstRain === null || firstRain === undefined
                            ? "rain start  —"
                            : (firstRain <= 0 ? "rain start  now" : "rain start  +" + firstRain + "m")
                        color: Theme.on_background
                        font.family: Theme.fontFamily
                        font.pixelSize: 9
                    }
                    Item { Layout.fillHeight: true }
                    Text {
                        text: (popup.weatherData?.stale ? "cached · " : "")
                              + "DWD ICON · " + popup.generatedTime()
                        color: Theme.on_background
                        opacity: 0.38
                        font.family: Theme.fontFamily
                        font.pixelSize: 9
                    }
                }
            }
        }
    }
}
