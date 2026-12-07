#!/bin/bash
# Steam Deck Wi-Fi tuning for PS5 Remote Play (chiaki-ng), PS5 on Ethernet.
#
# Run in Desktop Mode (Konsole):   sudo ./steamdeck-wifi-tune.sh
# Undo:                            sudo ./steamdeck-wifi-tune.sh --undo
# Check state only:                ./steamdeck-wifi-tune.sh --status
# Optional: also stop the Deck roaming between access points (mesh / extenders):
#                                  sudo ./steamdeck-wifi-tune.sh --lock-bssid
#
# What it changes, and why:
#  1. net.core.rmem_max = 8 MiB. chiaki-ng-deck asks for a 4 MiB UDP receive buffer, so Wi-Fi
#     bursts are buffered instead of dropped. The SteamOS default (208 KiB) silently caps it.
#  2. Wi-Fi power saving off (NetworkManager + iw). With power saving on, the radio dozes between
#     beacons and video arrives in late bursts. This is the main cause of drops on the Deck.
#  3. (--lock-bssid) Pins the current connection to the access point it is using, so the Deck
#     does not scan for and jump to another one in the middle of a session.
#
# Files written: /etc/sysctl.d/99-chiaki-deck.conf, /etc/NetworkManager/conf.d/99-chiaki-deck-powersave.conf
# SteamOS keeps /etc across updates, but a major update can reset it: rerun the script if drops return.

set -u
SYSCTL_FILE=/etc/sysctl.d/99-chiaki-deck.conf
NM_FILE=/etc/NetworkManager/conf.d/99-chiaki-deck-powersave.conf
RMEM=8388608

iface() { iw dev 2>/dev/null | awk '/Interface/ {print $2; exit}'; }

status() {
	local i; i=$(iface)
	echo "net.core.rmem_max:  $(sysctl -n net.core.rmem_max) (want >= $RMEM)"
	if [ -n "$i" ]; then
		echo "Wi-Fi interface:    $i"
		echo "Power save:         $(iw dev "$i" get power_save 2>/dev/null | awk '{print $3}')"
		iw dev "$i" link 2>/dev/null | awk '/SSID|freq|signal|rx bitrate|tx bitrate/ {sub(/^\t/,""); print "  " $0}'
		local f; f=$(iw dev "$i" link 2>/dev/null | awk '/freq/ {print int($2)}')
		if [ -n "$f" ] && [ "$f" -lt 3000 ]; then
			echo "  WARNING: connected on 2.4 GHz. Use a 5 GHz (or 6 GHz) network for streaming."
		fi
	fi
	echo "UDP receive-buffer drops since boot: $(awk '/^Udp:/ {n++} n==2 && /^Udp:/ {print $6; exit}' /proc/net/snmp)"
	echo "  (if this number goes up during a session, the buffer is too small)"
}

need_root() { [ "$(id -u)" -eq 0 ] || { echo "Run with sudo."; exit 1; }; }

case "${1:-}" in
--status)
	status ;;
--undo)
	need_root
	rm -f "$SYSCTL_FILE" "$NM_FILE"
	sysctl -q -w net.core.rmem_max=212992
	i=$(iface); [ -n "$i" ] && iw dev "$i" set power_save on
	nmcli -t -f NAME,TYPE connection show --active | awk -F: '$2=="802-11-wireless" {print $1}' |
		while read -r c; do nmcli connection modify "$c" 802-11-wireless.bssid ""; done
	systemctl reload NetworkManager
	echo "Reverted." ;;
""|--lock-bssid)
	need_root
	printf 'net.core.rmem_max = %s\nnet.core.rmem_default = 1048576\n' "$RMEM" > "$SYSCTL_FILE"
	sysctl -q -p "$SYSCTL_FILE"
	printf '[connection]\nwifi.powersave = 2\n' > "$NM_FILE"
	systemctl reload NetworkManager
	i=$(iface); [ -n "$i" ] && iw dev "$i" set power_save off
	if [ "${1:-}" = "--lock-bssid" ] && [ -n "$i" ]; then
		bssid=$(iw dev "$i" link | awk '/Connected to/ {print toupper($3)}')
		conn=$(nmcli -t -f NAME,DEVICE connection show --active | awk -F: -v d="$i" '$2==d {print $1}')
		if [ -n "$bssid" ] && [ -n "$conn" ]; then
			nmcli connection modify "$conn" 802-11-wireless.bssid "$bssid"
			echo "Locked \"$conn\" to access point $bssid (undo with --undo)."
		fi
	fi
	echo "Applied."; echo; status ;;
*)
	sed -n 2,12p "$0"; exit 1 ;;
esac
