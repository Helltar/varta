package com.helltar.varta

import com.helltar.varta.docker.Service
import com.helltar.varta.docker.ServiceState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class RestartTrackerTest {

    private val time = TestTimeSource()
    private val tracker = RestartTracker(patience = 5.minutes, timeSource = time)

    // one reading of a single service, after letting some time pass
    private fun read(
        restartCount: Int?,
        state: ServiceState = ServiceState.RESTARTING,
        after: Duration = Duration.ZERO,
        id: String = "old"
    ): Service {
        time += after
        return tracker.apply(listOf(service(state, restartCount, id = id))).single()
    }

    @Test
    fun `a count that was already high when first seen is not a loop`() {
        assertEquals(ServiceState.HEALTHY, read(57, ServiceState.HEALTHY).state)
        assertEquals(ServiceState.HEALTHY, read(57, ServiceState.HEALTHY, after = 10.minutes).state)
    }

    @Test
    fun `an ordinary restart is not a loop however long ago it was`() {
        read(0, ServiceState.HEALTHY)

        assertEquals(ServiceState.RESTARTING, read(1, after = 15.seconds).state)
        assertEquals(ServiceState.HEALTHY, read(1, ServiceState.HEALTHY, after = 4.minutes).state)
        assertEquals(ServiceState.HEALTHY, read(1, ServiceState.HEALTHY, after = 10.minutes).state)
    }

    @Test
    fun `a burst of restarts that stops is not turned into a loop by waiting it out`() {
        read(0)
        read(5, after = 15.seconds)
        read(9, after = 15.seconds)

        // still inside the quiet period that would end the episode, and past the patience: the
        // restarts themselves only spanned seconds
        assertEquals(ServiceState.HEALTHY, read(9, ServiceState.HEALTHY, after = 4.minutes + 50.seconds).state)
        assertEquals(ServiceState.HEALTHY, read(9, ServiceState.HEALTHY, after = 5.minutes).state)
    }

    @Test
    fun `restarts that keep coming past the patience are a crash loop`() {
        read(0)
        read(3, after = 15.seconds)

        assertEquals(ServiceState.RESTARTING, read(8, after = 4.minutes).state)

        val looping = read(10, after = 1.minutes)

        assertEquals(ServiceState.CRASH_LOOPING, looping.state)
        assertEquals("Restarted 10 times in 5m", looping.status)
    }

    @Test
    fun `a loop stays one state whatever the container is passing through underneath`() {
        loop()

        assertEquals(ServiceState.CRASH_LOOPING, read(11, ServiceState.STARTING, after = 15.seconds).state)
        assertEquals(ServiceState.CRASH_LOOPING, read(11, ServiceState.UNMEASURED, after = 15.seconds).state)
        assertEquals(ServiceState.CRASH_LOOPING, read(12, ServiceState.RESTARTING, after = 15.seconds).state)
    }

    @Test
    fun `a loop is over once the service has stayed up for the patience`() {
        loop()

        assertEquals(ServiceState.CRASH_LOOPING, read(10, ServiceState.HEALTHY, after = 4.minutes).state)
        assertEquals(ServiceState.HEALTHY, read(10, ServiceState.HEALTHY, after = 1.minutes).state)

        // and a single restart later on starts from nothing, not from where the loop left off
        assertEquals(ServiceState.RESTARTING, read(11, after = 1.minutes).state)
    }

    @Test
    fun `a loop is not over while the daemon is only backing off before the next restart`() {
        loop()

        assertEquals(ServiceState.CRASH_LOOPING, read(10, ServiceState.RESTARTING, after = 6.minutes).state)

        // the daemon raises the count when the container dies, not when it comes back, so the
        // second it is up again shows the same count as the long wait before it
        assertEquals(ServiceState.CRASH_LOOPING, read(10, ServiceState.UNMEASURED, after = 15.seconds).state)
        assertEquals(ServiceState.CRASH_LOOPING, read(11, ServiceState.RESTARTING, after = 15.seconds).state)
    }

    @Test
    fun `a loop with long waits between restarts is still measured as one`() {
        read(0)
        read(3, after = 15.seconds)

        // no further restart yet, but it has been waiting for one all along
        val looping = read(3, ServiceState.RESTARTING, after = 5.minutes)

        assertEquals(ServiceState.CRASH_LOOPING, looping.state)
    }

    @Test
    fun `a loop that ended in a stopped container is reported as stopped`() {
        loop()

        assertEquals(ServiceState.STOPPED, read(null, ServiceState.STOPPED, after = 15.seconds).state)
    }

    @Test
    fun `a looping container the daemon does not answer for is not called looping`() {
        loop()

        assertEquals(ServiceState.UNREADABLE, read(null, ServiceState.UNREADABLE, after = 15.seconds).state)
    }

    @Test
    fun `a count that went down is a new baseline, not a restart`() {
        read(40, ServiceState.HEALTHY)
        read(0, ServiceState.HEALTHY, after = 15.seconds)

        assertEquals(ServiceState.HEALTHY, read(0, ServiceState.HEALTHY, after = 10.minutes).state)
        assertEquals(ServiceState.RESTARTING, read(1, after = 15.seconds).state)
    }

    @Test
    fun `a service that disappeared is forgotten`() {
        loop()
        tracker.apply(emptyList())

        assertEquals(ServiceState.RESTARTING, read(13).state)
    }

    @Test
    fun `services are followed apart`() {
        loop()

        val services =
            tracker.apply(listOf(service(ServiceState.RESTARTING, 10), service(ServiceState.HEALTHY, 0, name = "other")))

        assertEquals(listOf(ServiceState.CRASH_LOOPING, ServiceState.HEALTHY), services.map { it.state })
    }

    @Test
    fun `a looping container replaced by a working one is not looping any more`() {
        loop()

        assertEquals(ServiceState.HEALTHY, read(0, ServiceState.HEALTHY, after = 15.seconds, id = "new").state)
        // the old container's restarts are not the new one's
        assertEquals(ServiceState.RESTARTING, read(1, after = 15.seconds, id = "new").state)
    }

    @Test
    fun `a looping container started again by hand begins from nothing`() {
        loop()

        assertEquals(ServiceState.HEALTHY, read(0, ServiceState.HEALTHY, after = 15.seconds).state)
        assertEquals(ServiceState.RESTARTING, read(1, after = 15.seconds).state)
    }

    @Test
    fun `restarts on both sides of a gap in the readings are not one loop`() {
        read(0)
        read(3, after = 15.seconds)

        assertEquals(ServiceState.HEALTHY, read(4, ServiceState.HEALTHY, after = 10.minutes).state)
    }

    @Test
    fun `a known loop survives a gap in the readings`() {
        loop()

        assertEquals(ServiceState.CRASH_LOOPING, read(30, ServiceState.UNMEASURED, after = 10.minutes).state)
    }

    private fun loop() {
        read(0)
        read(3, after = 15.seconds)
        read(7, after = 150.seconds)
        read(10, after = 150.seconds)
    }

    private fun service(state: ServiceState, restartCount: Int?, name: String = "vusan", id: String = "old") =
        Service("netcup", name, state, "Restarting (1) 5 seconds ago", restartCount = restartCount, id = id)
}
