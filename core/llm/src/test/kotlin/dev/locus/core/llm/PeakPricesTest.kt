package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ModelPrice
import java.time.Instant
import java.util.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals

/** DeepSeek's peak hours (docs/design/cost.md, "Peak hours"): the price of a request by when it was sent and where to. */
class PeakPricesTest {
    private val index = ModelCatalogIndex.parseModelsDev(
        """{
          "deepseek":{"api":"https://api.deepseek.com","models":{
            "deepseek-flash":{"cost":{"input":0.15,"output":0.6,"cache_read":0.003}},
            "deepseek-v4-pro":{"cost":{"input":0.66,"output":1.98,"cache_read":0.022}}}},
          "reseller":{"api":"https://api.reseller.test/v1","models":{"deepseek-flash":{"cost":{"input":0.2,"output":0.8}}}}
        }""",
    )
    private val offPeak = ModelPrice(0.15, 0.6, 0.003)
    private val peak = ModelPrice(0.3, 1.2, 0.006)

    private fun price(at: String, url: String = "https://api.deepseek.com", model: String = "deepseek-flash", format: ApiFormat = ApiFormat.OPENAI_CHAT) =
        index.lookup(url, format, model, Instant.parse(at).toEpochMilli())?.price

    @Test
    fun `each window starts on its first minute and ends on its last, in UTC`() {
        // 2026-12-15 is a Tuesday.
        val expected = mapOf(
            "00:59:59.999" to offPeak, "01:00:00" to peak, "03:59:59.999" to peak, "04:00:00" to offPeak,
            "05:59:59.999" to offPeak, "06:00:00" to peak, "09:59:59.999" to peak, "10:00:00" to offPeak, "20:00:00" to offPeak,
        )
        assertEquals(expected, expected.mapValues { (time, _) -> price("2026-12-15T${time}Z") })
    }

    @Test
    fun `weekends are off-peak, Monday to Friday aren't`() {
        // Monday 14 to Sunday 20 December 2026.
        assertEquals(List(5) { peak } + List(2) { offPeak }, (14..20).map { price("2026-12-${it}T08:00:00Z") })
    }

    @Test
    fun `the phone's time zone changes nothing`() {
        val zone = TimeZone.getDefault()
        try {
            for (id in listOf("America/Los_Angeles", "Asia/Shanghai", "Pacific/Kiritimati")) {
                TimeZone.setDefault(TimeZone.getTimeZone(id))
                assertEquals(peak, price("2026-12-14T01:00:00Z"), id)
                assertEquals(offPeak, price("2026-12-14T00:00:00Z"), id)
                assertEquals(offPeak, price("2026-12-19T01:00:00Z"), id)
            }
        } finally {
            TimeZone.setDefault(zone)
        }
    }

    @Test
    fun `a Chinese holiday is off-peak, and rough only in the hours the holiday decides`() {
        // National Day 2026 (Thursday), and the last weekday off of Spring Festival 2027.
        for (day in listOf("2026-10-01", "2027-02-12")) {
            assertEquals(offPeak.copy(rough = true), price("${day}T08:00:00Z"))
            assertEquals(offPeak, price("${day}T12:00:00Z"))
        }
        // The working days around them.
        for (day in listOf("2026-09-30", "2026-10-08", "2027-02-04", "2027-02-15")) assertEquals(peak, price("${day}T08:00:00Z"))
        // A Sunday worked in exchange for the holiday is still a weekend.
        assertEquals(offPeak, price("2027-02-14T08:00:00Z"))
    }

    @Test
    fun `peak hours after the last published holiday list are rough`() {
        assertEquals(peak, price("2027-12-31T08:00:00Z"))
        assertEquals(peak.copy(rough = true), price("2028-01-04T08:00:00Z"))
        assertEquals(offPeak, price("2028-01-04T12:00:00Z"))
    }

    @Test
    fun `requests from before peak prices began keep the listed one`() {
        assertEquals(offPeak, price("2026-08-14T08:00:00Z"))
        assertEquals(peak, price("2026-08-17T01:00:00Z"))
    }

    @Test
    fun `every model and format of DeepSeek's own API, and no reseller`() {
        val at = "2026-12-15T08:00:00Z"
        assertEquals(ModelPrice(1.32, 3.96, 0.044), price(at, model = "deepseek-v4-pro"))
        assertEquals(peak, price(at, url = "https://api.deepseek.com/anthropic", format = ApiFormat.ANTHROPIC_MESSAGES))
        assertEquals(ModelPrice(0.2, 0.8), price(at, url = "https://api.reseller.test/v1"))
        // A gateway the catalogue doesn't know gets the maker's listed price, as before.
        assertEquals(offPeak, price(at, url = "https://gateway.test/v1"))
        assertEquals(offPeak, price(at, url = "https://api.deepseek.com.gateway.test/v1"))
    }

    @Test
    fun `a price times a factor changes every part, at every step`() {
        val step = ModelPrice(4.0, 18.0, 0.4, 5.0)
        val listed = ModelPrice(2.0, 12.0, 0.2, 2.5, over200k = step, tiers = listOf(dev.locus.core.model.PriceTier(100, step)))
        val twice = ModelPrice(8.0, 36.0, 0.8, 10.0)
        assertEquals(
            ModelPrice(4.0, 24.0, 0.4, 5.0, over200k = twice, tiers = listOf(dev.locus.core.model.PriceTier(100, twice)), rough = true),
            listed.times(2.0, rough = true),
        )
    }
}
