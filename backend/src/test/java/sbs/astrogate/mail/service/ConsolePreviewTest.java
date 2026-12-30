package sbs.astrogate.mail.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.junit.jupiter.api.Test;
import sbs.astrogate.mail.api.ApiError;
import static org.junit.jupiter.api.Assertions.*;

class ConsolePreviewTest {
    private static final String ADDRESS = "office@astrogate.sbs";
    private static final String ID = "bd".repeat(32);
    private final ObjectMapper json = new ObjectMapper();

    private ConsolePreview request(String method, Map<String, ?> fields) {
        return ConsolePreview.parse("console." + method, json.valueToTree(fields));
    }

    private Map<String, Object> summary() {
        return new HashMap<>(Map.of("id", ID, "sender", "meeting@example.org", "subject", "项目进度",
                "receivedAt", 1766500000000L, "unread", true, "protected", false));
    }

    @Test void nodeProtectionAndLocalScreeningBothRemoveTheEntirePreview() {
        var message = request("message", Map.of("address", ADDRESS, "id", ID));
        for (String field : List.of("protected", "sender", "subject", "text", "format", "link", "digit", "split")) {
            var item = summary();
            String text = "会议纪要";
            switch (field) {
                case "protected" -> item.put("protected", true);
                case "sender" -> item.put("sender", "security@example.org");
                case "subject" -> item.put("subject", "验证邮件");
                case "text" -> text = "sample １１ ２２ ３３";
                case "format" -> text = "word\u200bword";
                case "link" -> text = "https://example.org/signin";
                case "digit" -> text = "sample １";
                case "split" -> text = "验 证";
            }
            var result = json.valueToTree(message.checked(Map.of("item", item, "text", text)));
            assertTrue(result.get("item").get("protected").booleanValue());
            assertEquals("内容已保护", result.get("item").get("subject").textValue());
            assertEquals("", result.get("item").get("sender").textValue());
            assertEquals("", result.get("text").textValue());
        }
    }

    @Test void failClosedOnWrongAddressesIdsTypesExtraFieldsAndOversizePages() {
        var recent = request("recent", Map.of("addresses", List.of(ADDRESS)));
        var empty = new HashMap<String, Object>();
        empty.put("address", ADDRESS);
        empty.put("latest", null);
        assertEquals(Map.of("items", List.of(empty)), recent.checked(Map.of("items", List.of(empty))));
        assertThrows(ApiError.Failure.class, () -> recent.checked(Map.of("items", List.of())));
        assertThrows(ApiError.Failure.class, () -> recent.checked(Map.of("items", List.of(
                Map.of("address", "other@astrogate.sbs", "latest", summary())))));
        var message = request("message", Map.of("address", ADDRESS, "id", ID));
        for (var changed : Map.of("id", "0".repeat(64), "protected", "false", "receivedAt", 1.5,
                "text", "extra", "subject", "文".repeat(161)).entrySet()) {
            var invalid = summary();
            invalid.put(changed.getKey(), changed.getValue());
            assertThrows(ApiError.Failure.class, () -> message.checked(Map.of("item", invalid, "text", "")));
        }
        var inbox = request("inbox", Map.of("address", ADDRESS, "offset", 0));
        assertThrows(ApiError.Failure.class,
                () -> inbox.checked(Map.of("items", Collections.nCopies(21, summary()), "more", true)));
        assertEquals(Map.of("items", List.of(summary()), "more", false),
                inbox.checked(Map.of("items", List.of(summary()), "more", false)));
    }

    @Test void onlyExplicitReadMethodsAndManagedAddressesAreAccepted() {
        assertThrows(ApiError.Failure.class, () -> request("change", Map.of("address", ADDRESS, "id", ID)));
        assertThrows(ApiError.Failure.class, () -> request("inbox", Map.of("address", ADDRESS, "offset", 1.5)));
        assertThrows(ApiError.Failure.class, () -> request("inbox", Map.of("address", ADDRESS, "offset", 10001)));
        assertThrows(ApiError.Failure.class, () -> request("message", Map.of("address", ADDRESS, "id", "short")));
        assertThrows(ApiError.Failure.class, () -> request("recent", Map.of("addresses", List.of("other@example.com"))));
        assertThrows(ApiError.Failure.class, () -> request("recent", Map.of("addresses", List.of(ADDRESS, ADDRESS))));
    }
}
