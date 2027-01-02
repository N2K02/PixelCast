package com.pixelcast.app

/** Process-local exclusive reservation for an updater commit. No session is stopped to obtain it. */
internal class OperationGate {
    private var ui = 0
    private var work = 0
    private var reserved: Lease? = null

    @Synchronized fun begin(isUi: Boolean): Ticket? {
        if (reserved != null) return null
        if (isUi) ui++ else work++
        return Ticket(this, isUi)
    }

    @Synchronized fun idle() = ui == 0 && work == 0 && reserved == null
    @Synchronized fun manualIdle() = work == 0 && reserved == null

    @Synchronized fun reserve(): Lease? {
        if (!idle()) return null
        return Lease(this).also { reserved = it }
    }

    @Synchronized private fun finish(isUi: Boolean) {
        if (isUi) { check(ui > 0); ui-- } else { check(work > 0); work-- }
    }
    @Synchronized private fun valid(lease: Lease) = reserved === lease && ui == 0 && work == 0
    @Synchronized private fun release(lease: Lease) { if (reserved === lease) reserved = null }

    internal class Ticket(private val gate: OperationGate, private val isUi: Boolean) : AutoCloseable {
        private val closed = java.util.concurrent.atomic.AtomicBoolean()
        override fun close() { if (closed.compareAndSet(false, true)) gate.finish(isUi) }
    }

    internal class Lease(private val gate: OperationGate) : AutoCloseable {
        fun valid() = gate.valid(this)
        override fun close() = gate.release(this)
    }
}
