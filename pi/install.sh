#!/bin/sh
# Install the HA Remote helper on a Raspberry Pi (or any Debian-based Linux computer).
# Run from this folder: sudo sh install.sh
set -e
[ "$(id -u)" = 0 ] || { echo "Run with sudo"; exit 1; }
apt-get install -y python3-evdev
install -m 755 haremote-pi.py /usr/local/bin/haremote-pi
cat > /etc/systemd/system/haremote-pi.service <<'EOF'
[Unit]
Description=HA Remote keyboard and mouse helper
After=network.target

[Service]
ExecStart=/usr/bin/python3 /usr/local/bin/haremote-pi
Restart=on-failure
RestartSec=3

[Install]
WantedBy=multi-user.target
EOF
systemctl daemon-reload
systemctl enable --now haremote-pi.service
echo "Installed. To pair a phone: sudo haremote-pi --pair (then tap Connect in the app within 2 minutes)."
