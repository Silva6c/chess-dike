# 安全政策（SECURITY）

## 支持的版本

**自 v3.2 起（2026-10-31 签名密钥轮换）为本项目的官方安全版本线**：每个
Release 包都由轮换后的全新 4096 位签名密钥构建，并经发布流水线签名指纹门禁
核验（证书不符的构建进不了 Release 页）。

| 版本 | 支持状态 |
|---|---|
| v3.2 及之后 | ✅ 受支持，安全问题按本政策处置 |
| v3.1 及更早 | ❌ 不再受支持（签名密钥曾随公开 git 历史泄露，证书已作废） |

旧签名包（旧证书指纹 `f4dbd2…72dee`）**一律不要信任**——任何人可伪造出同
指纹的恶意包。现行证书指纹与 `apksigner verify --print-certs` 核验命令见
[README](README.md)「官方获取渠道与签名核验」；从 v3.1 及更早升级需先卸载
再安装（仅此一次）。

## 如何报告漏洞

**请使用 GitHub 私密漏洞报告**（仅维护者可见，无需暴露任何联系方式）：

> **[github.com/Silva6c/chess-dike/security/advisories/new](https://github.com/Silva6c/chess-dike/security/advisories/new)**

- **不要开公开 issue、不要在公开讨论里贴细节**，直至修复发布；
- 报告内容建议：App 版本（分流页-关于）与设备/系统版本、复现步骤、影响
  评估、最小复现（PoC）或截图；
- 一般使用问题（发热、识别准确率、建议质量等）请走
  [issue](https://github.com/Silva6c/chess-dike/issues) 与
  [CONTRIBUTING.md](CONTRIBUTING.md) 的提问流程，不属于本政策范围。

### 处置流程

1. **确认**：通常 7 日内初步答复（个人维护者项目，量力承诺）；
2. **修复**：确认后在本地开发，随下一个稳定版发布（本项目只在稳定版
   tag 上发版，紧急安全修复会优先排期）；
3. **披露**：修复发布后在 Release 说明公开致谢（可要求匿名），并注明
   影响范围与升级方式。

## 报告范围内（本项目最在意的能力边界）

本项目对自身的设计承诺见 [DESIGN_BOUNDARIES.md](DESIGN_BOUNDARIES.md)。
以下情形视为安全缺陷，欢迎报告：

- **录屏数据外泄路径**：识别画面以任何方式流出设备（本项目承诺日志仅写
  本机、无任何网络上传）；
- **悬浮窗 FLAG_SECURE 失效**：提示窗内容出现在录屏/截屏合成中
  （"看得见但不入镜"承诺被破坏）；
- **网络面越界**：出现本政策之外的出站请求（现行承诺：出站仅"检查更新"
  查询 `api.github.com`——落地页手动点击，或冷启动时至多每天一次的静默检查，
  同一个只读的 releases 列表请求；应用不在前台不发请求，无遥测、无云库）；
- **机器可读输出接口出现**：广播/ContentProvider/本地端口/文件协议等
  任何可被外部自动化消费的识别结果接口；
- **权限越界**：申请了与功能无关的权限，或 `exported` 组件超出承诺清单
  （现行承诺：仅主入口 Activity）；
- **签名与构建供应链**：官方渠道包的签名/指纹可被绕过、CI 第三方组件
  未锁 commit 哈希等供应链弱化。

## 报告范围外

- 发热降频、识别准确率、建议质量、UI 体验（走 issue）；
- 旧版（v3.1-）签名密钥历史泄露：已公告处置并轮换，不再受理；
- 将本软件用于违反平台规则或法律法规场景所引发的问题（见
  [README](README.md) 免责声明与 [DESIGN_BOUNDARIES.md](DESIGN_BOUNDARIES.md) §7
  使用边界）。

## 如何自行验证上述承诺

按 [DESIGN_BOUNDARIES.md](DESIGN_BOUNDARIES.md) §8 操作：审权限清单（Manifest
逐个数）、审网络面（全源码仅一处 HTTP 客户端）、审输出接口（检索
`AccessibilityService` / `dispatchGesture` / `injectInputEvent` /
`sendBroadcast` / `ServerSocket` 应零命中）、验引擎完整性（SHA-256 基线）、
验签名（证书指纹）。CI 构建过程（android.yml / codeql.yml）在 GitHub Actions
公开可查。
