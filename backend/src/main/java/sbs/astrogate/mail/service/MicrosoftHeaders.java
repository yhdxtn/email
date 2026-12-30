package sbs.astrogate.mail.service;

import com.fasterxml.jackson.databind.JsonNode;
import java.text.Normalizer;
import java.time.DateTimeException;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.regex.Pattern;
import sbs.astrogate.mail.core.Checks;
import sbs.astrogate.mail.core.Crypto;
import static sbs.astrogate.mail.api.ApiError.fail;

/** Projects Graph headers only. Random display IDs have no relationship to Graph message identifiers. */
public final class MicrosoftHeaders {
    private MicrosoftHeaders() {}

    private static final int MAX_PAGE = 20;
    private static final long MAX_TIME = 253402300799999L;
    private static final ConsolePreview SCREEN = new ConsolePreview("console.inbox", List.of(), Map.of());
    private static final Pattern UNSAFE = Pattern.compile("[\\p{C}\\p{Zl}\\p{Zp}\\uFFFD\\uFE00-\\uFE0F]");
    private static final Pattern LINK_OR_ENCODING = Pattern.compile(
            "[<>@\\\\]|//|www\\s*[.。]|(?:mailto|tel|file|data|javascript|https?|ftp)\\s*:|"
            + "[a-z]\\s*[.。]\\s*[a-z]|%[0-9a-f]{2}|&(?:#|[a-z]+;)|=\\?", Pattern.CASE_INSENSITIVE);
    private static final Pattern OPAQUE = Pattern.compile(
            "[a-zA-Z0-9_+/=-]{20,}|(?<![a-zA-Z])[A-Z]{4,}(?![a-zA-Z])|"
            + "(?:\\b[A-Z]\\b[\\W_]+){3}\\b[A-Z]\\b|[a-zA-Z]+[!#$%^*~_=+][a-zA-Z]+|"
            + "[a-z][A-Z][a-z]+[A-Z]|\\p{Nd}(?:[\\W_]*\\p{Nd}){2}");
    private static final Pattern CODE = Pattern.compile(
            "(?<![a-z])(?:code|otp|mfa|totp|pin|auth|sso|pwd|cvv|cvc|iban|ssn)(?![a-z])|"
            + "\\b(?:o\\W*t\\W*p|p\\W*i\\W*n|c\\W*o\\W*d\\W*e)\\b", Pattern.CASE_INSENSITIVE);
    // NFKD + compact matching also covers accents, non-breaking spaces and split authentication words.
    private static final Pattern MARKER = Pattern.compile(
            "验证|驗證|校验|校驗|认证|認證|登录|登入|登錄|登陆|密码|密碼|密钥|密鑰|私钥|私鑰|口令|授权|授權|重置|找回|"
            + "一次性|安全码|安全碼|动态码|動態碼|令牌|临时码|確認|凭证|憑證|勿泄露|不要分享|两步|二步|身份|银行卡|銀行卡|信用卡|"
            + "認証|暗証|パスワード|ワンタイム|인증|로그인|비밀번호|رمز|كلمةالمرور|парол|вход|подтвержд|код|"
            + "sicherheit|bestatigung|anmeldung|kennwort|passwort|contrasena|codigo|senha|motdepasse|identite|codice|connexion|"
            + "password|passkey|passphrase|passcode|verify|verific|authentic|authcode|otpcode|login|signin|logon|noreply|donotreply|"
            + "account|credential|oauth|accesskey|accesscode|apikey|privatekey|secret|bearer|token|magiclink|activation|activateyour|"
            + "confirmyour|identity|recover|reset|security|onetime|oneuse|twostep|twofactor|donotshare|nevershare|"
            + "creditcard|bankaccount|socialsecurity|confidential|绝密|機密|机密");

    public static List<Map<String, Object>> parse(JsonNode raw, int limit) {
        if (raw == null || !raw.isObject() || raw.has("error") || !raw.path("value").isArray())
            throw fail(502, "MICROSOFT_RESPONSE_INVALID", "无法核对 Microsoft 邮件列表");
        JsonNode rows = raw.get("value");
        int size = Math.min(rows.size(), Math.clamp(limit, 0, MAX_PAGE));
        if (size == 0) return List.of();
        var items = new ArrayList<Map<String, Object>>(size);
        for (int i = 0; i < size; i++) items.add(project(rows.get(i)));

        // Apply the same final whitelist and screening rules as the local inbox. No Graph object is forwarded.
        @SuppressWarnings("unchecked")
        var checked = (List<Map<String, Object>>) SCREEN.checked(Map.of("items", items, "more", false)).get("items");
        return List.copyOf(checked);
    }

    private static Map<String, Object> project(JsonNode row) {
        String id = HexFormat.of().formatHex(Crypto.random(32));
        if (row == null || !row.isObject()) return hidden(id, 0, false);
        long time = timestamp(row.path("receivedDateTime").textValue());
        var read = row.path("isRead");
        boolean unread = read.isBoolean() && !read.booleanValue();
        String subject = row.path("subject").textValue();
        JsonNode from = row.path("from").path("emailAddress");
        String sender = from.path("address").textValue();
        JsonNode name = from.path("name");
        if (time < 0 || !read.isBoolean() || unsafe(subject) || subject.isBlank() || !validAddress(sender)
                || (!name.isMissingNode() && !name.isNull() && !sender.equalsIgnoreCase(name.textValue())
                    && unsafe(name.textValue())))
            return hidden(id, Math.max(0L, time), unread);
        return Map.of("id", id, "receivedAt", time, "unread", unread, "protected", false,
                "subject", subject.strip(), "sender", sender.toLowerCase(Locale.ROOT));
    }

    private static boolean unsafe(String value) {
        if (value == null || value.length() > 320 || value.codePointCount(0, value.length()) > 160
                || UNSAFE.matcher(value).find()) return true;
        String normalized = Normalizer.normalize(value, Normalizer.Form.NFKC);
        if (normalized.codePoints().anyMatch(Character::isDigit) || LINK_OR_ENCODING.matcher(normalized).find()) return true;
        return sensitive(normalized);
    }

    private static boolean validAddress(String value) {
        if (value == null || value.length() > 254 || !value.chars().allMatch(c -> c >= 33 && c <= 126)) return false;
        try {
            String address = Checks.email(value.toLowerCase(Locale.ROOT));
            return !sensitive(address);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean sensitive(String value) {
        if (OPAQUE.matcher(value).find() || CODE.matcher(value).find()) return true;
        String lower = value.toLowerCase(Locale.ROOT);
        if (MARKER.matcher(lower).find()) return true;
        String compact = Normalizer.normalize(lower, Normalizer.Form.NFKD)
                .replaceAll("[^\\p{L}\\p{Nd}]", "");
        return MARKER.matcher(compact).find();
    }

    private static long timestamp(String value) {
        if (value == null || value.length() > 40) return -1;
        try {
            long time = OffsetDateTime.parse(value).toInstant().toEpochMilli();
            return time >= 0 && time <= MAX_TIME ? time : -1;
        } catch (DateTimeException | ArithmeticException e) {
            return -1;
        }
    }

    private static Map<String, Object> hidden(String id, long time, boolean unread) {
        return Map.of("id", id, "subject", "内容已保护", "sender", "", "receivedAt", time,
                "unread", unread, "protected", true);
    }
}
