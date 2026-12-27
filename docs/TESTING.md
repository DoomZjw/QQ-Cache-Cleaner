# 测试与验证记录

环境：Android 16 (SDK 36) / QQ 9.3.5 / SukiSU root；本机 JDK 17 + Android SDK build-tools 36.0.0 + android-29。

## v1.1.0 验证记录

- **构建与静态检查**：
  - `node --check app/assets/web/app.js` 通过。
  - 静态检查校验 `app.js` 引用的全部 64 个 DOM ID 均在 `index.html`/动态模板中存在，CSS 花括号匹配通过（`STATIC_WEB_CHECK_PASS`）。
  - `ANDROID_SDK=/opt/android-sdk bash app/build.sh` 编译打包签名成功，产物 `app/build/qqcache.apk`（~74.7 KB，`versionCode=2`，`versionName=1.1.0`）。
- **JVM 单元测试（`JVM_UNIT_TESTS_PASS`）**：
  - 多账号识别：构造新旧两个账号的 `nt_msg.db` / `nt_msg.db-wal`，验证 `CacheScanner.findAllIdentities` 按最近修改时间自动选中活跃账号，且 `selectIdentity` 支持显式切换。
  - 缓存归属与元数据：构造群聊（含嵌套合并转发内嵌图片与小写 MD5 收藏表情、原图/压缩图/缩略图、视频与封面）、私聊共享图片与未归属文件，验证 7 个缓存均按规则归类，`origName` 元数据保留，列表预览指向 `thumb`、灯箱 `fullPreview` 指向 `img`。
  - 原地删除更新（`CacheScanner.pruneIndex`）：删除 `thumb`、`img` 与未归属文件后，验证 `totalFiles` 准确更新、空分类自动移除，且幸存 `raw` 原图的 `preview` 指针自动修复为自身（无悬空指针）。

## v1.0.0 真机基线验证

- 真机真实扫描（QQ 9.3.5 / Android 16，只读）：共 5269 个缓存 / 1.79 GB，约 0.5–0.7 秒；分类与聊天名称/私聊号正确。
- 隐藏测试根 `/data/local/tmp/qqcache-test`（`--es cacheRoot`）完整删除链路验证通过，`find` 确认仅删除勾选目标。
- 真实 QQ 缓存不做删除测试，删除逻辑仅在测试根与 JVM 单元测试验证。
