# 游戏连接、停止帧与实机验证

## 配置套接字与鼠标限速

通常按[编译、安装和连接](../../README.md#编译和安装)设置 HMCL 实例和 Codex。Mod 仅在游戏进程收到 `MINECRAFT_AGENT_SOCKET` 时启动输入服务。每个实例使用独立的 Unix 套接字，MCP 和游戏必须使用同一地址。

也可以完全退出 HMCL，在 Linux 桌面的终端中设置变量后启动，让游戏继承该值：

```sh
export MINECRAFT_AGENT_SOCKET="${XDG_RUNTIME_DIR:?}/minecraft-agent.sock"
echo "$MINECRAFT_AGENT_SOCKET"
hmcl
```

手动配置 Codex 时，将 `command` 换成 MCP 可执行文件的绝对路径，将套接字换成上一步输出的实际路径。可选的 `MINECRAFT_AGENT_MOUSE_MAX_SPEED` 设置所有移动叠加后的[合速度上限](../input-script/mouse.md#并发等待与段尾)，单位为 px/tick，默认 50，取有限正数。

```toml
[mcp_servers.minecraft]
command = "/absolute/project/target/release/minecraft-mcp"

[mcp_servers.minecraft.env]
MINECRAFT_AGENT_SOCKET = "/run/user/1000/minecraft-agent.sock"
MINECRAFT_AGENT_MOUSE_MAX_SPEED = "50"
```

- **找不到套接字**。在实例的 `logs/latest.log` 中找 `Input bridge listening on`，核对游戏实际监听的路径和 MCP 配置。如果日志报告绑定失败，检查父目录是否可写、地址是否已被占用。异常退出留下同名套接字时，可为双方换一个新地址。
- **提示缺少 Mod 能力**。更新目标实例的 Mod JAR 并重启游戏。MCP 在发送输入前根据脚本检查握手能力，事件还要核对 Mod 公布的事件名。校验入口是 [check_game_support](../../src/bin/minecraft-mcp.rs)。
- **执行中断开连接**。游戏会清理被中断会话的输入，已经走过的拍仍然有效。重新连接后先查 [inspect_game](../inspect-game.md) 和 [inspect_input](../input-script/inspect.md)，确认现场再提交动作。
- **旧版 MCP 被快捷键中断**。旧版 MCP 按拍发送目标键集合，快捷键中断时可能无法区分该块新按下的临时键和显式键。需要恢复时可用新版 MCP 提交 `CLEAR` 丢弃旧块，此前已确认的显式按住状态保留。

## 一次停止如何返回

游戏端持有输入队列、键鼠状态和未完成的移动。更换 MCP 进程后仍可从同一游戏实例继续。脚本到达停止边界时，MCP 调用需要等到相应的画面可以观察：

1. [Playback](../../mod/src/main/java/mcagent/Playback.java) 停止派发后续输入。在需要暂停的单人世界中，内置服务器确认已暂停，同步当前容器槽位、玩家生命和食物状态，随后在同一连接上发送带本次标记的包。
2. 客户端处理标记以及排在它前面的更新，再完成一帧渲染。此时游戏内的左上角显示暂停图标。标题页直接使用新的界面帧；原版已暂停的界面沿用其自身显示。已对局域网开放的世界和远程多人世界不支持此输入接口。
3. 最终停止帧封存本次调用的[事件记录](../input-script/events.md#停止结果)。需要图片时从这一帧读回像素，在后台编码 PNG；自动返图和同边界的显式保存使用同一份 PNG。[FrameFiles](../../mod/src/main/java/mcagent/FrameFiles.java)负责编码和写盘。关闭自动返图且无需保存文件时，仍等待相同的停止边界。
4. MCP 将状态作为文本返回，需要返图时附 MCP 的 `image` 内容块，并缓存原图与同帧的相机信息，供 [cursor_hint](../input-script/cursor-hint.md) 使用。

停止帧反映玩家当时能看到的位置，实体插值和异步区块渲染仍按原版行为进行。单独调用 `inspect_game` 时，游戏端直接在绘制后采样当前客户端状态，世界保持查询前的运行或暂停状态。保存退出可能清空原版客户端的待执行任务，握手和画面查询因而也在过渡帧处理。脚本触发切换时的清理范围、确认界面与超时结果见[进入存档与保存退出](../input-script/pause.md#进入存档与保存退出)。

暂停图标的源文件是 [pause.svg](../../mod/art/pause.svg)。修改后在仓库根目录运行 `rsvg-convert -o mod/src/main/resources/mcagent/pause.png mod/art/pause.svg` 更新游戏纹理。

## 视频录制的暂停边界

握手中的 `input_video` 只表示 Mod 能处理视频指令。间隔求值为 0 时，`InputQueue` 保存启动命令的执行位置，让 `Playback` 等待首帧和后台编码器启动。成功后继续同一输入边界，失败时按原提交报告错误。[视频录制参考](../input-script/timing.md#按现实时间录制视频)给出 FFmpeg 配置和返回字段。

普通采样由 [ClientLoop](../../mod/src/main/java/mcagent/mixin/ClientLoop.java) 在原版绘制后触发，避免走每张拼图采样都需要的暂停确认。结束录制时再取确认帧，按取帧时间结束视频。切换存档时先清理旧输入，录制继续到返回目标画面或过渡画面。检查视频错误时同时核对 `capture_error` 和 PNG，视频写入失败时仍可能有可用的停止图。

## 验证改动

在项目根目录运行 Rust 测试和静态检查。离线执行需要先按 README 构建一次，或预先缓存锁文件中的依赖。

```sh
cargo test --locked --offline
cargo clippy --locked --offline --all-targets -- -D warnings
```

[实机测试入口](../../tests/game/run.py)需要已下载游戏库和资源的 Fabric 实例、Python Pillow、可用的图形桌面与本机套接字权限。让测试窗口获得焦点，文本输入用例按美式英语键盘布局核对。将下面的路径换成目标实例的版本 JSON：

```sh
python3 tests/game/run.py /absolute/game-root/versions/26.3-Fabric/26.3-Fabric.json
```

测试在 `.tmp/` 创建独立游戏目录和存档，编译正式 Mod 和测试观察 Mod，并通过正式 Rust MCP 发起调用。观察端记录原版实际接收的键鼠事件、玩家输入与服务端状态；测试端核对 MCP 返回的状态和图片。失败时在命令开头打印的目录里查看 `console.log` 和对应步骤的 PNG。

可在上述命令末尾添加以下一个选项：

| 选项 | 验证范围 |
| --- | --- |
| `--control-flow` | 分支、循环、监听作用域、暂停恢复与共享零拍额度 |
| `--input-values` | 变量、事件值、跨拍赋值、日志与错误后保留的输入 |
| `--recording` | 录制采样和文件写入、动态路径、限拍停止、旧队列与手动续跑 |
| `--async-calls` | 异步调用的同拍键盘输入、完成监听、队列快照及暂停恢复 |
| `--world-transitions` | 创建、保存退出、重开存档与需要用户选择的界面 |
| `--transition-delays` | 存档切换，并延迟服务器启动和停止以验证取消、超时与过渡帧 |
| `--codex` | 在常规测试中加入独立 Codex CLI 会话，让模型根据 MCP 图片标点、瞄准并观察结果。需要已配置的 CLI 和模型访问权限，可通过 `MINECRAFT_AGENT_CODEX_MODEL` 指定模型，记录在测试目录的 `codex-mouse/` 下 |

在命令前设置 `MINECRAFT_AGENT_TEST_VIDEO=1` 可加入视频验收，需要 `PATH` 中有带 libx264 的 `ffmpeg` 及 `ffprobe`。配合 `--recording` 验证编码、持续推进的服务器时间、错误恢复和末帧。配合 `--world-transitions` 验证切换期间的录制。设置 `MINECRAFT_AGENT_TEST_VIDEO=missing` 并使用 `--recording` 时，测试实例会指定不存在的编码器路径，验证依赖检查时机和队列保留。
