# 官方源码同步：2026-12-31

## 同步基线

- 官方：`Mangi-11/Eta` 的 `main`，`4142c5fac549576a144810f4f45bdbf3cefe950a`（v4.0.5）。
- 用户修改：`w2wewwww/Eta`，`965a50c201184345cf1a2c7c9fe1dbf04a99e687`。
- 真实共同基点：`87a9f5c12b261abec1a9dddff6fe85f845bf3640`。
- 原本本地是浅克隆，已补齐历史再做三方合并；没有使用无共同历史的覆盖合并。

## 合并原则与保留内容

保留官方完整历史和最新架构，包括心智资料库及主动调度、新手引导、GUI 响应优化与跨轮视觉上下文缓存、MCP 图片卡片、show_image、Debian Android 构建环境、模型目录更新及 v4.0.5 版本管理。

同时保留用户修改：

- 所有本地工具/MCP/子智能体的可配置单次超时和普通对话完成通知。
- 模型总重试、模糊 400 重试次数/间隔、总运行时限及参数兼容恢复。
- 客户端身份、Chat Completions content 格式与非流式兼容、扩展 GPT 思考等级。
- assistant/reasoning 历史编辑、用户编辑草稿与压缩后上下文一致性。
- ask_user 工具与界面、交互记录持久化、进程重启后的恢复。
- Android 代理策略、通知点击浮窗动画、Flexible Window、OPSynergy 与超级省电自定义 Hook。

HTTP 路径以官方统一 `ProviderHttp` 为基线，迁移旧 `AuthorizedProviderHttp` 的兼容行为后移除旧类。请求恢复与官方跨轮图像缓存同时保留；界面保留官方心智主动建议卡片与 fork 的思考编辑。

普通对话完成通知排除官方心智后台 pulse，避免与其独立主动通知重复。

## 数据库迁移

官方 v38 与 fork v38 使用了同一编号但不同 schema：前者添加心智表，后者添加客户端身份/content 配置，fork v39 又添加 ask_user 恢复字段。

合并版使用 **v40**，以可重复执行的缺列补齐/建表迁移覆盖 v37/v38/v39：保留全部用户行，保留两侧表、字段、索引及清理触发器。移除全局破坏性迁移 fallback，不把缺失迁移静默变成清库。

新增 `EtaMergedSchemaMigrationTest` 验证两侧旧 schema 与升级幂等性；完整旧库迁移测试的注册链已延伸到 v40。

## 验证与 CI

- 资源 XML、冲突标记、差异空白及特性保留检查。
- 本机只运行有界轻量 JVM 核心回归，不在运行 Eta 的手机上做全量 Gradle 构建。
- GitHub 现有 Debug 工作流编译 APK 后运行选定回归：超时、完成通知、数据库迁移、配置默认值、路由序列化、模型 HTTP 与官方模型目录。
- 当前令牌无法修改工作流，因此 `.github/workflows` 保留 fork 原状；版本化 APK 与固定 `app-debug.apk` 别名并存。
