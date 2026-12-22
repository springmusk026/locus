package dev.locus.core.ui

import androidx.compose.runtime.Composable
import dev.locus.core.data.repository.ModelList
import dev.locus.core.designsystem.RetirementLabel
import dev.locus.core.llm.CatalogModel
import dev.locus.core.llm.CatalogProvider
import dev.locus.core.llm.ModelCatalogIndex
import dev.locus.core.llm.RemoteModel
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ModelRetirements
import dev.locus.core.model.PickerChoice
import dev.locus.core.screenshot.ScreenshotTest
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The model browser's retirement labels (#781): retiring, switched off, and the catalogue's deprecated flag alone. */
class ModelBrowserRetirementTest : ScreenshotTest() {
    private val openAi = BrowserProvider("o", "OpenAI", "https://api.openai.com/v1", ApiFormat.OPENAI_RESPONSES, "gpt-6.2-sol")
    private val models = listOf(
        RemoteModel("gpt-6.2-sol", "GPT-6.2 Sol", contextWindow = 400_000, tools = true),
        RemoteModel("gpt-4o", "GPT-4o", contextWindow = 128_000, tools = true),
        RemoteModel("gpt-5", "GPT-5", contextWindow = 400_000, tools = true),
        RemoteModel("gpt-4-turbo", "GPT-4 Turbo", contextWindow = 128_000, tools = true),
    )
    private val catalog = ModelCatalogIndex(mapOf("openai" to CatalogProvider(models = mapOf("gpt-4-turbo" to CatalogModel(deprecated = true)))))
    private val now = Instant.parse("2026-12-22T00:00:00Z")

    @Test
    fun `rows carry the label their retirement gives them`() {
        val rows = browserRows(models, PickerChoice(all = true), openAi.default) { id ->
            RetirementLabel.of(ModelRetirements.status(openAi.format, openAi.baseUrl, id, now), catalog.lookup(openAi.baseUrl, openAi.format, id)?.deprecated)
        }.associateBy { it.id }
        assertEquals(RetirementLabel.Retiring(LocalDate.parse("2027-01-14")), rows.getValue("gpt-4o").retirement)
        assertEquals(RetirementLabel.SwitchedOff, rows.getValue("gpt-5").retirement)
        assertEquals(RetirementLabel.BeingRetired, rows.getValue("gpt-4-turbo").retirement)
        assertNull(rows.getValue("gpt-6.2-sol").retirement)
    }

    @Composable
    private fun sheet() = ModelBrowserSheet(openAi, ModelList.Loaded(models), PickerChoice(all = true), catalog, onChange = {}, onRetry = {}, onDismiss = {}, now = now)

    @Test
    fun browser() = snap("model-browser-retirement", heightDp = 1000) { sheet() }
}
