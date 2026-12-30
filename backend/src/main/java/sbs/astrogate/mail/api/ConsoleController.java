package sbs.astrogate.mail.api;

import java.io.InputStream;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import sbs.astrogate.mail.service.ConsoleMailboxService;

@RestController
@RequestMapping("/api/v1/console")
@PreAuthorize("hasAnyRole('Owner','MailAdmin')")
public class ConsoleController {
    private final ConsoleMailboxService mail;

    public ConsoleController(ConsoleMailboxService mail) {
        this.mail = mail;
    }

    @GetMapping("/mailboxes")
    @PreAuthorize("hasAnyRole('Owner','MailAdmin','Operator','Auditor')")
    public Map<String, Object> list() {
        return mail.list();
    }

    @PostMapping(value = "/mailboxes/change", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> change(@RequestHeader(name = "Idempotency-Key", required = false) String key,
                                     InputStream body) {
        return mail.change(key, body);
    }

    @PostMapping(value = "/mailboxes/organize", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> organize(InputStream body) {
        return mail.organize(body);
    }

    @GetMapping("/activity")
    public Map<String, Object> activity() {
        return mail.activity();
    }

    @PostMapping(value = "/recent", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> recent(InputStream body) {
        return mail.preview("console.recent", body);
    }

    @PostMapping(value = "/inbox", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> inbox(InputStream body) {
        return mail.preview("console.inbox", body);
    }

    @PostMapping(value = "/message", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> message(InputStream body) {
        return mail.preview("console.message", body);
    }
}
