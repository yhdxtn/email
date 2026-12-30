package sbs.astrogate.mail.service;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.apache.commons.codec.digest.Sha2Crypt;
import sbs.astrogate.mail.api.ApiError;
import sbs.astrogate.mail.core.Checks;
import sbs.astrogate.mail.core.Crypto;
import static sbs.astrogate.mail.api.ApiError.fail;

/** The only fields admitted across the console/agent boundary. */
final class ConsoleBatch {
    static final String DOMAIN = "astrogate.sbs";
    private static final int MAX_BYTES = 64 * 1024;
    private static final Set<String> ACTIONS = Set.of("create", "enable", "disable", "delete", "restore", "password", "quota");
    private static final Set<String> STATES = Set.of("active", "disabled", "deleted");
    private final Map<String, Map<String, Object>> items = new LinkedHashMap<>();
    final String action;

    private ConsoleBatch(String action) {
        this.action = action;
    }

    static JsonNode request(ObjectMapper json, InputStream input) {
        // Bound chunked requests too. Keep password-bearing bodies out of MVC argument logging.
        JsonNode body;
        try {
            byte[] data = input.readNBytes(MAX_BYTES + 1);
            try {
                if (data.length > MAX_BYTES) throw fail(413, "REQUEST_TOO_LARGE", "邮箱操作请求过大");
                body = json.readerFor(JsonNode.class)
                        .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                        .readValue(data);
            } finally {
                Arrays.fill(data, (byte) 0);
            }
        } catch (IOException e) {
            throw fail(400, "INVALID_INPUT", "请求必须是有效的 JSON，且不能包含重复字段");
        }
        if (body == null || !body.isObject()) throw badFields();
        return body;
    }

    static ConsoleBatch read(ObjectMapper json, InputStream input) {
        JsonNode body = request(json, input);
        if (body.size() != 2 || !body.path("action").isTextual()
                || !body.path("items").isArray()) throw badFields();
        String action = body.get("action").textValue();
        if (!ACTIONS.contains(action)) throw fail(400, "INVALID_ACTION", "不支持此邮箱操作");
        JsonNode items = body.get("items");
        if (items.isEmpty() || items.size() > 50) throw fail(400, "INVALID_BATCH_SIZE", "每次操作需包含 1 至 50 个邮箱");
        ConsoleBatch batch = new ConsoleBatch(action);
        for (JsonNode item : items) batch.add(item);
        return batch;
    }

    static String checkedAddress(JsonNode field) {
        if (!field.isTextual()) throw badFields();
        String address = field.textValue();
        try {
            Checks.email(address);
        } catch (IllegalArgumentException e) {
            throw fail(400, "INVALID_ADDRESS", "请填写格式正确的小写邮箱地址");
        }
        if (!address.endsWith("@" + DOMAIN)) throw fail(400, "DOMAIN_NOT_ALLOWED", "只允许管理 " + DOMAIN + " 邮箱");
        return address;
    }

    static List<String> checkedAddresses(JsonNode values) {
        if (!values.isArray() || values.isEmpty() || values.size() > 50)
            throw fail(400, "INVALID_BATCH_SIZE", "每次操作需包含 1 至 50 个邮箱");
        var addresses = new LinkedHashSet<String>();
        for (JsonNode value : values) {
            if (!addresses.add(checkedAddress(value))) throw fail(400, "DUPLICATE_ADDRESS", "同一批次不能包含重复邮箱");
        }
        return List.copyOf(addresses);
    }

    private void add(JsonNode item) {
        boolean password = action.equals("create") || action.equals("password");
        boolean quota = action.equals("create") || action.equals("quota");
        if (!item.isObject() || item.size() != 1 + (password ? 1 : 0) + (quota ? 1 : 0)) throw badFields();
        String address = checkedAddress(item.path("address"));
        var fields = new LinkedHashMap<String, Object>();
        if (items.putIfAbsent(address, fields) != null) throw fail(400, "DUPLICATE_ADDRESS", "同一批次不能包含重复邮箱");
        fields.put("address", address);
        if (password) {
            String value = item.path("password").textValue();
            try {
                Checks.password(value);
                if (value.isBlank() || value.codePointCount(0, value.length()) < 8
                        || !StandardCharsets.UTF_8.newEncoder().canEncode(value)) throw new IllegalArgumentException();
            } catch (IllegalArgumentException e) {
                throw fail(400, "INVALID_PASSWORD", "密码至少 8 个字符、UTF-8 不超过 72 字节，不能全为空白或含控制字符");
            }
            fields.put("password", value);
        }
        if (quota) {
            JsonNode bytes = item.path("quotaBytes");
            if (!bytes.isIntegralNumber() || !bytes.canConvertToLong()) throw badFields();
            try {
                fields.put("quotaBytes", Checks.quota(bytes.longValue()));
            } catch (IllegalArgumentException e) {
                throw fail(400, "INVALID_QUOTA", "邮箱配额需在 1 MiB 至 1 TiB 之间");
            }
        }
    }

    static ApiError.Failure badFields() {
        return fail(400, "PARAMETER_SCHEMA_MISMATCH", "请求字段与邮箱操作不匹配");
    }

    Set<String> addresses() {
        return items.keySet();
    }

    Map<String, Object> agentParams(Crypto crypto, UUID actor, String key) {
        // Match MailService's keyed salt so exact retries have stable task fingerprints.
        items.forEach((address, fields) -> {
            String password = (String) fields.remove("password");
            if (password == null) return;
            String salt = crypto.fingerprint(actor + "\n" + address + "\n" + key).substring(0, 16);
            byte[] bytes = password.getBytes(StandardCharsets.UTF_8);
            try {
                fields.put("passwordHash", "{SHA512-CRYPT}" + Sha2Crypt.sha512Crypt(bytes, "$6$rounds=100000$" + salt + "$"));
            } finally {
                Arrays.fill(bytes, (byte) 0);
            }
        });
        return Map.of("action", action, "items", List.copyOf(items.values()));
    }

    record Mailbox(String address, String state, long quotaBytes) {}

    static List<Mailbox> readResult(Map<String, Object> result) {
        if (result == null || !(result.get("items") instanceof List<?> rows)) throw invalidResult();
        Set<String> addresses = new HashSet<>();
        List<Mailbox> list = new ArrayList<>();
        for (Object row : rows) {
            if (!(row instanceof Map<?, ?> fields) || !(fields.get("address") instanceof String address)
                    || !address.endsWith("@" + DOMAIN) || !addresses.add(address)
                    || !(fields.get("state") instanceof String state) || !STATES.contains(state)
                    || !(fields.get("quotaBytes") instanceof Number quota)
                    || !(quota instanceof Integer || quota instanceof Long)) throw invalidResult();
            try {
                list.add(new Mailbox(Checks.email(address), state, Checks.quota(quota.longValue())));
            } catch (IllegalArgumentException e) {
                throw invalidResult();
            }
        }
        return list;
    }

    List<Mailbox> confirmed(Map<String, Object> result) {
        List<Mailbox> rows = readResult(result);
        if (rows.size() != items.size() || !action.equals(result.get("action"))
                || !Integer.valueOf(items.size()).equals(result.get("count"))) throw invalidResult();
        for (Mailbox row : rows) {
            var expected = items.get(row.address());
            boolean validState = switch (action) {
                case "create", "enable" -> row.state().equals("active");
                case "disable", "restore" -> row.state().equals("disabled");
                case "delete" -> row.state().equals("deleted");
                case "quota", "password" -> !row.state().equals("deleted");
                default -> false;
            };
            if (expected == null || !validState || (expected.containsKey("quotaBytes")
                    && !expected.get("quotaBytes").equals(row.quotaBytes()))) throw invalidResult();
        }
        return rows;
    }

    private static ApiError.Failure invalidResult() {
        return fail(502, "AGENT_RESULT_INVALID", "节点返回的邮箱状态无法核对，请刷新列表并检查任务记录");
    }
}
