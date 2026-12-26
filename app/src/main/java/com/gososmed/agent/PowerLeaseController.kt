package com.gososmed.agent

/**
 * Coordinates on-demand CPU and Wi-Fi power lock leases so the device can enter
 * deep sleep when idle while remaining responsive during active commands or streaming.
 */
class PowerLeaseController(
    private val idleGraceMs: Long = DEFAULT_IDLE_GRACE_MS
) {
    companion object {
        const val DEFAULT_IDLE_GRACE_MS = 30_000L
        const val DEFAULT_AUTOMATION_LEASE_TTL_MS = 180_000L
        const val MIN_AUTOMATION_LEASE_TTL_MS = 10_000L
        const val MAX_AUTOMATION_LEASE_TTL_MS = 600_000L
    }

    private val lock = Any()
    private var activeOperations: Int = 0
    private var serverModePinned: Boolean = false
    private var leaseExpiresAtMs: Long = 0L
    private var automationLeaseExpiresAtMs: Long = 0L

    fun beginOperation(nowMs: Long = System.currentTimeMillis()) = synchronized(lock) {
        activeOperations++
        leaseExpiresAtMs = maxOf(leaseExpiresAtMs, nowMs + idleGraceMs)
    }

    fun endOperation(nowMs: Long = System.currentTimeMillis()) = synchronized(lock) {
        activeOperations = (activeOperations - 1).coerceAtLeast(0)
        leaseExpiresAtMs = maxOf(leaseExpiresAtMs, nowMs + idleGraceMs)
    }

    fun bumpActivity(nowMs: Long = System.currentTimeMillis()) = synchronized(lock) {
        leaseExpiresAtMs = maxOf(leaseExpiresAtMs, nowMs + idleGraceMs)
    }

    fun setServerModePinned(pinned: Boolean) = synchronized(lock) {
        serverModePinned = pinned
    }

    fun acquireAutomationLease(
        ttlMs: Long = DEFAULT_AUTOMATION_LEASE_TTL_MS,
        nowMs: Long = System.currentTimeMillis()
    ): Long = synchronized(lock) {
        val clamped = ttlMs.coerceIn(MIN_AUTOMATION_LEASE_TTL_MS, MAX_AUTOMATION_LEASE_TTL_MS)
        automationLeaseExpiresAtMs = nowMs + clamped
        automationLeaseExpiresAtMs
    }

    fun renewAutomationLease(
        ttlMs: Long = DEFAULT_AUTOMATION_LEASE_TTL_MS,
        nowMs: Long = System.currentTimeMillis()
    ): Long = acquireAutomationLease(ttlMs, nowMs)

    fun releaseAutomationLease() = synchronized(lock) {
        automationLeaseExpiresAtMs = 0L
    }

    fun automationLeaseExpiresAtMs(): Long = synchronized(lock) {
        automationLeaseExpiresAtMs
    }

    fun automationLeaseRemainingMs(nowMs: Long = System.currentTimeMillis()): Long = synchronized(lock) {
        (automationLeaseExpiresAtMs - nowMs).coerceAtLeast(0L)
    }

    fun reset() = synchronized(lock) {
        activeOperations = 0
        serverModePinned = false
        leaseExpiresAtMs = 0L
        automationLeaseExpiresAtMs = 0L
    }

    fun shouldHoldCpuLock(nowMs: Long = System.currentTimeMillis()): Boolean = synchronized(lock) {
        serverModePinned || activeOperations > 0 || nowMs < leaseExpiresAtMs
    }

    fun shouldHoldWifiLock(nowMs: Long = System.currentTimeMillis()): Boolean = synchronized(lock) {
        // Never hold high-power Wi-Fi RF locks while idle, even in Server Mode.
        activeOperations > 0 || nowMs < leaseExpiresAtMs
    }

    fun nextExpiryDelayMs(nowMs: Long = System.currentTimeMillis()): Long = synchronized(lock) {
        when {
            activeOperations > 0 -> -1L
            nowMs < leaseExpiresAtMs -> (leaseExpiresAtMs - nowMs).coerceAtLeast(1L)
            else -> 0L
        }
    }

    fun hasActiveCommandLease(nowMs: Long = System.currentTimeMillis()): Boolean = synchronized(lock) {
        activeOperations > 0 || nowMs < leaseExpiresAtMs || nowMs < automationLeaseExpiresAtMs
    }

    fun isActive(nowMs: Long = System.currentTimeMillis()): Boolean = synchronized(lock) {
        shouldHoldCpuLock(nowMs) || shouldHoldWifiLock(nowMs)
    }
}
