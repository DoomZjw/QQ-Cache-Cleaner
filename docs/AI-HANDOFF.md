# AI 接手说明（群清 / QQCache）

给其它 AI 或换机器后的自己：如何拿到代码、构建、改哪里、怎么验证。

## 仓库

- `https://github.com/DoomZjw/QQ-Cache-Cleaner`（GitHub，默认分支 `main`，私有）。
- 给定 GitHub 协作者/token，或公开仓库/镜像；AI 在本机可直接用 `<repo-dir>`。
- 不提交：QQ 数据、密钥、`app/*.keystore`、`app/build/`、APK；`.gitignore` 已忽略。

## 架构

- `app/java/com/qqcache/cleaner/`
  - `CacheScanner.java`：root 只读复制/解密 QQ 数据库（复用 `SqlCipherDecrypt` + 最新 `QqParser` 支持群聊与私聊）；扫描 `chatraw/chatimg/chatthumb/shortvideo`；按聊天/月份/大小生成索引 `files/cache-scan/index.json`；预览和删除（删除前校验路径在索引根目录下）。
  - `QqParser.java` / `ProtoReader.java` / `SqlCipherDecrypt.java` / `CacheName.java`：来自群藏最新实现的解析工具（已改包名）。
  - `LocalServer.java`：本地 HTTP + token cookie；`/api/status`、`/api/index`、`/api/scan`、`/api/delete`、`/api/preview`；静态资源。
  - `MainActivity.java`：WebView、本地服务、深色状态栏桥、返回键钩子；隐藏测试根只接受 `/data/local/tmp/qqcache-test...`。
- `app/assets/web/`：无框架前端。`index.html`、`style.css`、`app.js`（状态、扫描轮询、聊天/分组渲染、全选、预览灯箱、删除确认）。
- 扫描索引不存媒体副本，只存路径/大小/时间/引用关系；预览通过 root `cat` 直接读取缓存（不落盘）。

## 构建 / 安装（本机）

```bash
cd <repo-dir>
ANDROID_SDK=/opt/android-sdk bash app/build.sh
# 产物 app/build/qqcache.apk（签名 keystore 在 app/qqcache.keystore，不入库）
cp app/build/qqcache.apk <output-dir>/群清.apk
```

真机安装需 root 的 Shizuku/ADB shell（安装测试用 `mcp__phone__android_shell`）：

```sh
cp <output-dir>/群清.apk /data/local/tmp/qqcache_new.apk
chmod 644 /data/local/tmp/qqcache_new.apk
pm install -r /data/local/tmp/qqcache_new.apk
am start -n com.qqcache.cleaner/.MainActivity
```

- 测试删除不要碰真实 QQ 缓存：先创建 `/data/local/tmp/qqcache-test/chatpic/...` 与 `shortvideo/...` 假文件（不同 mtime/大小/一张真实 png），用 `am start -n com.qqcache.cleaner/.MainActivity --es cacheRoot /data/local/tmp/qqcache-test` 启动；扫描后这些文件会进入「未归属」，可完整测试预览/选择/删除/重扫。测试完删除该目录。
- 预览/删除需要 App 获得 root 授权（SukiSU 弹窗）；当前测试环境的 `android_shell` 走 Shizuku，若停止需先恢复。
- 分类测试可用临时 JVM 桩（Context/Process/Cursor/SQLiteDatabase + org.json jar），已测 `CacheScanner.parseInventory/buildIndex`。

## 交互/实现约定

- 首页：顶部扫描按钮/刷新、总览卡（总大小、类型条、账号 chip）、聊天类型 chips、搜索框。
- 详情：聊天卡（文件数/占用/共享数）、按月/按大小分段、分组全选 + 三态复选框、每项勾选、缩略图预览、底部已选统计与删除。
- 后端文件 id（`f1...`）只在一次扫描内有效；任何删除/重扫后前端会清空选择并刷新。
- 返回键通过 `window.qqcacheBack()`：预览 → 对话框 → 详情 → 退出。
- 深色模式存 localStorage，通过 `QQCacheBridge.setSystemBars(dark)` 同步状态栏颜色。

## 待改进

- 真机验证结果见 `docs/TESTING.md`（真实只读扫描 + 隐藏测试根完整删除流程已通过）。
- 自动更新/后台扫描未做；未做缓存移动回收站；未适配频道/收藏/QQ空间缓存。
- 视频缓存仅以封面预览，不内嵌播放（避免把大文件读入内存）。
