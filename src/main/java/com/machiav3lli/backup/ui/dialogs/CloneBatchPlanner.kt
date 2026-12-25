package com.machiav3lli.backup.ui.dialogs

import com.machiav3lli.backup.manager.actions.CloneAppAction.MAX_COPY_KIB
import com.machiav3lli.backup.manager.actions.CloneAppAction.Preview
import java.util.Locale

/** Pure decision logic for the clone confirmation, kept free of Android types. */
internal object CloneBatchPlanner {
    data class Plan(
        val required: Long?,
        val overwrites: List<String>,
    ) {
        fun canRun(accepted: Boolean) = overwrites.isEmpty() || accepted
    }

    fun plan(previews: Map<String, Preview>): Plan {
        require(previews.isNotEmpty())
        val required = requiredBytes(previews.values.asSequence().map { it.copyKiB })
        return Plan(required, previews.filterValues { it.overwrites }.keys.toList())
    }

    // Advisory allowance only. Never display a partial estimate for a batch.
    internal fun requiredBytes(sizesKiB: Sequence<Long?>): Long? {
        var total = 0L
        for (size in sizesKiB) {
            if (size == null || size !in 0..MAX_COPY_KIB || size > (Long.MAX_VALUE - total) / 2048) return null
            total += size * 2048
        }
        return total
    }

    fun formatBytes(v: Long): String = when {
        v < 1024 -> "$v B"
        v < 1024 * 1024 -> String.format(Locale.getDefault(), "%.1f KiB", v / 1024.0)
        v < 1024L * 1024 * 1024 -> String.format(Locale.getDefault(), "%.1f MiB", v / 1024.0 / 1024)
        else -> String.format(Locale.getDefault(), "%.2f GiB", v / 1024.0 / 1024 / 1024)
    }
}
