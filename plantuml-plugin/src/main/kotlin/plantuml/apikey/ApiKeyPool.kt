package plantuml.apikey

import plantuml.PlantumlMessages

/**
 * Manages a pool of API keys with rotation support.
 *
 * @param entries List of API key entries in the pool
 * @param rotationStrategy Strategy for rotating keys (default: ROUND_ROBIN)
 * @param fallbackEnabled Enable fallback to next key on failure
 * @param autoResetEnabled Enable automatic reset when quota exceeded (default: true)
 * @param auditEnabled Enable audit logging (default: true)
 */
public class ApiKeyPool(
    private val entries: List<ApiKeyEntry>,
    private val rotationStrategy: RotationStrategy = RotationStrategy.ROUND_ROBIN,
    private val fallbackEnabled: Boolean = true,
    autoResetEnabled: Boolean = true,
    auditEnabled: Boolean = true,
    freemiumRatio: Double = 0.0,
) {
    private var currentIndex = 0
    private val tracker: QuotaTracker = QuotaTracker()
    private val resetManager: QuotaResetManager = QuotaResetManager(tracker, autoResetEnabled)
    private val auditLogger: QuotaAuditLogger = QuotaAuditLogger(auditEnabled)
    private val weightCalculator: FreemiumWeightCalculator = FreemiumWeightCalculator(freemiumRatio, tracker)
    private val tieredStrategy: TieredRotationStrategy = TieredRotationStrategy(weightCalculator)

    init {
        entries.forEach { entry ->
            tracker.getUsage(entry.id)
        }
    }

    /**
     * Get the next API key entry based on rotation strategy.
     *
     * @return The next API key entry to use
     * @throws IllegalStateException if pool is empty
     */
    public fun getNextKey(): ApiKeyEntry {
        if (entries.isEmpty()) {
            throw IllegalStateException(PlantumlMessages.get("apikey.pool_empty"))
        }

        val selectedEntry =
            when (rotationStrategy) {
                RotationStrategy.ROUND_ROBIN -> getNextRoundRobin()
                RotationStrategy.LEAST_USED -> getNextLeastUsed()
                RotationStrategy.WEIGHTED, RotationStrategy.SMART -> getNextRoundRobin()
                RotationStrategy.TIERED -> getNextTiered()
            }

        tracker.trackUsage(selectedEntry.id)
        val usageCount = tracker.getUsage(selectedEntry.id)
        auditLogger.logUsage(selectedEntry, usageCount)

        if (tracker.isQuotaExceeded(selectedEntry)) {
            auditLogger.logQuotaExceeded(selectedEntry, usageCount)
            if (resetManager.checkAndReset(selectedEntry)) {
                auditLogger.logReset(selectedEntry.id, resetManager.getResetCount(selectedEntry.id), false)
            }
        }

        return selectedEntry
    }

    /**
     * Get next key using round-robin strategy.
     *
     * Saturated keys (quota threshold exceeded) are skipped. If all keys are
     * saturated, the round-robin continues with the original entry to guarantee
     * a key is always returned.
     */
    private fun getNextRoundRobin(): ApiKeyEntry {
        val startIndex = currentIndex
        var attempts = 0
        while (attempts < entries.size) {
            val candidate = entries[currentIndex % entries.size]
            if (!tracker.isQuotaExceeded(candidate)) {
                currentIndex = (currentIndex + 1) % entries.size
                return candidate
            }
            currentIndex = (currentIndex + 1) % entries.size
            attempts++
        }
        val fallback = entries[startIndex % entries.size]
        currentIndex = (startIndex + 1) % entries.size
        return fallback
    }

    /**
     * Get next key using least-used strategy.
     */
    private fun getNextLeastUsed(): ApiKeyEntry =
        entries.minByOrNull { entry ->
            tracker.getUsage(entry.id)
        } ?: entries.first()

    /**
     * Get next key using tiered strategy (Enterprise > Pro > Free, intra-tier by weight).
     *
     * When [fallbackEnabled] is true (default), entries whose quota is exceeded are
     * excluded so the strategy descends to lower tiers. When all entries are saturated,
     * the full list is used so a key is always returned.
     *
     * When [fallbackEnabled] is false, saturated entries are kept as candidates so the
     * strategy never descends to a lower tier (Enterprise/Pro are reused even when
     * saturated, FREE is never reached).
     */
    private fun getNextTiered(): ApiKeyEntry {
        val candidates =
            if (fallbackEnabled) {
                val available = entries.filterNot { tracker.isQuotaExceeded(it) }
                if (available.isEmpty()) entries else available
            } else {
                entries
            }
        return tieredStrategy.select(candidates)
    }

    /**
     * Check if a key has exceeded its quota threshold.
     *
     * @param entry The API key entry to check
     * @return true if quota threshold is exceeded
     */
    public fun isQuotaExceeded(entry: ApiKeyEntry): Boolean = tracker.isQuotaExceeded(entry)

    /**
     * Get all keys in the pool.
     */
    public fun getAllKeys(): List<ApiKeyEntry> = entries

    /**
     * Get the number of keys in the pool.
     */
    public fun size(): Int = entries.size

    /**
     * Check if fallback is enabled.
     */
    public fun isFallbackEnabled(): Boolean = fallbackEnabled

    /**
     * Reset usage counts for all keys.
     */
    public fun resetUsageCounts() {
        tracker.resetAll()
    }

    /**
     * Get usage count for a specific key.
     */
    public fun getUsageCount(entryId: String): Long = tracker.getUsage(entryId)

    /**
     * Get the quota tracker instance.
     */
    public fun getTracker(): QuotaTracker = tracker

    /**
     * Get the reset manager instance.
     */
    public fun getResetManager(): QuotaResetManager = resetManager

    /**
     * Get the audit logger instance.
     */
    public fun getAuditLogger(): QuotaAuditLogger = auditLogger

    /**
     * Get usage percentage for a specific key.
     */
    public fun getUsagePercentage(entry: ApiKeyEntry): Double = tracker.getUsagePercentage(entry)

    /**
     * Perform manual reset for a specific key.
     */
    public fun manualReset(entryId: String) {
        resetManager.manualReset(entryId)
        auditLogger.logReset(entryId, resetManager.getResetCount(entryId), true)
    }

    /**
     * Check whether every entry in the pool has exceeded its quota threshold.
     *
     * Used by cross-provider fallback (EPIC 13 S162) to decide whether to
     * skip this pool and try the next provider in the fallback chain.
     *
     * @return true when all entries are saturated, false otherwise
     */
    public fun isPoolSaturated(): Boolean {
        if (entries.isEmpty()) return true
        return entries.all { tracker.isQuotaExceeded(it) }
    }

    /**
     * Get audit logs.
     */
    public fun getAuditLogs(): List<AuditLogEntry> = auditLogger.getLogs()
}
