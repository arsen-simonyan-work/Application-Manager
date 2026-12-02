package am.applicationmanager

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WineLauncherTest {
    private fun parse(exec: String) = WineLauncher.parse(LinuxBackend.tokenize(exec))

    @Test
    fun notepadShortcutAtUserRoot() {
        val exec = """env "WINEPREFIX=/home/user/.wine" /opt/wine-stable/bin/wine "C:\\ProgramData\\Microsoft\\Windows\\Start Menu\\Programs\\Notepad++.lnk" """ .trim()
        val wine = assertNotNull(parse(exec))
        assertEquals("/opt/wine-stable/bin/wine", wine.runner)
        assertEquals("/home/user/.wine", wine.explicitPrefix)
        assertEquals("Wine", WineLauncher.group("User", LinuxBackend.tokenize(exec)))

        val record = AppRecord("Notepad++", "User", "notepad.desktop", exec,
            "/home/user/.local/share/applications/notepad.desktop")
        val catalog = CatalogScanner.from(ScanResult(listOf(record), listOf(record), emptyList()))
        assertEquals("Wine", catalog.applications.single().source)
        assertEquals("Wine", catalog.applications.single().representative.group)
        assertEquals("Wine", catalog.launchers.single().group)
        assertTrue(catalog.applications.none { it.source == "User" })
    }

    @Test
    fun supportedRunnersAndEnvWrappers() {
        assertEquals("wine", assertNotNull(parse("wine app.exe")).runner)
        assertEquals("wine64", assertNotNull(parse("wine64 app.exe")).runner)
        val wine = assertNotNull(parse("""/usr/bin/env "WINEPREFIX=/home/user/My Prefix" -- /usr/bin/wine64 app.exe"""))
        assertEquals("/home/user/My Prefix", wine.explicitPrefix)
        assertEquals("/usr/bin/wine64", wine.runner)
        assertEquals(listOf("app.exe"), wine.arguments)
        assertEquals(null, assertNotNull(parse("wine app.exe")).explicitPrefix)
    }

    @Test
    fun nativeProgramsAreNotMisclassified() {
        for (exec in listOf("nautilus --new-window", "flatpak run org.example.App",
            "snap run editor", "wine-configurator", "echo wine",
            "python3 wine.py", "env WINEPREFIX=/tmp/example /usr/bin/gedit")) {
            assertNull(parse(exec), exec)
            assertEquals("User", WineLauncher.group("User", LinuxBackend.tokenize(exec)))
        }
    }

    @Test
    fun scannerClassifiesRealDesktopFileWithoutWineSubdirectory() {
        val root = Files.createTempDirectory("am-wine-test").toFile()
        try {
            val desktop = File(root, "notepad.desktop")
            desktop.writeText("[Desktop Entry]\nType=Application\nName=Notepad++\nExec=env WINEPREFIX=/home/user/.wine wine notepad++.exe\n")
            val record = assertNotNull(LinuxBackend.desktopRecord(desktop, "User"))
            assertEquals("Wine", record.group)
            assertEquals(desktop.absolutePath, record.path)
            assertTrue(record.exec.contains("WINEPREFIX="))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun uninstallerRequiresExistingPrefixAndExactRunner() {
        val root = Files.createTempDirectory("am-wine-prefix").toFile()
        try {
            val runner = File(root, "wine")
            runner.writeText("#!/bin/sh\nexit 0\n")
            assertTrue(runner.setExecutable(true))
            val prefix = File(root, "prefix with spaces")
            val invocation = WineInvocation(runner.absolutePath, listOf("notepad++.exe"),
                prefix.absolutePath, false)
            assertNull(invocation.uninstallerArgs())
            assertTrue(File(prefix, "drive_c").mkdirs())
            File(prefix, "system.reg").writeText("fixture")
            assertEquals(listOf("/usr/bin/env", "WINEPREFIX=" + prefix.absolutePath,
                runner.absolutePath, "uninstaller"), invocation.uninstallerArgs())
            assertNull(invocation.copy(extraEnvironment = true).uninstallerArgs())
            assertNull(invocation.copy(explicitPrefix = "relative-prefix").uninstallerArgs())
            assertNull(invocation.copy(runner = "/missing/wine").uninstallerArgs())

            val record = AppRecord("Notepad++", "Wine", "app.desktop",
                "env \"WINEPREFIX=" + prefix.absolutePath + "\" \"" +
                    runner.absolutePath + "\" app.exe", "/tmp/app.desktop")
            val preview = LinuxBackend.previewRemoval(record)
            assertTrue(preview.allowed, preview.description)
            assertFalse(preview.description.contains("pkexec"))
            assertEquals(invocation.uninstallerArgs(), preview.wineArgs)
            // No launch or uninstall is invoked by these tests.
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun distinctPrefixesAndNativeAppsStaySeparate() {
        val a = AppRecord("Notepad++", "User", "a.desktop", "env WINEPREFIX=/a wine app.exe", "/tmp/a.desktop")
        val b = a.copy(entry = "b.desktop", exec = "env WINEPREFIX=/b wine app.exe", path = "/tmp/b.desktop")
        val c = AppRecord("Native", "User", "c.desktop", "gedit", "/tmp/c.desktop")
        val records = listOf(a, b, c)
        val catalog = CatalogScanner.from(ScanResult(records, records, emptyList()))
        assertEquals(2, catalog.applications.count { it.source == "Wine" })
        assertEquals(1, catalog.applications.count { it.source == "User" })
    }
}
