# 文档入口与职责

| 要做的事 | 从哪里开始 |
| --- | --- |
| 安装 Mod 和 MCP，连接游戏并验证第一次调用 | [项目 README](../README.md) |
| 编写输入脚本，瞄准、暂停或检查剩余输入 | [输入脚本参考](input-script/README.md) |
| 读取当前玩家数值、准星目标和画面 | [游戏状态参考](inspect-game.md) |
| 修改解析器、游戏输入或 MCP 接口，运行验证 | [开发文档](development/README.md) |
| 参与仓库协作或维护文档 | [项目协作约定](../AGENTS.md)、[文档编写与维护规范](documentation.md) |

## 任务资料与本机文件

- [调研记录](research/)按日期保存特定版本的观察、复现条件与证据。
- 使用 Superpowers 时，对应任务的[设计规格](superpowers/specs/)和[实施计划](superpowers/plans/)分别存放。查找当前用法时使用上表中的参考文档。
- `docs/local.md` 记录本机工具链、启动器和实例路径。`.tmp/` 存放需要跨重启保留的临时文件，例如测试实例、探针和日志。两者都由 Git 忽略。
