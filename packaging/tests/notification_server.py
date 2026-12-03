"""Private freedesktop notification recorder for the standalone UI test."""
import json
import os
from pathlib import Path
import sys

import dbus
import dbus.service
from dbus.mainloop.glib import DBusGMainLoop
from gi.repository import GLib

INTERFACE = "org.freedesktop.Notifications"


class Recorder(dbus.service.Object):
    def __init__(self, path):
        super().__init__(dbus.service.BusName(INTERFACE, dbus.SessionBus()), "/org/freedesktop/Notifications")
        self.path = path
        self.next_id = 1
        self.reject_next = False

    @dbus.service.method(INTERFACE, out_signature="as")
    def GetCapabilities(self):
        return os.environ.get("TEST_NOTIFY_CAPS", "actions body body-markup").split()

    @dbus.service.method(INTERFACE, out_signature="ssss")
    def GetServerInformation(self):
        return "Test recorder", "PhoneBridge", "1", "1.2"

    @dbus.service.method(INTERFACE, in_signature="susssasa{sv}i", out_signature="u")
    def Notify(self, app, replaces, icon, title, body, actions, hints, timeout):
        if self.reject_next:
            self.reject_next = False
            with self.path.open("a") as out:
                print(json.dumps(dict(declined=True)), file=out)
            raise dbus.exceptions.DBusException("Blocked by desktop settings", name="org.freedesktop.DBus.Error.AccessDenied")
        notification_id = int(replaces)
        if not notification_id:
            notification_id = self.next_id
            self.next_id += 1
        with self.path.open("a") as out:
            print(json.dumps(dict(id=notification_id, title=str(title), body=str(body), replaces=int(replaces),
                                  actions=list(actions), percent=int(hints.get("value", -1)), timeout=int(timeout))), file=out)
        return dbus.UInt32(notification_id)

    @dbus.service.method(INTERFACE, in_signature="u")
    def CloseNotification(self, notification_id):
        with self.path.open("a") as out:
            print(json.dumps(dict(closed=int(notification_id))), file=out)
        self.NotificationClosed(notification_id, 3)

    @dbus.service.signal(INTERFACE, signature="uu")
    def NotificationClosed(self, notification_id, reason):
        pass

    @dbus.service.signal(INTERFACE, signature="us")
    def ActionInvoked(self, notification_id, action):
        pass

    @dbus.service.method("org.phonebridge.Test", in_signature="us")
    def Click(self, notification_id, action):
        self.ActionInvoked(notification_id, action)

    @dbus.service.method("org.phonebridge.Test", in_signature="u")
    def Dismiss(self, notification_id):
        self.NotificationClosed(notification_id, 2)

    @dbus.service.method("org.phonebridge.Test")
    def RejectNext(self):
        self.reject_next = True


if __name__ == "__main__":
    DBusGMainLoop(set_as_default=True)
    recorder = Recorder(Path(sys.argv[1]))
    GLib.MainLoop().run()
