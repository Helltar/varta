package com.helltar.varta

import com.helltar.varta.docker.Service
import com.helltar.varta.docker.ServiceState
import com.helltar.varta.telegram.Delivery
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/** The whole loop on a clock of its own: each step says what the daemon answers from that second on. */
class WatcherRunTest {

    @TempDir
    lateinit var directory: Path

    private class Done : RuntimeException()

    private fun run(
        vararg steps: Pair<Int, () -> List<Service>>,
        until: Int,
        pollInterval: Duration = 15.seconds,
        projects: Set<String> = emptySet()
    ): List<String> {
        val time = TestTimeSource()
        val start = time.markNow()
        val sent = mutableListOf<String>()

        val watcher =
            Watcher(
                readDocker = { steps.last { (from, _) -> from.seconds <= start.elapsedNow() }.second() },
                send = { sent += "${start.elapsedNow().inWholeSeconds}: $it"; Delivery.Delivered },
                settleTimeout = 300.seconds,
                pollInterval = pollInterval,
                heartbeat = HeartbeatFile(directory.resolve("health")),
                projects = projects,
                timeSource = time,
                sleep = { pause ->
                    time += pause
                    if (start.elapsedNow() > until.seconds) throw Done()
                }
            )

        try {
            watcher.run()
        } catch (_: Done) {
            return sent
        }

        error("the watcher returned")
    }

    private fun stack(vararg states: Pair<String, ServiceState>): () -> List<Service> =
        { states.map { (name, state) -> Service("netcup", name, state, "status") } }

    @Test
    fun `a stack that came up is reported once`() {
        val sent = run(0 to stack("bot" to ServiceState.STARTING), 20 to stack("bot" to ServiceState.HEALTHY), until = 2_000)

        assertContains(sent.single(), "All 1 healthy")
    }

    @Test
    fun `a service still starting in the report gets its good outcome announced`() {
        val sent = run(0 to stack("bot" to ServiceState.STARTING), 400 to stack("bot" to ServiceState.HEALTHY), until = 1_000)

        assertEquals(2, sent.size)
        assertContains(sent[0], "Still starting")
        assertContains(sent[1], "✅ <b>bot</b> — healthy")
    }

    @Test
    fun `a service between restarts in the report is not called running in the middle of its loop`() {
        val sent =
            run(0 to stack("bot" to ServiceState.RESTARTING), 400 to stack("bot" to ServiceState.UNMEASURED), until = 1_000)

        assertEquals(1, sent.size)
    }

    @Test
    fun `a container caught on its way back is not announced`() {
        val up = stack("bot" to ServiceState.HEALTHY)
        val sent = run(0 to up, 100 to stack("bot" to ServiceState.STOPPED), 108 to up, until = 1_000, pollInterval = 5.seconds)

        assertEquals(1, sent.size)
    }

    @Test
    fun `a stop that lasts is announced soon whatever the poll interval`() {
        val sent =
            run(
                0 to stack("bot" to ServiceState.HEALTHY),
                1_000 to stack("bot" to ServiceState.STOPPED),
                until = 3_000,
                pollInterval = 600.seconds
            )

        assertEquals(2, sent.size)
        assertContains(sent[1], "1210: ⛔")
    }

    @Test
    fun `a slow poll does not put off the boot report`() {
        val sent =
            run(
                0 to stack("bot" to ServiceState.STARTING),
                20 to stack("bot" to ServiceState.HEALTHY),
                until = 700,
                pollInterval = 600.seconds
            )

        assertContains(sent.single(), "30: ")
    }

    @Test
    fun `a failed reading at the deadline does not cost the report`() {
        val starting = stack("bot" to ServiceState.STARTING)
        val sent = run(0 to starting, 290 to { throw IOException("busy") }, 320 to starting, until = 350)

        assertContains(sent.single(), "Still starting")
    }

    @Test
    fun `a daemon that stays silent is reported once before giving up`() {
        val sent = mutableListOf<String>()
        val time = TestTimeSource()
        var reads = 0

        val watcher =
            Watcher(
                readDocker = { if (reads++ == 0) stack("bot" to ServiceState.HEALTHY)() else throw IOException("refused") },
                send = { sent += it; Delivery.Delivered },
                settleTimeout = 300.seconds,
                pollInterval = 15.seconds,
                heartbeat = HeartbeatFile(directory.resolve("health")),
                timeSource = time,
                sleep = { time += it }
            )

        assertFailsWith<DockerUnreadableException> { watcher.run() }
        assertEquals(2, sent.size)
        assertContains(sent[1], "Cannot read Docker")
    }

    @Test
    fun `an undelivered report is retried on its own schedule, not on that of a slow poll`() {
        val time = TestTimeSource()
        val start = time.markNow()
        val attempts = mutableListOf<Long>()

        val watcher =
            Watcher(
                readDocker = stack("bot" to ServiceState.HEALTHY),
                send = { attempts += start.elapsedNow().inWholeSeconds; Delivery.Failed() },
                settleTimeout = 300.seconds,
                pollInterval = 3_600.seconds,
                heartbeat = HeartbeatFile(directory.resolve("health")),
                timeSource = time,
                sleep = { pause ->
                    time += pause
                    if (attempts.size == 3) throw Done()
                }
            )

        assertFailsWith<Done> { watcher.run() }
        assertEquals(listOf(0L, 300L, 600L), attempts)
    }

    @Test
    fun `a slow poll does not put off noticing that the daemon is gone`() {
        val time = TestTimeSource()
        val start = time.markNow()
        var reads = 0

        val watcher =
            Watcher(
                readDocker = { if (reads++ == 0) stack("bot" to ServiceState.HEALTHY)() else throw IOException("refused") },
                send = { Delivery.Delivered },
                settleTimeout = 300.seconds,
                pollInterval = 600.seconds,
                heartbeat = HeartbeatFile(directory.resolve("health")),
                timeSource = time,
                sleep = { time += it }
            )

        assertFailsWith<DockerUnreadableException> { watcher.run() }
        assertEquals(900, start.elapsedNow().inWholeSeconds)
    }

    @Test
    fun `a project nothing belongs to is named in the boot report`() {
        val sent = run(0 to stack("bot" to ServiceState.HEALTHY), until = 60, projects = setOf("netcup", "typo"))

        assertContains(sent.single(), "typo")
    }
}
