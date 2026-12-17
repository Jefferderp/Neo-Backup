package com.machiav3lli.backup.ui.dialogs

import com.machiav3lli.backup.manager.actions.CloneAppAction.Preview
import com.machiav3lli.backup.manager.actions.CloneAppAction.StorageNeed
import java.util.Locale

/** Pure decision logic for the clone confirmation, kept free of Android types. */
internal object CloneBatchPlanner {
    class Question(val packages: List<String>, val overwrites: Boolean)

    class Plan(
        /** Packages that may run now, in order. `null` while the user still has to answer. */
        val ready: List<String>?,
        val questions: List<Question>,
        /** Package -> reason, for apps that will not be cloned. */
        val skipped: Map<String, String>,
        /** Human-readable blocker that applies to the whole batch, if any. */
        val blocked: String?,
    )

    fun plan(
        previews: Map<String, Preview>,
        free: Long?,
        overwriteChoice: Boolean? = null,
    ): Plan {
        require(previews.isNotEmpty()) { "Nothing to clone" }
        val needs = previews.mapValues { (_, p) ->
            StorageNeed.of(p.bytesToCopy, p.apkState, p.apkBytes)
                ?: return Plan(null, emptyList(), previews.keys.associateWith { "Unreadable size" }, null)
        }
        val overwriting = previews.filterValues { it.overwrites }.keys.toList()

        // Storage is checked for the batch as a whole: a half-cloned batch is worse than none.
        val total = StorageNeed.sum(needs.values.toList())
        if (free != null && total.insufficient(free)) {
            return Plan(
                null, emptyList(), emptyMap(),
                "Not enough free space in profile storage. Needed ${bytes(total.required)}, " +
                    "available ${bytes(free)}.",
            )
        }
        if (overwriting.isNotEmpty() && overwriteChoice == null) {
            return Plan(null, listOf(Question(overwriting, overwrites = true)), emptyMap(), null)
        }
        val skipped = if (overwriteChoice == false) {
            overwriting.associateWith { "Skipped: destination data was not replaced" }
        } else emptyMap()
        val ready = previews.keys.filterNot { it in skipped }.toList()
        return Plan(if (ready.isEmpty()) null else ready, emptyList(), skipped, null)
    }

    fun formatBytes(v: Long): String = bytes(v)

    private fun bytes(v: Long): String = when {
        v < 1024 -> "$v B"
        v < 1024 * 1024 -> String.format(Locale.US, "%.1f KiB", v / 1024.0)
        v < 1024L * 1024 * 1024 -> String.format(Locale.US, "%.1f MiB", v / 1024.0 / 1024)
        else -> String.format(Locale.US, "%.2f GiB", v / 1024.0 / 1024 / 1024)
    }
}
