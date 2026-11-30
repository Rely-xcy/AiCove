package com.aicove.feature.agent.presentation.component

import androidx.compose.ui.graphics.ImageBitmap
import com.aicove.core.lifecycle.ActiveExecutionTarget
import com.aicove.core.ui.ImageSource
import com.aicove.core.ui.ImageViewerRequest
import com.aicove.core.ui.decodeSampledBitmap
import com.aicove.core.util.FileLogger
import com.aicove.feature.agent.presentation.AgentAttachment
import java.io.File
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val TAG = "ChatImageLoader"

/**
 * 聊天区图片加载器：把 [ImageSource] 落成位图交给全屏查看器。全项目只有这一份解码策略。
 *
 * [ImageSource.ContainerPath] 经 [FileAccessProvider.copyToLocal] 落到宿主文件 —— 本地 PRoot 模式
 * 只是路径映射、不产生拷贝；远程 SSH 模式会把文件 base64 拉回来写进临时文件。
 */
internal suspend fun copyTargetBoundImageSource(
    source: ImageSource.ContainerPath,
    activeTarget: ActiveExecutionTarget?,
    copyToLocal: suspend (ActiveExecutionTarget, String) -> File?
): File? {
    val expected = source.expectedTargetKey ?: return null
    val target = activeTarget?.takeIf { it.identity.key == expected } ?: return null
    return copyToLocal(target, source.path)
}

internal fun isMarkdownContainerImageAllowed(): Boolean = false

internal fun imageSourceLogLabel(source: ImageSource): String = when (source) {
    is ImageSource.LocalFile -> "local-file"
    is ImageSource.ContainerPath -> "container-path"
    is ImageSource.Base64 -> "base64"
}

internal fun chatImageLoader(
    maxEdge: Int,
    maxPixels: Long,
    activeTarget: () -> ActiveExecutionTarget? = { null },
    copyToLocal: suspend (ActiveExecutionTarget, String) -> File? = { _, _ -> null }
): suspend (ImageSource) -> ImageBitmap? = { source ->
    withContext(Dispatchers.IO) {
        try {
            when (source) {
                is ImageSource.LocalFile ->
                    decodeExistingFile(File(source.path), maxEdge, maxPixels)

                is ImageSource.ContainerPath ->
                    copyTargetBoundImageSource(source, activeTarget(), copyToLocal)
                        ?.let { decodeExistingFile(it, maxEdge, maxPixels) }

                is ImageSource.Base64 ->
                    decodeSampledBitmap(Base64.getDecoder().decode(source.data), maxEdge, maxPixels)
            }
        } catch (e: Exception) {
            FileLogger.w(TAG, "图片加载失败 source=${imageSourceLogLabel(source)}", e)
            null
        }
    }
}

private fun decodeExistingFile(file: File, maxEdge: Int, maxPixels: Long): ImageBitmap? {
    if (!file.isFile || file.length() <= 0L) return null
    return decodeSampledBitmap(file.absolutePath, maxEdge, maxPixels)
}

/**
 * 待发送图片附件的查看请求。
 *
 * `localPath` 优先、base64 兜底：`decodeByteArray` 要完整 byte[] 常驻，加上本来就压在内存里的
 * base64 字符串（UTF-16 实占两倍），一张 5MB 的图瞬时要多吃十几 MB；从磁盘解码没这份开销。
 */
internal fun PendingUploadAttachment.toViewerRequest(): ImageViewerRequest = ImageViewerRequest(
    sources = listOfNotNull(
        localPath.takeIf { it.isNotBlank() }?.let { ImageSource.LocalFile(it) },
        image?.base64Data?.takeIf { it.isNotBlank() }?.let { ImageSource.Base64(it) }
    ),
    title = fileName
)

/**
 * 已发送附件的查看请求。历史附件没有本地副本时不从当前工作区按容器路径重新解析。
 */
internal fun AgentAttachment.toViewerRequest(): ImageViewerRequest = ImageViewerRequest(
    sources = listOfNotNull(
        localPath.takeIf { it.isNotBlank() }?.let { ImageSource.LocalFile(it) }
    ),
    title = fileName
)

/**
 * Markdown 内嵌图片的查看请求：link 就是 AI 视角的容器路径。
 *
 * 库把 alt 直接交给 Image 当 contentDescription，不经过 transformer，所以这里拿不到它，
 * 退而取路径末段的文件名当标题。
 */
internal fun markdownViewerRequest(link: String): ImageViewerRequest = ImageViewerRequest(
    sources = emptyList(),
    title = link.trimEnd('/').substringAfterLast('/')
)
