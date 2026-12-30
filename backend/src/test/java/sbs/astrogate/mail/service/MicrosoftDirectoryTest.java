package sbs.astrogate.mail.service;

import org.junit.jupiter.api.Test;
import sbs.astrogate.mail.api.ApiError;
import static org.junit.jupiter.api.Assertions.*;

class MicrosoftDirectoryTest {
    @Test void preservesConnectionSafeguards() {
        String url = MicrosoftDirectory.jdbcUrl("db.example.test", "3307", "mail_test");
        assertTrue(url.startsWith("jdbc:mysql://db.example.test:3307/mail_test?sslMode=VERIFY_IDENTITY&"));
        assertTrue(url.contains("allowLoadLocalInfile=false"));
        assertTrue(url.contains("allowMultiQueries=false"));
    }

    @Test void rejectsInvalidEndpointsBeforeOpeningAConnection() {
        for (String host : new String[]{"", "user@host", "db/other", "host,other", "db?sslMode=DISABLED"})
            assertThrows(ApiError.Failure.class, () -> MicrosoftDirectory.jdbcUrl(host, "3306", "mail_test"));
        for (String port : new String[]{"0", "65536", "3306/db", "abc"})
            assertThrows(ApiError.Failure.class, () -> MicrosoftDirectory.jdbcUrl("db.example.test", port, "mail_test"));
        assertThrows(ApiError.Failure.class,
                () -> MicrosoftDirectory.jdbcUrl("db.example.test", "3306", "mail?sslMode=DISABLED"));
    }
}
