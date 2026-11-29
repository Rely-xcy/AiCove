package com.aicove.feature.workspace.data.repository

import com.aicove.core.lifecycle.ExecutionBackend
import com.aicove.core.lifecycle.ExecutionTargetIdentity
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.UUID

internal object WorkspaceExecutionIdentity {
    fun local(noBackupDir: File, profileId: String, physicalRoot: String): ExecutionTargetIdentity {
        val marker = File(noBackupDir, "execution-installation-id").toPath()
        if (!Files.exists(marker)) {
            Files.write(marker, UUID.randomUUID().toString().toByteArray(Charsets.US_ASCII), StandardOpenOption.CREATE_NEW)
        }
        val installId = UUID.fromString(String(Files.readAllBytes(marker), Charsets.US_ASCII)).toString()
        require(profileId.isNotBlank())
        return identity(ExecutionBackend.LOCAL, physicalRoot, installId, profileId)
    }

    fun remote(profileId: String, connectionId: String, fingerprint: String, host: String, port: Int,
               username: String, physicalRoot: String): ExecutionTargetIdentity {
        val recordId = UUID.fromString(connectionId).toString()
        require(recordId.equals(connectionId, ignoreCase = true) && profileId.isNotBlank() &&
            fingerprint.startsWith("SHA256:") && host.isNotBlank() && port in 1..65535 && username.isNotBlank())
        return identity(ExecutionBackend.SSH, physicalRoot, profileId, recordId, fingerprint,
            host, port.toString(), username)
    }

    private fun identity(backend: ExecutionBackend, path: String, vararg components: String): ExecutionTargetIdentity {
        require(path.startsWith('/') && path.none { it == '\u0000' || it == '\n' || it == '\r' })
        val digest = MessageDigest.getInstance("SHA-256")
        for (part in listOf(backend.name, path) + components) {
            val bytes = part.toByteArray(Charsets.UTF_8)
            digest.update(bytes.size.toString().toByteArray(Charsets.US_ASCII))
            digest.update(':'.code.toByte())
            digest.update(bytes)
        }
        val key = digest.digest().joinToString("") { "%02x".format(it) }
        return ExecutionTargetIdentity("v1:$key", path, backend)
    }
}
