package com.aicove.feature.agent.presentation.component

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.aicove.core.lifecycle.ActiveExecutionTarget
import com.aicove.core.util.ImageDownscaler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@Stable
internal class PendingAttachmentController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val copyUri: suspend (Uri, Boolean) -> UploadedWorkspaceFile,
    private val withTarget: suspend (ActiveExecutionTarget, suspend () -> Unit) -> Unit
) {
    private var buckets by mutableStateOf<Map<AttachmentOwnerKey, List<PendingUploadAttachment>>>(emptyMap())
    private var uploadingCounts by mutableStateOf<Map<AttachmentOwnerKey, Int>>(emptyMap())
    private val jobs = mutableMapOf<AttachmentOwnerKey, MutableSet<Job>>()
    private val uploadMutex = Mutex()

    fun attachments(owner: AttachmentOwnerKey): List<PendingUploadAttachment> = buckets[owner].orEmpty()

    fun uploadingCount(owner: AttachmentOwnerKey): Int = uploadingCounts[owner] ?: 0

    fun remove(owner: AttachmentOwnerKey, index: Int) {
        buckets = buckets + (owner to attachments(owner).filterIndexed { i, _ -> i != index })
    }

    fun replace(owner: AttachmentOwnerKey, attachments: List<PendingUploadAttachment>) {
        buckets = buckets + (owner to attachments)
    }

    fun clear(owner: AttachmentOwnerKey) {
        buckets = buckets - owner
    }

    fun cancel(owner: AttachmentOwnerKey): Boolean {
        val active = jobs[owner].orEmpty().filter { it.isActive }
        active.forEach { it.cancel() }
        return active.isNotEmpty()
    }

    fun cancelOwner(owner: AttachmentOwnerKey) {
        jobs[owner].orEmpty().forEach { it.cancel() }
    }

    fun upload(owner: AttachmentOwnerKey, target: ActiveExecutionTarget, uris: List<Uri>, images: Boolean) {
        if (uris.isEmpty()) return
        lateinit var job: Job
        job = scope.launch(start = CoroutineStart.LAZY) {
            var successCount = 0
            var skipped = 0
            val failures = mutableListOf<String>()
            try {
                withTarget(target) {
                    uploadMutex.withLock {
                        val existingCount = attachments(owner).size
                        if (!hasAttachmentSlots(existingCount)) {
                            skipped = uris.size
                            return@withLock
                        }
                        val selected = selectedAttachments(uris, existingCount)
                        skipped = uris.size - selected.size
                        uploadingCounts = uploadingCounts + (owner to selected.size)
                        try {
                            selected.forEach { uri ->
                                runCatching {
                                    copyUri(uri, images)
                                }.onSuccess { uploaded ->
                                    buckets = buckets + (owner to (attachments(owner) + uploaded.toPendingAttachment(target.identity.key)))
                                    successCount++
                                }.onFailure { failure ->
                                    if (failure is CancellationException) throw failure
                                    failures += failure.message ?: uploadFallbackError(context)
                                }
                            }
                        } finally {
                            uploadingCounts = uploadingCounts - owner
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                failures += failure.message ?: uploadFallbackError(context)
            } finally {
                jobs[owner]?.remove(job)
                if (jobs[owner].isNullOrEmpty()) jobs.remove(owner)
            }
            if (skipped == uris.size && successCount == 0 && failures.isEmpty()) {
                Toast.makeText(context, maxAttachmentMessage(context, MAX_PENDING_ATTACHMENTS), Toast.LENGTH_SHORT).show()
                return@launch
            }
            if (successCount == 0 && failures.isNotEmpty()) {
                Toast.makeText(context, failures.first(), Toast.LENGTH_LONG).show()
            } else if (skipped > 0 || failures.isNotEmpty()) {
                Toast.makeText(context, partialUploadMessage(context, successCount), Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(context, uploadSuccessMessage(context, successCount), Toast.LENGTH_SHORT).show()
            }
        }
        jobs.getOrPut(owner) { linkedSetOf() }.add(job)
        job.start()
    }
}
