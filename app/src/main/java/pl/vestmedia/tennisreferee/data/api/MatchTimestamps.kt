package pl.vestmedia.tennisreferee.data.api

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Device-clock timestamps the server stores as the match's real start and end.
 * ISO 8601 with a numeric offset, so a tablet that was offline does not report
 * the reconnect time as the moment the umpire ended the match.
 */
object MatchTimestamps {
    fun isoOffset(epochMs: Long, zone: TimeZone = TimeZone.getDefault()): String {
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US)
        format.timeZone = zone
        return format.format(Date(epochMs))
    }
}
