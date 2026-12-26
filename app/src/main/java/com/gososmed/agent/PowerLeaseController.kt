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
    }

    private val lock = Any()
    private var activeOperations: Int = 0
    private var serverModePinned: Boolean = false
    private var leaseExpiresAtMs: Long = 0L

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

    fun reset() = synchronized(lock) {
        activeOperations = 0
        serverModePinned = false
        leaseExpiresAtMs = 0L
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
        activeOperations > 0 || nowMs < leaseExpiresAtMs
    }

    fun isActive(nowMs: Long = System.currentTimeMillis()): Boolean = synchronized(lock) {
        shouldHoldCpuLock(nowMs) || shouldHoldWifiLock(nowMs)
    }
}
