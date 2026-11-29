package com.aicove.feature.agent.domain.container

internal fun buildRemoteWorkspaceCommand(workspacePath: String, command: String, failureMarker: String? = null): String {
    val failure = "echo 'Remote workspace is unavailable or has changed' >&2; " +
        failureMarker?.let { "printf '%s\\n' ${remoteShellQuote(it)}; " }.orEmpty() + "exit 1"
    if (!workspacePath.startsWith('/')) return failure
    val root = remoteShellQuote(workspacePath.trimEnd('/').ifEmpty { "/" })
    // cd -P anchors relative commands to the checked directory, not to the mutable alias.
    val guard = "cd -P $root && [ \"\$PWD\" = $root ] && [ . -ef \"\$HOME/workspace\" ] || { $failure; }"
    return if (command.isEmpty()) guard else "$guard\n$command"
}

internal fun buildRemoteWorkspaceSymlinkCommand(workspacePath: String): String =
    "if [ -d ~/workspace ] && [ ! -L ~/workspace ]; then echo skip; " +
        "else ln -sfn -- ${remoteShellQuote(workspacePath.trimEnd('/'))} ~/workspace 2>/dev/null && echo done; fi"

internal fun buildRemoteDocsPreparationCommand(destDir: String, subDirs: List<String>): String {
    val directories = (listOf(destDir) + subDirs.map { "$destDir/$it" }).joinToString(" ", transform = ::remoteShellQuote)
    return "mkdir -p -- $directories && find ${remoteShellQuote(destDir)} -type f -name '*.md' -delete"
}

internal fun buildRemoteFileWriteCommand(dest: String, content: String, privateFile: Boolean = false): String {
    val path = remoteShellQuote(dest)
    val write = "printf %s ${remoteShellQuote(content)} > $path"
    if (!privateFile) return write
    // umask 只影响新文件；已有文件须在截断前收紧权限，且不跟随符号链接写入。
    return "(umask 077 && [ ! -L $path ] && " +
        "{ [ ! -e $path ] || { [ -f $path ] && chmod 600 -- $path; }; } && $write)"
}

internal fun buildRemoteBuiltinFileCommand(dest: String, base64: String, executable: Boolean): String {
    val path = remoteShellQuote(dest)
    val chmod = if (executable) " && chmod +x -- $path" else ""
    return "if [ ! -e $path ]; then printf %s ${remoteShellQuote(base64)} | base64 -d > $path$chmod; fi"
}

internal fun buildRemoteRemoveCredentialCommand(aicodeDir: String): String {
    val paths = listOf("gitconfig", "gitconfig.credential", "git-credentials", "git-credential-aicode")
        .joinToString(" ") { remoteShellQuote("$aicodeDir/$it") }
    return "rm -f -- $paths"
}

internal fun buildRemoteGitConfig(workspaceRoot: String): String =
    "[include]\n    path = ~/.gitconfig\n" +
        "[includeIf ${gitConfigQuote("gitdir:${workspaceRoot.trimEnd('/')}/")}]\n" +
        "    path = ~/.aicove/gitconfig.credential\n"

internal fun buildRemoteCredentialConfig(aicodeDir: String): String =
    "[credential]\n    helper = ${gitConfigQuote("!AICOVE_CRED_NO_PROMPT=1 AICODE_CRED_NO_PROMPT=1 AICOVE_DIR=${remoteShellQuote(aicodeDir)} ${remoteShellQuote("$aicodeDir/git-credential-aicode")}")}\n"

internal fun remoteShellQuote(value: String): String =
    "'" + value.replace("'", "'\"'\"'") + "'"

private fun gitConfigQuote(value: String): String =
    "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\t", "\\t").replace("\b", "\\b") + "\""
