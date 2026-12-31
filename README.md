# Phone

这是一个收敛后的单体 Spring Boot 服务，保留原项目的抖音 Android/Appium 采集链路、账号/视频/评论/设备业务，以及必要的用户登录与用户管理能力。

## 技术栈

- JDK 21 + Spring Boot 2.7.18
- Maven 单模块构建
- MySQL + MyBatis + PageHelper
- Redis：登录会话、采集设备分布式锁、缓存
- Appium Java Client 7.6.0 + Selenium 3.141.59：保持原采集代码的 `MobileElement`、`TouchAction` 兼容性

## 运行配置

数据库、Redis、Token 密钥和采集输出目录均使用环境变量，不再依赖原工程中硬编码的密码或本机路径：

```text
MYSQL_URL=jdbc:mysql://localhost:3306/phone?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai
MYSQL_USERNAME=phone
MYSQL_PASSWORD=your-password
REDIS_HOST=localhost
REDIS_PORT=6379
REDIS_PASSWORD=
TOKEN_SECRET=replace-with-a-long-random-secret
DOUYIN_OUTPUT=D:/douyin_output
```

初始化数据库：执行 `src/main/resources/db/phone.sql`。该文件沿用原项目已有表结构；新增或启用对应 Mapper 前，应同步补齐 `module` 采集链路所需的业务表结构。

## 数据导出

登录后可按人员或采集地址下载完整 ZIP，无需新增表或重新采集。接口使用表单参数或查询参数：

| 接口 | 必填参数 | 导出范围 |
| --- | --- | --- |
| `POST /module/export/person` | `douyinId` | 指定人员的全部已采集资料 |
| `POST /module/export/address` | `address` | 精确匹配该采集地址的全部视频、评论和关联人员资料 |

导出包含原始视频文件、视频元数据、截图、评论原文件和数据库评论、个人信息（含历史快照）、IP 归属历史、AI 画像正文及生成状态、关注/粉丝原记录和已确认的互相关注关系。地址导出不会按发布者合并视频；关联人员包括发布者和已入库的地址评论人员，且会带出这些人员的完整已采集资料，不递归扩展其好友。

ZIP 内 `persons/` 按人员分目录，`address/` 保存地址记录，`files/` 保存原始附件。`manifest.json` 提供人员目录、原始文件路径到 ZIP 路径的映射及附件状态。JSON 和文本均为 UTF-8；AI 正文另提供 Markdown。AI 尚未生成时保存 `null`，生成中或失败时保留原状态，不触发模型调用。

附件仅从 `phone.profile`（`DOUYIN_OUTPUT`）读取，兼容 `/profile/` 路径、相对路径和输出目录内的绝对路径。缺失文件、尚无录屏、远程链接和输出目录外的路径会在清单中标明，不影响其他资料导出。导出先在临时磁盘完成打包，再传输下载，结束后清理临时 ZIP；视频不整体加载到内存。

前端调用时沿用登录的 `Authorization` 请求头，并将响应按 Blob 下载。成功响应为 `application/zip`，文件名从 `Content-Disposition` 读取；参数为空或没有已采集数据时沿用项目 JSON 错误格式，`code` 分别为 `400` 或 `404`，此时不要保存为 ZIP。

```powershell
curl.exe -X POST "http://localhost:8099/module/export/person" -H "Authorization: Bearer <token>" --data-urlencode "douyinId=目标抖音号" -o person.zip
curl.exe -X POST "http://localhost:8099/module/export/address" -H "Authorization: Bearer <token>" --data-urlencode "address=采集地址" -o address.zip
```

离线导出验证（真实 Mapper + H2 + 临时附件，解压核对文件和记录，并验证下载接口）：

```powershell
mvn -B -ntp "-Dphone.build.directory=target/export-verification" "-Dtest=DataExportTest" test
```

## 构建与启动

将 `JAVA_HOME` 指向 JDK 21，并将其 `bin` 目录加入 `PATH`。IntelliJ IDEA 的项目 SDK、语言级别和 Maven Runner JRE 均使用 JDK 21。

```bash
java -version
mvn -v
mvn clean package
java -jar target/phone.jar --server.port=8099 --phone.maintenance-enabled=false
```

也可在 Windows 运行 `ry.bat`，在 Linux/macOS 运行 `sh ry.sh`。两者读取 `JAVA_HOME`，支持附加 Spring Boot 参数，并以前台方式运行。按 `Ctrl+C` 停止服务。

统计、执行列表、登录和其他业务接口由同一个 Spring Boot 服务提供，统一使用8099，不需要常驻8100服务。前端开发代理仅配置 `API_TARGET=http://127.0.0.1:8099`。

当前配置的抖音定时任务默认开启；仅做隔离验证时显式关闭，避免重复调度：

```text
DOUYIN_SCHEDULER_ENABLED=false
```

正常主服务应保留业务需要的调度配置；启动维护程序默认关闭，不能为重启服务随意启用。采集实现集中在 `com.phone.adb` 与 `com.phone.module.service`，原有接口路径和 Mapper 命名保持不变。Windows上不要覆盖正在运行的jar或IDE使用的classes，先独立构建、测试，再停止旧实例并切换，避免文件锁和版本混用。

## 模拟器执行（默认采集目标）

采集任务只绑定雷电模拟器 9（LDPlayer）实例，不再使用 ADB 连接真机，也不再依赖 D3 模板与兼容层。

- 实例：`ldconsole` 实例序号 0，设备号 `emulator-5554`（雷电 ADB 本地端口 5555）。
- ADB 服务端口：`5037`，程序使用 `D:\D3SereinLab\sdk-win\platform-tools\adb.exe`（可用 `ADB_PATH` 覆盖）。
- Appium 1.22.3：`http://127.0.0.1:4725/wd/hub`，与后端共用同一 ADB 端口。
- 安装目录默认 `C:\leidian\LDPlayer9`，可用 `LDPLAYER_HOME` 覆盖；实例序号用 `LDPLAYER_INSTANCE_INDEX`。

**5555 端口冲突**：雷电的 ADB 本地端口就是 5555（实例 0），前端开发服务已从 5555 改到 5566。
若 5555 被其他进程占用，雷电 ADB 会一直处于 offline，采集全部失败——这是排查的第一顺位。

### 一键启动（推荐）

```powershell
./start-crawl.ps1 -Watch        # 环境 + 后端 + 守护进程
./start-crawl.ps1 -Build -Watch # 先构建再启动
./start-crawl.ps1 -Stop         # 停后端与 Appium，保留模拟器
```

脚本顺序执行并能重复运行：定位 JDK21/SDK/雷电/Appium → 检查 5555 占用 → 拉起实例 →
等 ADB 与 `sys.boot_completed` → **压制雷电应用商店悬浮广告** → 启动 Appium（带 `ANDROID_HOME`，
经 `scripts/appium-keepalive.js` 保活）→ 构建（可选）→ 后台启动后端（日志写 `logs/`）→
启动 `scripts/watchdog.ps1`。每步失败都直接给修复提示。

**必须压制雷电广告**：雷电 9 自带的 `com.android.flysilkworm`（应用商店）会申请悬浮窗权限，
在抖音之上弹整屏推荐广告。它抢走 `mCurrentFocus`，导致 Appium 读到的 UI 树里没有「首页」，
采集就会一直报「首页未就绪 / 未识别到目标抖音号」。`start-crawl.ps1` 与守护进程都会
`pm disable-user` + 回收 `SYSTEM_ALERT_WINDOW`，重启模拟器后会自动补做。

排查日志：`python scripts/tail-log.py`（后端同时写 GBK 和 UTF-8，直接打开必然一半乱码）。

### 稳定性现状（2026-12-01）

- 广告压制后链路可正常采集：搜索 → 主页 → 作品数解析 → 分段录屏（30 秒/段）→ 评论入库。
- **抖音冷启动是崩溃高发点**：`am force-stop` 后重新拉起，常在三五秒内于 `libhoudini.so` 崩
  （`vod_st_man`/`#tp-serial-*`）。复用已在运行的抖音进程则稳定，因此不要频繁强制停止抖音。
- **Appium 1.22.3 会因一次 adb 清理超时把整个进程打掉**：会话清理阶段执行
  `adb shell settings delete ...` 超时 → 抛 `uncaughtException` → node 直接退出 →
  后端所有任务瞬间 `Connection refused`。因此：
  1. Appium 一律通过 `scripts/appium-keepalive.js` 启动（它接管了未捕获异常），
     不要再直接 `node build/lib/main.js`；
  2. 后端建会话前走 `awaitAppiumReady`，默认最多等 45 秒（`APPIUM_READY_WAIT_SECONDS`），
     守护进程把 Appium 拉回来这段空窗期不会白丢任务；
  3. 守护进程重启 Appium 前会先 `force-stop` 设备端 `io.appium.uiautomator2.server`，
     清掉卡死的 instrumentation（症状是查找命令 240 秒超时）。
- 兜底：`DeviceHealthGuard` 连续 3 次设备级失败后暂停派发 15 分钟（任务不消耗重试次数）；
  搜索页 ANR 时点「等待」并快速结束本轮。

### 采集条数与评论完整性（2026-12-02 修正）

**「前六条」是账号级累计上限，不再是"本轮最多循环 6 次"。**

原先每轮都从主页第一格点进去，命中哪条取决于当时的置顶/排序，`video_index` 又只记"本轮第几个"，
于是同一个账号越采越多（库里有账号攒到 20 条、9 条，且 8 条都记成 `video_index=1`）。
现在的行为：

- 派发前先查 `count(distinct uid)`，已入库 ≥ 6 就不再新增作品；
- 名额已满但评论没采完时进入「补采模式」：只回到已入库的那几条补评论，遇到新作品直接跳过，
  并保留它们原来的 `video_index`（否则核验按 1~6 过滤会把它们漏掉，任务永远停在"已核验 1"）；
- 新作品的 `video_index` 从"账号已入库条数"往后接，不再每次从 1 开始。

**一轮可以连续下滑采多条作品。**

原先只要单条视频的评论被切断（`deferred`）或队列里还有待执行任务，就 `return CrawlBatch`，
表现为"抓到一条作品就结束"。现在结束一轮的条件只有三个：

| 条件 | 默认值 | 开关 |
|---|---|---|
| 本轮条数到顶 | 10 条 | `DOUYIN_BATCH_MAX_VIDEOS` |
| 本轮时长到顶 | 30 分钟 | `DOUYIN_BATCH_MINUTES` |
| 排队任务等待过久 | 已采 3 条或跑 10 分钟才让出 | 固定规则 |

单条视频的评论没采完不再中止整轮——断点已落盘，下一轮会从断点位置续采。

**评论采集（这是"几百上千条只抓到十几条"的根因）。**

1. **评论者主页资料保留在采集流程里，但按人去重 + 单轮限额**（2026-12-03 修正）。
   原来每抓一条评论都要「点头像 → 等主页 → 解析 → 返回」，实测单条 3~6 秒，
   2000 条评论要跑几个小时，而且来回跳转会把评论列表位置冲掉，于是被整体关掉过一次——
   代价是 `comment` 表的 `touxiang/user_uid/fans_count/signature` 全部为空，
   评论只剩正文。现在恢复采集，并加两道闸门：

   - **同一昵称只跳一次，资料复用**：同一个人在评论区常出现多次，按昵称去重后跳转次数从
     "评论条数"降到"不同评论者个数"（实测约 3:1）。第二次及以后出现时用第一次抓到的资料回填，
     不会因为"已经跳过"而把那条评论的人员字段留空；断点续采也会用已入库评论重建这份缓存。
   - **单轮最多 300 人**：超了本轮剩余评论只采正文，人员信息留到下一轮续采补
     （`profiled` 昵称列表随断点落盘，续采不会重复跳同一批人）。

   昵称读不到的评论直接跳过主页跳转——进错人的主页比留空更糟。
2. **断点续采会先快速滚回上次位置**（按"已采条数 ÷ 4"估算屏数，再用最后一条主评论正文做锚点校验），
   不再每轮都从评论区顶部重扫一遍把预算耗光。
3. **滚动停滞不再等同于"已到底"**。原来连续 3 屏没新增就标记 `complete=true`，
   断点被永久固化成十几条；现在只有"已接近角标数量"（≥90%）才算到底，
   否则记为停滞并在下一轮续采，连续 3 轮停滞才接受现状。
4. 滑动改为面板内的慢拖 + 更长距离（0.88h → 0.38h），瞬时 `moveTo` 常被当成 fling、只滚一行。

相关开关（环境变量，或 JVM 参数 `-D<同名>`；启动脚本里 export 即可生效）：

| 变量 | 默认 | 说明 |
|---|---|---|
| `DOUYIN_COMMENT_PROFILE_ENABLED` | `true` | 是否进评论者主页补资料（昵称/头像/抖音号/粉丝数等） |
| `DOUYIN_COMMENT_PROFILE_LIMIT` | `300` | 单视频单轮最多进多少个不同评论者的主页 |
| `DOUYIN_COMMENT_LIMIT` | `3000` | 单视频评论采集上限 |
| `DOUYIN_COMMENT_SESSION_MINUTES` | `10` | 单视频单轮评论时间预算，到点存断点让出 |
| `DOUYIN_COMMENT_STALL_LIMIT` | `8` | 连续多少屏没新增算停滞 |
| `DOUYIN_COMMENT_STALL_ROUNDS` | `3` | 连续多少轮停滞后接受现状 |
| `DOUYIN_FIRST_SIX_LIMIT` | `6` | 「前六条」的账号累计上限 |


旧的手工脚本 `run-ldplayer.ps1`、`scripts/start-appium-4725.bat`、`scripts/start-backend-ldplayer.bat`
仍然可用，但不再包含广告压制与守护逻辑。


一键准备环境（PowerShell 5.1 / 7 均可）：

```powershell
./run-ldplayer.ps1                  # 启动/复用雷电实例，校验 ADB 与 Appium
./run-ldplayer.ps1 -StartBackend    # 再以单设备模式启动后端（只跑该设备队列）
./run-ldplayer.ps1 -Build -StartBackend
```

脚本会设置 `ADB_PATH`、`ADB_SERVER_PORT=5037`、`APPIUM_URL`、`EMULATOR_SERIAL`，
后端接口与 Appium 因此使用同一个 ADB 服务。手动/IDE 启动后端时，`AndroidCollector` 会按
`ADB_PATH` → `ANDROID_HOME`/`ANDROID_SDK_ROOT` → 常见 SDK 目录（`C:\Android\sdk`、
`D:\D3SereinLab\sdk-win`、`%LOCALAPPDATA%\Android\Sdk`）→ `LDPLAYER_HOME`/雷电默认安装目录 →
`PATH` 的顺序自动定位 `adb.exe`；全部落空时抛出明确提示，不再出现
`Cannot run program "adb": CreateProcess error=2`。不过 ADB 服务端口（默认 5037）与
`APPIUM_URL` 仍需与模拟器/Appium 一致，直接跑主类时建议先执行 `./run-ldplayer.ps1`。

接口：

- `GET /module/emulator/status?deviceCode=`：ldconsole 实例状态 + ADB `get-state` + 抖音安装检查。
- `POST /module/emulator/start`：拉起/复用实例并等待 ADB 就绪（幂等）。
- `GET /module/emulator/mirror?deviceCode=`：返回把雷电窗口置前的命令（雷电自带画面即预览）。

### 搜索节流（防搜索风控）

抖音对连续搜索有风控：短时间反复搜索会提示"操作频繁/请稍后再试"，继续点击会升级为滑块验证。
项目内所有搜索入口（账号、地址、综合视频）统一经过 `SearchGuard`：

- 两次搜索之间随机间隔 25–45 秒；一小时最多 15 次；**一天最多 80 次**；
- 命中风控文案后进入 15 分钟冷却，期间调度器不再下发任务，任务退回待执行且不消耗重试次数；
- 综合视频任务不再"统计后返回再搜一次"，改为原地滚回列表顶部，一个任务只搜索一次。

可通过环境变量调整：`DOUYIN_SEARCH_MIN_INTERVAL`、`DOUYIN_SEARCH_JITTER`、
`DOUYIN_SEARCH_MAX_PER_HOUR`、`DOUYIN_SEARCH_MAX_PER_DAY`、`DOUYIN_SEARCH_BLOCK_COOLDOWN`。

#### 搜索配额耗尽（2026-12-02 实测结论）

这台设备当天累计搜索 278 次后，抖音开始拒绝一切搜索请求，但**提示文案一直在变**：

| 表现 | 实际含义 |
| --- | --- |
| 搜索结果页 `网络错误` + `请检查网络连接后重试(-20013)` | 搜索维度被限流，通常是当日配额耗尽的前兆 |
| 搜索结果页 `您今日的搜索次数已达上限(-40001)` | 当日配额确实耗尽 |

排查过程排除了其它可能：抖音 39.3.0（版本很新，不是接口下线）、`api.amemv.com` ping 7.8ms、
首页视频流正常播放、账号登录态正常（个人页能进、有粉丝数）、搜索页首屏热榜和"猜你想看"也能加载。
只有**搜索结果接口**失败，所以判定为搜索维度的日配额限制。切换飞行模式换出口 IP 也无效（仍是同一出口）。

因此节流策略按"两个层次"重写：

1. **单次失败**（`-20013`）→ 仍按临时风控冷却 15 分钟，因为真网络抖动也会长这样；
2. **当日连续第 2 次失败** → 判定配额耗尽，直接锁到**次日 00:00 + 0–10 分钟抖动**，
   调度器改报「今日搜索配额已用尽，距次日配额重置约 X 小时 Y 分」；
3. 命中 `-40001` → 立即锁到次日，不再点"重试"（重试只会多打一次接口，加深风控）。

节流状态（当日计数、是否配额耗尽、锁定的解禁时刻）持久化在 `target/search-guard-state.properties`，
进程重启后会恢复，避免"重启 → 又白撞两次接口 → 白等 15 分钟"的循环。
可用 `DOUYIN_SEARCH_STATE_FILE` 指定其它路径。

> 配额是按抖音自然日重置的，**一旦打满当天就没法再采**。遇到这个提示只能等到次日，
> 或换一个抖音账号登录。日常跑量请用 `DOUYIN_SEARCH_MAX_PER_DAY` 把水位压在安全区间。

配置与验证记录见 [雷电模拟器接入](docs/douyin-emulator.md)。

Windows 上模拟器采集的调整记录见 [模拟器采集接入](docs/douyin-emulator.md)。

## 数据导出

采集工作台新增异步导出模块，支持抖音/TikTok 的账号及地址全量数据、单个 `data.json`、`videos/` 和 `images/`，生成 ZIP 后在页面查看进度并下载。范围、接口、存储与验证说明见 [数据导出模块](docs/data-export.md)。

## 本次剥离

已移除前端、代码生成、系统监控、Swagger、Druid 双数据源、旧的多模块 Maven 壳、无引用的 Flask/IP 地理库工具和启动时强制设备处理逻辑。旧工程完整内容保存在工作区同级的 `phone-legacy-backup-20260920` 目录中，便于回溯。
