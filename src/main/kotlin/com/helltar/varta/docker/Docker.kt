package com.helltar.varta.docker

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.nio.file.Path

private val log = KotlinLogging.logger {}

private val MIN_SUPPORTED_API_VERSION = DockerApiVersion(1, 24)
private val MAX_SUPPORTED_API_VERSION = DockerApiVersion(1, 55)

@Serializable
internal data class DockerInfo(
    @SerialName("Name") val name: String = ""
)

@Serializable
internal data class DockerVersionInfo(
    @SerialName("ApiVersion") val apiVersion: String = "",
    @SerialName("MinAPIVersion") val minApiVersion: String = "1.24"
)

internal data class DockerApiVersion(val major: Int, val minor: Int) : Comparable<DockerApiVersion> {

    init {
        require(major >= 0 && minor >= 0) { "docker api version components must not be negative" }
    }

    override fun compareTo(other: DockerApiVersion) =
        compareValuesBy(this, other, DockerApiVersion::major, DockerApiVersion::minor)

    override fun toString() = "$major.$minor"

    companion object {
        fun parse(value: String): DockerApiVersion {
            val parts = value.removePrefix("v").split('.')
            val major = parts.getOrNull(0)?.toIntOrNull()
            val minor = parts.getOrNull(1)?.toIntOrNull()

            require(major != null && minor != null) { "invalid docker api version [$value]" }

            return DockerApiVersion(major, minor)
        }
    }
}

internal fun DockerVersionInfo.negotiateApiVersion(): DockerApiVersion {
    val serverMaximum = DockerApiVersion.parse(apiVersion)
    val serverMinimum = DockerApiVersion.parse(minApiVersion)
    val minimum = maxOf(serverMinimum, MIN_SUPPORTED_API_VERSION)
    val maximum = minOf(serverMaximum, MAX_SUPPORTED_API_VERSION)

    require(minimum <= maximum) {
        "docker supports api $serverMinimum..$serverMaximum, varta supports " +
                "$MIN_SUPPORTED_API_VERSION..$MAX_SUPPORTED_API_VERSION"
    }

    return maximum
}

/**
 * Reads the state of every container the daemon socket reveals, filtered down to what this
 * instance was asked to watch.
 */
internal class Docker(socket: Path, private val projects: Set<String>, private val ignored: Set<String>) {

    private companion object {
        // a null where a list, a map or a string belongs is how go writes an empty one
        val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }

        const val NOT_FOUND = 404

        // more than this in one reading is the daemon and not the containers, and at a timeout each the
        // reading would take minutes
        const val MAX_UNREADABLE = 3
    }

    private val api = DockerApi(socket)
    private val apiVersion by lazy {
        json.decodeFromString<DockerVersionInfo>(api.get("/version")).negotiateApiVersion()
    }

    /**
     * The name of the machine the daemon runs on.
     *
     * Deliberately not the container's own hostname: inside a container that is the container id,
     * which says nothing about which host a report came from.
     */
    fun hostname() = json.decodeFromString<DockerInfo>(get("/info")).name.takeIf { it.isNotBlank() }

    fun services(): List<Service> {
        var unreadable = 0

        // one container the daemon is stuck on must not cost the reading of all the others
        fun ContainerSummary.unreadable(cause: Exception): Service {
            if (++unreadable > MAX_UNREADABLE) throw cause

            log.warn(cause) { "Could not inspect container ${names.firstOrNull() ?: id}" }
            return toUnreadableService()
        }

        return json.decodeFromString<List<ContainerSummary>>(get("/containers/json?all=true"))
            .filterNot { it.isOneOff() }
            // decided from the list alone, so nothing is spent inspecting a container nobody asked about
            .filter { it.toService().isWatched() }
            .mapNotNull { container -> container.inspected(onFailure = { container.unreadable(it) }) }
            .withDistinctDisplayNames()
            .sortedWith(compareBy({ it.project.orEmpty() }, { it.name }))
    }

    // a restarting container is inspected as well: it has no health worth reading, but its restart
    // count is how a crash loop is told from a restart
    private fun ContainerSummary.inspected(onFailure: (Exception) -> Service): Service? {
        val inspect = state.equals("running", ignoreCase = true) || state.equals("restarting", ignoreCase = true)
        if (!inspect) return toService()

        require(id.isNotBlank()) { "docker returned a $state container without an id" }

        return try {
            toService(json.decodeFromString<ContainerDetails>(get("/containers/$id/json")))
        } catch (exception: DockerStatusException) {
            // removed since the list was read: it is gone, and that is no failure
            if (exception.code == NOT_FOUND) null else onFailure(exception)
        } catch (exception: IOException) {
            onFailure(exception)
        } catch (exception: IllegalArgumentException) {
            // an answer cut short, or one that is not the json it should be
            onFailure(exception)
        }
    }

    private fun get(path: String) = api.get("/v$apiVersion$path")

    private fun Service.isWatched() =
        (projects.isEmpty() || project in projects) && name !in ignored && containerName !in ignored
}
