# Windows 本地模拟器环境

## 2026-12-01 采集失败的真正原因：雷电应用商店悬浮广告

### 症状

任务每一轮都失败，日志停在「抖音首页未就绪」「搜索结果未识别到目标抖音号」，
`dumpsys window | grep mCurrentFocus` 显示焦点是 `com.android.flysilkworm` 而不是抖音，
但 `adb shell pidof com.ss.android.ugc.aweme` 明明有进程、截图里抖音也在正常播放。

### 根因

雷电 9 自带的「应用商店」`com.android.flysilkworm`（`/system/priv-app/ldAppStore`）
申请了 `SYSTEM_ALERT_WINDOW`，会在抖音之上弹一个整屏推荐广告（示例：「变形金刚 今日正式首发 / 立即下载」）。
这个悬浮窗：

- 抢走 `mCurrentFocus`，`uiautomator`/Appium 的 `getPageSource()` 只能看到**悬浮窗那一层**的节点，
  所以 `//*[@text='首页']` 永远返回空 —— 代码据此判定「没进首页」；
- 盖住半屏，坐标兜底和点击全部打在广告上；
- 广告自带关闭按钮，但位置随素材变化，无法稳定点掉。

之前把这类失败归因为「抖音页面结构改版」「搜索风控滑块」，实际都被这层广告误导了。

### 处置（重启后会自动复现，必须写进启动流程）

```powershell
$adb = 'D:\D3SereinLab\sdk-win\platform-tools\adb.exe'
& $adb -s emulator-5554 shell "pm disable-user --user 0 com.android.flysilkworm"
& $adb -s emulator-5554 shell "appops set com.android.flysilkworm SYSTEM_ALERT_WINDOW deny"
& $adb -s emulator-5554 shell "am force-stop com.android.flysilkworm"
```

`start-crawl.ps1` 每次启动都会执行这段（幂等），`scripts/watchdog.ps1` 会在它被
重新启用时再次压制。禁用后 `mCurrentFocus` 回到
`com.ss.android.ugc.aweme/.main.MainActivity`，Appium 能读到
`text="首页" content-desc="首页，按钮" bounds="[33,1523][101,1569]"`，`homeVisible` 恢复正常。

### 仍未解决的：抖音在 houdini 上崩溃 / ANR

广告问题解决后，剩下的是**环境级**问题，代码只能止损不能根治：

| 现象 | 证据 | 触发点 |
| --- | --- | --- |
| SIGSEGV | `Fatal signal 11 (SEGV_MAPERR), fault addr 0x662b0 in tid (vod_st_man)`，栈顶全在 `/system/lib64/libhoudini.so` | 进入推荐流开始播放视频后约 10-15 秒，几乎必然 |
| ANR | `InputDispatcher: Application is not responding ... Wait queue head age: 39s` | 搜索结果页（`SearchResultActivity`）偶发，主线程卡死 |
| 另一路崩溃 | `tid (#tp-serial-27)`，同样在 `libhoudini.so` | 冷启动阶段随机 |

- 设备是 x86_64 + `libhoudini.so` 做 arm64 翻译，抖音 39.3.0 只有 `arm64-v8a`，全靠翻译层跑。
- 停止播放类操作（停在「我」页面）时可以稳定 60 秒以上不崩；`am force-stop` + 重启客户机
  （`adb reboot`）都不能消除，属于翻译层缺陷。
- 可选的根治方向（未验证，按成本排序）：
  1. 换抖音版本（换到不依赖 vmsdk 播放器插件的旧版本），需要重新登录；
  2. 换 Android 7.1 / 32 位实例，让抖音走 armeabi-v7a（32 位 houdini 更成熟），需要重新登录；
  3. 换一个 ARM 翻译更完整的模拟器镜像。
- 在此之前，采集会以「失败—降频重试」的方式空转，因此代码加了熔断（见下）。

### 新增的止损机制

- `DeviceHealthGuard`：连续 3 次「抖音崩溃 / 首页未就绪」后暂停下发任务 15 分钟，
  任务退回待执行且**不消耗重试次数**。配置项 `phone.device-guard.*`
  （环境变量 `DOUYIN_DEVICE_CRASH_THRESHOLD`、`DOUYIN_DEVICE_PAUSE`）。
  之前没有这层保护时，崩溃环境下每个任务会以 5 分钟一轮的速度烧光 30 次重试。
- `DouyinCrawler.inputSearchText`：输入动作抛 `Unable to perform W3C actions` 时先判 ANR，
  点掉「等待」后直接抛 `DouyinNotReadyException` 结束本轮，不再在冻结界面上盲点。
- `ScheduledTask`：抖音号是 `NICKNAME_` 占位符的任务直接跳过并提示（这种值搜不到账号，
  派下去只会白烧重试）；「设备占用中」日志每轮只打一条，不再按排队任务数刷屏。

### Appium 自己会崩：一次 adb 超时打掉整个进程

这是 16:20 这次「采集突然全失败」的直接原因，与抖音崩溃无关：

```
[WD Proxy] Error: timeout of 240000ms exceeded        ← 查找 //ImageView[contains(@resource-id,'search')]
[BaseDriver] Shutting down because we waited 300 seconds for a command
[W3C] DELETE /session/... → adbExec ... 'settings delete global hidden_api_policy' timed out after 60000ms
uncaughtException: Error executing adbExec ...          ← 进程退出
```

- Appium 1.22.3 **没有注册 `uncaughtException` 处理器**，会话清理阶段那条 adb 命令超时后
  抛出的异常直接把 node 进程带走；后端随即全部 `Connection refused: getsockopt`。
- 上游诱因是设备端 `uiautomator2` 服务（adb 转发 8200）卡死，导致查找类命令 240 秒超时。
  会话被拖垮后，清理动作又撞上同一个卡死设备，最终把 Appium 打死。

处置（三层，缺一层都不够）：

1. **Appium 经 `scripts/appium-keepalive.js` 启动**：先接管 `uncaughtException` /
   `unhandledRejection`，只记日志不退出，再调用 Appium 自己的 `main()`。
   从此这条 adb 超时不会再打死服务。
2. **守护进程重启 Appium 前先重置设备端服务**：`am force-stop io.appium.uiautomator2.server`
   与 `...server.test` + `adb forward --remove tcp:8200`，否则新会话会复用那个卡死的进程。
3. **后端建会话前等待而非立即失败**：`AndroidCollector.awaitAppiumReady` 对「连不上」
   最多等 45 秒（`APPIUM_READY_WAIT_SECONDS`），把守护进程重启 Appium 的空窗期平滑过去；
   HTTP 应答异常（端口写错等）仍然立即失败，不等。

> 反向验证：`Get-NetTCPConnection -LocalPort 4725` 有监听但 `/wd/hub/status` 不通 = 假死，
> 守护进程会杀掉重启；端口完全没有监听 = 进程已退出，日志里应能看到
> `appium-4725.err.log` 中的 `uncaughtException`。

### 两个容易误判的环境坑

**1. `Start-Process` 被代理变量打死，Appium 静默起不来**

装了 Clash / v2ray 一类代理工具的机器，环境里常同时存在 `HTTPS_PROXY` 和 `https_proxy`。
`Start-Process` 复制环境时按大小写不敏感撞车，直接抛：

```
已添加项。字典中的关键字:“HTTPS_PROXY”所添加的关键字:“https_proxy”
```

表现极具误导性：Appium **没有任何输出**，`logs/appium-4725.out.log` 和 `.err.log` 都是空的，
看起来像端口/参数问题，其实是进程根本没被拉起来。`start-crawl.ps1` 与 `watchdog.ps1` 的
`Start-DetachedProcess` 会捕获该异常、清掉代理变量后重试一次（连本机模拟器本就不该走代理）。

**2. 别用「adb shell 能通」判断客户机健康**

窗口服务卡死时 `adb shell echo hi` 依然 60 毫秒返回，但 `dumpsys window` 十几秒都返回空内容，
随后 Appium 建会话要跑的 `adb shell settings delete global hidden_api_policy...` 60 秒超时，
整条链路全红。真正的判据是 **`dumpsys window` 能否在秒级返回并包含 `mCurrentFocus`**，
`watchdog.ps1` 的 `Test-GuestResponsive` 就按这个探测；连续 3 次不通过才重启模拟器实例
（`adb reboot` 在客户机已卡死时往往再也起不来，必须 `ldconsole quit` + `launch`）。

### 抖音滑块验证（必须人工）

搜索一旦被判定异常，抖音会弹 `com.bytedance.bdturing.BdTuringVerifyActivity`：
「请完成下列验证后继续」+ 三个半圆拼图 + 「按住左边按钮拖动完成上方拼图」。
这一步**无法稳定自动通过**（拼图位置每次随机，硬试会加重风控）。
此时 `SearchGuard` 会进入 900 秒冷却、调度器停止下发任务，日志明确写「搜索风控冷却中」。
处理方式：在雷电窗口里手动把拼图拖到位 → 等冷却结束自动继续。

### 一键启动与守护

```powershell
./start-crawl.ps1 -Watch      # 环境 + 后端 + 守护
./start-crawl.ps1 -Build -Watch
./start-crawl.ps1 -Stop       # 停后端与 Appium，保留模拟器
```

`start-crawl.ps1` 会做：JDK21/SDK/雷电/Appium 定位 → 5555 占用检查 → 起实例 → 等 ADB 与
`sys.boot_completed` → 压制广告包 → 起 Appium（带 `ANDROID_HOME`）→ 起后端（后台、写 `logs/`），
每一步失败都给可执行的修复提示。`scripts/watchdog.ps1` 每 20 秒检查 adb/Appium/广告包/崩溃弹窗。

排查日志用 `python scripts/tail-log.py`：后端同时写 GBK（`System.out`）和 UTF-8（logback），
直接打开必然有一半乱码，这个脚本逐行自适应解码。

## 2026-11-26 切换到雷电模拟器 9

抖音在雷电模拟器里可以正常登录、正常播放和点击视频，因此采集端从 D3 模板整体切到雷电，
同时把搜索动作纳入节流，避免触发抖音的搜索风控。

### 数据完整性

- 视频任务完成前核验已保存文件和所选评论。可读的录屏还需满足采集时长，短录屏保留现场并在重试时重新录制。
- 录屏时长校验使用输出目录下的 `ffmpeg/bin/ffprobe.exe`，可通过 `FFPROBE_PATH` 指向已有的可执行文件。
- 评论中途失败时保存视频行、已抓取评论及断点，后续继续采集。定时转存把评论写入 MySQL 的 `comment` 表，成功后清理暂存字段。当前单条视频最多采集 1,000 条评论，超过该上限的任务仍显示未完整。
- 同一视频可以同时属于多个地址或综合搜索。升级已有 MySQL 库时需备份 `address_video` 并执行 [主键迁移](../mysql/migrations/20261126-address-video-key.sql)。迁移以 `(uid, address)` 标识一条结果。已应用的数据库跳过这条迁移。
- 本机可用 `./scripts/Track-EmulatorTask.ps1 -TaskId <任务ID> -Loop` 查看任务、该设备的日志、设备锁和端口。脚本通过 `MYSQL_PASSWORD` 及可选的 `REDIS_PASSWORD` 连接本机容器。

### 运行参数

| 项目 | 值 |
| --- | --- |
| 雷电版本 | 9.5.48.0，安装目录 `C:\leidian\LDPlayer9` |
| 实例 | `ldconsole` 序号 0，名称"雷电模拟器" |
| 设备号 | `emulator-5554` |
| 雷电 ADB 本地端口 | 5555（= 5555 + 序号 × 2） |
| ADB 服务端口 | 5037，使用 `D:\D3SereinLab\sdk-win\platform-tools\adb.exe` |
| Appium | 1.22.3，`http://127.0.0.1:4725/wd/hub` |
| 系统 / 分辨率 | Android 9 / 720×1600 / dpi 320（由 1600×900 横屏改回竖屏） |
| 抖音 | 39.3.0，包名 `com.ss.android.ugc.aweme`，已登录 |

### 关键排查：5555 端口被前端占用

本次切换最大的坑是端口冲突：前端 Vite 开发服务一直占用 5555，而 5555 正是雷电实例 0 的
ADB 本地端口。表现是 `adb devices` 里 `emulator-5554` 长期 `offline`、
`ldconsole adb` 报 `device not found`，表面看像"雷电没开 ADB 调试"。

处理方式：

1. 前端开发端口改为 5566（`vite.config.mjs`、后端 CORS 默认值同步修改）；
2. 释放 5555 后重启雷电实例，`127.0.0.1:5555` 恢复监听，`emulator-5554` 变为 `device`；
3. 若端口仍被占用，`run-ldplayer.ps1` 会直接报出占用进程名，不再静默失败。

验证结果：`adb -s emulator-5554 get-state` 返回 `device`；Appium 用
`udid=emulator-5554`、`adbPort=5037` 成功建立 UiAutomator2 会话，识别为
Android 9 / 720x1600 / dpi 320；启动抖音后页面层级包含"首页/推荐/搜索"，无登录提示。

### 搜索节流

抖音搜索过于频繁会出现"操作频繁/请稍后再试"，继续点击会升级为滑块验证。采集侧的处理：

- `SearchGuard` 统一控制所有搜索入口：两次搜索随机间隔 25–45 秒，每小时最多 30 次；
- 命中风控文案（操作频繁/访问频繁/系统繁忙/请稍后再试/安全验证/拖动滑块）后冷却 15 分钟，
  期间调度器不下发任务，任务退回待执行且补偿重试计数；
- 综合视频任务原先"统计一遍 → 返回 → 再搜一次"，现在统计后原地滚回列表顶部，
  一个任务只产生一次搜索；
- 统计/滑动也加了随机停顿，避免"固定 1 秒一次"的机械节奏。

阈值可用 `phone.search-guard.*`（或 `DOUYIN_SEARCH_*` 环境变量）调整；
单测 `SearchGuardTest` 覆盖间隔、小时配额与冷却。

### 主页优惠券浮层遮挡作品区

2026-12-01 09:17，任务 28（`dyee1odajsyy`「君君好物分享」，电商类账号）报
`未能进入预期采集页面`，`run_num` 已到 28。诊断落盘的
`videosDir/no_video_grid_1796087839067.xml` 里没有任何作品节点，也没有"作品"文案，
只有：

- 一个整屏可点击的 `content-desc="关闭"` 遮罩（`resource-id` 形如 `...:id/a+j`，bounds 铺满全屏）；
- 一张从屏幕 20% 高度往下铺的卡片，文案 `满足条件后可享，部分优惠即将过期`。

即抖音自己的优惠券/商城浮层把主页整个盖住了。`clickFirstVideo` 的 10 次等待、排序弹窗处理、
坐标兜底全部打在浮层上，最后只剩一句"未能进入作品区"。

处理：新增 `adb/DouyinOverlayGuard`，用"`com.ss.android.ugc.aweme` 包 + `关闭` + clickable +
bounds ≥ 90% 屏幕"识别整屏遮罩；先点卡片上方的空白遮罩（`h*0.06`，避免命中"立即领取"），
无效再按 back。调用点：`recordAllVideosAndComments` 判主页之前、`clickFirstVideo` 的等待循环、
地点流程的 `goVideoList` 之前。同时给这几处补了崩溃判定，避免崩溃又被写成"页面结构变了"。

### 卡在启动闪屏：Appium 报 "Timed out waiting for the root AccessibilityNodeInfo"

2026-11-30 18:25 的现象：`DouyinApp.homeVisible()` 里的 `findElements` 抛
`unknown error ... Timed out after 15505ms waiting for the root AccessibilityNodeInfo in the active window`，
任务最后只报一句"采集未完成"。当时用 adb 看：

- `dumpsys window windows | grep "Splash Screen"` 只剩一个
  `Splash Screen com.ss.android.ugc.aweme`（系统启动窗口），`mCurrentFocus=null`；
- `ps -A -o PID,ELAPSED,NAME | grep aweme` 显示抖音进程已经活了 3 小时 ——
  上一次崩溃后进程卡在闪屏，始终没有绘制首帧，无障碍树里一个节点都没有。

这类状态下 `findElements` 的行为是抛 500 而不是返回空列表，所以：

- `DouyinApp.Probe` 把该 `WebDriverException` 降级成"首页不可见"。否则异常直接跳到
  `openHome` 的兜底 catch，后面的退层、`am start`、冷启动一次都执行不到，卡死的进程会一直留着；
- 判定失败时先 `am force-stop` 再抛 `DouyinNotReadyException`，异常消息里写明设备号和症状；
- `DouyinVideoService` 单独 catch 该异常，只记一次失败、不抵消重试次数。

崩溃并没有因此消失：`adb logcat -b crash` 里 `vod_st_man` 仍在 `libhoudini.so` 内 SIGSEGV
（`fault addr 0x662b0`，rax=0 的偏移访问），且只在播放视频时出现 —— 停在个人主页/图文页
观察 40 秒未再崩，首页推荐流一开始播视频，20–60 秒内必崩。长期运行仍需绕开 ARM 转译层
（真机，或换一个 ARM 兼容更好的模拟器/抖音版本）。

### 命令

```powershell
./run-ldplayer.ps1                  # 启动/复用实例 + 校验 ADB + Appium
./run-ldplayer.ps1 -StartBackend    # 单设备模式启动后端
./run-ldplayer.ps1 -Build -StartBackend
```

脚本兼容 PowerShell 5.1（本机未安装 pwsh 时后端同样回退到 `powershell.exe`）。

### 遗留

- 抖音 39.3.0 与项目里部分 40.x 资源 id/文案假定不同，账号主页与搜索结果的定位需实测微调；
- 采集时长、录屏与整夜稳定性尚未在雷电上验收，本轮只验证了连接、Appium 会话与首页层级。

## 2026-11-26 MuMu Android 12 接入

当前实例为 MuMu 12 4.1.33.3741，Android 12，设备端点为 `127.0.0.1:16384`。
使用独立 ADB 服务端口 5071、Appium 1.22.3 端口 4726，SDK 为
`D:\D3SereinLab\sdk-win`。后端与 Appium 需使用同一 SDK 和 ADB 端口。

抖音 40.9.0 常规版最初在 `lynx-card-servi` 线程发生原生崩溃，
栈中出现 `libwebviewchromium_plat_support.so`。MuMu 渲染模式已从 dx 切到 vk，
随后界面提示已针对抖音修复，按提示重启后，常规版已能打开首页。
项目现有 `AndroidCollector` 真实连接、读取页面 XML、关闭会话均通过。
账号登录、采集和长时间运行仍待验证。

对照测试的官网 32.2.6 移动版包名为 `com.ss.android.ugc.aweme.mobile`，
使用 armeabi-v7a 可启动，但验证码和密码登录均显示“该应用无权限”。
当前后端已切回常规包名 `com.ss.android.ugc.aweme`，调度关闭。
APK 签名均已核对 ByteDance 证书 SHA-256
`5182ae3b1b85337bb182cf24882449f84447ded18e296a747a9f6a0a2622512e`。

MuMu Android HTTP 代理使用 `10.0.2.2:18869`，本机代理通过 WLAN 发出请求。
该设置覆盖遵循 Android HTTP 代理的连接。MuMu 原生 TCP/UDP 全量分流尚未验收。
当前前端端口 5555、后端 8099，后端使用
`target/local-e2e-build/phone.jar`。采集连接记录为
`target/local-e2e/mumu-standard-probe.log`，后端日志为
`target/local-e2e/backend-mumu-standard.log`。

## 2026-11-23 地址任务及模拟器连接

已通过真实业务服务创建任务 `959`：任务名“地址搜索：台湾圆山大饭店”，
关键词“台湾圆山大饭店”，设备 `127.0.0.1:5555`（蓝叠 Pie64，设备登记 ID 7）。
任务选项为“地址,视频,基本信息,单用户前六条视频”，旧任务 927 未修改。
任务 959 的首次真实执行因模拟器退出而中断，目前为异常待重试（`status=3`、`run_num=1`），
尚未完成搜索或确认新增采集结果。Player.log 记录 08:49:32 正常退出，不能据此认定为原生崩溃。
重新打开蓝叠后仍停在初始化阶段，ADB 5555 未监听，窗口截图超时；未修改应用数据或登录信息。

本次代码调整：新增任务按目标、设备、任务选项及所属任务查询，保留任务名称、地址、备注；
运行中的任务不重复排队，明确重试时重置重试计数。ADB 支持对未在线的本机 TCP 模拟器尝试重连，
重连后仍须核实 `device` 状态。`run-local.ps1` 可显式指定 ADB、Appium、设备及 JAR，启动前检查连接。
后端和 Appium 必须使用同一 ADB 可执行文件及服务端口；本机现有 Appium 4725 使用 D3 SDK 的 ADB，
连接蓝叠时其服务端口为 5037，不能照搬 D3 模拟器的私有端口 5068。

隔离构建已通过 90 项 JUnit 测试，产物为 `target/emulator-task-build/phone.jar`，
未覆盖正在运行的 IDEA classes。自动审批拒绝停止并切换现有后端/Appium，返回 `blocked by policy`；
8099 仍是原 IDE 进程，新代码仅在已结束的独立执行进程中验证过创建任务与采集调度。
模拟器恢复且原 8099 服务停止后，可用以下命令启动新包，仅消费蓝叠设备的任务队列：

```powershell
.\run-local.ps1 -Device '127.0.0.1:5555' `
  -JarPath 'target\emulator-task-build\phone.jar' `
  -AdbPath 'F:\D3SereinLab\sdk-win\platform-tools\adb.exe' `
  -AdbServerPort 5037 -AppiumUrl 'http://127.0.0.1:4725/wd/hub'
```

验证日志：`target/setup/emulator-task-build.log`、`target/setup/emulator-address-run.log`；
Appium 日志仍在 `target/setup/d3-appium.out.log`。数据库回查确认任务 959 和对应运行日志已保存。

## 当前环境：D3 Android 11 模板（2026-11-19）

使用桌面 `SHA256SUMS.zip` 中的 D3 `collector-vm-2026.11.11` 一键部署包，
部署目录为 `F:\D3SereinLab`。安装包、22 个兼容库和原版抖音 APK 均按包内清单校验。
固定环境为 Android 11 / API 30 Google APIs x86_64 r16、Emulator 37.2.12 build 16428233、
抖音 40.9.0（400901），4 核 / 6 GiB / 720×1280 / density 320。

- 实例：`collector-new` / `D3_collector-new`，设备号 `emulator-5668`。
- 独立 ADB：`127.0.0.1:5068`，程序使用 `F:\D3SereinLab\sdk-win\platform-tools\adb.exe`。
- D3 专用 Appium 1.22.3：`http://127.0.0.1:4725/wd/hub`。
- 便携 PowerShell 7.6.9：`F:\D3SereinLab\tools\powershell\7.6.9\pwsh.exe`。
- 本项目后端仍使用 JDK 21、原有 MySQL/Redis 和 8099 端口。
- 数据库已登记 D3 设备：`id=6`，名称 `D3_Android11_40.9.0`。
- 旧 BlueStacks 和 API 34 AVD 数据保留；旧设备号 `emulator-5554` 不代表 D3 设备。

PowerShell 7.4+ 中运行：

```powershell
# 启动或复用 D3，检查兼容层，打开独立登录页及 scrcpy，准备专用 Appium。
.\run-d3.ps1

# 启动后端供页面查询；调度、维护任务均关闭，可等待人工登录。
.\run-d3.ps1 -StartBackend

# 登录后进一步验证普通采集模式时使用；需先停止旧后端。持续采集尚未验收。
.\run-d3.ps1 -Collect
```

`-Build` 会先构建项目；`-NoPreview` 可省略 scrcpy 窗口。运行后端的终端需保留。
`run-d3.ps1` 的环境变量仅作用于自身及子进程，不覆盖系统 SDK 或 JDK 配置。
手动/IDE 启动后端时需设置 `ADB_PATH`、`ADB_SERVER_PORT=5068` 和上述 `APPIUM_URL`，
Appium 服务本身也必须使用 `F:\D3SereinLab\sdk-win` SDK，避免不同版本 ADB 替换模板拥有的服务。
`AndroidCollector` 的 ADB 命令、录屏和 Appium 会话使用同一端口；独立服务禁止 Appium 重建 ADB。
配置参数对应 [Appium 官方能力说明](https://appium.github.io/appium.io/docs/en/writing-running-appium/caps/)。

每次 Windows/Android 冷启动后必须通过模板入口恢复兼容层，不能直接以普通 `emulator -avd` 启动。
实例数据及启动回执位于 `F:\D3SereinLab\instances\collector-new`，
部署检查、测试和连接验证记录位于 `target/setup/d3-*`；后端前台输出保留在运行终端。
模板的 `calibration.json` 是 D3 自带 worker 的校准骨架；本项目使用原有 Appium 采集实现，
不启动模板的 Web、数据库或 worker，也不把该骨架设为已验收。
未登录时仅验证连接、界面及滑动，账号采集和地点采集需登录后另行验收。

部署包的本地修正：固定哈希 MSI 实际为 Microsoft JDK 17.0.20+8，
原脚本却校验 17.0.20.1+1，且 MSI 安装目录漏了版本子目录。
本机 `deployment/one-click/Install-D3CollectorVmDependencies.ps1` 已修正这两项，
原脚本保留为 `.original`；MSI 下载哈希及签名校验保持不变。
模板创建工具使用该 JDK 17，项目继续使用已有 JDK 21。
API 30 r16 镜像复用本机已安装内容，源归档 SHA-256 已与模板要求核对；
SDK build-tools 35.0.0 复用本机工具以安装 Appium 辅助 APK。
另外补齐 SDK 根目录下的 Emulator 包及其 37.2.12 登记元数据，供 avdmanager 识别；
实际启动仍使用模板固定的 `emulator-versions/37.2.12` 可执行文件，二进制哈希不变。
ADB 首次切换 root 可能返回 `unable to connect for root: closed`，现将它按预期断连处理，
随后仍必须重新登记这个实例的传输并验证 root 身份；没有跳过身份、端口或库哈希检查。
该修正同时应用于本地持久脚本及一键部署的临时脚本，原 ZIP 保持原有哈希。

### 本机验证结果

- JDK 21 构建成功，85 项 JUnit 测试全部通过。
- 正式启动回执：`RuntimeReady=True`、`AppLaunchVerified=True`。
- 后端 `127.0.0.1:8099` 返回 HTTP 200，Appium `127.0.0.1:4725` 为 1.22.3。
- 使用项目配置实际认证连接 MySQL 执行 `SELECT 1`，Redis 执行 `PING`，均通过。
- 19:35:08–19:39:06 使用项目 `DouyinAddressCrawler.swipeUp()` 连续上滑 30 次，
  31 次页面观察中有 31 个不同作者；本轮完整通过，崩溃日志为空、无 ANR。
- ADB 服务 PID 始终为 `98320`，未被 Appium 替换；会话使用 `adbPort=5068`、
  `suppressKillServer=true` 和 `noReset=true`。
- 已停在手机号登录页，手机号为空；自动化会话已关闭，手机画面与应用状态保留。
- 后端采集调度、维护任务均关闭。旧任务 927 仍绑定旧设备 `emulator-5554`，
  没有迁移或重跑；登录后如需继续该任务，再切换设备绑定并验收采集。

本次结论覆盖约 4 分钟的未登录视频流测试；账号、地点等登录后流程及长期运行尚待验收。
追加留屏时，19:46 出现 `DyImageFastPluginClassLoader` 延迟初始化崩溃，
根因日志为 Librarian 将 ARM64 的 `libinterstellar.so` 按宿主 ART 的 x86_64 指令集查找。
缓存预置试验后又记录到视频输出线程 SIGSEGV，未通过验收，已撤回该试验。
默认入口现直接打开独立登录 Activity，清除后方视频任务；配置代码为 `scripts/Configure-D3Launcher.ps1`。
该模式用于等待人工登录，不把普通视频模式的崩溃标为已修复。
独立登录页的首轮观察发现 llkd 因应用遗留的僵尸 logcat 子进程，在 600 秒后结束抖音。
现通过 Android 11 官方支持的父子组合忽略项处理，仅匹配 `com.ss.android.ugc.aweme&[logcat]`，
保留默认规则、运行中的 llkd 和 SELinux Enforcing。配置代码为 `scripts/Configure-D3Llkd.ps1`，
由桌面和项目入口在已验证的模板启动后应用；不会修改 APK 或兼容库。
20:43:10–21:03:19 的登录页静置观察通过：40 次采样，同一主进程，无新增系统或应用原生崩溃记录。
随后真实打开“帮助”并返回，页面响应正常、手机号为空；活动 Appium 会话已关闭。
观察日志为 `target/setup/d3-llkd-login-idle.log`，最终截图为 `target/setup/d3-login-final-ready.png`。
这不代表普通视频模式、完整采集或整夜稳定性已经通过。
详情见 [本机运行验收记录](d3-runtime-observations-2026-11-19.md)。
桌面入口为 `D3 抖音模拟器.lnk`，可用于之后重新打开实例和手机窗口。
桌面入口和 `.cmd` 均已验证可使用 D3 工具目录内的便携 PowerShell；不依赖 Codex 缓存路径。
系统版 PowerShell 的 UAC 安装已取消，便携版保留原运行时文件及许可，版本检查与部署包校验均通过。
完整测试记录：`target/setup/d3-final-build.log`、`d3-final-swipe-stability.log`、
`d3-service-readiness.log`、`d3-device-registration.log` 和 `d3-login-handoff.png`。
定位辅助应用已改为从本项目内置 `/PlaceMockLocation-debug.apk` 安装，真实安装验证通过。
如需覆盖该 APK，可设置 `MOCK_LOCATION_APK` 为本机文件路径；无需保留旧工程目录。

## 旧环境记录（供回退）

本机 JDK 21 安装在 `C:\Users\test\AppData\Local\PhoneDev\jdk-21.0.13+9`，
Android SDK 安装在 `C:\Android\sdk`。用户级 `JAVA_HOME`、`ANDROID_HOME`、
`ANDROID_SDK_ROOT` 与开发工具 PATH 已配置。项目 SDK、语言级别和 Maven JRE 使用 21。
已经打开的 IDEA 或终端需要重新加载配置，才能读取新的用户环境变量。
系统 PATH 中仍有 Oracle Java 17；本项目启动脚本使用 `JAVA_HOME` 中的 JDK 21。

## 后端

MySQL 和 Redis 复用现有 Docker 容器 `mysql-container`、`redis`，不需要重新初始化数据库。

```powershell
.\run-local.ps1 -Build
```

本地准备阶段关闭采集调度与维护任务，服务端口为 8099。
正式采集时按 README 中的正常启动方式设置调度，避免在等待登录期间自动执行已有任务。

需要只执行模拟器的任务队列时，先停止旧后端，再运行：

```powershell
.\run-local.ps1 -Device emulator-5554
```

该模式设置 `DOUYIN_SCHEDULER_DEVICE_ID=emulator-5554`，任务查询、异常任务恢复均限于该设备，
并跳过全局策略和全局评论维护。仍使用原有 Redis 设备锁、重试上限和采集状态记录。

## Android 与 Appium

模拟器引擎使用稳定版 37.2.13；设备使用 Android 14 / API 34、Google APIs、x86_64 系统镜像。
当前独立测试 AVD 为 `Phone_Douyin_403_API34`，安装抖音 40.3.0；
原 AVD `Phone_Douyin_API34` 保留抖音 41.1.0 和原有登录数据，已停止。
该镜像支持 ARM 应用转译。首次启动需要等待 Android 完成启动。

```powershell
& 'C:\Android\sdk\emulator\emulator.exe' -avd Phone_Douyin_403_API34 -port 5554 -no-snapshot -gpu host
& 'C:\Android\sdk\platform-tools\adb.exe' devices -l
& 'C:\Users\test\AppData\Roaming\npm\appium.cmd' --address 127.0.0.1 --port 4723
```

设备序列号为 `emulator-5554`，Appium 1.22.3 地址为
`http://127.0.0.1:4723/wd/hub`，保持与项目的 Java Client 7.6.0 兼容。
`AndroidCollector` 使用 `noReset=true`、`autoLaunch=false` 和 `dontStopAppOnReset=true`，保留设备登录状态与任务结束时的页面。
视频动画场景设置 `waitForIdleTimeout=0`，页面就绪仍由采集代码的显式定位与检查判断。

可通过以下环境变量覆盖连接配置：

- `ADB_PATH`：ADB 可执行文件路径；默认从 Android SDK 查找。
- `APPIUM_URL`：Appium 服务 URL。
- `DOUYIN_APP_PACKAGE`：默认 `com.ss.android.ugc.aweme`。
- `DOUYIN_APP_ACTIVITY`：默认 `.main.MainActivity`。

抖音 41.1.0 安装包来自[抖音官方下载页](https://www.douyin.com/downloadpage/app)，已验证 ByteDance 签名。
该版本在 Android 14 模拟器上出现无响应，暂未完成地址任务。
40.3.0 安装包来自 [Uptodown 历史版本页](https://douyin.en.uptodown.com/android/download/1209647357)，
已验证版本号 400301、包名及与官方包一致的 ByteDance 签名：
`5182ae3b1b85337bb182cf24882449f84447ded18e296a747a9f6a0a2622512e`。
安装包 SHA-256 为 `bbe30732825297514bb223800a3a05a9fd4e66ad5bead7d78e96b7b43c927bdc`。
Android 11 镜像上曾出现 `libndk_translation.so` / `ubidi_openSized_66` 原生崩溃，
最终改用 Android 14 镜像；旧 AVD `Phone_Douyin_API30` 已停止。
项目 `AndroidCollector` 已在 JDK 21 上完成真实设备连接与关闭会话验证，使用 W3C 协议。
操作者已完成新设备 40.3.0 登录，首页与视频搜索的自动化定位正常。
2026-11-19 地址任务第 5 次尝试在搜索结果加载阶段失败，已补充分类与视频卡片的显式等待，
地址任务从视频分类进入，避免混入图文结果；83 项测试及 JDK 21 打包通过。
随后等价流程验证能点击准确的“台北圆山大饭店”地点标签，
但应用地点面板持续空白，日志中 `TripPoiHeadWidget` / `TripPoiHeadTagsWidget` 反复请求布局。
临时修改显示密度未改善，已恢复默认 440；目前未采集到新的酒店视频。
正在准备 BlueStacks 5 Pie64 兼容性验证，安装器来自[官方网站](https://www.bluestacks.com/download.html)，
已验证 Now.gg, INC 数字签名有效；Windows 受保护界面需操作者手动处理。
本次排查期间已停止后端；重启操作被自动审批拒绝，原因仅为 `blocked by policy`，未重试。

## BlueStacks 兼容性验证进度

BlueStacks 5.22.291.1008 Pie64 已安装并启动，Android 9，系统支持 ARM64 应用。
主程序为 `C:\Program Files\BlueStacks_nxt\HD-Player.exe`，设备仍识别为 `emulator-5554`。
两个 Android 14 AVD 的应用和登录数据均保留，当前已停止。
操作者已在 BlueStacks 的“设置 → 高级”中开启“Android 调试桥（ADB）”并保存。
通过 ADB `install --no-streaming` 安装了签名已校验的抖音 40.3.0（versionCode 400301）和项目辅助应用。
Appium 真实连接、读取首页层级及关闭会话验证通过，未自动启动抖音。
设备已停在显示“抖音”图标的 BlueStacks 桌面，等待操作者完成登录。
后端仍停止，操作者可在登录完成后用 PowerShell 执行：

```powershell
& 'D:\IdeaProjects\newPhone\run-local.ps1' -Device emulator-5554
```

保留该窗口运行。任务 927 仍为失败待重试状态（第 5 次），尚无新酒店视频入库。
官方安装日志位于 `C:\ProgramData\BlueStacks_nxt\Logs`。
本机已存在 `F:\douyin_output\ffmpeg\bin\ffmpeg.exe`，可供项目的视频合并流程使用。
运行日志、构建日志与连接验证记录位于 `target/setup/`。

参考：[Android Emulator 命令行](https://developer.android.com/studio/run/emulator-commandline)、
[Android 官方 ARM 应用支持说明](https://android-developers.googleblog.com/2020/03/run-arm-apps-on-android-emulator.html)、
[Temurin JDK 下载 API](https://adoptium.net/installation/ci-scripts/)。
