# Root 工具（设备 root 命令）

`Root` 是给 AI 的一个工具：**以设备 root（uid 0）身份在宿主 Android 系统上执行命令**。适合调试系统本身——查看窗口与显示（`dumpsys`）、模拟按键与点击（`input`）、截屏（`screencap`）、管理应用（`pm`/`am`）等。

## 与 Shizuku 工具的区别

| | `Shizuku` 工具 | `Root` 工具 |
| --- | --- | --- |
| 前提 | 安装并启动 Shizuku，且授权本应用 | 设备已 root（Magisk 等），`su` 可用 |
| 身份 | adb shell（uid 2000） | root（uid 0） |
| 能力 | `pm`/`am`/`cmd` 等常规系统命令 | 上面全部，另加只有 root 做得到的事：建交互式虚拟屏、读其它应用私有目录、`dumpsys`/`input`/`screencap` 全量 |
| 授权 | 每次调用弹窗，不可「始终允许」 | 只读可直接执行；状态变更与受控写入逐次弹窗，不可「始终允许」 |

两者互不影响：设备没 root 就继续用 Shizuku；有 root 时 `Root` 覆盖面更广。

## 怎么判断设备是否 root

「设置 → 软件权限 → 设备 root 通道」点一下即可——它在后台跑一次 `su -c id`，看能不能拿到 uid 0：

- **可用**：设备已 root，AI 的 `Root` 工具可用；
- **不可用**：没有可用的 `su`，`Root` 工具会直接返回失败原因（不会反复重试）。

## 权限与安全

- 明确的只读查询（包括读取其它应用私有目录）可直接执行；少量已评估的设备状态变更每次都必须由用户单独确认，不支持「始终允许」。Root shell 文件写入一律硬拒。
- Root shell 只允许只读诊断与已评估的设备状态变更；所有文件写入均硬拒。私有应用目录只读可查。
- 项目 / 全局授权规则中的 DENY 优先；AUTO 模式或通用「禁用安全拦截」设置不能放行 Root 文件写或不可逆操作。
- PLAN（计划）模式下禁止执行 Root 状态变更。文件写入、刷机/分区/格式化/清数据及硬件保护设置始终硬拒。

### 内置安全闸门（代码级，不靠劝说）

**只读命令可直接执行；少量已评估的设备状态变更需用户逐次授权；Root shell 文件写入一律硬拒**，而且**没有解锁参数**：

`dumpsys`、`getprop`、`ls`、`cat`、`ps`、`pidof`、`top`、`df`、`du`、`stat`、`id`、`date`、`uptime`、`uname`、`whoami`、`logcat`、`service`、`input`、`screencap`、`wm`、`settings get`、`pm`（列表/信息类）、`am`、`ip`、`mount`、`free` 等。

为了能真正查日志和报错，另放行只读过滤：`grep`、`head`、`tail`、`wc`、`sort`（仅允许显式只读短选项；未知选项与输出文件选项会硬拒）、`uniq`、`cut`、`tr`、`sed -n`（只认行号/范围 + `p`）、只读 `find`（拒绝 `-delete`/`-exec` 等写谓词）。例如 `logcat -d | grep -i exception`。

**Root 不能通过 shell 写文件**，包括重定向、建目录、复制/移动/删除/改权限、`sort -o`、`uniq` 文件输出和 `screencap` 文件输出。原因是 shell 校验只能看到路径字符串，无法可靠确认符号链接、挂载别名最终指向哪里。需要复制、保存日志或截图时，请改用容器文件工具、专用截图能力，或由你在容器终端手动执行。

白名单外的命令（包括改系统设置、装/卸/清应用、`service call`、`reboot` 等）会被直接拒绝，工具会回复原因并建议「让用户自己在终端执行」。另外，即使命令在白名单内，也会再过一道硬拦截：

| 拦截面 | 例子 |
| --- | --- |
| 递归删除根目录 / 系统分区 | `rm -rf /`、`rm -rf /system` |
| 刷机、分区、格式化 | `fastboot …`、`mkfs.ext4 …`、`parted …` |
| 直接写块设备 | `dd … of=/dev/block/…` |
| 向系统分区写入 | `echo x > /system/…`、`cp x /system/…` |
| Root shell 文件写入（任何路径都拒绝） | `ls > /data/system/out.txt`、`cp -n /data/anr/traces.txt /sdcard/Download/traces.txt`、`screencap -p /sdcard/Download/shot.png`、`logcat -d > /data/local/tmp/log.txt` |
| 进刷机 / 恢复模式、清数据 | `reboot bootloader/edl/recovery`、`MASTER_CLEAR` |
| 命令拼接 / 管道进 shell | `rm -rf $(echo /system)`、`… \| sh`、`eval …` |

简单说：**AI 用 root 可以进行只读诊断、少量已评估的状态变更和虚拟屏测试；不能通过 Root shell 写文件**。保存日志、复制或删除文件请用容器文件工具或由你在容器终端手动操作；不能改系统分区、装/卸应用、刷机或清数据。

## 使用示例

让 AI 去做这类事时它就会用 `Root`：

- 「用 root 看一下现在有几块显示屏」（`dumpsys display`）
- 「模拟按一下返回键」（`input keyevent KEYCODE_BACK`）
- 「查看当前屏幕」（使用应用的专用截图能力；Root shell 保存截图已禁用）
- 「把崩溃日志里带 Exception 的行找出来」（`logcat -d | grep -i exception`）
- 「读一下 ANR 日志」可用只读 Root 查看；要复制文件请在容器终端操作

虚拟屏功能（在你看不见的屏幕上自动测试 app）也依赖这条 root 通道，见[软件权限](/guide/app-permissions)里的〈虚拟屏 root 通道〉。
