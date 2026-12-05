package ru.tvapk.installer

/**
 * Keeps the one-tap maintenance entry point closed while a previous cleanup
 * operation needs reconciliation. This is a UI guard; execution still repeats
 * the durable-journal checks before any device mutation.
 */
internal object MaintenanceDashboardPolicy {
    internal fun canStartMaintenance(
        busy: Boolean,
        cleanupJournalCorrupt: Boolean,
        hasPendingCleanupJournal: Boolean
    ): Boolean = !busy && !cleanupJournalCorrupt && !hasPendingCleanupJournal

}

/**
 * Review-only packages are informational and must not hold up the separate
 * Clean Your TV module installation. Only approved automatic cleanup work
 * (or a pending cache-trim confirmation) is a prerequisite in the one-button flow.
 */
internal object CombinedMaintenanceLauncherPolicy {
    internal fun requiresCleanupBeforeLauncherInstall(
        disableSupported: Boolean,
        approvedPackageCount: Int,
        pendingCacheTrim: Boolean
    ): Boolean = (disableSupported && approvedPackageCount > 0) || pendingCacheTrim
}
