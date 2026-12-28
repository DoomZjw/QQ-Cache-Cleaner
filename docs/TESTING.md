# 测试与验证记录（群清 / QQCache）

## 验证环境

- Android 13–16（SDK 33–36）/ QQ 9.3.x / root（含 4 GB+ 超大聊天数据库实测）
- 本地构建：JDK 17 + Android SDK `android-29` + `build-tools 36.0.0` + `aapt` + `apksigner`
- 删除逻辑测试统一使用隐藏测试根 `--es cacheRoot /data/local/tmp/qqcache-test`，严禁拿真实 QQ 缓存做破坏性回归

## 版本验证摘要

- **v1.4.2**
  - 补齐 `debugEnabled` 对 `last-diag.txt` 落盘门控、512 KB 日志滚动按 UTF-8 行边界截断、导出诊断 zip 全文 `u_***` UID 脱敏、JVM 堆内存统计与导出并发防重入。
  - 公开仓库全历史隐私审计与镜像克隆复核 0 泄漏。
- **v1.4.1**
  - 4 线程并行 512 KB 分块 `SqlCipherDecrypt`（实测 92+ MB/s）、零分配快速 Protobuf 扫描器（50 万文本行 ~13 ms）、`find -printf` / `xargs -0 stat` 高速清单扫描、3 进程常驻 `RootReader` 预览池与异步后置诊断。
- **v1.4.0**
  - 顶栏统一「设置」入口集成深色模式、调试诊断与「关于群清 / 应用内检查与下载更新」；补齐 QQ 9.3.x 小写 MD5 `CacheName` 缓存归属匹配。
- **v1.3.0 – v1.3.3**
  - SQLite 流式索引（`CacheStore`）替代全量内存 JSON，支持十万级缓存文件；持久化锁定保护（`locked.txt`）与明细页一键「全部锁定 / 取消全锁」（跨群共享同步）；O(1) 增量勾选/锁定 DOM 更新；异步分批 `rm -f` 删除与实时进度弹窗；`VideoProvider` 外部播放器（兼容 H.265/HEVC）；修复 Android `execSQL("PRAGMA...")` 崩溃与坏页容错 `rowid` 扫描；低空间直扫模式兜底。
- **v1.0.0 – v1.2.2**
  - 多账号活跃 DB 识别与切换、群聊/私聊/临时会话/讨论组/我的电脑与嵌套转发归属解析、快捷专清、「仅选已显」逐页联动全选、确认弹窗「跳过共享文件」与原地刷新。

## 常规回归项

- 前端：`node --check app/assets/web/app.js`、CSS 括号平衡检查
- 构建与签名：`ANDROID_SDK=/opt/android-sdk bash app/build.sh`、`apksigner verify`、`aapt dump badging`
- 删除安全测试：隐藏测试根 `/data/local/tmp/qqcache-test` 校验锁定跳过、共享跳过与原地索引修剪
