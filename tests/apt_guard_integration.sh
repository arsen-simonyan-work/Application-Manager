#!/bin/bash
# Run only in a disposable Ubuntu container/VM. Creates and removes synthetic packages.
set -euo pipefail
[[ $(id -u) == 0 && -f /.dockerenv ]] || { echo "Disposable root Docker container required"; exit 1; }
guard=/repo/src/main/resources/apt-removal-guard.py
export DEBIAN_FRONTEND=noninteractive
apt-get update -qq
apt-get install -y -qq python3-apt util-linux
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
make_deb() {
    local name=$1 depends=$2 extra=$3 dir="$tmp/$1"
    mkdir -p "$dir/DEBIAN" "$dir/usr/share/applications"
    printf 'Package: %s\nVersion: 1.0\nArchitecture: all\nMaintainer: Test <test@example.invalid>\nSection: graphics\nPriority: optional\nDescription: Disposable guard test package\n' "$name" > "$dir/DEBIAN/control"
    if [[ -n "$depends" ]]; then printf 'Depends: %s\n' "$depends" >> "$dir/DEBIAN/control"; fi
    printf '[Desktop Entry]\nType=Application\nName=%s\nExec=/bin/true\n' "$name" > "$dir/usr/share/applications/$name.desktop"
    if [[ -n "$extra" ]]; then mkdir -p "$dir$(dirname "$extra")"; touch "$dir$extra"; fi
    dpkg-deb --build "$dir" "$tmp/$name.deb" >/dev/null
}
make_deb am-safety-optional "" ""
make_deb am-safety-cascade "" ""
make_deb am-safety-dependent am-safety-cascade ""
make_deb am-safety-session "" /usr/share/wayland-sessions/am-safety.desktop
make_deb am-safety-unrelated "" ""
dpkg -i "$tmp/am-safety-optional.deb" "$tmp/am-safety-cascade.deb" \
    "$tmp/am-safety-dependent.deb" "$tmp/am-safety-session.deb"
preview() {
    runuser -u nobody -- /usr/bin/python3 -I "$guard" preview "/usr/share/applications/$1.desktop"
}
execute() {
    /usr/bin/python3 -I "$guard" execute "/usr/share/applications/$1.desktop" "$2"
}
if report=$(preview am-safety-cascade); then echo "Unsafe cascade allowed"; exit 1; fi
printf '%s\n' "$report"
grep -q 'Only the selected package may be removed' <<< "$report"
if report=$(preview am-safety-session); then echo "Unsafe session removal allowed"; exit 1; fi
printf '%s\n' "$report"
grep -q 'owns system integration files' <<< "$report"
report=$(preview am-safety-optional)
printf '%s\n' "$report"
token=$(printf '%s\n' "$report" | sed -n 's/^AM_ALLOWED //p')
[[ "$token" =~ ^[0-9a-f]{64}$ ]]
dpkg -i "$tmp/am-safety-unrelated.deb"
if report=$(execute am-safety-optional "$token"); then echo "Stale approval was accepted"; exit 1; fi
printf '%s\n' "$report"
grep -q 'Package state changed; review a new preview' <<< "$report"
dpkg-query -W -f='${Status}\n' am-safety-optional | grep -qx 'install ok installed'
report=$(preview am-safety-optional)
token=$(printf '%s\n' "$report" | sed -n 's/^AM_ALLOWED //p')
[[ "$token" =~ ^[0-9a-f]{64}$ ]]
execute am-safety-optional "$token"
for p in am-safety-cascade am-safety-dependent am-safety-session am-safety-unrelated; do
    dpkg-query -W -f='${Status}\n' "$p" | grep -qx 'install ok installed'
done
if dpkg-query -W -f='${Status}\n' am-safety-optional 2>/dev/null | grep -qx 'install ok installed'; then
    echo "Approved package was not removed"; exit 1
fi
echo "Disposable APT integration tests passed."
