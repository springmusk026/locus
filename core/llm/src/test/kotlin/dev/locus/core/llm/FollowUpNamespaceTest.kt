package dev.locus.core.llm

import dev.locus.core.model.FollowUps
import dev.locus.core.model.TaskDrafts
import kotlin.test.Test
import kotlin.test.assertEquals

/** follow_up on OpenAI's hosted tool search: no new namespace, and the connector line the model sees up front doesn't change. */
class FollowUpNamespaceTest {
    @Test
    fun `follow_up joins the connector namespace without changing its description`() {
        assertEquals("connector", OpenAiResponsesModel.namespaceOf(FollowUps.TOOL))
        assertEquals(
            OpenAiResponsesModel.namespaceDescription("connector", listOf("connector_create", TaskDrafts.TOOL)),
            OpenAiResponsesModel.namespaceDescription("connector", listOf("connector_create", TaskDrafts.TOOL, FollowUps.TOOL)),
        )
    }
}
