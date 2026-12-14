# adbx

给 AI agent 用的安卓真机操作命令行. 作用类似 [agent-device](https://github.com/callstack/agent-device) 的 Android 部分, 但不往手机装任何 APK: 手机端是一个用 `app_process` 运行的 dex, 电脑端是一个 Go 单文件命令.

状态: 只有设计, 还没有功能代码.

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
- 启动: `adb shell` 里用 `CLASSPATH=/data/local/tmp/adbx-server.dex nohup app_process / <主类> <dex sha256> <空闲秒数> </dev/null >/dev/null 2>&1 &` 后台运行, stdin, stdout, stderr 都断开. 启动它的 shell 退出后进程能否存活, 列入首次真机验证.
- 就绪: UiAutomation 已连接, 窗口配置已生效 (见 "创建 UiAutomation"), 事件监听已注册, 这些全部完成后才开始监听 socket. 所以 `hello` 成功就代表可以用. Go 轮询 `hello` 直到成功或超时.
- 日志只写 logcat (tag `adbx`), 不写文件. `open` 启动失败时报 `server_start_failed`, 附上本次启动时间之后的 `adbx` 和 `AndroidRuntime` 日志. Java 入口之前的失败 (比如找不到主类) 只会出现在后者.
- 空闲退出: 连续 N 秒没有请求, server 按下面的退出顺序退出, 避免 agent 忘了 `close` 时一直占着 UiAutomation (见 "主要风险"). 默认 10 分钟, `open --idle <时长>` 修改, `--idle 0` 关闭. 处理请求期间不计时.
- 对已经在跑的同版本 server 执行 `open --idle`, 通过 `hello` 更新它的空闲时间, `hello` 返回实际生效的值.
- 退出顺序 (`shutdown` 和空闲退出相同): 停止接受新连接, 断开 UiAutomation, 回复成功 (只有 `shutdown` 需要), 进程退出. Go 收到 `shutdown` 的成功回复时, UiAutomation 已经释放.

### 创建 UiAutomation

照系统 `uiautomator` 命令的做法 (`/system/framework/uiautomator.jar` 里的 `UiAutomationShellWrapper.connect`), 只是连接参数不同:

1. 入口线程调 `Looper.prepareMainLooper()`. 和系统 uiautomator 一样只准备不 loop, 之后入口线程自己当请求线程.
2. 起一个 `HandlerThread` (它自己会 `Looper.prepare()`, 不要在它里面再准备主 Looper).
3. `new UiAutomation(handlerThread.getLooper(), new UiAutomationConnection())`.
4. `connect(FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)`. 无参的 `connect()` 等于 `connect(0)`, 会暂停手机上其他无障碍服务 (TalkBack, App 用到的无障碍功能), 对照 SDK 源码注释确认.
5. 配置窗口读取: 先 `getServiceInfo()` 拿到原配置, 在原 flags 上追加 `FLAG_RETRIEVE_INTERACTIVE_WINDOWS`, 再 `setServiceInfo()`. 不能新建配置或直接覆盖 flags, 否则会丢掉 `UiAutomationConnection` 默认带的 `FLAG_REPORT_VIEW_IDS` (资源 id), `FLAG_INCLUDE_NOT_IMPORTANT_VIEWS` 和事件订阅. 设置后重新读取确认标记都在, `setServiceInfo` 出错只写日志不抛异常, 所以不确认就不算就绪.

线程分工:

- HandlerThread: 只接收无障碍回调, 只记录 toast, 不做阻塞操作. 在回调线程里阻塞等待会收不到自己要等的事件.
- 请求线程 (入口线程): 读树, 动作, 等待稳定.
- accept 线程: 接收连接, 检查身份, 请求线程忙时直接回 `busy` (见 "并发和手动操作").

隐藏 API:

- 构造函数, `UiAutomationConnection`, `connect(int)`, `disconnect()` 都是隐藏 API, 不在 `android.jar` 里, 用反射调用. 这些反射集中在一个小的 Java 适配类里.
- 外部 dex 在 `app_process` 里能否反射访问它们, 是**待验证的运行前提**: 系统自带的 `uiautomator.jar` 能调用, 不等于外部 dex 也能. 失败时 `open` 分阶段报告: 类不存在, 方法不存在, 访问被拒, 连接超时.
- 依据: 2026-12-14 反编译测试机 (小米, API 35) 的 `uiautomator.jar`, 调用的就是这个 `(Looper, IUiAutomationConnection)` 构造函数; SDK 源码 API 33, 35, 36 都有它. 它标了 deprecated, 固定用 `DEFAULT_DISPLAY`, 手机单屏够用. 哪天某个 API 版本删掉它, 再换 `(Context, IUiAutomationConnection)` 版本.
- 不需要 Context, 不需要 `ActivityThread`.

### 通信

- 手机端监听抽象 unix socket `adbx`.
- 不用 `adb forward`. Go 直接连本机 adb server, 按 adb host 协议发两次请求: 先 `host:transport:<serial>`, 再 `localabstract:adbx`. 每次请求都是 4 位十六进制长度前缀加内容, 都要读 `OKAY` 或 `FAIL` 加错误信息. 之后就是到手机 socket 的原始字节流. 没有端口分配, 没有转发要清理, 多设备也不会端口冲突.
- 每条命令开头确定一次 adb server 地址和设备, 后面的推送, 启动, 通信都用这同一个结果:
  - adb server 地址默认 `127.0.0.1:5037`, 也认 adb 自己的环境变量 (具体变量和优先级以本机 platform-tools 为准, 实现时核对). 调 `adb` 命令时用 `-H` / `-P` 传同一个地址.
  - 设备: 用 `-s` 或 `ANDROID_SERIAL`. 都没给时发一次 `host:devices`, 恰好一台状态为 `device` 的才自动选, 之后都用它的 serial.
- 错误分开报告: adb server 连不上 (`adb_unreachable`), 没有设备, 多台设备, 设备离线或未授权 (`device_error`), 手机端 server 没在运行 (`server_not_running`). 都不自动启动, 不自己猜.
- 推送 dex 和执行 `adb shell` 仍然调 `adb` 命令, 只有数据流走直连.

### 连接鉴权

抽象 socket 手机上任何 app 都能连, 不检查的话任意 app 都能借 shell 权限点击和读屏.

- server 对每个连接, 在读请求之前取 `LocalSocket.getPeerCredentials().getUid()`, 只接受 2000 (shell) 和 0 (root). 其他 uid, 以及取不到凭据时, 直接关闭并写 logcat.
- 信任边界: 信任设备上的 shell 和 root 身份. 拿到的是直接对端进程 (经 adb 进来时是 adbd) 的身份, 不是电脑上 Go 进程的身份. 第一版不做额外的认证协议.
- `hello` 里的 dex sha256 只用于版本比较, 不当身份凭证.
- 测试机上经 adbd 进来的连接实际是哪个 uid, 列入首次真机验证.

### dex 部署和版本

- dex 通过 `go:embed` 打进 Go 可执行文件, 安装只需一个文件.
- 手机上只放一个 dex: 固定路径 `/data/local/tmp/adbx-server.dex`, 先推临时名再 `mv` 覆盖. 不按版本号起名, 避免旧版本越积越多. server 不写任何文件, 控件树只在内存里.
- 版本的唯一依据是 dex 的 sha256:
  - `open` 先发 `hello`. server 在跑且返回的 sha256 等于内嵌 dex 的, 直接复用.
  - server 在跑但 sha256 不同 (旧版本), 先发 `shutdown`, 再部署新版.
  - 部署时比对 `adb shell sha256sum /data/local/tmp/adbx-server.dex`, 不同才推.
  - 启动时 Go 把 sha256 作为参数传给 server, server 在 `hello` 里原样返回.

## 命令 (第一版)

| 命令 | 作用 |
|---|---|
| `adbx open [--idle 10m]` | 按需推送 dex, 启动 server (已是同版本则复用并更新空闲时间), 等 `hello` 成功 |
| `adbx snapshot [--full]` | 精简文字控件树, 可交互控件带 `@ref`; `--full` 不截断长文字 |
| `adbx tap [--long] @ref` / `adbx tap [--long] X Y` | 往控件可见区域或给定坐标注入触摸, `--long` 为长按, 等界面稳定, 返回差异 |
| `adbx scroll [@ref] up\|down` | 在控件可见区域内 (不给 ref 时整个屏幕) 注入一次滑动, 等界面稳定, 返回差异 |
| `adbx fill @ref 文本` | 用 `ACTION_SET_TEXT` 替换输入框全部文字, 支持中文; `fill @ref ""` 清空. 等界面稳定, 返回差异 |
| `adbx key back\|enter\|home` | 注入按键, 等界面稳定, 返回差异 |
| `adbx close` | 让 server 断开 UiAutomation 并退出; 确认没在运行时提示并以 0 退出 |

- 选设备照 adb 的习惯: 全局 `-s SERIAL`, 没给时读 `ANDROID_SERIAL`, 都没有就自动选唯一一台 (见 "通信").
- `fill @ref ""` 和漏写文本参数是两回事: 前者清空, 后者是参数错误.
- 不做:
  - 输入法服务和逐字 `type` (用 `fill` 代替).
  - `snapshot -i` 之类的多种快照格式.
  - `fill --stdin`: agent 一般直接传参数.
  - 启动应用: 直接用 `adb shell am start` 或 `adb shell monkey -p <包名> 1`.
  - 截图: 直接用 `adb exec-out screencap -p`.
  - 等某段文字出现: 反复 `snapshot`.
  - iOS, 录制回放.

### 快照: 读哪些窗口

用 `getWindows()` 读窗口 (需要 "创建 UiAutomation" 第 5 步的配置), 再按下面的规则选:

1. 以有输入焦点的窗口 (`isFocused`) 为准, 只输出它和层级比它高的窗口 (弹窗, 菜单, 悬浮窗). 比它低的 (被弹窗压住的页面) 不输出, 否则 agent 会去点被挡住的控件, 实际点到弹窗外面把弹窗关掉.
2. 找不到焦点窗口 (一般是正在切换页面) 时返回 `no_focused_window`, 不去猜.
3. 焦点窗口的根节点读不到 (`getRoot()` 返回 null) 时, 在等待预算内重读, 一直读不到返回 `root_unavailable`. 层级更高的窗口读不完整 (根节点或部分子节点为 null) 时, 窗口标 `[partial]`. 读取失败不当成节点全部消失, 不完整的树不当差异基准.
4. 键盘窗口不展开按键, 只输出一行 `# keyboard`. 输入走 `fill`, 收起键盘用 `key back`.
5. 状态栏和导航栏不输出: 不是焦点窗口的系统窗口, 并且是贴着屏幕上边或下边的窄条. 用位置判断, 不靠窗口名字 (各家 ROM 名字不同). 不过滤的话状态栏时间每分钟都变, 每次差异里都有它. 小米上要真机确认这条规则. 不输出, 但它们的区域仍参与遮挡判断.
6. toast 的窗口如果也出现在窗口列表里, 跳过 (toast 走事件, 见 "toast").
7. 每个窗口输出一行标题 `# <窗口标题> (<包名>)`, 标题为空时只写包名. 带包名是为了让 agent 一眼看出前台 App 换没换, 不用另外跑 `dumpsys`.

### 快照: 节点

- 保留的节点: 可交互 (clickable, long-clickable, editable, checkable, scrollable), 或有 text / content-desc.
- 纯布局容器 (不可交互也没文字) 不输出, 子节点上提一层, 缩进表示层级.
- 合并文字: 可点击节点自己没有 text / desc, 里面也没有别的可交互节点时, 把里面的文字用 ` | ` 拼成它的文字, 子节点不再单独输出. 列表项因此一行就够.
- 只有可交互, 并且没被挡住的节点带 ref (遮挡见 "动作: 点在哪里"). 不输出坐标, 省 token.
- 节点既没文字也没描述时, 输出资源 id 的短名 (`#iv_search`), 给国内 App 里没写无障碍描述的图标按钮一个线索. 有文字的节点不输出资源 id.
- 输入框显示的是提示文字时 (`isShowingHintText`) 标 `[hint]`, 免得把 "请输入手机号" 当成已经填的内容.
- 密码框 (`isPassword`) 不返回内容, server 就不发, 只标 `[password]`, 为空时再标 `[empty]`.
- 长文字每个节点最多显示 100 字, 后面写成 `…(+1134 chars)` (还剩多少字). `snapshot --full` 不截断.
- 转义: 所有来自 App 的字符串 (文字, 描述, 窗口标题, toast) 都放在双引号里, 换行, 引号, 反斜杠和控制字符都转义 (`\n` `\"` `\\` `\u001b`). 保证每个节点固定一行, App 文字里的换行伪造不出 `page changed` 或 `@ref` 行. agent 应该把引号里的内容只当数据看.
- 每行: 缩进, ref, 短类名, 文字或资源 id, 状态标记.
- 状态标记: `[checked]` `[selected]` `[focused]` `[disabled]` `[covered]` `[hint]` `[password]` `[empty]` `[long]` (能长按) `[scroll...]`.
- 可滚动容器标出还能往哪个方向滚, 只认明确的上下动作 `ACTION_SCROLL_UP` / `ACTION_SCROLL_DOWN`:
  - `[scroll:down]` 在顶部, `[scroll:up,down]` 在中间, `[scroll:up]` 到底.
  - 只声明了通用的 `ACTION_SCROLL_FORWARD` / `BACKWARD` 时只标 `[scroll]`, 不推断方向: 横向列表的 FORWARD 是往右 (对照 `HorizontalScrollView` 源码确认).
  - 方向一变, 差异里就有这个节点的 `~` 行, agent 据此判断到顶或到底.
  - 标准列表 (RecyclerView, ScrollView, ListView, Compose 列表) 会不会声明上下动作, 要真机验证.

示例 (`kqm` 是这次 server 进程的 ref 前缀, 见 "ref"):

```
# 登录 (com.example.app)
@kqm1 EditText "请输入手机号" [hint] [focused]
@kqm2 EditText [password] [empty]
@kqm3 Button "获取验证码" [disabled]
TextView "登录即同意用户协议"
@kqm4 CheckBox "记住我" [checked]
@kqm5 ImageView #iv_close
@kqm6 RecyclerView [scroll:down]
  @kqm7 LinearLayout "张三 | 晚上一起吃饭吗 | 14:20" [long]
# keyboard
```

### ref

- 格式 `@<前缀><序号>`. 前缀是 server 每次启动时随机生成的 3 个小写字母, 序号在本进程内递增, 不重复使用. server 重启后旧 ref 的前缀对不上, 一律 `stale_ref`, 不会撞上新进程里同号的控件.
- 跨快照保持不变: 控件身份用 `AccessibilityNodeInfo` 的 `equals` / `hashCode` (只比 windowId 和 sourceNodeId, 对照源码确认). 上一次交付的树里已有的控件, 在新树里复用原来的 ref.
- 只保存两棵树: 上一次交付给电脑的, 和正在读的. 消失的控件释放引用, 不为进程里出现过的所有控件保存 ref, 避免常驻时内存一直涨.
- 快照里每个节点的内容 (类名, 文字, 合并后的文字, 资源 id, 状态) 单独保存. `refresh()` 会改写节点对象本身, 它得到的结果只用于本次确认, 不改写差异基准.
- ref 不在上一次交付的树里时返回 `stale_ref`, 不去猜对应的新控件.
- 带 ref 的动作执行前再确认一遍, 防止快照之后界面已经变了 (比如有人手动切页面, 滚动列表):
  1. 对节点调 `refresh()`, 返回 false (控件已不在界面上, 对照源码确认) 时报 `stale_ref`.
  2. 比对内容: 类名, 文字或描述 (合并过文字的节点重读子节点再拼), 资源 id 和快照里的不一样时报 `target_changed`. 列表滚动时系统会把同一个控件拿去显示别的内容, `refresh()` 仍然成功, 只能靠比对内容发现. 位置变了但内容没变是允许的.
  3. 控件禁用时报 `disabled`, 不做无意义的注入.
  4. 用刷新后的位置重新算点击位置和遮挡 (见下一节), 不用快照时记下的位置.

### 动作: 点在哪里

- 可见区域 = 节点的 `getBoundsInScreen` ∩ 屏幕 ∩ 所属窗口的可触摸区域 (`AccessibilityWindowInfo.getRegionInScreen`, API 33 起有), 并要求 `isVisibleToUser()`. 再减去层级更高的窗口 (包括没输出的状态栏, 导航栏和键盘) 的区域.
- 点击位置取可见区域里的一点, 优先中心. 可见区域为空时报 `not_visible`; 节点本身可见但整块被更高窗口挡住时报 `covered`, 快照里标 `[covered]` 且不给 ref.
- 滑动单独处理, 不沿用点击的中心点: 滑动路径在控件的可见区域 (已减去键盘, 导航栏等更高窗口) 里计算, 起点和终点都在区域内. 可见区域太矮, 做不了一次有效滑动时报 `not_visible`.
- 识别不了的情况: 同一个窗口内部的遮罩层, 底部弹出面板, 自定义的触摸分发. 无障碍信息表达不了这些, adbx 不承诺一定点中目标.

### 动作和等待

- `tap @ref` 和 `tap X Y` 走同一条路: 往坐标注入触摸. 不用 `ACTION_CLICK`, 它在自定义控件上经常不生效.
- `tap --long` 同一条路, 按下后停一段时间再抬起. 时长比系统长按阈值稍长 (约 0.8 到 1 秒), 读系统设置还是写死, 实现时定.
- `scroll` 也是注入滑动, 不用 `ACTION_SCROLL_*` 动作, 理由同 tap. 不给 ref 时用整个屏幕. `up` 表示看上面的内容 (手指往下拖), `down` 相反.
- 下拉刷新不单独做命令: 列表已在顶部 (没有 `up` 方向) 时再 `scroll up`, **可能**触发下拉刷新, 也可能只是边缘回弹. 刷新有没有触发, 有没有完成, adbx 判断不了 (刷新圈一般不在控件树里, 数据要等网络), 不报 "刷新成功". agent 看差异, 没变化就隔一会儿再 `snapshot`.
- 注入: 每个注入事件 (按下, 移动, 抬起, 按键按下和抬起) 都检查 `injectInputEvent` 的返回值.
  - 返回 false (它内部吞掉 `RemoteException` 时也返回 false, 对照源码确认) 报 `inject_failed`.
  - 抛 `SecurityException` 报 `inject_denied` (小米没开 "USB 调试(安全设置)" 时就是这个).
  - 按下已成功, 后面的事件失败时, 补发触摸取消 (`ACTION_CANCEL`) 或按键抬起, 不报成功.
  - 注入成功只说明系统收下了事件, 不代表业务操作成功.
- `fill`:
  - 执行前检查: 控件禁用报 `disabled`; 不可编辑 (`isEditable`) 或没声明 `ACTION_SET_TEXT` 报 `not_editable`.
  - `performAction(ACTION_SET_TEXT)` 返回 false 报 `set_text_failed`.
  - 返回 true 也不代表输入框里就是请求的文字: 输入框可能限制长度, 过滤字符或自动格式化 (`setText` 会走 `InputFilter`, 对照 `TextView` 源码确认). 界面稳定后读回实际内容, 和请求不一致时输出一行 `text differs: "<实际内容>"`. 密码框读不了, 不比对. 不自动重填.
- tap, scroll, fill, key 都在动作完整结束后开始等界面稳定 (见下一节), 再返回结果.
- 动作前没交付过树时, server 先读一次作为差异的基准.

### 差异和完整快照

差异比的是控件本身 (和 ref 同一套身份), 所有保留下来的节点都参与, 不只是有 ref 的.

- `+` 新增的节点, `-` 消失的节点 (带它原来的内容, 纯文字节点没有 ref, 只给 ref 也看不出少了什么), `~` 文字或状态变了的节点 (带新内容).
- server 按界面从上到下排好顺序, 每条带所属窗口.

什么时候不给差异, 给完整快照:

1. 焦点窗口换了 (进入新 Activity 或弹窗): 第一行 `page changed`, 然后完整快照.
2. 焦点窗口没换, 但出现下面任一情况: 其他窗口出现, 消失或标题变了 (比如键盘弹出), 节点换了父容器或顺序变了, 差异条数比新树的节点还多. 直接给完整快照, 不说 `page changed`. 完整快照总是以 `# ` 窗口标题行开头, 和差异行一眼能分开.
3. 以上都不是: 给差异. 没有任何变化时输出 `no UI change`.

```
+ TextView "验证码已发送"
~ @kqm3 Button "59s" [disabled]
- TextView "请输入手机号"
```

### 界面稳定的判定

稳定的定义: **精简后的树连续 500 ms 不变**. 最长等 5 s, 这是等待预算. 都是初始值, 真机上再调, 第一版不做成命令参数 (要等更久时 agent 再 `snapshot`).

- 动作完整结束后开始计时: 长按从抬起算, 滑动从最后一个事件算.
- 定时读精简后的树 (初始间隔 200 ms) 比较内容, 不依赖无障碍事件. 返回前至少有一次真正的读取. 事件第一版只用来收 toast, 真机测出读树成本后再考虑用事件减少读取.
- UiAutomation 有节点缓存, 靠无障碍事件失效, 也有 `clearCache()` (对照源码确认). 事件晚到时, 读到的可能是缓存里的旧数据. 每次读之前要不要 `clearCache()`, 等真机测出它对正确性和耗时的影响再定.
- 单次读树可能阻塞 (系统单次交互最长等 5 s). 不打断正在进行的读取. 超出预算后用最后一次完整读取的结果返回, 标 `unstable`; 一次完整读取都没有时按 "快照: 读哪些窗口" 第 3 条处理.
- `snapshot` 也按同一规则等, 所以每次至少 500 ms. 这样 agent 用 `am start` 打开页面后马上 `snapshot`, 不会拿到切换到一半的页面.
- 超时不算失败: 动作已经做了, 结果带 `"stable": false`, 文字输出一行 `unstable`.

不用 `UiAutomation.waitForIdle` (连续 N ms 没有任何无障碍事件) 的原因, 都已对照 SDK 源码确认:

1. 它从最后一个事件开始计时, 不是从调用时刻. 动作前界面已经安静很久的话, App 的事件还没到它就立刻返回, 差异为空.
2. 任何窗口的任何事件都会重新计时, 所以状态栏网速之类一直刷新的系统窗口会让它一直不安静, 每次等满超时.

改成比较精简后的树: 状态栏不在树里, 只改画面不改文字的动画不改变树, 都不影响判定.

解决不了的情况:

- 变化间隔短于 500 ms 的页面 (秒表, 下载进度, 股票行情): 等满 5 s, 返回 `unstable`. 每秒变一次的 (倒计时) 可能在两次变化之间被判为稳定.
- 要等网络的页面: App 在 500 ms 内没有任何反应时, 先返回 `no UI change`. agent 应该再 `snapshot`, 不要重复提交.

### toast

toast 不在控件树里, 从无障碍事件拿.

- 依据 (对照 SDK 源码 `android.widget.ToastPresenter.trySendAccessibilityEvent` 确认): toast 显示时系统发 `TYPE_NOTIFICATION_STATE_CHANGED` 事件, 类名 `android.widget.Toast`, 带弹 toast 的 App 包名, 文字由 toast 的 View 填充. Android 11 起系统代为显示的文字 toast 和 App 自己显示的自定义 toast 都走这里.
- 通知也用同一种事件, 只收类名是 `android.widget.Toast` 的, 不碰通知.
- server 一直收事件, toast 连同收到的时间进队列. 每个成功响应 (snapshot 和所有动作) 都带上 "上次返回以来出现的 toast", 然后清空. 提交后 toast 晚出现时, 下一次 `snapshot` 也能看到.
- 这些 toast 不一定是这次命令引起的, 所以带相对时间 (相对响应时刻), agent 自己判断.
- 自定义 toast 可能没有可读文字, 这时输出 `toast <no text> (...)`, 不伪造内容.
- 队列最多 20 条, 超出丢最旧的, 响应里写明丢了几条.
- Snackbar 不是 toast, 是 App 页面里的控件, 正常出现在树和差异里.
- 拿不到: server 启动之前弹出的 toast.
- 要真机确认: 小米 HyperOS 是否还发这个事件.

### 并发和手动操作

- 多台设备: 每台跑自己的 server, Go 按 serial 连接, 互不影响.
- 一台手机一次只处理一条请求. 请求线程正在处理时, 新连接直接回 `busy`, 不排队. 排队会让超时退出的客户端的请求在之后才执行, agent 以为失败重试一次, 结果提交两次.
- 一台手机同一时间只给一个 agent 用. 差异基准是 "上一次交付的树", 不分请求来源.
- 动作请求失败时, 响应带 `dispatched` 说明动作有没有执行:
  - `false`: 动作没执行 (`stale_ref`, `target_changed`, `covered`, `disabled` 等), 可以修正后重试.
  - `true`: 至少有一个事件已经注入或 `ACTION_SET_TEXT` 已经执行, 但之后失败了 (比如注入中途失败, 或动作后读树得到 `root_unavailable`). 动作可能已经生效, agent 应该先 `snapshot`, 不要直接重试.
- Go 端每条命令总超时 30 s, 超时报 `timeout`. 这时动作是否执行未知, 提示 agent 先 `snapshot` 再决定. 因为不排队, 超时后不会再有排着的旧请求冒出来执行, 只有超时时正在处理的那一条会做完.
- 有人同时手动操作手机时: 带 ref 的动作有执行前确认 (见 "ref"); `tap X Y`, 不带 ref 的 `scroll` 和 `key` 没有这层保护. 差异里会混进手动造成的变化, adbx 分不清.

## 输出

- adbx 自己加的固定词 (标记, 提示, 错误信息) 全用英文, App 的文字一律在转义后的双引号里 (见 "快照: 节点"). 英文固定词也更省 token.
- 成功的结果写 stdout. 失败写 stderr, 一行 `error <code>: <message>`; 动作已执行后才失败的加 `(action dispatched)`.
- 第一版只有这一种文字格式, 不做 `--json`.

结果从上到下的结构 (snapshot 和动作一样):

1. toast 行: `toast "提交成功" (com.example.app, 1.2s ago)`, 有丢弃时加一行 `(3 earlier toasts dropped)`;
2. 没稳定时一行 `unstable`;
3. `fill` 读回不一致时一行 `text differs: "..."`;
4. snapshot: 完整快照. 动作: `page changed` 加完整快照, 完整快照, 差异, 或 `no UI change` (见 "差异和完整快照").

```
$ adbx tap @kqm3
toast "验证码已发送" (com.example.app, 0.4s ago)
~ @kqm3 Button "59s" [disabled]

$ adbx tap @kqm9
page changed
# 首页 (com.example.app)
@kqm10 EditText "搜索" [hint]
...

$ adbx tap @kqm7
error target_changed: target content changed since last snapshot; run snapshot again
```

退出码:

| 退出码 | 含义 |
|---|---|
| 0 | 成功, 包括 `unstable` |
| 1 | 任何错误, 具体原因看 stderr 里的 code |
| 2 | 命令行参数用错 |

Go 这边产生的错误码 (和 server 的错误码同一套格式, 见 "协议"):

| code | 含义 |
|---|---|
| `adb_unreachable` | 连不上本机 adb server |
| `device_error` | 没有设备, 多台设备没指定, 设备离线或未授权. message 写明是哪种 |
| `adb_error` | `adb` 命令 (推送, shell) 返回错误, message 原样带上 |
| `server_not_running` | 连不上手机上的 `localabstract:adbx` |
| `server_start_failed` | `open` 启动后等不到 `hello`, message 附失败阶段和本次启动的日志 |
| `timeout` | 单条命令超过 30 s, 动作是否执行未知 |

## 协议 (初稿)

一行一个 UTF-8 JSON. Go 每次命令建一个连接, 发一个请求, 读一个响应, 然后关闭. `--full` 的快照可能很长, Go 按行读取时不能用 `bufio.Scanner` 默认的 64 KiB 单行上限.

请求:

```
{"cmd":"hello","idle_exit":600}
{"cmd":"snapshot"}
{"cmd":"tap","ref":"kqm3"}
{"cmd":"tap","x":540,"y":1200}
{"cmd":"tap","ref":"kqm3","long":true}
{"cmd":"scroll","ref":"kqm6","dir":"down"}
{"cmd":"scroll","dir":"up"}
{"cmd":"fill","ref":"kqm1","text":"你好"}
{"cmd":"key","key":"back"}
{"cmd":"shutdown"}
```

`hello` 的 `idle_exit` 可选, 给了就更新空闲退出时间 (秒, 0 表示关闭).

响应:

```
hello:
{"ok":true,"sha256":"...","pid":12345,"prefix":"kqm","idle_exit":600}

snapshot:
{"ok":true,"stable":true,"toasts":[...],"toasts_dropped":0,"windows":[...]}

tap, scroll, fill, key:
{"ok":true,"stable":true,"toasts":[...],"toasts_dropped":0,"view":"diff","changes":[{"op":"add","window":1,"node":{...}}]}
{"ok":true,"stable":true,"toasts":[...],"toasts_dropped":0,"view":"full","windows":[...]}
{"ok":true,"stable":true,"toasts":[...],"toasts_dropped":0,"view":"page_changed","windows":[...]}
fill 读回不一致时多一个 "fill_actual":"..."

失败:
{"ok":false,"code":"stale_ref","message":"...","dispatched":false}
```

- `view`: `diff` 时给 `changes`, `full` 和 `page_changed` 时给 `windows`. `changes` 为空数组就是 `no UI change`.
- `changes` 每项: `op` (`add`, `remove`, `change`), `window` (窗口 id), `node` (`remove` 时是消失前的内容). server 已按界面从上到下排好.
- `dispatched` 只在动作请求失败时出现.
- toast: `{"text":"提交成功","pkg":"com.example.app","ago_ms":1200}`, 没有可读文字时 `text` 为空字符串.
- 窗口: `{"id":1,"type":"app","title":"...","pkg":"...","partial":false,"nodes":[...]}`. `type`: `app`, `system`, `ime` (键盘, `nodes` 为空), `other` (无障碍浮层, 分屏分隔条等).
- 节点: `ref` (可交互且没被挡住时才有), `depth`, `cls`, `text` (完整, 合并后的文字也放这里, 密码框不给), `desc`, `rid` (资源 id 短名), `flags`.

server 错误码 (message 用英文):

| code | 含义 |
|---|---|
| `bad_request` | JSON 不合法或缺字段 |
| `unknown_cmd` | 不认识的 cmd |
| `busy` | 正在处理别的请求 |
| `stale_ref` | ref 不在上一次交付的树里, 前缀不是本进程的, 或控件已不在界面上 |
| `target_changed` | ref 对应的控件内容和快照时不一样了 |
| `disabled` | 目标控件被禁用 |
| `not_visible` | 控件没有可用的可见区域 |
| `covered` | 控件被层级更高的窗口挡住 |
| `no_focused_window` | 找不到有输入焦点的窗口 |
| `root_unavailable` | 焦点窗口的根节点在等待预算内一直读不到 |
| `not_editable` | fill 的目标不可编辑或不支持 `ACTION_SET_TEXT` |
| `set_text_failed` | `ACTION_SET_TEXT` 返回 false |
| `inject_failed` | `injectInputEvent` 返回 false |
| `inject_denied` | 注入时 SecurityException |
| `internal` | 其他异常, message 带异常类名和信息 |

## 目录

```
*.go                 Go 命令, package main 放仓库根目录. 先不拆 cmd/ 和 internal/, 需要时再拆
server/src/          手机端 Java 源码 (隐藏 API 的反射集中在一个适配类)
scripts/build.sh     生成 dex 到 build/, 再 go build, 装到 ~/.local/bin/adbx
build/               构建产物 (gitignore), go:embed 从这里取 dex
```

## 构建

只有一步: `scripts/build.sh`. 它依次:

1. 用 JDK 17 的 `javac` 编译 `server/src` 到 Java 8 字节码, classpath 是 `$ANDROID_HOME/platforms/android-35/android.jar`;
2. 用 `$ANDROID_HOME/build-tools/36.1.0/d8` (d8 一般不在 PATH 上) 转成 `build/adbx-server.dex`;
3. `go build` 装到 `~/.local/bin/adbx`, 用 `command -v adbx` 验证.

android.jar 和 d8 的版本在脚本里写死, 缺了直接报错, 不自动挑别的版本.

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

- 同一时间只能有一个 UiAutomation 连接: adbx 开着时, `uiautomator dump`, Maestro, agent-device 都会冲突, 反过来也一样. 所以 `open` 和 `close` 保持显式, 不在其他命令里自动启动 server, 并且有空闲退出.
- 影响用户的无障碍服务: 用 `FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES` 连接, 避免暂停 TalkBack 等服务. 小米上实际效果待验证.
- 影响用户的旋转设置: `UiAutomationConnection` 断开时会恢复连接时记下的旋转设置 (对照源码确认), 连接期间用户手动改的旋转设置可能被改回去.
- 隐藏 API: 外部 dex 能否反射访问待验证; 构造函数是 deprecated 的, 目前只在小米 API 35 上确认过系统自己在用. 其他 ROM 和 API 版本要逐台验证.
- 节点缓存: 读到旧数据的可能见 "界面稳定的判定".
- 同一窗口内部的遮挡识别不了, 见 "动作: 点在哪里".
- ART 可能在 `/data/local/tmp` 下给 dex 生成 oat 等文件, 违反 "手机上只放一个 dex". 第一次跑通后检查 `/data/local/tmp`, 有新增文件再处理.

## 开工前待定

- 协议字段名是初稿, 写 server 时最终确定, 改了同步这里.
- 等待的初始值 (500 ms 不变, 最长 5 s, 采样间隔 200 ms) 在真机上调.
- 每次读树前要不要 `clearCache()`, 真机测完再定.

## 首次真机验证

开工后按这个顺序验证, 结果补进本文件.

| 优先级 | 验证内容 | 通过标准 |
|---|---|---|
| P0 | 外部 dex 创建, 连接, 断开 UiAutomation | 反射调用成功; 退出后 `uiautomator dump` 能正常用 |
| P0 | 其他无障碍服务和旋转设置 | 明确连接期间和退出后的实际影响 |
| P0 | 后台存活和空闲退出 | 启动它的 shell 退出后仍能通信; 退出后 UiAutomation 已释放 |
| P0 | LocalSocket 对端身份 | 经 adbd 进来的连接实际 uid 和设计一致 |
| P0 | 手动切页面, RecyclerView 复用 | 旧 ref 不会操作到已换内容的控件 (`stale_ref` 或 `target_changed`) |
| P0 | 动作中断和超时 | 并发时回 `busy`; 失败响应的 `dispatched` 正确 |
| P1 | 中文, 清空, 长度限制, 自动格式化 | `fill` 能准确报告实际内容 |
| P1 | 键盘, 弹窗, 同窗口遮罩 | 遮挡判断符合预期, 识别不了的情况和文档一致 |
| P1 | 连续快照和大列表 | 测出读树耗时, 缓存影响和常驻内存 |
| P1 | toast 和异步页面变化 | 能看到晚到的 toast 和变化, 不误报成功 |

## 设备前提

- `adb shell uiautomator dump` 能导出, `adb shell input tap` 能点击. 两项都通, 方案才成立.
- 小米系要打开 "USB 调试(安全设置)" (`persist.security.adbinput=1`), 否则注入点击报 SecurityException.
- 企业管控机可能连 shell 注入也禁止, 用之前先测上面两项.

已验证:

| 日期 | 设备 | 系统 | uiautomator dump | input tap |
|---|---|---|---|---|
| 2026-12-14 | 小米 2312DRAABC | Android 15 (API 35), 澎湃 OS3.0.9, `persist.security.adbinput=1` | 通过, 单次 3 秒 | 通过 |
