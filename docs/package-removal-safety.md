# Package removal safety (P0)

Incident on Ubuntu 26.04.1, 2026-12-01: apt remove -y nautilus also removed ubuntu-session and xdg-desktop-portal-gnome. The next boot could not start the desktop.

## Invariants

- Package removal must fail closed. The application must never call unattended apt/dnf/pacman/zypper removal directly.
- First policy: allow only one explicitly selected, installed, optional application package, with exact ownership of a distribution desktop file. Any other package change is blocked, even if it is noncritical. No purge, autoremove, dependency repair, install or upgrade.
- Protect known core packages, Essential/Protected and non-optional priorities, unapproved package sections, and dynamically identified owners of system integration files (sessions, system services, portals, boot, network, etc.).
- Display the resolver's proposed changes before confirmation; a blocked dialog has no uninstall action.
- Bind the confirmation to package metadata, installed file list and dpkg status hash. Recompute under APT's system lock, reject changed state, and commit the same one-package cache plan without dependency auto-fixing. Never kill an active dpkg transaction on a UI timeout.
- A missing helper, python3-apt, unsupported distribution, lock failure, broken database, ambiguous ownership or error blocks removal. No fallback.
- No system removal through DNF, Pacman, Zypper, Snap or Flatpak until each has an independently tested guarded adapter. Launching and catalog browsing remain available. Wine opens its external uninstaller; deleting a user launcher is a separate operation.

## Verification

Run `python3 -m unittest discover -s tests -v` and `bash gradlew compileKotlin`.
Run the integration suite only in disposable Docker containers:
```sh
docker run --rm -v "$PWD:/repo:ro" ubuntu:26.04 bash /repo/tests/apt_guard_integration.sh
```
It tests a real synthetic package, dependent-package removal, dynamic desktop-session detection and stale confirmation. Test the desktop UI and actual Nautilus preview in a snapshot VM before releasing. Do not execute real critical-package removal on a working machine.

## Limits

The first policy deliberately blocks some legitimate removals. No package classification is exhaustive; maintainer scripts, external root actions, filesystem failures and power loss remain outside the guarantee. The helper uses system Python and python3-apt (APT frontend locking support required); pkexec authorization is required for execution. This is an application-level accident-prevention boundary, not a sandbox against a malicious root-authorized user. No rollback or cross-manager adapter is implemented yet. No production release until tests and manual VM verification pass.
