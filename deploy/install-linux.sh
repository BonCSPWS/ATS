#!/usr/bin/env bash
set -euo pipefail

if [[ $# -lt 1 || $# -gt 2 || $(id -u) != 0 ]]; then
    echo "Usage: sudo bash install-linux.sh PUBLIC_IPV4 [SQLITE_BACKUP]" >&2
    exit 2
fi

package_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
office_source="$package_dir/../service/office.py"
catalog_source="$package_dir/../service/building_catalog_26_3.json"
unit_source="$package_dir/cdr-office.service"
if [[ ! -f $office_source || ! -f $catalog_source || ! -f $unit_source ]]; then
    echo "Extract the full Linux deployment package." >&2
    exit 2
fi
public_ip=$(/usr/bin/python3 -c 'from ipaddress import IPv4Address; import sys
if sys.version_info < (3, 12):
    sys.exit("Python 3.12 or newer is required.")
address = IPv4Address(sys.argv[1])
if not address.is_global or address.is_multicast:
    sys.exit("An external unicast IPv4 address is required.")
print(address)' "$1")
command -v openssl >/dev/null
command -v systemctl >/dev/null

data_dir=/var/lib/cdr-office
target_db="$data_dir/office.sqlite3"
cert_dir=/etc/cdr-office
cert="$cert_dir/office-cert.pem"
private_key="$cert_dir/office.key"

if [[ $# -eq 2 ]]; then
    backup=$(realpath -e -- "$2")
    if [[ -e $target_db ]]; then
        echo "The target database already exists. Import stopped." >&2
        exit 1
    fi
    /usr/bin/python3 - "$backup" <<'PY'
from contextlib import closing
from pathlib import Path
import sqlite3
import sys

path = Path(sys.argv[1]).as_uri() + "?mode=ro"
with closing(sqlite3.connect(path, uri=True)) as db:
    if db.execute("PRAGMA quick_check").fetchall() != [("ok",)]:
        sys.exit("The SQLite backup did not pass its integrity check.")
    if db.execute("SELECT id FROM accounts WHERE role='owner' LIMIT 1").fetchone() is None:
        sys.exit("The SQLite backup has no office owner.")
PY
fi

if [[ -f $cert || -f $private_key ]]; then
    if [[ ! -f $cert || ! -f $private_key ]] || ! openssl verify -CAfile "$cert" -verify_ip "$public_ip" "$cert"; then
        echo "The existing TLS files are incomplete, expired, or for another IP address." >&2
        exit 1
    fi
fi

if ! getent passwd cdr-office >/dev/null; then
    useradd --system --user-group --home-dir "$data_dir" --no-create-home --shell /usr/sbin/nologin cdr-office
fi
install -d -o cdr-office -g cdr-office -m 0750 "$data_dir"
install -d -o root -g cdr-office -m 0750 "$cert_dir"
install -d -o root -g root -m 0755 /opt/cdr-office
if [[ ! -f $cert ]]; then
    umask 077
    openssl req -x509 -newkey rsa:3072 -sha256 -nodes -days 365 -subj "/CN=$public_ip" \
        -addext "subjectAltName=IP:$public_ip" -addext "extendedKeyUsage=serverAuth" \
        -keyout "$private_key" -out "$cert"
    chown root:cdr-office "$private_key"
    chmod 0640 "$private_key"
    chmod 0644 "$cert"
fi

if [[ $# -eq 2 ]]; then
    install -o cdr-office -g cdr-office -m 0600 "$backup" "$target_db"
fi
install -o root -g root -m 0644 "$office_source" /opt/cdr-office/office.py
install -o root -g root -m 0644 "$catalog_source" /opt/cdr-office/building_catalog_26_3.json
install -o root -g root -m 0644 "$unit_source" /etc/systemd/system/cdr-office.service
systemctl daemon-reload
systemctl enable cdr-office.service
systemctl restart cdr-office.service
systemctl is-active --quiet cdr-office.service

echo "CDR endpoint: https://$public_ip:8765"
echo "Client certificate: $cert"
