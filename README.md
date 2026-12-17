# adbx

给 AI agent 用的安卓真机操作命令行. 屏幕以文字快照返回, 每个控件带一个 `@ref`; 用 ref 或选择器点击, 滑动, 输入文字 (支持中文), 每次操作后等界面稳定, 只返回变化的部分. 作用类似 [agent-device](https://github.com/callstack/agent-device) 的 Android 部分, 但不往手机装 APK, 只依赖 adb.

- 电脑上只有一个 `adbx` 可执行文件, 手机端的 dex 打在它里面, `adbx open` 时推到手机的 `/data/local/tmp/adbx-server.dex` 并用 `app_process` 运行.
- 要求 Android 14 (API 34) 及以上.
- 设计, 协议和真机验证记录见 [docs/design.md](docs/design.md), 各版本改动见 [CHANGELOG.md](CHANGELOG.md).

## 安装

前提:

- 电脑上有 adb (Android SDK Platform-Tools, macOS 可以 `brew install --cask android-platform-tools`), 在 PATH 里. adb server 没在运行时 adbx 会自己 `adb start-server`.
- 手机打开了 USB 调试并授权这台电脑. 小米系还要打开 "USB 调试(安全设置)" (见 "设备前提").
- 只在 macOS arm64 上实际用过. Linux, Windows 和 Intel Mac 的包能编出来, 没有实测.

不用装 JDK, Android SDK 和 Go. 用 Homebrew (macOS, Linux):

```
brew tap zechuan-start/adbx https://github.com/zechuan-start/adbx
brew install zechuan-start/adbx/adbx
```

或者从 [Releases](https://github.com/zechuan-start/adbx/releases) 下载 `adbx-<系统>-<架构>.tar.gz` (Windows 是 `.zip`), 解压得到一个 `adbx`, 放进 PATH 里的目录. 系统和架构: `darwin-arm64` (Apple 芯片), `darwin-amd64`, `linux-amd64`, `linux-arm64`, `windows-amd64`.

```
curl -LO https://github.com/zechuan-start/adbx/releases/latest/download/adbx-darwin-arm64.tar.gz \
     -LO https://github.com/zechuan-start/adbx/releases/latest/download/checksums.txt
shasum -a 256 -c --ignore-missing checksums.txt
tar -xzf adbx-darwin-arm64.tar.gz
```

从源码构建见 "从源码构建".

卸载: `adbx close`, 再 `adb shell rm /data/local/tmp/adbx-server.dex`, 最后删掉电脑上的 `adbx`. adbx 在手机上只留这一个文件.

## 给 AI agent 用

给 agent 的使用说明是 [skills/adbx/SKILL.md](skills/adbx/SKILL.md) (英文: 命令, 输出格式, 错误码怎么处理, adbx 不做的事用哪条 adb 命令). Claude Code 里复制到 `~/.claude/skills/adbx/` (所有项目) 或项目的 `.claude/skills/adbx/` 就会按需加载; 其他 agent 把这份文件放进它的说明 (比如在 `AGENTS.md` 里引用) 即可.

## 上手

```
adbx doctor       # 逐项检查 adb, 设备, Android 版本, 注入权限, UiAutomation
adbx open         # 推送 dex, 启动手机端 server
adbx snapshot     # 文字快照, 控件带 @ref
adbx tap @kqm3    # 或 adbx tap text=登录
adbx close        # 用完释放 UiAutomation
adbx version      # 版本号和内嵌 dex 的 sha256, 报问题时附上
```

一个来回大致是这样:

```
$ adbx snapshot
# "登录" (com.example.app)
@kqm1 EditText "请输入手机号" [hint] [focused]
@kqm3 Button "获取验证码" [disabled]
@kqm4 TextView "登录即同意用户协议"

$ adbx fill @kqm1 13800000000
~ @kqm1 EditText "13800000000" [focused]
~ @kqm3 Button "获取验证码"

$ adbx tap @kqm3
toast "验证码已发送" (com.example.app, 0.4s ago)
~ @kqm3 Button "59s" [disabled]
```

用完一定 `adbx close`. adbx 开着时占着手机上唯一的 UiAutomation 连接, `uiautomator dump`, Maestro, Appium, agent-device 都会失败, 反过来也一样. 忘了 `close` 时 server 空闲 10 分钟后自己退出 (`open --idle` 修改, `--idle 0` 关闭).

## 命令

| 命令 | 作用 |
|---|---|
| `adbx open [--idle 10m]` | 按需推送 dex, 启动 server; 已是同版本则复用并更新空闲时间, 旧版本先停掉再换新的 |
| `adbx snapshot [--full] [--all]` | 文字快照, 每个控件带 `@ref` (被挡住的除外); 长文字只显示 100 字, `--full` 不截断; `--all` 连系统层一起输出 (见 "快照") |
| `adbx tap [--long \| --hold 时长] 目标` / `adbx tap X Y` | 点控件或坐标. `--long` 按住 1 秒, `--hold` 按住给定时长 (最长 10 s) |
| `adbx scroll [目标] up\|down\|left\|right [--until 选择器 \| --to-end] [--max 10]` | 在控件 (不给时整个页面) 里滑一次. `--until` 一直滑到选择器出现, `--to-end` 一直滑到内容不再移动, 最多滑 `--max` 次 (1 到 50) |
| `adbx swipe X1 Y1 X2 Y2 [--duration 300ms] [--hold 0s]` | 一根手指从一个坐标滑到另一个坐标 |
| `adbx drag 起点 终点 [--hold 1s] [--duration 1s]` | 按住起点控件, 拖到终点控件上松手 |
| `adbx pinch [目标] in\|out` | 双指缩放, `out` 两指分开 (放大), `in` 合拢 (缩小) |
| `adbx fill 目标 文本` | 替换输入框的全部文字, 支持中文, 不用键盘; `fill 目标 ""` 清空 |
| `adbx wait [--gone] [--timeout 10s] 选择器` / `adbx wait --gone [--timeout 10s] @ref` | 等选择器出现 (`--gone`: 消失), 或等 @ref 对应的控件消失, 最长 20 s |
| `adbx key back\|enter\|home` | 按键 |
| `adbx keyboard [hide]` | 输出键盘是否弹出; `hide` 收起键盘 |
| `adbx screenshot [--refs] 文件` | 截图存成 `.png` 或 `.jpg`; `--refs` 在图上标出 ref 并输出快照 |
| `adbx close` | 让 server 释放 UiAutomation 并退出; 本来就没在运行时提示并以 0 退出 |
| `adbx doctor` | 逐项检查, 每项一行 `ok` / `fail` / `skip`, 有失败时退出码 1 |
| `adbx version` | 版本号, 平台, Go 版本和内嵌 dex 的 sha256, 不连 adb |

- 目标: 上一次输出里的 `@ref`, 或一个选择器 (见 "选择器").
- 时长用 `300ms`, `2s`, `10m` 这种写法.
- 选设备照 adb 的习惯: 全局 `-s SERIAL`, 没给时读 `ANDROID_SERIAL`, 都没有就用唯一一台已连接的设备. adb server 地址也和 adb 一样读 `ADB_SERVER_SOCKET`, `ANDROID_ADB_SERVER_ADDRESS`, `ANDROID_ADB_SERVER_PORT`.
- 每条命令最长 30 s, 超时报 `timeout`. 例外是 `scroll --max` 超过 10 次: 每多 1 次多给 2 s (`--max 50` 最长 110 s).

### 选择器

不知道 ref 时 (刚用 `am start` 打开页面, 控件还在屏幕外, 等一段文字出现) 用选择器:

- `text=文字`: 文字或描述 (快照里引号中的内容) 完全相等. 合并成一行的控件 (见 "快照"), 合并前的每一段也算: `"张三 | 晚上一起吃饭吗 | 14:20"` 用 `text=张三` 也能找到. 所以一个字段在列表里被合进卡片, 在详情页单独一行, 都能用 `text=` 找到; 列表里好几张卡片都有这一段时, 动作报 `ambiguous`.
- `text~=文字`: 文字或描述包含它.
- `id=名字`: 资源 id 短名相等, 即快照里 `#` 后面的部分 (`com.example:id/iv_close` 写 `id=iv_close`). 有文字的控件快照里不显示 id, 但同样能匹配. 密码框只能用它.

照原样比, 不做大小写, 空白, 全角半角的处理. 只在快照 (不带 `--all`) 会显示的控件里找, 快照里看不到的, 选择器也找不到. 含空格或 `|` 时整个加引号: `adbx tap "text~=蓝牙 |"`.

- 用在动作的目标上时, 当场读一次屏幕, 不用先 `snapshot`. 必须正好匹配 1 个: 0 个报 `not_found`, 多个报 `ambiguous`, 都不执行. 页面还在加载时先 `wait`.
- 用在 `wait` 和 `scroll --until` 上时, 匹配几个都算成功, 每个匹配的控件输出一行 `match`.

### 动作

- 每个动作 (包括 `snapshot`) 结束后都等界面稳定: 精简后的控件树连续 500 ms 不变, 最长等 5 s. 一直在变 (动画, 倒计时, 视频) 时返回当时的结果, 带一行 `unstable`.
- 要等网络的页面: App 500 ms 内没反应时会先返回 `no UI change`. 用 `wait` 等预期的文字出现, 不要重复提交.
- `tap @ref` 点控件可见部分的中心 (被键盘, 弹窗挡住的部分不算). 列表滚动, 页面切换之后旧 ref 会报 `stale_ref` 或 `target_changed`, 不会点到别的控件上.
- `scroll`: `up` 是看上面的内容 (手指往下拖), `down` 相反, `left` / `right` 同理. 每次纵向滑约半个可见区域, 横向约 2/3, 不带惯性, 前后两屏有重叠. 手指按屏幕刷新率每帧移动一次, 起止放慢, 画面连续不跳.
- 下拉刷新: 列表已在顶部时 `scroll up` (或 `scroll 列表 up`) 就是一次下拉, 按可见区域的比例算, 不用按分辨率算坐标. 返回时还在刷新的话, 差异里有新出现的刷新头 (`+ @kqm16 TextView "正在刷新…"`), 用 `wait --gone @kqm16` 等这一行消失, 不用管刷新头的文字是什么. 差异里没有刷新头时: 刷新已经在等稳定期间结束, 或者刷新圈不在控件树里 (比如 SwipeRefreshLayout), 这时等预期的新内容出现. adbx 看不到网络, 不判断刷新是否触发或完成.
- `scroll --until` / `--to-end`: 先看一眼, 已经找到就不滑; 每滑一次等稳定再看. 滑满 `--max` 次 (默认 10) 或时间用完 (20 s, `--max` 超过 10 时每多 1 次多 2 s), 或者屏幕不再变化时停下; 滑动后进了别的页面报 `page_changed` 并停下. 停在哪里就从哪里接着滑. 没找到或没到头时退出码是 1 (`not_found`, `scroll_limit`), 不要只看输出有没有内容.
- `fill` 不靠键盘和输入法, 输入框被键盘挡住或滚出屏幕也能填. 输入框限长, 过滤或自动格式化后和请求不一致时输出 `text differs: "实际内容"`, 不自动重填.
- `wait` 每 200 ms 看一次, 条件成立后再等稳定确认. 默认 10 s, 最长 20 s, 到时间报 `wait_timeout` 并说明最后一次的情况.
- `wait --gone @ref` 等的是这个控件本身, 和差异里的 `-` 行是同一个标准: 控件不在屏幕上了 (被移除或收起) 才算消失, 只是文字变了 (`正在刷新…` 变成 `刷新完成`) 不算; 要等文字变掉, 用 `wait --gone "text~=正在刷新"` 这样的选择器. ref 必须在上一次输出里, 否则报 `stale_ref`; 只能和 `--gone` 一起用.
- `drag` 两头都是目标, 默认先按住 1 秒 (列表拖动排序, 桌面图标都要先长按), 再用 1 秒移过去. `--hold 0s` 就是两个控件之间的普通滑动 (比如滑块).
- `swipe` 两个坐标都要在屏幕内. 和 `scroll` 一样移动, 终点停 100 ms 再抬起, 任何 `--duration` 都不带惯性 (抬起时速度为 0). 要惯性 (快速甩动列表) 用 `adb shell input swipe X1 Y1 X2 Y2 50`.
- `pinch` 在目标 (不给时整个页面) 的中心水平放两根手指, 500 ms. 目标不处理缩放时 (比如列表), 两根手指只是横着移动, 抬起时可能被当成一次点击: 在列表上 `pinch` 打开过列表项.
- `keyboard hide` 只在键盘弹出时按一次返回键, 键盘已经收起时什么都不按. `key back` 在没有键盘时会退回上一页.
- `screenshot` 用来看控件树里看不到的东西 (自己画的控件, 游戏, 没有描述的图标), 看图后用 `tap X Y`. `--refs` 的图和输出的快照是同一套 ref. 设了 `FLAG_SECURE` 的页面 (支付, 部分银行 App) 截出来是黑的.
- 有人同时手动操作手机时: 带 ref 或选择器的动作执行前会确认控件还在, 内容没变; `tap X Y`, `swipe`, 不带目标的 `scroll` 和 `key` 没有这层保护. 差异里会混进手动造成的变化.

### doctor

按顺序检查, 前一项失败时依赖它的项输出 `skip`:

| 项 | 检查 |
|---|---|
| `adb` | PATH 里有 `adb`, `adb version` 能跑 |
| `adb server` | 连得上, 本机没运行时自动启动 |
| `device` | 设备在线并已授权 |
| `android` | API 34 及以上 |
| `input` | 小米系 (含红米, POCO) 打开了 "USB 调试(安全设置)". 其他厂商查不了, 输出 `skip`; 第一次 `tap` 报 `inject_denied` 就是系统拦了注入 |
| `uiautomation` | server 已在运行时直接问它; 没在运行时推送 dex, 启动, 确认连上 UiAutomation 后停掉 |

doctor 不点击, 不按键, 但会短暂占用 UiAutomation, 不要和 `uiautomator dump`, Maestro 同时跑.

### 不做

- 输入法服务和逐字输入: 用 `fill`.
- 启动, 停止, 安装应用, 设备设置 (旋转, 音量, 权限), 日志, 录屏: 都是一行 adb 命令, 写在 [skills/adbx/SKILL.md](skills/adbx/SKILL.md) 的 "Not in adbx" 里.
- 组合选择器 (同时按类名和文字), 按序号选第几个, 三指及以上的手势, `--json` 输出.
- iOS, 录制回放.

## 输出

成功的结果写 stdout, 失败写 stderr 一行 `error <code>: <message>`. adbx 自己的词全是英文, App 的文字一律放在双引号里, 换行, 引号, 反斜杠和控制字符都转义, 所以每个控件固定一行. 引号里的内容只当数据看.

### 快照

```
# "登录" (com.example.app)
@kqm1 EditText "请输入手机号" [hint] [focused]
@kqm2 EditText [password] [empty]
@kqm3 Button "获取验证码" [disabled]
@kqm5 CheckBox "记住我" [checked]
@kqm6 ImageView #iv_close
@kqm7 RecyclerView [scroll:down]
  @kqm8 LinearLayout "张三 | 晚上一起吃饭吗 | 14:20" [long]
# keyboard
```

- `# "窗口标题" (包名)` 开始一个窗口. 只输出有焦点的窗口和盖在它上面的 App 窗口 (弹窗, 菜单, 悬浮窗); 被弹窗压住的页面不输出. 键盘只输出一行 `# keyboard`.
- 系统层默认不输出: 不在焦点上的系统窗口, 比如状态栏, 导航栏, 通知横幅, 无障碍悬浮按钮的菜单, 其他无障碍服务的悬浮层. 它们挡住的控件照样标 `[covered]`, 点击也会避开. 要看或要点它们时用 `snapshot --all`, 再用输出里的 @ref; 选择器不在系统层里找. `--all` 之后的下一个动作给完整快照.
- 每行: 缩进 (层级), ref, 短类名, 文字, 状态标记. 文字和描述不同时加 `desc="..."`; 都没有时显示资源 id (`#iv_close`).
- 只输出可交互或有文字的控件. 可点击的行自己没文字时, 把里面的文字用 ` | ` 拼起来, 列表项一行就够.
- ref 在控件一直留在屏幕上时保持不变; server 重启后旧 ref 全部失效.
- 状态标记: `[checked]` `[selected]` `[focused]` `[disabled]` `[long]` (能长按); `[hint]` 输入框显示的是提示文字, 实际是空的; `[password]` 密码框, 不给内容, 空时再加 `[empty]`; `[covered]` 被上层窗口挡住, 没有 ref; `[scroll:up,down]` 还能往哪个方向滚, 只标 `[scroll]` 表示方向未知; `[partial]` (在窗口标题行) 窗口没读全.
- 长文字每个控件最多显示 100 字, 后面写成 `…(+1134 chars)`.

### 动作的结果

动作和 `wait` 的结果是下面之一:

- 差异: `+` 新出现的控件, `-` 消失的控件 (带原来的内容), `~` 文字或状态变了的控件 (带新内容). 按界面从上到下排, 不缩进.
- `no UI change`: 没有任何变化.
- `page changed` 加完整快照: 进了新页面或弹了对话框, 用新的 ref.
- 完整快照 (以 `# ` 窗口行开头, 前面没有 `page changed`): 页面没换, 但变化太多 (键盘弹出, 控件换了位置) 或这是 `open` 之后的第一次输出.

前面可能还有这些行, 按顺序:

1. `toast "提交成功" (com.example.app, 1.2s ago)`: 上次输出之后出现的 toast, 不一定是这次动作引起的. 超过 20 条时加一行 `(3 earlier toasts dropped)`.
2. `unstable`: 等了 5 s 界面还在变.
3. `text differs: "..."` 或 `text not verified: field is no longer on screen`: 只有 `fill`.
4. `input not fully visible: @kqm17 EditText "1600" [focused] (60 of 132 px visible)`: 只有 `tap`. 点击后键盘弹出, 或输入焦点换到了另一个输入框, 而有焦点的输入框没有完整露出: 下半截在键盘下面, 或整个被挤出了可见区. 括号里是露出的高度和输入框本身的高度. 整个看不见时那一行没有 ref. 只看键盘造成的遮挡, 页面里自己画的底栏, 遮罩压在输入框上不报.
5. `match @kqm12 TextView "张三"`: `wait` 和 `scroll --until` 找到的控件.

```
$ adbx tap @kqm9
page changed
# "首页" (com.example.app)
@kqm10 EditText "搜索" [hint]
...

$ adbx tap @kqm7
error target_changed: @kqm7 content changed since it was read; run snapshot again
```

### 退出码

| 退出码 | 含义 |
|---|---|
| 0 | 成功, 包括 `unstable` |
| 1 | 任何错误, 原因看 stderr 里的 code |
| 2 | 命令行参数用错 |

### 错误码

动作失败时, 如果动作已经执行或可能执行了, 错误行末尾加 `(the action may have run; run snapshot before retrying)`: 先 `snapshot` 看现状, 不要直接重试. 没有这句的失败一定没执行, 修正后可以重试.

| code | 含义 |
|---|---|
| `adb_unreachable` | 连不上 adb server; 本机地址时自动 `adb start-server` 也失败了 |
| `device_error` | 没有设备, 多台设备没指定, 设备离线或未授权, message 写明是哪种 |
| `adb_error` | `adb` 命令 (推送, shell) 出错, message 原样带上 |
| `server_not_running` | 手机上的 server 没在运行, 先 `adbx open` |
| `server_start_failed` | `open` 启动后 server 没就绪, message 附失败阶段和手机日志 |
| `version_mismatch` | 手机上的 server 和这个 adbx 不是同一版本, 没执行; 重新 `open` |
| `busy` | 手机正在处理别的请求, 这条没执行 |
| `timeout` | 命令超过 30 s (`scroll --max` 超过 10 时更长), 动作是否执行未知 |
| `doctor_failed` | `doctor` 有检查项失败, 原因在 stdout 的 `fail` 行 |
| `bad_request` | 坐标在屏幕外, `wait --gone` 的 @ref 在系统层 (`wait` 不读系统层), 或 adbx 发给 server 的请求不合法 |
| `unknown_cmd` | server 不认识这个命令 |
| `stale_ref` | ref 已经不在屏幕上, 或来自上一次启动的 server |
| `target_changed` | ref 对应的控件内容和快照时不一样了 (列表滚动后控件被复用) |
| `disabled` | 目标控件被禁用 |
| `not_visible` | 控件没有能点或能滑的可见区域 |
| `covered` | 控件被上层窗口挡住 |
| `no_focused_window` | 找不到有输入焦点的窗口, 一般是正在切换页面, 稍后再试 |
| `root_unavailable` | 焦点窗口的内容一直读不到 |
| `not_editable` | `fill` 的目标不是输入框 |
| `not_found` | 选择器在屏幕上找不到; `scroll --until` 滑到上限或屏幕不再变化还没找到 |
| `ambiguous` | 动作的选择器匹配到不止一个控件, 换更具体的写法或用 @ref |
| `wait_timeout` | `wait` 到时间条件还没成立 |
| `page_changed` | `scroll --until` / `--to-end` 滑动后进了别的页面, 已停下 |
| `scroll_limit` | `scroll --to-end` 滑满 `--max` 次 (默认 10) 或时间用完, 内容还在动; 再执行一次接着滑, 或加大 `--max` |
| `keyboard_shown` | `keyboard hide` 之后键盘还在 |
| `screenshot_failed` | 系统截图失败或编码失败 |
| `set_text_failed` | 系统设置文字失败 (文字可能已经设上) |
| `inject_failed` | 系统没收下触摸或按键事件 (事件可能已送到) |
| `inject_denied` | 系统禁止注入, 小米系要打开 "USB 调试(安全设置)" |
| `internal` | 其他异常, 或 server 中途退出, message 带详情 |

## 设备前提

- `adb shell uiautomator dump` 能导出, `adb shell input tap` 能点击. 两项都通, adbx 才能用.
- 小米系要打开 "USB 调试(安全设置)" (`persist.security.adbinput=1`), 否则点击报 `inject_denied`.
- 企业管控机可能连 shell 注入也禁止, 用之前先测上面两项.
- 别人的设备先跑 `adbx doctor`, 它覆盖 Android 版本, 小米的注入开关和 UiAutomation. 其他厂商的注入拦截它查不出来, 要看第一次 `tap` 是不是 `inject_denied`.
- adbx 开着时手机上其他无障碍服务 (TalkBack, 第三方无障碍应用) 照常工作, 已在开着第三方无障碍服务的手机上验证; `uiautomator dump` 运行期间会暂停它们. 断开时系统会恢复连接时记下的旋转设置, 连接期间手动改的旋转设置可能被改回去.
- 开了无障碍悬浮按钮时, 系统会一直挂着它的菜单 (`com.android.systemui` 窗口, "点按相应功能即可开始使用"). 默认快照不输出它, 选择器也找不到它, `snapshot --all` 才能看到. 点菜单里的条目会直接开关对应的无障碍服务, 不要点.

已验证:

| 日期 | 设备 | 系统 | uiautomator dump | input tap |
|---|---|---|---|---|
| 2026-12-14 | 小米 2312DRAABC | Android 15 (API 35), 澎湃 OS3.0.9, `persist.security.adbinput=1` | 通过, 单次 3 秒 | 通过 |
| 2026-12-15 | 红米 23113RKC6C | Android 16 (API 36), 澎湃 OS3.0.307.0, `persist.security.adbinput=1` | 通过, 单次 3.1 秒 | 通过 |

adbx 各项功能在这两台上的验证结果见 [docs/design.md](docs/design.md) 的 "真机验证".

## 从源码构建

需要 Go 1.27, JDK 17, Android SDK 的 android-35 平台和 build-tools 36.1.0 (`ANDROID_HOME` 指向 SDK).

```
scripts/build.sh                          # 编出 build/adbx
scripts/build.sh --install ~/.local/bin   # 再装到 ~/.local/bin/adbx
scripts/build.sh --release                # 再打 5 个平台的发布包到 build/release
```

构建步骤, 目录结构和发版流程见 [docs/design.md](docs/design.md) 的 "构建".

## 协议

[MIT](LICENSE)
