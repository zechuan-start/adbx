# 更新记录

每个版本写清楚新增了什么, 改了什么. 发版时 `scripts/release-notes.sh` 取对应版本这一节, 加上安装说明, 作为 GitHub Release 的说明; 没有这一节发版会失败. 还没发布的改动写在 "未发布" 下, 打 tag 前把标题改成版本号和日期.

## 未发布

### 新增

- `tap` 检查输入框有没有被键盘挡住: 点击后键盘弹出, 或输入焦点换到了另一个输入框, 而有焦点的输入框没有完整露出 (下半截在键盘下面, 或整个被挤出可见区) 时, 结果前多一行 `input not fully visible: <控件> (60 of 132 px visible)`. 测试时这种问题容易漏看. 只看键盘造成的遮挡.

## v0.3.0 - 2026-12-15

### 新增

- `snapshot --all`: 连系统层 (状态栏, 导航栏, 通知横幅, 系统悬浮层) 一起输出, 系统层的控件也有 ref.
- `scroll --until` / `--to-end` 加 `--max N` (1 到 50, 默认 10): 长列表一条命令滑到头. 超过 10 次时, 每多 1 次命令时限多 2 s.
- `wait --gone @ref`: 等上一次输出里的某个控件离开屏幕. 下拉刷新后用差异里新出现的刷新头那一行的 ref, 不用管刷新头的文字.

### 改动

- 快照默认不输出系统层: 不在焦点上的系统窗口 (以前只过滤状态栏和导航栏). 开了无障碍悬浮按钮的手机上, 每条输出里不再有那个菜单, 选择器也匹配不到它. 被系统层挡住的控件照样标 `[covered]`.
- `text=` 也比合并前的每一段: 列表卡片 `"A | B | C"` 用 `text=B` 能找到, 和详情页里单独一行的同一字段结果一致. 多张卡片都有这一段时, 动作报 `ambiguous`.
- `scroll` 没到头时的 message 提示再执行或加大 `--max`. `timeout` 的 message 写这条命令实际的时限.
- 文档写明下拉刷新的用法: 列表在顶部时 `scroll up`, 已在真机上确认会触发刷新.
- 滑动更顺: `scroll`, `swipe`, `drag`, `pinch` 按屏幕最高刷新率每帧发一个移动事件, 按绝对时间排, 起止放慢, 移动事件不再同步等 App 处理. 红米 120 Hz 上一次 `scroll` 的输入帧从 11 个 (每 41.6 ms 一个) 增加到 34 到 36 个 (每帧一个). 滑动距离和以前一样, 仍不带惯性.
- 更正文档: `swipe` 任何 `--duration` 都不带惯性 (以前说 "设短就有惯性", 真机上旧版 50 ms 的 `swipe` 列表根本没动). 要惯性用 `adb shell input swipe`.

### 验证

- 红米 23113RKC6C (Android 16, 澎湃 OS 3.0): 本版的新功能和改动都跑过 (业务 App 的列表页和详情页, 哔哩哔哩首页的下拉刷新).
- 小米 2312DRAABC (Android 15): 本版没在这台上跑过.

## v0.2.0 - 2026-12-15

### 新增

- `swipe X1 Y1 X2 Y2`: 一根手指在两个坐标之间滑动, `--duration` 调速度, `--hold` 先按住再滑.
- `drag SRC DST`: 按住一个元素 (默认 1 秒), 再拖到另一个元素上松手. 用于列表拖动排序, 拖放, 拖动滑块. 两头都可以写 `@ref` 或选择器.
- `pinch [目标] in|out`: 双指缩放, `out` 放大, `in` 缩小.
- `keyboard` 查看键盘是否弹出, `keyboard hide` 收起键盘. 键盘没弹出时什么都不按, 不会像 `key back` 那样退回上一页.
- `screenshot 文件`: 截图存成 PNG 或 JPEG. `--refs` 在图上标出每个元素的 ref, 同时输出快照, 用于控件树里看不到的元素.
- `tap --hold 800ms`: 自定义长按时长 (`--long` 仍是 1 秒).
- `scroll 方向 --to-end`: 一直滑到内容不再移动 (到顶或到底).
- 给 AI agent 的使用说明 [skills/adbx/SKILL.md](skills/adbx/SKILL.md), 可以直接装成 Claude Code 等工具的 skill.
- Homebrew 安装: `brew tap zechuan-start/adbx https://github.com/zechuan-start/adbx`, 再 `brew install zechuan-start/adbx/adbx`.
- 采用 MIT 协议.

### 改动

- 协议: `tap` 的 `long` 字段换成 `hold_ms`. 电脑端和手机端一起升级, 运行旧版手机端 server 时会报 `version_mismatch`, 重新 `adbx open` 即可.
- 动作超时的提示 ("动作可能已经执行") 只在请求确实发出后才加.
- 每次 push 和 PR 都在 GitHub Actions 上跑格式检查, 单元测试和构建; 问题反馈有模板, 要求附上 `adbx version` 和 `adbx doctor` 的输出.
- 发版说明改为手写, 来自本文件, 不再自动生成.
- 更快: 读控件树时让 App 按遍历顺序 (深度优先) 顺带返回子节点, 原生页面单次读树快 25% 到 30%; 等界面稳定时调整最后一次读取的时机, 少读一次; `wait` 条件成立时那次读取直接算作等稳定的第一次; 两个选择器的 `drag` 只读一次屏幕. 在红米 Android 16 的设置首页, `snapshot` 从约 735 ms 降到约 625 ms, `wait` 已在屏幕上的文字从约 800 ms 降到约 630 ms.
- 等界面稳定用完 5 秒而最后一次读取失败时, 报那次读取的错误, 不再拿更早读到的屏幕出结果.
- `scroll --until` / `--to-end` 只在前后两次都完整读到屏幕时才判断 "到头了".
- `keyboard` 先清窗口缓存再查, 和快照里的 `# keyboard` 用同一个窗口范围; 找不到焦点窗口时报 `no_focused_window`.
- 一次读屏最多读 10000 个节点, 最深 256 层, 超出的部分按 "读不到" 处理 (窗口标 `[partial]`), 防止特别大的网页拖垮手机端 server.
- 注入的触摸事件用完就回收; 第一个按下就失败 (事件可能已送到) 时也补发取消.
- 分段计时日志: `adb shell setprop log.tag.adbx DEBUG` 后 logcat 里每个请求一行耗时.

### 修复

- `screenshot --refs` 会让手机端 server 崩溃 (画 ref 标签时没有系统字体), 现在先加载系统字体.

### 验证

- 红米 23113RKC6C (Android 16, 澎湃 OS 3.0): 本版的新命令都跑过; 开着第三方无障碍服务时, adbx 连接期间那个服务一直正常工作.
- 小米 2312DRAABC (Android 15): 只验证过 v0.1.0 已有的功能, 本版的新命令没在这台上跑过.

## v0.1.0 - 2026-12-15

第一个版本.

### 功能

- 不往手机装 APK: 手机端是一个用 `app_process` 运行的 dex, 放在 `/data/local/tmp/adbx-server.dex`, 由 `adbx open` 按需推送并常驻运行, 空闲 10 分钟自动退出, `adbx close` 立即退出.
- `snapshot`: 把屏幕读成文字, 每个元素一行, 带 `@ref`, 不输出坐标. 列表项的文字合并成一行, 密码框不返回内容.
- 动作: `tap` (元素或坐标, `--long` 长按), `fill` (用 `ACTION_SET_TEXT` 填字, 支持中文, `""` 清空), `key back|enter|home`, `scroll` 上下左右.
- 每个动作之后等界面稳定, 只输出变化 (新增, 消失, 改变的元素); 换页时输出新页面的完整快照; 同时带上出现过的 toast.
- 选择器 `text=文字`, `text~=部分文字`, `id=资源id` 可以代替 `@ref`, 不用先 snapshot; 匹配到多个或没匹配到都直接报错, 不猜.
- `wait [--gone] 选择器`: 等文字出现或消失, 最长 20 秒.
- `scroll 方向 --until 选择器`: 一直滑到目标出现, 滑到头, 换页或滑满 10 次就停.
- 动作前重新确认目标: 元素已经不在, 内容变了, 被遮住或被禁用时报错, 不点错地方.
- `doctor`: 逐项检查 adb, adb server, 设备, Android 版本, 注入权限和 UiAutomation.
- `version`: 版本号和内嵌 dex 的 sha256. 电脑端和手机端版本不一致时请求会被拒绝, 不会悄悄忽略新参数.
- adb server 没在运行时自动 `adb start-server` (只对本机地址).

### 要求

- 电脑上有 adb; 手机是 Android 14 (API 34) 及以上, 打开 USB 调试. 小米系还要打开 "USB 调试(安全设置)".
- 已在小米 2312DRAABC (Android 15, 澎湃 OS 3.0.9) 上验证. 其他品牌和系统版本还没验证, 欢迎用 `adbx doctor` 的结果反馈.
