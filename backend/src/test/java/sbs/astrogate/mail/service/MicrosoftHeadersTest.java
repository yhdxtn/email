package sbs.astrogate.mail.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import sbs.astrogate.mail.api.ApiError;
import static org.junit.jupiter.api.Assertions.*;

class MicrosoftHeadersTest {
    private final ObjectMapper json = new ObjectMapper();

    private ObjectNode ordinary(String subject) {
        var row = json.createObjectNode().put("subject", subject).put("receivedDateTime", "2025-04-16T16:30:25.1234567+08:00")
                .put("isRead", false).put("id", "untrusted-provider-id").put("bodyPreview", "excluded body")
                .put("webLink", "https://example.invalid/not-for-display");
        row.putObject("from").putObject("emailAddress").put("name", "Jane Doe").put("address", "Jane@example.org");
        return row;
    }

    private ObjectNode page(JsonNode... rows) {
        var page = json.createObjectNode().put("@odata.nextLink", "https://example.invalid/next");
        var list = page.putArray("value");
        for (var row : rows) list.add(row);
        return page;
    }

    private static void protectedRow(Map<String, Object> item) {
        assertEquals(Set.of("id", "sender", "subject", "receivedAt", "unread", "protected"), item.keySet());
        assertEquals(true, item.get("protected"));
        assertEquals("内容已保护", item.get("subject"));
        assertEquals("", item.get("sender"));
        assertTrue(item.get("id").toString().matches("[0-9a-f]{64}"));
    }

    @Test void businessHeadersAreWhitelistedOrderedBoundedAndEphemeral() {
        var raw = page(ordinary("项目进度与会议安排"), ordinary("Weekly team meeting").put("isRead", true));
        var results = MicrosoftHeaders.parse(raw, 2);
        assertEquals(2, results.size());
        assertEquals("项目进度与会议安排", results.getFirst().get("subject"));
        assertEquals("Weekly team meeting", results.getLast().get("subject"));
        assertEquals(true, results.getFirst().get("unread"));
        assertEquals(false, results.getLast().get("unread"));
        for (var row : results) {
            assertEquals(Set.of("id", "sender", "subject", "receivedAt", "unread", "protected"), row.keySet());
            assertEquals(false, row.get("protected"));
            assertEquals("jane@example.org", row.get("sender"));
            assertEquals(Instant.parse("2025-04-16T08:30:25.123Z").toEpochMilli(), row.get("receivedAt"));
            assertTrue(row.get("id").toString().matches("[a-f0-9]{64}"));
        }
        var one = MicrosoftHeaders.parse(raw, 1);
        assertEquals(1, one.size());
        assertNotEquals(one.getFirst().get("id"), results.getFirst().get("id"));
        assertNotEquals(results.getFirst().get("id"), results.getLast().get("id"));
        assertTrue(MicrosoftHeaders.parse(page(), 10).isEmpty());
        assertTrue(MicrosoftHeaders.parse(raw, 0).isEmpty());
        assertTrue(MicrosoftHeaders.parse(raw, -1).isEmpty());
        assertEquals(20, MicrosoftHeaders.parse(page(Collections.nCopies(30, ordinary("会议")).toArray(JsonNode[]::new)),
                Integer.MAX_VALUE).size());
    }

    @Test void authenticationAndLinksAreSuppressedAcrossLanguagesAndEncodings() {
        for (String subject : List.of("请查收验 证 码", "動態碼", "パスワード", "로그인 안내", "رمز الدخول",
                "Ваш пароль", "Código de acceso", "Mot de passe", "Bestätigung", "Your sign-in link",
                "p a s s w o r d", "O.T.P.", "工单 １２３", "A B C D", "ABCD", "xYz!Sample", "confidential notice",
                "a\u200bb", "政策更新 https://example.invalid", "example.invalid", "点击 <a>", "=?UTF-8?B?sample?=",
                "复核 %2F", "发送到 jane@example.org", "s".repeat(161))) {
            protectedRow(MicrosoftHeaders.parse(page(ordinary(subject)), 1).getFirst());
        }
        for (String sender : List.of("security@example.org", "no-reply@example.org", "malformed", "a\nb@example.org")) {
            var row = ordinary("Meeting");
            ((ObjectNode) row.path("from").path("emailAddress")).put("address", sender);
            protectedRow(MicrosoftHeaders.parse(page(row), 1).getFirst());
        }
        var named = ordinary("Notice");
        ((ObjectNode) named.path("from").path("emailAddress")).put("name", "Account verification");
        protectedRow(MicrosoftHeaders.parse(page(named), 1).getFirst());
    }

    @Test void malformedItemsCannotLeakDataOrBreakTheRestOfThePage() {
        var malformed = ordinary("do not expose").put("receivedDateTime", "untrusted-date");
        var rows = MicrosoftHeaders.parse(page(malformed, json.nullNode(), json.createArrayNode(), json.createObjectNode(),
                ordinary("Notice").putNull("subject"), ordinary("Notice").put("isRead", "true"),
                ordinary("Notice").putNull("from"), ordinary("Office hours")), 20);
        assertEquals(8, rows.size());
        for (var item : rows.subList(0, 7)) protectedRow(item);
        assertEquals(0L, rows.getFirst().get("receivedAt"));
        assertEquals("Office hours", rows.getLast().get("subject"));
    }

    @Test void invalidEnvelopesFailWithOnlyAnApplicationError() {
        for (var raw : Arrays.asList(null, json.nullNode(), json.createArrayNode(), json.createObjectNode(),
                json.createObjectNode().put("value", "untrusted"), page().put("error", "untrusted"))) {
            var failure = assertThrows(ApiError.Failure.class, () -> MicrosoftHeaders.parse(raw, 1));
            assertEquals(502, failure.status);
            assertEquals("MICROSOFT_RESPONSE_INVALID", failure.code);
            assertFalse(failure.getMessage().contains("untrusted"));
            assertNull(failure.getCause());
        }
    }
}
