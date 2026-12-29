# TikTok 采集接入与单项验收

## 日常使用

沿用现有“人员信息获取”页面，设备选择 `192.168.0.27:5555`，账号填写 `yua_mikami` 或 `@yua_mikami`，勾选 `视频,基本信息,评论,前六条`。设备决定平台，新增账号保存为原始值 `yua_mikami`。账号、作品、评论关联、地址、任务及运行日志不再添加 `tiktok:` 或 `tiktok:place:` 前缀；旧格式输入仍可识别。其他设备继续使用原抖音分支。

5558 是 `video_tags` 人员任务主键。该行的状态与 `run_log` 中的开始、进度、结束日志分开保存；不能根据手工设置的状态 2 判断实际采集成功。当前验收通过原来的 `DouyinVideoService.asyncCrawlTask` 异步入口派发，再由 TikTok 专用切面选择采集实现。日志中同设备的“抖音”文字自动替换为“TikTok”。

数据继续进入现有 MySQL `phone` 库的 `account`、`video`、`comment` 业务表，设备为该地址对应的设备 ID 7。可在原有账号、作品、评论和运行日志页面按 `yua_mikami` 检索。视频 UID 使用原始作品 ID，评论者 `user_uid` 使用原始账号。平台保留在设备配置及 JSON 的 `platform` 字段中，录屏与图片继续放在 `phone.profile/tiktok/`。

原始值存储回归日志为 `target/tiktok-raw-storage-full-tests.log`：151 项，148 通过、3 项实机条件测试默认跳过；最终任务字段归一化定向测试 3 项通过，日志为 `target/tiktok-raw-storage-final-tests.log`。真实 Mapper/H2 验证了账号、地址作品、评论关联、重复入库和地址空昵称；保留评论正文、URL 和文件路径中的原始文本。新版后端包为 `target/tiktok-release/phone.jar`，构建日志为 `target/tiktok-raw-storage-package.log`。此次验证未启动设备采集或批量修改生产历史数据。

文件分类和命名沿用抖音结构，仅将采集根目录隔离到 `tiktok/`：

```text
douyin_output/
└─ tiktok/
   ├─ images/screenshot_001_<时间>.png
   ├─ touxiang/<UUID>_profile_screen.png
   ├─ video/yua_mikami/video_001_<时间>_part01.mp4
   ├─ videosDir/comments_192_168_0_27_5555_<作品ID>.json
   └─ zhuye/<UUID>_profile_screen.png
```

每条视频结束后保存本次最终评论 JSON，包含实际评论、`complete`、`collection_finished` 和停止原因；即使未采全，它也是已结束的结果文件，后续不会读取它续采。调试证据及验收记录位于 `videosDir/failures`、`videosDir/trace`、`videosDir/runs`。文件路径由 `TikTokPaths` 统一管理；原有抖音目录和文件不移动。

分享链接的发布者与任务目标账号不一致，或未读取到发布者、完整链接时，仍采集当前作品，不跳过、不因此中断或暂停任务。支持从 `/video/`、`/photo/`、`/embed/`、`item_id` 等实际内容读取作品 ID，不再要求链接必须带发布者。

复制链接未更新、短链接解析失败、平台 ID 缺失时，使用 `local-<UUID>` 本地采集编号继续录屏、评论、保存和下一条流程。`video_id_source=local_capture`、`platform_video_id` 为空，不能将本地编号视为真实平台 ID；读到实际 ID 时仍使用原 ID。本地编号只区分本次采集结果，无法据此跨任务确认同一平台作品。`source_author`、`share_url`、`video_id_error` 保留实际读取情况。

普通步骤失败只记录 `collection_errors` 和 `collection_has_errors`，继续当前作品的后续步骤。例如截图失败仍录屏，录屏失败仍采评论，数据库暂时写入失败仍尝试写本地 `videosDir/capture_<编号>.json` 结果并处理下一条。任务状态 `2` 表示本轮流程结束，不等同于所有数据采集完整；结果和日志仍明确保留缺失、失败及未核验完整的状态。只有模拟器/ADB 离线、控制会话不可用等设备级故障或主动取消才中断并置状态 `3`。

评论面板显示 `This creator turned off comments`、`Comments are disabled` 或“该作者已关闭评论”等提示时，直接按评论已关闭结束本次采集，保存当前实际结果（初次打开时为空），标记 `comments_disabled=true`、`comments_end_reason=comments_disabled`、`comments_complete=true` 和 `comment_collection_finished=true`，关闭面板继续下一条，不等待评论加载超时、不触发异常重启。原页面显示的评论计数保留，不以关闭评论推测历史评论总数。

图片作品通过 `/photo/作品ID` 链接或播放页专用 Photo 标识识别。所有 TikTok 作品统一按已获取的时长录屏，无法获取时长时固定录屏 15 秒；不检查是否播放或画面是否变化，不因静止画面重试。Android 因静止画面未继续输出帧而使文件明显短于目标时，用实际录屏的最后一帧补齐，再保存实测时长。元数据为 `recording_policy=tiktok_page_duration` 或 `tiktok_15_second_fallback`，`recording_motion_check=disabled`，并记录原始文件时长及是否补帧。完成后沿用现有评论与下一条作品流程。

旧版 TikTok 平铺文件的整理工具为 `scripts/tiktok/TikTokFileMigration.java`：`--stage` 只复制和校验，不改库；设备任务停止后，`--apply` 备份原记录并在事务中更新同一设备、同一账号的文件路径，确认没有遗漏和缺失文件。随后运行 `scripts/tiktok/Complete-StorageMigration.ps1 -ReportDirectory <迁移报告目录> -CollectorPid <已退出的采集进程ID>`，按校验清单移除旧路径别名，将无引用的旧测试文件移入项目 `target/tiktok-storage-archive/`。两步均不修改抖音文件。恢复任务时不加 `-CleanSample`，已结束视频的评论会直接跳过。

已有查询接口（沿用原登录鉴权）：

- `/module/VideoTags/list?devId=192.168.0.27:5555&douyinId=yua_mikami`
- `/module/account/list?douyinId=yua_mikami`
- `/module/video/list?douyinId=yua_mikami`
- `/module/RunLog/list?devId=192.168.0.27:5555&douyinId=yua_mikami`

也可 POST `/module/tiktok/tasks`，请求体 `{"douyinId":"yua_mikami","tags":"视频,基本信息,评论,前六条"}`；省略设备时默认上述 TikTok 地址。

## 采集口径

- 主页顺序前六条，包含置顶作品。已保存六条后只补采这六条，不新增第七条。分享链接必须确认作品 ID 和发布者，防止串号。
- 录屏复用现有 `AdbVideoRecorder`、`RecordingIntegrity`、FFmpeg。TikTok 先确认作品页；页面已显示总时长时直接采用，否则尝试暂停并按住/拖动底部滑动条读取时长。滑动条的 0–10000 范围值不是毫秒。读到时长就按该秒数录制，不增加缓冲或截断到 900 秒；读不到时长统一录制 15 秒，包括已有滑动条却未显示总时长和时长读取失败。每段最多 30 秒，原分辨率、20 Mbps；不检测播放状态、画面变化，不重试静止录屏。仍校验传输结果和实际 MP4 时长，明显不足时补齐实际录屏的最后一帧。`page_duration_seconds` 是页面总时长，`recording_target_seconds` 是录制目标，`recording_duration_seconds`/`recording_actual_seconds` 是 ffprobe 文件实测值；`recording_capture_mode=timed`，`recording_motion_verified=false`。原抖音录屏逻辑不变。
- 确认作品 ID 时会短暂打开“Send to/复制链接”面板，复制成功后立即点击面板自己的关闭按钮，并确认回到当前视频。不会通过返回键关闭，避免面板自动收起时误退到搜索页。暂停和录屏也会再次检查播放页，未回到视频时明确失败，不录制搜索结果或弹窗。
- 评论按现有抖音每视频最多 2000 条的策略，展开可见回复、翻页、去重。达到 2000 条称为完成既定采集策略，不代表平台全部评论。低于 2000 的联调限额会明确标记为样本未完成。
- 默认访问评论人员主页，读取实际展示的用户名、粉丝/关注/获赞/作品数、签名、头像和主页截图。平台未展示的字段保留未知，不推断年龄、性别、IP。默认不限制会话时间，热门置顶作品的人员资料采集可能持续较久。
- 账号和评论者主页均先切换到自己的“作品/Videos”标签，等待作品区域加载稳定后再截图，至少停留 5 秒（`TIKTOK_PROFILE_SCREENSHOT_WAIT_MS`）；最多等待 20 秒或配置的最短停留时间加 1 秒，持续加载时明确报错，不保存空白截图。转发、喜欢等标签不作为该账号发布作品。
- 数量采用最新规则：0–100 条按实际值；超过 100 条统一按 101 条展示和确定采集目标。100 条仍是实际数量，不归入超过 100 的一类。依次使用 App 完整整数计数、模拟器网络读取目标主页中经用户名校验的 `statsV2.videoCount`/`stats.videoCount`、ADB 作品网格核验。网格累计确认 101 个不同作品位置后立即停止继续统计；不足 101 时核验到末尾保存实际数量。`works_count_capped=true`、`works_count_limit=101` 表示“超过100条，统一记101”，不能解释为真实总共只有101条。网页或 App 提供了完整实际总数时额外保留 `works_count_actual`。
- 网页验证等待页、错误账号或缺失计数不记成 0；`1.2K` 等缩略值不用于完成判断。网格只统计自己的作品标签，按绝对行列位置去重；100 条及以内需两次确认末尾，没有绝对索引时只接受完整单屏且两次无法继续滚动的网格。统计后回到顶部开始采集。未核验到末尾或 101 条阈值时仍保留未知；即使总数未知或旧值更大，实际已保存 101 条有效结果也正常完成。自己的作品标签明确显示“No videos yet”时记录 0 并正常完成，不打开转发作品。
- 数量查询只用于目标账号，评论者资料不会逐个触发网页查询或网格遍历。同一任务缓存计数；`TIKTOK_WORKS_COUNT_TIMEOUT_SECONDS=60` 保持原值，没有为大账号额外延长等待。`TIKTOK_BATCH_MAX_VIDEOS=0` 表示不额外按批次截断，沿用上述实际数量或 101 条的目标；正整数仍可限制单次条数，“前六条”独立生效且最多只采六条。达到目标数量即正常完成；末尾返回目标主页时重新核验，满足目标就完成，不再等待“作品数据加载”超时。
- 按用户最新要求，每条视频的评论只采集一次，尽可能多获取，本次结束后直接进入下一条，不再补采该视频。不读取或写入跨任务续采断点。`comment_collection_finished` 表示本视频本次采集已结束；`comments_complete` 单独记录评论是否采全，两者分开。前六条的有效录屏和单次评论处理都结束后，任务即可完成，不受评论是否全部采完阻塞。
- 采集过程中每 30 秒尝试写入数据库和进度日志供查看，结束时保存本次全部实际评论，包括未取得完整主页资料的评论。列表到底、停滞、评论异常、达到上限或设备内存紧张都会记录真实停止原因并转入下一条。页面字段缺失、链接、截图、录屏、评论或写入错误均保留实际失败原因并继续后续步骤；不会把未读取到的数据伪造为成功结果。模拟器或 ADB 不可用以及主动取消才中断任务。
- 连续访问人员主页会使当前 TikTok 应用缓存增长。每 10 次实际访问及视频切换前检查 Android Dalvik 已分配堆内存，默认达到 300 MB 时结束该视频评论本次采集（不是全量完成）。正常结束后直接滑动到下一条，不重启应用；只有内存达到阈值或评论页面恢复异常时才释放应用缓存并重新定位。只定位下一条作品，不重新打开已结束视频的评论。阈值配置为 `TIKTOK_COMMENT_MAX_HEAP_MB`。评论结束、切换下一条和必要的重启原因立即写入进度日志，不受普通进度的 30 秒限频影响。
- `前六条` 之外的所有作品模式需要实际作品总数才能确认完成。地点、附近、综合视频、关注/粉丝名单尚未适配，提交会明确失败。

## 本机环境与启动

已准备 JDK 21、现代 platform-tools ADB、FFmpeg/ffprobe，用户提供的 `Appium Settings.apk`（`io.appium.settings 3.4.0`）已安装，用于读取作品复制链接。

默认传输为原生 ADB：随 JAR 提供约几 KB 的 DEX 辅助包，使用 shell `app_process` 和 Android UiAutomation 读取界面，无需安装 UIA2 test APK 或运行 Appium 服务。一个任务复用一个页面读取连接，避免每次读取重新启用无障碍造成的卡顿；任务结束关闭连接。源码为 `scripts/tiktok/android/UiDump.java`，重建执行 `scripts/tiktok/Build-UiDump.ps1`。

此前 UIA2 test APK 安装触发蓝叠原生崩溃，旧 UiAutomator1 在播放页也有卡顿/崩溃，因此 Appium 仅保留为可选诊断方式。默认不自动安装该测试 APK。

蓝叠仅运行 TikTok 实例 `Pie64_1`，实际内部 ADB 监听 `127.0.0.1:5565`。现有 Windows 端口代理 `192.168.0.27:5555 -> 127.0.0.1:5555` 通过专用 Node 本地桥连接到 5565；桥脚本为 `scripts/tiktok/adb-loopback-bridge.cjs`。`Start-TikTok.ps1` 检查并按需启动该桥。ADB 服务自身仍使用 5037。

```powershell
./scripts/Start-TikTok.ps1
./scripts/Start-TikTokServer.ps1 -CheckOnly
# 正常调度，仅运行 TikTok 设备
./scripts/Start-TikTokServer.ps1
# 单项验收同一条任务
./scripts/Start-TikTokServer.ps1 -TaskId 5558
# 如需清理旧样本后重测，仅删除该任务账号和该设备的数据，先备份
./scripts/Start-TikTokServer.ps1 -TaskId 5558 -CleanSample
```

清理/验收的数据库前后快照在 `D:/douyin_output/tiktok/videosDir/runs/<运行时间>/`。SQL 联表显式按二进制比较 TikTok UID，兼容现有业务表不同的排序规则，不修改共享数据库结构。

## 主服务器 192.168.0.61

### TikTok 地点任务

设备选择 `192.168.0.27:5555`，任务类型包含“地址”，目标填写 `SENSO-JI`；系统按原始名称 `SENSO-JI` 保存。也可用 `Tokyo|SENSO-JI` 区分任务名称，搜索使用最后一段。地址 JSON 的 `nickname` 固定为 `""`，名称保存在 `address`，与前端地址展示判断一致。沿用原有 `account`、`address_video`、`comment` 表，不新增业务表，不修改抖音采集实现。旧数据不会因部署自动批量改名；以下历史验收记录保留当时的存储格式。

地址入口使用搜索的 **Top** 视频结果：搜索 `SENSO-JI` → 选择 Top → 打开视频 → 核对视频内实际地址标签 → 点击匹配的地址栏 → 再核对详情名称及资料。不会再通过 Places 搜索卡片进入详情。标题、文案或搜索词相同不能代替地址栏核验；地址不符、没有地址标签、跳转到其他地点或详情没有资料时，返回 Top 继续检查其他视频。缩略图没有无障碍节点时，只在已确认查询词及 Top 分类的两列视频区域探测，进入视频后仍核验地址标签。

视频地址栏兼容 `lyg`、`sbh` 等实际控件和 `SENSO-JI · View` 展示形式，并点击其可点击父容器。确认地址详情后保存地址、分类、评分、评价总数及截图，`location_entry_source=top_video_location`、`matched_video_location`、`top_candidates_checked` 记录入口依据；已在正确视频或详情页时可以直接复用。Reviews 保存地点评价，Posts 才是地点作品；Activities 数量、评价数量、Reviews 图片均不作为作品总数。页面没有显示 Posts 总数时保留未知值，只有确认播放列表结束后才记录本轮实际见到的作品数，不再套用人员任务的 101 条上限。

地址评论从 Reviews 区域的 View all（`lfz`）进入全部评价列表，逐条读取并展开正文；不会点击 Activities 的 View all，也不会把地址页的几条预览评价当成全部评价。读取不到、网络错误或页面加载失败时保存实际结果和原因，返回上一层地址页，继续进入 Posts。

视频从 Posts 网格打开，沿用发布者资料、录屏、视频评论和评论者资料流程，每条结束后持续向下进入下一条。进入 Posts 后按该地点播放列表采集，不因某条视频没有地址标签就提前退出；`location_membership_source=location_posts_feed` 与 `video_location_matches` 分别记录来源和标签匹配情况。视频及视频评论关联 `address_video`，Reviews 则保存在地点资料和独立评价 JSON 中。每条视频评论单次采集结束后保存实际结果，不补采已结束的评论。

`TIKTOK_LOCATION_MAX_POSTS` 与 `TIKTOK_LOCATION_REVIEW_LIMIT` 默认均为 `0`，表示持续获取至列表结束，无 101 条或 2000 条默认限制；正值仅用于显式采样。返回地点 Posts 列表、明确结束提示或播放列表循环会记录实际结束原因；连续切换后画面仍未前进时记录 `navigation_stalled`，不把导航停滞、采样结束或未读到的数据伪报为全部完成。

文件仍位于 `douyin_output/tiktok/` 的五个分类目录：地点截图在 `images`，地点评价 JSON 在 `videosDir`，录屏在 `video/<发布者>/`。长录屏按各段独立时间轴解码并统一帧率后合并，避免 Android 原片和补齐片段的时间基准不同导致成片变短；页面时长已知时按该值录制，未知时使用 15 秒，不检查画面是否播放。

部署新的 `target/tiktok-release/phone.jar`，配置示例见 `scripts/tiktok/server-192.168.0.61.env.example`。Windows 使用同一启动脚本，显式指定该服务器自己的 `-AdbPath`、`-JavaHome`、`-Ffmpeg`、`-Ffprobe`、`-OutputRoot` 和 `-Jar`；Linux 可参考 `scripts/tiktok/start-server-linux.sh`。

同一后端可同时运行抖音和 TikTok。两边分别使用 `douyin-collection-*`、`tiktok-collection-*` 执行线程池；TikTok 使用独立的 `tiktok-dispatch` 定时线程，抖音搜索配额冷却、设备熔断和原维护任务不会阻止 TikTok 派发。任务锁仍按完整 ADB 设备地址区分，同一设备一次仅允许一个任务，跨后端实例也保持互斥。线程池满时拒绝提交并释放未交接的设备锁，不在调度线程或 HTTP 请求线程里执行采集。

同时运行时设置 `DOUYIN_SCHEDULER_ENABLED=true`、`TIKTOK_SCHEDULER_ENABLED=true`。`DOUYIN_SCHEDULER_DEVICE_ID` 仅过滤抖音设备，填已有抖音设备地址列表，或留空以处理所有抖音设备；TikTok 使用 `TIKTOK_SERIAL=192.168.0.27:5555`。不要把抖音设备过滤配置只设为 TikTok 地址，否则没有符合过滤条件的抖音任务。`DOUYIN_COLLECTION_THREADS` 默认 50（沿用原核心线程数），`TIKTOK_COLLECTION_THREADS` 默认 1；每台设备仍受各自设备锁约束。TikTok 调度间隔 `TIKTOK_SCHEDULER_INTERVAL_MS` 默认 60000，可独立启停；关闭 TikTok 调度器仍可通过手动入口提交任务。

Windows 可使用 `scripts/Start-TikTokServer.ps1 -WithDouyin`，按原环境传入 JDK、ADB、FFmpeg、输出目录和 JAR 路径；可加 `-DouyinDevices '抖音设备地址1,抖音设备地址2'` 限定抖音设备。此模式保留已有抖音模拟器/Appium 运行配置。Linux 设置 `WITH_DOUYIN=true` 后运行 `scripts/tiktok/start-server-linux.sh`，并保留现有抖音设备配置。默认启动脚本仍用于 TikTok 专用进程；`-TaskId` 单项验收模式关闭两边自动调度，避免测试后继续启动其他任务。

平台并行验证：`target/tiktok-concurrency-full-tests.log` 共 168 项，165 通过、3 项默认实机条件测试跳过。真实线程池与 AOP 入口验证了通用线程池被占用时两平台仍能同时启动、任一方可先结束、手动资料请求使用对应平台线程、线程池满时不回退到调用线程、抖音冷却与熔断不影响 TikTok、双后端设备锁互斥、派发拒绝恢复待执行且不消耗重试次数。最终独立调度时钟和配置开关验证 13 项全部通过，日志为 `target/tiktok-concurrency-scheduler-final-tests.log`；包含原定时工作被阻塞时 TikTok 自有调度时钟仍触发。测试使用模拟采集服务与租约，没有操作真实设备或生产任务。Windows/Linux 启动脚本语法检查通过；`target/tiktok-release/phone.jar` 已重新构建，构建日志为 `target/tiktok-concurrency-package.log`，61 尚未在本轮部署重启。

主服务器上安装 JDK 21、ADB platform-tools、FFmpeg/ffprobe，沿用项目数据库和 Redis 凭据，不把密码写入示例。TikTok 分支连接 `192.168.0.27:5555`，不启动本地模拟器，不需要连接节点电脑的 5037，也不需要远程 Appium；并行运行的抖音分支继续使用其已有设备及 Appium 配置。

192.168.0.61 无需访问 TikTok 外网。分享短链接通过 ADB 发到 0.27 的模拟器，使用模拟器网络解析跳转后返回真实作品链接；服务端不再自行请求 TikTok 短链。每次跳转只接受 TikTok HTTPS 地址，返回后仍确认真实作品 ID，发布者与任务账号不一致时继续采集当前作品。默认 ADB 模式复用页面读取连接；可选 Appium 模式使用不连接 UiAutomation 的独立设备命令，避免抢占 Appium 会话。设备端解析失败时，日志明确标注“确认作品 ID 失败：分享短链接解析异常（模拟器设备网络）”，不再只有裸露的连接超时文字。

在 0.27 上保持 TikTok 蓝叠及桥进程运行；在 0.61 上先执行：

```text
adb connect 192.168.0.27:5555
adb -s 192.168.0.27:5555 get-state
adb -s 192.168.0.27:5555 shell pm path com.zhiliaoapp.musically
```

随后在服务器运行 `-CheckOnly` 再启动服务。录屏会通过 ADB 拉回运行 Java 的服务器，服务器输出目录需与其 `phone.profile` 一致，供现有 `/profile/` 资源接口访问。本机已验证使用 LAN 地址连接与录屏；尚未在主服务器实际部署/验证远程连接。0.27 的防火墙可将该设备端口的访问来源限定为 192.168.0.61；本轮未修改系统防火墙。

## 验证与证据

```powershell
./scripts/Test-TikTok.ps1 -Maven D:/apache-maven-3.8.1/bin/mvn.cmd
$env:JAVA_HOME='C:/Program Files/Java/jdk-21'
& D:/apache-maven-3.8.1/bin/mvn.cmd -B -ntp '-Dphone.build.directory=target/tiktok-release' '-Dmaven.test.skip=true' package
```

可直接运行 `mvn test` 或使用隔离构建目录执行 `mvn -B -ntp "-Dphone.build.directory=target/tiktok-recovery" package`。测试覆盖原抖音路由、平台默认值、原任务派发、主页封面排序、累计六条上限、单次评论采集、真实 MyBatis 存储和同名数据隔离，也覆盖发布者/链接缺失、本地采集编号、截图/录屏/写入失败继续后续流程，以及设备断连仍中断。实机与媒体工具条件不满足的测试会明确跳过。

地址入口的实机验证使用 `LiveTikTokLocationEntryTest`，显式设置 `TIKTOK_LOCATION_LIVE_TEST=true`、`TIKTOK_LOCATION_LIVE_FORCE_SEARCH=true` 后单独执行该测试。测试先取得共享设备租约，设备忙时跳过；结果只写本地 `target/tiktok-location-top-live/<时间>/`，包括 Top 搜索页、实际详情截图、UI XML、入口进度和资料 JSON。普通回归默认不会操作模拟器。

已完成的独立实机验证：

- 精确搜索并读取 `yua_mikami`，获取主页前六条作品 ID。
- 真机录屏 1080×1920、29.94 秒，通过画面变化校验：`target/tiktok-full/recording-helper/1796874467147/`。
- 评论正文加实际人员主页字段联调：`target/tiktok-full/comment-profile/1796874698255/`，1 条样本明确为未完整。
- 15:32 评论、展开回复、主页资料及返回流程的实机测试通过（当时全部 37 项通过）。证据为 `target/tiktok-tests/target/tiktok-full/profile-diagnostic/1796887784132/`。限额 12 的联调样本仍明确为未完整；后续修复了底部时间节点尚不可见时产生重复身份的问题，并增加回归测试。
- 新版持久 ADB 读取层连续三次读取：`target/tiktok-full/stream-probe-*.xml`，首次 1.33 秒，后续约 0.28/0.52 秒。
- 历史同任务内存回收验证：`target/tiktok-full/single-pass-diagnostic/`。后续按用户“不再对同一视频补采”的新规则，已取消同视频重开评论，改为只在切换到下一条视频时处理缓存。未采全的数据仍如实入库，每条结束时保存本次最终 JSON，并如实标记完整性。
- 原生产导入的 6 条基础信息与 13 条评论属于旧样本，已在重测前按授权备份并清理，不能作为当前完整任务结果。

本次验收按用户最新要求停止，不再进入第 4 至 6 条：任务 5558 已按用户要求设为已完成（状态 2），实际保留 3 条有效录屏和 1,360 条评论，其中 1,342 条具有已获取的评论者身份资料。三条评论数分别为 32、311、1,017，均保留真实的未采全标记和停止原因；第三条在用户要求停止时保存结果。这是用户终止的三条样本，不作为六条全部完成的证据。已结束的视频不会再补采评论。

停止及入库回读证据：`target/tiktok-full/user-stop-saved-state.log`、`target/tiktok-full/user-completed-task.log`。测试采集进程退出后不自动重启，供用户开展实际环境测试。之后正常任务仍按提交的条数执行，不受本次人工停止影响。

文件整理已完成：2,521 个已有文件复制并校验，1,346 条业务记录更新文件路径，3 份最终评论 JSON 合计 1,360 条。迁移检查没有遗漏路径或缺失文件；旧路径别名清理后，`tiktok/` 根目录仅保留上述五个分类目录。300 个无引用的旧测试文件已移入项目备份目录。报告在 `target/tiktok-storage-migration/applied-1796900272139/`，最终数据库与录屏校验在 `target/tiktok-full/final-migrated-state.log`，新版发布包为 `target/tiktok-release/phone.jar`。

2026-12-10 的任务 5559 排查确认：`simhoul` 主页记住了“Reposted videos”标签，旧实现打开了原作者为其他账号的转发作品，被发布者校验正确拦截。修复为先切回自己的 Videos 标签、等待作品内容和截图稳定；该账号实际显示“No videos yet”，作品数为 0。已保留原文件路径并更正其作品数、记录无公开作品日志、将任务 5559 设为已完成；没有采集转发作品。设备验证结果为 `target/tiktok-owner-fix/simhoul-fixed/` 和 `task5559-completed.log`；有作品账号的截图验证为 `target/tiktok-owner-fix/yua-fixed/exact-profile.png`，首屏封面已加载。`yua_mikami` 当前应用主页没有显示作品总数，仍如实标记未知，不把首屏九张封面当作总数。最新回归验证共 47 项，46 通过，1 项默认实机条件测试跳过，另完成上述两次设备主页检查。

2026-12-11 任务 5561（`kutarkelly`）在 09:28:28 已保存主页资料，09:28:52 在首条视频保存前报 `Connect timed out`。09:40:41 的完整堆栈进一步确认，错误来自服务端 `TikTokCrawler.resolveLink()` 调用 HTTPS 时的 TLS 握手重置。旧短链解析直接由服务端访问 TikTok，与 61 不能访问外网的部署条件冲突。现已将该请求移至模拟器。通过设置不可用的 Java HTTPS 代理确认采集进程无法访问外网后，设备端仍成功解析作品 `7015889926696750337`；完整的“搜索主页、打开首条作品、确认 ID”流程也通过。另验证非 TikTok 链接被拒绝、解析后页面连接仍可用、独立设备命令结果一致。日志在 `target/tiktok-network-fix/probe-device.log`、`probe-new-flow.log`，测试共 50 项，49 通过，1 项默认实机条件测试跳过；只做身份确认单项检查，没有录屏、采评论或清理生产数据。61 需更新发布包并重启后再重试任务；任务 5561 保留实际失败状态，未手工标成采集完成。

本轮仅新增 TikTok 文件，原有抖音 Java、Mapper、配置逻辑均保持不变；工作区原先的 `application.yml` 修改保留。

2026-12-11 首条结束后的“闪退”排查：旧实现对每一条带评论的视频都执行 `am force-stop`，重启并等待 30 秒后再搜索账号定位下一条，并非模拟器崩溃。当时任务 5561 未停止，第二条作品 `7021445470547479810` 已实际录屏入库。现改为正常直接滑动，只有内存保护或页面异常才重启，并立即记录切换/恢复原因。另修正 `can-scroll-forward=false` 的结束判定：已知评论计数大于实际采集数时，仅凭当前视口不可滚动不能标成评论已采全；仍按一次采集结束，不再补采。

本地暂停/时长调试（61 已由用户停止）：确认总时长位于 `r70`，当前位置位于 `dcw`，需要拖动滑动条才展示。分享面板关闭按钮为当前版本的 `hsg`，改为复制后立即关闭、验证返回视频，防止返回键误退搜索页。一次失败的暂停恢复测试实际只生成 2.603 秒文件，已被时长校验拦截，未作为成功样本保存。最终使用完整一轮录制策略，作品 `7701866903408512276` 的页面时长 9 秒，录制目标 10 秒，实测 9.859089 秒，H2 入库使用相同实测值；随后滑到 `7619567703304457473`，PID 仍为 12968，没有重启。证据为 `target/tiktok-network-fix/recording-validated/` 和 `recording-validated.log`，仅写本地测试库，没有改写 61 的账号、视频、评论或任务状态。新增离线回归共 56 项，55 通过，1 项默认实机条件测试跳过。

2026-12-11 图片作品 15 秒分支验证：隔离回归共 60 项，59 通过，1 项默认实机条件测试跳过。新增测试使用模拟的 ADB 传输和真实 FFmpeg/ffprobe，将两秒静止画面文件补齐并验证为 15.000 秒，确认图片分支不点击暂停、不拖动滑动条、不要求动态画面；另覆盖普通视频与标题 Photo 不误判、分享面板不能绕过播放页检查。日志为 `target/tiktok-network-fix/photo-tests.log`，发布包构建日志为 `photo-package.log`。当时 61 的任务 5561 正在运行且占用设备锁，本轮没有操作模拟器或改写生产数据；图片作品尚未在该设备实测。部署新包并重启后才会使用此分支。

随后按用户要求统一取消 TikTok 播放状态判断：删除录屏前的运动画面对比与点击恢复、录屏后的静止检测和重试；时长读取失败也使用 15 秒，不再抛出总时长未确认异常。读取到时长时直接按该值录制，不加一秒缓冲。回归共 64 项，63 通过，1 项默认实机测试跳过；新增静止画面媒体用例覆盖已知 12 秒、未知时长 15 秒、读取失败 15 秒、图片 15 秒和 32 秒分段合并，均使用真实 FFmpeg/ffprobe 验证结果。ADB 传输为模拟，不操作设备或生产库。日志为 `target/tiktok-network-fix/timed-recording-tests.log`，发布包构建日志为 `timed-recording-package.log`。

作品总数与完成判定修复：全量隔离回归 79 项，78 通过，1 项默认实机测试跳过；最后调整后的数量相关定向回归 27 项全部通过。覆盖网页与完整单屏网格两种来源的五条已完成账号、未知总数采完第五条返回主页正常完成、多页绝对位置重叠去重与顶部恢复、位置缺失/加载中不误报总数、超过十条持续采集和缩略计数不作为准确总数。日志为 `target/tiktok-network-fix/works-count-tests.log`、`works-count-targeted-tests.log`。独立设备网络命令读取 `chencheng948` 主页返回网页验证等待页，证明这一路径必须保留 ADB 网格兜底；没有运行验证页脚本。主页实机探针因 61 的任务 5567 持有设备锁而跳过，日志为 `count-live.log`，未抢占 UI 会话或改写生产数据。发布包与 Android 辅助组件均已重新构建；服务器更新后重跑已有任务即可更新作品总数和完成状态，已结束的评论不再补采。

2026-12-11 用户停止 61 后的设备数量验收：`fonseca.truck` 最初完整遍历两轮均为 85，`yua_mikami` 完整遍历曾因原 60 秒上限返回未知。随后用户明确要求每账号最多 80 条、达到 80 就按 80 计算，因此未延长超时，改为达到 80 个不同作品位置即停止继续统计。按此最终规则，两账号均完成两轮独立网格核验，结果均为 80，来源 `adb_grid_limit`、`works_count_capped=true`；真实 MyBatis/H2 账号入库并回读一致，统计后均回到顶部并已查看截图。证据分别为 `target/tiktok-network-fix/count80-fonseca_truck-20261211-154624/verification.json`、`count80-yua_mikami-20261211-154514/verification.json`，各目录包含原始 UI 树、网格截图、本地测试库和恢复顶部截图。本轮只做数量验证，未改写生产数据或运行生产采集任务。

同轮修复搜索缓存 Users 结果切换到新 Top 布局后，首次用户名点击使用旧坐标导致主页等待超时的问题：点击后若仍在搜索结果页，重新读取分类和精确用户行再定位。80 条规则的隔离回归 84 项，83 通过，1 项默认实机测试跳过；新增搜索恢复及相关原流程的定向验证 3 项全部通过。日志为 `target/tiktok-network-fix/limit80-tests.log`、`limit80-search-tests.log`，发布包构建日志为 `limit80-package.log`。

最终按用户重新定义的数量规则替代此前 80 条规则：100 条及以内保留实际值，超过 100 条统一记为 101。99、100 的网格必须确认真实末尾后才返回准确值；累计确认第 101 个作品位置即停止继续统计。定向边界测试 16 项全部通过；完整隔离回归 89 项，88 通过，1 项默认实机条件测试跳过，日志为 `limit101-targeted-tests.log`、`limit101-tests.log`。最新实机两轮独立核验：`fonseca.truck` 为 85/85，`works_count_capped=false`；`yua_mikami` 为 101/101，`works_count_capped=true`，表示超过 100 条。两账号均通过本地 MyBatis/H2 入库回读验证并恢复网格顶部。证据为 `target/tiktok-network-fix/count101-fonseca_truck-20261211-155311/verification.json`、`count101-yua_mikami-20261211-155156/verification.json`，原始 UI 树和截图位于同目录。未修改生产数据或重启 61 服务。最新发布包已使用此最终规则重新构建，日志为 `limit101-package.log`。

2026-12-11 SENSO-JI 地点单项实测：从 Places 搜索自动进入并核对地点，读取 `Taito, Tokyo, Japan`、`City Sightseeing`、评分 4.4、772 条地点评价；展开保存三条完整评价正文。进入 Posts 后确认作品 `7705355721189199125`、实际发布者 `kazu46284` 和 SENSO-JI 地点标签；页面总时长 72 秒，三段录屏合并后 ffprobe 实测为 72.000 秒、1080×1920。保存三条视频评论及三名评论者资料。使用真实 MyBatis Mapper 和本地 H2 回读核验 `account`、`address_video`、`comment` 关联，未写入生产库、未启动 61 服务。该样本限额为一条 Posts、三条地点评价、三条视频评论，两种评论均如实标记未采全；地点作品总数未从详情页读取到，保留未知，不将 772 当成作品数。

实测报告为 `target/tiktok-network-fix/place-sensoji-verified-20261211-185553/verification.json`，同目录保留原始 UI 树、地点截图、录屏、最终 JSON 和本地测试库。日志为 `place-crawl-verified.log`。此外将首次采集的五段真实长视频重新合并为 145.000 秒，验证不同时间基准的分段不会丢失后半段；相关文件位于 `place-sensoji-20261211-182751/tiktok/video/sigityuliawan1/`。最新隔离回归共 97 项，96 通过，1 项默认实机条件测试跳过（`location-final-tests.log`）；包含候选地点不匹配后返回搜索、真实地址表/评论表入库、不同时间基准片段合并后时长及尾段画面核验。新版 `target/tiktok-release/phone.jar` 已重新构建，日志为 `location-package.log`。
