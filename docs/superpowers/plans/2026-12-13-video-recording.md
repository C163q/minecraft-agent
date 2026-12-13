# 实时录制实施与验证

当前状态为已完成，共 4/4 项。独立审查提出的五个问题已复现并修正，完整回归通过，无剩余步骤或阻塞。

按[实时视频录制规格](../specs/2026-12-13-video-recording-design.md)，使用 `superpowers:executing-plans` 或 `superpowers:subagent-driven-development` 分项执行。Rust MCP 处理握手和结果，Java 25 Fabric Mod 管理录制和后台 FFmpeg。目标实例为 Minecraft 26.3、Fabric Loader 0.20.1。

## 全局约束和审查重点

- 只有实际进入零间隔录制才检查 FFmpeg 和 libx264。未运行的函数与跳过的分支不得启动进程。
- 使用单调时钟、30 FPS、H.264 无声 MP4 和不超过 1920×1080 的固定偶数画幅。窗口变更和编码落后不应改变速度。
- 取帧期间客户端和内置服务器继续运行。零拍启动失败时，同一边界排在后面的指令也不能提前生效。
- 同拍暂停、录制互斥和跨提交恢复沿用现有规则。文件写入失败保留原文件和可用的停止图。
- 切世界、断线和晚到的回调不能串到下一段视频。手动恢复也要清理编码进程。

## 任务

以下 Java 类位于 `mod/src/main/java/mcagent/`。实机命令中的 `$PROFILE` 为独立实例的版本 JSON。每项先用新增断言复现缺失行为，完成后复测并单独提交。

### Task 1

- [x] 在 `tests/queue/VideoRecorderTest.java` 验证合成首尾帧、重复帧、慢消费者、缩放、进程启动失败、超时和目标文件保留。实现 `VideoRecorder` 的启动、非阻塞提交带纳秒时间戳的帧、封装和取消，分离 `VideoEncoder` 进程管理。用 `javac --release 25` 与 `java -Djava.awt.headless=true` 运行测试，用 ffprobe 核对输出宽高、帧数和时间。

### Task 2

- [x] 给 `src/bin/minecraft-mcp.rs` 和 `tests/queue/InputQueueTest.java` 加用例，验证零间隔、动态间隔、旧版本、错误返图和启动失败的源行。修改 `GameBridge.java`、`InputValues.java`、`InputQueue.java` 和 MCP，增加 `input_video`、零拍启动等待和失败恢复。运行 `cargo test --locked --offline` 和队列测试，确认 `Wait(0)` 仍报错。

### Task 3

- [x] 在 `tests/game/recording.py` 与 `tests/game/run.py` 增加可选实机视频测试。把 `Playback.java`、`RecordingCapture.java`、`mixin/ClientLoop.java` 的启动、采样、停止与切换接入编码器，限制在途读回。用 `python3 tests/game/run.py "$PROFILE" --recording` 验证首尾、暂停、限拍、互斥、无返图和恢复。通过观察 Mod 核对服务端暂停次数与实际输入，检查 MCP 输出和解码画面。

### Task 4

- [x] 在 `tests/game/world_transitions.py` 对照切换后的画面。用缺失依赖和可用 FFmpeg 分别运行专项，运行完整实机套件、Rust 测试、格式及 Clippy 检查。同步 `README.md`、`docs/input-script/timing.md` 和开发文档，按规范归档任务文档，核对本地链接并合并。

## 验证结果

在提交 `53e4c33` 上，96 项 Rust 测试、格式和 Clippy 检查、Java 队列与编码测试、Minecraft 26.3 独立实例完整回归通过。缺少 FFmpeg、取消后复用路径、截图写入失败和 F8 手动续跑分别用独立实例核对。录制期间从 800×480 切换到 1280×720 再还原，输出保持 800×480。服务端时间、游戏端实际输入、MCP 返回截图和视频首尾画面均已对照。编码停滞与持续慢写使用独立进程替身区分。
