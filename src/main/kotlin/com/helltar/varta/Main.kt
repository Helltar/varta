package com.helltar.varta

import com.helltar.varta.docker.Docker
import com.helltar.varta.telegram.Telegram
import io.github.oshai.kotlinlogging.KotlinLogging
import java.nio.file.Path
import kotlin.system.exitProcess

private val log = KotlinLogging.logger {}

fun main() {
    // before anything slow: until the daemon has been read, a file from the previous run must not vouch
    // for this one
    val heartbeat = HeartbeatFile(Path.of(Config.heartbeatFile))
    heartbeat.clear()

    val socket = Path.of(Config.dockerSocket)
    val docker = Docker(socket, Config.projects, Config.ignored)

    // a socket that cannot be read is a mount or permission mistake, and a watchdog that stays up
    // saying nothing about it is the exact failure it exists to prevent
    val watched =
        runCatching { docker.services() }
            .getOrElse {
                log.error(it) {
                    "Cannot read Docker at [$socket] — check the socket mount, permissions, and API compatibility"
                }
                exitProcess(1)
            }

    // an unreadable host name is cosmetic, unlike an unreadable socket: report unlabelled rather
    // than refusing to start
    val host =
        Config.hostLabel
            ?: runCatching { docker.hostname() }
                .onFailure { log.warn(it) { "Could not read the host name from Docker, reports will be unlabelled" } }
                .getOrNull()

    log.info {
        "Watching ${watched.size} services" +
                host?.let { " on [$it]" }.orEmpty() +
                Config.projects.takeIf { it.isNotEmpty() }?.let { " in projects=[${it.joinToString()}]" }.orEmpty() +
                ", settle timeout=${Config.settleTimeout}, poll every ${Config.pollInterval}"
    }

    val watcher = Watcher(
        readDocker = docker::services,
        send = Telegram(Config.botToken, Config.chatId)::send,
        settleTimeout = Config.settleTimeout,
        pollInterval = Config.pollInterval,
        heartbeat = heartbeat,
        host = host,
        projects = Config.projects
    )

    try {
        watcher.run()
    } catch (exception: DockerUnreadableException) {
        log.error(exception) { "Giving up on Docker at [$socket], leaving the restart to the container's restart policy" }
        exitProcess(1)
    }
}
