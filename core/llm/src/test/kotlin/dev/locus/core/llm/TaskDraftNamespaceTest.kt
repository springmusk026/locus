package dev.locus.core.llm

import dev.locus.core.model.ProviderDrafts
import dev.locus.core.model.TaskDrafts
import kotlin.test.Test
import kotlin.test.assertEquals

/** task_draft on OpenAI's hosted tool search: no new namespace, and the connector line the model sees up front doesn't change. */
class TaskDraftNamespaceTest {
    @Test
    fun `task_draft joins the connector namespace without changing its description`() {
        assertEquals("connector", OpenAiResponsesModel.namespaceOf(TaskDrafts.TOOL))
        assertEquals(
            OpenAiResponsesModel.namespaceDescription("connector", listOf("connector_create", ProviderDrafts.TOOL)),
            OpenAiResponsesModel.namespaceDescription("connector", listOf("connector_create", ProviderDrafts.TOOL, TaskDrafts.TOOL)),
        )
    }
}
