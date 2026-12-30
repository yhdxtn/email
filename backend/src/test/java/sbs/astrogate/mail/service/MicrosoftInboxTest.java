package sbs.astrogate.mail.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import sbs.astrogate.mail.api.ApiError;
import sbs.astrogate.mail.core.Crypto;
import sbs.astrogate.mail.security.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MicrosoftInboxTest {
    final ObjectMapper json=new ObjectMapper();
    final Crypto c=new Crypto(Crypto.random(32));
    final JdbcTemplate db=mock(JdbcTemplate.class);
    final MicrosoftGraph graph=mock(MicrosoftGraph.class);
    final MicrosoftDirectory directory=mock(MicrosoftDirectory.class);
    final UUID owner=UUID.randomUUID(),client=UUID.randomUUID();
    final String email="company@example.org";
    final MicrosoftDirectory.Listing accounts=new MicrosoftDirectory.Listing(List.of(
        new MicrosoftDirectory.Entry("8",email,true,0L,0L,false,false,null),
        new MicrosoftDirectory.Entry("9","archived@example.org",false,0L,0L,false,true,null)),List.of());
    MicrosoftInboxService service;
    void login(){
        var actor=new Actor(owner,"unit","Owner",UUID.randomUUID());
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(actor,null,List.of()));
    }
    @BeforeEach void setUp()throws Exception{
        login();
        when(db.queryForList(startsWith("SELECT client_id,"))).thenReturn(List.of(Map.of("client_id",client,"secret_cipher",c.seal("ms-app:"+client,"only-a-fixture"))));
        when(directory.list()).thenReturn(accounts);
        service=new MicrosoftInboxService(new Store(db,json),directory,graph,c,mock(Audit.class),mock(RateLimiter.class),mock(AuthService.class));
    }
    @AfterEach void done(){SecurityContextHolder.clearContext();service.close();}
    Map<String,String> params(){
        var url=URI.create(service.start("8"));
        assertEquals("login.microsoftonline.com",url.getHost());
        Map<String,String> fields=new HashMap<>();
        for(String x:url.getRawQuery().split("&")){var v=x.split("=",2);fields.put(v[0],URLDecoder.decode(v[1],StandardCharsets.UTF_8));}
        assertEquals("fragment",fields.get("response_mode"));
        assertEquals("S256",fields.get("code_challenge_method"));
        assertEquals(email,fields.get("login_hint"));
        assertFalse(fields.containsKey("prompt"));
        assertFalse(fields.containsKey("client_secret"));
        assertTrue(fields.get("scope").endsWith("/Mail.ReadBasic"));
        return fields;
    }
    @Test void blockedWithoutConsent(){
        var r=service.recent(List.of("8","9","10"));
        assertTrue(((List<?>)r.get("items")).stream().allMatch(v->"unlinked".equals(((MicrosoftInboxService.Result)v).status())));
        assertThrows(ApiError.Failure.class,()->service.start("9"));
        assertThrows(IllegalArgumentException.class,()->service.recent(List.of("8","8")));
        verifyNoInteractions(graph);
    }
    @Test void sessionBound(){
        String state=params().get("state");login();
        assertThrows(ApiError.Failure.class,()->service.finish(state,"opaque-fixture"));
        verifyNoInteractions(graph);
    }
    @Test void wrongMailboxBlockedAndCodeCannotReplay(){
        String state=params().get("state");
        when(graph.exchange(any())).thenReturn(json.valueToTree(Map.of("access_token","fixture","refresh_token","r")));
        when(graph.identity(anyString())).thenReturn(json.valueToTree(Map.of("id","test","mail","other@example.org")));
        assertEquals("ACCOUNT_MISMATCH",assertThrows(ApiError.Failure.class,()->service.finish(state,"dummy")).code);
        assertEquals("AUTH_EXPIRED",assertThrows(ApiError.Failure.class,()->service.finish(state,"dummy")).code);
        verify(graph,never()).headers(anyString(),anyInt());
    }
    @Test void linkedReadsOnlyAuthorizedRowsAndUsesEncryptedGrant(){
        var fields=params();String state=fields.get("state");
        UUID grant=UUID.randomUUID();
        when(graph.exchange(any())).thenAnswer(inv->{
            Map<String,String> form=inv.getArgument(0);
            assertEquals(fields.get("code_challenge"),Base64.getUrlEncoder().withoutPadding().encodeToString(Crypto.hash(form.get("code_verifier").getBytes(StandardCharsets.US_ASCII))));
            return json.valueToTree(Map.of("access_token","fixture","refresh_token","consent-fixture","expires_in",3600));
        });
        when(graph.identity(anyString())).thenReturn(json.valueToTree(Map.of("id","test","mail",email.toUpperCase(Locale.ROOT))));
        var headers=json.valueToTree(Map.of("value",List.of(Map.of("subject","Weekly meeting","receivedDateTime","2026-12-22T12:12:00Z",
             "isRead",false,"from",Map.of("emailAddress",Map.of("address","team@example.org"))))));
        when(graph.headers("fixture",1)).thenReturn(headers);
        service.finish(state,"dummy");
        var call=mockingDetails(db).getInvocations().stream().filter(i->i.getMethod().getName().equals("update")).findFirst().orElseThrow();
        var args=call.getArguments();assertEquals(owner,args[1]);assertEquals(8L,args[2]);assertEquals(client,args[3]);
        grant=(UUID)args[5];assertTrue(args[7].toString().startsWith("v1:k1:"));
        String purpose="ms-consent:"+owner+":8:"+client+":"+grant+":"+args[4]+":"+args[6];
        assertEquals("consent-fixture",c.open(purpose,args[7].toString()));
        when(db.queryForList(startsWith("SELECT grant_id"),eq(owner),eq(8L),eq(client),eq(args[4]))).thenReturn(List.of(
           Map.of("grant_id",grant,"account_key",args[4],"graph_user_key",args[6],"refresh_cipher",args[7])));
        String response=json.valueToTree(service.recent(List.of("8","9"))).toString();
        assertTrue(response.contains("Weekly meeting"));assertTrue(response.contains("unlinked"));assertFalse(response.contains("fixture"));
        verify(graph,times(2)).headers("fixture",1);verify(graph,times(1)).exchange(any());
    }
}
