package com.machiav3lli.backup.manager.actions

import android.os.Process
import com.machiav3lli.backup.BuildConfig
import com.machiav3lli.backup.data.entity.Package
import com.machiav3lli.backup.data.plugins.InternalShellScriptPlugin
import com.machiav3lli.backup.data.preferences.CloneProfiles
import com.machiav3lli.backup.manager.handler.ShellHandler.Companion.quote
import com.machiav3lli.backup.manager.handler.ShellHandler.Companion.runAsRoot
import com.machiav3lli.backup.manager.handler.ShellHandler.Companion.utilBoxQ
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
    suspend fun sourceApps(source: Int, pkg: String? = null): Map<String, Int> = withContext(Dispatchers.IO) {
        require(source >= 0)
        check(runAsRoot("am get-started-user-state $source").out.singleOrNull() == "RUNNING_UNLOCKED") {
            "Start and unlock profile $source"
        }
        val filter = pkg?.let { " ${quote(it)}" }.orEmpty()
        val lines = runAsRoot("pm list packages -U --user $source$filter").out
        parsePackages(lines, source, Process.myUid() % UID_RANGE)
    }

    enum class Operation(val argument: String) {
        INSTALL("--install"), REPLACE("--replace")
    }

    /**
     * What a clone would do at the destination, as reported by the transfer script.
     * [bytesToCopy] is the live size of the five data trees in the source; [apkState]
     * tells whether the destination already has the app (`apk`) or not (`none`), and
     * [apkBytes] is the size of the source's base APK plus splits.
     */
    data class Preview(
        val operation: Operation,
        val apkState: String,
        val bytesToCopy: Long,
        val apkBytes: Long,
    ) {
        val overwrites: Boolean get() = operation == Operation.REPLACE
    }

    internal fun parsePreview(lines: List<String>): Preview? {
        val fields = lines.singleOrNull()?.trim()?.split(Regex("""\s+""")) ?: return null
        if (fields.size != 4) return null
        val operation = when (fields[0]) {
            "install" -> Operation.INSTALL
            "replace" -> Operation.REPLACE
            else -> return null
        }
        if (fields[1] !in setOf("apk", "none")) return null
        val data = fields[2].toLongOrNull()?.takeIf { it >= 0 } ?: return null
        val apk = fields[3].toLongOrNull()?.takeIf { it >= 0 } ?: return null
        return Preview(operation, fields[1], data, apk)
    }

    /**
     * Free space the destination needs. Staging keeps a copy next to the destination
     * while the old data still exists, so each source byte is charged twice. The APK
     * is added only when the destination does not have the app yet.
     */
    data class StorageNeed(
        val bytesToCopy: Long,
        val apkState: String,
        val required: Long,
    ) {
        val requiredForApk: Long get() = if (apkState == "none") required - bytesToCopy * 2 else 0L
        val requiredForData: Long get() = bytesToCopy * 2

        fun insufficient(free: Long) = free < required

        companion object {
            fun of(bytesToCopy: Long, apkState: String, apkBytes: Long): StorageNeed? {
                if (bytesToCopy < 0 || apkBytes < 0 || apkState !in setOf("apk", "none")) return null
                val apk = if (apkState == "none") apkBytes else 0L
                return StorageNeed(bytesToCopy, apkState, bytesToCopy * 2 + apk)
            }

            fun sum(needs: List<StorageNeed>): StorageNeed {
                require(needs.isNotEmpty()) { "No apps to plan" }
                return StorageNeed(
                    bytesToCopy = needs.sumOf { it.bytesToCopy },
                    apkState = if (needs.any { it.apkState == "none" }) "none" else "apk",
                    required = needs.sumOf { it.required },
                )
            }
        }
    }

    /** One app lined up for cloning. */
    data class Item(
        val pkg: String,
        val appId: Int,
        val label: String,
        val preview: Preview,
    )

    suspend fun preview(pkg: String, route: CloneProfiles.Resolved, appId: Int): Preview =
        invokeScript(pkg, route, appId, "--preview")
            .let { lines -> checkNotNull(parsePreview(lines)) { "Cannot verify destination package" } }

    suspend fun run(pkg: String, route: CloneProfiles.Resolved, appId: Int, confirmed: Operation) {
        invokeScript(pkg, route, appId, confirmed.argument)
    }

    /** Free bytes on the data partition that holds every profile's app storage. */
    suspend fun destinationFreeBytes(): Long? = withContext(Dispatchers.IO) {
        val result = runAsRoot("df -Pk /data", throwFail = false)
        if (!result.isSuccess) return@withContext null
        result.out.getOrNull(1)?.trim()?.split(Regex("""\s+"""))?.getOrNull(3)
            ?.toLongOrNull()?.times(1024)
    }

    private suspend fun invokeScript(
        pkg: String,
        route: CloneProfiles.Resolved,
        expectedAppId: Int,
        mode: String,
    ): List<String> = withContext(Dispatchers.IO) {
        cloneLock.withLock {
            require(route.ids.resolve(profiles()) == route) { "Clone profiles changed" }
            val (source, target) = route.ids
            // pm's package filter is a substring match. Require the exact package and UID.
            val appId = sourceApps(source, pkg)[pkg]
            require(appId == expectedAppId) { "Source package changed or not installed in profile $source" }
            val script = checkNotNull(InternalShellScriptPlugin.findScript("clone")) {
                "Clone script not available"
            }
            val command = "sh ${quote(script)} $utilBoxQ $mode ${quote(pkg)} $source $target $appId"
            val result = runAsRoot(command, throwFail = false)
            check(result.isSuccess) {
                result.err.joinToString("\n").ifBlank { "Clone failed (exit ${result.code})" }
            }
            result.out
        }
    }
}
