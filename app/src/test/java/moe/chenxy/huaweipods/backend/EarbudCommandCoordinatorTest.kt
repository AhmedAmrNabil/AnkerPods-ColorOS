package moe.chenxy.huaweipods.backend

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EarbudCommandCoordinatorTest {

    private var coordinatorToShutdown: EarbudCommandCoordinator? = null

    @After
    fun tearDown() {
        coordinatorToShutdown?.shutdown()
        coordinatorToShutdown = null
    }

    @Test
    fun `concurrent writes execute sequentially without overlapping and pace between writes`() {
        val fakeTime = AtomicLong(1_000L)
        val coordinator = EarbudCommandCoordinator(
            clockMs = { fakeTime.get() },
            sleepMs = { ms -> fakeTime.addAndGet(ms) },
            writeSpacingMs = 45L,
            defaultWriteHoldoffMs = 350L,
        ).also { coordinatorToShutdown = it }

        val gen = coordinator.beginSession()
        val concurrentWorkers = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val executedOrder = mutableListOf<Int>()
        val executionTimes = mutableListOf<Long>()

        for (i in 1..4) {
            coordinator.submitWrite(
                sessionGeneration = gen,
                coalesceKey = "button:slot_$i",
                action = {
                    val active = concurrentWorkers.incrementAndGet()
                    maxConcurrent.updateAndGet { prev -> maxOf(prev, active) }
                    synchronized(executedOrder) {
                        executedOrder.add(i)
                        executionTimes.add(fakeTime.get())
                    }
                    concurrentWorkers.decrementAndGet()
                    true
                },
            )
        }

        assertTrue(coordinator.drainForTests())
        assertEquals(1, maxConcurrent.get())
        assertEquals(listOf(1, 2, 3, 4), executedOrder)
        assertEquals(listOf(1_000L, 1_045L, 1_090L, 1_135L), executionTimes)
    }

    @Test
    fun `coalesced writes supersede queued updates of same key while preserving distinct keys`() {
        val fakeTime = AtomicLong(500L)
        val coordinator = EarbudCommandCoordinator(
            clockMs = { fakeTime.get() },
            sleepMs = { ms -> fakeTime.addAndGet(ms) },
            writeSpacingMs = 40L,
        ).also { coordinatorToShutdown = it }

        val gen = coordinator.beginSession()
        val gate = CountDownLatch(1)
        val enteredFirst = CountDownLatch(1)
        val writtenValues = mutableListOf<String>()

        coordinator.submitWrite(
            sessionGeneration = gen,
            coalesceKey = "anc_level",
            action = {
                enteredFirst.countDown()
                gate.await(2, TimeUnit.SECONDS)
                synchronized(writtenValues) { writtenValues.add("anc:1") }
                true
            },
        )
        assertTrue(enteredFirst.await(2, TimeUnit.SECONDS))

        // While anc:1 is running, queue anc:2 -> anc:3 -> anc:4 (only anc:4 should survive) and surround:true.
        coordinator.submitWrite(gen, coalesceKey = "anc_level", action = {
            synchronized(writtenValues) { writtenValues.add("anc:2") }
            true
        })
        coordinator.submitWrite(gen, coalesceKey = "anc_level", action = {
            synchronized(writtenValues) { writtenValues.add("anc:3") }
            true
        })
        coordinator.submitWrite(gen, coalesceKey = "surround", action = {
            synchronized(writtenValues) { writtenValues.add("surround:true") }
            true
        })
        coordinator.submitWrite(gen, coalesceKey = "anc_level", action = {
            synchronized(writtenValues) { writtenValues.add("anc:4") }
            true
        })

        gate.countDown()
        assertTrue(coordinator.drainForTests())
        assertEquals(listOf("anc:1", "surround:true", "anc:4"), writtenValues)
        assertEquals(2, coordinator.snapshotStats().supersededWrites)
    }

    @Test
    fun `queries deduplicate in-flight requests and coalesce forced refetch`() {
        val fakeTime = AtomicLong(2_000L)
        val coordinator = EarbudCommandCoordinator(
            clockMs = { fakeTime.get() },
            sleepMs = { ms -> fakeTime.addAndGet(ms) },
        ).also { coordinatorToShutdown = it }

        val gen = coordinator.beginSession()
        val queryCount = AtomicInteger(0)
        val refetchTriggered = AtomicInteger(0)

        val first = coordinator.submitQuery(
            sessionGeneration = gen,
            queryKey = EarbudQueryKey.FULL_STATE,
            minIntervalMs = 1_000L,
            force = false,
            onRefetchRequested = { refetchTriggered.incrementAndGet() },
            action = { queryCount.incrementAndGet() },
        )
        assertEquals(QueryAcquireStatus.ACQUIRED, first)
        assertTrue(coordinator.drainForTests())
        assertEquals(1, queryCount.get())

        // Concurrent duplicate while FULL_STATE is still in-flight (not yet completed via markQueryCompleted).
        val second = coordinator.submitQuery(
            sessionGeneration = gen,
            queryKey = EarbudQueryKey.FULL_STATE,
            minIntervalMs = 1_000L,
            force = false,
            action = { queryCount.incrementAndGet() },
        )
        assertEquals(QueryAcquireStatus.DEDUPLICATED, second)

        // Forced caller while in-flight triggers one refetch callback on completion rather than colliding now.
        val forced = coordinator.submitQuery(
            sessionGeneration = gen,
            queryKey = EarbudQueryKey.FULL_STATE,
            minIntervalMs = 1_000L,
            force = true,
            action = { queryCount.incrementAndGet() },
        )
        assertEquals(QueryAcquireStatus.DEDUPLICATED, forced)
        assertEquals(1, queryCount.get())
        assertEquals(0, refetchTriggered.get())

        coordinator.markQueryCompleted(gen, EarbudQueryKey.FULL_STATE)
        assertEquals(1, refetchTriggered.get())
    }

    @Test
    fun `non-forced reads respect write holdoff and per-key throttle until cleared`() {
        val fakeTime = AtomicLong(10_000L)
        val coordinator = EarbudCommandCoordinator(
            clockMs = { fakeTime.get() },
            sleepMs = { ms -> fakeTime.addAndGet(ms) },
            defaultWriteHoldoffMs = 500L,
        ).also { coordinatorToShutdown = it }

        val gen = coordinator.beginSession()
        coordinator.submitWrite(gen, coalesceKey = "surround", holdoffMs = 500L, action = { true })
        assertTrue(coordinator.drainForTests())

        // Inside 500ms holdoff window, non-forced read is throttled.
        fakeTime.addAndGet(150L)
        assertEquals(
            QueryAcquireStatus.THROTTLED,
            coordinator.tryAcquireQuery(gen, EarbudQueryKey.FULL_STATE, minIntervalMs = 250L, force = false),
        )

        // Clearing holdoff on ACK allows immediate read if minInterval isn't blocking, or advancing past holdoff works.
        coordinator.clearWriteHoldoff(gen)
        assertEquals(
            QueryAcquireStatus.ACQUIRED,
            coordinator.tryAcquireQuery(gen, EarbudQueryKey.ANC, minIntervalMs = 1_000L, force = false),
        )
        coordinator.markQueryCompleted(gen, EarbudQueryKey.ANC)

        // Second non-forced ANC read within 1000ms is throttled, whereas BATTERY (different key) succeeds.
        fakeTime.addAndGet(400L)
        assertEquals(
            QueryAcquireStatus.THROTTLED,
            coordinator.tryAcquireQuery(gen, EarbudQueryKey.ANC, minIntervalMs = 1_000L, force = false),
        )
        assertEquals(
            QueryAcquireStatus.ACQUIRED,
            coordinator.tryAcquireQuery(gen, EarbudQueryKey.BATTERY, minIntervalMs = 10_000L, force = false),
        )

        // Advancing past 1000ms allows ANC again.
        fakeTime.addAndGet(700L)
        assertEquals(
            QueryAcquireStatus.ACQUIRED,
            coordinator.tryAcquireQuery(gen, EarbudQueryKey.ANC, minIntervalMs = 1_000L, force = false),
        )
    }

    @Test
    fun `ending session rejects queued stale writes and resets query state`() {
        val coordinator = EarbudCommandCoordinator().also { coordinatorToShutdown = it }
        val gen1 = coordinator.beginSession()
        val staleCompleted = AtomicInteger(0)
        val executed = AtomicInteger(0)
        val blockGate = CountDownLatch(1)
        val workerBusy = CountDownLatch(1)

        coordinator.submitWrite(gen1, action = {
            workerBusy.countDown()
            blockGate.await(2, TimeUnit.SECONDS)
            true
        })
        assertTrue(workerBusy.await(2, TimeUnit.SECONDS))

        coordinator.submitWrite(
            sessionGeneration = gen1,
            coalesceKey = "anc",
            onComplete = { ok -> if (ok) staleCompleted.incrementAndGet() },
            action = {
                executed.incrementAndGet()
                true
            },
        )
        val gen2 = coordinator.beginSession()
        blockGate.countDown()
        assertTrue(coordinator.drainForTests())

        assertEquals(0, executed.get())
        assertEquals(0, staleCompleted.get())
        assertEquals(
            QueryAcquireStatus.STALE_SESSION,
            coordinator.tryAcquireQuery(gen1, EarbudQueryKey.BATTERY, minIntervalMs = 10_000L),
        )
        assertEquals(
            QueryAcquireStatus.ACQUIRED,
            coordinator.tryAcquireQuery(gen2, EarbudQueryKey.BATTERY, minIntervalMs = 10_000L),
        )
        assertFalse(gen1 == gen2)
    }
}
