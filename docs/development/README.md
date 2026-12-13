# 开发入口

Minecraft Agent 由 Rust MCP 服务和安装在游戏客户端的 Fabric Mod 组成。单人游戏还在同一进程中运行内置服务器，方块变化、伤害与暂停确认都涉及服务端线程。[项目 README](../../README.md) 给出支持的版本和最简构建步骤，本机实例路径见工作区的 `docs/local.md`。

## 从脚本到游戏输入

| 要改什么 | 代码入口和职责 |
| --- | --- |
| 语法、变量和文件导入 | [解析器](../../src/parser.rs)读取输入行、块和函数。[表达式解析](../../src/parser/expressions.rs)处理运算，[导入加载器](../../src/parser/imports.rs)解析相对路径并绑定整次提交的名字。 |
| 编译与工具接口 | [Script::compile](../../src/keyboard.rs)生成带源位置的指令，长等待保留为一个区段。[MCP 入口](../../src/bin/minecraft-mcp.rs)读取工具参数、检查 Mod 握手能力、编码指令并组装工具结果。 |
| 接收提交、暂停和恢复 | [GameBridge](../../mod/src/main/java/mcagent/GameBridge.java)串行接入本机套接字请求。[Playback](../../mod/src/main/java/mcagent/Playback.java)在游戏线程校验并接收提交，驱动逐拍派发、暂停确认与渲染。 |
| 队列与作用域 | [InputQueue](../../mod/src/main/java/mcagent/InputQueue.java)保存每次提交的剩余指令、调用栈、异步结果与监听，在输入边界交付完成通知并合并下一拍的输入。[ScriptValues](../../mod/src/main/java/mcagent/ScriptValues.java)负责值与表达式求值。 |
| 键盘与鼠标 | [KeyDispatch](../../mod/src/main/java/mcagent/KeyDispatch.java)通过原版键盘处理器派发物理键，并为已获得焦点的输入框提交字符。[MouseDispatch](../../mod/src/main/java/mcagent/MouseDispatch.java)在指令生效时换算坐标与转角，[Movement](../../mod/src/main/java/mcagent/Movement.java)逐拍合成位移。 |
| 截图与录制 | [RecordingCapture](../../mod/src/main/java/mcagent/RecordingCapture.java)在游戏线程按输入拍安排取帧，把同一画面的保存请求交给后台线程。[RecordingSheet](../../mod/src/main/java/mcagent/RecordingSheet.java)抽取带拍号的缩略图，[FrameFiles](../../mod/src/main/java/mcagent/FrameFiles.java)编码 PNG 并替换目标文件。 |
| 实时视频 | [VideoCapture](../../mod/src/main/java/mcagent/VideoCapture.java)在渲染后发起至多一个在途读回。[VideoRecorder](../../mod/src/main/java/mcagent/VideoRecorder.java)按单调时钟安排帧，后台队列最多保存三个待编码画面。[VideoEncoder](../../mod/src/main/java/mcagent/VideoEncoder.java)负责 FFmpeg 探测、管道、超时和原子替换。 |
| 事件与世界切换 | [游戏注入点](../../mod/src/main/java/mcagent/mixin/)观察原版事件。[ServerActionEvents](../../mod/src/main/java/mcagent/ServerActionEvents.java)发送服务端动作信息，[EventJournal](../../mod/src/main/java/mcagent/EventJournal.java)按工具调用记录已命中的监听。[WorldOpenTransition](../../mod/src/main/java/mcagent/WorldOpenTransition.java)跟踪打开存档的回调，[WorldTransition](../../mod/src/main/java/mcagent/WorldTransition.java)将切换结果归给发起请求。 |
| 只读查询与标点 | [GameInspection](../../mod/src/main/java/mcagent/GameInspection.java)在一次绘制结束后采样玩家与原版准星目标。Rust 侧分别处理[游戏状态](../../src/bin/minecraft-mcp/game_state.rs)、[输入队列快照的分页和导出](../../src/bin/minecraft-mcp/queue.rs)、[截图缓存与瞄准转角](../../src/bin/minecraft-mcp/hints.rs)。 |

修改脚本指令时，沿解析、编译、游戏端校验和执行这条路径核对。静态错误须在接收新块、恢复世界前报告，包括未调用的函数和被导入文件的演示入口。依赖变量或游戏现场的输入在派发该拍前校验。[输入脚本参考](../input-script/README.md)给出用户可依赖的语义。

Rust 库还提供固定拍键盘预览。复用一个 `Keyboard` 可跨块保留键盘状态，`try_play` 返回逐拍的按下、释放和保持集合。预览跳过零拍控制，把鼠标等待视为空闲。带变量、函数或控制流的脚本需要游戏端执行，`try_play` 会返回错误。

## 核对游戏接口与验证

核对目标实例的版本 JSON 和同名游戏 JAR。26.3 的 JAR 保留了类名和方法名，可以查看字节码以定位原版调用顺序。将 `MC_JAR` 设为该 JAR 的绝对路径后运行：

```sh
javap -p -c -classpath "$MC_JAR" net.minecraft.client.Minecraft
javap -p -c -classpath "$MC_JAR" net.minecraft.client.gui.Gui
javap -p -c -classpath "$MC_JAR" net.minecraft.client.server.IntegratedServer
```

验证暂停和输入时，在客户端核对界面和实际键鼠事件，在内置服务器核对世界时间、实体或容器状态，再核对 MCP 收到的结果。连接配置、停止帧的同步顺序、测试命令和产物位置见[游戏连接与验证](keyboard-bridge.md)。
