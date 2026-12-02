#!/usr/bin/env fish
# Allow DHCP and the authenticated service on the chosen group interface.
if test (count $argv) -ne 2; or not contains -- $argv[1] allow remove; or not string match -qr '^([a-zA-Z0-9_.-]+|p2p-[a-zA-Z0-9_.-]+\+)$' -- $argv[2]
    echo 'Usage: fish firewall.fish allow|remove WIFI_INTERFACE' >&2
    exit 2
end
set -l wifi_interface $argv[2]
set -l validation_interface $wifi_interface
if string match -qr '^p2p-.+\+$' -- $wifi_interface
    set validation_interface (string replace -r '^p2p-(.+)\+$' '$1' -- $wifi_interface)
end
if test "$argv[1]" = allow; and not test -d /sys/class/net/$validation_interface/phy80211
    echo 'Expected a Wi-Fi interface.' >&2
    exit 2
end
if test (id -u) -eq 0
    echo 'Run this helper as your normal user. Only the two ufw operations require sudo.' >&2
    exit 2
end
set -l action allow
if test $argv[1] = remove
    set action delete allow
end
sudo ufw $action in on $wifi_interface proto udp from 0.0.0.0/0 port 68 to any port 67 comment 'PhoneBridge direct DHCP'
or exit 1
sudo ufw $action in on $wifi_interface proto tcp from 10.77.42.0/29 to 10.77.42.1 port 41846 comment 'PhoneBridge direct TLS'
