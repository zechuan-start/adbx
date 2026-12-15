# adbx Agent 说明

使用说明在 [README.md](README.md), 只写用户要知道的: 安装, 命令, 输出, 错误码, 设备前提. 架构, 设计取舍, 协议, 构建和真机验证记录在 [docs/design.md](docs/design.md), 改设计时同步更新它, 不另开别的设计文档. 改了命令行为时 README, docs/design.md 和给 agent 的 [skills/adbx/SKILL.md](skills/adbx/SKILL.md) 都要对上.

## 约定

- 手机端只用 Java (javac + d8 生成 dex), 不用 Kotlin, 避免把 Kotlin 标准库打进 dex.
- 电脑端只用 Go, 产物是单个可执行文件, dex 用 `go:embed` 嵌入.
- 不往手机安装 APK, 也不做输入法服务. 文字输入只走 `ACTION_SET_TEXT`.
- 手机上只允许存在 `/data/local/tmp/adbx-server.dex` 一个文件, 不按版本号起名. server 不写文件.
- 协议是一行一个 JSON. 失败返回明确的错误码和信息, 不吞错, 不伪造成功.

## 真机操作

- 用户会同时用测试机. 每次点击前先查前台 (`adb shell dumpsys activity activities | grep -m1 topResumedActivity`), 和预期不符就停.
- adbx server 开着时不要跑 `uiautomator dump`, Maestro 或 agent-device, 它们抢同一个 UiAutomation 连接. 用完 `adbx close`.
- 只清理 adbx 自己的文件. `/data/local/tmp` 下的 adb-gui dex, `.studio`, `u2.jar` 等属于其他工具, 不动.
- 新设备先测 `uiautomator dump` 和 `input tap`, 结果补进 README "设备前提" 的已验证表, adbx 各项功能的验证记录写进 docs/design.md 的 "真机验证".
