"""Bounded, plain-text-only presentation of ordinary correspondence."""
from __future__ import annotations

from email import policy
from email.parser import BytesParser
import html
import re
import unicodedata
from urllib.parse import unquote

from .schema import email

MAX_BYTES = 128 * 1024
PROTECTED = ("", "内容已保护", "", True)
CHARSETS = {
    "utf-8", "utf8", "us-ascii", "ascii", "gbk", "gb2312", "gb18030", "big5",
    "iso-8859-1", "windows-1252", "shift_jis",
}
# Search both decoded text and its compact form to catch split words and invisible separators.
MARKERS = (
    "验证", "驗證", "校验", "校驗", "登录", "登入", "登錄", "登陆", "认证", "認證", "口令",
    "密码", "密碼", "动态码", "安全码", "安全碼", "重置", "凭证", "密钥", "私钥", "授权", "令牌",
    "激活", "确认身份", "一次性", "勿泄露", "不要分享", "二步", "两步", "临时码", "授权码", "提取码",
    "安全提示", "安全提醒", "登录名", "用户名", "账户", "账号", "帳號", "兑换码", "密令", "密匙",
    "認証", "暗証", "パスワード", "ワンタイム", "인증", "비밀번호", "로그인", "رمز", "كلمةالمرور",
    "подтвержд", "пароль", "вход", "код", "sicherheit", "bestätigung", "anmeldung", "kennwort",
    "contraseña", "código", "senha", "motdepasse", "identité", "vérifi", "codice", "connexion",
    "password", "passkey", "passphrase", "passcode", "verify", "verific", "authentic", "authcode",
    "login", "signin", "logon", "accesskey", "accesscode", "apikey", "security", "secret", "token",
    "onetime", "oneuse", "twofactor", "twostep", "magiclink", "activation", "activateyour", "username",
    "confirmyour", "identity", "recover", "reset", "credential", "account", "noreply", "donotreply",
    "donotshare", "nevershare", "oauth", "sso", "bearer", "privatekey",
)
WORDS = re.compile(
    r"(?<![a-z])(?:code|otp|totp|pin|2fa|mfa|2sv|auth|otpcode|pwd|passwd|pass|key|otpkey|"
    r"access|verification|security|challenge|unlock|authorization|authorize|authenticate)(?![a-z])", re.I
)
# Standalone short codes, separated digits, mixed alphanumeric codes and opaque tokens.
OPAQUE = re.compile(
    r"\d(?:[\W_]*\d){2}|[A-Za-z0-9_+/=-]{20,}|(?<![A-Za-z])[A-Z]{4,}(?![A-Za-z])|"
    r"[A-Za-z]\d|\d[A-Za-z]|(?:\b[A-Z]\b[\W_]+){3}\b[A-Z]\b"
)
LINK = re.compile(
    r"(?:[a-z][a-z0-9+.-]{0,15}:/{1,2}|//|www\.|mailto:|javascript:|data:|file:|tel:|sms:|"
    r"\w[.。｡]\w|@|\[\.\]|\b(?:hxxps?|https?|ftp)\s*:)", re.I
)
TAG = re.compile(r"<[^>]{0,1024}>")


def _normalize(text):
    value = unicodedata.normalize("NFKC", html.unescape(text))
    if "\ufffd" in value:
        raise ValueError
    return "".join(c for c in value if c in "\n\t" or unicodedata.category(c)[0] != "C")


def _sensitive(text):
    value = unquote(text, errors="strict")
    compact = re.sub(r"[\W_]+", "", value.casefold())
    return (any(word in compact for word in MARKERS) or WORDS.search(value) or
            OPAQUE.search(value) or re.search(r"\b(?:o\W*t\W*p|p\W*i\W*n|c\W*o\W*d\W*e)\b", value, re.I))


def _clean(text):
    # No markup, URL targets, email links, residual numbers or control characters.
    if "<" in text or ">" in text or "://" in unquote(text) or LINK.search(unquote(text)):
        raise ValueError
    return "\n".join(" ".join(line.split()) for line in re.sub(r"\d+", "…", text).splitlines()).strip()


def _presentation(raw):
    if not raw or len(raw) > MAX_BYTES:
        return PROTECTED
    if raw.count(b"\n--") > 48 or raw.lower().count(b"content-type:") > 24:
        return PROTECTED
    head = raw.replace(b"\r\n", b"\n").partition(b"\n\n")[0]
    if len(head) > 16384 or head.count(b"\n") > 200 or max(map(len, head.splitlines()), default=0) > 4096:
        return PROTECTED
    msg = BytesParser(policy=policy.strict).parsebytes(raw)
    if len(msg.get_all("From", [])) != 1 or len(msg.get_all("Subject", [])) > 1:
        return PROTECTED
    origin = msg["From"]
    title = msg["Subject"]
    if origin.defects or len(origin.addresses) != 1 or getattr(title, "defects", ()):
        return PROTECTED
    sender = email(origin.addresses[0].addr_spec.lower())
    subject = _normalize(str(title or ""))
    if _sensitive(_normalize(str(origin)) + "\n" + subject):
        return PROTECTED
    body = None
    for index, part in enumerate(msg.walk()):
        if index >= 24 or part.defects or part.get_content_maintype() == "message":
            return PROTECTED
        if part.is_multipart() or part.get_content_disposition() == "attachment" or part.get_filename():
            continue
        subtype = part.get_content_type()
        if subtype not in ("text/plain", "text/html"):
            continue
        charset = (part.get_content_charset() or "utf-8").lower()
        if charset not in CHARSETS or str(part.get("Content-Transfer-Encoding", "7bit")).lower() not in {
            "7bit", "8bit", "quoted-printable", "base64", "binary"
        }:
            return PROTECTED
        text = _normalize(part.get_payload(decode=True).decode(charset, errors="strict"))
        if part.defects:
            return PROTECTED
        if subtype == "text/html":
            # Only screen the alternative for risk. Never expose HTML or derived body text.
            if _sensitive(text) or _sensitive(TAG.sub("", text)):
                return PROTECTED
        else:
            if _sensitive(text):
                return PROTECTED
            if body is None:
                body = text
    if body is None:
        return PROTECTED
    return sender, _clean(subject)[:160] or "（无主题）", _clean(body)[:12000], False


def presentation(raw):
    try:
        return _presentation(raw)
    except Exception:
        # Parsing and decoding failures are never a reason to return raw headers or bytes.
        return PROTECTED
