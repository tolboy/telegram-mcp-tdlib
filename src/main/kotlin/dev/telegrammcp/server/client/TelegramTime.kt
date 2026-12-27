package dev.telegrammcp.server.client

import dev.telegrammcp.server.util.StructuredLogger
import it.tdlight.client.SimpleTelegramClientBuilder
import it.tdlight.jni.TdApi
import org.springframework.stereotype.Component
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.time.Clock
import java.time.Instant
import java.time.InstantSource
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Telegram's time per account, as TDLib estimates it.
 *
 * TDLib decides with this time whether a schedule is so close that the message
 * goes out at once. It reports the time as the option `unix_time` at start and
 * when its estimate moves by 0.5 s or more, but not when the local clock is
 * changed. So each value is kept with a monotonic timestamp and never as a
 * difference to the local clock. (Asking with `getOption` instead would mean
 * waiting for an answer before every send.)
 *
 * Until Telegram has answered, TDLib's value comes from the local clock or from
 * the difference saved on the last run, and may be too early. The later of it and
 * the local clock counts then. TDLib takes the time from the first packet it
 * receives and only then leaves the state "connecting", so the states "updating"
 * and "ready" show that Telegram has answered.
 *
 * The value belongs to one client: [attach] for a new client and [clear] when a
 * client closes forget it. Without a value the local clock is used.
 */
@Component
class TelegramTime {
    private val log = StructuredLogger.forClass<TelegramTime>()
    private val clients = ConcurrentHashMap<String, ClientTime>()

    @Volatile
    internal var localClock: InstantSource = Clock.systemUTC()

    @Volatile
    internal var monotonicNanos: () -> Long? = SuspendAwareClock::nanos

    /** Follows the time reported to the client built from [builder]; [account] starts without a value. */
    fun attach(builder: SimpleTelegramClientBuilder, account: String) {
        val client = ClientTime(account)
        clients[account] = client
        builder.addUpdateHandler(TdApi.UpdateOption::class.java) { update ->
            val value = update.value
            if (update.name == "unix_time" && value is TdApi.OptionValueInteger) client.update(value.value)
        }
        builder.addUpdateHandler(TdApi.UpdateConnectionState::class.java) { update ->
            if (update.state is TdApi.ConnectionStateUpdating || update.state is TdApi.ConnectionStateReady) client.confirm()
        }
    }

    /** Forgets [account]'s time when its client closes. */
    fun clear(account: String) {
        clients.remove(account)
    }

    /** The current time for the account that [account] names at each reading. */
    fun source(account: () -> String): InstantSource =
        InstantSource { clients[account()]?.now() ?: localClock.instant() }

    private class Reading(val unixMillis: Long, val nanos: Long)

    private inner class ClientTime(private val account: String) {
        @Volatile
        private var reading: Reading? = null

        /** True once Telegram has answered this client; the time stays valid when the connection is lost. */
        @Volatile
        private var confirmed = false
        private var warnedSkewMillis: Long? = null

        fun update(unixSeconds: Long) {
            synchronized(this) { reading = monotonicNanos()?.let { Reading(unixSeconds * 1_000, it) } }
            now()
        }

        fun confirm() {
            confirmed = true
            now()
        }

        fun now(): Instant? {
            // Read before the value: a confirmation in between must not vouch for an older value.
            val trusted = confirmed
            val known = reading ?: return null
            val nanos = monotonicNanos() ?: return null
            val telegramMillis = known.unixMillis + (nanos - known.nanos) / 1_000_000
            val telegramTime = Instant.ofEpochMilli(telegramMillis)
            if (!trusted) return maxOf(telegramTime, localClock.instant())
            warnAboutSkew(telegramMillis)
            return telegramTime
        }

        private fun warnAboutSkew(telegramMillis: Long) {
            // The value was cut to whole seconds, so the true time is up to 1 s later: compare with the middle.
            val skew = localClock.millis() - (telegramMillis + ROUNDING_MILLIS)
            // A replaced or closed client may still report.
            if (clients[account] !== this || !isNewSkew(skew)) return
            log.warn(
                "The local clock is at least {} seconds {} Telegram time (account '{}'). Scheduled messages are checked " +
                    "against Telegram time, but other time limits use the local clock. Synchronise it, for example with NTP.",
                (abs(skew) - ROUNDING_MILLIS) / 1_000, if (skew < 0) "behind" else "ahead of", account,
            )
        }

        /** True once per skew of at least 5 s; again after it was surely below 5 s or moved by [CHANGED_MILLIS]. */
        @Synchronized
        private fun isNewSkew(skew: Long): Boolean {
            if (abs(skew) < WARN_MILLIS - ROUNDING_MILLIS) warnedSkewMillis = null
            if (abs(skew) < WARN_MILLIS + ROUNDING_MILLIS) return false
            if (warnedSkewMillis?.let { abs(skew - it) < CHANGED_MILLIS } == true) return false
            warnedSkewMillis = skew
            return true
        }
    }

    private companion object {
        const val WARN_MILLIS = 5_000L
        const val CHANGED_MILLIS = 10_000L
        const val ROUNDING_MILLIS = 500L
    }
}

/**
 * The monotonic clock TDLib uses. It must keep counting while the computer
 * sleeps: [System.nanoTime] stops then on Linux and macOS, so after a resume
 * Telegram's time would seem earlier than it is and a schedule could go out at
 * once. On Windows both use the performance counter. Null, logged once, when the
 * clock cannot be read; the caller then uses the local clock.
 */
internal object SuspendAwareClock {
    private const val LINUX_CLOCK_BOOTTIME = 7
    private const val MACOS_CLOCK_MONOTONIC_RAW = 4

    private val log = StructuredLogger.forClass<SuspendAwareClock>()
    private val warned = AtomicBoolean()
    private val os = System.getProperty("os.name").orEmpty().lowercase()

    /** int clock_gettime(clockid_t, struct timespec *), whose two fields have 64 bits only on 64-bit platforms. */
    private val clockGettime: MethodHandle? by lazy {
        runCatching {
            check(ValueLayout.ADDRESS.byteSize() == 8L) { "not a 64-bit platform" }
            val linker = Linker.nativeLinker()
            linker.downcallHandle(
                linker.defaultLookup().find("clock_gettime").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS),
            )
        }.onFailure(::warnOnce).getOrNull()
    }

    fun nanos(): Long? = when {
        os.startsWith("windows") -> System.nanoTime()
        os.startsWith("linux") -> read(LINUX_CLOCK_BOOTTIME)
        os.startsWith("mac") -> read(MACOS_CLOCK_MONOTONIC_RAW)
        else -> null
    }

    internal fun read(clockId: Int): Long? {
        val function = clockGettime ?: return null
        return runCatching {
            Arena.ofConfined().use { arena ->
                val time = arena.allocate(ValueLayout.JAVA_LONG, 2)
                check(function.invoke(clockId, time) as Int == 0) { "clock_gettime failed for clock $clockId" }
                time.getAtIndex(ValueLayout.JAVA_LONG, 0) * 1_000_000_000 + time.getAtIndex(ValueLayout.JAVA_LONG, 1)
            }
        }.onFailure(::warnOnce).getOrNull()
    }

    private fun warnOnce(error: Throwable) {
        if (warned.compareAndSet(false, true)) {
            log.warn("The system's monotonic clock cannot be read ({}); scheduled messages are checked against the local clock", error.toString())
        }
    }
}
