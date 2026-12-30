# 邮箱工作台与升级配置

## 升级前

1. 备份管理库、节点账号文件、邮件数据及当前部署配置。保留原有主密钥、签名密钥和数据库密码。已有环境请勿再次执行初始化脚本。
2. 新版 Compose 需要挂载 `secrets/mailvault-password`。新安装会自动创建空文件。旧安装如果缺少此文件，请创建空文件，仅允许后端运行用户读取。已有文件请保留。
3. 在测试环境验证后端启动与 Flyway 迁移。V2 保存个人分组和收藏，V3 保存微软应用配置与授权记录。迁移作用于 PostgreSQL 管理库，外部 MySQL 目录需要单独准备。

## 自建邮箱

输入账号和密码即可创建，界面默认补齐域名并分配 1 GiB。创建、启停、重置密码、调整配额、删除和恢复每次最多操作 50 个邮箱。删除会将账号移入回收站。提交后如状态未确认，请先刷新列表并核对任务记录。

通用 Agent 不提供工作台读写接口。专用入口为 `python3 connector.py --config <配置文件>`，需要 Linux、Python 3.11 或更高版本及 `agent/requirements.txt` 中的依赖。它会直接操作本机账号文件，启动时还会检查未完成的写入。请先在隔离副本验证权限、数据格式和恢复流程。

- 连接器配置需要监听地址、端口、实例标识、状态目录、签名密钥路径及双向 TLS 证书路径。管理端通过 `AGENT_URL`、`AGENT_INSTANCE_ID`、签名密钥和客户端证书连接。限制网络来源，并将邮箱域关联到对应的邮件节点。
- 适配器依赖现有的 Postfix 映射、Dovecot 用户文件、账号状态文件和 Maildir 布局。域名约束分布在前端、后端和连接器。其他域部署前应一起核对。
- 默认保留普通的加号标签投递。含加号的独立账号需要预先配置精确投递映射与相应登录规则。仓库不包含生产映射和账号数据。
- 最近来信和收件箱采用只读预览。敏感邮件限制展示。根目录的 `mail-account` 是旧版节点维护工具，工作台使用 `agent/accounts.py`。

## 微软邮箱

目录连接和收件箱授权分别配置。不开通目录时可保留空的主机名、用户名和密码文件。

| 部署配置 | 用途 |
| --- | --- |
| `MAILVAULT_HOST` | 与 MySQL 服务证书匹配的主机名 |
| `MAILVAULT_PORT` | 实际端口，默认 3306 |
| `MAILVAULT_DATABASE` | 数据库名，默认 mailvault |
| `MAILVAULT_USER` | 目录专用数据库用户 |
| `secrets/mailvault-password` | 由 Compose 挂载的密码文件 |

将非敏感设置写入部署机的 `.env`，可参考根目录的 `.env.example`。从旧版本升级时，请显式填写原有主机、端口、库名和用户名。连接会校验证书与主机名。目录读取 `mailboxes`、`mailbox_details` 和 `mailbox_groups`。收藏、分组和归档会更新共享目录，所需字段和 SQL 见 [MicrosoftDirectory.java](../backend/src/main/java/sbs/astrogate/mail/service/MicrosoftDirectory.java)。

Owner 在管理页设置支持个人微软账号的 Web 应用。回调地址为 `APP_ORIGIN` 加 `/microsoft/callback`。管理员经微软登录授权后可在账号行查看最近一封邮件，并查看最多 20 封收件箱邮件的发件人、主题、时间和已读状态。应用申请 `User.Read`、`Mail.ReadBasic` 和 `offline_access`，按当前管理员检查授权和账号身份。目录查询不读取邮箱密码或现有令牌。
