package com.aicove.feature.agent.domain.tool.root

import com.aicove.feature.agent.domain.permission.ShellCommandParser

/**
 * Root 命令安全闸门：以 uid 0 在**设备**上执行前的最后一道硬拦截。
 *
 * 与容器里的 `Bash` 不同，这里的命令直接作用于用户手机的系统分区与存储；一旦写坏分区表、
 * 刷坏 boot、或误删系统目录，损失不可逆（轻则开不了机、重则变砖）。因此本闸门**只认代码**，
 * 不依赖提示词劝说，也不受 AUTO 模式影响。
 *
 * 设计原则（按优先级）：
 * 1. **白名单**：AI 只能执行首 token 在 [ALLOWED_COMMANDS] 内的命令（只读调试、只读过滤）；
 * 2. **黑名单**：即使白名单内，仍逐条检查不可逆动作（删系统/刷机/写块设备/进刷机模式/清数据）；
 * 3. **拼接拦截**：命令替换、eval、管道进 shell 一律拒——它们能让上面的静态判定失效；普通管道按段审核；
 * 4. **Root 文件写硬拒**：暂不允许通过 shell 写任何文件，避免符号链接或挂载别名让词面暂存路径越界；
 * 5. **无解锁口**：不存在 allowUnsafe 之类的参数；文件写入与不可逆设备操作交由用户在容器终端手动完成。
 *
 * 纯字符串逻辑、无 IO，便于单测与逐条 review。
 */
internal enum class RootCommandClassification {
    READ_ONLY,
    STATE_CHANGE,
    HARD_DENY
}

object RootCommandGuard {

    /** 设备上不允许被命令写入/删除的系统面（命中即拒）。含 /data 下的系统级存储（删除等同恢复出厂的一部分）。 */
    private val PROTECTED_PATHS = listOf(
        "/system", "/vendor", "/product", "/system_ext", "/odm",
        "/boot", "/recovery", "/init_boot", "/dtbo", "/vbmeta",
        "/persist", "/efs", "/firmware", "/modem", "/modemst1", "/modemst2",
        "/dev/block", "/dev/mtd", "/proc", "/sys", "/metadata",
        "/data/system", "/data/property", "/data/adb"
    )

    /** 用户数据根：只对「整树删除」生效（子路径照常放行），见 [isWholeTreeDataRoot]。 */
    private val WHOLE_TREE_DATA_ROOTS = listOf("/data", "/sdcard", "/storage", "/mnt")

    /** 直接写块设备 / 分区表 / 刷机的工具：这些命令写错一个字节就是变砖。 */
    private val FLASH_TOOLS = listOf(
        "fastboot", "flash_image", "flash_erase", "mkfs", "mke2fs", "make_ext4fs",
        "tune2fs", "fdisk", "sgdisk", "parted"
    )

    /** 会清掉数据或进特殊刷机模式的命令。 */
    private val DESTRUCTIVE_KEYWORDS = listOf(
        "MASTER_CLEAR", "--wipe_data", "wipe_data", "wipe_cache", "factory_reset"
    )

    private val REBOOT_TARGETS = listOf("bootloader", "fastboot", "edl", "recovery", "recovery-mode")

    /**
     * 默认放行的命令**首 token**（只读调试与只读过滤）。
     *
     * 不在名单里的命令默认拒绝且**无解锁口**（不存在 allowUnsafe 之类参数）——AI 默认只能做只读/调试类的事；能写文件的操作必须由用户在容器终端手动完成。
     *
     * 维护注意：新增条目必须是「只读或只读过滤」的命令首 token；任何写能力都必须有独立且可验证的安全 API，不能靠路径白名单放行。
     * （改系统设置、装应用、service call 等）一律不进名单。首 token 进名单**不**等于整条放行：`settings`/`cmd`/`pm`
     * 只放只读子命令，`service`/`wm`/`am`/`logcat`/`mount` 另有子命令判定，见 [decideSegment]。
     */
    private val ALLOWED_COMMANDS = setOf(
        // 只读系统信息
        "dumpsys", "getprop", "ls", "cat", "ps", "pidof", "top", "df", "du", "stat",
        "id", "date", "uptime", "uname", "whoami", "logcat", "service",
        // 输入注入与取帧（虚拟屏自动化测试用）；settings/cmd 另按只读子命令放行
        "input", "screencap", "wm", "settings", "cmd",
        // 应用信息与控制（不改系统分区）
        "pm", "am", "monkey",
        // 其它只读工具
        "netstat", "ifconfig", "ip", "mount", "free", "md5sum", "sha256sum",
        // 只读过滤：查日志/查报错必须有管道过滤，否则大输出只能被截断
        "grep", "head", "tail", "wc", "sort", "uniq", "cut", "tr", "sed", "find",
        // 只读：查文件/查环境常用，不写任何东西
        "readlink", "realpath", "file", "which", "type", "env", "printenv",
        "hostname", "groups", "echo", "printf", "expr", "seq", "basename", "dirname",
        "xxd", "od", "strings", "nl", "tac", "paste", "join", "comm",
        "diff", "cmp", "cksum", "sum", "factor", "zcat"
    )

    /** 只允许读的 `settings` 子命令；写子命令一律不在默认白名单。 */
    private val SETTINGS_READ_ONLY = listOf("settings get", "settings list")

    /**
     * 只允许读的 `cmd` 子命令。
     *
     * `cmd` 是分发器：`cmd package clear` 抹掉应用数据、`cmd notification post` 发通知、
     * `cmd wifi set-wifi-enabled` 改开关——写子命令一律不在默认白名单（维护时只加读类前缀）。
     *
     * `cmd window` 不在这张表里：它与 `wm` 是同一批窗口管理命令，`cmd window size 1080x1920`
     * 同样会持久改写显示配置，因此交给 [decideWindow] 逐个子命令判定。
     *
     * 同一服务的读/写两种子命令共用同一个词根时（`cmd uimode night` 查询 vs `night yes` 写入）
     * 无法用前缀区分，改由 [CMD_QUERY_ONLY_SERVICES] 与 [CMD_QUERY_EXACT] 判定。
     */
    private val CMD_READ_ONLY = listOf(
        "cmd package list", "cmd package path", "cmd package dump", "cmd package query-",
        "cmd activity get-", "cmd activity dump ", "cmd activity lastanr",
        "cmd activity stack list", "cmd activity task list", "cmd activity package",
        "cmd overlay list",
        "cmd wifi status", "cmd wifi list-", "cmd notification list", "cmd notification get-",
        "cmd stats print", "cmd stats read", "cmd deviceidle get",
        "cmd user list", "cmd dpm list",
        "cmd netpolicy list", "cmd shortcut get-", "cmd lock_settings get-",
        "cmd bluetooth_manager get-"
    )

    /**
     * `cmd` 里「裸调用与 `help` 只打印、再带一个取值才写」的服务。
     *
     * 这几条以前按前缀放行整段，等于把写分支一起放行：`cmd power set-mode 2` 改电源模式、
     * `cmd uimode night yes` 改深色模式、`cmd webviewupdate set-webview-implementation` 换 WebView 实现、
     * `cmd deviceidle whitelist +pkg` 改电池白名单。与「只放明确只读子命令」相悖，改为只认裸调用与 `help`，
     * 真正的查询子命令另有 [CMD_QUERY_EXACT] 逐条列。
     */
    private val CMD_QUERY_ONLY_SERVICES = setOf(
        "power", "uimode", "thermalservice", "webviewupdate", "input_method", "deviceidle"
    )

    /** [CMD_QUERY_ONLY_SERVICES] 里「不带取值就是查询」的子命令；带上取值即写，不能按前缀放行。 */
    private val CMD_QUERY_EXACT = setOf(
        "cmd uimode night", "cmd uimode car", "cmd deviceidle whitelist"
    )

    /**
     * 只允许读的 `pm` 子命令：应用信息查询。
     *
     * `pm clear` / `pm uninstall` 会不可逆地抹掉应用数据，`pm install`/`enable`/`grant` 改写包状态，
     * 一律不在默认白名单——注释里写的就是「应用信息与控制（不改系统分区）」，读不到的子命令就该拒。
     */
    private val PM_READ_ONLY = listOf(
        "pm list", "pm path", "pm dump", "pm get-", "pm features", "pm query-", "pm resolve-activity"
    )

    /**
     * `wm` / `cmd window` 里 `size`、`density` 这类子命令：不带参数（或只带 `-d <displayId>`）时
     * 只打印当前值，带 `WxH` / 数值 / `reset` 才走 setForcedDisplaySize / setForcedDisplayDensity——
     * 那是持久改写，重启后仍然生效，改错还会让界面点不到。
     */
    private val WINDOW_QUERY_SUBCOMMANDS = setOf("size", "density")

    /** `wm` / `cmd window` 里纯打印的子命令；带别的参数就可能是写分支，只放查询口径。 */
    private val WINDOW_READ_ONLY_SUBCOMMANDS = setOf(
        "get-ignore-orientation-request", "get-letterbox-style",
        "get-multi-window-config", "get-display-windowing-mode", "help"
    )

    /**
     * `am` 里会改变运行状态、但属常用调试手段的子命令：启动或停掉某个 app、发条广播看现象。
     *
     * 这类**不**直接拒——一刀切会把「启动/停掉目标 app 再观察」这条基本调试链砍掉；改为放行并在
     * 授权弹窗里标注（[advisory]），让用户点「允许」前知道它会改状态。
     */
    private val AM_STATE_CHANGING = setOf(
        "start", "start-activity", "startservice", "start-service",
        "stopservice", "stop-service", "broadcast", "force-stop",
        "kill", "kill-all", "send-trim-memory"
    )

    /** `am` 里纯打印的只读子命令。 */
    private val AM_READ_ONLY = setOf("help", "get-config", "get-current-user")

    /**
     * `am` 里能加载代码 / attach 进程 / 常驻不返回 / 改调试状态的子命令：连同拒绝理由一起列出来,
     * 好让模型看懂为什么被拒，而不是换条写法继续试。
     */
    private val AM_REJECTED_REASONS = mapOf(
        "instrument" to "会在目标进程里加载并执行 instrumentation 代码",
        "monitor" to "会常驻不返回，一直占住这条 root 通道",
        "dumpheap" to "会 attach 到目标进程并把堆转储成文件",
        "profile" to "会 attach 到目标进程并写采样文件",
        "set-debug-app" to "会把目标应用改成等待调试器，影响它的启动行为",
        "clear-debug-app" to "会改目标应用的调试状态"
    )

    /** find 里会写文件或执行命令的谓词，一律拒绝。 */
    private val FIND_WRITE_PREDICATES = setOf(
        "-delete", "-exec", "-execdir", "-ok", "-okdir",
        "-fprint", "-fprintf", "-fls", "-fprint0"
    )

    /** sed 只放行「行号/范围 + p」的静默打印脚本，堵住 w/e/r/s 等写分支。 */
    private val SED_SAFE_SCRIPT = Regex("^[0-9,$;!~* ]*p$")
    private val SORT_STDOUT_FLAGS = Regex("-[bdfghinrsu]+")

    data class Rejection(val reason: String)

    /** 单段判定结果：放行，或拒绝（[reason] 为空表示由调用方给通用文案）。 */
    private class Decision(val allowed: Boolean, val reason: String? = null)

    /** 段分隔符：`;`、`&&`、`||`、`|`、换行。 */

    /**
     * 命令是否**整条**都在默认白名单内：按 shell 引号语义拆分顶层命令，再逐段判定。
     *
     * 只看首个 token 是不够的：`ls ;pm clear com.foo`、`ls &&rm -rf /data/system` 会以 `ls`
     * 混过闸门，而后半段仍以 uid 0 执行。
     */
    fun isAllowlisted(command: String): Boolean =
        classify(command) != RootCommandClassification.HARD_DENY

    /**
     * 把命令归为只读、已审状态变更或硬拒绝。
     *
     * 先经过同一安全检查和子命令白名单，再做分类，避免分类结果把执行闸门拒绝的命令标成可执行。
     * 复合写入、混合类别命令和无法完整判定的写法一律硬拒绝。
     */
    internal fun classify(command: String): RootCommandClassification {
        if (check(command) != null) return RootCommandClassification.HARD_DENY

        val segments = splitSegments(command)
        if (segments.isEmpty() || segments.any { !isSegmentAllowlisted(it) }) {
            return RootCommandClassification.HARD_DENY
        }

        val kinds = segments.map { classifySegment(it) }.distinct()
        if (kinds.size != 1) return RootCommandClassification.HARD_DENY
        val kind = kinds.single()
        if (segments.size > 1 && kind != RootCommandClassification.READ_ONLY) {
            return RootCommandClassification.HARD_DENY
        }
        return kind
    }

    private fun classifySegment(segment: String): RootCommandClassification {
        val tokens = ShellCommandParser.analyze(segment).segments.singleOrNull()?.map { it.lowercase() }
            ?: return RootCommandClassification.HARD_DENY
        val head = tokens.firstOrNull() ?: return RootCommandClassification.HARD_DENY
        if (head == "input" ||
            (head == "am" && tokens.getOrNull(1)?.let { it in AM_STATE_CHANGING } == true) ||
            (head == "ip" && tokens.drop(1).any { it in setOf("add", "del", "delete", "change", "replace", "flush", "set", "up", "down") }) ||
            (head == "ifconfig" && tokens.drop(1).size > 1)
        ) {
            return RootCommandClassification.STATE_CHANGE
        }
        return RootCommandClassification.READ_ONLY
    }

    /**
     * 首 token 在白名单内、但子命令越权时的**具体**拒绝原因；null 表示没有这类拒绝。
     *
     * 与 [isAllowlisted] 共用 [splitSegments] 与 [decideSegment]：子命令约束必须落在拼接拆分之后，
     * 否则 `ls ;service call ...` 能借前半段混过判定。首 token 不在白名单的段不产生原因，
     * 由调用方给通用文案。
     */
    fun rejectionReason(command: String): String? {
        check(command)?.let { return it.reason }
        for (segment in splitSegments(command)) {
            decideSegment(segment).reason?.let { return it }
        }
        return if (classify(command) == RootCommandClassification.HARD_DENY) {
            "拒绝执行：该命令无法通过只读或已评估状态变更规则的静态审核。"
        } else {
            null
        }
    }

    /**
     * 放行但会改变运行状态的命令（目前是 `am` 的写子命令）：上层把它并进授权弹窗文案。
     *
     * 这类命令是常用调试手段，不直接拒；但用户点「允许」前应当知道它不是只读查询。
     */
    fun advisory(command: String): String? = when (classify(command)) {
        RootCommandClassification.READ_ONLY, RootCommandClassification.HARD_DENY -> null
        RootCommandClassification.STATE_CHANGE ->
            "注意：该命令会改变设备运行状态或应用运行状态，执行前需要本次确认。"
    }

    private fun splitSegments(command: String): List<String> {
        val segments = mutableListOf<String>()
        val current = StringBuilder()
        var quote: Char? = null
        var index = 0
        while (index < command.length) {
            val char = command[index]
            when (quote) {
                '\'' -> {
                    current.append(char)
                    if (char == '\'') quote = null
                    index++
                }
                '"' -> {
                    current.append(char)
                    when {
                        char == '\\' && index + 1 < command.length -> {
                            current.append(command[index + 1])
                            index += 2
                        }
                        char == '"' -> { quote = null; index++ }
                        else -> index++
                    }
                }
                else -> when {
                    char == '\\' && index + 1 < command.length -> {
                        current.append(char).append(command[index + 1])
                        index += 2
                    }
                    char == '\'' || char == '"' -> {
                        quote = char
                        current.append(char)
                        index++
                    }
                    char == ';' || char == '|' || char == '&' || char == '\n' -> {
                        current.toString().trim().takeIf { it.isNotEmpty() }?.let(segments::add)
                        current.setLength(0)
                        index++
                    }
                    else -> {
                        current.append(char)
                        index++
                    }
                }
            }
        }
        current.toString().trim().takeIf { it.isNotEmpty() }?.let(segments::add)
        return segments
    }

    /** 单段判定：首 token 在名单内，且该命令的子命令（有约束的）也在放行面内。 */
    private fun isSegmentAllowlisted(segment: String): Boolean = decideSegment(segment).allowed

    private fun matchesPrefix(tokens: List<String>, prefix: String): Boolean {
        val command = tokens.joinToString(" ")
        return if (prefix.endsWith('-')) command.startsWith(prefix) else command == prefix || command.startsWith("$prefix ")
    }

    /**
     * 一行（已拆段、已归一化的）命令的放行判定。
     *
     * 只有首 token 进 [ALLOWED_COMMANDS] 是不够的：`service call` 能调任意 binder、`wm size WxH`
     * 会持久改显示配置、`monkey` 能向任意 app 灌事件。因此每类有写能力的命令按「已知安全才放行」
     * 逐个子命令判定，拒绝时带上可读原因（[Decision.reason]）。
     */
    private fun decideSegment(segment: String): Decision {
        val parsed = ShellCommandParser.analyze(segment)
        if (!parsed.analyzable) return Decision(false, "拒绝执行：命令参数无法可靠静态解析。")
        val tokens = parsed.segments.singleOrNull()?.map { it.lowercase() } ?: return Decision(false)
        val first = tokens.firstOrNull() ?: return Decision(false)
        if (first !in ALLOWED_COMMANDS) return Decision(false)
        if (first in setOf("find", "logcat", "sed", "sort", "uniq") && hasUnquotedShellExpansion(segment, rejectGlob = true)) {
            return Decision(false, "拒绝执行：`$first` 不允许 shell 通配符参数，以免路径展开改变只读解析。")
        }
        if (first == "hostname") {
            return if (tokens.size == 1) Decision(true) else Decision(false, "拒绝执行：`hostname` 只允许无参数查询，设置主机名不可执行。")
        }
        return when (first) {
            "settings" -> Decision(SETTINGS_READ_ONLY.any { matchesPrefix(tokens, it) })
            "cmd" -> decideCmd(segment)
            "pm" -> Decision(PM_READ_ONLY.any { matchesPrefix(tokens, it) })
            "wm" -> decideWindow("wm", tokens.drop(1))
            "service" -> decideService(tokens)
            "logcat" -> {
                if (hasUnquotedShellExpansion(segment, rejectGlob = true)) {
                    return Decision(false, "拒绝执行：`logcat` 不允许 shell 展开参数。")
                }
                decideLogcat(tokens)
            }
            "sed" -> decideSed(tokens)
            "mount" -> decideMount(tokens)
            "am" -> decideAm(tokens)
            "dumpsys" -> Decision(tokens.size <= 2)
            "screencap" -> decideScreencap(tokens)
            "date" -> Decision(tokens.size == 1)
            "ip" -> decideIp(tokens)
            "ifconfig" -> decideIfconfig(tokens)
            "xxd" -> decideXxd(tokens)
            "env", "printenv" -> Decision(false)
            "grep", "head", "tail", "wc", "sort", "cut", "tr" -> decideFilter(tokens)
            "uniq" -> decideUniq(tokens)
            "find" -> decideFind(tokens)
            "monkey" -> Decision(
                false,
                "拒绝执行：`monkey` 会向任意应用灌入随机事件（等价于脚本化点击/输入，且不区分目标），已拦截。" +
                    "界面自动化请用 `input`（可按 `input -d <displayId> ...` 指定显示屏）。"
            )
            else -> Decision(true)
        }
    }

    /**
     * `cmd` 逐个子命令判定：`cmd window` 交给 [decideWindow]（与 `wm` 是同一批窗口管理命令），
     * 其余按 [CMD_READ_ONLY] 的只读前缀放行。
     */
    private fun decideCmd(segment: String): Decision {
        val tokens = ShellCommandParser.analyze(segment).segments.singleOrNull()?.map { it.lowercase() }
            ?: return Decision(false)
        if (tokens.getOrNull(1) == "window") return decideWindow("cmd window", tokens.drop(2))
        if (tokens.getOrNull(1) == "activity" && tokens.getOrNull(2) == "dumpheap") {
            return Decision(false, "拒绝执行：`cmd activity dumpheap` 会 attach 到目标进程并写出堆转储文件，已拦截。")
        }
        val segment = tokens.joinToString(" ")
        if (segment in CMD_QUERY_EXACT) return Decision(true)
        val service = tokens.getOrNull(1)
        if (service in CMD_QUERY_ONLY_SERVICES) {
            val isBareQuery = tokens.size == 2
            val isHelp = tokens.size == 3 && tokens[2] == "help"
            if (isBareQuery || isHelp) return Decision(true)
            return Decision(
                false,
                "拒绝执行：`cmd $service` 只放行不带参数的查询与 `help`（`$segment` 会改写系统状态），已拦截。" +
                    "看当前状态用 `cmd $service` 或 `dumpsys`，改状态请让用户在终端执行。"
            )
        }
        return Decision(CMD_READ_ONLY.any { segment.startsWith(it) })
    }

    /**
     * `wm` 与 `cmd window` 共用这套判定：两者是同一批窗口管理命令，只收紧 `wm` 而继续放行
     * `cmd window` 等于没收紧（`cmd window size 1080x1920` 同样会持久改写显示配置）。
     *
     * [label] 只用于错误文案，让模型看到的拒绝理由和它实际写的那条命令对得上。
     */
    private fun decideWindow(label: String, args: List<String>): Decision {
        val sub = args.firstOrNull()
            ?: return Decision(
                false,
                "拒绝执行：`$label` 需要子命令；只放行只读查询（如 `$label size`、`$label density`），" +
                    "改显示配置请让用户在终端执行。"
            )
        val rest = args.drop(1)
        return when {
            sub in WINDOW_QUERY_SUBCOMMANDS -> {
                if (isDisplayQueryOnly(rest)) {
                    Decision(true)
                } else {
                    Decision(
                        false,
                        "拒绝执行：`$label $sub ${rest.joinToString(" ")}` 会持久改写显示配置" +
                            "（改错后界面可能无法操作，重启后仍然生效），已拦截。" +
                            "只放行不带参数的查询 `$label $sub`；要改请让用户在终端执行。"
                    )
                }
            }
            sub in WINDOW_READ_ONLY_SUBCOMMANDS -> {
                val allowed = if (sub == "help") rest.isEmpty() else isDisplayQueryOnly(rest)
                if (allowed) {
                    Decision(true)
                } else {
                    Decision(false, "拒绝执行：`$label $sub` 只放行不带参数或仅带 `-d <displayId>` 的查询。")
                }
            }
            else -> Decision(
                false,
                "拒绝执行：`$label $sub` 不在只读白名单内（只放行 `size`/`density` 的参数查询与 `get-*` 查询）；" +
                    "看显示屏参数请用 `dumpsys display`，改配置请让用户在终端执行。"
            )
        }
    }

    /** 只带显示屏选择参数（`-d <id>`，`density` 另支持 `-u <uniqueId>`）时仍是查询，不是改写。 */
    private fun isDisplayQueryOnly(rest: List<String>): Boolean {
        if (rest.isEmpty()) return true
        if (rest.size != 2) return false
        return when (rest[0]) {
            "-d" -> rest[1].all { it.isDigit() }
            "-u" -> rest[1].isNotEmpty()
            else -> false
        }
    }

    /**
     * 只读过滤命令：允许从 stdin 读（管道场景），绝对路径参数只允许读取非受保护路径。
     *
     * 这条是「查日志/查报错」的关键：没有它，`logcat -d` 的大输出只能整套回传，
     * 再被 BoundedOutput 截成头尾，真正的异常常常正好被截掉。
     */
    private fun decideFilter(tokens: List<String>): Decision {
        val head = tokens.first()
        val args = tokens.drop(1)
        if (head == "tail" && args.any { it == "-f" || it == "-F" || it.startsWith("--follow") }) {
            return Decision(
                false,
                "拒绝执行：`tail -f` 会常驻不返回并占住 root 通道；请用 `tail -n <行数>` 取完即退。"
            )
        }
        if (args.any { it.contains("..") }) {
            return Decision(false, "拒绝执行：路径不允许包含 `..`，请使用明确路径。")
        }
        // 只读命令可以读取现有私有数据路径；文件内容读取本身不写入设备。Root shell 文件写入当前整体关闭。
        val absolute = args.filter { it.startsWith("/") }
        val bad = absolute.firstOrNull { !isReadableSource(it) }
        if (bad != null) {
            return Decision(
                false,
                "拒绝执行：`$head` 不能读取根目录或受保护系统路径；`$bad` 不允许。" +
                    "普通路径（应用数据、日志、用户文件）可以读。"
            )
        }
        if (head == "sort" && args.any { it.startsWith('-') && it != "-" && it != "--" && !SORT_STDOUT_FLAGS.matches(it) }) {
            return Decision(false, "拒绝执行：`sort` 只允许输出到 stdout 的简单选项（如 `-n`、`-r`、`-u`）。")
        }
        return Decision(true)
    }

    /** `uniq` 只读单个输入文件到 stdout；其它形式都视为写入尝试并拒绝。 */
    private fun decideUniq(tokens: List<String>): Decision {
        val args = tokens.drop(1)
        val allowedFlags = setOf("-c", "-d", "-u")
        if (args.any { it.startsWith("-") && it !in allowedFlags }) return Decision(false)
        val paths = args.filterNot { it.startsWith("-") }
        if (paths.size > 1) return Decision(false, "拒绝执行：Root shell 文件写入已关闭；`uniq` 输出文件不可用。")
        return Decision(true)
    }

    /** `sed` 只放行 `-n` + 行号/范围 + `p`，堵住 `-i`、`s///w`、`e`、`r` 等写分支。 */
    private fun decideSed(tokens: List<String>): Decision {
        val args = tokens.drop(1)
        val quiet = args.firstOrNull() == "-n" || args.firstOrNull() == "--quiet"
        if (!quiet) {
            return Decision(false, "拒绝执行：`sed` 只放行 `-n` 静默打印，不支持 `-i` 或写文件。")
        }
        val script = args.getOrNull(1)?.trim('\'', '"') ?: return Decision(false, "拒绝执行：`sed -n` 缺少脚本。")
        if (!SED_SAFE_SCRIPT.matches(script)) {
            return Decision(false, "拒绝执行：`sed` 只放行行号/范围加 `p` 的打印脚本，避免 `s///w`、`e`、`r` 等写分支。")
        }
        val remaining = args.drop(2)
        if (remaining.any { it.startsWith("-") }) {
            return Decision(false, "拒绝执行：`sed` 参数包含未允许的选项，避免原地写入或命令扩展。")
        }
        val files = remaining
        if (files.any { it.contains("..") }) {
            return Decision(false, "拒绝执行：`sed` 的文件路径不允许包含 `..`。")
        }
        // 与其它只读命令一致：可以读任意非受保护路径（写分支已被 -n + 打印脚本堵死）。
        val bad = files.filter { it.startsWith("/") }.firstOrNull { !isReadableSource(it) }
        if (bad != null) {
            return Decision(false, "拒绝执行：`sed` 不能读取根目录或受保护系统路径；`$bad` 不允许。")
        }
        return Decision(true)
    }

    /**
     * `find` 只读：不允许 `-delete`/`-exec` 等写谓词。
     *
     * 路径范围比其他只读命令宽（可搜整个 /data 与 /storage），因为它不读文件内容、
     * 只列名字，而「在应用数据目录里找某个文件」正是最常见的用法。
     * 写谓词堵住后，find 本身不会修改任何东西。
     */
    private fun decideFind(tokens: List<String>): Decision {
        val args = tokens.drop(1)
        val writePredicate = args.firstOrNull { it in FIND_WRITE_PREDICATES }
        if (writePredicate != null) {
            return Decision(false, "拒绝执行：`find $writePredicate` 会写文件或执行命令，已拦截。")
        }
        val paths = args.takeWhile { !it.startsWith("-") }
        if (paths.isEmpty()) {
            return Decision(false, "拒绝执行：`find` 必须指定起始路径，例如 `find /data/data -name '*.log'`。")
        }
        // 只禁「往上跳」与根目录本身：/data、/storage 这类整棵树的只读检索是常见需求。
        val bad = paths.firstOrNull { it.contains("..") || it == "/" }
        if (bad != null) {
            return Decision(false, "拒绝执行：`find` 的起始路径不允许包含 `..` 或根目录；`$bad` 不允许。")
        }
        return Decision(true)
    }

    /**
     * 可读路径判定：非根目录、不含 `..`、不碰受保护系统路径。
     *
     * 不禁通配符（`*` / `?`）：shell 会在执行前把它们展开，静态判定看不到真实路径；这里只允许读取非受保护路径。
     */
    private fun isReadableSource(raw: String): Boolean {
        val path = raw.trim().trim('"', '\'').lowercase()
        if (!path.startsWith("/") || path == "/" || path.contains("..")) return false
        return PROTECTED_PATHS.none { path == it || path.startsWith("$it/") }
    }

    /** `screencap` 只能输出到 stdout；出现文件目标时硬拒。 */
    private fun decideScreencap(tokens: List<String>): Decision {
        val args = tokens.drop(1)
        var index = 0
        var target: String? = null
        while (index < args.size) {
            when (val token = args[index]) {
                "-p" -> index++
                "-d" -> {
                    val displayId = args.getOrNull(index + 1)
                    if (displayId == null || displayId.isEmpty() || !displayId.all { it.isDigit() }) {
                        return Decision(false, "拒绝执行：`screencap -d` 需要显示屏编号。")
                    }
                    index += 2
                }
                else -> {
                    if (token.startsWith("-") || target != null) {
                        return Decision(false, "拒绝执行：`screencap` 只支持已评估选项与单个输出目标。")
                    }
                    target = token.trim('"')
                    index++
                }
            }
        }
        if (target == null) return Decision(true)
        return Decision(false, "拒绝执行：Root shell 文件写入已关闭；请改用容器截屏或文件工具。")
    }

    /** `ip` 只允许已知的查询和单条状态变更子命令。 */
    private fun decideIp(tokens: List<String>): Decision {
        val args = tokens.drop(1)
        if (args.isEmpty()) return Decision(true)
        val verbs = setOf("address", "addr", "link", "route", "rule", "neighbour", "neighbor", "neigh")
        if (args.first().removePrefix("-") !in verbs) return Decision(false)
        val writeVerbs = setOf("add", "del", "delete", "change", "replace", "flush", "set", "up", "down")
        val actions = args.drop(1).filter { it in writeVerbs }
        if (actions.size > 1) return Decision(false, "拒绝执行：`ip` 一次只能包含一个已识别的状态变更动作。")
        val readVerbs = setOf("show", "list", "get")
        val hasQuery = args.drop(1).any { it in readVerbs }
        val hasWrite = actions.isNotEmpty()
        if (!hasQuery && !hasWrite && args.size > 1) {
            return Decision(false, "拒绝执行：`ip` 子命令参数无法判定为只读查询或单一状态变更。")
        }
        return Decision(true)
    }

    /** `ifconfig` 查询或单条接口设置；状态变更仍需 Root 工具的逐次确认。 */
    private fun decideIfconfig(tokens: List<String>): Decision {
        val args = tokens.drop(1)
        if (args.isEmpty() || args == listOf("-a")) return Decision(true)
        if (args.size == 1 && !args.first().startsWith("-")) return Decision(true)
        if (args.first().startsWith("-") || args.drop(1).any { it.startsWith("-") }) return Decision(false)
        val writeVerbs = setOf("up", "down", "add", "del", "delete", "netmask", "broadcast", "pointopoint", "mtu")
        if (args.drop(1).count { it in writeVerbs } > 1) return Decision(false)
        return Decision(true)
    }

    /** `xxd` 不允许反向解码或把输出写入指定文件。 */
    private fun decideXxd(tokens: List<String>): Decision {
        val args = tokens.drop(1)
        return if (args.any { it == "-r" || it == "--revert" } || args.count { !it.startsWith("-") } > 1) {
            Decision(false, "拒绝执行：`xxd` 只允许只读查看，不允许反向解码或指定输出文件。")
        } else {
            Decision(true)
        }
    }

    /**
     * `service` 只放 `list`（列出已注册的系统服务）。
     *
     * `service call` 能直接调用任意系统 binder 的任意方法——等于把整个系统服务面交给 AI，一律拒。
     */
    private fun decideService(tokens: List<String>): Decision {
        val sub = tokens.getOrNull(1)
        if (sub == "list" && tokens.size == 2) return Decision(true)
        if (sub == "call") {
            return Decision(
                false,
                "拒绝执行：`service call` 能直接调用任意系统 binder 的任意方法（写面覆盖整个系统服务），已拦截。" +
                    "查有哪些服务用 `service list`，看某个服务的实现细节用 `dumpsys <service>`。"
            )
        }
        return Decision(
            false,
            "拒绝执行：`service` 只放行 `service list`（列已注册服务），其余子命令不自动执行。"
        )
    }

    /**
     * `logcat` 必须带 `-d` 或 `-t`：两者都是取完即退出。
     *
     * 不带的话会一直输出到工具超时，日志无界；`-c` 清空缓冲、`-g`/`-G` 读写缓冲大小，属于写操作。
     */
    private fun decideLogcat(tokens: List<String>): Decision {
        val args = tokens.drop(1)
        var hasBoundedOutput = false
        var index = 0
        while (index < args.size) {
            when {
                args[index] == "-d" -> {
                    hasBoundedOutput = true
                    index++
                }
                args[index] == "-t" -> {
                    val count = args.getOrNull(index + 1)
                    if (count == null || count.toIntOrNull()?.let { it > 0 } != true) {
                        return Decision(false, "拒绝执行：`logcat -t` 需要正整数行数。")
                    }
                    hasBoundedOutput = true
                    index += 2
                }
                args[index].startsWith("--pid=") && args[index].removePrefix("--pid=").toIntOrNull() != null -> index++
                else -> return Decision(
                    false,
                    "拒绝执行：`logcat` 只放行 `-d`、`-t <行数>` 与 `--pid=<pid>` 查询参数。"
                )
            }
        }
        if (hasBoundedOutput) return Decision(true)
        return Decision(
            false,
            "拒绝执行：`logcat` 必须带 `-d` 或 `-t <行数>`（取完即退出），否则会持续输出到超时、日志无界；" +
                "例如 `logcat -d -t 200`。"
        )
    }

    /**
     * `mount` 只放行「列挂载点」：不带参数、`-l`/`-h`，或按类型过滤的 `-t <type>`。
     *
     * 带 `-o remount,rw` 会把系统分区重新挂成可写——那是后续所有系统改写的入口；带设备/挂载点参数
     * 则是真的执行挂载。两者都改设备状态，因此只放行「不带参数」「`-l`/`-h`」「`-t <type>`」三种写法。
     */
    private fun decideMount(tokens: List<String>): Decision {
        val args = tokens.drop(1)
        val listsOnly = args.isEmpty() || args.all { it == "-l" || it == "-h" || it == "--help" }
        val typeFilter = args.size == 2 && args[0] == "-t"
        if (listsOnly || typeFilter) return Decision(true)
        return Decision(
            false,
            "拒绝执行：`mount` 只放行列挂载点的用法（`mount`、`mount -l`、`mount -t <type>`）；" +
                "带其它参数会改写挂载状态（如 `mount -o remount,rw /system` 会把系统分区挂成可写），已拦截。"
        )
    }

    /**
     * `am` 逐个子命令判定：
     * - 只读（`help`/`get-config`、`stack list`/`task list`）放行；
     * - 会改运行状态但属常用调试手段的（[AM_STATE_CHANGING]）放行，由 [advisory] 在弹窗里标注；
     * - 能加载代码、attach 进程、常驻不退出、改调试状态的（[AM_REJECTED_REASONS]）拒绝；
     * - 其余未评估的子命令一律拒绝（「已知安全才放行」）。
     */
    private fun decideAm(tokens: List<String>): Decision {
        val sub = tokens.getOrNull(1)
            ?: return Decision(
                false,
                "拒绝执行：`am` 需要子命令（只读查询如 `am stack list`；启动/停止应用如 `am start`）。"
            )
        if (sub in AM_STATE_CHANGING) return Decision(true)
        if (sub in AM_READ_ONLY) return Decision(tokens.size == 2)
        if (sub == "stack" || sub == "task") {
            return if (tokens.getOrNull(2) == "list" && tokens.size == 3) {
                Decision(true)
            } else {
                Decision(false, "拒绝执行：`am $sub` 只放行只读的 `am $sub list`。")
            }
        }
        AM_REJECTED_REASONS[sub]?.let { why ->
            return Decision(false, "拒绝执行：`am $sub` $why，已拦截。")
        }
        return Decision(
            false,
            "拒绝执行：`am $sub` 不在已评估的白名单内（放行 start/startservice/stopservice/broadcast/" +
                "force-stop/kill/kill-all/send-trim-memory 与只读的 stack list/task list/get-config/help）。"
        )
    }

    /**
     * 拒绝会改变 shell 参数向量的未引用展开、通配符、转义和注释构造；敏感解析器可额外拒绝通配符。
     */
    private fun hasUnquotedShellExpansion(command: String, rejectGlob: Boolean = false): Boolean {
        var quote: Char? = null
        var index = 0
        while (index < command.length) {
            val char = command[index]
            when (quote) {
                '\'' -> {
                    if (char == '\'') quote = null
                    index++
                }
                '"' -> {
                    when (char) {
                        '\\' -> index = (index + 2).coerceAtMost(command.length)
                        '"' -> { quote = null; index++ }
                        '$' -> {
                            val next = command.getOrNull(index + 1)
                            if (next == null || next == '(' || next == '{' || next.isLetterOrDigit() || next in "?_@*#!-\$") return true
                            index++
                        }
                        else -> index++
                    }
                }
                else -> {
                    when (char) {
                        '\\' -> return true
                        '\'', '"' -> { quote = char; index++ }
                        '$' -> {
                            val next = command.getOrNull(index + 1)
                            if (next == null || next == '(' || next == '{' || next == '\'' || next == '"' || next.isLetterOrDigit() || next in "?_@*#!-\$") return true
                            index++
                        }
                        '{', '}' -> return true
                        '*', '?', '[' -> {
                            if (rejectGlob) return true
                            index++
                        }
                        else -> index++
                    }
                }
            }
        }
        return false
    }

    private fun hasUnquotedSingleAmpersand(command: String): Boolean {
        var quote: Char? = null
        var index = 0
        while (index < command.length) {
            val char = command[index]
            when (quote) {
                '\'' -> {
                    if (char == '\'') quote = null
                    index++
                }
                '"' -> {
                    when (char) {
                        '\\' -> index = (index + 2).coerceAtMost(command.length)
                        '"' -> {
                            quote = null
                            index++
                        }
                        '$' -> return true
                        else -> index++
                    }
                }
                else -> {
                    when (char) {
                        '\\' -> index = (index + 2).coerceAtMost(command.length)
                        '\'', '"' -> {
                            quote = char
                            index++
                        }
                        '&' -> {
                            if (command.getOrNull(index + 1) == '&') {
                                if (command.getOrNull(index + 2) == '>') return true
                                index += 2
                            } else {
                                return true
                            }
                        }
                        else -> index++
                    }
                }
            }
        }
        return false
    }

    /**
     * 深度检查命令是否触发硬拒绝规则；null 只表示未命中这些规则，完整判定见 [classify]。
     *
     * 它负责拦截「首 token 看起来无害、但参数/写法危险」的情况（如 `ls` 后接管道、
     * `am` 带清数据广播等）。
     *
     * 拦截面：
     * 1. 递归删除根目录 / 受保护系统目录；
     * 2. 写块设备（`dd of=/dev/block/...`）、刷机/格式化工具；
     * 3. 重定向、`cp`/`mv`/`chmod`/`chown`/`rm` 触碰受保护路径；
     * 4. 进 bootloader / EDL / recovery，或清数据（`MASTER_CLEAR` 等）；
     * 5. 命令替换 / eval / 管道进 shell——静态判定失效，一律拒；
     * 6. 文件写入、`find` 写谓词、`sort` 文件输出，以及无法可靠识别选项的写法。
     */
    fun check(command: String): Rejection? {
        if (command.isNotBlank() && hasUnquotedShellExpansion(command)) {
            return Rejection("拒绝执行：Root 命令包含 shell 变量展开，无法确认实际参数，已拦截。")
        }
        if (command.isNotBlank() && hasUnquotedSingleAmpersand(command)) {
            return Rejection("拒绝执行：未引用的单独 `&` 可能触发后台执行或重定向，无法静态判定，已拦截。")
        }
        val normalized = command.replace(Regex("\\s+"), " ").trim()
        if (normalized.isEmpty()) return null
        // IRIDIS 借鉴：命令过长可能藏恶意 payload，2000 字符是合理上限
        if (normalized.length > 2000) {
            return Rejection("拒绝执行：命令过长（${normalized.length} 字符），上限 2000 字符。拆分多步执行。")
        }
        val lower = normalized.lowercase()

        // IRIDIS 借鉴：`~` 展开会指向用户主目录，可能绕过路径限制
        if (Regex("(^|[\\s;&|])[^;|&\\s]*~[^;|&\\s]*").containsMatchIn(normalized)) {
            return Rejection("拒绝执行：命令包含 `~` 用户目录展开，无法静态判定实际路径，已拦截。请用绝对路径。")
        }

        // 1) 递归删除根目录或受保护路径
        if (Regex("(^|[\\s;&|])rm\\s+(-[a-z]*[rf][a-z]*\\s+)+").containsMatchIn(lower)) {
            val targets = extractTargetsAfter(lower, "rm")
            if (targets.any { isRootOrProtected(it) }) {
                return Rejection(
                    "拒绝执行：不允许以 root 递归删除根目录或系统分区目录（${targets.first { isRootOrProtected(it) }}）。" +
                        "如需清理普通数据，请指定具体的数据目录（如 /sdcard 下的路径）。"
                )
            }
        }

        // 2) 刷机 / 格式化 / 写块设备
        FLASH_TOOLS.firstOrNull { lower.contains(it) }?.let { tool ->
            return Rejection(
                "拒绝执行：`$tool` 属于分区/刷机级操作，风险不可逆（可能变砖）。" +
                    "调试系统请改用只读命令（dumpsys/getprop/ls），需要刷机请在电脑上用官方工具手动完成。"
            )
        }
        if (Regex("(^|[\\s;&|])dd\\s").containsMatchIn(lower) && Regex("of=/dev/(block|mtd)").containsMatchIn(lower)) {
            return Rejection("拒绝执行：`dd` 写入块设备会直接改分区数据，风险不可逆，已拦截。")
        }

        // 3) 写系统分区：重定向 / 常见写工具触碰受保护路径
        if (Regex(">>?\\s*/(system|vendor|product|system_ext|odm|boot|recovery|init_boot|dtbo|vbmeta|persist|efs|firmware|modem|dev/block|proc|sys|metadata)\\b")
                .containsMatchIn(lower)
        ) {
            return Rejection("拒绝执行：不允许向系统分区/受保护目录重定向写入，已拦截。")
        }
        val writeVerbs = listOf("cp", "mv", "chmod", "chown", "chgrp", "rm", "mkdir", "touch", "ln", "install", "dd")
        if (writeVerbs.any { Regex("(^|[\\s;&|])$it\\s").containsMatchIn(lower) }) {
            val hit = PROTECTED_PATHS.firstOrNull { path ->
                Regex("(^|[\\s;&|=])${Regex.escape(path)}(/|\\s|$)").containsMatchIn(lower)
            }
            if (hit != null) {
                return Rejection(
                    "拒绝执行：写操作触碰受保护路径 `$hit`（系统分区/引导/基带等），已拦截。" +
                        "只读查看没问题，但不允许改动。"
                )
            }
        }

        // 4) 刷机模式与清数据
        if (Regex("(^|[\\s;&|])reboot\\s+(${REBOOT_TARGETS.joinToString("|")})").containsMatchIn(lower)) {
            return Rejection("拒绝执行：`reboot bootloader/fastboot/edl/recovery` 会进入刷机/恢复模式，已拦截（普通重启请让用户手动操作）。")
        }
        val shellResolvedDestructiveKeyword = ShellCommandParser.analyze(normalized).segments
            .flatten()
            .any { token -> DESTRUCTIVE_KEYWORDS.any { token.contains(it, ignoreCase = true) } }
        if (lower.contains("fastboot") || DESTRUCTIVE_KEYWORDS.any { lower.contains(it.lowercase()) } ||
            shellResolvedDestructiveKeyword
        ) {
            return Rejection("拒绝执行：该命令涉及刷机模式或清除设备数据，风险不可逆，已拦截。")
        }
        // 解析引号拼接后的 token 再查危险词，防止 MASTER_CLEAR 被拆成多个 shell 片段后绕过硬拒。

        // 5) 命令拼接/替换/管道进 shell：静态拦不了里面藏什么，一律拒绝
        //    （否则 `rm -rf $(echo /system)` 这类写法能绕过上面的路径判定）。
        if (Regex("\\$\\(").containsMatchIn(normalized) || normalized.contains('`') ||
            Regex("(^|[\\s;&|])(eval|exec)\\s").containsMatchIn(lower) ||
            Regex("\\|\\s*(sh|bash|ash|busybox)\\b").containsMatchIn(lower)
        ) {
            return Rejection(
                "拒绝执行：命令包含命令替换 / eval / 管道进 shell，无法静态判定其实际作用，已拦截。" +
                    "请改写成不依赖拼接的单条命令。"
            )
        }

        // 6) 所有 shell 重定向都拒绝：Shell 写入目标无法靠词面验证约束到安全目录。
        if (normalized.contains('>') || normalized.contains('<')) {
            return Rejection("拒绝执行：Root shell 重定向已关闭，避免符号链接或挂载别名绕过路径边界。")
        }

        return null
    }

    private fun extractTargetsAfter(command: String, verb: String): List<String> {
        val index = command.indexOf(verb)
        if (index < 0) return emptyList()
        return command.substring(index + verb.length)
            .split(' ')
            .map { it.trim().trim('"', '\'') }
            .filter { it.isNotEmpty() && !it.startsWith("-") }
    }

    private fun isRootOrProtected(target: String): Boolean {
        if (target == "/" || target == "/*" || target == "/*/") return true
        if (isWholeTreeDataRoot(target)) return true
        return PROTECTED_PATHS.any { path ->
            target == path || target.startsWith("$path/") || target.startsWith("$path/*")
        }
    }

    /**
     * 整树删除用户数据根（`rm -rf /data`、`rm -rf /sdcard` 及其整树通配形式）会一次抹掉全部照片与文件，
     * 不可逆。
     *
     * 只拦「整棵树」这一种写法：`rm -rf /sdcard/Download/x` 这类子树仍放行，否则正常清理都用不了。
     */
    private fun isWholeTreeDataRoot(target: String): Boolean =
        WHOLE_TREE_DATA_ROOTS.any { root -> target == root || target == "$root/" || target == "$root/*" }
}
