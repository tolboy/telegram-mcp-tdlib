package dev.telegrammcp.server.client

import dev.telegrammcp.server.exception.InvalidToolInputException
import java.time.Clock
import java.time.Instant
import java.time.InstantSource

/** Minimum lead time of scheduled messages, shared by the tools and the check directly before dispatch. */
internal object ScheduleLeadTime {
    /**
     * Telegram sends a scheduled message immediately when send_at is less than
     * 10 seconds in the future (https://core.telegram.org/api/scheduled-messages).
     * Keep a margin above 10 seconds for dispatch latency. The clock is the later
     * of the local clock and Telegram's time of the sending account (see [TelegramTime]).
     * TdLibRequestExecutor checks it once more directly before dispatch.
     */
    const val MIN_LEAD_TIME_SECONDS: Long = 20L

    fun requireLeadTime(
        epochSeconds: Int,
        name: String,
        clock: InstantSource = Clock.systemUTC(),
        preWriteValidationFailed: Boolean = false,
    ): Int {
        if (Instant.ofEpochSecond(epochSeconds.toLong()).isBefore(clock.instant().plusSeconds(MIN_LEAD_TIME_SECONDS))) {
            val error = InvalidToolInputException("$name must be at least $MIN_LEAD_TIME_SECONDS seconds in the future")
            if (preWriteValidationFailed) error.preWriteValidationFailed = true
            throw error
        }
        return epochSeconds
    }
}
