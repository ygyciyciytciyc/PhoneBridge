#!/usr/bin/env fish
# Install a socket-activated AP helper for radios advertising AP-mode 802.11be.
if test (count $argv) -ne 1; or not contains -- $argv[1] install remove
    echo 'Usage: fish install-eht.fish install|remove' >&2
    exit 2
end
set -l uid (id -u)
if test "$uid" -eq 0
    echo 'Run as the workstation user. sudo authorizes the system files.' >&2
    exit 2
end
set -l src (path dirname (status filename))
set -l unit phonebridge-eht@$uid
set -l state "$HOME/.local/state"
if set -q XDG_STATE_HOME
    set state "$XDG_STATE_HOME"
end
if test "$argv[1]" = remove
    sudo systemctl disable --now $unit.socket; or exit 1
    sudo systemctl stop $unit.service; or exit 1
    sudo rm -f /etc/phonebridge-eht/$uid.json; or exit 1
    exit 0
end
if not test -r "$state/phonebridge/direct-wifi.json"
    echo 'Start the normal PhoneBridge AP once before installing the Wi-Fi 7 helper.' >&2
    exit 1
end
if not type -q hostapd; or not type -q hostapd_cli
    sudo pacman -S --needed hostapd; or exit 1
end
sudo install -d -o root -g root -m 0755 /usr/local/lib/phonebridge-eht; or exit 1
sudo install -d -o root -g root -m 0700 /etc/phonebridge-eht; or exit 1
sudo install -o root -g root -m 0644 "$src/eht_ap.py" "$src/direct_ap.py" /usr/local/lib/phonebridge-eht/; or exit 1
sudo install -o root -g root -m 0600 "$state/phonebridge/direct-wifi.json" /etc/phonebridge-eht/$uid.json; or exit 1
sudo install -o root -g root -m 0644 "$src/phonebridge-eht@.socket" "$src/phonebridge-eht@.service" /etc/systemd/system/; or exit 1
sudo systemctl daemon-reload; or exit 1
sudo systemctl enable --now $unit.socket
