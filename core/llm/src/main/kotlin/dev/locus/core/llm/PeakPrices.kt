package dev.locus.core.llm

import java.net.URI
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * Hours in which a provider charges [factor] times its listed prices, from [since] on (epoch millis): on [days], during
 * [hours] (each from its first hour until the hour after its last), all in UTC, and not on [holidays].
 *
 * Which days are holidays is known up to [holidaysUntil] and rests on Locus's reading of the calendar, so a price is
 * rough where it decides: in these hours on a holiday, and in all of them after that date.
 */
internal class PriceWindow(
    private val since: Long,
    private val hours: List<IntRange>,
    private val days: Set<DayOfWeek>,
    private val factor: Double,
    private val holidays: Set<LocalDate>,
    private val holidaysUntil: LocalDate,
) {
    /** [model]'s entry as priced for a request sent at [at]. */
    fun priced(model: CatalogModel, at: Long): CatalogModel {
        val price = model.price ?: return model
        val time = Instant.ofEpochMilli(at).atOffset(ZoneOffset.UTC)
        val day = time.toLocalDate()
        return when {
            at < since || time.dayOfWeek !in days || hours.none { time.hour in it } -> model
            day in holidays -> model.copy(price = price.copy(rough = true))
            else -> model.copy(price = price.times(factor, rough = day > holidaysUntil))
        }
    }
}

/**
 * DeepSeek's peak hours (docs/design/cost.md, "Peak hours"). Its own API charges twice the off-peak price for every model
 * "01:00 - 04:00 and 06:00 - 10:00 UTC, Monday through Friday, excluding Chinese public holidays"
 * (https://api-docs.deepseek.com/quick_start/pricing, read 2026-12-27), and models.dev lists the off-peak one. Other
 * hosts of its models have prices of their own.
 */
internal object DeepSeekPeak {
    private const val HOST = "api.deepseek.com"

    private val WINDOW = PriceWindow(
        // "New pricing takes effect at 16:00 UTC, Aug 16, 2026" (https://api-docs.deepseek.com/news/news260813).
        since = Instant.parse("2026-08-16T16:00:00Z").toEpochMilli(),
        hours = listOf(1..3, 6..9),
        days = DayOfWeek.entries.toSet() - DayOfWeek.SATURDAY - DayOfWeek.SUNDAY,
        factor = 2.0,
        // The State Council's days off: https://www.gov.cn/zhengce/content/202511/content_7047090.htm (2026, from the
        // window's start on) and https://www.gov.cn/zhengce/content/202611/content_7085101.htm (2027).
        holidays = listOf(
            "2026-09-25" to 3, "2026-10-01" to 7,
            "2027-01-01" to 3, "2027-02-05" to 9, "2027-04-03" to 3, "2027-05-01" to 5, "2027-06-09" to 1, "2027-09-15" to 1, "2027-10-01" to 7,
        ).flatMapTo(HashSet()) { (first, days) -> List(days) { LocalDate.parse(first).plusDays(it.toLong()) } },
        holidaysUntil = LocalDate.parse("2027-12-31"),
    )

    /** [model]'s entry as priced for a request sent to [baseUrl] at [at]: unchanged unless that is DeepSeek's own API. */
    fun priced(model: CatalogModel, baseUrl: String, at: Long): CatalogModel =
        if (runCatching { URI(baseUrl.trim()).host?.lowercase() == HOST }.getOrDefault(false)) WINDOW.priced(model, at) else model
}
