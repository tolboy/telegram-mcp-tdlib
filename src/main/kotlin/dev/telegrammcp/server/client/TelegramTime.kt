package dev.telegrammcp.server.client

import dev.telegrammcp.server.util.StructuredLogger
import it.tdlight.client.SimpleTelegramClientBuilder
import it.tdlight.jni.TdApi
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Instant
import java.time.InstantSource
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * The time by which the lead time of an account's schedules is measured: the
 * later of the local clock and Telegram's time as TDLib estimates it.
 *
 * TDLib decides with its estimate whether a schedule is so close that the
 * message goes out at once, so a lagging local clock alone would let such a
 * schedule through. TDLib reports the estimate as the option `unix_time` at
 * start and when it moves by 0.5 s or more. The value kept here can be too
 * early: before Telegram has answered, when it was delivered late, or when
 * [System.nanoTime] stopped while the computer slept. The local clock then
 * counts, so the check is never weaker than with the local clock alone.
 *
 * The value belongs to one client: [attach] for a new client and [clear] when a
 * client closes forget it.
 */
@Component
class TelegramTime {
    private val log = StructuredLogger.forClass<TelegramTime>()
    private val clients = ConcurrentHashMap<String, ClientTime>()

    @Volatile
    internal var localClock: InstantSource = Clock.systemUTC()

    @Volatile
    internal var nanoTime: () -> Long = System::nanoTime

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

    /** The later of both clocks for the account that [account] names at each reading. */
    fun source(account: () -> String): InstantSource = InstantSource {
        val local = localClock.instant()
        clients[account()]?.telegramTime(fresh = false)?.let { maxOf(it, local) } ?: local
    }

    private class Reading(val unixMillis: Long, val nanos: Long)

    private inner class ClientTime(private val account: String) {
        @Volatile
        private var reading: Reading? = null

        /** True once Telegram has answered this client. An earlier value says nothing about the local clock. */
        @Volatile
        private var confirmed = false
        private var warnedSkewMillis: Long? = null

        fun update(unixSeconds: Long) {
            synchronized(this) { reading = Reading(unixSeconds * 1_000, nanoTime()) }
            telegramTime(fresh = true)
        }

        fun confirm() {
            // Only the first time: a reconnect often follows sleep, when the value is too early.
            if (confirmed) return
            confirmed = true
            telegramTime(fresh = true)
        }

        fun telegramTime(fresh: Boolean): Instant? {
            val known = reading ?: return null
            val telegramMillis = known.unixMillis + (nanoTime() - known.nanos) / 1_000_000
            if (confirmed) warnAboutSkew(telegramMillis, fresh)
            return Instant.ofEpochMilli(telegramMillis)
        }

        private fun warnAboutSkew(telegramMillis: Long, fresh: Boolean) {
            // The value was cut to whole seconds, so the true time is up to 1 s later: compare with the middle.
            val skew = localClock.millis() - (telegramMillis + ROUNDING_MILLIS)
            // A replaced or closed client may still report.
            if (clients[account] !== this || !isNewSkew(skew, fresh)) return
            log.warn(
                "The local clock is at least {} seconds {} Telegram time (account '{}'). Scheduled messages need their " +
                    "lead time by both clocks, and other time limits use the local clock. Synchronise it, for example with NTP.",
                (abs(skew) - ROUNDING_MILLIS) / 1_000, if (skew < 0) "behind" else "ahead of", account,
            )
        }

        /** True once per skew of at least 5 s; again after it was surely below 5 s or moved by [CHANGED_MILLIS]. */
        @Synchronized
        private fun isNewSkew(skew: Long, fresh: Boolean): Boolean {
            if (abs(skew) < WARN_MILLIS - ROUNDING_MILLIS) warnedSkewMillis = null
            if (abs(skew) < WARN_MILLIS + ROUNDING_MILLIS) return false
            // After sleep an older value makes a correct local clock look ahead.
            if (skew > 0 && !fresh) return false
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
