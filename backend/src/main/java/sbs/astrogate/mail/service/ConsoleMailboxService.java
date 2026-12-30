package sbs.astrogate.mail.service;

import java.io.InputStream;
import java.util.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import sbs.astrogate.mail.api.ApiError;
import sbs.astrogate.mail.core.Crypto;
import sbs.astrogate.mail.security.Actor;
import sbs.astrogate.mail.security.AuthService;
import sbs.astrogate.mail.security.RateLimiter;
import static sbs.astrogate.mail.api.ApiError.fail;

@Service
public class ConsoleMailboxService {
    private static final String CHANGE = "console.change";
    private static final String BINDING = """
            SELECT n.id, n.readonly, d.id AS domain_id
            FROM mail_node n JOIN mail_domain d ON d.node_id=n.id
            WHERE n.connection_ref='primary' AND d.name=?
            """;
    private static final Set<String> UNCERTAIN = Set.of("AGENT_OFFLINE_OR_TIMEOUT", "AGENT_RESPONSE_TOO_LARGE",
            "AGENT_RESULT_INVALID", "RESULT_TOO_LARGE", "OPERATION_UNCONFIRMED", "ROLLBACK_FAILED",
            "PREVIOUS_JOB_UNKNOWN", "PREVIOUS_JOB_RUNNING", "INTERNAL_ERROR");

    private final Store s;
    private final Jobs jobs;
    private final AgentClient agent;
    private final Crypto crypto;
    private final AuthService auth;
    private final Audit audit;
    private final RateLimiter rate;
    private final TransactionTemplate tx;

    public ConsoleMailboxService(Store s, Jobs jobs, AgentClient agent, Crypto crypto, AuthService auth,
                                 Audit audit, RateLimiter rate, PlatformTransactionManager manager) {
        this.s = s;
        this.jobs = jobs;
        this.agent = agent;
        this.crypto = crypto;
        this.auth = auth;
        this.audit = audit;
        this.rate = rate;
        this.tx = new TransactionTemplate(manager);
    }

    private record Node(UUID id, UUID domain) {}
    private record MailboxView(String address, String state, long quotaBytes, String groupName, boolean starred) {}

    private Node primary(boolean write, boolean lock) {
        var rows = s.db.queryForList(lock ? BINDING + " FOR NO KEY UPDATE OF n, d" : BINDING, ConsoleBatch.DOMAIN);
        if (rows.size() != 1) throw fail(409, "NODE_REQUIRED", "请将邮箱域名绑定至主邮件节点");
        var row = rows.getFirst();
        if (write && !Boolean.FALSE.equals(row.get("readonly"))) throw fail(409, "NODE_READ_ONLY", "主邮件节点处于只读模式");
        return new Node((UUID) row.get("id"), (UUID) row.get("domain_id"));
    }

    @PreAuthorize("hasAnyRole('Owner','MailAdmin','Operator','Auditor')")
    public Map<String, Object> list() {
        Actor actor = Actor.current();
        rate.check("console:list:" + actor.id(), 60, 60);
        Node node = primary(false, false);
        var mailboxes = liveList(node);
        var preferences = new HashMap<String, Map<String, Object>>();
        for (var row : s.db.queryForList("""
                SELECT address,group_name,starred FROM console_mailbox_preference WHERE admin_id=? AND node_id=?
                """, actor.id(), node.id())) {
            preferences.put((String) row.get("address"), row);
        }
        var items = new ArrayList<MailboxView>();
        for (var mailbox : mailboxes) {
            var pref = preferences.getOrDefault(mailbox.address(), Map.of());
            items.add(new MailboxView(mailbox.address(), mailbox.state(), mailbox.quotaBytes(),
                    (String) pref.get("group_name"), Boolean.TRUE.equals(pref.get("starred"))));
        }
        return Map.of("items", items);
    }

    private List<ConsoleBatch.Mailbox> liveList(Node node) {
        return ConsoleBatch.readResult(agent.call(node.id(), UUID.randomUUID().toString(), "console.list", Map.of()));
    }

    @PreAuthorize("hasAnyRole('Owner','MailAdmin')")
    public Map<String, Object> organize(InputStream input) {
        Actor actor = Actor.current();
        rate.check("console:organize:" + actor.id(), 45, 60);
        var body = ConsoleBatch.request(s.json, input);
        String action = body.path("action").textValue();
        if (action == null || !Set.of("star", "unstar", "group").contains(action)) throw ConsoleBatch.badFields();
        boolean grouping = action.equals("group");
        if (body.size() != (grouping ? 3 : 2) || (grouping && !body.path("group").isTextual())) throw ConsoleBatch.badFields();
        String group = grouping ? body.get("group").textValue().strip() : "";
        if (group.codePointCount(0, group.length()) > 32 || group.codePoints().anyMatch(c -> Character.isISOControl(c)
                || Character.getType(c) == Character.FORMAT || Character.getType(c) == Character.SURROGATE
                || Character.getType(c) == Character.LINE_SEPARATOR || Character.getType(c) == Character.PARAGRAPH_SEPARATOR))
            throw fail(400, "INVALID_GROUP", "分组名最多 32 个字符，不能包含控制字符");
        var addresses = ConsoleBatch.checkedAddresses(body.path("addresses"));
        Node node = primary(false, false);
        var missing = new HashSet<>(addresses);
        liveList(node).forEach(mailbox -> missing.remove(mailbox.address()));
        if (!missing.isEmpty()) throw fail(404, "MAILBOX_NOT_FOUND", "邮箱不存在，请刷新列表");
        tx.executeWithoutResult(status -> {
            // Each setting updates only its own column, even when two clients edit concurrently.
            s.db.update("""
                    INSERT INTO console_mailbox_preference(admin_id,node_id,address,group_name,starred)
                    SELECT ?,?,address,?,? FROM jsonb_array_elements_text(?::jsonb) AS requested(address)
                    ORDER BY address
                    ON CONFLICT(admin_id,node_id,address) DO UPDATE SET
                      group_name=CASE WHEN ? THEN EXCLUDED.group_name ELSE console_mailbox_preference.group_name END,
                      starred=CASE WHEN ? THEN console_mailbox_preference.starred ELSE EXCLUDED.starred END
                    """, actor.id(), node.id(), group.isEmpty() ? null : group, action.equals("star"),
                    s.encode(addresses), grouping, grouping);
            audit.add(actor.username(), "console.organize", node.id().toString(), "success",
                    Map.of("count", addresses.size(), "method", action));
        });
        return Map.of("count", addresses.size());
    }

    @PreAuthorize("hasAnyRole('Owner','MailAdmin')")
    public Map<String, Object> activity() {
        Actor actor = Actor.current();
        rate.check("console:activity:" + actor.id(), 12, 60);
        var node = primary(false, false);
        Set<String> ordered = new LinkedHashSet<>();
        try {
            var raw = agent.call(node.id(), UUID.randomUUID().toString(), "console.activity", Map.of());
            if (raw.size() != 1 || !(raw.get("addresses") instanceof List<?> addresses)) throw ConsolePreview.invalid();
            for (Object item : addresses) {
                if (!(item instanceof String value) || !ordered.add(ConsoleBatch.checkedAddress(s.json.valueToTree(value))))
                    throw ConsolePreview.invalid();
            }
        } catch (RuntimeException error) {
            var failure = previewError(error);
            audit.add(actor.username(), "console.activity", node.id().toString(), "failed", Map.of("errorCode",failure.code));
            throw failure;
        }
        audit.add(actor.username(), "console.activity", node.id().toString(), "success", Map.of("count",ordered.size()));
        return Map.of("addresses", List.copyOf(ordered));
    }

    @PreAuthorize("hasAnyRole('Owner','MailAdmin')")
    public Map<String, Object> preview(String method, InputStream input) {
        Actor actor = Actor.current();
        var request = ConsolePreview.parse(method, ConsoleBatch.request(s.json, input));
        boolean message = method.equals("console.message");
        if (!method.equals("console.recent")) auth.requireFresh();
        rate.check(method + ":" + actor.id(), message ? 10 : 30, 60);
        if (message) rate.check("console:message-hour:" + actor.id(), 60, 3600);
        Node node = primary(false, false);
        Map<String, Object> result;
        try {
            var raw = agent.call(node.id(), UUID.randomUUID().toString(), method, request.params());
            result = request.checked(raw);
        } catch (RuntimeException error) {
            // No agent payload, message identifiers, or unrecognized error strings in audit or HTTP errors.
            var failure = previewError(error);
            for (String address : request.addresses()) {
                audit.add(actor.username(), method, address, "failed", Map.of("count", 1, "errorCode", failure.code));
            }
            throw failure;
        }
        for (String address : request.addresses()) {
            audit.add(actor.username(), method, address, "success", Map.of("count", 1));
        }
        return result;
    }

    private static ApiError.Failure previewError(RuntimeException error) {
        if (error instanceof ApiError.Failure failure) {
            switch (failure.code) {
                case "MAILBOX_NOT_FOUND", "INVALID_MAILBOX_STATE" -> { return friendly(failure); }
                case "MESSAGE_NOT_FOUND" -> { return fail(404, failure.code, "邮件已移动或不存在，请刷新收件箱"); }
                case "INBOX_LIMIT_EXCEEDED" -> { return fail(409, failure.code, "收件箱超过预览限制"); }
                case "INBOX_RESULT_INVALID" -> { return ConsolePreview.invalid(); }
                default -> { }
            }
        }
        return fail(503, "INBOX_UNAVAILABLE", "暂时无法读取收件箱，请稍后重试");
    }

    @PreAuthorize("hasAnyRole('Owner','MailAdmin')")
    public Map<String, Object> change(String key, InputStream body) {
        Actor actor = Actor.current();
        Jobs.validateKey(key);
        rate.check("console:change:" + actor.id(), 30, 60);
        var batch = ConsoleBatch.read(s.json, body);
        if (!batch.action.equals("create")) auth.requireFresh();
        if (batch.addresses().size() > 10 && (batch.action.equals("create") || batch.action.equals("password"))) {
            rate.check("console:bulk-password:" + actor.id(), 6, 60);
        }
        Node node = primary(true, false);
        var params = batch.agentParams(crypto, actor.id(), key);
        UUID id = UUID.randomUUID();
        var summary = Map.<String, Object>of("count", batch.addresses().size(), "action", batch.action);

        // Commit a running task before dispatch. The worker never claims this synchronous RPC.
        // No request payload is persisted. Recovery marks interrupted tasks unknown, without retry.
        boolean reserved = tx.execute(status -> {
            String fingerprint = crypto.fingerprint(CHANGE + "\n" + node.id() + "\n" + s.canonical(params));
            int inserted = s.db.update("""
                    INSERT INTO task(id,actor_id,kind,node_id,idempotency_key,fingerprint,status,attempts,started_at)
                    VALUES(?,?,?,?,?,?,'running',1,now()) ON CONFLICT(actor_id,idempotency_key) DO NOTHING
                    """, id, actor.id(), CHANGE, node.id(), key, fingerprint);
            if (inserted == 0) return false;
            audit.add(actor.username(), CHANGE, id.toString(), "running",
                    Map.of("method", batch.action, "count", batch.addresses().size(), "taskId", id));
            return true;
        });
        if (!reserved) {
            var previous = jobs.existing(key, CHANGE, node.id(), params);
            if (previous == null) throw unknown();
            switch (String.valueOf(previous.get("status"))) {
                case "success" -> { return summary; }
                case "queued", "running" -> throw busy();
                case "failed" -> {
                    var task = s.one("SELECT error_code FROM task WHERE id=?", previous.get("id"));
                    throw friendly(fail(409, String.valueOf(task.get("error_code")), "上次操作失败，请检查任务记录"));
                }
                default -> throw unknown();
            }
        }

        try {
            tx.executeWithoutResult(status -> {
                // Serialize changes to this node until the confirmed mailbox states are committed.
                if (!node.equals(primary(true, true))) throw fail(409, "NODE_CHANGED", "邮件节点绑定已更改，请刷新后重试");
                lockMailboxes(node, batch);
                var result = agent.call(node.id(), id.toString(), CHANGE, params);
                for (var row : batch.confirmed(result)) {
                    sync(node, row);
                    audit.add(actor.username(), "console." + batch.action, row.address(), "success",
                            Map.of("taskId", id, "state", row.state(), "quotaBytes", row.quotaBytes()));
                }
                jobs.finish(id, "success", summary, null);
            });
            return summary;
        } catch (RuntimeException error) {
            var failure = error instanceof ApiError.Failure f ? f : unknown();
            boolean uncertain = UNCERTAIN.contains(failure.code);
            String state = uncertain ? "unknown" : "failed";
            tx.executeWithoutResult(status -> {
                jobs.finish(id, state, Map.of("automaticRetry", false, "reconciliationRequired", uncertain), failure.code);
                audit.add(actor.username(), CHANGE, id.toString(), state,
                        Map.of("method", batch.action, "taskId", id, "count", batch.addresses().size(), "errorCode", failure.code));
            });
            if (uncertain) throw unknown();
            throw friendly(failure);
        }
    }

    private void lockMailboxes(Node node, ConsoleBatch batch) {
        String addresses = s.encode(batch.addresses());
        var rows = s.db.queryForList("""
                SELECT node_id,domain_id FROM mailbox
                WHERE address IN (SELECT jsonb_array_elements_text(?::jsonb))
                ORDER BY address FOR UPDATE
                """, addresses);
        for (var row : rows) {
            if (!node.id().equals(row.get("node_id")) || !node.domain().equals(row.get("domain_id")))
                throw fail(409, "DOMAIN_MISMATCH", "邮箱归属与主节点不一致");
        }
        if (Boolean.TRUE.equals(s.db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM task t JOIN mailbox m ON m.id=t.entity_id
                WHERE t.status IN ('queued','running') AND m.address IN (SELECT jsonb_array_elements_text(?::jsonb)))
                """, Boolean.class, addresses))) throw busy();
        if (batch.action.equals("create") && Boolean.TRUE.equals(s.db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM mailbox_alias WHERE state IN ('pending','active')
                AND address IN (SELECT jsonb_array_elements_text(?::jsonb)))
                """, Boolean.class, addresses))) throw fail(409, "ADDRESS_EXISTS", "邮箱地址已被别名占用");
    }

    private void sync(Node node, ConsoleBatch.Mailbox row) {
        int changed = s.db.update("""
                INSERT INTO mailbox(id,node_id,domain_id,address,state,desired_state,quota_bytes,deleted_at)
                VALUES(?,?,?,?,?,?,?,CASE WHEN ?='deleted' THEN now() ELSE NULL END)
                ON CONFLICT(address) DO UPDATE SET state=EXCLUDED.state,desired_state=EXCLUDED.state,
                    quota_bytes=EXCLUDED.quota_bytes,deleted_at=EXCLUDED.deleted_at,updated_at=now()
                WHERE mailbox.node_id=EXCLUDED.node_id AND mailbox.domain_id=EXCLUDED.domain_id
                """, UUID.randomUUID(), node.id(), node.domain(), row.address(), row.state(), row.state(),
                row.quotaBytes(), row.state());
        if (changed != 1) throw unknown();
    }

    private static ApiError.Failure busy() {
        return fail(409, "OPERATION_IN_PROGRESS", "邮箱操作正在执行，请稍后刷新列表");
    }

    private static ApiError.Failure unknown() {
        return fail(503, "OPERATION_UNCONFIRMED", "操作结果尚未确认，请先刷新邮箱列表并核对任务记录，避免重复提交");
    }

    private static ApiError.Failure friendly(ApiError.Failure failure) {
        String code = failure.code;
        return switch (code) {
            case "ADDRESS_EXISTS" -> fail(409, code, "邮箱、已删除邮箱或别名已占用该地址");
            case "MAILDIR_EXISTS" -> fail(409, code, "邮箱目录已存在，请先核对历史邮箱");
            case "PLUS_ADDRESS_UNMAPPED" -> fail(409, code, "该地址需要在邮件节点预先配置 + 原样投递映射");
            case "MAILBOX_NOT_FOUND" -> fail(404, code, "邮箱不存在，请刷新列表");
            case "INVALID_MAILBOX_STATE" -> fail(409, code, "当前邮箱状态不允许此操作，请刷新列表");
            case "ALIAS_IN_USE" -> fail(409, code, "邮箱仍有别名指向，请先解除关联");
            case "ACCOUNT_STORE_BUSY" -> fail(409, code, "邮箱数据正在更新，请稍后重试");
            case "ACCOUNT_STATE_INVALID", "ACCOUNT_MAPPING_MISMATCH" -> fail(409, code, "节点邮箱配置不一致，请先核对邮箱数据");
            case "NODE_READ_ONLY", "AGENT_READ_ONLY" -> fail(409, code, "主邮件节点处于只读模式");
            case "OPERATION_IN_PROGRESS" -> busy();
            default -> failure;
        };
    }
}
