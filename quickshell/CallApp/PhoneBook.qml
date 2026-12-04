import QtQuick
import QtCore

Item {
    id: book
    readonly property var samples: [
        { name: "Alex Chen", number: "+49 170 555 0184", favorite: true, tone: 0 },
        { name: "Maya Patel", number: "+49 170 555 0185", favorite: false, tone: 1 },
        { name: "Jordan Lee", number: "+49 170 555 0186", favorite: false, tone: 2 },
        { name: "Sam Rivera", number: "+49 170 555 0187", favorite: false, tone: 3 },
        { name: "Nina Park", number: "+49 170 555 0188", favorite: true, tone: 4 },
        { name: "Leo Novak", number: "+49 170 555 0189", favorite: false, tone: 5 }
    ]
    required property LivePhoneBridge live
    property var localContacts: []
    property var localHistory: []
    property var favoriteOverrides: ({})
    readonly property var remoteContacts: live.contacts.reduce((all,row)=>all.concat((row.numbers?.length ? row.numbers : [{}]).map((n,index)=>({
        contactId:row.id, lookup:row.lookup, updatedAt:row.updatedAt, dataId:n.dataId, originalName:row.name || "",
        name:row.name||n.raw||"Unnamed contact", number:n.normalized||n.raw||"", original:n.raw, label:n.label,
        photo:row.photo||"", favorite:favoriteOverrides[key(n.normalized||n.raw)] ?? !!row.favorite, tone:index%6}))),[])
    readonly property var contacts: remoteContacts.concat(localContacts.filter(p=>
        !remoteContacts.some(r=>key(r.number)===key(p.number)) && !samples.some(s=>s.name===p.name && s.number===p.number)))
    readonly property var history: live.history.map(r=>({
        id:r.id,name:r.name||"",number:r.number||"",at:r.at,duration:r.duration||0,
        direction:r.direction||(r.type==="outgoing"?"outgoing":"incoming"),mode:r.mode||"voice",
        status:({missed:"Missed",rejected:"Declined",blocked:"Blocked"})[r.type]||r.state||"Completed",mailbox:r.type==="voicemail"
    })).sort((a,b)=>b.at-a.at)
    property var reminders: []
    property bool ready: false
    Settings {
        id: store
        location: StandardPaths.writableLocation(StandardPaths.GenericDataLocation) + "/quickshell/phone-companion.ini"
    }
    function loadList(key, fallback) {
        try {
            const rows = JSON.parse(store.value(key, "null"))
            return Array.isArray(rows) ? rows : fallback
        } catch (error) { return fallback }
    }
    function write(key, rows) {
        if (key === "contacts") localContacts=rows
        else if (key === "history") localHistory=rows
        else book[key] = rows
        store.setValue(key, JSON.stringify(rows))
        store.sync()
    }
    Component.onCompleted: {
        localContacts = loadList("contacts", [])
        try { favoriteOverrides=JSON.parse(store.value("bridgeFavorites","{}")) } catch(e) {}
        localHistory = loadList("history", [])
        reminders = loadList("reminders", [])
        ready = true
    }
    function key(number) { return String(number || "").replace(/[\s().\-/]/g, "") }
    function dialable(number) { return /^\+?[0-9*#]{1,48}$/.test(key(number)) }
    function person(number) {
        const digits = key(number)
        return digits ? contacts.find(p => key(p.number) === digits) || null : null
    }
    function target(number, fallbackName) {
        const entry = person(number)
        return {name: entry?.name || fallbackName || "", number: String(number || "").trim()}
    }
    function saveContact(name, number) {
        const label = name.trim()
        if (!label || !dialable(number) || person(number)) return false
        write("contacts", localContacts.concat([{name: label, number: number.trim(), favorite: false, tone: contacts.length % 6}]))
        return true
    }
    function editContact(person, name, number) {
        const label = name.trim(), value = number.trim(), original = person.original || person.number || ""
        if (!label || (value !== original && !dialable(value))) return false
        if (person.contactId) {
            if (!live.connected || !live.capabilities.contactEditing || (!!person.number && !person.dataId)) return false
            live.send({op:"contacts.edit", payload:{id:String(person.contactId), lookup:person.lookup, updatedAt:person.updatedAt,
                dataId:String(person.dataId || ""), originalName:person.originalName, originalNumber:original, name:label, number:value}})
        } else {
            if (key(value) !== key(person.number) && book.person(value)) return false
            write("contacts", localContacts.map(p => key(p.number) === key(person.number)
                ? Object.assign({}, p, {name:label, number:value}) : p))
        }
        return true
    }
    function favorite(number) {
        const remote=remoteContacts.find(p=>key(p.number)===key(number))
        if (live.connected && remote) {
            favoriteOverrides=Object.assign({},favoriteOverrides,{[key(number)]:!remote.favorite})
            store.setValue("bridgeFavorites",JSON.stringify(favoriteOverrides));store.sync();return
        }
        write("contacts", localContacts.map(p => key(p.number) === key(number) ? Object.assign({}, p, {favorite: !p.favorite}) : p))
    }
    function matches(p, query) {
        const term = query.trim().toLowerCase()
        const normalized = key(term)
        return !term || p.name.toLowerCase().includes(term) || (!!normalized && key(p.number).includes(normalized))
    }
    function makeId() { return Date.now().toString(36) + "-" + Math.random().toString(36).slice(2, 10) }
    function start(party, direction, mode) {
        const id = makeId()
        write("history", [{id, name: party.name, number: party.number, direction, mode,
            status: direction === "incoming" ? "Ringing" : "Calling", at: Date.now(), duration: 0, mailbox: false}].concat(localHistory))
        return id
    }
    function update(id, values) {
        if (id && localHistory.some(r => r.id === id))
            write("history", localHistory.map(r => r.id === id ? Object.assign({}, r, values) : r))
    }
    function reconcile(liveId, pendingId) {
        const stale = r => ["Calling","Ringing","In call"].includes(r.status) && r.id !== liveId && r.id !== pendingId
        if (localHistory.some(stale))
            write("history", localHistory.map(r => stale(r) ? Object.assign({}, r, {status: r.status === "Ringing" ? "Missed" : "Interrupted"}) : r))
    }
    function schedule(party, at) {
        write("reminders", reminders.filter(r => key(r.number) !== key(party.number)).concat(
            [{id: makeId(), name: party.name, number: party.number, at}]).sort((a,b) => a.at-b.at))
    }
    function removeReminder(id) { write("reminders", reminders.filter(r => r.id !== id)) }
    function stamp(at) {
        const date = new Date(at)
        const today = new Date()
        const day = date.toDateString() === today.toDateString() ? "Today" : Qt.formatDate(date, "d MMM")
        return day + ", " + Qt.formatTime(date, "HH:mm")
    }
    function duration(seconds) {
        const n = Math.max(0, Math.floor(seconds))
        return Math.floor(n / 60) + ":" + String(n % 60).padStart(2, "0")
    }
}
