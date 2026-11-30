package com.aicove.feature.agent.domain.workflow

import com.aicove.feature.agent.domain.tool.ToolResult
import com.aicove.feature.agent.presentation.AgentAttachment
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

internal fun extractAttachments(result: ToolResult, executionTargetKey: String?): List<AgentAttachment> {
    val data = (result as? ToolResult.Success)?.data as? JsonObject ?: return emptyList()
    val files = data["files"] as? JsonArray ?: return emptyList()
    val attachments = files.mapNotNull { elem ->
        val obj = elem as? JsonObject ?: return@mapNotNull null
        val path = obj["path"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        val localPath = obj["local_path"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: path.substringAfterLast('/')
        val mimeType = obj["mime_type"]?.jsonPrimitive?.contentOrNull ?: "application/octet-stream"
        AgentAttachment(
            fileName = name,
            containerPath = path,
            localPath = localPath,
            mimeType = mimeType,
            sizeBytes = obj["size_bytes"]?.jsonPrimitive?.longOrNull ?: 0L,
            isImage = obj["is_image"]?.jsonPrimitive?.booleanOrNull ?: mimeType.startsWith("image/"),
            executionTargetKey = executionTargetKey
        )
    }
    return if (attachments.size == files.size) attachments else emptyList()
}
