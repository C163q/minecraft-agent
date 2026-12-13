# 文档入口与职责

| 要做的事 | 从哪里开始 |
| --- | --- |
| 安装 Mod 和 MCP，连接游戏并验证第一次调用 | [项目 README](../README.md) |
| 编写输入脚本，瞄准、暂停或检查剩余输入 | [输入脚本参考](input-script/README.md) |
| 读取当前玩家数值、准星目标和画面 | [游戏状态参考](inspect-game.md) |
| 修改解析器、游戏输入或 MCP 接口，运行验证 | [开发文档](development/README.md) |
| 参与仓库协作或维护文档 | [项目协作约定](../AGENTS.md)、[文档编写与维护规范](documentation.md) |

## 任务资料与本机文件

- [实时视频录制设计](superpowers/specs/2026-12-13-video-recording-design.md)说明拟新增的 `BeginRecord(path, 0)`、FFmpeg 依赖和失败处理。见[实施与验证](superpowers/plans/2026-12-13-video-recording.md)。
- 进行中的调研记录放在 `docs/research/`。使用 Superpowers 时，设计规格放在 `docs/superpowers/specs/`，实施计划放在 `docs/superpowers/plans/`。
- 任务结束后，按[文档的生命周期](documentation.md#文档的生命周期)将阶段性文档移到本机的 `docs/archive/`，保留相对 `docs/` 的目录结构。归档目录由 Git 忽略，其他工作区可从 Git 历史查阅曾提交的版本。
- `docs/local.md` 记录本机工具链、启动器和实例路径。`.tmp/` 存放需要跨重启保留的临时文件，例如测试实例、探针和日志。两者都由 Git 忽略。
