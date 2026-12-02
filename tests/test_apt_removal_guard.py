"""Pure policy tests; never calls dpkg or executes a real package transaction."""
import importlib.util
from pathlib import Path
from types import SimpleNamespace as NS
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location(
    "guard", Path(__file__).resolve().parents[1] / "src/main/resources/apt-removal-guard.py"
)
guard = importlib.util.module_from_spec(spec)
spec.loader.exec_module(guard)

LAUNCHER = "/usr/share/applications/org.example.App.desktop"


def meta(name="papers", section="graphics", priority="optional", essential="", protected=""):
    return (name, "amd64", "1.0", essential, protected, priority, section)


def pkg(name, ident, delete=True):
    return NS(name=name, id=ident, marked_delete=delete)


def cache(changes, broken=0, install=0, delete=None):
    return NS(get_changes=lambda: changes, broken_count=broken, install_count=install,
              delete_count=sum(p.marked_delete for p in changes) if delete is None else delete)


class PolicyTests(unittest.TestCase):
    def test_metadata_format_and_held_status(self):
        fields = ["Package", "Architecture", "Version", "Status", "Essential",
                  "Protected", "Priority", "Section"]
        fmt = "-f=" + "\t".join("$" + "{" + field + "}" for field in fields)
        with patch.object(guard, "query", return_value="papers\tamd64\t1.0\tinstall ok installed\t\t\toptional\tgraphics") as query:
            self.assertEqual(guard.metadata("papers"), meta())
            query.assert_called_once_with("-W", fmt, "papers")
        with patch.object(guard, "query", return_value="papers\tamd64\t1.0\thold ok installed\t\t\toptional\tgraphics"):
            with self.assertRaises(guard.Blocked):
                guard.metadata("papers")

    def test_optional_graphics_app(self):
        self.assertEqual(guard.policy_reasons(meta(), [LAUNCHER], LAUNCHER), [])

    def test_protected_packages(self):
        for name in ("nautilus", "ubuntu-session", "xdg-desktop-portal-gnome",
                     "gnome-shell", "gdm3", "systemd", "application-manager"):
            with self.subTest(name=name):
                self.assertTrue(guard.policy_reasons(meta(name), [LAUNCHER], LAUNCHER))

    def test_unknown_desktop_session_owner_is_protected(self):
        for path in ("/usr/share/wayland-sessions/unknown.desktop",
                     "/usr/share/xsessions/unknown.desktop",
                     "/usr/lib/systemd/system/unknown.service",
                     "/usr/share/dbus-1/system-services/unknown.service",
                     "/usr/share/xdg-desktop-portal/portals/unknown.portal",
                     "/etc/pam.d/unknown"):
            with self.subTest(path=path):
                self.assertTrue(guard.policy_reasons(meta("unknown-app"), [LAUNCHER, path], LAUNCHER))

    def test_essential_protected_priority_and_unknown_section(self):
        for record in (meta(essential="yes"), meta(protected="yes"),
                       meta(priority="required"), meta(section="unknown")):
            self.assertTrue(guard.policy_reasons(record, [LAUNCHER], LAUNCHER))

    def test_no_ownership_no_removal(self):
        self.assertTrue(guard.policy_reasons(meta(), [], LAUNCHER))
        self.assertTrue(guard.policy_reasons(meta(), ["/usr/bin/papers"], LAUNCHER))

    def test_single_removal(self):
        selected = pkg("papers", 1)
        guard.verify_plan(cache([selected]), selected)

    def test_actual_nautilus_incident(self):
        selected = pkg("nautilus", 1)
        changes = [selected, pkg("ubuntu-session", 2), pkg("xdg-desktop-portal-gnome", 3)]
        with self.assertRaises(guard.Blocked):
            guard.verify_plan(cache(changes), selected)

    def test_additional_noncritical_package_also_blocked(self):
        selected = pkg("yelp", 1)
        with self.assertRaises(guard.Blocked):
            guard.verify_plan(cache([selected, pkg("ubuntu-docs", 2)]), selected)

    def test_changed_or_broken_plan(self):
        selected = pkg("papers", 1)
        for plan in (cache([]), cache([pkg("other", 2)]), cache([selected], broken=1),
                     cache([selected], install=1), cache([selected], delete=2),
                     cache([pkg("papers", 1, False)])):
            with self.assertRaises(guard.Blocked):
                guard.verify_plan(plan, selected)

    def test_invalid_launcher_before_query(self):
        for path in ("", "/tmp/app.desktop", "/usr/share/applications/*.desktop",
                     "/usr/share/applications/../app.desktop"):
            with self.assertRaises(guard.Blocked):
                guard.package_owner(path)


if __name__ == "__main__":
    unittest.main()
