# adbx 设计

使用说明见 [README](../README.md). 这里记录设计决定, 依据, 协议, 构建和真机验证结果. 改设计时同步更新本文, 不另开第二份设计文档.

## 为什么做

- agent-device 依赖往手机装辅助 APK (`com.callstack.agentdevice.snapshothelper`), 有的手机装不上, 装不上时它直接报错, 没有回退.
- adb 截图 + 坐标点击费 token, 费轮次, 也不能输中文.
- 目标: 只依赖 adb, 用文字快照 + ref 操作页面, 操作后等界面稳定并返回差异.

## 架构

```
电脑 (Go, adbx)  --本机 adb server: host:transport + localabstract:adbx-->  手机 dex server (Java, app_process 常驻)
```

### 分工

- 手机端 server: 连 UiAutomation, 读控件树, 精简, 分配 ref, 动作前确认目标, 注入触摸和按键, 用 `ACTION_SET_TEXT` 输入文字 (中文靠这个, 不靠输入法), 等界面稳定, 计算差异, 收 toast.
- 电脑端 Go: 确定 adb server 和设备, 部署和启停 server, 连接, 把节点格式化成文字输出, 命令行参数.
- ref 表和上一次交付的树只在 server 内存里, 所以决定 "树长什么样" 的规则都放在 server: 选窗口, 精简, 合并文字, 遮挡, ref, 差异, 什么时候给完整快照. 电脑端不存任何状态文件.
- 只影响 "怎么显示" 的规则放在 Go: 转义, 长文字截断, 资源 id 显不显示, 键盘窗口的占位行. server 总是返回完整数据 (密码框除外, 见 "快照: 节点").

### server 常驻

- 不每条命令重新启动 `app_process`. 原因: 冷启动加连接 UiAutomation 每次约 0.5 到 1 秒, 而 `uiautomator dump` 实测单次 3 秒.
- 启动: `adb shell` 里用 `CLASSPATH=/data/local/tmp/adbx-server.dex nohup app_process / --nice-name=adbx adbx.Main <dex sha256> <空闲秒数> </dev/null >/dev/null 2>&1 & echo $!` 后台运行, stdin, stdout, stderr 都断开. 进程名是 `adbx`. 启动它的 shell 退出后进程仍然存活 (已真机验证).
- 就绪: UiAutomation 已连接, 窗口配置已生效 (见 "创建 UiAutomation"), 事件监听已注册, 这些全部完成后才开始监听 socket. 所以 `hello` 成功就代表可以用. Go 每 100 ms 轮询一次 `hello`, 最多 10 秒 (这 10 秒单独计时, 在命令总共 30 秒之内; 用完 10 秒报 `server_start_failed`, 用完 30 秒报 `timeout`); 每 300 ms 用 `kill -0 <pid>` 查一次进程, 进程已经退出就立刻报失败, 不等满 10 秒. 查进程时 adb 自己出错报 adb 的错误码, 不当成进程已退出.
- 日志只写 logcat (tag `adbx`), 不写文件. 进程名也是 `adbx`, 所以运行时自己的日志 (GC, ICU 等) 也用这个 tag. `open` 启动失败时报 `server_start_failed`, 附上本次启动时间之后的 `adbx` 和 `AndroidRuntime` 日志. Java 入口之前的失败 (比如找不到主类) 只会出现在后者.
- 空闲退出: 连续 N 秒没有请求, server 按下面的退出顺序退出, 避免 agent 忘了 `close` 时一直占着 UiAutomation (见 "主要风险"). 默认 10 分钟, `open --idle <时长>` 修改 (整秒, 最大 2147483647 秒), `--idle 0` 关闭. 处理请求期间不计时. 用 `elapsedRealtime` 计时, 手机深度睡眠的时间也算: 锁屏睡过 10 分钟, 醒来就退出.
- 对已经在跑的同版本 server 执行 `open --idle`, 通过 `hello` 更新它的空闲时间, `hello` 返回实际生效的值.
- 退出顺序 (`shutdown` 和空闲退出相同): 停止接受新连接, 断开 UiAutomation, 回复成功 (只有 `shutdown` 需要), 进程退出. Go 收到 `shutdown` 的成功回复时, UiAutomation 已经释放.

### 创建 UiAutomation

照系统 `uiautomator` 命令的做法 (`/system/framework/uiautomator.jar` 里的 `UiAutomationShellWrapper.connect`), 只是连接参数不同:

1. 入口线程调 `Looper.prepareMainLooper()`. 和系统 uiautomator 一样只准备不 loop, 之后入口线程自己当请求线程.
2. 起一个 `HandlerThread` (它自己会 `Looper.prepare()`, 不要在它里面再准备主 Looper).
3. `new UiAutomation(handlerThread.getLooper(), new UiAutomationConnection())`.
4. `connect(FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)`. 无参的 `connect()` 等于 `connect(0)`, 会暂停手机上其他无障碍服务 (TalkBack, App 用到的无障碍功能), 对照 SDK 源码注释确认.
5. 配置窗口读取: 先 `getServiceInfo()` 拿到原配置, 在原 flags 上追加 `FLAG_RETRIEVE_INTERACTIVE_WINDOWS`, 再 `setServiceInfo()`. 不能新建配置或直接覆盖 flags, 否则会丢掉 `UiAutomationConnection` 默认带的 `FLAG_REPORT_VIEW_IDS` (资源 id), `FLAG_INCLUDE_NOT_IMPORTANT_VIEWS` 和事件订阅. 设置后重新读取确认标记都在, `setServiceInfo` 出错只写日志不抛异常, 所以不确认就不算就绪. 测试机上原 flags 是 `0x10012`, 追加后 `0x10052`.
6. 等 `getWindows()` 第一次返回非空 (最多 3 秒). 真机上刚设置完的一小段时间里窗口列表是空的, 不等的话第一次 `snapshot` 会报 `no_focused_window`.

线程分工:

- HandlerThread: 只接收无障碍回调, 只记录 toast, 不做阻塞操作. 在回调线程里阻塞等待会收不到自己要等的事件.
- 请求线程 (入口线程): 读树, 动作, 等待稳定.
- accept 线程: 接收连接, 检查身份, 请求线程忙时直接回 `busy` (见 "并发和手动操作").

隐藏 API:

- 构造函数, `UiAutomationConnection`, `connect(int)`, `disconnect()` 都是隐藏 API, 不在 `android.jar` 里, 用反射调用. 这些反射集中在一个小的 Java 适配类里.
- 外部 dex 在 `app_process` 里反射访问它们: 测试机 (小米 API 35) 上可以, 连接约 30 ms. 其他 ROM 和 API 版本仍要逐台验证. 失败时 server 在 logcat 写明阶段 (`api_level` (低于 API 34), `class_not_found`, `method_not_found`, `access_denied`, `connect_timeout`, `connect_failed`, `service_info`, `windows`, `display`), `open` 把日志附在 `server_start_failed` 里. 另一个 UiAutomation 已连接时 (比如 `uiautomator dump` 正在跑) 是 `connect_failed: ... already registered!`.
- 屏幕尺寸用隐藏的 `DisplayManagerGlobal.getRealDisplay(0)` 取 `Display`, 每次读树时 `getRealSize`, 跟随旋转. 系统 uiautomator 的 dump 也是这么取的.
- 依据: 2026-12-14 反编译测试机 (小米, API 35) 的 `uiautomator.jar`, 调用的就是这个 `(Looper, IUiAutomationConnection)` 构造函数; SDK 源码 API 33, 35, 36 都有它. 它标了 deprecated, 固定用 `DEFAULT_DISPLAY`, 手机单屏够用. 哪天某个 API 版本删掉它, 再换 `(Context, IUiAutomationConnection)` 版本.
- 不需要 Context, 不需要 `ActivityThread`.

### 通信

- 手机端监听抽象 unix socket `adbx`.
- 不用 `adb forward`. Go 直接连本机 adb server, 按 adb host 协议发两次请求: 先 `host:transport:<serial>`, 再 `localabstract:adbx`. 每次请求都是 4 位十六进制长度前缀加内容, 都要读 `OKAY` 或 `FAIL` 加错误信息. 之后就是到手机 socket 的原始字节流. 没有端口分配, 没有转发要清理, 多设备也不会端口冲突.
- 每条命令开头确定一次 adb server 地址和设备, 后面的推送, 启动, 通信都用这同一个结果:
  - adb server 地址和 adb 客户端的优先级一致: `ADB_SERVER_SOCKET` (只支持 `tcp:` 形式: `tcp:PORT`, `tcp:HOST:PORT`, `tcp:[IPv6]:PORT`), 其次 `ANDROID_ADB_SERVER_ADDRESS` / `ANDROID_ADB_SERVER_PORT`, 都没有时 `127.0.0.1:5037`. 调 `adb` 命令时用 `-H` / `-P` 传同一个地址.
  - 设备: 用 `-s` 或 `ANDROID_SERIAL`. 都没给时发一次 `host:devices`, 恰好一台状态为 `device` 的才自动选, 之后都用它的 serial. 离线或未授权的设备不算 (测试机旁边常挂着一个离线的无线调试设备).
- adb server 连不上时, 地址是本机 (`localhost` 或回环 IP) 就跑一次 `adb start-server` 再连, 和 adb 命令自己的做法一样, 每条命令最多一次, stderr 写一行 `adbx: the adb server at ... was not running; started it with ...`. `adb start-server` 不带 `-H` / `-P`: adb 从同样的环境变量读地址, 而带 `-H 127.0.0.1` 时 adb 拒绝启动 (`cannot start server on remote host`, 已实测). 远程地址只报错, 不启动. 启动失败报 `adb_unreachable`, 附 adb 的输出.
- 错误分开报告: adb server 连不上 (`adb_unreachable`), 没有设备, 多台设备, 设备离线或未授权 (`device_error`), 手机端 server 没在运行 (`server_not_running`). 除了上面的本机 adb server, 都不自动启动, 不自己猜.
- 手机上没人监听 `adbx` 时, adb 对 `localabstract:adbx` 回 `FAIL closed` (已真机验证), 只有这一种算 `server_not_running`. 这一步的其他 `FAIL`: 信息里有 `device` 的 (比如中途 `device offline`) 报 `device_error`, 其余报 `adb_error`, 都带原始信息. 所以 `close` 只在确认没有 server 时才说 `server not running`.
- 连上之后没收到响应就断开, 说明 server 中途关闭或崩溃, 报 `internal`, 动作可能已经执行.
- 超时: 连接的截止时间取自命令的 context (30 秒; `scroll --max` 超过 10 次时更长, 见 "滚动到目标"). `timeout` 的 message 写的是这条命令实际的时限. socket 截止时间先到时 (context 的计时还没标记) 也算 `timeout`, 不报成别的错.
- 推送 dex 和执行 `adb shell` 仍然调 `adb` 命令, 只有数据流走直连.

### 连接鉴权

抽象 socket 手机上任何 app 都能连, 不检查的话任意 app 都能借 shell 权限点击和读屏.

- server 对每个连接, 在读请求之前取 `LocalSocket.getPeerCredentials().getUid()`, 只接受 2000 (shell) 和 0 (root). 其他 uid, 以及取不到凭据时, 直接关闭并写 logcat.
- 信任边界: 信任设备上的 shell 和 root 身份. 拿到的是直接对端进程 (经 adb 进来时是 adbd) 的身份, 不是电脑上 Go 进程的身份. 第一版不做额外的认证协议.
- `hello` 里的 dex sha256 只用于版本比较, 不当身份凭证.
- 测试机上 adbd 以 `shell` 身份运行, 经它进来的连接被接受, 即 uid 2000.

### dex 部署和版本

- dex 通过 `go:embed` 打进 Go 可执行文件, 安装只需一个文件.
- 手机上只放一个 dex: 固定路径 `/data/local/tmp/adbx-server.dex`, 先推临时名再 `mv` 覆盖. 不按版本号起名, 避免旧版本越积越多. server 不写任何文件, 控件树只在内存里.
- 版本的唯一依据是 dex 的 sha256:
  - `open` 先发 `hello`. server 在跑且返回的 sha256 等于内嵌 dex 的, 直接复用.
  - server 在跑但 sha256 不同 (旧版本), 先发 `shutdown`, 再部署新版.
  - 部署时比对 `adb shell sha256sum /data/local/tmp/adbx-server.dex`, 不同才推.
  - 启动时 Go 把 sha256 作为参数传给 server, server 在 `hello` 里原样返回.
  - 除 `hello` 和 `shutdown` 外, 每个请求都带 Go 内嵌 dex 的 sha256. 和 server 自己的不同 (或没带) 时报 `version_mismatch`, 什么都不执行, 提示重新 `open`. 否则新版 Go 发的新字段 (`sel`, `until`) 会被旧版 server 忽略: `scroll id=list down --until ...` 会变成在焦点窗口滑一次并报成功. 这个检查从加选择器的这一版 server 开始才有, 更早的 server 不认识这个字段, 只能靠 `open` 升级.

## 命令的实现

命令的用法见 README 的 "命令". 下面是各命令背后的规则和取舍.

### doctor

给第一次用的人自查, 按顺序检查, 前一项失败时依赖它的项输出 `skip` 和原因:

| 项 | 怎么查 | 失败时 |
|---|---|---|
| `adb` | PATH 里找 `adb`, 跑 `adb version` | 提示装 Platform-Tools |
| `adb server` | 发 `host:version`; 本机地址没在运行时会自动启动 (见 "通信") | 原样带 `adb_unreachable` |
| `device` | 选设备同其他命令; `host-serial:<serial>:get-state` 必须是 `device` (`-s` 给的 serial 其他命令不预先查) | 设备不存在, 离线, 未授权 |
| `android` | `ro.build.version.sdk` 至少 34. 和 server 启动时的 `api_level` 检查是同一条要求, 这里提前说明原因 | 写明版本和要求 |
| `input` | 只有小米 (`ro.product.manufacturer` 为 Xiaomi, 红米和 POCO 也是) 查 `persist.security.adbinput=1`. 其他厂商没有不产生副作用的检查办法, 输出 `skip`, 提示 `inject_denied` 就是系统拦了注入 | 提示打开 "USB 调试(安全设置)" |
| `uiautomation` | server 已在运行就用 `hello` 的结果 (版本不同也算通过, 提示 `open` 会替换). 没在运行就照 `open` 推送 dex, 启动 (空闲退出 60 秒, 防止下一步失败时一直占着), 等 `hello`, 再 `shutdown` | 带 `server_start_failed` 的阶段和日志 |

- doctor 会短暂占用 UiAutomation, 和 `open` 一样不要和 `uiautomator dump`, Maestro 同时跑. 它不点击, 不注入按键.
- 失败时最后一行 stderr 是 `error doctor_failed: N check(s) failed`.

### 快照: 读哪些窗口

用 `getWindows()` 读窗口 (需要 "创建 UiAutomation" 第 5 步的配置), 再按下面的规则选:

1. 以有输入焦点的窗口 (`isFocused`) 为准, 只输出它和层级比它高的窗口 (弹窗, 菜单, 悬浮窗, 键盘; 系统层见第 5 条). 比它低的 (被弹窗压住的页面) 不输出, 否则 agent 会去点被挡住的控件, 实际点到弹窗外面把弹窗关掉.
2. 找不到焦点窗口 (一般是正在切换页面) 时返回 `no_focused_window`, 不去猜.
3. 焦点窗口的根节点读不到 (`getRoot()` 返回 null) 时, 在等待预算内重读, 一直读不到返回 `root_unavailable`. 层级更高的窗口读不完整 (根节点或部分子节点为 null) 时, 窗口标 `[partial]`. 读取失败不当成节点全部消失, 不完整的树不当差异基准.
4. 键盘窗口不展开按键, 只输出一行 `# keyboard`. 输入走 `fill`, 收起键盘用 `key back`.
5. 系统层默认不输出: 不是焦点窗口, 类型也不是 App (`TYPE_APPLICATION`) 或键盘 (`TYPE_INPUT_METHOD`) 的窗口. 包括状态栏, 导航栏, 通知横幅, 音量条, 无障碍悬浮按钮的菜单 (都是 `TYPE_SYSTEM`), 其他无障碍服务的浮层 (`TYPE_ACCESSIBILITY_OVERLAY`), 放大浮层, 分屏分隔条. 按类型判断, 不靠窗口名字 (各家 ROM 名字不同).
   - 为什么: agent 要操作的是前台 App. 系统层每次都输出时, 状态栏时间每分钟都变, 每次差异里都有它; 开了无障碍悬浮按钮的手机上, 每条快照, 动作和 `wait` 的输出里都有那个菜单 (真机反馈). 菜单里的条目点一下就开关对应的无障碍服务, 选择器不该能匹配到它.
   - 不输出也不读它们的节点 (读树更快, 浮层的动画不影响稳定判断), 但它们的区域仍参与遮挡判断: 挡住的控件标 `[covered]`, 点击点避开它们.
   - App 自己的窗口 (`TYPE_APPLICATION_OVERLAY` 悬浮窗, PopupWindow) 和获得焦点的系统窗口 (展开的通知栏, 系统对话框) 照常输出.
   - `snapshot --all` 输出焦点窗口以上的全部窗口, 包括系统层, 系统层的节点也有 ref, 可以用 @ref 操作. 只有这一条命令读系统层: 选择器, 动作后的差异和等待都只看默认范围. 所以 `--all` 之后的下一个动作, 窗口数和交付的树不同, 给完整快照.
   - 以前只过滤贴边的窄条 (状态栏, 导航栏), 其余系统窗口都输出. 小米上已确认状态栏 (systemui) 和手势导航条 (miui.home) 都是 `TYPE_SYSTEM`; 红米 API 36 上无障碍悬浮菜单是 systemui 的 `FloatingMenu` 窗口 (`TYPE_NAVIGATION_BAR_PANEL`, 对应 `TYPE_SYSTEM`).
6. toast 不用特殊处理: 测试机上 toast 显示期间窗口列表没有变化 (toast 不可触摸, 不进无障碍窗口列表). toast 走事件, 见 "toast".
7. 每个窗口输出一行标题 `# "<窗口标题>" (<包名>)`, 标题为空时只写包名, 都为空时写 `# window <id>`. 带包名是为了让 agent 一眼看出前台 App 换没换, 不用另外跑 `dumpsys`.
8. 输出顺序: 焦点窗口在前, 比它高的窗口按层级从低到高跟在后面 (所以键盘行在最后).

### 快照: 节点

- 保留的节点: 可交互 (clickable, long-clickable, editable, checkable, scrollable), 或有 text / content-desc.
- 不可见的节点 (`isVisibleToUser()` 为 false) 和它的子树不输出, 和系统 `uiautomator dump` 一样. 否则 ViewPager 的屏外页, 列表里滚出屏幕还没回收的项都会混进来.
- 纯布局容器 (不可交互也没文字) 不输出, 子节点上提一层, 缩进表示层级.
- 合并文字: 可点击或可长按的节点 (不可编辑, 不可滚动) 自己没有 text / desc, 里面 (只看可见的) 也没有别的可交互节点时, 把里面每个节点的文字 (没有文字就用描述) 用 ` | ` 拼成它的文字, 子节点不再单独输出. 列表项因此一行就够. 拼之前的每一段另外记下, 给 `text=` 选择器用 (见 "选择器").
- 输出的节点都带 ref, 只有判定为 `[covered]` 的不带 (遮挡见 "动作: 点在哪里"). 不输出坐标, 省 token.
  - ref 的意思是 "可以点这里", 不是 "App 声明了可交互". WebView (H5) 页面的按钮, 放在自己处理触摸的容器里的文字, 在无障碍树里常常不是 clickable, 只给可交互节点 ref 的话 agent 就点不到它们.
  - 不给不可交互的节点加标记, agent 靠类名 (`Button`, `TextView`) 和文字判断. 点了没反应的结果就是 `no UI change`, 没有坏处.
- 节点既没文字也没描述时, 输出资源 id 的短名 (`#iv_search`), 给国内 App 里没写无障碍描述的图标按钮一个线索. 有文字的节点不输出资源 id.
- 输入框显示的是提示文字时 (`isShowingHintText`) 标 `[hint]`, 免得把 "请输入手机号" 当成已经填的内容.
- 密码框 (`isPassword`) 不返回内容, server 就不发, 只标 `[password]`, 为空时再标 `[empty]`.
- 长文字每个节点最多显示 100 字, 后面写成 `…(+1134 chars)` (还剩多少字). `snapshot --full` 不截断.
- 转义: 所有来自 App 的字符串 (文字, 描述, 窗口标题, toast) 都放在双引号里, 换行, 引号, 反斜杠和控制字符都转义 (`\n` `\"` `\\` `\u001b`). 保证每个节点固定一行, App 文字里的换行伪造不出 `page changed` 或 `@ref` 行. agent 应该把引号里的内容只当数据看.
- 每行: 缩进, ref, 短类名, 文字或资源 id, 状态标记. 有文字时显示文字, 描述和文字不同时再加 `desc="..."`; 没有文字时显示描述; 都没有才显示资源 id.
- 状态标记: `[checked]` `[selected]` `[focused]` `[disabled]` `[covered]` `[hint]` `[password]` `[empty]` `[long]` (能长按) `[scroll...]`. `[disabled]` 只标在可交互的节点上 (纯文字节点的 enabled 没有意义); `[covered]` 所有节点都判断.
- 可滚动容器标出还能往哪个方向滚, 只认明确的上下动作 `ACTION_SCROLL_UP` / `ACTION_SCROLL_DOWN`:
  - `[scroll:down]` 在顶部, `[scroll:up,down]` 在中间, `[scroll:up]` 到底.
  - 只声明了通用的 `ACTION_SCROLL_FORWARD` / `BACKWARD` 时只标 `[scroll]`, 不推断方向: 横向列表的 FORWARD 是往右 (对照 `HorizontalScrollView` 源码确认).
  - 方向一变, 差异里就有这个节点的 `~` 行, agent 据此判断到顶或到底.
  - 真机结果 (小米 API 35): 系统设置 "我的设备" 页的 ScrollView 标 `[scroll:down]`; 设置首页, 搜索结果的 RecyclerView 和桌面只标 `[scroll]`. ListView 和 Compose 列表还没测. 所以 `[scroll]` 很常见, agent 只能靠滚动后的差异判断有没有到头.

示例 (`kqm` 是这次 server 进程的 ref 前缀, 见 "ref"):

```
# "登录" (com.example.app)
@kqm1 EditText "请输入手机号" [hint] [focused]
@kqm2 EditText [password] [empty]
@kqm3 Button "获取验证码" [disabled]
@kqm4 TextView "登录即同意用户协议"
@kqm5 CheckBox "记住我" [checked]
@kqm6 ImageView #iv_close
@kqm7 RecyclerView [scroll:down]
  @kqm8 LinearLayout "张三 | 晚上一起吃饭吗 | 14:20" [long]
# keyboard
```

### ref

- 格式 `@<前缀><序号>`. 前缀是 server 每次启动时随机生成的 3 个小写字母, 序号在本进程内递增, 不重复使用. server 重启后旧 ref 的前缀一般对不上, 报 `stale_ref`. 前缀只有 26³ = 17576 种, 新旧进程碰巧同前缀 (约 1/17576) 时旧 ref 可能查到新进程里同号的控件, 这时还有动作前的内容比对 (下面第 2 步) 兜着, 内容也一样才会执行.
- 跨快照保持不变: 控件身份用 `AccessibilityNodeInfo` 的 `equals` / `hashCode` (只比 windowId 和 sourceNodeId, 对照源码确认). 上一次交付的树里已有的控件, 在新树里复用原来的 ref.
- 只保存两棵树: 上一次交付给电脑的, 和正在读的. "交付" 指响应完整写到 socket 上: 写失败 (客户端已超时断开) 时 ref 和差异基准都不变, 这次的 toast 也留给下一次响应. 消失的控件释放引用, 不为进程里出现过的所有控件保存 ref, 避免常驻时内存一直涨.
- 快照里每个节点的内容 (类名, 文字, 合并后的文字, 资源 id, 状态) 单独保存. `refresh()` 会改写节点对象本身, 它得到的结果只用于本次确认, 不改写差异基准.
- ref 不在上一次交付的树里时返回 `stale_ref`, 不去猜对应的新控件.
- 带 ref 的动作执行前再确认一遍, 防止快照之后界面已经变了 (比如有人手动切页面, 滚动列表). 确认前先 `clearCache()`, 和读树一样只看当前状态:
  1. 对节点调 `refresh()`, 返回 false (控件已不在界面上, 对照源码确认) 时报 `stale_ref`.
  2. 比对内容: 类名, 文字或描述, 资源 id 和快照里的不一样时报 `target_changed`. 快照和确认用同一段代码算节点内容 (合并文字, 密码框不给文字都一样), 合并时有子节点读不到也报 `target_changed`. 列表滚动时系统会把同一个控件拿去显示别的内容, `refresh()` 仍然成功, 只能靠比对内容发现. 位置变了但内容没变是允许的.
  3. 可交互的控件禁用时报 `disabled`, 不做无意义的注入. 是否可交互按刷新后的节点算, 纯文字节点不查这一项, 和快照里 `[disabled]` 的规则一致.
  4. 控件所在的窗口必须还在, 并且是焦点窗口或比它高的窗口 (也就是快照会输出的窗口). 窗口没了报 `stale_ref`; 窗口掉到新的焦点窗口后面 (比如快照之后弹出了对话框) 报 `covered`. `fill` 也查这一项.
  5. 用刷新后的位置重新算点击位置和遮挡 (见下一节), 不用快照时记下的位置.

### 选择器

不知道 ref 时 (刚用 `am start` 打开页面, 要找的控件还在屏幕外, 等一段文字出现), 用选择器指定控件.

- 写法, 每个选择器只有一项:
  - `text=文字`: 快照引号里显示的内容和它完全相等. 比的是节点文字 (合并后的文字也算, 输入框显示提示时就是提示文字), 描述, 或合并前的某一段, 任一个相等就算. 比合并前的段是因为同一个字段在列表里被合进卡片, 在详情页是单独的节点: 只比整行时, 同一个 `text=` 在一个页面能找到, 换个页面就找不到 (真机反馈). 按段比而不是把合并后的文字按 ` | ` 切开, App 文字里本身带 ` | ` 也不会切错.
  - `text~=文字`: 文字或描述包含它.
  - `id=名字`: 资源 id 短名相等, 即快照里 `#` 后面的部分 (`com.example:id/iv_close` 写 `id=iv_close`). 快照只在没文字时显示资源 id, 但匹配不受这个限制, 所有节点都比. 密码框没有文字, 只能用它.
- 不做大小写, 空白, 全角半角的归一化, 照原样比.
- 只在快照 (不带 `--all`) 会输出的节点里找: 焦点窗口和比它高的窗口 (不含系统层), 精简后保留的节点 (见 "快照: 读哪些窗口" 和 "快照: 节点"). 快照里看不到的, 选择器也找不到.
- 用在 `tap`, `fill`, `scroll` 的目标上时, server 当场读一次树来找, 不用上一次交付的树, 所以不需要先 `snapshot`. 只读一次, 不等界面稳定: 页面还在加载时先 `wait`.
  - 找到 0 个报 `not_found`, 多于 1 个报 `ambiguous` (带个数), 都不执行动作. 不按 "可点击的优先" 之类的规则猜, 换更具体的写法, 或 `snapshot` 后用 @ref.
  - 读到的树不完整 (有 `[partial]` 窗口) 时, 只找到 1 个也报 `ambiguous`: 读不到的部分可能还有一个, 唯一性无法确认. 1 个都没找到时 `not_found` 的 message 注明有部分读不到.
  - 找到唯一一个后, 和 @ref 走同样的执行前确认 (见 "ref" 第 1 到 5 步). 找目标的那次读树会把节点缓存填满, 而 `refresh()` 只刷新节点本身, 合并文字时读的子节点仍来自缓存, 所以确认前再清一次缓存.
  - 一条命令里有两个选择器 (`drag text=A text=B`) 时, 两个都在同一次读树里找, 只读一次, 两头也就是同一时刻的屏幕. 各自的执行前确认仍分别做.
  - 还没注入任何事件时, 找目标的这次读树同时当作等稳定的第一次采样 (`scroll 选择器 方向 --until` 开始前的那次等稳定), 少读一次.
- 用在 `wait` 和 `scroll --until` 上时, 匹配到几个都算成功, 结果里每个匹配的节点输出一行 `match`, 带 ref.
- 选择器的写法由 Go 解析成协议里的对象, 匹配规则只在 server.

### 动作: 点在哪里

- 可见区域 = 节点的 `getBoundsInScreen` ∩ 屏幕 ∩ 所属窗口的可触摸区域 (`AccessibilityWindowInfo.getRegionInScreen`), 并要求 `isVisibleToUser()`. 再减去层级更高的窗口 (包括没输出的状态栏, 导航栏和键盘) 的区域.
- 点击位置取可见区域里的一点, 优先中心. 可见区域为空时报 `not_visible`; 节点本身可见但整块被更高窗口挡住时报 `covered`, 快照里标 `[covered]` 且不给 ref.
- 可见区域不是一个矩形时, 中心不在区域里就取区域里面积最大的矩形的中心.
- 滑动单独处理, 不沿用点击的中心点: 滑动路径在控件的可见区域 (已减去键盘, 导航栏等更高窗口) 里计算, 起点和终点都在区域内. 横向滑动 (`left`, `right`) 取区域里最宽的一块矩形, 沿它的中线从 5/6 宽度滑到 1/6 (或反过来), 宽度不到 200 px 报 `not_visible`. 横向比纵向滑得远: 横向内容多半是分页的 (轮播图, tab 页, 桌面), 不带惯性时 ViewPager 要拖过约 60% 才翻页; 真机上慢速拖 50% 小米桌面不翻页, 拖 2/3 翻页; 同一横带里的块不会相接 (区域会合并相接的块), 所以横线只能在一块里. 纵向滑动找区域里最长的一段连续竖线: 区域是按纵向排好的一条条横带, 侧边的悬浮按钮会把一条横带切成左右两块, 单看一块都很矮, 但按钮旁边的竖线可以从上贯穿到下. 候选的 x 是区域外接矩形的中线和每一块的中线, 对每个 x 把上下相接的块连起来, 取最长的一段. 沿这条线从 3/4 高度滑到 1/4 高度 (或反过来), 距离是这段长度的一半. 最长的一段也短于 200 px 时报 `not_visible`.
- 识别不了的情况: 同一个窗口内部的遮罩层, 底部弹出面板, 自定义的触摸分发. 无障碍信息表达不了这些, adbx 不承诺一定点中目标.
- 看不到或点不了的情况 (在一个业务 App 上实测):
  - 控件自己处理触摸, 没标 clickable, 文字是画出来的: 底部导航栏的 4 个 tab 在树里只有不可点击, 没有文字和资源 id 的 RelativeLayout 和 ImageView, 快照里完全没有. 只能截图后 `tap X Y`, 或者 App 给它们加 `contentDescription` 和 clickable.
  - WebView (H5) 页面: 网页里的按钮不是 clickable 节点, 只是带文字的节点. 现在所有输出的节点都有 ref, 可以直接 `tap @ref` 点文字中心.

### 动作和等待

- `tap @ref` 和 `tap X Y` 走同一条路: 往坐标注入触摸 (按下 50 ms 后抬起). 不用 `ACTION_CLICK`, 它在自定义控件上经常不生效. `tap X Y` 在屏幕外报 `bad_request`.
- `tap --long` 同一条路, 按住 1 秒再抬起. 不读系统设置: 读设置要 Context, 1 秒已经超过默认阈值 (400 ms) 和无障碍里的 "中" 档. 用户把长按延迟设成 "长" (1.5 秒) 时用 `--hold 2s`. `--hold` 范围 1 ms 到 10 s, 短于系统长按阈值就是普通点击. 1 秒的默认值只在 Go 里, 协议里一律是 `hold_ms`.
- `scroll` 也是注入滑动, 不用 `ACTION_SCROLL_*` 动作, 理由同 tap. 不给目标时用焦点窗口的可见区域 (不是整个屏幕, 免得从键盘或导航栏上起手). `up` 表示看上面的内容 (手指往下拖), `down` 相反; `left` 表示看左边的内容 (手指往右拖), `right` 相反. 横向滑动的起点离区域边缘 1/6 宽度 (全屏时 180 px), 避开系统的边缘返回手势.
- 滑动: 300 ms, 到终点后停 100 ms 再抬起, 抬起时没有速度, 不触发惯性滚动. 这样每次滚动的距离可预期 (纵向约半个可见区域, 横向约 2/3), 前后两屏有重叠, 不会跳过列表项.
- 移动 (`scroll`, `swipe`, `drag`, `pinch` 共用, 在 `Motion.java`):
  - 每帧发一个移动事件. 帧长取屏幕支持的最高刷新率 (`Display.getSupportedModes()`): 红米 API 36 空闲时 60 Hz, 一被触摸就切到 120 Hz, 动作前读到的当前刷新率偏低; 按最高刷新率发, 每一帧都有新位置, 多出来的事件 App 会合并到同一帧. 屏幕报不出刷新率时报 `internal`.
  - 按绝对时间排: 第 k 个事件在移动开始后 k 帧发, 某次注入慢了就跳到下一个帧边界, 不补发错过的帧, 手势总时长不会被拉长. 位置按发出那一刻已用的时间算, 不按第几步算.
  - 缓入缓出 (smoothstep, `3t² - 2t³`): 起步和结束都慢, 中间最快 (平均速度的 1.5 倍). 结束时手指已经停下, 列表不会急停.
  - 移动事件不等结果 (`injectInputEvent(event, false)`, 进了系统的输入队列就返回), 按下, 最后一次移动和抬起仍同步注入. 同步注入要等 App 处理完才返回, 而 App 只在下一帧统一处理移动事件, 所以每个同步的移动都要等一帧以上: 旧版每步 30 ms 的 sleep 加上十几 ms 的注入, 实际每 41.6 ms (5 帧) 才动一次. 队列按注入顺序分发, 同步的抬起返回时前面的移动都已处理完, 动作完整结束后才开始等稳定这一点不变.
  - 终点停 100 ms: 系统的 `VelocityTracker` 把超过 40 ms 没有移动当成手指已停 (`ASSUME_POINTER_STOPPED_TIME`), 抬起时速度为 0; 真机上抬起后没有一帧惯性 (见 "真机验证"). 拖动也需要这段停顿让目标识别放下的位置.
- 触摸事件用手指工具类型 (`TOOL_TYPE_FINGER`), 来源 `SOURCE_TOUCHSCREEN`. 除了上面的移动事件, 都同步注入 (`injectInputEvent(event, true)`).
- 下拉刷新不单独做命令: 列表已在顶部 (没有 `up` 方向) 时再 `scroll up`, 手指从可见区域 1/4 高度拖到 3/4, 就是一次下拉, 按比例算, 和分辨率无关. 真机上 (业务 App A 的列表, 带文字的经典刷新头) 触发了刷新: 差异里出现 "正在刷新…" 和 "上次更新" 两行, App 的网络日志里重新请求了第一页.
  - 等刷新结束用 `wait --gone @ref`, ref 是下拉后差异里新出现的刷新头那一行: 不依赖文字, 每个 App 的刷新头文字不同 (正在刷新, 刷新中, 加载中, 英文). 见 "等待".
  - 刷新快时, 刷新头在动作的等稳定期间就出现又消失, 差异是 `no UI change` (真机上连续两次下拉, 第二次就是这样). 刷新头不在控件树里 (SwipeRefreshLayout 的刷新圈) 时也没有那一行, 只能等预期的新内容.
  - 所以 `wait --gone @ref` 只适用于刷新头是带文字控件的 App (经典下拉头). 哔哩哔哩首页是 SwipeRefreshLayout 式的刷新圈, 控件树里一直没有它; 它刷新约 1.2 s 就完成, 在 `scroll up` 的等稳定期间结束, 返回的已经是刷新后的内容 (列表项全换了, 给完整快照).
  - 刷新有没有触发, 有没有完成, adbx 仍然判断不了 (也可能只是边缘回弹, adbx 看不到网络), 不报 "刷新成功".
- 注入: 每个注入事件 (按下, 移动, 抬起, 按键按下和抬起) 都检查 `injectInputEvent` 的返回值.
  - 返回 false 报 `inject_failed`. false 不代表事件没送到: 它内部吞掉 `RemoteException` 时返回 false, 同步等待目标处理超时也返回 false (事件可能已经分发), 所以这时 `dispatched` 为 true. 不等结果的移动事件返回 false 表示没进输入队列; 这时按下已经送出, `dispatched` 同样为 true.
  - 抛 `SecurityException` 报 `inject_denied` (小米没开 "USB 调试(安全设置)" 时就是这个). 这是注入前的权限检查, 事件确定没送出.
  - 任何事件 (包括第一个按下) 失败 (返回 false 或抛任何运行时异常), 而之前已经有注入调用返回过 (`dispatched` 为 true, 事件可能已送到) 时, 补发触摸取消 (`ACTION_CANCEL`) 或再发一次按键抬起, 补发失败写日志, 报原来的错误, 不报成功. 第一个按下就被拒绝 (`inject_denied`) 时什么都没送出, 不补发.
  - 注入的 `MotionEvent` 由调用方回收 (`injectInputEvent` 的文档要求), 每个事件注入后立即 `recycle()`.
  - 注入成功只说明系统收下了事件, 不代表业务操作成功.
- `fill`:
  - 执行前检查: ref 确认 (见 "ref", 包括窗口检查); 控件禁用报 `disabled`; 不可编辑 (`isEditable`) 或没声明 `ACTION_SET_TEXT` 报 `not_editable`. 不要求可见: `ACTION_SET_TEXT` 不靠触摸, 输入框被键盘挡住或滚出屏幕也能填.
  - `performAction(ACTION_SET_TEXT)` 返回 false 报 `set_text_failed`. 它等应用回复超时也返回 false, 文字可能已经设上, 所以 `dispatched` 为 true.
  - 返回 true 也不代表输入框里就是请求的文字: 输入框可能限制长度, 过滤字符或自动格式化 (`setText` 会走 `InputFilter`, 对照 `TextView` 源码确认). 读回用的是这次返回的那棵稳定的树 (按控件身份找到输入框), 和 agent 看到的是同一时刻; 和请求不一致时输出一行 `text differs: "<实际内容>"`. 输入框不在这棵树里 (滚出屏幕, 页面已经切走) 时读不回来, 输出一行 `text not verified: field is no longer on screen`. 密码框读不了, 不比对. 不自动重填.
- tap, scroll, fill, key, swipe, drag, pinch, `keyboard hide` 都在动作完整结束后开始等界面稳定 (见下一节), 再返回结果.

### 手势

- `swipe X1 Y1 X2 Y2`: 按下, 按住 `--hold` (默认 0), 在 `--duration` (默认 300 ms, 最长 10 s) 内移动 (见 "动作和等待" 的移动), 到终点停 100 ms 再抬起. 两个坐标都要在屏幕内, 否则 `bad_request`.
  - 任何 `--duration` 都不带惯性 (真机核实, 见 "真机验证"): 终点的停顿让抬起时速度为 0, 缓出也让结束时的速度接近 0. 以前文档说 "想要惯性就把 `--duration` 设短", 不对: 旧版 50 ms 只够发 1 个移动事件 (每步 30 ms), 列表根本没动. 不加惯性选项: `scroll` 和 `swipe` 都要滑动距离可预期; 要惯性 (快速甩列表) 用 `adb shell input swipe X1 Y1 X2 Y2 50`, 它到终点立刻抬起, 带着速度.
- `drag 起点 终点`: 和 `swipe` 同一个协议命令, 两头是目标 (`@ref` 或选择器), 按 "动作: 点在哪里" 的规则各取一个点 (可见区域中心). 两头都在注入前确认, 任何一头失败都不注入. 默认先按住 1 秒 (列表拖动排序, 桌面图标都要先长按才进入拖动), 再用 1 秒移过去 (慢一点, 列表才来得及跟着换位), 停 100 ms 让目标识别到放下的位置. `--hold 0s` 就是两个元素之间的普通滑动, 比如拖滑块.
- 拖动过程中界面在变 (列表换位, 自动滚动), 终点是按下前算好的位置, 不会跟着移动.
- `pinch [目标] in|out`: 在目标的可见区域 (不给目标时焦点窗口的可见区域) 里取面积最大的矩形, 两根手指在它的中心水平线上, 离中心从短边的 1/10 移到 2/5 (`out`, 放大) 或反过来 (`in`, 缩小), 500 ms. 短边不到 200 px 报 `not_visible`. 事件顺序: 第一指 `ACTION_DOWN`, 第二指 `ACTION_POINTER_DOWN`, 双指 `ACTION_MOVE`, 第二指 `ACTION_POINTER_UP`, 第一指 `ACTION_UP`; 中途失败补发 `ACTION_CANCEL`.
- 目标不处理缩放时, 第一根手指按下后只在横向移动, 没离开按下的控件, 抬起时可能被当成点击: 真机上对业务 App A 的列表 `pinch id=rv_list out`, 打开了中心偏左那一项的详情页 (新旧两版都这样). adbx 不判断目标能不能缩放.

### 键盘

- `keyboard`: 看快照会输出的窗口 (焦点窗口和比它高的) 里有没有输入法窗口 (`AccessibilityWindowInfo.TYPE_INPUT_METHOD`), 输出 `keyboard shown` 或 `keyboard hidden`. 和快照里的 `# keyboard` 行, `keyboard hide` 之后的检查是同一个范围. 窗口列表和节点一样有缓存, 查之前先清. 找不到焦点窗口时报 `no_focused_window`, 不当成键盘没弹出. 不读控件树, 不改差异基准.
- `keyboard hide`: 有输入法窗口时注入一次返回键 (键盘弹出时返回键先收键盘, 不退页面), 再等界面稳定; 稳定的树里还有键盘报 `keyboard_shown`. 没有键盘时不注入任何事件, 只等稳定后返回差异 (一般是 `no UI change`). 这是和 `key back` 的区别: 键盘已经收起时 `key back` 会退回上一页.
- 查键盘和按返回键之间键盘自己收起了 (很少见), 返回键就会退页面, 结果会是 `page changed`.
- 点输入框后检查有没有被键盘挡住 (`FocusedInput.java`). 点了输入框, 页面没把它滚到键盘上方, 下半截或整个输入框就看不见了; 测试时容易漏看, 快照里输入框整行不见时也没有任何提示, 所以 `tap` 主动报.
  - 什么时候查: `tap` 前后各读一次焦点窗口里有输入焦点的可编辑节点 (`findFocus(FOCUS_INPUT)` 且 `isEditable`) 和盖在焦点窗口上的键盘窗口. 点击后有键盘, 并且点击前没有键盘或焦点换了输入框, 才检查, 也就是点的是输入框. 键盘一直在, 焦点没变的点击不查: agent 自己把输入框滚走后再点别处, 不报.
  - 露出的高度: 节点的屏幕范围 (系统按父布局裁剪过, 页面随键盘缩短后被挤出一截的输入框会变矮) ∩ 所属窗口, 再减去键盘窗口 (窗口不随键盘缩短时, 输入框留在键盘下面); `isVisibleToUser` 为 false 算 0. 本身的高度用 `getBoundsInParent`: 已弃用, 但它就是 View 的 drawing rect, 不裁剪. 露出的高度小于本身的高度时, 响应多一个 `input_hidden`, 文字输出多一行 `input not fully visible`. 露出一部分时节点在树里, 带 ref. 整个看不见时没有 ref: 被挤出可见区的节点不在树里; 整个在键盘下面的, Android 15 上 `isVisibleToUser` 也是 false, 同样不在树里 (见 "真机验证").
  - 只比高度: 键盘从下方挡. 只算键盘和裁剪, 其他窗口, 同一窗口里画在输入框上面的底栏和遮罩都不管, 无障碍信息也表达不了后者. 输入框有纵向缩放 (`scaleY` < 1) 时屏幕高度本来就比本身矮, 会误报; 业务页面的输入框基本不缩放.
  - 每次 `tap` 多读两次焦点 (前后各一次窗口列表, 根节点和 `findFocus`).

### 截图

- `screenshot 文件`: 用 `UiAutomation.takeScreenshot()` 截整个屏幕, 按扩展名编码成 PNG 或 JPEG (质量 85), base64 放在响应里, 由 Go 写到电脑上的文件. 手机上不写文件. 不读控件树, 不改 ref 和差异基准.
- `--refs`: 先按 snapshot 的规则等稳定, 分配 ref 并交付这棵树 (和 snapshot 一样成为差异基准), 再截图, 在每个有 ref 的元素上画框, 左上角写 ref (不带 `@`). 输出先一行 `screenshot 文件 (宽x高 格式)`, 再是完整快照, 图和文字里的 ref 是同一套. 嵌套元素的标签都在左上角, 会叠在一起.
- 画 ref 标签要用字体. App 进程启动时由 system_server 发来系统字体表, `app_process` 起的进程没有, `Typeface.DEFAULT` 是 null, 一画文字就在 native 层断言失败, 整个 server 进程退出 (HyperOS API 36 上实测). 所以第一次 `--refs` 时用反射调隐藏的 `Typeface.loadPreinstalledSystemFontMap()` (zygote 预加载用的同一个方法) 加载一次, 加载后仍没有默认字体报 `screenshot_failed`.
- 截图和画好的位图在成功和失败时都会释放. 实测连续 90 次 `--refs` (1440x3200), native 堆在 20 到 38 MB 之间来回, Java 堆稳定在约 43 MB, 没有一直涨.
- 用途: 控件树里看不到的东西 (自己画的控件, 游戏, 没有描述的图标, 见 "动作: 点在哪里" 里底部导航栏的例子), 看图后用坐标 `tap X Y`.
- 设了 `FLAG_SECURE` 的页面 (支付, 部分银行 App) 截出来是黑的, 这是系统限制.

### 等待

`wait 选择器` 等一段文字或一个控件出现, `wait --gone 选择器` 等它消失 (加载圈, "提交中"), `wait --gone @ref` 等上一次输出里的某个控件消失 (下拉后的刷新头). 解决 "要等网络的页面" 里 500 ms 内没反应就先返回的问题, 不用 agent 反复 `snapshot`.

- 每 200 ms 读一次树 (和等稳定同样的读法: 先 `clearCache()`), 看条件成立没有. 成立后再按 "界面稳定的判定" 等稳定, 刚才那次读取就是等稳定的第一次采样 (不再从头读). 在稳定的树上再查一次, 仍成立才算成功; 等稳定的过程中又变回去 (闪一下就没了), 继续轮询.
- 等稳定用完预算而最后一次读取失败时报那次读取的错误 (见 "界面稳定的判定"), 当作没成立继续轮询. 屏幕一直在变但读得到时 (动画, 倒计时), 用最后一次读到的树判断, 结果带 `unstable`.
- 最后一次读取不晚于截止时间开始, 截止之后不再发起新的读取.
- `--gone` 要求读到的树完整 (没有 `[partial]` 窗口): 读不全时找不到节点不代表它没了. 读取失败 (找不到焦点窗口, 根节点读不到) 时两种条件都不算成立, 继续轮询.
- 成功时和动作一样, 对上一次交付的树给差异或完整快照 (见 "差异和完整快照"), 前面加 `match` 行列出匹配的节点. `--gone` 没有 `match` 行.
- `--timeout` 默认 10 s, 最长 20 s. 加上之后最多 5 s 的等稳定, 仍在命令总共 30 s 之内. 到时间条件没成立报 `wait_timeout`, message 写明最后一次没成立的原因 (`not on screen`, `still on screen`, `screen only partly readable`, 或读取失败的错误码).
- 不注入任何事件, 不算动作: 失败响应没有 `dispatched`.

`wait --gone @ref`:

- 为什么: 等刷新头消失原来只能写 `wait --gone "text~=正在刷新"`, 每个 App 的文字不同, agent 得先猜文字. 下拉后的差异里本来就有刷新头那一行和它的 ref, 等这一行消失不依赖文字.
- ref 按 "ref" 的规则查: 不在上一次交付的树里, 或来自别的 server 进程, 报 `stale_ref`. 不做执行前的内容确认: 不动它, 只看它在不在.
- 按控件身份找 (和 ref, 差异同一套身份, 见 "ref"), 在读到的树里找不到这个控件才算消失, 也就是差异里会出现它的 `-` 行. 只是文字变了 (`正在刷新…` 变成 `刷新完成`, 差异里是 `~` 行) 不算消失; 要等文字变掉用选择器. 按身份而不按内容, 是为了和差异对得上, 也不会因为一个一直在变的数字 (进度百分比) 提前返回.
- 只能和 `--gone` 一起用: ref 来自上一次输出, 控件已经在屏幕上了, 等它出现没有意义. 没带 `--gone` 时 Go 报用法错误 (退出码 2), server 报 `bad_request`.
- ref 在系统层 (只有 `snapshot --all` 会给系统层 ref) 时报 `bad_request`: `wait` 不读系统层, 那个控件一读就 "消失" 了, 会假成功.
- 其余和选择器的 `--gone` 一样: 要求树完整, 读取失败继续轮询, 成立后等稳定再确认, 超时报 `wait_timeout ... still on screen`.

### 滚动到目标

`scroll [目标] 方向 --until 选择器`: 在列表里一直滑, 直到选择器出现.

- 先等界面稳定 (见 "界面稳定的判定") 看一次, 已经找到就不滑. 否则滑一次, 等稳定, 在稳定的树上找, 直到找到; 结果前面加 `match` 行.
- 每次都等稳定而不是滑完读一次: 小米的列表到头后有回弹动画, 滑完马上读, 读到的是回弹中的位置, 和滑动前不一样, 认不出到头 (真机上第一版这样写, 到头后仍滑满了 10 次). 代价是每次滑动约 1.5 s.
- 每次滑动和不带 `--until` 的 `scroll` 一样. 每次滑动前 (包括第一次, 前面等稳定花了时间) 重新确认容器 (和 ref 的执行前确认相同) 并重新算滑动路径: 折叠标题栏之类会让列表位置跟着变. 不给目标时, 滑动前焦点窗口必须还是上一棵稳定的树里的那个, 换了就报 `page_changed`, 不往 agent 没见过的窗口上滑.
- 等稳定用完预算而最后一次读取失败时直接报那次读取的错误 (见 "界面稳定的判定"), 不拿旧树判断找到没有或到头没有.
- 停止条件, 都报 `not_found`, message 写明是哪种:
  - 滑满上限, 还没找到. 位置停在那里, 再执行一次接着滑, 或加大 `--max`.
- 上限: 最多滑 `--max` 次 (协议里 `max_swipes`, 1 到 50, 默认 10), 并且总时间不超过预算. 预算 20 s, `--max` 超过 10 时每多 1 次多 2 s; Go 端命令的时限同样从 30 s 起每多 1 次多 2 s, 留出最后一次滑动和等稳定的时间. 一次滑动加等稳定一般 1.2 到 1.5 s, 每次 2 s 有余量. 默认值和 2 s 的增量 server 和 Go 各写一份, 改的时候一起改.
- 为什么要能调: 真机反馈里几十条的列表从底部回到顶部, 10 次不够, 只能重复执行; 中间一次输出被丢掉, agent 没看到 `scroll_limit`, 以为已经到顶. 默认值不变, 免得无限加载的列表一条命令滑很久. 没到头的失败退出码都是 1, message 提示再执行或加大 `--max`.
  - 屏幕没变: 滑动前后两棵稳定并且完整 (没有 `[partial]` 窗口) 的树完全一样, 并且每个节点的位置也一样. 两棵树都缺了同样的部分时, 缺的部分可能在动, 不能算没变; 一直读不全时会滑满上限, message 注明读不全所以认不出到头 (稳定判定不比位置, 这里要比: 列表项比屏幕高时, 滑半屏后可见的节点可能还是那几个, 只是位置变了). 有一棵没稳定 (`unstable`) 时不判断. 一般是到头了; 但只有一个比屏幕还高的节点 (长文章的 TextView) 时, 它的位置按可见部分算, 滑动前后也一样, 认不出在动, 所以 message 只说 "屏幕没变" 和这两种可能, 不断言到头.
- 滑动后焦点窗口换了 (进了别的页面, 弹出对话框) 立刻停, 报 `page_changed`, 不在 agent 没见过的页面上接着滑. 真机上桌面第一页再往左滑会打开负一屏 "智能助理", 弹出隐私协议对话框; 没有这条时 adbx 在对话框上又滑了两次.
- 滑过之后失败的 `dispatched` 为 true. 中途一直读不到树 (比如页面切走了) 直接报那个错误.
- 列表里有一直在变的内容 (倒计时, 轮播) 时, 树一直不稳定, 认不出到头, 会滑满上限.
- 动作前没交付过树时 (刚 `open` 完就动作), 动作后给完整快照 (`view` 为 `full`), 不给差异: agent 没见过前面的树, 差异对它没用.

### 差异和完整快照

差异比的是控件本身 (和 ref 同一套身份), 所有保留下来的节点都参与, 不只是有 ref 的.

- `+` 新增的节点, `-` 消失的节点 (带它原来的内容和原来的 ref; 只给 ref 的话 agent 得回头翻快照才知道少了什么), `~` 文字或状态变了的节点 (带新内容).
- server 按界面从上到下排好顺序, 每条带所属窗口. 差异行不缩进, 看不出层级; 要层级就 `snapshot`.
- 列表滚动后, 滚进来的项通常是新的控件实例, 拿到新 ref; 原来的项消失, 原来的 ref 失效.

什么时候不给差异, 给完整快照:

1. 焦点窗口换了 (进入新 Activity 或弹窗): 第一行 `page changed`, 然后完整快照.
2. 焦点窗口没换, 但出现下面任一情况: 其他窗口出现, 消失或标题变了 (比如键盘弹出), 节点换了父容器或顺序变了, 差异条数比新树的节点还多. 直接给完整快照, 不说 `page changed`. 完整快照总是以 `# ` 窗口标题行开头, 和差异行一眼能分开.
3. 以上都不是: 给差异. 没有任何变化时输出 `no UI change`.

```
+ @kqm11 TextView "验证码已发送"
~ @kqm3 Button "59s" [disabled]
- @kqm4 TextView "登录即同意用户协议"
```

### 界面稳定的判定

稳定的定义: **精简后的树连续 500 ms 不变**. 最长等 5 s, 这是等待预算. 都是初始值, 真机上再调, 第一版不做成命令参数 (要等更久时 agent 再 `snapshot`).

- 动作完整结束后开始计时: 长按从抬起算, 滑动从最后一个事件算.
- 定时读精简后的树 (每 200 ms 开始一次, 上一次没读完就读完再开始) 比较内容, 不依赖无障碍事件. 返回前至少有一次真正的读取. 事件第一版只用来收 toast.
- 读取有耗时, 稳定要从一次读取结束算满 500 ms 到另一次读取结束. 按固定间隔采样时, 最后一次读取常常比需要的晚结束很多: 单次读取 400 ms 时第二次在 800 ms 结束, 还差 100 ms, 只能再读一次到 1200 ms. 所以下一次读取如果只能当中间样本, 而再下一次会明显超过确认点, 就把它推迟 (最多一个采样间隔), 让它刚好在确认点之后结束 (留四分之一次读取的余量): 上面的例子变成 600 ms 开始, 1000 ms 结束, 少读一次. 估计用上一次读取的耗时; 读得比估计快没赶上时, 照常再读一次. 这段逻辑在 `Settle.java`, 不依赖 Android 类, `server/test` 用假时钟测.
- 比较的是: 焦点窗口, 每个输出窗口的标题, 包名, 是否 partial, 以及每个节点的身份, 层级和内容 (类名, 文字, 描述, 资源 id, 状态标记).
- 一次读取失败 (找不到焦点窗口, 根节点为 null) 时, 丢掉比较基准: 之后要重新有两次成功读取结果相同, 并且间隔满 500 ms, 才算稳定.
- UiAutomation 有节点缓存, 靠无障碍事件失效, 也有 `clearCache()` (对照源码确认). 事件晚到或者不发时, 读到的是缓存里的旧数据. **每次读树前都 `clearCache()`**, 正确性优先. `clearCache()` 是 API 34 才有的公开方法 (SDK 源码 API 33 里没有), 这就是最低要求 Android 14 的原因: 更早的版本要另找清缓存的办法, 第一版不做. server 启动时检查版本, 低于 34 在 `api_level` 阶段失败. 代价 (测试机, 设置首页约 150 个节点): 用缓存读一遍约 20 ms, 清缓存后约 400 ms. 实测 `snapshot` 端到端 0.7 到 1.1 秒, 动作 1.4 到 2.4 秒 (含页面切换). 另一台 (红米 API 36) 快得多, 设置首页 128 个节点清缓存后读一遍约 120 ms.
- 读子节点时让 App 按深度优先顺带返回后代 (`getChild(i, FLAG_PREFETCH_DESCENDANTS_DEPTH_FIRST)`), 和遍历顺序一致, 后面的读取大多命中缓存. 默认是 hybrid 顺序, 和深度优先遍历对不上. 实测 (红米 API 36, 每组 10 到 15 次的中位数): 设置首页单次读树 120 ms 降到 85 ms, 应用列表 90 ms 降到 65 ms, Chrome 的网页 (221 个节点) 前后差不多 (155 到 165 ms). 再加 `FLAG_PREFETCH_UNINTERRUPTIBLE` 时原生页面一样快, 但网页慢了约 25% (它把屏幕外不可见的网页节点也取全, 遍历用不上). 读树结果逐行对比过, 和默认顺序完全一样.
- 窗口列表也有缓存 (同一个 `clearCache()` 清). 读树, 动作前确认目标, 算可见区域和查键盘时都先清, 用的都是当前窗口.
- `clearCache()` 返回 false 只表示这个连接没有缓存, 这时每次查询本来就直接问 App, 没有旧数据可清, 所以不当成错误 (对照 SDK 源码 `AccessibilityInteractionClient`: 缓存为 null 时不读也不写缓存).
- 单次读树可能阻塞 (系统单次交互最长等 5 s). 不打断正在进行的读取. 超出预算时, 最后一次读取成功就用它返回, 标 `unstable`; 最后一次读取失败就报那次的错误 (按 "快照: 读哪些窗口" 第 3 条), 不拿更早的树: 它已经不是当前屏幕, 用来出差异, 确认键盘收起或读回 `fill` 的结果都可能是错的.
- 一次读取最多取 10000 个节点, 最深 256 层. 超过时剩下的不再读, 所在窗口标 `[partial]`, 和读不到子节点同样处理 (选择器不认唯一, `--gone` 和滚动到头不下结论), logcat 写一行警告. 防止特别大的网页或有环的树把常驻进程拖垮.
- `snapshot` 也按同一规则等, 所以每次至少 500 ms. 这样 agent 用 `am start` 打开页面后马上 `snapshot`, 不会拿到切换到一半的页面.
- 超时不算失败: 动作已经做了, 结果带 `"stable": false`, 文字输出一行 `unstable`.

不用 `UiAutomation.waitForIdle` (连续 N ms 没有任何无障碍事件) 的原因, 都已对照 SDK 源码确认:

1. 它从最后一个事件开始计时, 不是从调用时刻. 动作前界面已经安静很久的话, App 的事件还没到它就立刻返回, 差异为空.
2. 任何窗口的任何事件都会重新计时, 所以状态栏网速之类一直刷新的系统窗口会让它一直不安静, 每次等满超时.

改成比较精简后的树: 状态栏不在树里, 只改画面不改文字的动画不改变树, 都不影响判定.

解决不了的情况:

- 变化间隔短于 500 ms 的页面 (秒表, 下载进度, 股票行情): 等满 5 s, 返回 `unstable`. 每秒变一次的 (倒计时) 可能在两次变化之间被判为稳定.
- 要等网络的页面: App 在 500 ms 内没有任何反应时, 先返回 `no UI change`. agent 应该用 `wait` 等预期的文字出现 (或再 `snapshot`), 不要重复提交.

### 分段计时

`adb shell setprop log.tag.adbx DEBUG` 之后, server 每处理一个请求在 logcat (tag `adbx`) 写一行, 设回 `INFO` 或重启手机后关闭. 不记屏幕文字和输入内容, 不改协议:

```
timing swipe ok total=2408ms reads=[53,66,86,95,96] windows=5ms visited=51 inject=415ms/36
```

`reads` 是每次读树的耗时 (失败的带 `x`), `windows` 是这些读取里 `getWindows()` 的总耗时, `visited` 是最后一次读取取了多少个节点, `inject` 是注入调用的总耗时和事件数. 上面这行是两个选择器的 `drag`: 第一次读取 (53 ms) 同时找两头, 之后 4 次是动作后的等稳定.

### toast

toast 不在控件树里, 从无障碍事件拿.

- 依据 (对照 SDK 源码 `android.widget.ToastPresenter.trySendAccessibilityEvent` 确认): toast 显示时系统发 `TYPE_NOTIFICATION_STATE_CHANGED` 事件, 类名 `android.widget.Toast`, 带弹 toast 的 App 包名, 文字由 toast 的 View 填充. Android 11 起系统代为显示的文字 toast 和 App 自己显示的自定义 toast 都走这里.
- 通知也用同一种事件, 只收类名是 `android.widget.Toast` 的, 不碰通知.
- server 一直收事件, toast 连同收到的时间进队列 (最多 20 条, 超出丢最早的并计数). 每个成功响应 (snapshot 和所有动作) 都带上队列里的 toast, 响应完整写出后才把这些从队列删掉; 写失败时留给下一次响应. 组响应到写完之间新来的 toast 不受影响. 提交后 toast 晚出现时, 下一次 `snapshot` 也能看到.
- 这些 toast 不一定是这次命令引起的, 所以带相对时间 (相对响应时刻), agent 自己判断.
- 自定义 toast 可能没有可读文字, 这时输出 `toast <no text> (...)`, 不伪造内容.
- 队列最多 20 条, 超出丢最旧的, 响应里写明丢了几条.
- Snackbar 不是 toast, 是 App 页面里的控件, 正常出现在树和差异里.
- 拿不到: server 启动之前弹出的 toast.
- 事件里的多段文字用 ` | ` 拼起来. 小米 HyperOS 上已确认会发这个事件, 文字带着 App 名, 比如 `toast "您已处于开发者模式，无需进行此操作。 | 设置" (com.android.settings, 0.6s ago)`.

### 并发和手动操作

- 多台设备: 每台跑自己的 server, Go 按 serial 连接, 互不影响.
- 一台手机一次只处理一条请求. 请求线程正在处理时, 新连接直接回 `busy`, 不排队. `busy` 是在读请求之前回的, 请求没被接收, 一定没执行. 普通并发下客户端能收到 `busy` (已真机验证); 客户端还在写很长的请求时能不能完整收到, 没专门验证. 排队会让超时退出的客户端的请求在之后才执行, agent 以为失败重试一次, 结果提交两次.
- 一台手机同一时间只给一个 agent 用. 差异基准是 "上一次交付的树", 不分请求来源.
- 动作请求失败时, 响应带 `dispatched` 说明动作有没有执行. 取值偏保守:
  - `false`: 确定没执行 (`stale_ref`, `target_changed`, `covered`, `disabled`, 找目标时的 `not_found` 和 `ambiguous`, `inject_denied` 等), 可以修正后重试.
  - `true`: 执行了或可能执行了: 至少有一次注入调用已经返回 (不论返回值), 或已经调了 `ACTION_SET_TEXT`, 之后失败 (比如注入中途失败, 动作后读树得到 `root_unavailable`, 组响应出错). agent 应该先 `snapshot`, 不要直接重试.
  - 没有这个字段的失败 (`busy`, 请求本身读不了或不是合法 JSON) 都发生在接收请求之前, 等于 `false`.
- Go 端每条命令总超时 30 s (`scroll --max` 超过 10 次时更长, 见 "滚动到目标"), 超时报 `timeout`. 这时动作是否执行未知, 提示 agent 先 `snapshot` 再决定. 因为不排队, 超时后不会再有排着的旧请求冒出来执行, 只有超时时正在处理的那一条会做完.
- 有人同时手动操作手机时: 带 ref 的动作有执行前确认 (见 "ref"); `tap X Y`, 不带 ref 的 `scroll` 和 `key` 没有这层保护. 差异里会混进手动造成的变化, adbx 分不清.

## 输出

输出格式和错误码见 README 的 "输出". 取舍:

- adbx 自己加的固定词 (标记, 提示, 错误信息) 全用英文, App 的文字一律在转义后的双引号里 (见 "快照: 节点"). 英文固定词也更省 token.
- 第一版只有这一种文字格式, 不做 `--json`.

## 协议

一行一个 UTF-8 JSON. Go 每次命令建一个连接, 发一个请求, 读一个响应, 然后关闭. `--full` 的快照可能很长, Go 按行读取时不能用 `bufio.Scanner` 默认的 64 KiB 单行上限.

请求:

```
{"cmd":"hello","idle_exit":600}
{"cmd":"snapshot"}
{"cmd":"snapshot","all":true}
{"cmd":"tap","ref":"kqm3"}
{"cmd":"tap","x":540,"y":1200}
{"cmd":"tap","ref":"kqm3","hold_ms":1000}
{"cmd":"swipe","from":{"x":540,"y":2000},"to":{"x":540,"y":600},"hold_ms":0,"duration_ms":300}
{"cmd":"swipe","from":{"ref":"kqm8"},"to":{"sel":{"text":"置顶"}},"hold_ms":1000,"duration_ms":1000}
{"cmd":"pinch","sel":{"id":"map"},"dir":"out"}
{"cmd":"keyboard"}
{"cmd":"hide_keyboard"}
{"cmd":"screenshot","format":"png","refs":true}
{"cmd":"tap","sel":{"text":"登录"}}
{"cmd":"scroll","ref":"kqm6","dir":"down"}
{"cmd":"scroll","dir":"up"}
{"cmd":"scroll","sel":{"id":"rv_list"},"dir":"down","until":{"text_contains":"张三"}}
{"cmd":"scroll","dir":"down","to_end":true}
{"cmd":"scroll","dir":"up","to_end":true,"max_swipes":30}
{"cmd":"fill","ref":"kqm1","text":"你好"}
{"cmd":"fill","sel":{"text":"请输入手机号"},"text":"13800000000"}
{"cmd":"wait","sel":{"text":"提交成功"},"timeout_ms":10000}
{"cmd":"wait","sel":{"id":"pb_loading"},"gone":true,"timeout_ms":10000}
{"cmd":"wait","ref":"kqm16","gone":true,"timeout_ms":10000}
{"cmd":"key","key":"back"}
{"cmd":"shutdown"}
```

`hello` 的 `idle_exit` 可选, 给了就更新空闲退出时间 (秒, 0 表示关闭). 整数字段只接受 JSON 整数.

- 除 `hello` 和 `shutdown` 外, 每个请求都带 `"sha256":"<内嵌 dex 的 sha256>"` (见 "dex 部署和版本"), 上面的例子省略了.

- 目标: `ref` 或 `sel` 二选一 (`tap` 还可以是 `x` 和 `y`). 选择器对象只能有一个键: `text`, `text_contains` 或 `id`, 值是非空字符串.
- `wait` 的 `timeout_ms` 必填, 1 到 20000. 默认值 10 s 由 Go 填. `wait` 的 `ref` 只能和 `"gone":true` 一起给, 和 `sel` 二选一.
- `tap` 的 `hold_ms` 可选, 1 到 10000, 不给是普通点击 (50 ms). `swipe` 的 `from` 和 `to` 各是一个对象, 写 `ref`, `sel` 或 `x` 和 `y`; `hold_ms` (0 到 10000) 和 `duration_ms` (1 到 10000) 必填, 默认值由 Go 填. `scroll` 的 `until` 和 `to_end` 只能给一个; `max_swipes` (1 到 50) 只能和它们之一一起给, 不给是 10. `snapshot` 的 `all` 可选, 布尔值. `screenshot` 的 `format` 必填, `png` 或 `jpeg`.

响应:

```
hello:
{"ok":true,"sha256":"...","pid":12345,"prefix":"kqm","idle_exit":600}

snapshot:
{"ok":true,"stable":true,"toasts":[...],"toasts_dropped":0,"windows":[...]}

tap, scroll, fill, key, wait:
{"ok":true,"stable":true,"toasts":[...],"toasts_dropped":0,"view":"diff","changes":[{"op":"add","window":1,"node":{...}}]}
{"ok":true,"stable":true,"toasts":[...],"toasts_dropped":0,"view":"full","windows":[...]}
{"ok":true,"stable":true,"toasts":[...],"toasts_dropped":0,"view":"page_changed","windows":[...]}
fill 读回不一致时多一个 "fill_actual":"...", 读不回来时多一个 "fill_unverified":true
tap 后有焦点的输入框没完整露出时多一个 "input_hidden":{"node":{...},"visible_px":60,"height_px":132} (见 "键盘")
wait (没有 gone) 和 scroll --until 多一个 "matches":[{...}], 是返回的这棵树里匹配的节点

keyboard:
{"ok":true,"keyboard":"shown"}

screenshot (不带 refs):
{"ok":true,"image":"<base64>","width":1220,"height":2712}
带 refs 时再加 snapshot 的全部字段 (stable, toasts, windows)

shutdown:
{"ok":true}

失败:
{"ok":false,"code":"stale_ref","message":"...","dispatched":false}
```

- `view`: `diff` 时给 `changes`, `full` 和 `page_changed` 时给 `windows`. `changes` 为空数组就是 `no UI change`.
- `changes` 每项: `op` (`add`, `remove`, `change`), `window` (窗口 id), `node` (`remove` 时是消失前的内容). server 已按界面从上到下排好.
- `dispatched` 只在动作请求 (tap, scroll, fill, key, swipe, pinch, hide_keyboard) 被接收后失败时出现, 含义见 "并发和手动操作". `wait` 不是动作, 没有这个字段.
- toast: `{"text":"提交成功","pkg":"com.example.app","ago_ms":1200}`, 没有可读文字时 `text` 为空字符串.
- 窗口: `{"id":1,"type":"app","title":"...","pkg":"...","partial":false,"nodes":[...]}`. `type`: `app`, `system`, `ime` (键盘, `nodes` 为空), `other` (无障碍浮层, 分屏分隔条等). 不带 `all` 时只有焦点窗口能是 `system` 或 `other`.
- 节点: `ref` (没被挡住时才有), `depth`, `cls`, `text` (完整, 合并后的文字也放这里, 密码框不给), `desc`, `rid` (资源 id 短名), `flags` (字符串数组, 如 `"checked"`, `"scroll:up,down"`). 空的 `text`, `desc`, `rid`, `flags` 省略.

错误码和含义见 README 的 "错误码", 协议里的 `code` 和文字输出里的一样.

## 目录

```
main.go              命令行解析, 退出码, version
adb.go               adb server 地址和自动启动, 选设备, adb host 协议, 调 adb 命令
client.go            一次请求一个连接, 响应结构
server.go            open / close: 版本比较, 部署 dex, 启动, 等 hello
doctor.go            doctor 的各项检查
format.go            文字输出: 转义, 截断, 快照和差异
format_test.go       格式, 参数解析, 输出写失败的单元测试
client_test.go       响应结构检查, ADB_SERVER_SOCKET 解析的单元测试
adb_test.go          adb server 自动启动 (用假的 adb 脚本) 的单元测试
doctor_test.go       doctor 的版本和注入检查的单元测试
README.md            使用说明
docs/design.md       设计, 协议, 构建和真机验证 (本文)
skills/adbx/SKILL.md 给 AI agent 的使用说明 (英文)
CHANGELOG.md         各版本的改动, 也是 GitHub Release 的说明
Formula/adbx.rb      Homebrew formula, 由 scripts/formula.sh 生成, 发版时自动更新
LICENSE              MIT
server/src/adbx/     手机端 Java 源码
  Main.java          入口: 主 Looper, HandlerThread, 连接 UiAutomation, 配置窗口读取
  Hidden.java        隐藏 API 的反射, 只在这一个类里
  Server.java        socket, 对端 uid 检查, busy, 空闲退出, shutdown
  Commands.java      各命令, 动作前确认, 选差异还是完整快照
  Settle.java        等界面稳定和采样时机, 不依赖 Android 类
  Motion.java        手势移动事件的时间和位置 (每帧一个, 缓入缓出), 不依赖 Android 类
  Timing.java        分段计时日志 (默认关)
  Screen.java        读窗口和精简树, 遮挡和可见区域
  Content.java       节点内容 (类名, 文字, 合并文字, 是否可交互), 快照和动作前确认共用
  Win.java Node.java Tree.java   窗口, 节点, 树
  Refs.java          ref 分配和查找 (只保存上一次交付的树)
  Selector.java      选择器的解析和匹配
  Lookup.java        wait 和 scroll --until 要找的东西: 选择器, 或 wait --gone 的 ref
  Diff.java          节点差异
  Input.java         注入触摸和按键
  Toasts.java        toast 事件队列
  Shots.java         截图, 画 ref, 编码
server/test/adbx/    手机端不依赖 Android 的逻辑的单元测试 (用普通 java 跑)
scripts/build.sh     生成 dex, go vet, go test, 编出 build/adbx; 可选安装和打发布包
scripts/release-notes.sh   从 CHANGELOG.md 取一个版本的说明, 加上安装说明
scripts/formula.sh   按发布包的 checksums.txt 生成 Homebrew formula
.github/workflows/test.yml      每次 push main 和 PR: gofmt 检查, 再跑 build.sh (vet, test, build)
.github/workflows/release.yml   推 v* tag 时打包, 发 GitHub Release, 更新 Formula
.github/ISSUE_TEMPLATE/         问题反馈模板, 要求附 adbx version 和 adbx doctor 的输出
build/               构建产物 (gitignore), go:embed 从这里取 dex
```

## 构建

构建逻辑只在 `scripts/build.sh` 一处, 本机和发版流水线都用它:

```
scripts/build.sh                      # 编出 build/adbx
scripts/build.sh --install ~/.local/bin   # 再装成 ~/.local/bin/adbx (本机日常用这个)
scripts/build.sh --release            # 再打 5 个平台的发布包到 build/release
```

它依次:

1. 用 JDK 17 的 `javac --release 8` 编译 `server/src`, `$ANDROID_HOME/platforms/android-35/android.jar` 放在 classpath 上. 不能放 bootclasspath: android.jar 里的 `LambdaMetafactory` 没有 `metafactory`, javac 编译 lambda 会失败;
2. 把不依赖 Android 类的 `Settle.java`, `Motion.java` 和 `server/test` 里的测试用普通 `javac` 编译, `java` 运行 (没有测试框架, 失败时退出码非 0, 脚本停下);
3. 用 `$ANDROID_HOME/build-tools/36.1.0/d8 --min-api 34` (d8 一般不在 PATH 上) 转成 `build/adbx-server.dex`;
4. `go vet`, `go test`, 再 `go build -trimpath -ldflags "-s -w -X main.version=..."` 编出 `build/adbx`. 去掉调试信息后约 3.5 MB (不去约 5.2 MB), 代价是崩溃栈没有源码行号;
5. `--install DIR`: 先复制成 `DIR/adbx.tmp` 再改名覆盖 (原地覆盖正在运行或已签名的可执行文件可能把它弄坏), 然后跑一次 `DIR/adbx version` 确认;
6. `--release`: 用 `CGO_ENABLED=0` 交叉编译 darwin/arm64, darwin/amd64, linux/amd64, linux/arm64, windows/amd64. 每个包里只有一个 `adbx` (Windows 是 `adbx.exe`), 包名不带版本号, 这样 `releases/latest/download/<包名>` 是固定地址. 另外生成 `checksums.txt` (`shasum -a 256` 格式). dex 和电脑平台无关, 只编一次.

版本号取 `ADBX_VERSION`, 没设时取 `git describe --tags --always --dirty`. 不经过脚本直接 `go build` 的版本号是 `dev`.

android.jar 和 d8 的版本在脚本里写死, 缺了直接报错, 不自动挑别的版本.

发版:

1. 把 [CHANGELOG.md](CHANGELOG.md) 里 "未发布" 一节的标题改成 `## v0.2.0 - 日期`, 写清楚新增和改动, 提交.
2. 推一个 `v*` tag (比如 `git tag -a v0.2.0 -m v0.2.0 && git push origin v0.2.0`).
3. `.github/workflows/release.yml` 在 ubuntu-24.04 上:
   - 先跑 `scripts/release-notes.sh <tag>` 取这个版本的说明, CHANGELOG 里没有这一节就直接失败, 不会发出没有说明的版本. 说明后面自动加上各平台的下载链接, Homebrew 和使用前提. 不用 GitHub 自动生成的说明 (只有一行 "Full Changelog" 链接, 看不出改了什么).
   - 装 Go (版本取 go.mod), Temurin JDK 17, 用 sdkmanager 补齐 android-35 和 build-tools 36.1.0 (runner 镜像本来就有, 这一步防止镜像以后去掉), 跑 `ADBX_VERSION=<tag> scripts/build.sh --release`.
   - `gh release create` 把 `build/release/*` 发到这个 tag 的 Release, 说明用上面那份.
   - 用 `scripts/formula.sh` 按新的 `checksums.txt` 重写 `Formula/adbx.rb`, 以 `github-actions[bot]` 的身份提交并推到 main. Homebrew 的 tap 就是这个仓库本身, 不另建 `homebrew-*` 仓库; 代价是 `brew tap` 要写完整地址.

`.github/workflows/test.yml` 在每次 push main 和每个 PR 上跑 `gofmt -l` 检查和 `scripts/build.sh` (编 dex, vet, test, build), 和本机构建是同一个脚本.

刚 clone 下来没跑过脚本时, `build/adbx-server.dex` 不存在, `go build` 会因为 `go:embed` 找不到文件而失败, 这是预期的.

构建依赖:

| 依赖 | 要求 | 本机 (2026-12-14 检查) |
|---|---|---|
| Go | 1.27 | go1.27.4 |
| JDK | 17 (`javac`) | Homebrew openjdk@17, 17.0.17 |
| Android SDK Platform | android-35 | 有 (另有 30 到 36.1) |
| Android SDK Build-Tools | 36.1.0 (`d8`) | 有 |
| adb | platform-tools | 有 |

## 主要风险

- 同一时间只能有一个 UiAutomation 连接: adbx 开着时, `uiautomator dump`, Maestro, agent-device 都会冲突, 反过来也一样. 所以 `open` 和 `close` 保持显式, 不在其他命令里自动启动 server (`doctor` 检查时起一下马上停掉, 不留着), 并且有空闲退出.
- 影响用户的无障碍服务: 用 `FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES` 连接, 不暂停 TalkBack 等服务. 已在开着无障碍服务的手机上验证 (见 "真机验证"): adbx 连接期间服务一直绑定, 而 `uiautomator dump` 运行的约 2.5 秒里服务被解绑.
- 系统无障碍悬浮菜单 (`com.android.systemui` 窗口里 "点按相应功能即可开始使用" 下的条目) 会出现在快照里, 点它的条目就是开关对应的无障碍服务 (测试时点了一次, 把用户开的服务关掉了). agent 不要点它.
- 影响用户的旋转设置: `UiAutomationConnection` 断开时会恢复连接时记下的旋转设置 (对照源码确认), 连接期间用户手动改的旋转设置可能被改回去.
- 隐藏 API: 外部 dex 反射访问在小米 API 35 上可以; 构造函数是 deprecated 的. 其他 ROM 和 API 版本要逐台验证.
- 节点缓存: 读到旧数据的可能见 "界面稳定的判定".
- 同一窗口内部的遮挡识别不了, 见 "动作: 点在哪里".
- ART 在 `/data/local/tmp` 下给 dex 生成 oat 等文件: 测试机上多次启动后检查过, 没有新增文件 (`dalvik-cache` 目录是别的工具早就建的, 里面没有 adbx 的东西).

## 待定

- 等待的参数 (500 ms 不变, 最长 5 s, 采样间隔 200 ms) 目前在设置类页面上够用, 遇到网络页面, 动画多的页面再调.
- Codex 提的其他提速 (2026-12-15) 还没做, 先看分段计时的数据: 用无障碍事件安排采样时机, `scroll --until` 中间的滑动不等完整的稳定, `snapshot --now` (不等稳定读一次), 合并文字时不重复遍历子节点. (手势按绝对时间排每一步已做, 见 "动作和等待" 的移动.)

## 真机验证

2026-12-14, 小米 2312DRAABC, API 35, 澎湃 OS3.0.9. 测试页面: 系统桌面, 系统设置 (首页, 蓝牙, 我的设备, 搜索).

| 优先级 | 验证内容 | 通过标准 | 结果 |
|---|---|---|---|
| P0 | 外部 dex 创建, 连接, 断开 UiAutomation | 反射调用成功; 退出后 `uiautomator dump` 能正常用 | 通过. 连接约 30 ms; `close` 和空闲退出后 `uiautomator dump` 正常 |
| P0 | 其他无障碍服务和旋转设置 | 明确连接期间和退出后的实际影响 | 无障碍服务: 在另一台开着第三方无障碍服务的手机上通过, 见下面 "红米 API 36". 旋转设置: 这台测试机没开无障碍服务; 旋转设置连接前后都是自动旋转, 没观察到变化, 但没有专门测连接期间手动改旋转 |
| P0 | 后台存活和空闲退出 | 启动它的 shell 退出后仍能通信; 退出后 UiAutomation 已释放 | 通过. `open --idle 5s` 后约 6 秒退出, logcat 有 `UiAutomation disconnected` |
| P0 | LocalSocket 对端身份 | 经 adbd 进来的连接实际 uid 和设计一致 | 通过. adbd 以 shell 运行, 连接被接受; 拒绝其他 uid 的分支没有实测 |
| P0 | 手动切页面, RecyclerView 复用 | 旧 ref 不会操作到已换内容的控件 (`stale_ref` 或 `target_changed`) | 通过. 快照后用 `input swipe` 手动滚动, 滚出屏幕的旧 ref 都报 `stale_ref`; 还在屏幕上的旧 ref 按新位置点中 |
| P0 | 动作中断和超时 | 并发时回 `busy`; 失败响应的 `dispatched` 正确 | `busy` 通过; 动作前失败 (`stale_ref`, `not_editable`, 坐标越界) 的 `dispatched` 为 false. 注入中途失败和 30 秒超时没有实测 |
| P1 | 中文, 清空, 长度限制, 自动格式化 | `fill` 能准确报告实际内容 | 中文和清空通过; 长度限制和自动格式化没有实测 |
| P1 | 键盘, 弹窗, 同窗口遮罩 | 遮挡判断符合预期, 识别不了的情况和文档一致 | 键盘窗口正确输出为 `# keyboard`, 出现时给完整快照; 长按桌面图标的菜单正常出现在差异里. `[covered]` 没有找到能触发的页面 (设置搜索页的列表随键盘缩短) |
| P1 | 连续快照和大列表 | 测出读树耗时, 缓存影响和常驻内存 | 见 "界面稳定的判定" 的耗时. 常驻 PSS 约 60 MB, 连续 20 次快照后 Java 堆没有增长 |
| P1 | toast 和异步页面变化 | 能看到晚到的 toast 和变化, 不误报成功 | toast 通过. 搜索结果比 500 ms 晚出现时, `fill` 先返回完整快照, 下一次 `snapshot` 才看到结果, 和 "解决不了的情况" 一致 |

业务 App (2026-12-14, 同一台测试机):

- 业务 App A (原生页面加 WebView): 首页的列表, 统计卡片和各功能入口都能读出 (列表项合并成一行), 滚动到底后 ScrollView 变 `[scroll:up]`, tab 切换, 打开 WebView 页再返回都正常. 只做了查看类操作, 没点会改业务数据的按钮. 看不到的部分见 "动作: 点在哪里". 启动后闪屏 Activity 还占着焦点时, 快照只有窗口标题行, 等进了主页再 `snapshot` 就正常.
- 所有节点都带 ref 之后: App A 的 WebView 页 (腾讯 X5 内核) 里的文字都有 ref, `tap` 页内的筛选 tab 切换了列表, 差异里列出新出现的项.
- 一次 `key home` 后快照是 `# com.android.systemui`: 焦点在 `NotificationShade` 窗口上停了超过 500 ms, 之后才回到桌面. agent 看到这种结果应该再 `snapshot`.
- 业务 App B: 页面文字和启动时的 toast (多行文字转义成 `\n`) 都能读到.

其他已验证: 版本不同的 server 在跑时 `open` 先 `shutdown` 再启动新版; dex 没变时不重推; 启动失败 (另一个 UiAutomation 占着) 约 1.5 秒报 `server_start_failed` 并附日志.

按审查意见修改后回归 (同一台测试机, 2026-12-14): `snapshot`, `tap @ref` (翻页), `key back`, 不带 ref 和带 ref 的 `scroll`, `fill` (中文, 清空), 非输入框 `fill` 报 `not_editable`, 旧 ref 报 `stale_ref`, `--idle 5s` 空闲退出, `close` 两次, 启动失败约 1 秒报 `server_start_failed` 都正常. 协议层: 没有 `cmd` 或 `cmd` 不是字符串报 `bad_request`, `long` 不是布尔值报 `bad_request` 且 `dispatched` 为 false. 命令行: `-s ""` 退出码 2; `ADB_SERVER_SOCKET=tcp:localhost:5037` 可用, `tcp:[::1]:5037` 解析正确 (本机 adb 没监听 IPv6, 报 `adb_unreachable`).
选择器, `wait`, `scroll --until` (2026-12-15, 同一台测试机, 系统设置和桌面):

- 选择器: 不先 `snapshot`, `tap "text~=蓝牙 |"` 直接进蓝牙页; `tap text=返回` 按描述匹配到返回按钮; `fill id=input 电池` 填设置搜索框. `text~=设` 匹配 2 个报 `ambiguous`, `text=不存在` 报 `not_found`, 对列表 `fill id=scroll_headers` 报 `not_editable`, 这些 `dispatched` 都是 false.
- `wait`: 设置里搜 "电池", `fill` 返回时结果还没出来, 接着 `wait text~=省电` 0.9 秒拿到结果并带 `match` 行. `wait --gone` 条件已经成立时直接返回 `no UI change`. `wait --timeout 2s` 到时报 `wait_timeout ... not on screen`, `--gone` 等还在的输入框报 `still on screen`.
- `scroll --until`: 设置首页往下滑到 "更多设置" 和 "问题反馈" (顶部到底部 2 次滑动约 3.7 秒), 往上滑回 "WLAN" 和搜索框; 在底部找不存在的项, 1 次滑动后报 `the screen did not change`. 第一版每次滑完马上读一次树, 小米列表到底的回弹让前后两次读到的不一样, 到底后仍滑满了 10 次; 改成等稳定后解决.
- 横向: 慢速拖 50% 时小米桌面不翻页, 拖 2/3 才翻; 改成 2/3 后 `scroll id=workspace right`, `scroll left --until text=时钟` 正常翻页. 桌面第一页再往左滑会打开负一屏并弹出隐私协议对话框 (测试时点了 "退出"), 为此加了 `page_changed`: 在桌面往下滑打开全局搜索时报 `page_changed` 并停下.
- 协议层: 选择器有多个键, 未知键或空值, `ref` 和 `sel` 同时给, `wait` 缺 `timeout_ms` 或超过 20000, `gone` 不是布尔值, `until` 不是对象, 都报 `bad_request`; `wait` 的失败响应没有 `dispatched`. 命令行: `wait --timeout 21s`, `tap label=x` 退出码 2.
- 回归: `snapshot`, `tap @ref`, `key back`, `scroll @ref down`, `close` 正常.
- 按 Codex 审查意见修改后 (每次滑动前重新确认容器或焦点窗口, 到头判断加比位置, 确认前清缓存, 不完整的树上不认唯一, `wait` 不用过期的树判断, 请求带 sha256) 回归: 没带或带错 sha256 的请求报 `version_mismatch` 且 `dispatched` 为 false, `hello` 照常; 上面的选择器, `wait`, `scroll --until` (含到底判断和 `page_changed`), 横向翻页都重跑通过; `wait --timeout 300ms` 按时报 `wait_timeout`.

`doctor`, `version`, adb server 自动启动 (2026-12-15, 同一台测试机):

- `doctor` 在 server 没运行时 6 项全部 `ok`, 约 1.2 秒, 结束后手机上没有 adbx 进程; server 在运行时 `uiautomation` 用 `hello` 结果. `-s bogus123` 报 `device 'bogus123' not found`, 离线的无线调试设备报 `device offline`, 后面三项 `skip`, 退出码 1. PATH 里没有 adb 时第一项 `fail`, 其余 `skip`.
- `adb kill-server` 后: `doctor` 自动启动 adb server 并看到设备 (约 4 秒); 带 `ANDROID_SERIAL` 的 `open` 第一次连接时自动启动, 正常起 server; `snapshot` 自动启动后正确报 `server_not_running`. `ANDROID_ADB_SERVER_ADDRESS=adb-host.invalid` 不启动, 报 `adb_unreachable ... (adbx starts only a local adb server)`. `adb -H 127.0.0.1 -P 5037 start-server` 实测报 `cannot start server on remote host`, 所以自动启动不带地址参数.
- `scripts/build.sh --install ~/.local/bin --release`: 5 个包的 `checksums.txt` 校验通过, 解出的 darwin/arm64 和 darwin/amd64 (Rosetta) 可执行文件 `version` 正常. Linux 和 Windows 包只确认了内容, 没有运行. 发版流水线还没在 GitHub 上跑过.

红米 API 36 (2026-12-15, 红米 23113RKC6C, Android 16, 澎湃 OS3.0.307.0, 开着一个第三方无障碍服务 (MT 管理器的 "Activity 记录")):

- 设备前提: `uiautomator dump` 通过, 单次约 3.1 秒; `input tap` 通过; `persist.security.adbinput=1`; `doctor` 6 项全部 `ok`.
- 无障碍服务: 每 0.5 秒查一次 `dumpsys accessibility` 的 "Bound services". adbx `open`, `snapshot`, 两次 `scroll`, `close` 的整个过程里那个服务一直绑定, logcat 没有它的解绑记录. 对照: `uiautomator dump` 运行的约 2.5 秒里它被解绑, 结束后重新绑定. 测试中点了系统无障碍悬浮菜单里这个服务的条目, 系统把它当成快捷开关把服务关了 (logcat: `performAccessibilityShortcutTargetService` → `disableAccessibilityServiceLocked`), 和 adbx 的连接无关, 已经用 `settings put secure enabled_accessibility_services` 恢复. 所以 "主要风险" 里加了一条: agent 不要点这个菜单.
- 新功能: `scroll --to-end` (已在底部时 1 次滑动后 `no UI change`, 往上滑回顶部约 7 秒), 带选择器容器的 `scroll id=scroll_headers down --until text=省电与电池` (约 3 秒), `wait` 已在屏幕上的文字, `wait --gone` 不存在的文字, 点搜索框后 `keyboard` 为 `shown`, `fill id=input` 后 `keyboard hide` 收起键盘 (给完整快照), 再 `keyboard hide` 不按键 (`no UI change`), `screenshot` 的 png 和 jpg, `screenshot --refs` (图上的框和标签与快照一致), `tap --hold 700ms` (搜索结果没有长按处理, 抬起时当成点击进了页面), 两个选择器的 `drag ... --hold 0s` (两头只读一次树), `swipe`, `drag` 选择器找不到 (`not_found`) 和匹配多个 (`ambiguous`), Chrome 网页上 `pinch out` 放大, `pinch in` 恢复 (截图确认).
- `screenshot --refs` 第一次跑时 server 在 native 层崩溃 (`gDefaultTypeface == nullptr`): `app_process` 进程没有系统字体表. 改成先加载系统字体后通过, 见 "截图".
- 提速 (每组 10 到 15 次的中位数, 设置首页): 旧版 `snapshot` 约 735 ms, 新版约 625 ms; `wait` 已在屏幕上的文字约 800 ms 降到约 630 ms. 来自深度优先预取和采样时机调整, 见 "界面稳定的判定".

没在真机上触发的新分支: 控件窗口掉到焦点窗口后面报 `covered` (展开通知栏时 HyperOS 上旧节点 `refresh()` 直接失败, 报的是 `stale_ref`; 设置里改设备名称是新页面不是对话框), `fill_unverified`, 写响应失败后不提交 ref 和 toast, 中途 `FAIL device offline`, socket 截止时间先到的超时, 读树超过 10000 个节点或 256 层, 等稳定最后一次读取失败时报错, 两棵不完整的树不算到头, 第一个按下返回 false 后补发取消, `keyboard` 找不到焦点窗口. 这些按代码和单元测试确认 (等稳定的时序在 `server/test` 里用假时钟测).

系统层, `text=` 按段匹配, `scroll --max`, 下拉刷新 (2026-12-15, 红米 API 36, 业务 App A 的列表页和详情页, 只做查看类操作):

- 系统层: 默认快照只有 App 一个窗口; `snapshot --all` 多出状态栏 (systemui), 手势导航条 (miui.home) 和无障碍悬浮菜单 (systemui) 三个窗口, 节点带 ref. `wait --timeout 1s "text=Activity 记录"` (菜单里的条目) 报 `wait_timeout`, 选择器找不到它; 整个过程里那个无障碍服务一直开着. `--all` 之后的下一个 `wait` 给完整快照, 再下一个是 `no UI change`.
- `text=`: 列表页 `wait text=移出仓库` 匹配 5 张卡片 (合并前的一段); `tap text=移出仓库` 报 `ambiguous`, 没点; `tap` 卡片单号那一段进了详情页.
- `scroll --max`: 列表 `scroll down --to-end --max 30` 滑满 30 次约 41 秒, 报 `scroll_limit` (列表还在分页加载); `scroll up --to-end --max 50` 约 42 秒回到顶部并停下 (屏幕不再变化).
- 下拉刷新: 在顶部 `scroll up`, 差异里出现 "正在刷新…" 刷新头, App 的网络日志里重新请求了第一页; `wait --gone "text~=正在刷新"` 等到刷新头消失.
- 命令行: `scroll down --max 3` (没有 `--until` / `--to-end`) 退出码 2.

滑动和 `wait --gone @ref` (2026-12-15, 红米 API 36, 业务 App A 的列表页, 只做查看类操作):

- 滑动帧数: 每次 `scroll` 前 `dumpsys gfxinfo <包名> reset`, 之后读 `framestats`, 看列表页窗口里由输入事件触发的帧 (`InputEventId` 非 0). 屏幕触摸时 120 Hz (一帧 8.3 ms).

  | | 旧版 (每 30 ms 一步, 同步注入) | 新版 (每帧一个, 移动不等结果, 缓入缓出) |
  |---|---|---|
  | 一次 `scroll` 的输入帧 | 11 (4 次都一样) | 34 到 36 |
  | 输入帧间隔 | 41.6 ms (5 帧), 9 处超过 1.5 帧 | 移动期间每帧一次; 超过 1.5 帧的只有终点那 100 ms 停顿 |
  | 注入调用总耗时 | 147 到 173 ms / 13 个事件 | 72 到 89 ms / 39 个事件 |
  | 掉帧 (`Janky frames`) | 每次 1 到 2 | 每次 0 到 1 |
  | `scroll` 命令总耗时 | 1.2 到 1.3 s | 1.1 到 1.2 s |

  录屏 (`screenrecord`, 逐帧比亮度差) 也一样: 旧版一次滑动画面变 9 次, 每次跳一大截; 新版变 30 次, 开头和结尾的变化小 (缓入缓出). 滑动距离不变: 前后截图做互相关, 同一条纵向 1000 px 的 `swipe`, 旧版两次都让列表移动 972 px, 新版 973 和 972 px (差的约 28 px 是触摸 slop).
- `swipe` 的惯性: 同一路径 (列表中间, 纵向 1000 px) 来回各滑一次, 看列表第一项和抬起后还有没有帧. 旧版 `--duration 300ms` 滑过 2 项, `--duration 50ms` 只发了 1 个移动事件, 列表没动; 新版 300, 100, 50, 20 ms 滑过的距离都一样, 来回后回到原位, 抬起后 0 帧, 都没有惯性. 对照: `adb shell input swipe 720 2400 720 1400 50` 抬起后又渲染了 424 帧, 列表从 2024 年的单子甩到 2021 年的. 所以改了文档, 不加惯性选项 (见 "手势").
- `wait --gone @ref`: 列表在顶部时 `scroll up`, 差异里出现 `+ @mqi16 TextView "正在刷新…"`, 接着 `wait --gone @mqi16` 读了 6 次树, 1.2 s 后返回, 差异里刷新头三行都是 `-`. 两条命令中间隔了几秒时, 刷新头已经收起, `wait` 0.7 s 直接返回. 连续第二次下拉时刷新在动作的等稳定期间就结束了, 输出 `no UI change`, 没有刷新头那一行.
- `wait --gone` 的错误: 不带 `--gone` 的 `wait @ref` 退出码 2; 刷新头消失后再用它的 ref 报 `stale_ref`; 别的 server 的 ref 报 `stale_ref`; 还在屏幕上的列表 `--timeout 1s` 报 `wait_timeout: @mqi6 after 1000 ms: still on screen`; `snapshot --all` 里状态栏时钟的 ref 报 `bad_request ... is in a system layer`. 协议层: `ref` 和 `sel` 同时给, `ref` 不带 `gone`, `ref` 不是字符串, 都报 `bad_request`, 没有 `dispatched`.
- 回归 (新版): `scroll down --until "text~=2024-12-06"` (8 s), `scroll up --to-end --max 30` (14 s, 回到顶部), `drag ... --hold 0s`, `swipe ... --duration 1s --hold 200ms`, `tap text=<单号>` 进详情页再 `key back`, 都正常. `pinch id=rv_list out` 打开了一个列表项的详情页, 旧版同样如此, 见 "手势".
- 下拉刷新的通用性 (哔哩哔哩 `com.bilibili.app.in` 首页推荐, 同一天): 刷新控件是它自己的 `tv.danmaku.bili.widget.swiperefresh.SwipeRefreshLayout`, 刷新圈由布局自己画, 不是单独的控件 (`dumpsys activity top` 里没有对应的 View). 在顶部 `scroll id=recycler_view up` 时录屏, 按 200 ms 抽帧: 下拉开始约 0.4 s 后出现刷新圈, 转约 1 s, 约 1.6 s 时推荐整体换掉; 命令 3.1 s 返回, 输出是刷新后的完整快照, 没有刷新圈那一行, `wait --gone @ref` 用不上. 用 `input swipe` 下拉后马上 `snapshot`, 也是等稳定期间刷新就结束了 (2.6 s), 树里没有刷新相关的节点. 测试中 `input swipe` 在顶部甩动本身就是下拉, 推荐被刷新了多次.

点输入框后的遮挡检查 (2026-12-17, 小米 2312DRAABC, Android 15, 业务 App A 的新建页: 滚动区里一列数量输入框, 页面随键盘缩短 (`adjustResize`)):

- 本身的高度: 数量框 `dumpsys activity top` 里是 132 px 高, `getBoundsInParent` 读到的也是 132, 输入框被裁掉一截时也不变, 不裁剪这一点成立.
- 正常的点击不报: 键盘收起时点屏幕底部 (会被键盘盖住的位置) 的数量框, 页面把它滚到键盘上方, 没有提示行; 键盘弹着时点另一个露出的数量框, 焦点换过去, 也没有提示行. 输入框下边正好贴着可见区下沿时不算被挡.
- 不该查的点击不查: 键盘弹着, 有焦点的输入框已被滚出可见区, 再点一个文字标签, 输出 `no UI change`, 没有提示行.
- 露出高度的计算: 这个页面上点输入框总会被滚到键盘上方, 造不出真被挡住的情况, 所以临时去掉 "什么时候查" 的条件, 点文字标签来触发检查 (验证后已恢复): 输入框被拖出可见区一截时输出 `input not fully visible: @gpl19 EditText "360" [focused] [long] (54 of 132 px visible)`; 整个滚出可见区时输出 `input not fully visible: EditText "360" (0 of 132 px visible)`, 没有 ref.
- 真被键盘挡住: 临时把这个页面改成键盘弹出时不调整 (`adjustNothing`), 装到手机上后改回并重装. 键盘收起时点屏幕下方的数量框, 键盘弹出后输入框整个在键盘下面, 输出 `input not fully visible: EditText "1500" (0 of 132 px visible)`; 这时快照里键盘下面的控件整个都没有 (Android 15 上被键盘盖住的节点 `isVisibleToUser` 为 false), 所以也没有 ref. 把列表拖到一个数量框跨在键盘上沿再点, 输出 `input not fully visible: @fqo174 EditText "1600" [focused] [long] (73 of 132 px visible)`, 和截图一致 (输入框上沿约 1398 px, 键盘上沿约 1470 px).
