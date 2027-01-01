package com.helltar.varta

import com.helltar.varta.docker.Service
import com.helltar.varta.docker.ServiceState
import kotlin.time.Clock
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource

/** How long a service has to be seen stopped before it is believed. */
internal val STOP_GRACE = 10.seconds

/**
 * Tells a service that stopped from one caught in the middle of being replaced.
 *
 * `docker restart` and `docker compose up` take a container through "exited" on its way back, and a
 * single reading that lands there would announce a failure and then a recovery where nothing broke.
 * So a stop has to last [STOP_GRACE] first. The same goes for a container the daemon gave no answer
 * about, which may only have been busy.
 *
 * A container that was never started gets longer. Compose creates the whole stack at once and starts
 * each service when its dependencies are ready, so until it is older than [patience] it is waiting
 * for its turn, not broken.
 */
internal class StopConfirmation(
    private val patience: Duration,
    private val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    private val clock: Clock = Clock.System
) {

    // by container and by state: what was seen of the one replaced says nothing about the new one
    private data class Down(val key: String, val id: String, val state: ServiceState)

    private val downSince = mutableMapOf<Down, ComparableTimeMark>()

    /** Returns [services] with every stop that is too fresh to believe marked as not confirmed. */
    fun apply(services: List<Service>): List<Service> {
        val down = services.filter { it.state == ServiceState.STOPPED || it.state == ServiceState.UNREADABLE }

        downSince.keys.retainAll(down.mapTo(mutableSetOf()) { it.down() })
        down.forEach { downSince.getOrPut(it.down()) { timeSource.markNow() } }

        return services.map { service ->
            val since = downSince[service.down()] ?: return@map service
            service.copy(confirmed = since.elapsedNow() >= STOP_GRACE && !service.isAwaitingStart())
        }
    }

    private fun Service.down() = Down(key, id, state)

    private fun Service.isAwaitingStart(): Boolean {
        val createdAt = Instant.fromEpochSeconds(awaitingStartSince ?: return false)
        return clock.now() - createdAt < patience
    }
}
