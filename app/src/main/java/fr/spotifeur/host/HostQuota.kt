package fr.spotifeur.host

import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/** Daily Gemini quotas reset at midnight Pacific time. */
object HostQuota {
    private val PACIFIC: ZoneId = ZoneId.of("America/Los_Angeles")

    /** The instant the daily quota resets after [now]. */
    fun resetAfter(now: Instant): Instant {
        val pacific = now.atZone(PACIFIC)
        return pacific.toLocalDate().plusDays(1).atStartOfDay(PACIFIC).toInstant()
    }

    /** The reset time in [zone], for "Host resting until ~HH:MM". */
    fun resetLocalTime(now: Instant, zone: ZoneId): LocalTime = ZonedDateTime.ofInstant(resetAfter(now), zone).toLocalTime()
}
