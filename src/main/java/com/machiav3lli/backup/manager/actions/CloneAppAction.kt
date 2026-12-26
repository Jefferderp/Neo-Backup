package com.machiav3lli.backup.manager.actions

import android.os.Process
import com.machiav3lli.backup.BuildConfig
import com.machiav3lli.backup.NeoApp
import com.machiav3lli.backup.data.entity.Package
import com.machiav3lli.backup.data.plugins.InternalShellScriptPlugin
import com.machiav3lli.backup.data.preferences.CloneProfiles
import com.machiav3lli.backup.manager.handler.ShellHandler.Companion.quote
import com.machiav3lli.backup.manager.handler.ShellHandler.Companion.runAsRoot
import com.machiav3lli.backup.manager.handler.ShellHandler.Companion.utilBoxQ
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Clone live data on this device; never change the profile used by regular backups/restores. */
object CloneAppAction {
    private val cloneLock = Mutex()
    private val userInfo = Regex("""UserInfo\{(\d+):(.*):[0-9a-fA-F]+\}""")
    private val verboseUser = Regex("""^\s*\d+: id=(\d+), name=(.*), type=([^,]+), flags=""")
    private val packageUid = Regex("""package:([a-zA-Z0-9_][a-zA-Z0-9_.]*)\s+uid:(\d+)""")
    private const val UID_RANGE = 100000

    val runningProfile: Int get() = Process.myUid() / UID_RANGE

    // Local installation state says nothing about the configured source.
    fun canClone(app: Package) = app.isApp && app.packageName != BuildConfig.APPLICATION_ID

    internal fun parseProfiles(lines: List<String>): Map<Int, String> = buildMap {
        for (line in lines) {
            val match = verboseUser.find(line) ?: userInfo.find(line) ?: continue
            val id = match.groupValues[1].toIntOrNull() ?: continue
            val name = match.groupValues[2].takeUnless { it.isBlank() || it == "null" }
            val type = match.groupValues.getOrNull(3)?.removePrefix("android.os.usertype.")
            val label = when {
                type == "profile.PRIVATE" -> "Private Space"
                name != null -> name
                id == 0 -> "Owner"
                else -> type ?: "Profile"
            }
            put(id, "$label ($id)")
        }
    }

    suspend fun profiles(): Map<Int, String> = withContext(Dispatchers.IO) {
        // Standard output supplies the inventory. Enrich it where Android reports user types.
        val users = parseProfiles(runAsRoot("pm list users").out)
        val verbose = runAsRoot("cmd user list -v", throwFail = false)
        if (!verbose.isSuccess) users else users + parseProfiles(verbose.out).filterKeys { it in users }
    }

    internal fun parsePackages(lines: List<String>, source: Int, ownAppId: Int): Map<String, Int> = buildMap {
        for (line in lines) {
            val (pkg, uidText) = packageUid.matchEntire(line.trim())?.destructured ?: continue
            val uid = uidText.toIntOrNull() ?: continue
            if (uid / UID_RANGE != source) continue
            val appId = uid % UID_RANGE
            if (pkg != BuildConfig.APPLICATION_ID && appId != ownAppId) put(pkg, appId)
        }
    }

    // PackageManager in the app process cannot see apps installed only in Private Space.
    suspend fun profileApps(user: Int, pkg: String? = null): Map<String, Int> = withContext(Dispatchers.IO) {
        require(user >= 0)
        check(runAsRoot("am get-started-user-state $user").out.singleOrNull() == "RUNNING_UNLOCKED") {
            "Start and unlock profile $user"
        }
        val filter = pkg?.let { " ${quote(it)}" }.orEmpty()
        val lines = runAsRoot("pm list packages -U --user $user$filter").out
        parsePackages(lines, user, Process.myUid() % UID_RANGE)
    }

    // Never fall back to the local launcher: it may open the original instead.
    internal suspend fun openClone(
        item: Item,
        route: CloneProfiles.Resolved,
        apps: suspend (Int, String) -> Map<String, Int> = ::profileApps,
        start: (String) -> Boolean = { command ->
            val result = runAsRoot(command, throwFail = false)
            result.isSuccess && "Status: ok" in result.out
        },
    ): Boolean {
        val target = route.ids.target
        if (apps(target, item.pkg)[item.pkg] != item.appId) return false
        return withContext(Dispatchers.IO) {
            // Match a launcher tap (NEW_TASK | RESET_TASK_IF_NEEDED).
            start("am start -W --user $target -a android.intent.action.MAIN -c android.intent.category.LAUNCHER " +
                "-f 0x10200000 -p ${quote(item.pkg)}")
        }
    }

    enum class Operation(val argument: String) {
        INSTALL("--install"), REPLACE("--replace")
    }

    internal const val MAX_COPY_KIB = 1_073_741_823L
    private val previewLine = Regex("""(install|replace)[ \t]+([0-9]+|-)""")

    data class Preview(val operation: Operation, val copyKiB: Long?) {
        val overwrites: Boolean get() = operation == Operation.REPLACE
    }

    internal fun parsePreview(lines: List<String>): Preview? {
        val line = lines.singleOrNull()?.trim(' ', '\t') ?: return null
        val (mode, size) = previewLine.matchEntire(line)?.destructured ?: return null
        val copyKiB = if (size == "-") null else {
            size.toLongOrNull()?.takeIf { it <= MAX_COPY_KIB } ?: return null
        }
        return Preview(if (mode == "install") Operation.INSTALL else Operation.REPLACE, copyKiB)
    }

    /** One app lined up for cloning. */
    data class Item(
        val pkg: String,
        val appId: Int,
        val label: String,
        val preview: Preview,
    )

    suspend fun preview(pkg: String, route: CloneProfiles.Resolved, appId: Int, estimate: Boolean = true): Preview {
        val result = invokeScript(pkg, route, appId, if (estimate) "--preview" else "--recheck")
        check(result.isSuccess) { result.err.joinToString("\n").ifBlank { "Preview failed (exit ${result.code})" } }
        return checkNotNull(parsePreview(result.out)) { "Cannot verify destination package" }
    }

    sealed interface Outcome {
        data class Committed(
            val cleanup: List<String> = emptyList(),
        ) : Outcome
        data class Failed(val detail: String?) : Outcome
        data class RecoveryRequired(val paths: List<String>, val detail: String?) : Outcome
    }

    internal fun parseOutcome(code: Int, out: List<String>, err: List<String>): Outcome {
        val pending = linkedSetOf<String>()
        val cleanup = mutableListOf<String>()
        val recovery = mutableListOf<String>()
        var commits = 0
        var finished = false
        var malformed = false
        // pm may also write informational lines to stdout.
        for (line in out) {
            when {
                finished && line.startsWith("NB_") -> malformed = true
                line == "NB_FINISHED" -> finished = true
                line.startsWith("NB_PENDING /") -> {
                    if (!pending.add(line.substringAfter(' ')) || commits != 0 || recovery.isNotEmpty()) malformed = true
                }
                line == "NB_COMMITTED" -> {
                    if (cleanup.isNotEmpty()) malformed = true
                    commits++
                }
                line.startsWith("NB_CLEANUP /") -> cleanup += line.substringAfter(' ')
                line.startsWith("NB_RECOVERY /") -> recovery += line.substringAfter(' ')
                line.startsWith("NB_") -> malformed = true
            }
        }
        val detail = err.joinToString("\n").takeIf { it.isNotBlank() }
        val paths = recovery + cleanup
        // The shell announces each work directory before displacing data.
        // Only a complete cleanup report can narrow that list after a failure.
        if (paths.any { it !in pending } || paths.distinct().size != paths.size) malformed = true
        if (malformed || !finished && pending.isNotEmpty()) {
            return Outcome.RecoveryRequired((pending + paths).toList(), detail)
        }
        if (code == 0 && commits == 1 && recovery.isEmpty() && finished && pending.isNotEmpty()) {
            return Outcome.Committed(cleanup)
        }
        // A lost shell or contradictory result is not evidence of a safe rollback.
        if (code in 1..125 && commits == 0 && paths.isEmpty()) {
            return Outcome.Failed(detail ?: "Exit $code")
        }
        val uncertain = code !in 1..125 || commits != 0 || cleanup.isNotEmpty()
        return Outcome.RecoveryRequired(if (uncertain) (pending + paths).toList() else paths, detail)
    }

    suspend fun run(item: Item, route: CloneProfiles.Resolved, stopPeers: List<String>): Outcome {
        val result = invokeScript(item.pkg, route, item.appId, item.preview.operation.argument, stopPeers)
        return parseOutcome(result.code, result.out, result.err)
    }

    private suspend fun invokeScript(
        pkg: String,
        route: CloneProfiles.Resolved,
        expectedAppId: Int,
        mode: String,
        stopPeers: List<String> = emptyList(),
    ): Shell.Result = withContext(Dispatchers.IO) {
        cloneLock.withLock {
            require(route.ids.resolve(profiles()) == route) { "Clone profiles changed" }
            val (source, target) = route.ids
            // pm's package filter is a substring match. Require the exact package and UID.
            val appId = profileApps(source, pkg)[pkg]
            require(appId == expectedAppId) { "Source package changed or not installed in profile $source" }
            val script = checkNotNull(InternalShellScriptPlugin.findScript("clone")) {
                "Clone script not available"
            }
            val helper = NeoApp.context.applicationInfo.nativeLibraryDir + "/libnbclone.so"
            val command = "sh ${quote(script)} --v8 $utilBoxQ $mode ${quote(pkg)} $source $target $appId ${quote(helper)}" +
                stopPeers.joinToString("") { " ${quote(it)}" }
            runAsRoot(command, throwFail = false)
        }
    }
}
