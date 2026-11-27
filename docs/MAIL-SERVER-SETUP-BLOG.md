# 从零搭建自托管企业邮箱：Postfix + Dovecot + OpenDKIM + Roundcube

> 本文以一台独立的 Ubuntu 邮件服务器、`example.com` 邮件域及 `mail.example.com` 邮件主机为例。文中域名、IP、账号和文件路径里的 `example.com` 均为**示例**，不是可直接复制的生产值。请先在测试机验证，再上线。本文不包含密码、私钥或真实员工数据。

## 这套方案是什么

这是一套**组件式**邮件系统，不是 `git clone` 一个仓库就能运行的 Docker 套件：

```text
外部邮件服务器 --SMTP/25--> Postfix --LMTP--> Dovecot --Maildir--> 邮箱
用户/应用 -------SMTP/587--^                 ^--IMAP/993--- 客户端/Roundcube
                                      Roundcube <--HTTPS/443-- 浏览器
Postfix --milter--> OpenDKIM（为授权发出的邮件签名）
```

本次参考的现网确实使用 Postfix、Dovecot、OpenDKIM、Roundcube 和定制账号脚本；**Mailu 并未部署在该现网**。如果想要一个有统一 GitHub 仓库的全新 Docker 方案，可以另行评估 [Mailu](https://github.com/Mailu/Mailu)，但不要将本文的配置与 Mailu 数据目录混用。

组件与官方资料：[Postfix 虚拟邮箱域](https://www.postfix.org/VIRTUAL_README.html)、[Dovecot 虚拟用户](https://doc.dovecot.org/2.3/configuration_manual/virtual_users/)、[Dovecot LMTP](https://doc.dovecot.org/2.3/configuration_manual/howto/postfix_dovecot_lmtp/)、[Dovecot 配额](https://doc.dovecot.org/2.3/configuration_manual/quota/)、[OpenDKIM](https://github.com/trusteddomainproject/OpenDKIM)、[Roundcube 安装说明](https://github.com/roundcube/roundcubemail/blob/master/docs/INSTALL.md)。

## 第 1 步：准备服务器和域名

1. 准备一台有固定公网 IP 的独立 VPS，选择仍受安全更新支持的 Ubuntu 版本。本文参考环境为 Ubuntu 22.04；新部署前请核对所选组件的当前兼容版本。
2. **先向 VPS 服务商确认入站、出站 TCP 25 都可用**。很多机房限制出站 25；若被封，服务器可能只能收信，不能直接投递给其他邮件服务商。
3. 预留邮件数据、日志、数据库与备份空间。邮箱配额是上限，不会预占磁盘；应配置磁盘告警与异地备份。
4. 启用系统更新、时间同步、仅密钥 SSH、主机防火墙和 Fail2ban。开放 25（服务器间 SMTP）、587（认证提交）、993（IMAP TLS）、80/443（证书与网页邮箱）；数据库只监听本机。
5. 设置主机名为 `mail.example.com`，让它的 A 记录和服务器 IP 匹配。请求 **IP 服务商**将该 IP 的 PTR/rDNS 指向 `mail.example.com`；PTR 不在普通域名 DNS 面板里设置。

## 第 2 步：准备 DNS

在新域的**权威 DNS** 控制台创建下表记录；`203.0.113.10` 是文档示例 IP，必须替换：

| 类型 | 名称 | 示例值 |
| --- | --- | --- |
| A | `mail.example.com` | `203.0.113.10` |
| MX | `example.com` | 优先级 `10`，目标 `mail.example.com.` |
| SPF TXT | `example.com` | `v=spf1 ip4:203.0.113.10 ~all` |
| DKIM TXT | `mail2026._domainkey.example.com` | 后续 `opendkim-genkey` 产生的**公钥** |
| DMARC TXT | `_dmarc.example.com` | `v=DMARC1; p=none; rua=mailto:dmarc@example.com` |
| PTR/rDNS | `203.0.113.10` | `mail.example.com`，由 IP 服务商配置 |

同一域只保留**一条 SPF 记录**，其他合法发信 IP 应合并进去。DMARC 可先以 `p=none` 观察验证结果，再逐步提高策略；报告地址应能收信。DNS 与 PTR 都生效后再做外部投递测试。若同时托管网站，网站的 A 记录不必指向邮件服务器。

## 第 3 步：安装基础服务

在测试用 Ubuntu 服务器上先更新软件索引，然后安装组件。安装 Postfix 时选择适合独立域名的初始模式；后续仍需手动配置虚拟邮箱、Dovecot 和安全限制：

```bash
sudo apt update
sudo apt install postfix dovecot-core dovecot-imapd dovecot-lmtpd \
  opendkim opendkim-tools nginx certbot python3-certbot-nginx \
  mariadb-server php-fpm php-mysql php-mbstring php-xml php-intl \
  php-zip php-curl fail2ban
```

以独立的 `vmail` 系统用户保存邮件，不为每个邮箱创建 Linux 登录用户。规划 `/var/vmail/example.com/<local-part>/Maildir`，记录 `vmail` 的 UID/GID，确保 Maildir 的属主、目录权限正确。邮箱账户、别名、配额可以使用数据库，也可以像本示例一样使用受保护的文件；**不要把明文密码写入账户文件**。

## 第 4 步：配置 Postfix 与 Dovecot

关键配置关系如下，具体语法以所安装版本的官方文档和 `postconf`/`doveconf` 校验结果为准：

```text
Postfix:
  myhostname = mail.example.com
  mydestination = localhost
  virtual_mailbox_domains = example.com
  virtual_mailbox_maps = hash:/etc/postfix/vmailbox
  virtual_alias_maps = hash:/etc/postfix/virtual
  virtual_transport = lmtp:unix:private/dovecot-lmtp
  smtpd_sasl_type = dovecot
  smtpd_sasl_path = private/auth
  smtpd_relay_restrictions = permit_mynetworks,permit_sasl_authenticated,reject_unauth_destination

Dovecot:
  protocols = imap lmtp
  mail_location = maildir:~/Maildir
  passdb/userdb = passwd-file:/etc/dovecot/users
  LMTP socket = /var/spool/postfix/private/dovecot-lmtp
  AUTH socket = /var/spool/postfix/private/auth
```

这里是**配置要点，不是可直接粘进单个配置文件的完整语法**。特别注意：

- 虚拟邮箱域**不要**同时放入 Postfix 的 `mydestination`，否则可能投递错误。[Postfix 官方说明](https://www.postfix.org/VIRTUAL_README.html)
- Postfix 在 25 端口接受服务器间投递，但必须拒绝未经授权的外域中继；`mynetworks` 只包括真正可信的来源，不能设为整个公网。
- 587 `submission` 在 `/etc/postfix/master.cf` 中单独启用，要求 STARTTLS 和 SMTP AUTH；不要允许匿名提交。
- Dovecot 的 LMTP、AUTH Unix socket 权限需允许 Postfix 访问。账户文件仅 root/必要服务可读，密码使用 Dovecot 支持的强哈希。[Dovecot passwd-file 格式](https://doc.dovecot.org/2.3/configuration_manual/authentication/passwd_file/)
- 使用 Dovecot LMTP 交付，便于对 IMAP/LMTP 同时执行配额；例如用户记录可包含 `userdb_quota_rule=*:storage=50M`。对历史用户设置配额前要先检查实际占用。[配额官方说明](https://doc.dovecot.org/2.3/configuration_manual/quota/)
- 更新 `/etc/postfix/vmailbox`、`virtual` 等哈希映射后运行相应的 `postmap`；运行 `postfix check` 和 `doveconf -n` 核对配置后，再重载服务。

## 第 5 步：TLS 与 DKIM

先让 `mail.example.com` 解析到新机，并保证 ACME HTTP-01 或 DNS-01 验证路径真实可用。通过可信 CA 获取证书，让 Postfix 的 25/587、Dovecot 的 993 及网页邮箱使用**覆盖该主机名**的证书，并演练自动续期后的服务重载。不要用 IP 地址代替 TLS 主机名，也不要关闭证书校验。

为新域**单独生成 DKIM 密钥**，例如：

```bash
sudo install -d -m 0700 -o opendkim -g opendkim /etc/opendkim/keys/example.com
sudo opendkim-genkey -b 2048 -d example.com -D /etc/opendkim/keys/example.com -s mail2026
sudo chown opendkim:opendkim /etc/opendkim/keys/example.com/mail2026.private
sudo chmod 0600 /etc/opendkim/keys/example.com/mail2026.private
```

把生成的 `.txt` **公钥**内容发布到 DNS；`.private` 只保留在服务器受限目录。配置 OpenDKIM 的 `KeyTable`、`SigningTable` 和 Postfix milter，使**经过认证的发信**按新域签名；不要把不可信的入站邮件当作本域邮件代签。[OpenDKIM 签名表说明](https://github.com/trusteddomainproject/OpenDKIM/blob/master/opendkim/README)

## 第 6 步：安装 Roundcube 网页邮箱

Roundcube 是 IMAP/SMTP 的 Web 客户端，**不负责存储邮箱，也不负责接收 25 端口的邮件**。从 [Roundcube 官方仓库](https://github.com/roundcube/roundcubemail)的正式发布包安装，并按对应版本的 `INSTALL.md` 准备 PHP 扩展、数据库、Web 根目录、可写目录及 HTTPS。较新版本的 Web 根目录可能与旧版本不同，必须以所用发布版的安装说明为准。[Roundcube 安装说明](https://github.com/roundcube/roundcubemail/blob/master/docs/INSTALL.md)

在 Roundcube 中将 IMAP 指向 `mail.example.com:993`、SMTP 提交指向 `mail.example.com:587`，保持 TLS 证书验证，使用邮箱用户自身身份认证。初始化完成后禁用或移除安装器。不要将数据库密码和应用密钥公开在博客或 GitHub。

## 第 7 步：验证收发与安全性

先在本机核对服务和 DNS：

```bash
sudo postfix check
sudo doveconf -n
sudo systemctl status postfix dovecot opendkim
dig +short A mail.example.com
dig +short MX example.com
dig +short TXT example.com
dig +short TXT mail2026._domainkey.example.com
dig +short TXT _dmarc.example.com
dig +short -x 203.0.113.10
openssl s_client -connect mail.example.com:587 -starttls smtp -servername mail.example.com -verify_return_error </dev/null
openssl s_client -connect mail.example.com:993 -servername mail.example.com -verify_return_error </dev/null
```

然后用**测试账号**依次验证：587 STARTTLS 登录、993 IMAP 登录、Roundcube 登录、同域互发、附件、配额、真实外部收发与回信。测试匿名外域中继必须被拒绝，错误本域收件人也应被拒绝。查看收件邮箱的原始邮件头，确认 SPF/DKIM/DMARC 通过并与新域对齐；服务器接受邮件不代表最终进入收件箱。监测 `postqueue -p`、邮件日志、退信、磁盘空间与证书到期时间。

## 第 8 步：备份、迁移与上线

每日备份至少包括 Maildir、账号/别名/配额、Postfix/Dovecot/OpenDKIM 配置、DKIM 私钥、Roundcube 数据库和配置、证书与续期配置。备份应加密存放到**另一台机器或独立存储账户**，并定期在隔离环境恢复演练。不要把带有密钥的整机备份公开上传。

如果是从旧域迁移，先规划 `旧地址 → 新地址` 的唯一映射。仅修改 DNS **不会**把旧账号自动变为新账号；账号认证、Maildir 路径、别名、应用 SMTP 用户名和发件地址都需逐项迁移。保留旧域一段过渡期；切换前降低 TTL，切换后保留回滚方案。回滚前先保存新服务器上切换后收到的邮件，避免用旧快照覆盖新邮件。

---

**关于 GitHub 更新：** 本文是基于现网只读核对和官方文档写成的本地教程，**没有发布到 GitHub**。现网的定制配置与管理脚本也未发现可公开克隆的仓库；上述 GitHub 链接是组件上游项目，不是现网整套部署仓库。
