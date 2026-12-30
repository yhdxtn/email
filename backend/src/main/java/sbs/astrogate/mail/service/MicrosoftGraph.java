package sbs.astrogate.mail.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

@Service
public class MicrosoftGraph {
    static final String LOGIN="https://login.microsoftonline.com/consumers/oauth2/v2.0/";
    static final String GRAPH="https://graph.microsoft.com/v1.0/me";
    static final String SCOPE="offline_access https://graph.microsoft.com/User.Read https://graph.microsoft.com/Mail.ReadBasic";
    static final class Problem extends RuntimeException {
        final String status;
        Problem(String status){super("Microsoft connection unavailable");this.status=status;}
    }
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4))
        .followRedirects(HttpClient.Redirect.NEVER).build();
    private final ObjectMapper mapper;
    public MicrosoftGraph(ObjectMapper mapper){this.mapper=mapper;}

    static String form(Map<String,String> values){
        return values.entrySet().stream().map(e->e.getKey()+"="+URLEncoder.encode(e.getValue(),StandardCharsets.UTF_8))
            .collect(Collectors.joining("&"));
    }
    // No raw Graph responses, query parameters, or error descriptions in exceptions or logs.
    private JsonNode call(String path,String bearer,Map<String,String> tokenForm){
        boolean grant=tokenForm!=null;
        try{
            var b=HttpRequest.newBuilder(URI.create(grant?LOGIN+"token":GRAPH+path))
                .timeout(Duration.ofSeconds(8)).header("Accept","application/json");
            if(grant)b.header("Content-Type","application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form(tokenForm)));
            else b.header("Authorization","Bearer "+bearer).GET();
            var response=http.send(b.build(),HttpResponse.BodyHandlers.ofInputStream());
            try(var in=response.body()){
                int code=response.statusCode();
                if(code==429)throw new Problem("throttled");
                if(!grant&&(code==401||code==403))throw new Problem("reauth");
                var content=in.readNBytes(262145);
                if(content.length>262144)throw new Problem("unavailable");
                JsonNode j=mapper.readTree(content);
                if(j==null||!j.isObject())throw new Problem("unavailable");
                if(code!=200){
                    if(grant){
                        String reason=j.path("error").asText("");
                        if(Set.of("invalid_grant","interaction_required","consent_required").contains(reason))throw new Problem("reauth");
                        if(Set.of("invalid_client","unauthorized_client","invalid_scope").contains(reason))throw new Problem("app");
                    }
                    throw new Problem("unavailable");
                }
                return j;
            }
        }catch(Problem e){throw e;}
        catch(InterruptedException e){Thread.currentThread().interrupt();throw new Problem("unavailable");}
        catch(Exception e){throw new Problem("unavailable");}
    }
    JsonNode exchange(Map<String,String> values){
        JsonNode j=call("",null,values);
        if(!j.path("token_type").asText("").equalsIgnoreCase("Bearer")||j.path("access_token").asText("").isBlank())
            throw new Problem("unavailable");
        return j;
    }
    JsonNode identity(String bearer){return call("?$select=id,mail,userPrincipalName",bearer,null);}
    JsonNode headers(String bearer,int limit){
        if(limit!=1&&limit!=20)throw new IllegalArgumentException();
        return call("/mailFolders/inbox/messages?$select=subject,from,receivedDateTime,isRead&$orderby=receivedDateTime%20desc&$top="+limit,bearer,null);
    }
}
