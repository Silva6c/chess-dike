# 贡献指南（CONTRIBUTING）

感谢关注象棋迪克（XQDK）！本文件说明如何提问、如何参与贡献。在动手之前，
请先读完本文与 [设计边界](DESIGN_BOUNDARIES.md)——后者是本项目的合规前提，
也是所有贡献的底线。

## 开始之前：项目边界不可协商

本项目为象棋学习辅助工具，设计边界是**只读屏幕 + 悬浮窗提示**：识别仅来自
使用者授权的录屏，建议只给人眼看，走子永远由使用者手动完成。任何引入
自动走子、触摸注入、无障碍服务、读内存、绕过检测能力的修改，一律不予接受
（详见下方[红线清单](#红线清单一类-pr-直接关闭)）。

## 提问前

1. **先读文档**：多数问题已有答案——
   - [README](README.md)：项目定位、免责声明、签名核验、发热警告；
   - [docs/assist-helper.md](docs/assist-helper.md)：连线功能使用说明与原理；
   - [DESIGN_BOUNDARIES.md](DESIGN_BOUNDARIES.md)：它是什么、不是什么、如何自行验证。
2. **搜已有 issue**：关键词（如"识别""将军""发热""更新"）可能已有人报过。
3. **报 bug 请用模板**：[bug 报告模板](.github/ISSUE_TEMPLATE/bug_report.yml)
   会引导你填功能、版本、设备与复现步骤，一次说清能少一轮来回追问。
4. **性能问题附诊断日志**：连线页"性能诊断"开关打开后，日志会写到系统
   Download 目录（`XQDK_诊断_*.md`，应用内标明位置）。反馈识别变慢时请附上
   该文件——上传前请自行删减其中不希望公开的内容。

### ⚠️ 安全类问题不要开公开 issue

凡涉及漏洞、可被利用的缺陷、签名/供应链问题的内容，请通过
[SECURITY.md](SECURITY.md) 的私密渠道报告，**不要**在公开 issue 里贴细节。
一般使用咨询不受此限。

## 参与贡献

### 1. 从源码构建

环境要求：JDK 17 + Android SDK 34 + NDK 25（`25.1.8937393`，构建配置钉定）。

```bash
./gradlew :app:assembleArmv8-dotprodRelease      # 推荐：dotprod 变体
./gradlew :app:assembleArmv8Release              # 兼容变体
./gradlew :app:testArmv8-dotprodDebugUnitTest    # 单元测试（提交前必须全绿）
```

**大文件边界**（详见 [README](README.md)「从源码构建」）：

- ONNX 识别模型与桔库开局库为第三方版权内容，**不入 git**，本地构建需自行
  放置；缺失时自动降级（YOLO 引擎 / 纯引擎模式），不影响其余功能；
- 请勿用 `git add -f` 等方式把版权物塞进提交——会直接违反仓库许可边界。

### 2. 提交 PR

1. fork 仓库并新建分支（一个功能/修复一个分支）；
2. **一笔一事**：提交信息用简体中文，概述清楚动机，功能与重构分开；
3. **单测全绿**：`./gradlew :app:testArmv8-dotprodDebugUnitTest` 必须通过；
   新功能请附带测试（`app/src/test/` 下已有纯 JVM / Robolectric 两类测试可参照）；
4. **PR 描述写清**：解决什么问题、如何验证（手动步骤/测试名）、截图（界面改动）。

### 红线清单（一类 PR 直接关闭）

以下为本项目硬边界，**不接受以任何理由加入**，对应 PR 会被无条件关闭：

- 自动点击 / 自动走子 / 自动对弈 / 自动确认
- 无障碍模拟、触摸注入、Root/Xposed/注入框架
- 读进程内存、改网络包、绕过反作弊、反检测 / 隐藏进程 / 伪装
- 识别验证码、绕过人机检测
- 提供机器可读的识别输出接口给外部自动化
- 后台静默录屏、与功能无关的敏感权限
- 为"改成自动走子 / 绕过检测"提供指导（issue 与讨论治理同理）

在 GPL-3.0 下 fork 与修改版合法存在，但它们**不是本项目官方发布物**；官方
发布物仅经 [Releases](https://github.com/Silva6c/chess-dike/releases) 分发，
签名核验方式见 [README](README.md)「官方获取渠道与签名核验」。

## 许可

本项目以 [GPL-3.0](LICENSE) 发布（衍生自 DroidFish 与 Pikafish，义务清单见
[THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md)）。**提交即表示你同意按
GPL-3.0 授权你的贡献**（inbound = outbound）。
