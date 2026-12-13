# 脚本结构与时间

每一拍对应一个客户端输入 tick。`input_script` 返回的 `ticks` 统计本次调用实际执行的输入拍数。内置服务器独立推进世界模拟，期间经过的世界 tick 数可能与输入拍数不同。

## 完整示例

下例从所有键已松开的状态开始。

```text
BEGIN
Key(w)
Key(w) Key(space)
Wait(2) Key(a)
END
```

第 1 拍按住 W。第 2 拍继续保持 W，同时按下空格。第 3 拍松开两键，第 4 拍仍为空输入，第 5 拍按住 A。整块共 5 拍。`END` 本身消耗 0 拍；下一次推进输入时，由下一拍决定 A 是否继续保持。

## 输入行和注释

每次提交有一个由 `BEGIN` 和 `END` 包围的入口块，入口前可以依次写[文件导入](imports.md)和[函数定义](functions.md)。两个标记分别独占一行，可附行尾注释。普通输入行占一拍，同一行中的按键和鼠标操作在这一拍共同生效。块内的空行和只有空白字符的行各占一拍。同一条条件链的分支间隔按[分支规则](control-flow.md#条件与表达式)处理。

跳过行首空白后，以 `//` 开头的整行注释消耗 0 拍。指令后面的行尾注释保留该指令原有的拍数。需要给一个空输入拍加注释时，可以显式写 `Wait(1)`。下例占两拍，第一拍按住 W，第二拍松开。

```text
BEGIN
    // Press W for one tick.
    Key(w)
    Wait(1) // Release the temporary hold.
END
```

## 等待

| 写法 | 占用拍数及效果 |
| --- | --- |
| `Wait(n)` | 展开为 n 拍空增量输入。独占一行的 `Wait(1)` 总共只占 1 拍 |
| `Wait(n) Key(w) Key(a)` | 前 n 拍为空输入，在第 n+1 拍同时按住 W 和 A |

每行至多有一个行首等待。`Wait(n)` 的参数可以直接写拍数，也可写变量或表达式，如 `Wait(Floor(5 / 2))` 等两拍。结果须为 1 至 18446744073709551615 的整数。`Wait(0)` 和 `Wait(-1)` 会在提交时被拒绝。动态时长在首次消费等待拍时确定，求值失败按[运行时错误](values.md#工具结果和错误)处理。`WaitMouseMove()` 的等待时长由[进行中的鼠标移动](mouse.md)决定。

在拍末或两个输入拍之间暂停、恢复及合并多个块的规则见[暂停与继续](pause.md)。

## 脚本来源

工具接受内联文本 `script` 或文件路径 `path`，每次选择一种。脚本文件使用 UTF-8，保留空行和缩进，支持 LF 和 CRLF。使用文件时可传绝对路径；MCP 从自身进程的工作目录解析相对路径。

两种来源均支持[导入函数文件](imports.md)。写在文件中的相对导入路径从该文件所在目录解析。

内联和文件提交均支持用 `max_ticks` 限制本次执行的拍数。参见[限制单次调用的拍数](pause.md#限制单次调用的拍数)。

## 停止时是否返回截图

工具参数 `include_screenshot` 是可选布尔值，默认为 `true`，适用于 `script` 和 `path`。例如，执行五拍并在暂停时只返回状态：

```json
{"script":"BEGIN\nWait(5) PAUSE\nEND","include_screenshot":false}
```

传入 `false` 后，这次调用在停止时只返回文本状态，包含 `ticks`、`world` 和 `pause_reason`。停止确认、输入队列和恢复规则与默认模式相同。需要看图时，在下一次调用省略此参数或传 `true`，即可取得 PNG、原图尺寸和供 `cursor_hint` 使用的 `screenshot_id`。

通过菜单[进入单人存档或保存退出](pause.md#进入存档与保存退出)时，同一参数控制是否返回目的地或当前过渡界面的截图。

## 显式保存截图

`ScreenShot("hit.png") PAUSE` 在零拍边界暂停，保存确认后的 PNG。开启自动返图时，文件与返回图使用同一份 PNG；传 `include_screenshot=false` 仍保存文件。路径可以是双引号字符串，也可以是执行时得到字符串的表达式。相对路径从提交脚本的 MCP 工作目录解析，父目录须存在。多次写入同一路径时，新的 PNG 完整写入后替换旧文件，适合用同一文件保存最近一次事件画面。

`ScreenShot("view.png")` 单独一行时，在派发下一拍前等待画面、保存并继续。`PAUSE` 仍须位于行尾。同一行写 `PAUSE ScreenShot("view.png")` 会在整块校验时出错；将截图另起一行则在恢复后执行。

## 按输入拍录制拼图

`BeginRecord(path, interval)` 从当前画面开始录制。`interval` 可省略，默认为 5，接受与 `Wait` 相同范围的正整数。路径和间隔在执行命令时各求值一次，路径规则与 `ScreenShot` 相同。两条录制命令各占零拍，可后接行尾 `PAUSE`。

```text
BEGIN
    LET $name = "walk-" + Str(3)
    BeginRecord($name + ".png")
    KeyPress(w)
    Wait(10)
    KeyRelease(w)
    EndRecord
END
```

本例运行 12 拍，得到的 `walk-3.png` 按顺序标出第 0、5、10、12 拍。每段最多展示 16 帧，录制较长时保留首尾并从中间按时间抽帧。各格显示实际拍号，整图最长边为 2048 像素。单帧原尺寸图可用 `ScreenShot` 保存。

`EndRecord` 保存当前拼图后继续脚本。若工具因暂停、达到 `max_ticks`、执行错误、脚本结束或切换世界而先返回，返回前会自动结束录制。末帧与最近一次采样同拍时只保留一格。`include_screenshot=false` 也会写盘。

函数、异步分支和事件处理块共用当前录制。已经在录制时再次执行 `BeginRecord` 会产生脚本错误。自动结束后，恢复旧提交时遗留的 `EndRecord` 会跳过，即使新提交正在录制也一样。旧提交成功执行新的 `BeginRecord` 后，自己的 `EndRecord` 重新生效。空闲时执行 `EndRecord` 占零拍。
