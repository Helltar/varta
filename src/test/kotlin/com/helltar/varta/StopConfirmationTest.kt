package com.helltar.varta

import com.helltar.varta.docker.Service
import com.helltar.varta.docker.ServiceState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource

class StopConfirmationTest {

    private val time = TestTimeSource()
    private val started = time.markNow()
    private val epoch = Instant.fromEpochSeconds(1_000_000)

    private val stops =
        StopConfirmation(
            patience = 5.minutes,
            timeSource = time,
            clock = object : Clock {
                override fun now() = epoch + started.elapsedNow()
            }
        )

    private fun settled(service: Service) = stops.apply(listOf(service)).single().settled

    @Test
    fun `a stop is believed only once it has lasted`() {
        assertEquals(false, settled(service(ServiceState.STOPPED)))
        time += 9.seconds
        assertEquals(false, settled(service(ServiceState.STOPPED)))
        time += 1.seconds
        assertEquals(true, settled(service(ServiceState.STOPPED)))
    }

    @Test
    fun `a container that came back in between starts over`() {
        settled(service(ServiceState.STOPPED))
        time += 9.seconds
        assertEquals(true, settled(service(ServiceState.HEALTHY)))
        time += 9.seconds
        assertEquals(false, settled(service(ServiceState.STOPPED)))
    }

    @Test
    fun `a container that replaced a stopped one is timed from its own stop`() {
        settled(service(ServiceState.STOPPED, id = "old"))
        time += 10.seconds
        assertEquals(false, settled(service(ServiceState.STOPPED, id = "new")))
    }

    @Test
    fun `a container waiting for its dependencies is given the patience of a booting stack`() {
        val waiting = service(ServiceState.STOPPED, createdAt = epoch.epochSeconds)

        settled(waiting)
        time += 4.minutes
        assertEquals(false, settled(waiting))
        time += 1.minutes
        assertEquals(true, settled(waiting))
    }

    @Test
    fun `a container created long ago is not waiting for anything`() {
        val forgotten = service(ServiceState.STOPPED, createdAt = epoch.epochSeconds - 86_400)

        settled(forgotten)
        time += 10.seconds
        assertEquals(true, settled(forgotten))
    }

    private fun service(state: ServiceState, createdAt: Long? = null, id: String = "old") =
        Service("netcup", "bot", state, "whatever", awaitingStartSince = createdAt, id = id)
}
