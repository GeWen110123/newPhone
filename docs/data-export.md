# 数据导出模块

前端入口：采集工作台 → 数据导出（`/data-export`）。同时覆盖抖音与 TikTok，支持账号、地址、多行指定目标和该类型全部已采集数据。四项内容可分别勾选：原始视频与评论、个人信息、AI 画像、社交关系。默认包含图片附件。

账号信息、位置信息、运行日志也提供逐条“导出”和勾选“导出所选”。任务主列表按所选任务解析全部执行目标（逐页读取，不局限当前页）；任务明细和运行日志按所选人员/地址导出，可跨页保留选择。各入口复用同一内容组件、创建任务接口及进度/下载页面。

运行日志同时选择人员与地址时，使用 `MIXED` 范围合并为一个 ZIP、一个 JSON。账号部分按所选账号匹配，地址部分只含所选地址作品与评论，不扩展地址发布者其他作品；相交记录去重。

## 数据范围

- 账号：所选账号已有的视频、地址作品、评论、互动记录、资料及历史、IP、画像和关系记录。兼容历史 `tiktok:` / `tiktok:place:` 标识，原始数据库字段不改写。
- 地址：仅匹配所选地址的视频及其评论、互动；附带涉及人员的已有资料、画像、关注和粉丝。不会扩展到这些人员在其他地址或个人主页的视频。
- 关系：读取 `account_follow_user` / `account_fans_user` 中正向和反向已有记录，保留原表数据，并输出有向 `socialEdges` 及互相关注标记。补充一层关联账号已有资料，不递归扩展。没有记录时导出空数组，不把粉丝/关注统计数伪造成已获取的列表。
- 不启动设备、采集任务或 AI 生成；关闭中的关注/粉丝采集入口保持现状。
- 使用流式 SQL 和临时分段文件，不复用页面分页、画像输入限额或采集作品数量上限。一次提取在只读、可重复读事务中执行，随后关闭事务并打包媒体。

## ZIP 与 JSON

```text
账号导出_时间_任务号.zip
├── data.json
├── videos/        # 已有原始视频文件，保持原字节
└── images/        # 已有头像、主页截图、作品截图、图片评论等
```

空目录不单独创建 ZIP 条目。ZIP 内只有一个 JSON 文件；历史评论 JSON / 采集快照原文嵌入 `rawJsonArchives`，不额外生成多个 JSON。

`data.json` 使用 UTF-8，`formatVersion=2`：

| 字段 | 内容 |
| --- | --- |
| `request` | 用户选择的范围、目标、内容与图片选项 |
| `records` | `address_profiles`、`account`、`account_ip`、`video`、`address_video`、`comment`、`account_content`、`address_account_content`、`ai_persona_profile`、`account_follow_user`、`account_fans_user` 原始字段数组 |
| `recordCounts` | 每个实际导出数组的记录数；未选择或无数据的数组为空 |
| `socialEdges` | 有向关系及来源表、互相关注标记 |
| `rootPersonIds` / `relatedPersonIds` | 范围内人员与一层关系人员 |
| `rawJsonArchives` | 旧 JSON 附件的来源、状态及原始文本 |
| `files` | 原始 `source` 到 ZIP 相对 `entry` 的映射、类型、状态、大小及 SHA-256 |
| `unavailableFileCount` / `externalResourceCount` | 不可读取附件和保留外部链接的数量 |

保留原始 `json_string`、`old_string`、`profile_text` 等文本。`platform` 在有设备、原始平台字段或历史前缀依据时标注；无足够依据时为 `unknown`。

媒体按真实路径去重，ZIP 内文件名前加序号，避免不同来源同名覆盖。JSON 原始路径通过 `files` 映射到 `videos/…` 或 `images/…`。仅读取 `phone.profile` 目录内文件，并检查真实路径，阻止越界及符号链接越界。外部 HTTP(S) 链接保留为 `EXTERNAL_URL`，不主动联网补抓。

文件缺失、没有录屏路径、不可读取或不支持的媒体类型，会保留数据并记录具体附件状态，任务显示“已完成 · 部分附件不可用”。复制过程中读取失败或文件长度改变则任务失败，不发布半成品。

## 任务与进度

使用独立 `dataExportExecutor`，一个导出工作线程、64 项等待队列，不占抖音/TikTok 采集线程。任务按当前登录账号隔离。

阶段依次为 `QUEUED` → `COLLECTING` → `PACKING` → `WRITING_JSON` → `FINALIZING`，成功为 `READY` 或 `READY_WITH_WARNINGS`。支持取消和失败后重新导出；重新导出创建新任务，保留旧结果。删除仅移除该导出记录及 ZIP，不删除采集数据或原始媒体。

整理资料和生成 JSON 时显示真实阶段及已整理条数，不预设百分比。打包阶段百分比来自已复制原始媒体字节 / 总媒体字节，最高显示 99%；ZIP 完成关闭并移为正式文件后才达到 100%。仅有 JSON 的任务显示阶段，无虚假媒体进度。页面在有活动任务且可见时每 1.5 秒刷新，隐藏页面暂停轮询。

## 存储与部署

可配置 `phone.export-directory`，默认在采集目录同级，例如：

```yaml
phone:
  profile: D:/douyin_output
  export-directory: D:/douyin_output_exports
```

导出目录必须位于公开 `/profile/**` 资源目录之外。其下每个 UUID 目录包含 `task.json` 和完成后的 `bundle.zip`。状态原子写入，重启保留完成记录；重启时中断的任务记为失败、清理临时文件，不自动重新执行。任务和 ZIP 保留到用户删除，需预留磁盘容量。导出所有历史媒体需在能读取对应原始文件的后端机器运行；其他节点仅有数据库记录时，会如实报告附件缺失。

默认下载经前端统一 API 代理，不为导出另设数据源。前后端需配套更新；无需新增业务数据库表。保留旧同步 `/module/export/person` 和 `/module/export/address` 接口以兼容原调用方。

## 接口

| 方法 | 路径（`/module/export/tasks` 下） | 用途 |
| --- | --- | --- |
| GET | `/` | 当前账号任务列表；`pageNum` / `pageSize` / `status`，返回 `rows` / `total` / `activeCount` |
| POST | `/` | 创建任务，立即返回任务信息 |
| GET | `/{id}` | 查看当前账号任务 |
| POST | `/{id}/cancel` | 请求取消 |
| DELETE | `/{id}` | 删除已结束的任务和 ZIP |
| POST | `/{id}/download-ticket` | 登录并校验所属账号后签发 5 分钟、一次性下载票据 |
| GET | `/{id}/file?ticket=…` | 校验票据后流式下载；无票据不可下载，不暴露任务元数据 |

下载使用浏览器原生文件流，不在前端内存加载整个 ZIP。文件响应带 `no-store`、`nosniff` 和真实文件长度。下载票据不写入任务文件，服务重启后重新点击下载即可。

创建示例：

```json
{
  "type": "ADDRESS",
  "targets": ["SENSO-JI"],
  "all": false,
  "contents": ["VIDEOS", "PERSONAL_INFO", "AI_PERSONA", "SOCIAL_RELATIONS"],
  "includeImages": true
}
```

显式目标最多 1000 个，每行完整匹配一个账号或地址；更多目标可选择全部导出。该限制只约束输入目标数，不限制导出记录数量。

混合范围使用 `type: "MIXED"`、`personTargets` 和 `addressTargets` 两个数组，`all` 必须为 `false`。服务器按这两个数组规范化并生成用于展示的 `targets`，不信任展示列表来决定范围。例如：

```json
{
  "type": "MIXED",
  "personTargets": ["coconaland"],
  "addressTargets": ["台北圆山大饭店"],
  "all": false,
  "contents": ["VIDEOS", "PERSONAL_INFO", "AI_PERSONA", "SOCIAL_RELATIONS"],
  "includeImages": true
}
```

## 验证

`scripts/Test-DataExport.ps1` 使用原生产源码、原依赖及独立测试目录，绕开项目既有无关采集冒烟测试的编译错误。25 项测试覆盖单 JSON ZIP、跨平台/历史标识、超过页面上限的评论、地址精确范围、混合范围及输入校验、一层关系、原始媒体字节与路径、缺失附件、归属校验、下载票据、取消、重启和旧接口兼容。前端验收记录见配套前端 `new/81-数据导出任务模块.md`、`new/82-三个列表的单条与批量导出.md`。
