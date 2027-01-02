package com.pixelcast.app

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test

class OperationGateTest {
    @Test fun pendingAndActiveHandoffNeverAllowsLease() {
        val gate = OperationGate()
        val ui = requireNotNull(gate.begin(true))
        assertNull(gate.reserve())
        assertTrue(gate.manualIdle())
        val pending = requireNotNull(gate.begin(false))
        ui.close()
        assertFalse(gate.manualIdle())
        assertNull(gate.reserve())
        val service = requireNotNull(gate.begin(false))
        pending.close()
        assertNull(gate.reserve())
        val worker = requireNotNull(gate.begin(false))
        service.close()
        assertNull(gate.reserve())
        worker.close()
        val lease = requireNotNull(gate.reserve())
        assertTrue(lease.valid())
        assertNull(gate.begin(false))
        assertNull(gate.begin(true))
        assertNull(gate.reserve())
        lease.close()
        assertFalse(lease.valid())
        assertTrue(gate.idle())
    }

    @Test fun oldCloseCannotInvalidateNewReservation() {
        val gate = OperationGate()
        val first = requireNotNull(gate.reserve())
        first.close()
        val second = requireNotNull(gate.reserve())
        first.close()
        assertTrue(second.valid())
        assertNull(gate.begin(false))
        second.close()
        val ticket = requireNotNull(gate.begin(false))
        ticket.close()
        ticket.close()
        assertTrue(gate.idle())
    }

    @Test fun concurrentStartAndInstallerHaveExactlyOneWinner() {
        repeat(100) {
            val gate = OperationGate()
            val begin = CountDownLatch(1)
            val ticket = AtomicReference<OperationGate.Ticket?>()
            val lease = AtomicReference<OperationGate.Lease?>()
            val worker = Thread { begin.await(); ticket.set(gate.begin(false)) }
            val updater = Thread { begin.await(); lease.set(gate.reserve()) }
            worker.start(); updater.start(); begin.countDown()
            worker.join(); updater.join()
            assertTrue((ticket.get() != null) xor (lease.get() != null))
            lease.get()?.let { assertTrue(it.valid()); it.close() }
            ticket.get()?.close()
            assertTrue(gate.idle())
        }
    }
}
