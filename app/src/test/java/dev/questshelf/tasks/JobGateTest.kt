package dev.questshelf.tasks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [JobGate]: which comes first, a stop or the job's point of no return, and what a stop does after it. */
class JobGateTest {

    @Test
    fun aStopBetweenTheCommitAndTheAbandonHandleAsksAndroidAsSoonAsTheHandleArrives() {
        val gate = JobGate()
        assertTrue(gate.commit())
        // The stop lands before the installer has handed over its way to ask Android to drop the install.
        assertFalse("a committed job must not be cancelled", gate.stop())
        var asked = 0
        gate.onAbandon { asked++ }
        assertEquals("the stop that came first was not passed on to Android", 1, asked)
    }

    @Test
    fun aStopAfterTheHandleAsksAndroidAtOnce() {
        val gate = JobGate()
        assertTrue(gate.commit())
        var asked = 0
        gate.onAbandon { asked++ }
        assertEquals(0, asked)
        assertFalse(gate.stop())
        assertEquals(1, asked)
    }

    @Test
    fun aStopBeforeTheCommitCancelsAndTheCommitIsRefused() {
        val gate = JobGate()
        assertTrue(gate.stop())
        assertFalse(gate.commit())
    }

    @Test
    fun stopIfNotCommittedLeavesACommittedJobAloneAndStopsAnUncommittedOne() {
        val committed = JobGate().apply { assertTrue(commit()) }
        assertFalse(committed.stopIfNotCommitted())
        assertFalse("it was not asked to stop", committed.isStopRequested)

        val fresh = JobGate()
        assertTrue(fresh.stopIfNotCommitted())
        assertFalse("the job cannot reach its point of no return after it was stopped", fresh.commit())
    }

    @Test
    fun noAbandonIsAskedOnceAndroidAnswered() {
        val gate = JobGate()
        assertTrue(gate.commit())
        var asked = 0
        gate.onAbandon { asked++ }
        gate.answered()
        assertFalse(gate.stop())
        assertEquals(0, asked)
    }
}
