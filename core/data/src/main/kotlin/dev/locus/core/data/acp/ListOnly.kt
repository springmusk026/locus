package dev.locus.core.data.acp

/** The host of a run that only lists sessions ([ExternalAgents.previousSessions]): it shows nothing and allows nothing. */
internal object ListOnly : AcpClientHost {
    override fun onUpdate(sessionId: String, update: AcpUpdate) = Unit
    override suspend fun requestPermission(request: AcpPermissionRequest): String? = null
    override suspend fun readTextFile(sessionId: String, path: String, line: Int?, limit: Int?): String =
        throw AcpException(AcpException.METHOD_NOT_FOUND, "Method not found: fs/read_text_file")
    override suspend fun writeTextFile(sessionId: String, path: String, content: String) =
        throw AcpException(AcpException.METHOD_NOT_FOUND, "Method not found: fs/write_text_file")
}
