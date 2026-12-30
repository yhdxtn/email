package sbs.astrogate.mail.service;

import com.fasterxml.jackson.databind.JsonNode;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;
import sbs.astrogate.mail.api.ApiError;
import static sbs.astrogate.mail.api.ApiError.fail;
import static sbs.astrogate.mail.service.ConsoleBatch.badFields;

/** Read-only, bounded RPCs. Never forward the original agent maps to the browser. */
record ConsolePreview(String method, List<String> addresses, Map<String, Object> params) {
    private static final String PROTECTED = "内容已保护";
    private static final Set<String> SUMMARY = Set.of("id", "sender", "subject", "receivedAt", "unread", "protected");
    private static final Pattern ID = Pattern.compile("[a-f0-9]{64}");
    private static final Pattern UNSCRUBBED = Pattern.compile("[\\p{Nd}<>@]|://|[\\p{L}][.][\\p{L}]");
    private static final Pattern SPLIT_MARKER = Pattern.compile(
            "验证|驗證|校验|校驗|登录|登入|认证|認證|口令|密码|密碼|令牌|凭证|密钥|私钥|一次性"
            + "|password|passcode|accesscode|authcode|authentication|verification|login|signin|onetime|twofactor"
            + "|security|neverShare|doNotShare|oauth|secret|otpcode|privatekey|apikey|noreply|donotreply",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SENDER = Pattern.compile("[a-zA-Z0-9.!#$%&'*+/=?^_\u0060{|}~-]{1,64}@[a-zA-Z0-9.-]{1,252}");
    // Defense in depth after the node's full MIME inspection. Ambiguous mail stays hidden.
    private static final Pattern SENSITIVE = Pattern.compile(
            "验证码|验证|认证|动态码|口令|密码|密钥|秘钥|登录|登陆|登入|注册|重置|找回|授权|安全码|校验码|令牌|一次性|激活|確認|認証|認證|密碼|安全コード|인증|로그인|رمز|парол|код"
            + "|pass(?:word|code|key|phrase)|verification|verify|authenticat|authori[sz]|activat|security|credential|captcha|recovery|reset|token|magic.?link"
            + "|log[ -]?in|sign[ -]?(?:in|up)|one[ -]?time|two[ -]?(?:factor|step)|\\b(?:otp|mfa|2fa|totp|pin|code|secret|bearer|api[ _-]?key)\\b"
            + "|(?:https?|ftp|data|javascript):|www\\.|[a-z0-9_-]{24,}|(?:\\p{Nd}[\\s.\\-/]*){4}",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    static ConsolePreview parse(String method, JsonNode input) {
        if (method.equals("console.recent")) {
            if (input.size() != 1) throw badFields();
            var addresses = ConsoleBatch.checkedAddresses(input.path("addresses"));
            return new ConsolePreview(method, addresses, Map.of("addresses", addresses));
        }
        if (input.size() != 2) throw badFields();
        String address = ConsoleBatch.checkedAddress(input.path("address"));
        if (method.equals("console.inbox")) {
            JsonNode offset = input.path("offset");
            if (!offset.isIntegralNumber() || !offset.canConvertToInt() || offset.intValue() < 0 || offset.intValue() > 10000)
                throw fail(400, "INVALID_OFFSET", "邮件分页位置超出范围");
            return new ConsolePreview(method, List.of(address), Map.of("address", address, "offset", offset.intValue()));
        }
        if (!method.equals("console.message")) throw badFields();
        String id = input.path("id").textValue();
        if (id == null || !ID.matcher(id).matches()) throw fail(400, "INVALID_MESSAGE_ID", "邮件编号无效");
        return new ConsolePreview(method, List.of(address), Map.of("address", address, "id", id));
    }

    Map<String, Object> checked(Map<String, Object> response) {
        if (response == null) throw invalid();
        return switch (method) {
            case "console.recent" -> recent(response);
            case "console.inbox" -> inbox(response);
            case "console.message" -> message(response);
            default -> throw invalid();
        };
    }

    private Map<String, Object> recent(Map<String, Object> response) {
        if (response.size() != 1 || !(response.get("items") instanceof List<?> rows)
                || rows.size() != addresses.size()) throw invalid();
        Set<String> missing = new HashSet<>(addresses);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Object row : rows) {
            if (!(row instanceof Map<?, ?> fields) || !fields.keySet().equals(Set.of("address", "latest"))
                    || !(fields.get("address") instanceof String address) || !missing.remove(address)) throw invalid();
            Object latest = fields.get("latest");
            var entry = new LinkedHashMap<String, Object>();
            entry.put("address", address);
            entry.put("latest", latest == null ? null : summary(latest, ""));
            items.add(entry);
        }
        return Map.of("items", items);
    }

    private Map<String, Object> inbox(Map<String, Object> response) {
        if (response.size() != 2 || !(response.get("items") instanceof List<?> rows) || rows.size() > 20
                || !(response.get("more") instanceof Boolean more)) throw invalid();
        Set<Object> ids = new HashSet<>();
        var items = new ArrayList<Map<String, Object>>();
        for (Object row : rows) {
            var item = summary(row, "");
            if (!ids.add(item.get("id"))) throw invalid();
            items.add(item);
        }
        return Map.of("items", items, "more", more);
    }

    private Map<String, Object> message(Map<String, Object> response) {
        if (response.size() != 2 || !(response.get("text") instanceof String text)
                || text.codePointCount(0, text.length()) > 12000) throw invalid();
        var item = summary(response.get("item"), text);
        if (!params.get("id").equals(item.get("id"))) throw invalid();
        return Map.of("item", item, "text", Boolean.TRUE.equals(item.get("protected")) ? "" : text);
    }

    private static Map<String, Object> summary(Object raw, String text) {
        if (!(raw instanceof Map<?, ?> fields) || !fields.keySet().equals(SUMMARY)
                || !(fields.get("id") instanceof String id) || !ID.matcher(id).matches()
                || !(fields.get("sender") instanceof String sender) || sender.length() > 254
                || !(fields.get("subject") instanceof String subject) || subject.codePointCount(0, subject.length()) > 160
                || !(fields.get("receivedAt") instanceof Number time) || !(time instanceof Long || time instanceof Integer)
                || time.longValue() < 0 || time.longValue() > 253402300799999L
                || !(fields.get("unread") instanceof Boolean unread)
                || !(fields.get("protected") instanceof Boolean hidden)) throw invalid();
        boolean mask = hidden || PROTECTED.equals(subject) || (!sender.isEmpty() && !SENDER.matcher(sender).matches())
                || UNSCRUBBED.matcher(Normalizer.normalize(subject + "\n" + text, Normalizer.Form.NFKC)).find()
                || subject.codePoints().anyMatch(Character::isISOControl) || sensitive(sender + "\n" + subject + "\n" + text);
        return Map.of("id", id, "receivedAt", time.longValue(), "unread", unread, "protected", mask,
                "subject", mask ? PROTECTED : subject, "sender", mask ? "" : sender);
    }

    private static boolean sensitive(String value) {
        if (value.codePoints().anyMatch(c -> Character.getType(c) == Character.FORMAT
                || Character.getType(c) == Character.SURROGATE
                || (Character.isISOControl(c) && c != '\r' && c != '\n' && c != '\t'))) return true;
        String normalized = Normalizer.normalize(value, Normalizer.Form.NFKC);
        return SENSITIVE.matcher(normalized).find()
                || SPLIT_MARKER.matcher(normalized.replaceAll("[^\\p{L}\\p{Nd}]", "")).find();
    }

    static ApiError.Failure invalid() {
        return fail(502, "INBOX_RESULT_INVALID", "节点返回的邮件信息无法核对，已停止预览");
    }
}
