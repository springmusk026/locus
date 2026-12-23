package dev.locus.feature.chat

import android.content.res.Configuration
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.BudgetMeter
import dev.locus.core.agent.BudgetText
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The budget says so when part of a task's tokens is Locus's estimate, because a provider didn't report usage (#858). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BudgetEstimateTextTest {
    private fun resources(locale: Locale): Resources {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val config = Configuration(context.resources.configuration).apply { setLocale(locale) }
        return context.createConfigurationContext(config).resources
    }

    private val english = resources(Locale.US)
    private val estimated = BudgetMeter(38_000, 200_000, 0.12, 1.0, 372_000, 1_800_000, estimatedTokens = 12_000)
    private val reported = estimated.copy(estimatedTokens = 0)

    @Test
    fun `the chip, its spoken words and the use say about when part is estimated, as core writes them`() {
        assertEquals("~38k / 200k", budgetChip(english, estimated))
        assertEquals("about 38k of 200k tokens used", budgetSpokenChip(english, estimated))
        assertTrue(budgetUsed(english, estimated).startsWith("about 38k tokens · about $0.12"), budgetUsed(english, estimated))
        val cost = estimated.copy(tokenLimit = null)
        for (m in listOf(estimated, reported, cost, cost.copy(estimatedTokens = 0))) {
            assertEquals(BudgetText.chip(m), budgetChip(english, m))
            assertEquals(BudgetText.spokenChip(m), budgetSpokenChip(english, m))
            assertEquals(BudgetText.used(m), budgetUsed(english, m))
        }
        assertEquals("38k / 200k", budgetChip(english, reported))
        assertEquals("~$0.12 / $1.00", budgetChip(english, cost))
    }

    @Test
    fun `the budget sheet's note gives the estimated amount, in each language`() {
        assertEquals("About 12k of these tokens are Locus's estimate, because the provider didn't report usage.", budgetEstimatedNote(english, estimated))
        assertNull(budgetEstimatedNote(english, reported))
        assertEquals(
            "Unos 12k de estos tokens son una estimación de Locus, porque el proveedor no informó del uso.",
            budgetEstimatedNote(resources(Locale.forLanguageTag("es")), estimated),
        )
        assertEquals(
            "Cerca de 12k destes tokens são uma estimativa do Locus, porque o provedor não informou o uso.",
            budgetEstimatedNote(resources(Locale.forLanguageTag("pt")), estimated),
        )
        assertEquals("其中约 12k 令牌是 Locus 的估算，因为提供商没有报告用量。", budgetEstimatedNote(resources(Locale.forLanguageTag("zh-Hans")), estimated))
        assertEquals("unos 38k de 200k tokens usados", budgetSpokenChip(resources(Locale.forLanguageTag("es")), estimated))
    }
}
