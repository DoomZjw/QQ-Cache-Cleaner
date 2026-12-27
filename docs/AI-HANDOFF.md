# AI 接手说明（群清 / QQCache）

给其它 AI 或换机器后的自己：如何拿到代码、构建、改哪里、怎么验证。

## 仓库

- `https://github.com/DoomZjw/QQ-Cache-Cleaner`（GitHub，默认分支 `main`）。
- 本机目录：`<repo-dir>`。
- 不提交：QQ 数据、密钥、`app/*.keystore`、`app/build/`、APK；`.gitignore` 已忽略。

## 架构

- `app/java/com/qqcache/cleaner/`
  - `CacheScanner.java`：root 只读复制/解密 QQ 数据库（多账号按 `nt_msg.db` / `-wal` mtime 选活跃账号，支持指定 `uin` 切换；扫描结束 `finally` 立即清理明文临时库）；扫描 `chatraw/chatimg/chatthumb/shortvideo`（兼容 `/data/media/0` 与 `/sdcard` 回退）；预览使用并发信号量（上限 4）+ 内存 LRU 缓存（上限 18 MB，不落盘）；删除后原地 `pruneIndex` 更新索引并修复预览指针。
  - `QqParser.java` / `ProtoReader.java` / `SqlCipherDecrypt.java` / `CacheName.java`：同步群藏 v1.2.2 的多层嵌套 `40900` 转发递归、旧版转发 `m_resid`/唯一摘要解析、收藏表情 `ct=11` MD5 与多表（群聊/私聊/临时会话/讨论组/我的电脑 dataline）解析。
  - `LocalServer.java`：本地 HTTP + token cookie；`/api/status`、`/api/index`、`/api/scan`（支持 `{"uin":"..."}`）、`/api/delete`（返回更新后的 `index`）、`/api/preview`（支持 `&full=1` 清晰图 + 私有缓存头）、`/api/video`（按需流式读取 MP4）。
  - `MainActivity.java`：WebView、本地服务、深色模式 `SharedPreferences` 持久化（冷启动无白屏）、状态栏着色桥、返回键钩子；隐藏测试根仅接受 `/data/local/tmp/qqcache-test...`。
- `app/assets/web/`：无框架前端（`index.html`、`style.css`、`app.js`）。清新青绿 Material You 色系，支持首页快捷专清（大文件/全部视频/高清原图/90 天前旧缓存）、排序、批量管理聊天、宫格/列表双视图、画质筛选、确认弹窗「跳过共享文件」与支持滑动/双指缩放/双击放大/视频按需播放的全屏灯箱。

## 构建 / 发布（本机）

```bash
cd <repo-dir>
ANDROID_SDK=/opt/android-sdk bash app/build.sh
# 产物 app/build/qqcache.apk（签名 keystore 在 app/qqcache.keystore，不入库）
cp app/build/qqcache.apk <output-dir>/群清.apk
cp app/build/qqcache.apk <output-dir>/qqcache.apk
```

- GitHub Release 命名规范（与群藏对齐）：
  - Tag：`vX.Y.Z`
  - Title：`群清 vX.Y.Z`
  - APK 附件名：`QQCache-vX.Y.Z.apk`
  - 更新日志使用 `## 更新内容` + 条目列表 + 签名覆盖安装提示。

## 交互/实现约定

- 返回键通过 `window.qqcacheBack()`：预览 → 对话框 → 详情 → 首页批量模式 → 退出。
- 删除成功后优先使用响应里的 `index` 原地刷新（保留当前视图与展开状态），不再每次强制全库重扫；右上角刷新随时可触发全量重扫。
- 测试删除不要碰真实 QQ 缓存：可使用隐藏测试根 `am start -n com.qqcache.cleaner/.MainActivity --es cacheRoot /data/local/tmp/qqcache-test`。
