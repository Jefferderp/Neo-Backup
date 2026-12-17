package com.machiav3lli.backup.manager.actions

import android.os.Process
import com.machiav3lli.backup.BuildConfig
import com.machiav3lli.backup.NeoApp
import com.machiav3lli.backup.data.entity.Package
import com.machiav3lli.backup.data.plugins.InternalShellScriptPlugin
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
    private val userInfo = Regex("""UserInfo\{(\d+):(.*):[0-9a-fA-F]+}""")
    private const val UID_RANGE = 100000

    // Use our process UID rather than a Binder caller or the foreground user.
    private val source: Int get() = Process.myUid() / UID_RANGE

    fun canClone(app: Package) = app.isApp && app.isInstalled &&
            app.packageName != BuildConfig.APPLICATION_ID

    internal fun parseTargets(lines: List<String>, source: Int): Map<Int, String> = buildMap {
        for (line in lines) {
            val match = userInfo.find(line) ?: continue
            val id = match.groupValues[1].toIntOrNull() ?: continue
            if (id != source) put(id, "${match.groupValues[2]} ($id)")
        }
    }

    suspend fun targets(): Map<Int, String> = withContext(Dispatchers.IO) {
        parseTargets(runAsRoot("pm list users").out, source)
    }

    suspend fun run(app: Package, target: Int) = withContext(Dispatchers.IO) {
        cloneLock.withLock {
            require(canClone(app)) { "Select an installed app" }
            require(target in targets()) { "Invalid destination profile" }
            val pkg = app.packageName
            val info = NeoApp.NB.packageManager.getApplicationInfo(pkg, 0)
            require(info.uid / UID_RANGE == source && info.uid != Process.myUid()) {
                "Invalid source profile or package"
            }
            val script = checkNotNull(InternalShellScriptPlugin.findScript("clone")) {
                "Clone script not available"
            }
            val command = "sh ${quote(script)} $utilBoxQ ${quote(pkg)} $source $target ${info.uid % UID_RANGE}"
            val result = runAsRoot(command, throwFail = false)
            check(result.isSuccess) {
                result.err.joinToString("\n").ifBlank { "Clone failed (exit ${result.code})" }
            }
        }
    }
}
