import Quickshell
import Quickshell.Wayland
import Quickshell.Hyprland
import Quickshell.Io
import QtQuick
import qs.StatusbarApp.BarTheme
import qs.AttachedPanels

PanelWindow {
    id: root

    Binding { target: PanelState; property: "bar"; value: root }
    Binding { target: PanelState; property: "railBottom"; value: pill.y + pill.height }
    Binding { target: PanelState; property: "clockWidth"; value: pill.wellWidth }
    Binding { target: PanelState; property: "clockDrop"; value: pill.drop }
    onBarEnabledChanged: if (!barEnabled) PanelState.current = ""

    // --- WAYLAND CONFIGURATION ---
    screen: Quickshell.screens.find(output => output.name === "DP-1") ?? Quickshell.screens[0]
    WlrLayershell.layer: WlrLayer.Top
    // Keyboard focus is owned by the HyprlandFocusGrab below (the same primitive
    // the Calendar/Power popups use), not by the layer-shell focus mode. A
    // WlrKeyboardFocus.Exclusive grab held the keyboard until Escape and left
    // running apps dead; OnDemand never grabbed from the keybinding at all. The
    // focus grab gives the bar the keyboard while expanded *and* fires onCleared
    // when the pointer/keyboard goes to another window, which is what hands focus
    // back to the app (and collapses the bar). Leave the layer-shell mode at its
    // default (None) so the two mechanisms don't fight.

    // Grabs the keyboard for the bar while it is expanded so SUPER + SPACE can
    // drive Left/Right/Return navigation, and releases it the moment the user
    // interacts with another window (clicking/entering an app) — which returns
    // the keyboard to that app and collapses the bar.
    HyprlandFocusGrab {
        windows: [root]
        active: root.barExpanded
        onCleared: root.barExpanded = false
    }

    // --- USER SETTINGS ---
    // One of two files is the "master" that feeds the settings object below:
    //
    //   1. ~/.config/ml4w-statusbar/statusbar.json — the user override. When this
    //      file EXISTS it is the master: every value is read from it and the
    //      Sidebar switches write their changes (enabled / alwaysExpanded) back
    //      into it. The shipped file is ignored while it exists.
    //   2. ~/.config/ml4w/settings/statusbar.json — the shipped fallback, used
    //      only when the override file is absent. It carries the dynamic state
    //      the SidebarApp writes (bar.enabled and bar.alwaysExpanded).
    //
    // The active master file is merged over the built-in defaults, so a partial
    // or entirely missing file still leaves every value defined.
    readonly property var defaultSettings: ({
        "bar":    { "height": 40, "reservedHeight": 72, "enabled": true, "alwaysExpanded": true },
        "pill":   { "collapsedWidth": 0, "expandedWidth": 1860, "radius": 29, "animationDuration": 350 },
        "modules": {"left": ["lock", "weather", "wallpaperengine"], "center": ["ytmusic", "clock", "financialalerts", "swaync", "eventcountdown", "eventcountdownoct"], "right": ["persistentstopwatch", "updates", "battery", "notes", "volume", "systemtray", "logo"], "hidden": ["wallpaperengine", "notes", "volume", "logo"]},
        "border": { "width": 1, "colorTop": "", "colorBottom": "" },
        "opacity":{ "collapsed": 0.94, "expanded": 0.97 },
        "clock":  { "format": "HH:mm" },
        "workspaces": { "count": 5 }
    })

    property var settings: defaultSettings

    // True while the user override file is present. Decides which file is the
    // master for both reads (applySettings) and writes (setEnabled /
    // setAlwaysExpanded).
    property bool overrideExists: false

    // User override / master file. When it loads it becomes the source of truth;
    // when it is absent (loadFailed) the shipped file takes over. printErrors is
    // off so a missing override does not log an error on every startup/reload.
    FileView {
        id: overrideFile
        path: Quickshell.env("HOME") + "/.config/ml4w-statusbar/statusbar.json"
        blockLoading: true
        printErrors: false
        onLoaded: { root.overrideExists = true; root.applySettings() }
        onLoadFailed: { root.overrideExists = false; root.applySettings() }
    }

    // Shipped fallback holding the dynamic state (enabled / alwaysExpanded), used
    // only when the override file is absent. Changes are not picked up
    // automatically; trigger a re-read explicitly with
    //   qs ipc call statusbar reload
    FileView {
        id: settingsFile
        path: Quickshell.env("HOME") + "/.config/ml4w/settings/statusbar.json"
        blockLoading: true
        onLoaded: root.applySettings()
    }

    // The active master file: the override when it exists, otherwise the shipped
    // file. The Sidebar switches write here and applySettings reads from here.
    function masterFile() {
        return root.overrideExists ? overrideFile : settingsFile
    }

    // Force a re-read of both settings files and re-apply them. reload()
    // refreshes each FileView from disk (re-firing onLoaded/onLoadFailed, which
    // re-runs applySettings with an up-to-date overrideExists).
    function reloadSettings(): void {
        overrideFile.reload()
        settingsFile.reload()
        applySettings()
    }

    // Merge one JSON document (given as text) over an already-built settings
    // object, key by key. The leading /* ... */ comment block is stripped so the
    // body stays valid for JSON.parse; empty or unparseable text is ignored so a
    // missing/partial file never clears previously merged values.
    function mergeSettings(merged, src): void {
        if (!src)
            return
        try {
            let raw = src.replace(/\/\*[\s\S]*?\*\//g, "")
            if (raw.trim() === "")
                return
            let parsed = JSON.parse(raw)
            for (let group in parsed)
                for (let key in parsed[group])
                    if (merged[group] !== undefined)
                        merged[group][key] = parsed[group][key]
        } catch (e) {
            console.warn("statusbar settings: could not parse a file,"
                + " ignoring it:", e)
        }
    }

    // Rebuild the settings object: the built-in defaults with the master file
    // merged on top. An explicit masterText can be passed (e.g. right after a
    // switch writes the master file) so the merge does not depend on the FileView
    // buffer having refreshed yet.
    function applySettings(masterText): void {
        let merged = JSON.parse(JSON.stringify(root.defaultSettings))
        let text = (masterText !== undefined) ? masterText : root.masterFile().text()
        mergeSettings(merged, text)
        root.settings = merged
    }

    // Persist a bar.<key> boolean into the master file and return the updated
    // text. A regex replace is used when the key is already present (so the
    // file's formatting/comments are kept); when the key is missing (e.g. an
    // override file that did not list it) it falls back to a JSON rewrite.
    function persistBarFlag(key, on): string {
        let file = root.masterFile()
        let src = file.text()
        let re = new RegExp('("' + key + '"\\s*:\\s*)(true|false)')
        let updated
        if (re.test(src)) {
            updated = src.replace(re, "$1" + (on ? "true" : "false"))
        } else {
            let obj
            try {
                obj = JSON.parse(src.replace(/\/\*[\s\S]*?\*\//g, ""))
            } catch (e) {
                obj = {}
            }
            if (typeof obj !== "object" || obj === null)
                obj = {}
            if (obj.bar === undefined)
                obj.bar = {}
            obj.bar[key] = on
            updated = JSON.stringify(obj, null, 4) + "\n"
        }
        file.setText(updated)
        return updated
    }

    property int barHeight: settings.bar.height
    // Constant vertical space reserved for the bar (windows tile below this).
    property int reservedHeight: settings.bar.reservedHeight

    // Whether the bar is shown. The "enabled" flag in statusbar.json is the
    // single source of truth; it is toggled from the SidebarApp switch and via
    // "qs ipc call statusbar toggle", persisted back to the file, and survives
    // restarts. Kept as a binding so a settings reload updates it for free.
    property bool barEnabled: settings.bar.enabled

    // Hide completely and reserve no space when disabled.
    visible: barEnabled
    readonly property int topGap: 0
    readonly property bool compact: width < 1640
    exclusiveZone: barEnabled ? Math.max(reservedHeight, topGap + barHeight + 34) : 0

    // Persist the enabled state into the master file (override when present,
    // otherwise the shipped file) and apply it. applySettings re-parses the
    // updated text, which updates settings.bar.enabled and therefore the
    // barEnabled binding above.
    function setEnabled(on: bool): void {
        applySettings(persistBarFlag("enabled", on))
    }

    // Keep the pill expanded regardless of hover. Set via IPC
    // ("qs ipc call statusbar focus") which is bound to SUPER + SPACE in
    // Hyprland, and cleared on Escape, after running a module, or when the
    // focus grab is released because the user interacted with another window.
    property bool barExpanded: false

    // When set in statusbar.json the pill never collapses: it stays in its
    // expanded (full-width) state independent of hover or the IPC toggle. This
    // is purely visual — unlike barExpanded it does not grab the keyboard — so
    // the left/right module areas remain permanently visible.
    property bool alwaysExpanded: settings.bar.alwaysExpanded

    // Persist the alwaysExpanded state into the master file and apply it.
    // Mirrors setEnabled.
    function setAlwaysExpanded(on: bool): void {
        applySettings(persistBarFlag("alwaysExpanded", on))
    }

    // --- MODULE PLACEMENT ---
    // Each module name in the settings file maps to the component placed into
    // the left/center/right groups. Unknown names load nothing.
    Component {
        id: cWorkspaces
        WorkspacesModule {
            minWorkspaces: root.settings.workspaces.count
        }
    }
    Component { id: cWeather; WeatherModule { compact: root.compact } }
    Component { id: cNotes;      NotesModule {} }
   Component {
       id: cFinancialAlerts
       FinancialAlerts {}
   }
    Component { id: cLauncher;   LauncherModule {} }
    Component { id: cSuspend; SuspendModule {} }
    Component {
        id: cClock
        ClockModule {
            expanded: pill.expanded
            timeFormat: root.settings.clock.format
        }
    }
    Component { id: cSwaync;     SwayncModule {} }
    // True while a system-tray context menu is open. Kept at window scope so
    // the pill can pin itself expanded while a menu is up (the tray lives in
    // the right area, which only exists while expanded).
    property bool trayMenuOpen: false
    Component {
        id: cSystemTray
        SystemTrayModule {
            // Surface the open-menu state up to the window so the pill stays
            // expanded for as long as a tray menu is showing.
            Binding {
                target: root
                property: "trayMenuOpen"
                value: menuOpen
            }
        }
    }
    Component {
        id: cEventCountdown
        EventCountdownModule {}
    }
    
    Component {
        id: cEventCountdownOct
        EventCountdownOctModule {}
    }
    
    Component {
    id: cPersistentStopwatch
    PersistentStopwatchModule {}
    }
    Component {
    id: cYtMusic
    YtMusicModule { compact: root.compact }
    }
Component {
    id: cWallpaperEngine
    WallpaperEngineModule {}
}
    Component { id: cLogo;       Ml4wLogoModule {} }
    Component { id: cPower;      PowerModule {} }
   Component { id: cLock;       LockModule {} }
    Component { id: cVolume;     VolumeModule {} }
    Component {
        id: cUpdates
        UpdatesModule {
            // Rebuild the keyboard navigation list when the module hides or
            // reappears (its collapsed state tracks the available update count).
            onCollapsedChanged: Qt.callLater(root.rebuildNavItems)
        }
    }
    Component { id: cBattery; BatteryModule {} }
    Component { id: cPowerProfile; PowerProfileModule {} }

    readonly property var moduleComponents: ({
        "workspaces": cWorkspaces,
        "notes":      cNotes,
        "weather":    cWeather,
       "financialalerts": cFinancialAlerts,
        "launcher":   cLauncher,
        "clock":      cClock,
        "swaync":     cSwaync,
	"eventcountdown": cEventCountdown,
	"eventcountdownoct": cEventCountdownOct,
	"persistentstopwatch": cPersistentStopwatch,
	"ytmusic": cYtMusic,
        "systemtray": cSystemTray,
        "logo":       cLogo,
        "power":      cPower,
       "lock":       cLock,
        "updates":      cUpdates,
        "volume":       cVolume,
        "battery":      cBattery,
	"powerprofile": cPowerProfile,
	"suspend": cSuspend,
	"wallpaperengine": cWallpaperEngine
    })

    // --- KEYBOARD NAVIGATION ---
    // Ordered left-to-right list of the navigable items, rebuilt from the
    // placed modules whenever the layout or the (dynamic) workspace buttons
    // change. The workspace buttons are spliced in at the workspaces module's
    // position; collection modules without a single action (the system tray)
    // are skipped.
    property var navItems: []
    // Index of the keyboard-selected item, or -1 when none is selected.
    property int focusIndex: -1

    // The placed workspaces module, tracked so navItems can be rebuilt when its
    // button list changes (workspaces appear/disappear asynchronously).
    property var workspacesRef: null
    Connections {
        target: root.workspacesRef
        ignoreUnknownSignals: true
        function onNavButtonsChanged(): void { root.rebuildNavItems() }
    }

    // A settings toggle can change the bar flags without recreating the widgets.
    readonly property string moduleOrder: JSON.stringify(settings.modules)
    readonly property var placement: arrange(JSON.parse(moduleOrder))

    function arrange(config): var {
        const hidden = config.hidden || []
        const left = config.left || []
        const center = config.center || []
        const all = left.concat(center, config.right || [])
        const visible = all.filter(key => !hidden.includes(key))
        const clockIndex = visible.indexOf("clock")
        const split = clockIndex >= 0 ? clockIndex : left.filter(key => !hidden.includes(key)).length
        function sections(keys) {
            const result = []
            for (const key of keys) {
                let kind = key
                if (["eventcountdown", "eventcountdownoct", "persistentstopwatch"].includes(key))
                    kind = "timers"
                else if (["battery", "notes", "powerprofile", "volume", "systemtray", "logo", "power", "suspend"].includes(key))
                    kind = "system"
                let last = result[result.length - 1]
                if (!last || last.kind !== kind) {
                    last = {kind: kind, entries: []}
                    result.push(last)
                }
                last.entries.push({key: key, pinned: center.includes(key) || key === "lock"})
            }
            return result
        }
        return {left: sections(visible.slice(0, split)), clock: clockIndex >= 0,
                right: sections(visible.slice(split + (clockIndex >= 0 ? 1 : 0))),
                hidden: all.filter(key => hidden.includes(key))}
    }

    function rebuildNavItems(): void {
        if (!leftWing || !rightWing || !clockSlot) return
        const modules = leftWing.modules().concat(clockSlot.item ? [clockSlot.item] : [], rightWing.modules())
        let items = []
        let ws = null
        for (const m of modules) {
            if (m.navButtons !== undefined) {
                ws = m
                items = items.concat(m.navButtons)
            } else if (typeof m.activate === "function") {
                items.push(m)
            }
        }
        root.workspacesRef = ws
        root.navItems = items
    }

    Component.onCompleted: Qt.callLater(rebuildNavItems)
    onSettingsChanged: Qt.callLater(rebuildNavItems)

    // Highlight exactly the item at focusIndex and clear all others. Called
    // both when the selection moves and when navItems changes underneath it.
    function applyFocus(): void {
        let items = root.navItems || []
        for (let i = 0; i < items.length; i++) {
            if (items[i] !== null && items[i] !== undefined)
               items[i].focused = (i === root.focusIndex)
        }
        if (root.barExpanded && items[root.focusIndex]) {
            leftWing.reveal(items[root.focusIndex])
            rightWing.reveal(items[root.focusIndex])
        }
    }

    onFocusIndexChanged: applyFocus()
    onNavItemsChanged: {
        // Keep the selection in range when the workspace count changes.
        if (root.focusIndex >= root.navItems.length)
            root.focusIndex = root.navItems.length - 1
        applyFocus()
    }

    onBarExpandedChanged: {
        if (barExpanded) {
            focusIndex = 0
            keyHandler.forceActiveFocus()
        } else {
            focusIndex = -1
        }
    }

    function moveFocus(dir: int): void {
        if (!barExpanded)
            return
        let n = root.navItems.length
        if (n === 0) return
        root.focusIndex = (root.focusIndex + dir + n) % n
    }

    // Forward an Up/Down press to the keyboard-selected module if it exposes a
    // step() function (e.g. the volume module), so the arrows adjust it in place
    // without leaving keyboard-navigation mode.
    function stepFocused(dir: int): void {
        if (root.focusIndex < 0 || root.focusIndex >= root.navItems.length)
            return
        let m = root.navItems[root.focusIndex]
        if (typeof m.step === "function")
            m.step(dir)
    }

    function activateFocused(): void {
        if (root.focusIndex >= 0 && root.focusIndex < root.navItems.length)
            root.navItems[root.focusIndex].activate()
        // Collapse so the keyboard is handed back to the (possibly newly
        // launched) application instead of staying captured by the bar.
        root.barExpanded = false
    }

    IpcHandler {
        target: "statusbar"
        function toggle(): void { root.setEnabled(!root.settings.bar.enabled) }
        // Named enable/disable rather than show/hide: "show" is a reserved
        // subcommand of "qs ipc" and would never reach the function.
        function enable(): void { root.setEnabled(true) }
        function disable(): void { root.setEnabled(false) }
        // Persist and apply the alwaysExpanded (permanently expanded) mode,
        // toggled from the SidebarApp switch.
        function alwaysExpand(): void { root.setAlwaysExpanded(true) }
        function autoCollapse(): void { root.setAlwaysExpanded(false) }
        // Re-read statusbar.json from disk (used by the SidebarApp switch).
        function refresh(): void { root.reloadSettings() }
        // Expand the bar (if needed) and grab the keyboard for navigation.
        // Bound to SUPER + SPACE. Idempotent: when the bar is already expanded
        // it only re-grabs keyboard focus instead of toggling back to collapsed,
        // so the keybinding always lands in keyboard-navigation mode.
        function focus(): void {
            root.barExpanded = true
            keyHandler.forceActiveFocus()
        }
        // Toggle between collapsed and expanded mode.
        function expand(): void { root.barExpanded = !root.barExpanded }
        function collapse(): void { root.barExpanded = false }
        // Re-read statusbar.json and apply the changes.
        function reload(): void { root.reloadSettings() }
    }

    color: "transparent"
    anchors { top: true; left: true; right: true }
    implicitHeight: topGap + barHeight + 48

    // Only the visible rail and clock intercept the pointer on ultrawide screens.
    mask: Region {
        item: pill
        radius: Math.round(pill.radius)
        Region { item: clockHit; radius: 12 }
    }

    Repeater {
        model: root.placement.hidden
        Loader {
            required property string modelData
            visible: false
            enabled: false
            sourceComponent: root.moduleComponents[modelData] || null
        }
    }

    Item {
        id: pill
        x: (parent.width - width) / 2
        y: root.topGap
        readonly property bool expanded: hoverHandler.hovered || root.barExpanded
            || root.alwaysExpanded || root.trayMenuOpen || PanelState.current !== ""
        readonly property real wellWidth: root.placement.clock
            ? Math.max(root.compact ? 100 : 130, (clockSlot.item?.implicitWidth ?? 0) + 18) : 0
        readonly property real drop: root.placement.clock ? (expanded ? 13 : 7) : 0
        readonly property real radius: Math.min(height / 2, root.settings.pill.radius)
        readonly property int edge: expanded ? 10 : 8
        readonly property int gutter: root.placement.clock ? 9 : 3
        readonly property real naturalWidth: 2 * (edge + gutter
            + Math.max(leftWing.implicitWidth, rightWing.implicitWidth)) + wellWidth
        // Each wing gets exactly half the rail around the screen midpoint.
        // Widget and tray updates can never move the expanded rail or clock.
        width: Math.min(root.width, expanded ? root.settings.pill.expandedWidth
            : (root.settings.pill.collapsedWidth || naturalWidth))
        height: root.barHeight + (expanded ? 21 : 12)
        Behavior on width { NumberAnimation { duration: root.settings.pill.animationDuration; easing.type: Easing.OutCubic } }
        Behavior on height { NumberAnimation { duration: 170; easing.type: Easing.OutCubic } }

        BarChrome {
            x: -inset
            width: parent.width + 2 * inset
            height: parent.height + pill.drop + 12
            railHeight: parent.height
            wellWidth: pill.wellWidth
            drop: pill.drop
            cornerRadius: pill.radius
            rimWidth: root.settings.border.width
            rimTop: root.settings.border.colorTop || "#9493ae"
            rimBottom: root.settings.border.colorBottom || "#474257"
            opacity: pill.expanded ? root.settings.opacity.expanded : root.settings.opacity.collapsed
        }

        HoverHandler { id: hoverHandler }
        FocusScope {
            id: keyHandler
            anchors.fill: parent
            focus: root.barExpanded
            Keys.onLeftPressed: root.moveFocus(-1)
            Keys.onRightPressed: root.moveFocus(1)
            Keys.onUpPressed: root.stepFocused(1)
            Keys.onDownPressed: root.stepFocused(-1)
            Keys.onReturnPressed: root.activateFocused()
            Keys.onEnterPressed: root.activateFocused()
            Keys.onEscapePressed: root.barExpanded = false
        }
        BarWing {
            id: leftWing
            anchors.left: parent.left
            anchors.leftMargin: pill.edge
            anchors.right: clockHit.left
            anchors.rightMargin: pill.gutter
            height: parent.height
            expanded: pill.expanded
            components: root.moduleComponents
            sections: root.placement.left
            onModulesChanged: Qt.callLater(root.rebuildNavItems)
        }
        Item {
            id: clockHit
            x: (parent.width - width) / 2
            width: pill.wellWidth
            height: pill.height + pill.drop
            Loader {
                id: clockSlot
                anchors.fill: parent
                active: root.placement.clock
                sourceComponent: cClock
                onLoaded: Qt.callLater(root.rebuildNavItems)
            }
        }
        BarWing {
            id: rightWing
            anchors.left: clockHit.right
            anchors.leftMargin: pill.gutter
            anchors.right: parent.right
            anchors.rightMargin: pill.edge
            height: parent.height
            expanded: pill.expanded
            components: root.moduleComponents
            sections: root.placement.right
            onModulesChanged: Qt.callLater(root.rebuildNavItems)
        }
    }
}
