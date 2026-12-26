# qq-cache-cleaner（群清）

- 目的：扫描 QQ 群聊/私聊的本地媒体缓存（不复制进 App），按聊天、月份、大小档分类，支持预览与定向删除。
- 入口：`app/build.sh` 构建；`app/assets/web/` 为界面；后端在 `app/java/com/qqcache/cleaner/`。
- 产出位置：APK 放 `<output-dir>/`；GitHub 仓库 `QQ-Cache-Cleaner`。
- 禁止事项：不删除/改写 QQ 数据库与缓存之外的任何文件；不把 QQ 数据、密钥、签名私钥提交进 git。
