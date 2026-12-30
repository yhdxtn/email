package sbs.astrogate.mail.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import sbs.astrogate.mail.api.ApiError;
import sbs.astrogate.mail.api.ConsoleController;
import sbs.astrogate.mail.core.Crypto;
import sbs.astrogate.mail.security.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ConsoleMailboxTest {
    private static final String ADDRESS = "example@astrogate.sbs";
    private static final String KEY = "console-unit-test";
    private static final String CREATE = """
            {"action":"create","items":[{"address":"example@astrogate.sbs","password":"unit-fixture","quotaBytes":1048576}]}
            """;
    private static final String DELETE = """
            {"action":"delete","items":[{"address":"example@astrogate.sbs"}]}
            """;
    private final UUID node = UUID.randomUUID();
    private final ObjectMapper json = new ObjectMapper();
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final AuthService auth = mock(AuthService.class);
    private final AgentClient agent = mock(AgentClient.class);
    private final RateLimiter rate = mock(RateLimiter.class);
    private final Store store = new Store(db, json);
    private final Crypto crypto = new Crypto(Crypto.random(32));
    private final Audit audit = new Audit(store);
    private ConsoleMailboxService service;

    private static InputStream input(String value) {
        return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
    }

    private static void login(String role) {
        Actor actor = new Actor(UUID.randomUUID(), "unit", role, UUID.randomUUID());
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                actor, null, List.of(new SimpleGrantedAuthority("ROLE_" + role))));
    }

    @BeforeEach void setup() {
        login("Owner");
        var manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        service = new ConsoleMailboxService(store, new Jobs(store, crypto, audit), agent, crypto,
                auth, audit, rate, manager);
        var binding = Map.<String, Object>of("id", node, "domain_id", UUID.randomUUID(), "readonly", false);
        when(db.queryForList(contains("FROM mail_node"), eq("astrogate.sbs"))).thenReturn(List.of(binding));
        when(db.update(startsWith("INSERT INTO mailbox("), any(Object[].class))).thenReturn(1);
    }

    @AfterEach void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test void rejectsUnexpectedFieldsAndUnsafeValues() {
        for (String invalid : List.of(
                CREATE.replace("1048576", "1"), CREATE.replace("1048576", "1048576.0"),
                CREATE.replace("1048576", "\"1048576\""), CREATE.replace("unit-fixture", "short"),
                CREATE.replace("unit-fixture", "密".repeat(25)), CREATE.replace("unit-fixture", " ".repeat(10)),
                CREATE.replace("astrogate.sbs", "example.org"), CREATE.replace("example@", "a..b@"),
                CREATE.replace("create", "password"), CREATE.replace("create", "quota"),
                CREATE.replace("\"action\"", "\"action\":\"delete\",\"action\""),
                DELETE.replace("\"address\"", "\"password\":null,\"address\""),
                DELETE.replace("delete", "purge"), DELETE + " {}", "{}", "null")) {
            var failure = assertThrows(ApiError.Failure.class, () -> ConsoleBatch.read(json, input(invalid)));
            assertEquals(400, failure.status);
        }
        var duplicate = store.encode(Map.of("action", "disable", "items", Collections.nCopies(2, Map.of("address", ADDRESS))));
        assertEquals("DUPLICATE_ADDRESS", assertThrows(ApiError.Failure.class,
                () -> ConsoleBatch.read(json, input(duplicate))).code);
        var oversized = store.encode(Map.of("action", "disable", "items", Collections.nCopies(51, Map.of("address", ADDRESS))));
        assertEquals("INVALID_BATCH_SIZE", assertThrows(ApiError.Failure.class,
                () -> ConsoleBatch.read(json, input(oversized))).code);
    }

    @Test void createHashesBeforeDispatchAndReusesOnlyMatchingRequests() throws Exception {
        var stored = new AtomicReference<Map<String, Object>>();
        when(db.update(startsWith("INSERT INTO task("), any(Object[].class))).thenAnswer(call -> {
            if (stored.get() != null) return 0;
            stored.set(Map.of("id", call.getArgument(1), "status", "success", "fingerprint", call.getArgument(6)));
            return 1;
        });
        when(db.queryForList(startsWith("SELECT id,status,fingerprint"), any(UUID.class), eq(KEY)))
                .thenAnswer(call -> List.of(stored.get()));
        when(agent.call(eq(node), anyString(), eq("console.change"), anyMap())).thenAnswer(call -> {
            var params = json.valueToTree(call.getArgument(3, Map.class));
            var item = params.path("items").get(0);
            assertFalse(item.has("password"));
            assertTrue(item.path("passwordHash").textValue().startsWith("{SHA512-CRYPT}$6$rounds=100000$"));
            return Map.of("action", "create", "count", 1, "items", List.of(Map.of(
                    "state", "active", "address", ADDRESS, "quotaBytes", 1048576)));
        });
        var mvc = MockMvcBuilders.standaloneSetup(new ConsoleController(service)).setControllerAdvice(new ApiError()).build();
        for (int i = 0; i < 2; i++) {
            mvc.perform(post("/api/v1/console/mailboxes/change").contentType("application/json")
                            .header("Idempotency-Key", KEY).content(CREATE))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.action").value("create"))
                    .andExpect(jsonPath("$.count").value(1)).andExpect(jsonPath("$.items").doesNotExist());
        }
        var failure = assertThrows(ApiError.Failure.class, () -> service.change(KEY, input(DELETE)));
        assertEquals("IDEMPOTENCY_CONFLICT", failure.code);
        verify(auth, times(1)).requireFresh(); // Only the delete attempt.
        verify(agent, times(1)).call(eq(node), anyString(), eq("console.change"), anyMap());
        String databaseWrites = mockingDetails(db).getInvocations().toString();
        assertFalse(databaseWrites.contains("unit-fixture"));
        assertFalse(databaseWrites.contains("SHA512-CRYPT"));
    }

    @Test void invalidKeyStaleReauthAndReadOnlyNodeFailBeforeDispatch() {
        assertEquals("IDEMPOTENCY_KEY_REQUIRED", assertThrows(ApiError.Failure.class,
                () -> service.change(null, input(CREATE))).code);
        doThrow(ApiError.fail(403, "REAUTH_REQUIRED", "expired")).when(auth).requireFresh();
        assertEquals("REAUTH_REQUIRED", assertThrows(ApiError.Failure.class,
                () -> service.change(KEY, input(DELETE))).code);
        when(db.queryForList(contains("FROM mail_node"), eq("astrogate.sbs")))
                .thenReturn(List.of(Map.of("readonly", true)));
        assertEquals("NODE_READ_ONLY", assertThrows(ApiError.Failure.class,
                () -> service.change(KEY, input(CREATE))).code);
        verifyNoInteractions(agent);
    }

    @Test void mismatchedAgentResultCannotBeAppliedOrReportedAsSuccess() {
        when(db.update(startsWith("INSERT INTO task("), any(Object[].class))).thenReturn(1);
        when(agent.call(eq(node), anyString(), eq("console.change"), anyMap())).thenReturn(Map.of(
                "action", "delete", "count", 1, "items", List.of(Map.of(
                "address", ADDRESS, "state", "active", "quotaBytes", 1048576))));
        assertEquals("OPERATION_UNCONFIRMED", assertThrows(ApiError.Failure.class,
                () -> service.change(KEY, input(DELETE))).code);
        verify(db, never()).update(startsWith("INSERT INTO mailbox("), any(Object[].class));
        verify(db).update(startsWith("UPDATE task"), eq("unknown"), anyString(), eq("AGENT_RESULT_INVALID"), any(UUID.class));
    }

    @Test void listWhitelistsAgentFieldsAndValidatesDomain() {
        when(agent.call(eq(node), anyString(), eq("console.list"), eq(Map.of()))).thenReturn(Map.of("items", List.of(
                Map.of("address", ADDRESS, "state", "disabled", "quotaBytes", 1048576, "passwordHash", "hidden"))));
        var list = json.valueToTree(service.list()).get("items");
        assertEquals(5, list.get(0).size());
        assertTrue(list.get(0).get("groupName").isNull());
        assertFalse(list.get(0).get("starred").booleanValue());
        assertEquals(ADDRESS, list.get(0).get("address").textValue());
        assertThrows(ApiError.Failure.class, () -> ConsoleBatch.readResult(Map.of("items", List.of(
                Map.of("address", "bad@example.org", "state", "disabled", "quotaBytes", 1048576)))));
    }

    @Test void perAdminGroupingIsBoundToLiveMailboxesAndRespectsOtherSettings() {
        when(agent.call(eq(node), anyString(), eq("console.list"), eq(Map.of()))).thenReturn(Map.of("items", List.of(
                Map.of("address", ADDRESS, "state", "active", "quotaBytes", 1048576))));
        UUID admin = Actor.current().id();
        String request = store.encode(Map.of("addresses", List.of(ADDRESS), "action", "group", "group", " 采购 "));
        assertEquals(Map.of("count", 1), service.organize(input(request)));
        verify(db).update(startsWith("INSERT INTO console_mailbox_preference"), eq(admin), eq(node), eq("采购"),
                eq(false), eq(store.encode(List.of(ADDRESS))), eq(true), eq(true));
        when(db.queryForList(contains("FROM console_mailbox_preference"), eq(admin), eq(node)))
                .thenReturn(List.of(Map.of("address", ADDRESS, "group_name", "采购", "starred", true)));
        var view = json.valueToTree(service.list()).path("items").get(0);
        assertEquals("采购", view.path("groupName").textValue());
        assertTrue(view.path("starred").booleanValue());
        login("MailAdmin");
        var other = json.valueToTree(service.list()).path("items").get(0);
        assertTrue(other.path("groupName").isNull());
        assertFalse(other.path("starred").booleanValue());
        assertEquals("MAILBOX_NOT_FOUND", assertThrows(ApiError.Failure.class,
                () -> service.organize(input(request.replace("example@", "missing@")))).code);
        assertEquals("INVALID_GROUP", assertThrows(ApiError.Failure.class,
                () -> service.organize(input(request.replace("采购", "x".repeat(33))))).code);
    }

    @Test void previewsEnforceFreshAuthRateLimitsAndContentFreeAudits() {
        String id = "ab".repeat(32);
        String request = store.encode(Map.of("address", ADDRESS, "id", id));
        Map<String,Object> summary = Map.of("id", id, "sender", "office@example.org", "subject", "Weekly meeting",
                "receivedAt", 1766500000000L, "unread", true, "protected", false);
        when(agent.call(eq(node), anyString(), eq("console.message"), eq(Map.of("address", ADDRESS, "id", id))))
                .thenReturn(Map.of("item", summary, "text", "Room B"));
        assertEquals("Room B", service.preview("console.message", input(request)).get("text"));
        verify(auth).requireFresh();
        verify(rate).check("console.message:" + Actor.current().id(), 10, 60);
        verify(rate).check("console:message-hour:" + Actor.current().id(), 60, 3600);
        String invocations = mockingDetails(db).getInvocations().toString();
        assertTrue(invocations.contains("console.message"));
        for (String sensitive : List.of(id, "Weekly meeting", "Room B", "office@example.org")) {
            assertFalse(invocations.contains(sensitive));
        }
        doThrow(ApiError.fail(403, "REAUTH_REQUIRED", "expired")).when(auth).requireFresh();
        assertThrows(ApiError.Failure.class, () -> service.preview("console.message", input(request)));
        assertThrows(ApiError.Failure.class, () -> service.preview("console.inbox",
                input(store.encode(Map.of("address", ADDRESS, "offset", 0)))));
        when(agent.call(eq(node), anyString(), eq("console.recent"), anyMap()))
                .thenReturn(Map.of("items", List.of(Map.of("address", ADDRESS, "latest", summary))));
        service.preview("console.recent", input(store.encode(Map.of("addresses", List.of(ADDRESS)))));
        verify(agent, times(2)).call(any(), anyString(), anyString(), anyMap());
    }

    @TestConfiguration
    @EnableMethodSecurity
    static class MethodSecurity {}

    @Test void readerAndWriterRolesAreSeparated() {
        try (var context = new AnnotationConfigApplicationContext()) {
            var target = mock(ConsoleMailboxService.class);
            context.register(MethodSecurity.class);
            context.registerBean(ConsoleController.class, () -> new ConsoleController(target));
            context.refresh();
            var api = context.getBean(ConsoleController.class);
            for (String role : List.of("Owner", "MailAdmin", "Operator", "Auditor", "DnsAdmin", "WebsiteUserAdmin")) {
                login(role);
                if (Set.of("Owner", "MailAdmin", "Operator", "Auditor").contains(role)) api.list();
                else assertThrows(AccessDeniedException.class, api::list);
                if (Set.of("Owner", "MailAdmin").contains(role)) {
                    api.change(KEY, input(DELETE));
                    api.organize(input("{}"));
                    api.inbox(input("{}"));
                    api.message(input("{}"));
                    api.recent(input("{}"));
                } else {
                    assertThrows(AccessDeniedException.class, () -> api.change(KEY, input(DELETE)));
                    assertThrows(AccessDeniedException.class, () -> api.organize(input("{}")));
                    assertThrows(AccessDeniedException.class, () -> api.inbox(input("{}")));
                    assertThrows(AccessDeniedException.class, () -> api.message(input("{}")));
                    assertThrows(AccessDeniedException.class, () -> api.recent(input("{}")));
                }
            }
        }
    }
}
