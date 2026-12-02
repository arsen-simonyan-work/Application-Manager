package am.applicationmanager

import java.io.File

/** Recognize the executable, not the launcher directory or arbitrary arguments. */
internal data class WineInvocation(
    val runner: String,
    val arguments: List<String>,
    val explicitPrefix: String?,
    val extraEnvironment: Boolean
) {
    fun prefix(): String = explicitPrefix
        ?: System.getenv("WINEPREFIX")
        ?: File(System.getProperty("user.home"), ".wine").path

    /** Open only the existing, identified prefix; never create a new one. */
    fun uninstallerArgs(): List<String>? {
        val prefix = File(prefix())
        if (extraEnvironment || !prefix.isAbsolute ||
            !File(prefix, "system.reg").isFile ||
            !File(prefix, "drive_c").isDirectory) return null
        if (runner.contains('/') && (!File(runner).isAbsolute || !File(runner).canExecute())) return null
        return listOf("/usr/bin/env", "WINEPREFIX=" + prefix.path, runner, "uninstaller")
    }
}

internal object WineLauncher {
    private val runners = setOf("wine", "wine64", "wine-stable", "wine64-stable",
        "wine-development", "wine64-development")
    private val assignment = Regex("[A-Za-z_][A-Za-z0-9_]*=.*")

    fun parse(tokens: List<String>): WineInvocation? {
        var index = 0
        var prefix: String? = null
        var extraEnvironment = false
        if (tokens.firstOrNull()?.let { File(it).name } == "env") {
            index++
            while (index < tokens.size) {
                val token = tokens[index]
                if (token == "--") { index++; break }
                if (token.startsWith("-")) return null // unsupported env option: do not guess
                if (!assignment.matches(token)) break
                if (token.substringBefore('=') == "WINEPREFIX") prefix = token.substringAfter('=')
                else extraEnvironment = true
                index++
            }
        }
        val runner = tokens.getOrNull(index) ?: return null
        if (File(runner).name !in runners) return null
        return WineInvocation(runner, tokens.drop(index + 1), prefix, extraEnvironment)
    }

    fun group(original: String, tokens: List<String>): String =
        if (parse(tokens) != null) "Wine" else original
}
