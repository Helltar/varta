package com.helltar.varta

import com.helltar.varta.docker.Service
import com.helltar.varta.docker.ServiceState
import com.helltar.varta.report.StateChange
import com.helltar.varta.report.bootReport
import com.helltar.varta.report.changeReports
import com.helltar.varta.report.unreadableReport
import com.helltar.varta.telegram.Delivery
import io.github.oshai.kotlinlogging.KotlinLogging
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.time.Clock
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource
import kotlin.time.toJavaInstant

private val log = KotlinLogging.logger {}

// a logger of its own, which logback.xml keeps at WARN: LOG_LEVEL=ERROR must not silence the only copy
private val undeliveredLog = KotlinLogging.logger("Undelivered")

private val MAX_REPORT_RETRY_DELAY = 5.minutes
private const val MAX_PENDING_REPORTS = 100
private const val MAX_REPORTS_PER_FLUSH = 10

private val LATE_AFTER = 5.minutes
private val LATE_TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneOffset.UTC)

// between readings while something is being waited for, whatever the poll interval
private val SHORT_PAUSE = 15.seconds

internal val Service.key get() = "${project.orEmpty()}/$containerName"

/**
 * Compares a fresh reading against the last settled state observed for each service.
 *
 * States a container is only passing through are ignored rather than announced, which is what keeps
 * an ordinary restart from arriving as three messages. A service seen for the first time is only
 * worth a message when it shows up already broken.
 */
internal fun changesSince(observed: Map<String, ServiceState>, services: List<Service>): List<StateChange> =
    services
        .filter { it.settled }
        .mapNotNull { service ->
            when (val previous = observed[service.key]) {
                service.state -> null
                null -> StateChange(service, null).takeIf { service.state.wrong }
                else -> StateChange(service, previous)
            }
        }

/**
 * The last settled state of every service, which is what a fresh reading is compared against.
 *
 * A service that was broken when it disappeared is remembered for [patience]. Redeploying it is how it
 * gets fixed, and a reading that falls between the old container and the new one would otherwise
 * forget the failure, and with it the recovery the user is waiting for.
 */
internal class StateMemory(
    initial: Map<String, ServiceState>,
    private val patience: Duration,
    private val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic
) {

    private val states = initial.toMutableMap()
    private val goneSince = mutableMapOf<String, ComparableTimeMark>()

    internal val remembered: Map<String, ServiceState> get() = states

    fun observe(services: List<Service>): List<StateChange> {
        val changes = changesSince(states, services)
        val current = services.mapTo(mutableSetOf()) { it.key }

        goneSince.keys.removeAll(current)
        states.keys.filter { it !in current }.forEach { goneSince.getOrPut(it) { timeSource.markNow() } }

        states.entries.removeIf { (key, state) ->
            val gone = goneSince[key]
            gone != null && (!state.wrong || gone.elapsedNow() >= patience)
        }
        goneSince.keys.retainAll(states.keys)

        services.filter { it.settled }.forEach { states[it.key] = it.state }

        return changes
    }
}

/** What a boot report has told the user about, and so what the first change is measured from. */
internal fun announced(services: List<Service>): Map<String, ServiceState> =
    services
        // a service still starting was reported as such, and the user is waiting to hear how it ended.
        // one between restarts is left out: it looks up for a moment after every crash, and that would
        // be announced as good news in the middle of a loop
        .filter { it.state != ServiceState.RESTARTING }
        .associate { it.key to it.state }

internal class ReportDeliveryQueue(
    private val send: (String) -> Delivery,
    retryDelay: Duration,
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    private val clock: Clock = Clock.System,
    private val logUndelivered: (String) -> Unit = { report ->
        undeliveredLog.warn { "Report was not delivered, keeping it here instead:\n$report" }
    }
) {

    private class Entry(val report: String, val queuedMillis: Long, val queuedAt: Instant) {
        var logged = false
    }

    private val initialRetryDelayMillis =
        minOf(retryDelay.inWholeMilliseconds, MAX_REPORT_RETRY_DELAY.inWholeMilliseconds).coerceAtLeast(1)

    private val pending = ArrayDeque<Entry>()
    private var retryDelayMillis = initialRetryDelayMillis
    private var nextAttemptMillis = 0L

    // whether delivery is failing right now. while it is, every pending report has been written to
    // the log: an undelivered report is the one piece of information nobody else holds, and one
    // waiting behind a report that cannot get through would otherwise exist only in memory.
    private var stalled = false

    internal val pendingCount get() = pending.size

    fun enqueue(reports: Iterable<String>) {
        val wasEmpty = pending.isEmpty()

        reports.forEach { report ->
            if (pending.size == MAX_PENDING_REPORTS) {
                val dropped = pending.removeFirst()
                undeliveredLog.warn { "Report delivery queue is full, dropping its oldest report" }
                dropped.log()
            }

            val entry = Entry(report, nowMillis(), clock.now())
            pending.addLast(entry)
            if (stalled) entry.log()
        }

        if (wasEmpty && pending.isNotEmpty()) nextAttemptMillis = nowMillis()
    }

    fun flushIfDue() {
        if (pending.isEmpty() || nowMillis() < nextAttemptMillis) return

        // the sending shares a thread with the watching, so a long backlog goes out over several polls
        repeat(MAX_REPORTS_PER_FLUSH) {
            val entry = pending.firstOrNull() ?: return@repeat

            when (val outcome = send(entry.dated())) {
                Delivery.Delivered -> pending.removeFirst()

                Delivery.Refused -> {
                    entry.log()
                    pending.removeFirst()
                }

                is Delivery.Failed -> {
                    stalled = true
                    // once per report, not again on every retry of a long outage
                    pending.forEach { it.log() }

                    val delay = maxOf(retryDelayMillis, outcome.retryAfter?.inWholeMilliseconds ?: 0)
                    nextAttemptMillis = nowMillis() + delay
                    retryDelayMillis = minOf(retryDelayMillis * 2, MAX_REPORT_RETRY_DELAY.inWholeMilliseconds)
                    return
                }
            }

            retryDelayMillis = initialRetryDelayMillis
        }

        if (pending.isEmpty()) stalled = false
    }

    /** How long until the next attempt is due, or null when nothing is waiting for one. */
    fun nextAttemptIn(): Duration? =
        if (pending.isEmpty()) null else (nextAttemptMillis - nowMillis()).coerceAtLeast(0).milliseconds

    /** One attempt at a report there will be no later for, past the ones in front of it and any wait. */
    fun sendLast(report: String) {
        if (send(report) != Delivery.Delivered) logUndelivered(report)
        pending.forEach { it.log() }
    }

    // "unhealthy" read hours after the fact looks like it is happening now
    private fun Entry.dated(): String {
        if (nowMillis() - queuedMillis < LATE_AFTER.inWholeMilliseconds) return report

        val seen = LATE_TIME_FORMAT.format(queuedAt.toJavaInstant())
        return "🕰️ <i>Delivered late, this is from $seen UTC</i>\n\n$report"
    }

    private fun Entry.log() {
        if (!logged) logUndelivered(report)
        logged = true
    }
}

/** Docker has not answered for as long as varta is willing to wait. */
internal class DockerUnreadableException(val lasted: Duration, cause: Throwable) :
    IllegalStateException("could not read docker for $lasted", cause)

internal class Watcher(
    private val readDocker: () -> List<Service>,
    private val send: (String) -> Delivery,
    private val settleTimeout: Duration,
    private val pollInterval: Duration,
    private val heartbeat: HeartbeatFile,
    private val host: String? = null,
    private val projects: Set<String> = emptySet(),
    private val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    private val clock: Clock = Clock.System,
    private val sleep: (Duration) -> Unit = { Thread.sleep(it.inWholeMilliseconds) }
) {

    // a loop is given as long to prove itself as a booting stack is given to settle, and with a slow
    // poll at least a few readings: one reading per patience would end every episode before it is one
    private val restarts = RestartTracker(patience = maxOf(settleTimeout, pollInterval * 3), timeSource)
    private val stops = StopConfirmation(patience = settleTimeout, timeSource, clock)

    private var failingSince: ComparableTimeMark? = null

    /** Never returns. Throws [DockerUnreadableException] once the daemon has been silent for too long. */
    fun run() {
        val delivery =
            ReportDeliveryQueue(
                send = send,
                retryDelay = pollInterval,
                nowMillis = timeSource.markNow().let { start -> { start.elapsedNow().inWholeMilliseconds } },
                clock = clock
            )

        try {
            val snapshot = awaitSettled()

            log.info { "Reporting on ${snapshot.services.size} services, settled=${snapshot.settled}" }
            delivery.enqueue(listOf(bootReport(snapshot.services, snapshot.settled, host, missingProjects(snapshot.services))))
            delivery.flushIfDue()

            watch(snapshot.services, delivery)
        } catch (exception: DockerUnreadableException) {
            // leaving is what lets the restart policy mount the socket afresh: after a daemon restart
            // the one mounted here may be a file nobody listens on any more
            delivery.sendLast(unreadableReport(exception.lasted, host))
            throw exception
        }
    }

    /**
     * Waits for the stack to stop moving, so the report describes what came up rather than what was
     * still on its way. Its own start is the boot event: nothing else has to detect the reboot.
     */
    private fun awaitSettled(): StackSnapshot {
        val deadline = timeSource.markNow() + settleTimeout

        while (true) {
            val services = readServices()

            if (services != null) {
                if (services.isNotEmpty() && services.all { it.settled }) return StackSnapshot(services, settled = true)
                if (deadline.hasPassedNow()) return StackSnapshot(services, settled = false)
            }

            // a poll interval of minutes is for the quiet time after the report, not for this wait
            val remaining = -deadline.elapsedNow()
            val pause = minOf(pollInterval, SHORT_PAUSE)
            sleep(if (remaining.isPositive()) minOf(pause, remaining) else pause)
        }
    }

    // every reading goes through the trackers, including the ones taken while settling, so that a
    // loop which began during boot is already being counted when watching starts
    private fun readServices(): List<Service>? =
        runCatching { readDocker() }
            .map { stops.apply(restarts.apply(it)) }
            .onSuccess {
                failingSince = null
                // refreshed only after the socket actually answered, so the file going stale means
                // varta stopped watching — the same signal it reads from everything else
                heartbeat.touch()
            }
            .onFailure {
                log.warn(it) { "Could not read the docker socket" }

                val since = failingSince ?: timeSource.markNow().also { now -> failingSince = now }
                if (since.elapsedNow() >= settleTimeout) throw DockerUnreadableException(since.elapsedNow(), it)
            }
            .getOrNull()

    private fun watch(initial: List<Service>, delivery: ReportDeliveryQueue) {
        val memory = StateMemory(announced(initial), patience = settleTimeout, timeSource)
        var pause = pollInterval

        while (true) {
            // a poll interval of an hour must not put off the retry of an undelivered report
            sleep(delivery.nextAttemptIn()?.let { minOf(pause, maxOf(it, 1.seconds)) } ?: pause)

            val services = readServices()

            if (services != null) {
                // a stop waiting to be believed is looked at again soon, whatever the poll interval
                pause = if (services.any { !it.confirmed }) minOf(pollInterval, STOP_GRACE) else pollInterval

                val changes = memory.observe(services)
                if (changes.isNotEmpty()) {
                    log.info {
                        "State changed: " +
                                changes.joinToString { "${it.service.label} ${it.from ?: "NEW"}->${it.service.state}" }
                    }

                    delivery.enqueue(changeReports(changes, host))
                }
            } else pause = minOf(pollInterval, SHORT_PAUSE)

            delivery.flushIfDue()
        }
    }

    private fun missingProjects(services: List<Service>) =
        if (services.isEmpty()) emptyList() else projects - services.mapNotNullTo(mutableSetOf()) { it.project }

}

private data class StackSnapshot(val services: List<Service>, val settled: Boolean)
