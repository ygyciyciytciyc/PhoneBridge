#!/bin/sh
# Adds only the optional dedicated station. The existing Wi-Fi profiles and default routes are untouched.
set -eu
[ "$(id -u)" = 0 ] && [ "$#" = 1 ] || { echo 'Run with sudo and your numeric desktop UID.' >&2; exit 2; }
uid=$1
case "$uid" in ''|*[!0-9]*|0) exit 2;; esac
getent passwd "$uid" >/dev/null
iface=$(cat "/etc/phonebridge-p2p/$uid.interface")
case "$iface" in ''|*[!a-zA-Z0-9_.-]*|-*|.*) exit 2;; esac
[ -d "/sys/class/net/$iface/phy80211" ]; [ ! -e /sys/class/net/pb-share0 ]; [ -x /usr/bin/arping ]; [ -x /usr/bin/wpa_supplicant ]; [ -x /usr/bin/ufw ]
here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
rule=/etc/udev/rules.d/86-phonebridge-station.rules
contents='SUBSYSTEM=="net", KERNEL=="pb-share0", ENV{NM_UNMANAGED}="1"'
if [ -e "$rule" ] && [ "$(cat "$rule")" != "$contents" ]; then echo 'The station rule already exists with different contents.' >&2; exit 1; fi
install -d -o root -g root -m 0755 /usr/local/lib/phonebridge-p2p
install -o root -g root -m 0644 "$here/phone_client.py" /usr/local/lib/phonebridge-p2p/phone_client.py
install -o root -g root -m 0644 "$here/phonebridge-client@.service" "$here/phonebridge-client@.socket" /etc/systemd/system/
printf '%s\n' "$contents" > "$rule"; chmod 0644 "$rule"
udevadm control --reload-rules
ufw allow in on pb-share0 proto tcp from 192.168.49.1 to 192.168.49.250 port 41846 comment 'PhoneBridge paired handset TLS'
systemctl daemon-reload
systemctl enable --now "phonebridge-client@$uid.socket"
