# 输入录制实施计划

四项已完成。93 项 Rust 测试、Java 队列与拼图测试、独立游戏完整回归通过。最终安装包另行通过录制专项，覆盖同拍暂停和写盘错误后的恢复。目标是按[录制规格](../specs/2026-12-08-input-recording-design.md)交付两个零拍命令、动态截图路径和字符串拼接。使用 Rust、Java 和原版截图回调，验证版本为 Minecraft 26.3。

## 接口与检查

- [x] Rust 解析和协议。修改 src/parser.rs、src/parser/expressions.rs、src/keyboard.rs 和 src/bin/minecraft-mcp.rs。在编译测试中覆盖默认间隔、行尾 PAUSE、动态路径和 Str。保留字面量截图的旧协议。在新命令行写入 record_op（begin/end/shot），用 v.expr 表示路径，v.interval 表示间隔，cwd 为提交工作目录。新能力为 input_recording。执行 cargo test --locked --offline。
- [x] Mod 表达式与队列。在 ScriptValues、InputValues 和 InputQueue 校验类型、求值并按零拍实际执行顺序提交录制操作，自动结束时标记所有存活的提交。扩展 Java 队列与表达式测试，覆盖新旧提交交错、重复开始、异常源码位置、超长字符串、未执行分支内的静态错误。
- [x] 游戏取帧与合成。在 Playback 和 GameBridge 接入开始、周期、结束、错误和切世界的取帧。FrameFiles 共享一次读回，新增拼图类以固定数量缩略图控制内存，测试 1、16、17 和数百帧、混合宽高比、时间标记和原子替换。检查独立快捷键续跑和无返图时能正常落盘。
- [x] 实机与交付。使用 tests/game/run.py 的真实 MCP 入口运行带动态文件名的示例、显式及自动结束、跨暂停和长录制。验证 PNG 内容、tick、工具响应和服务端暂停；更新脚本参考，核对完整测试、审阅差异，提交并合并到 main。

各项先用其测试复现旧实现无法接受的新输入，再实现并复测。重点审阅同拍开始及结束、上限和事件同拍、快捷键期间无请求、异步保存异常和世界切换时的最后一帧。
