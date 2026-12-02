"""Strict, single-package APT removal. No CLI fallback and no automatic cleanup."""
import hashlib
import json
import os
import re
import subprocess
import sys
from contextlib import nullcontext
from pathlib import Path

OPTIONAL_SECTIONS = {
    "editors", "education", "games", "graphics", "hamradio", "math",
    "office", "science", "sound", "text", "video", "web", "utils",
    "misc", "electronics", "interpreters"
}
PROTECTED = re.compile(
    r"^(?:apt(?:$|-)|dpkg(?:$|-)|lib|linux(?:$|-)|systemd|udev|dbus|"
    r"grub|shim|init(?:$|-)|bash$|coreutils$|util-linux|sudo|polkit|policykit|"
    r"passwd$|login$|mount$|cryptsetup|lvm2|network-manager|netplan|"
    r"openssh|firewalld|ufw$|gdm|sddm|lightdm|greetd|"
    r"gnome-shell|gnome-session|gnome-settings-daemon|gnome-control-center|"
    r"mutter|nautilus|xdg-desktop-portal|xdg-user-dirs|"
    r"ubuntu-desktop|ubuntu-session|ubuntu-minimal|ubuntu-standard|"
    r"plasma|kwin|kde-plasma|xfce4|cinnamon|mate-session|"
    r"xserver|xorg|wayland|pipewire|wireplumber|pulseaudio|"
    r"mesa|nvidia|firmware|application-manager$|python3-apt$)"
)
CRITICAL_PATHS = (
    "/boot/", "/etc/", "/bin/", "/sbin/", "/usr/sbin/",
    "/lib/modules/", "/usr/lib/modules/", "/usr/lib/firmware/", "/lib/firmware/",
    "/lib/systemd/", "/usr/lib/systemd/", "/usr/share/systemd/",
    "/usr/share/wayland-sessions/", "/usr/share/xsessions/",
    "/usr/share/gnome-session/", "/usr/share/gnome-shell/",
    "/usr/share/xdg-desktop-portal/", "/usr/share/polkit-1/",
    "/usr/share/dbus-1/system-services/", "/usr/share/dbus-1/system.d/",
    "/usr/lib/pam.d/", "/usr/share/pam-configs/", "/usr/share/initramfs-tools/",
    "/usr/lib/udev/", "/lib/udev/", "/usr/lib/NetworkManager/",
    "/usr/share/xorg/", "/usr/lib/xorg/", "/usr/share/pipewire/",
    "/usr/share/wireplumber/", "/usr/share/alsa/",
)
STATUS = Path("/var/lib/dpkg/status")


class Blocked(Exception):
    pass


def require(condition, reason):
    if not condition:
        raise Blocked(reason)


def query(*args):
    result = subprocess.run(
        ["/usr/bin/dpkg-query", *args], check=True, text=True,
        stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        env={"PATH": "/usr/bin:/bin", "LC_ALL": "C"}, timeout=20,
    )
    return result.stdout.strip()


def package_owner(launcher):
    require(re.fullmatch(r"/usr/share/applications/[A-Za-z0-9_.+-]+\.desktop", launcher),
            "Only an exact, distribution-owned desktop launcher is supported.")
    require(Path(launcher).is_file() and not Path(launcher).is_symlink(),
            "Launcher is missing or is a symbolic link.")
    lines = query("-S", launcher).splitlines()
    require(len(lines) == 1, "Launcher has ambiguous package ownership.")
    owner, sep, path = lines[0].partition(": ")
    require(sep and path == launcher and
            re.fullmatch(r"[a-z0-9][a-z0-9+.-]+(?::[a-z0-9-]+)?", owner),
            "Could not establish exact package ownership.")
    return owner


def metadata(owner):
    fields = query("-W", "-f=" + "\t".join(
        " + field + " for field in
        ("Package", "Architecture", "Version", "Status", "Essential",
         "Protected", "Priority", "Section")), owner).split("\t")
    # Section is required and nonempty; stripping trailing whitespace is safe.
    require(len(fields) == 8, "Incomplete installed-package metadata.")
    name, arch, version, status, essential, protected, priority, section = fields
    require(status == "install ok installed", "Package is held or not fully installed.")
    return name, arch, version, essential, protected, priority, section


def policy_reasons(meta, files, launcher):
    name, arch, version, essential, protected, priority, section = meta
    reasons = []
    if essential not in ("", "no") or protected not in ("", "no"):
        reasons.append("Essential or protected package.")
    if priority not in ("optional", "extra"):
        reasons.append("Package priority is not optional/extra.")
    if section.rsplit("/", 1)[-1] not in OPTIONAL_SECTIONS:
        reasons.append("Package section is not approved for application removal: " + section)
    if PROTECTED.match(name):
        reasons.append("Package is a protected system component.")
    if not files or launcher not in files:
        reasons.append("Installed file ownership could not be verified.")
    critical = sorted(p for p in files if p.startswith(CRITICAL_PATHS))
    if critical:
        reasons.append("Package owns system integration files: " + ", ".join(critical[:5]))
    return reasons


def verify_plan(cache, target):
    changes = cache.get_changes()
    if (cache.broken_count != 0 or cache.delete_count != 1 or
            cache.install_count != 0 or len(changes) != 1 or
            changes[0].id != target.id or not changes[0].marked_delete):
        raise Blocked("Only the selected package may be removed; no other changes are allowed.")


def status_hash():
    return hashlib.sha256(STATUS.read_bytes()).hexdigest()


def run(mode, launcher, expected=None):
    # Import only system Python's APT bindings. No shell or package-manager fallback.
    os.environ.pop("APT_CONFIG", None)
    import apt
    import apt_pkg

    release = {}
    for line in Path("/etc/os-release").read_text().splitlines():
        key, sep, value = line.partition("=")
        if sep:
            release[key] = value.strip('"')
    require(release.get("ID") in ("ubuntu", "debian"),
            "This distribution has no validated removal policy.")
    require(mode in ("preview", "execute"), "Unknown operation.")
    require((mode == "execute") == (os.geteuid() == 0),
            "Preview must be unprivileged; execution requires explicit authentication.")
    apt_pkg.init()
    require(apt_pkg.config.find_file("Dir::State::status") == str(STATUS),
            "Nonstandard APT database is not supported.")
    require(not apt_pkg.config.find_b("Debug::NoLocking"),
            "APT locking is disabled.")
    apt_pkg.config.set("APT::Get::AutomaticRemove", "false")
    apt_pkg.config.set("APT::Get::Purge", "false")
    apt_pkg.config.set("APT::Get::AllowRemoveEssential", "false")
    # Hold the frontend lock from cache creation through commit. python-apt
    # coordinates the inner dpkg lock during commit (python-apt >= 1.7).
    with (apt_pkg.SystemLock() if mode == "execute" else nullcontext()):
        before = status_hash()
        owner = package_owner(launcher)
        meta = metadata(owner)
        cache = apt.Cache(memonly=True)
        require(not cache.dpkg_journal_dirty and cache.broken_count == 0,
                "APT/dpkg is not in a healthy state.")
        require(not cache.req_reinstall_pkgs, "Packages require repair.")
        target = cache[owner]
        require(target.is_installed and target.installed is not None and
                target.installed.version == meta[2] and target.installed.architecture == meta[1],
                "Installed package changed or could not be verified.")
        files = sorted(target.installed_files)
        reasons = policy_reasons(meta, files, launcher)
        if target.essential:
            reasons.append("APT marks this package essential.")

        # Display resolver consequences, even if the target itself is protected.
        print("Selected package: " + owner + " (" + meta[2] + ")", flush=True)
        target.mark_delete(auto_fix=True, purge=False)
        for pkg in sorted(cache.get_changes(), key=lambda p: p.name):
            action = "Remove" if pkg.marked_delete else "Other change"
            print(action + ": " + pkg.name, flush=True)
        try:
            verify_plan(cache, target)
        except Blocked as exc:
            reasons.append(str(exc))
        require(not reasons, "\n".join(reasons))

        # Recreate the exact one-package plan WITHOUT the dependency fixer.
        # Never let APT add removals/installations to an approved transaction.
        cache.clear()
        target.mark_delete(auto_fix=False, purge=False)
        verify_plan(cache, target)
        require(status_hash() == before, "Package database changed during verification.")
        token = hashlib.sha256(json.dumps(
            [launcher, owner, meta, files, before], separators=(",", ":")
        ).encode()).hexdigest()
        if mode == "preview":
            print("AM_ALLOWED " + token, flush=True)
            return
        require(expected == token, "Package state changed; review a new preview.")
        require(apt_pkg.pkgsystem_is_locked(), "APT lock was not acquired.")
        require(cache.commit() is True, "APT did not report a successful transaction.")
        print("AM_COMPLETED", flush=True)


def main():
    try:
        require(len(sys.argv) in (3, 4), "Invalid request.")
        mode, launcher = sys.argv[1:3]
        require((mode == "preview" and len(sys.argv) == 3) or
                (mode == "execute" and len(sys.argv) == 4 and
                 re.fullmatch(r"[0-9a-f]{64}", sys.argv[3])), "Invalid confirmation.")
        run(mode, launcher, sys.argv[3] if len(sys.argv) == 4 else None)
        return 0
    except Exception as exc:
        print("Removal stopped: " + str(exc), flush=True)
        return 1


if __name__ == "__main__":
    sys.exit(main())
