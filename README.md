# Astrogate Mail Admin

Astrogate 企业邮件管理后台。管理员可以直接添加邮箱、批量维护账号、按分组或收藏筛选，并在账号旁查看最近一封邮件。收件箱支持在同一页面切换自建邮箱和已授权的微软邮箱。

## 组件与权限

- Vue 3 前端通过 Spring Boot 3 API 访问管理服务。PostgreSQL 17 保存管理数据，Flyway 在启动时执行迁移。
- 自建邮箱使用独立的 Python 连接器。普通 Agent 默认只读。独立连接器可写入邮件节点，必须单独部署并限制访问。
- 微软账号目录来自可选的 MySQL 数据库。查看微软邮件还需要 Microsoft Graph 授权。
- 管理后台和普通用户的网页邮箱分别登录。管理操作按角色授权，敏感操作需要近期重新认证。生产环境请限制管理端来源并启用 HTTPS。

部署前请阅读[新版邮箱管理与升级配置](docs/MAILBOX-CONSOLE.md)。历史验收记录见 [validation/REPORT.md](validation/REPORT.md)，其中的运行状态仅对应当时版本。

## 本地启动入口

新环境需要 Docker Engine、Compose 和 Python 3。开发脚本只启动管理后台和 PostgreSQL，现有 Postfix、Dovecot 和 Roundcube 由运维人员独立管理。

在项目根目录使用 Windows PowerShell 运行

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\dev.ps1
```

在 Linux 或 macOS 上运行

```bash
bash scripts/dev.sh
```

打开 <http://127.0.0.1:8088>。首次初始化时，从本机的 `secrets/setup-token` 获取一次性令牌并创建 Owner。令牌和密码请保存在部署环境，避免写入 Git。开发用 HTTP 入口仅限本机访问。

## 工程目录

```text
backend/     Java API、鉴权、DNS/SMTP 业务、数据库任务队列、Flyway SQL
frontend/    中文管理界面、表单、差异预览与高危操作确认
agent/       白名单 RPC、mTLS/签名、只读扫描、兼容账户适配、文件备份
connector.py 自建邮箱专用的读写连接器，独立于通用 Agent
scripts/     本地启动、随机密钥、离线证书、分层测试与源码扫描
deploy/      Compose 配套配置、Caddy/Nginx 示例、systemd 与 Agent 模板
docs/        安装/使用/DNS/运维/威胁模型/接口/验收差距/原始规格
validation/  实际测试输出、JUnit XML 和本次验证报告
```

## 已写入源码的主要功能

| 模块 | 本版实现范围 |
|---|---|
| 管理员 | 一次性初始化、用户名/密码直接登录、角色权限、CSRF、会话吊销、高危密码重新认证 |
| 邮箱及域 | 域记录、账户创建/停用/恢复/改密/配额/延迟删除；兼容节点经任务执行确认 |
| 自建邮箱工作台 | 快速创建、批量操作、收藏分组、回收站、最近来信与受限文本预览 |
| 微软邮箱 | 目录筛选、收藏、分组、归档、授权管理与只读邮件头 |
| DNS | 手工记录模板与检测；Cloudflare 适配代码；差异预览、状态变化拒绝覆盖、快照回滚 |
| 节点与任务 | 只读接入、固定 RPC、实例绑定、幂等、超时/中断结果未知，不自动重复外部副作用 |
| 受限发信 | 明确测试收件人名单、发件人限制、预览确认、配额、有限附件、SMTP 接受状态 |
| 监控与审计 | Agent/服务/部分端口 TLS 检查、站内告警、任务与追加式审计 |
| 本地文件备份 | 加密、完整性验证、只写隔离目录的文件提取演练，不等于完整灾备 |

页面连接真实 API。真实数据不可用时显示空状态/未采集/离线；网站用户连接器明确标为未实现，没有填充虚构用户。

## 测试

完整测试需要 Java 21、Maven、Node.js 22.16 或更高版本、Docker、Python 3.11 或更高版本，以及 Python 和前端依赖。按[依赖说明](docs/DEPENDENCIES.md)准备环境后，在 Linux 运行以下命令。

```bash
python3 scripts/test_all.py
```

缺少工具、构建失败或测试失败会返回非零，绝不静默跳过并报“全部通过”。`python3 scripts/test_all.py --local` 只运行能够独立执行的子集，不能替代 Spring/数据库/Vue/Docker 验证。测试不会连接真实邮件服务器。每次运行的日志和结果清单保存在独立的 `validation/runs/<runId>/` 目录，主清单为 `results.json`。`validation/` 根目录中既有的 `.txt`、`.xml`、`.json` 是旧轮次快照，不应与新运行结果拼作同一轮证据。

## 文档导航

安装：`docs/INSTALL.md`；管理操作：`docs/ADMIN.md`；DNS：`docs/DNS.md`；备份与运维：`docs/OPERATIONS.md`；安全边界：`docs/THREAT-MODEL.md`；验收差距：`docs/ACCEPTANCE.md`；接口：`docs/API.md`；依赖与锁定：`docs/DEPENDENCIES.md`；实现决策：`docs/DECISIONS.md`。

博客用的[自建邮件服务器教程](docs/MAIL-SERVER-SETUP-BLOG.md)介绍 Postfix、Dovecot、OpenDKIM 与 Roundcube 的组件式搭建流程；它不是本管理后台的自动安装脚本，也不包含生产凭据。

本版不得跳过这些发布门槛：全量构建和迁移测试、真实邮件机克隆验收、DNS provider 合约测试、真实 SMTP/TLS 收发验收、完整灾备演练、安全与依赖审计。生产环境不能使用实验室模式、共享密钥、公开 HTTP、未知路径适配或未校验的恢复操作。

源码采用 MIT License。原始用户规格保留在 `docs/specs/` 供追溯。所有测试地址为虚构/保留用途，真实密钥只在目标机器或临时测试目录生成。
