package com.helltar.varta.docker

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

private const val COMPOSE_PROJECT_LABEL = "com.docker.compose.project"
private const val COMPOSE_SERVICE_LABEL = "com.docker.compose.service"
private const val COMPOSE_ONEOFF_LABEL = "com.docker.compose.oneoff"

/**
 * What one container looks like in `GET /containers/json`.
 */
@Serializable
internal data class ContainerSummary(
    @SerialName("Id") val id: String = "",
    @SerialName("Names") val names: List<String> = emptyList(),
    @SerialName("State") val state: String = "",
    @SerialName("Status") val status: String = "",
    @SerialName("Created") val createdAt: Long = 0,
    @SerialName("Labels") val labels: Map<String, String> = emptyMap()
)

@Serializable
internal data class ContainerHealth(@SerialName("Status") val status: String = "")

/**
 * What `GET /containers/{id}/json` adds to the list: the health the list cannot be trusted to carry,
 * and how many times the restart policy has brought the container back.
 */
@Serializable
internal data class ContainerDetails(
    @SerialName("State") val state: ContainerRuntimeState = ContainerRuntimeState(),
    @SerialName("RestartCount") val restartCount: Int = 0
)

@Serializable
internal data class ContainerRuntimeState(
    @SerialName("Status") val status: String = "",
    @SerialName("Health") val health: ContainerHealth? = null
)

/**
 * The states a service can be reported in.
 *
 * Declaration order is the order the roll call is printed in — confirmed first, unverified next, then
 * everything that needs looking at. Reordering these constants changes the report.
 */
internal enum class ServiceState(val glyph: String) {

    HEALTHY("✅"),

    // running with no healthcheck declared: honest about being unmeasured rather than counted as fine
    UNMEASURED("⚪"),

    UNHEALTHY("❌"),

    // never read off a single container: it is what `RestartTracker` makes of a service that keeps
    // coming back, which one reading cannot tell from an ordinary restart
    CRASH_LOOPING("💥"),

    STOPPED("⛔"),

    // the daemon lists it as running and then fails to answer for it: nothing is known, which is
    // neither fine nor a failing healthcheck
    UNREADABLE("❓"),

    STARTING("🕓"),
    RESTARTING("🔄");

    /** Whether this state is one the stack can be expected to stay in, rather than pass through. */
    val settled get() = this != STARTING && this != RESTARTING

    val wrong get() = this == UNHEALTHY || this == CRASH_LOOPING || this == STOPPED || this == UNREADABLE
}

internal data class Service(
    val project: String?,
    val name: String,
    val state: ServiceState,
    val status: String,
    val containerName: String = name,

    // restarts the daemon's restart policy has performed, or null for a container that was not inspected
    val restartCount: Int? = null,

    // tells a recreated container from the one it replaced: the name stays, the id does not
    val id: String = "",

    // when a container that has never been started was created, in epoch seconds. null for any other
    val awaitingStartSince: Long? = null,

    // what to call it where no project heading stands above it
    val label: String = name,

    // false while a stop is too fresh to tell from a container being replaced
    val confirmed: Boolean = true
) {

    /** Whether this reading is one to act on: a state to stay in, and not a stop that may be over in a second. */
    val settled get() = state.settled && confirmed
}

/**
 * Whether this container came from `docker compose run` rather than the stack itself.
 *
 * Those are meant to end, and they linger in the container list once they have, so counting them
 * would leave the report permanently complaining about work that finished as intended.
 */
internal fun ContainerSummary.isOneOff() = labels[COMPOSE_ONEOFF_LABEL].equals("True", ignoreCase = true)

internal fun ContainerSummary.toService(details: ContainerDetails? = null): Service {
    val containerName = names.firstOrNull()?.removePrefix("/").orEmpty()

    return Service(
        project = labels[COMPOSE_PROJECT_LABEL]?.takeIf { it.isNotBlank() },
        name = labels[COMPOSE_SERVICE_LABEL]?.takeIf { it.isNotBlank() } ?: containerName,
        state = resolveState(details?.state),
        status = describe(details?.state),
        containerName = containerName,
        restartCount = details?.restartCount,
        id = id,
        awaitingStartSince = createdAt.takeIf { state.equals("created", ignoreCase = true) }
    )
}

// the list's wording is the readable one, but it is the older of the two readings: where the inspect
// contradicts it, "stopped" would be explained with "Up 2 hours"
private fun ContainerSummary.describe(inspected: ContainerRuntimeState?): String {
    val lifecycle = inspected?.status?.takeIf { it.isNotBlank() } ?: return status
    val health = inspected.health?.status.orEmpty()

    return when {
        !lifecycle.equals(state, ignoreCase = true) -> lifecycle.replaceFirstChar { it.uppercase() }
        health.equals("unhealthy", ignoreCase = true) && "(unhealthy)" !in status -> "Running (unhealthy)"
        health.equals("healthy", ignoreCase = true) && "(healthy)" !in status -> "Running (healthy)"
        else -> status
    }
}

/** A container the daemon would not describe. Its health is unknown, so it must not pass for a measured one. */
internal fun ContainerSummary.toUnreadableService() =
    toService().copy(state = ServiceState.UNREADABLE, status = "Docker did not answer for this container")

internal fun List<Service>.withDistinctDisplayNames(): List<Service> {
    val counts = groupingBy { it.project to it.name }.eachCount()
    val projects = groupBy({ it.name }, { it.project }).mapValues { (_, projects) -> projects.distinct().size }

    return map { service ->
        val name =
            if (counts.getValue(service.project to service.name) == 1) service.name
            else "${service.name} (${service.containerName})"

        // a change message has no project heading, so the same service in two stacks needs one of its own
        val label =
            if (service.project == null || projects.getValue(service.name) == 1) name
            else "${service.project}/$name"

        service.copy(name = name, label = label)
    }
}

private fun ContainerSummary.resolveState(inspected: ContainerRuntimeState?): ServiceState {
    // the list and the inspect are two readings a moment apart, and a crash-looping container can
    // die in between. pairing the list's "running" with the "unhealthy" the daemon stamps on a
    // dead container would report a failing healthcheck that never ran, so once a container has
    // been inspected its lifecycle state comes from the same snapshot as its health.
    val lifecycle = inspected?.status?.takeIf { it.isNotBlank() } ?: state
    val health = inspected?.health

    return when {
        lifecycle.equals("restarting", ignoreCase = true) -> ServiceState.RESTARTING
        !lifecycle.equals("running", ignoreCase = true) -> ServiceState.STOPPED

        // absent for a container without a healthcheck, and "none" or an empty status is what podman
        // may report instead
        health == null || health.status.isBlank() || health.status.equals("none", ignoreCase = true) ->
            ServiceState.UNMEASURED

        health.status.equals("healthy", ignoreCase = true) -> ServiceState.HEALTHY
        health.status.equals("unhealthy", ignoreCase = true) -> ServiceState.UNHEALTHY
        else -> ServiceState.STARTING
    }
}
