# 问题清单（审查基线：c834b33）

给负责修复的 agent：以下问题来自**读代码**，审查时因依赖下载失败没有编译整个服务端，也没有真机测试。
动手前请先复现（最好写一个会失败的测试），复现不了就在 PR 里说明，不要硬改。

通用要求
- 一个编号一个提交或一个小 PR，不顺手做大重构。
- 服务端改动跑 `go vet ./...` 和 `go test ./...`。
- 安卓要兼容 Android 5.1.1（API 22）、armeabi-v7a。
- 保持现有 API 兼容：旧版客户端仍能用。

## P0 数据安全与明确的功能错误

### S1 改名丢失曲库来源前缀
- 位置：`main.go` `handleUpdateSong`、`handleSongsBatch`；`internal/scanner/scanner.go` `BuildFilename`、`BuildFilenameAll`
- 现象：库内 `filename` 形如 `library1/子目录/a.mkv`，改名后只写回 `a.mkv`。下次扫描当成新歌，旧记录被删（丢收藏、历史、点唱次数）或残留成重复。
- 改法：保留原目录部分（正斜杠）；重名检查用完整 `filename`；`os.Rename` 前检查目标文件不存在；拒绝含路径分隔符的歌名、歌手。
- 验收：命名来源及其子目录内的歌，单曲和批量改名后重新扫描，id 不变，收藏和历史还在。
- 另需：考虑库里已经被改坏的记录如何修复。

### S2 挂载点为空时扫描会清掉曲库
- 位置：`scanner.go` `removeMissing`
- 现象：只用 `os.Stat` 判断来源可访问。硬盘没挂上时挂载点是空目录，子目录来源的歌连同收藏、历史被删。
- 改法：某来源扫到 0 个文件，或待删比例超过阈值时跳过清理并告警；子目录读取失败时同样不清理。网盘来源现有的“不可访问即清理”策略也改为不自动删，除非用户确认。
- 验收：清空来源目录后扫描，记录保留且日志有告警；删除个别文件仍能正常清理。

### S3 多个播放端导致跳歌，队列无事务
- 位置：`main.go` `handleQueueNext`、`handleQueueAdd`；调用方 `web/tv/index.html`、`MainActivity.postNext`
- 改法：`/api/queue/next` 接受可选的当前 `queue_id`，与正在播放的不一致就忽略；各客户端带上它。点歌、切歌放进事务或加锁。
- 验收：同一首歌的两个并发 next 只前进一首；空队列并发点歌只有一首 `playing`。

### S4 手动缓存假成功
- 位置：`internal/hls/hls.go` `runFFmpegFor`、`isSongStillQueued`；`main.go` `handlePreload`
- 现象：不在队列里的歌，转码超过约 5 秒会被取消，App 已提示“已缓存”。取消后还会继续尝试下一档编码。
- 改法：区分手动缓存与队列任务，手动任务不因离队取消；取消后立即结束整个任务；界面区分“已开始”和“已完成”。
- 验收：对一首需要重新编码且不在队列的歌手动缓存，最终生成 `.complete`。

### A1 自动隐藏失效，返回键出不了退出框
- 位置：`KtvPicker.java` `hideUISilently`、`handleBackKey`
- 现象：`hideUISilently` 在 `layer` 为 `none` 时直接返回，而调用方正是在 `none` 时调用。
- 验收：主界面 10 秒无操作自动隐藏；按返回键最终能弹出退出确认。

## P1 电视显示与遥控器

目标设备：PPTV（product p34a4p），Android 5.1.1，1920×1080，density 240（1280×720dp）。

### A2 界面太小
- 在 `attachBaseContext` 把 `densityDpi` 设为 `屏幕高度px * 160 / 540`（本机为 320）。
- 设置项“界面大小”：标准 540dp，特大 480dp；可保留更小一档。
- 字号：歌名 18sp 起，辅助文字不低于 14sp。主界面在 `KtvPicker.java`，`activity_main.xml` 的 `controlBar` 已不显示。
- 打开点歌面板时收起顶栏和底栏。
- 验收：本机上无重叠、截断，对话框可用。

### A3 焦点与翻页
- 歌单每行一个焦点：确认键点歌，长按收藏；去掉行内“缓存”按钮。
- 每页 5 首（现 `PAGE_SIZE = 200`），左右键翻页；点歌后焦点保持原位。
- 焦点样式加约 5% 放大，不加模糊、阴影动画。

### A4 按键
- `MainActivity.dispatchKeyEvent`：界面隐藏时确认键唤出点歌面板；支持播放/暂停、下一首、频道键翻页。
- 很多遥控器没有菜单键，设置入口需在屏幕上可达。
- 切歌需二次确认。

### A5 首字母键盘
- 面板内置 A–Z、数字、退格键盘，复用 `initials()`，不依赖电视输入法。

## P2 性能与稳定

- S5 单条 ffmpeg 限时 5 分钟（`runFFmpegTimeout`），弱 CPU 软编长 MV 会超时并反复重来。按时长放宽，或按“长时间无新分片”判断卡死。
- S6 缓存命中不续期：命中时更新 `.complete` 时间；正在播放的缓存不清理。
- S7 转码无优先级：当前歌优先于预转码，默认并发 1～2（现为核数，且每首约 3 个 ffmpeg）。直连流不应长期占用转码槽位。
- S8 启动扫描未加 `scanMu`，可与手动扫描并发。

## P3 部署与安全

- D1 `docker-compose.fnos.yml` 使用 `chuanwen168` 镜像，不是本仓库 CI 推送的 `ghcr.io/pelico/jiayuektv-go`。
- D2 多个 compose 写死默认管理员密码，改为从 `.env` 读取。
- D3 `web/mobile/index.html` 把歌名、歌手、昵称直接拼进 `innerHTML`，需转义（`pad` 页已有 `esc()`）。
- D4 删除仓库里的 `ktv-server-linux-amd64`，改由 CI 发布。
- D5 `android/keystore/debug.p12` 公开且为默认口令。若改用 Secrets 里的私有签名，电视上需卸载重装一次，**先问仓库主人**。
- 仅限局域网使用，不要映射到公网。
