package am.applicationmanager

import java.io.File
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.TimeUnit

private val home = System.getProperty("user.home")
private val userDesktop = "$home/.local/share/applications"
private val flatpakUser = "$home/.local/share/flatpak/exports/share/applications"
private val groups = listOf("System", "User", "Snap", "Flatpak", "Wine", "Other")
val allTabs = listOf("All", "Unique", "Duplicates") + groups

data class AppRecord(
    val name: String,
    val group: String,
    val entry: String,
    val exec: String,
    val path: String,
    val icon: String = "",
    val reason: String = "",
    /** Stable and unique within a scan; retained in duplicate copies and filtered tabs. */
    val listKey: String = ""
)

data class ScanResult(val all: List<AppRecord>, val unique: List<AppRecord>, val duplicates: List<AppRecord>) {
    fun forTab(tab: String): List<AppRecord> = when (tab) {
        "All" -> all
        "Unique" -> unique
        "Duplicates" -> duplicates
        else -> all.filter { it.group == tab }
    }
}

/** No shell interpolation: every external command is a separate argv element. */
object LinuxBackend {
    private val locations = listOf(
        "/usr/share/applications" to "System",
        "/usr/local/share/applications" to "System",
        userDesktop to "User",
        "/var/lib/snapd/desktop/applications" to "Snap",
        "/var/lib/flatpak/exports/share/applications" to "Flatpak",
        flatpakUser to "Flatpak"
    )
    private val priority = mapOf("System" to 3, "Flatpak" to 3, "Snap" to 3, "User" to 2, "Wine" to 1, "Other" to 0)

    /** Read stdout concurrently to avoid pipe-buffer deadlock for large systemctl lists. */
    fun command(vararg args: String, timeoutSeconds: Long = 25): Pair<Int, String> = try {
        val process = ProcessBuilder(*args).redirectErrorStream(true).start()
        val output = StringBuilder()
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        if (output.length < 2_000_000) output.append(line).append('\n')
                    }
                }
            } catch (_: Exception) { }
        }
        reader.isDaemon = true
        reader.start()
        val completed = if (timeoutSeconds == 0L) { process.waitFor(); true }
            else process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!completed) {
            process.destroyForcibly()
            process.waitFor(2, TimeUnit.SECONDS)
        }
        reader.join(2_000)
        (if (completed) process.exitValue() else -1) to
            (if (completed) output.toString() else "Command timed out")
    } catch (e: Exception) { -1 to (e.message ?: e.toString()) }

    fun start(vararg args: String) {
        ProcessBuilder(*args).redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
    }

    private fun bool(value: String?) = value.equals("true", true) || value.equals("1") || value.equals("yes", true)

    private fun parseDesktop(file: File): Map<String, String> {
        var section = ""
        val map = mutableMapOf<String, String>()
        file.forEachLine(Charsets.UTF_8) { original ->
            val line = original.trim()
            if (line.startsWith("[") && line.endsWith("]")) section = line.removeSurrounding("[", "]")
            else if (section == "Desktop Entry" && !line.startsWith("#")) {
                val index = line.indexOf('=')
                if (index > 0) map[line.substring(0, index).trim()] = line.substring(index + 1).trim()
            }
        }
        return map
    }

    private fun localized(fields: Map<String, String>, key: String): String {
        val userLang = System.getenv("LANGUAGE")?.substringBefore(':')
            ?: System.getenv("LC_ALL")?.takeIf { it.isNotBlank() }
            ?: System.getenv("LANG") ?: Locale.getDefault().toString()
        val lang = userLang.substringBefore('.')
        return listOf(lang, lang.substringBefore('_'), "en_US", "en")
            .firstNotNullOfOrNull { fields["$key[$it]"]?.takeIf(String::isNotBlank) }
            ?: fields[key].orEmpty()
    }

    /** Quote-aware Linux desktop Exec tokenizer. Removes % field codes and supports quoted paths. */
    fun tokenize(input: String): List<String> {
        val parts = mutableListOf<String>()
        val token = StringBuilder()
        var quote = '\u0000'
        var escape = false
        var active = false
        for (ch in input) {
            if (escape) { token.append(ch); escape = false; active = true; continue }
            if (ch == '\\' && quote != '\'') { escape = true; active = true; continue }
            if ((ch == '"' || ch == '\'') && (quote == '\u0000' || quote == ch)) {
                quote = if (quote == '\u0000') ch else '\u0000'; active = true; continue
            }
            if (ch.isWhitespace() && quote == '\u0000') {
                if (active) { parts.add(token.toString()); token.clear(); active = false }
            } else { token.append(ch); active = true }
        }
        if (active) parts.add(token.toString())
        return parts.filter { it.isNotBlank() && !it.matches(Regex("%[fFuUdDnNickvm]")) }
            .map { it.replace("%%", "%").replace(Regex("%[fFuUdDnNickvm]"), "") }.filter(String::isNotBlank)
    }

    private fun launchTokens(exec: String): List<String> {
        val tokens = tokenize(exec)
        if (tokens.firstOrNull() != "env") return tokens
        val firstCommand = tokens.drop(1).indexOfFirst { !it.contains('=') && !it.startsWith("-") }
        return if (firstCommand >= 0) tokens.drop(firstCommand + 1) else emptyList()
    }

    /** Only .desktop launchers represent applications, never arbitrary directories. */
    internal fun desktopRecord(file: File, group: String): AppRecord? {
        val fields = parseDesktop(file)
        if (fields["Type"]?.let { it != "Application" } == true ||
            bool(fields["NoDisplay"]) || bool(fields["Hidden"])) return null
        val exec = fields["Exec"].orEmpty()
        val wine = WineLauncher.parse(tokenize(exec))
        val executable = wine?.runner ?: launchTokens(exec).firstOrNull()
        if (executable?.startsWith('/') == true && !File(executable).exists()) return null
        return AppRecord(
            localized(fields, "Name").ifBlank { file.nameWithoutExtension },
            if (wine != null) "Wine" else group, file.name, exec, file.absolutePath, fields["Icon"].orEmpty()
        )
    }

    private fun desktopEntries(): List<AppRecord> = locations.flatMap { (folder, group) ->
        File(folder).listFiles { file -> file.isFile && file.extension.equals("desktop", ignoreCase = true) }
            ?.toList().orEmpty().mapNotNull { file ->
                try { desktopRecord(file, group) } catch (_: Exception) { null }
            }
    }

    private fun snapEntries(): List<AppRecord> {
        val (code, output) = command("snap", "list")
        if (code != 0) return emptyList()
        return output.lines().drop(1).mapNotNull { line ->
            val name = line.trim().split(Regex("\\s+")).firstOrNull()?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            AppRecord(name, "Snap", "$name.snap", "snap run $name", "")
        }
    }

    private fun flatpakEntries(): List<AppRecord> {
        // Ask Flatpak for its user-facing name as well as the stable application ID.
        val (code, output) = command("flatpak", "list", "--app", "--columns=application,name")
        if (code != 0) return emptyList()
        return output.lines().mapNotNull { line ->
            val columns = line.trim().split('\t', limit = 2)
            val id = columns.firstOrNull()?.trim().orEmpty()
            if (id.isBlank()) null
            else AppRecord(columns.getOrNull(1)?.trim()?.takeIf(String::isNotBlank) ?: id,
                "Flatpak", "$id.flatpakref", "flatpak run $id", "")
        }
    }

    private fun wineEntries(): List<AppRecord> {
        // Wine's Program Files folders include shared components such as "Common Files".
        // Scan actual Wine-created .desktop launchers instead of guessing from folders.
        val wineLaunchers = File(userDesktop, "wine")
        if (!wineLaunchers.isDirectory) return emptyList()
        return wineLaunchers.walkTopDown().maxDepth(8)
            .filter { it.isFile && it.extension.equals("desktop", ignoreCase = true) }
            .mapNotNull { file ->
                try { desktopRecord(file, "Wine") } catch (_: Exception) { null }
            }.toList()
    }

    fun scan(onProgress: (Int, Int) -> Unit = { _, _ -> }): ScanResult {
        val records = (desktopEntries() + snapEntries() + flatpakEntries() + wineEntries())
            .sortedWith(compareBy<AppRecord> { it.name.lowercase(Locale.ROOT) }
                .thenBy { it.group }.thenBy { it.path }.thenBy { it.entry }.thenBy { it.exec })
            .mapIndexed { index, rec -> rec.copy(listKey = "$index|${rec.group}|${rec.path}|${rec.entry}") }
        val unique = linkedMapOf<Pair<String, String>, AppRecord>()
        val duplicates = mutableListOf<AppRecord>()
        records.forEachIndexed { index, rec ->
            val key = rec.name.trim().lowercase() to rec.exec.trim().lowercase()
            val previous = unique[key]
            if (previous == null) unique[key] = rec
            else if ((priority[rec.group] ?: 0) > (priority[previous.group] ?: 0)) {
                duplicates.add(previous.copy(reason = "Replaced by ${rec.group}"))
                unique[key] = rec
            } else duplicates.add(rec.copy(reason = "Duplicate of ${previous.group}"))
            onProgress(index + 1, records.size)
        }
        return ScanResult(records, unique.values.sortedBy { it.name.lowercase() }, duplicates)
    }

    fun launch(rec: AppRecord) {
        val args = when {
            WineLauncher.parse(tokenize(rec.exec)) != null -> tokenize(rec.exec)
            rec.exec.isNotBlank() -> launchTokens(rec.exec)
            rec.group == "Snap" -> listOf("snap", "run", nativeId(rec))
            rec.group == "Flatpak" -> listOf("flatpak", "run", nativeId(rec))
            else -> emptyList()
        }
        require(args.isNotEmpty()) { "No launch command available" }
        start(*args.toTypedArray())
    }

    fun openFolder(rec: AppRecord) {
        require(rec.path.isNotBlank()) { "No desktop file associated with this entry" }
        val file = File(rec.path)
        val candidates = listOf(listOf("nautilus", "--select", file.path),
            listOf("dolphin", "--select", file.path), listOf("nemo", "--browser", "--select", file.path),
            listOf("thunar", "--select", file.path), listOf("xdg-open", file.parent))
        for (args in candidates) try { start(*args.toTypedArray()); return } catch (_: Exception) { }
        error("No file manager found")
    }

    fun openEntry(rec: AppRecord) {
        require(rec.path.isNotBlank()) { "No .desktop file associated with this entry" }
        start("xdg-open", rec.path)
    }

    private fun owningPackage(path: String): String? {
        if (path.isBlank()) return null
        if (available("dpkg")) {
            val (status, output) = command("dpkg", "-S", path)
            if (status == 0) return output.lineSequence().firstOrNull()?.substringBefore(':')?.trim()?.takeIf(String::isNotBlank)
        }
        if (available("rpm")) {
            val (status, output) = command("rpm", "-qf", "--queryformat", "%{NAME}", path)
            if (status == 0) return output.trim().takeIf(String::isNotBlank)
        }
        if (available("pacman")) {
            val (status, output) = command("pacman", "-Qo", path)
            if (status == 0) return output.substringAfter(" is owned by ", "").substringBefore(' ').takeIf(String::isNotBlank)
        }
        return null
    }

    private fun available(binary: String): Boolean = (System.getenv("PATH") ?: "")
        .split(File.pathSeparator).any { File(it, binary).canExecute() }

    private fun nativeId(rec: AppRecord): String {
        val tokens = launchTokens(rec.exec)
        if (rec.group == "Snap") {
            val snapIdx = tokens.indexOf("snap")
            if (snapIdx >= 0 && tokens.getOrNull(snapIdx + 1) == "run") return tokens.getOrNull(snapIdx + 2)?.substringBefore('.') ?: rec.name
            return rec.entry.removeSuffix(".desktop").removeSuffix(".snap").substringBefore('_')
        }
        return rec.entry.removeSuffix(".desktop").removeSuffix(".flatpakref").ifBlank { rec.name }
    }

    fun isUserLauncher(rec: AppRecord): Boolean = try {
        val target = File(rec.path).canonicalFile
        val root = File(userDesktop).canonicalFile
        target.isFile && target.extension.equals("desktop", true) &&
            target.toPath().startsWith(root.toPath()) && target != root
    } catch (_: Exception) { false }

    /** Only removes a user-owned .desktop file, never the installed program. */
    fun deleteUserLauncher(rec: AppRecord): Pair<Boolean, String> {
        require(isUserLauncher(rec)) { "This is not a removable user launcher" }
        val target = File(rec.path).canonicalFile
        Files.delete(target.toPath())
        return true to "Launcher deleted; program files preserved"
    }

    data class RemovalPreview(
        val record: AppRecord,
        val allowed: Boolean,
        val description: String,
        internal val token: String? = null,
        internal val wineArgs: List<String>? = null
    )

    private fun aptGuard(): String =
        LinuxBackend::class.java.getResourceAsStream("/apt-removal-guard.py")
            ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            ?: error("Package safety guard is unavailable")

    /** No direct package removal path. Unsupported backends are intentionally read-only. */
    fun previewRemoval(rec: AppRecord): RemovalPreview {
        if (rec.group == "Wine" || WineLauncher.parse(tokenize(rec.exec)) != null) {
            val wine = WineLauncher.parse(tokenize(rec.exec))
            val args = wine?.uninstallerArgs()
            return if (args == null) RemovalPreview(rec, false,
                "Wine runner or existing prefix could not be safely verified. No changes made.")
            else RemovalPreview(rec, true,
                "Open Wine's external uninstaller in prefix: " + args[1].substringAfter('=') +
                    "\nApplication Manager will not remove files.", wineArgs = args)
        }
        if (rec.group != "System" || !File("/usr/bin/dpkg-query").canExecute() ||
            !File("/usr/bin/python3").canExecute() || !File("/usr/bin/pkexec").canExecute()) {
            return RemovalPreview(rec, false,
                "Safe package removal is not available for this application or package manager. No changes made.")
        }
        return try {
            val (code, output) = command("/usr/bin/python3", "-I", "-c", aptGuard(),
                "preview", rec.path, timeoutSeconds = 90)
            val lines = output.lines()
            val marker = lines.filter { it.startsWith("AM_ALLOWED ") }
            val token = marker.singleOrNull()?.removePrefix("AM_ALLOWED ")
                ?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }
            val details = lines.filterNot { it.startsWith("AM_ALLOWED ") }.joinToString("\n").trim()
            RemovalPreview(rec, code == 0 && token != null,
                details.ifBlank { "Safety verification returned no details. No changes made." },
                if (code == 0) token else null)
        } catch (e: Exception) {
            RemovalPreview(rec, false, "Safety verification failed: ${e.message}")
        }
    }

    /** The privileged guard rechecks the confirmed transaction under the APT lock. */
    @Synchronized
    fun uninstall(rec: AppRecord, preview: RemovalPreview): Pair<Boolean, String> {
        if (!preview.allowed || preview.record != rec) return false to "No approved removal plan"
        if (rec.group == "Wine" || WineLauncher.parse(tokenize(rec.exec)) != null) {
            val args = WineLauncher.parse(tokenize(rec.exec))?.uninstallerArgs()
            if (args == null || args != preview.wineArgs)
                return false to "Wine environment changed or could not be verified"
            start(*args.toTypedArray())
            return true to "Wine uninstaller opened; no files removed by Application Manager"
        }
        if (rec.group != "System" || preview.token == null ||
            !preview.token.matches(Regex("[0-9a-f]{64}"))) {
            return false to "Safe package removal is not available"
        }
        // Never forcibly terminate dpkg in the middle of an approved transaction.
        val (code, output) = command("/usr/bin/pkexec", "/usr/bin/python3", "-I", "-c",
            aptGuard(), "execute", rec.path, preview.token, timeoutSeconds = 0)
        val ok = code == 0 && output.lines().any { it == "AM_COMPLETED" }
        val details = output.lines().filterNot { it == "AM_COMPLETED" }.joinToString("\n").trim()
        return ok to details.ifBlank { if (ok) "Completed" else "Removal stopped or authentication cancelled" }
    }
}
