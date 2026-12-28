# AI / 开发者接手指南（群清 / QQCache）

本文档面向参与审查、二次开发或维护本项目的开发者与 AI 助手，说明架构设计、代码地图、关键约束与验证方式。

## 项目概览

- **包名**：`com.qqcache.cleaner`（`minSdk 26`，`targetSdk 29`，不依赖 Gradle）
- **定位**：面向大体积 Android 手机 QQ 的本地媒体缓存清理工具。以 root 只读方式解析 QQ NT 数据库建立缓存归属索引，通过内置 `127.0.0.1` HTTP 服务 + WebView 提供快捷专清、按聊天/月份/大小/画质预览、持久化锁定保护与批量安全清理。
- **数据边界**：不复制缓存文件进 App，不修改 QQ 聊天记录与数据库；仅在用户主动点击「检查新版本 / 下载更新」时访问 GitHub Releases。

## 构建与运行

需要 JDK 17、Android SDK（`platforms/android-29/android.jar`、`build-tools`、`d8`、`zipalign`、`apksigner`）及系统 `aapt`：

```bash
ANDROID_SDK=/opt/android-sdk bash app/build.sh
# 产物：app/build/qqcache.apk（首次构建自动生成本地 app/qqcache.keystore，已加入 .gitignore）
```

安全隔离测试（严禁拿真实 QQ 缓存测试删除逻辑，使用隐藏测试根）：

```sh
adb install -r app/build/qqcache.apk
adb shell am start -n com.qqcache.cleaner/.MainActivity --es cacheRoot /data/local/tmp/qqcache-test
```

## 代码地图

### Android / Java (`app/java/com/qqcache/cleaner/`)

- `MainActivity.java`：WebView 容器、冷启动深色模式持久化（防白屏闪烁）、系统状态栏着色、`QQCacheBridge` JS 桥（剪贴板、SAF 导出诊断包并发防重入、外部视频播放、应用内更新安装）、返回键委托 `window.qqcacheBack()`、崩溃日志捕获。
- `CacheScanner.java`：
  - 多源 UID 发现（`files/uid` / `gpro` / `beacon` / `mmkv` / `shared_prefs`），按活跃 DB 修改时间选默认账号并支持切换；低空间自动降级为「低空间直扫模式」
  - 零额外密文拷贝流式解密 + 快速磁盘清单扫描（`find -printf` / `xargs -0 stat` 流式写入 SQLite），扫描结束 `finally` 立即删除明文临时库
  - 3 工作进程常驻 root 预览读取池（`RootReader`）+ 内存 LRU 缓存（不落盘）
  - 异步分批删除（`rm -f` 每批 80 项，实时回报进度 `DEL_RUNNING` / `delDone` / `delBytes`），删除后原地 `CacheStore.pruneDeleted` 更新本地索引
- `CacheStore.java`：SQLite 流式索引库（`files` / `chat_files` / `chats` / `meta`）与持久化锁定存储（`locked.txt`）；支持按范围分页查询（`/api/groups`、`/api/items`、`/api/select-ids`）、跨聊天共享文件计数与范围批量锁定（`/api/lock`、`/api/lock-scope`）。
- `SqlCipherDecrypt.java`：纯 Java 4 线程并行 512 KB 分块流式 SQLCipher 解密与 WAL 重放。
- `QqParser.java` / `ProtoReader.java` / `CacheName.java`：零分配快速 Protobuf 扫描器 + `rowid` 分块容错扫描（空操作 `DatabaseErrorHandler` 跳过坏页），解析群聊/私聊/临时会话/讨论组/我的电脑（dataline）/收藏表情及多层嵌套转发，同时映射大小写 MD5 的 `CacheName`（`chatraw` / `chatimg` / `chatthumb`）与 `shortvideo`。
- `LocalServer.java`：本地随机端口 HTTP 服务（cookie token 鉴权）：
  - 扫描与查询：`/api/status`、`/api/index`、`/api/scan`、`/api/groups`、`/api/items`、`/api/select-ids`
  - 预览与视频：`/api/preview`（支持 `&full=1` 清晰图）、`/api/video`（支持 Range 流式播放）
  - 锁定与清理：`/api/lock`、`/api/lock-scope`、`/api/delete`、`/api/delete-status`、`/api/delete-summary`
  - 诊断与更新：`/api/debug`、`/api/client-log`、`/api/app-info`、`/api/check-update`、`/api/download-update`、`/api/update-status`
- `VideoProvider.java`：只读 `ContentProvider`，向系统外部视频播放器（兼容 H.265/HEVC）与系统安装器（更新 APK）授权临时读取权限。
- `DebugReport.java` / `AppUpdater.java`：隐私脱敏诊断报告（环境、空间、JVM 堆内存、目录占用与日志，正则脱敏 `u_***` UID；单日志 512 KB 按行边界滚动截断，关闭开关即停写）、按需 GitHub Releases 更新检查与下载。

### Web UI (`app/assets/web/`)

- `index.html` / `style.css` / `app.js`：无框架单页前端，青绿 Material You 风格 + 深色模式。
- 关键模块：首页总览与快捷专清、聊天批量管理、明细页宫格/列表视图与 O(1) 增量勾选/锁定 DOM 更新、「仅选已显」逐页联动全选、顶部「全部锁定 / 取消全锁」、手势灯箱与视频播放、异步删除进度弹窗、统一「设置 → 调试 / 关于」二级弹窗。

## 关键约束与踩坑记录（修改前必读）

1. **Android SQLite 限制**：
   - `PRAGMA` 必须通过 `rawQuery` 执行并关闭 `Cursor`，不可用 `execSQL`。
   - 打开 `nt_msg.db` 必须使用空操作 `DatabaseErrorHandler`（`db -> {}`），并以 `WHERE rowid > ? ORDER BY rowid LIMIT N` 分页扫描。
   - SQL `IN (...)` 批量操作须按 ≤ 400 项分批（防止超出 Android SQLite 999 变量上限）。
2. **大列表勾选性能**：明细页可能包含数万张缓存，勾选/锁定严禁全量重建 DOM，必须走 O(1) 单格增量更新与 `selectSet`/`selectDelete` 计数维护。
3. **锁定与删除安全**：任何全选、批量管理与删除目标收集（`collectDeleteTargets`）都必须强制过滤已锁定文件；删除脚本仅允许操作已校验根目录前缀下的普通文件/软链。
4. **隐私与日志纪律**：所有 `debug/*.log` 写入与 `last-diag.txt` 落盘均须受 `debugEnabled(ctx)` 门控，导出时统一脱敏 `u_***` UID；严禁提交 keystore、APK 或真实测试数据。

## 修改后验证清单

- `node --check app/assets/web/app.js` 与 CSS 括号配对校验
- `ANDROID_SDK=/opt/android-sdk bash app/build.sh` 编译通过，核对 `apksigner verify` 与 `aapt dump badging`
- 任何删除/锁定路径改动必须先用隐藏测试根 `/data/local/tmp/qqcache-test` 验证
- 提交前检查 `git status` 与 `git diff`，确认无密钥、无真实账号或个人路径泄漏
