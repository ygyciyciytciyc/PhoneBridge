#!/bin/sh
# Install as "sudo sh install-owner.sh UID WLAN_INTERFACE". Copies only the group helper and its units.
set -eu
[ "$(id -u)" = 0 ] || { echo 'Run this installer with sudo and your numeric desktop UID.' >&2; exit 1; }
[ "$#" = 2 ] || { echo 'Usage: sudo sh install-owner.sh UID WLAN_INTERFACE' >&2; exit 2; }
uid=$1
iface=$2
case "$uid" in ''|*[!0-9]*|0) exit 2;; esac
case "$iface" in ''|*[!a-zA-Z0-9_.-]*|-*|.*) exit 2;; esac
[ "${#iface}" -le 15 ] && [ -d "/sys/class/net/$iface/phy80211" ] || exit 2
getent passwd "$uid" >/dev/null
test -x /usr/bin/iw && test -x /usr/bin/dnsmasq && test -x /usr/bin/ip
here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
install -d -o root -g root -m 0755 /usr/local/lib/phonebridge-p2p
install -d -o root -g root -m 0700 /etc/phonebridge-p2p
install -o root -g root -m 0644 "$here/group_owner.py" /usr/local/lib/phonebridge-p2p/group_owner.py
install -o root -g root -m 0644 "$here/phonebridge-p2p@.socket" "$here/phonebridge-p2p@.service" /etc/systemd/system/
umask 077
printf '%s\n' "$iface" > "/etc/phonebridge-p2p/$uid.interface"
systemctl daemon-reload
systemctl enable --now "phonebridge-p2p@$uid.socket"
