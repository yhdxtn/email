package sbs.astrogate.mail.service;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PreDestroy;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import sbs.astrogate.mail.core.Config;
import sbs.astrogate.mail.core.Crypto;
import sbs.astrogate.mail.security.Actor;
import sbs.astrogate.mail.security.AuthService;
import sbs.astrogate.mail.security.RateLimiter;
import static sbs.astrogate.mail.api.ApiError.fail;

/** One Microsoft consent per signed-in administrator and matching directory account. */
@Service
public class MicrosoftInboxService {
    private final Store s;
    private final MicrosoftDirectory directory;
    private final MicrosoftGraph graph;
    private final Crypto crypto;
    private final Audit audit;
    private final RateLimiter rate;
    private final AuthService auth;
    private final String redirect=Config.origin().replaceFirst("/+$","")+"/microsoft/callback";
    private final Map<String,Pending> states=new ConcurrentHashMap<>();
    private final Map<UUID,Access> cached=new ConcurrentHashMap<>();
    private final Map<UUID,Long> cooldown=new ConcurrentHashMap<>();
    private final ReentrantLock[] locks=new ReentrantLock[64];
    private final ExecutorService workers=new ThreadPoolExecutor(6,6,30,TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(96),Thread.ofPlatform().daemon().name("graph-inbox-",0).factory());
    private record Application(UUID client,String cipher){}
    private record Pending(UUID session,String directoryId,String key,UUID client,String verifier,long deadline){}
    private record Access(String bearer,long deadline){}
    private record Grant(UUID grantId,String key,String userKey,String cipher){}
    private record Target(String id,String email){}
    public record Result(String id,String status,Map<String,Object> latest){}
    public record Folder(String status,List<Map<String,Object>> items){}

    public MicrosoftInboxService(Store s,MicrosoftDirectory directory,MicrosoftGraph graph,Crypto crypto,Audit audit,RateLimiter rate,AuthService auth){
        this.s=s;this.directory=directory;this.graph=graph;this.crypto=crypto;this.audit=audit;this.rate=rate;this.auth=auth;
        Arrays.setAll(locks,i->new ReentrantLock());
    }
    @PreDestroy public void close(){workers.shutdownNow();cached.clear();states.clear();cooldown.clear();}
    private Application app(){
        var rows=s.db.queryForList("SELECT client_id,secret_cipher FROM microsoft_application WHERE singleton");
        return rows.isEmpty()?null:new Application((UUID)rows.getFirst().get("client_id"),(String)rows.getFirst().get("secret_cipher"));
    }
    private static String normalize(String address){return address.strip().toLowerCase(Locale.ROOT);}
    private String key(String address){return crypto.fingerprint("ms-address:"+normalize(address));}
    private static long now(){return System.currentTimeMillis();}
    private static String grantPurpose(UUID owner,String id,UUID client,Grant grant){
        return "ms-consent:"+owner+":"+id+":"+client+":"+grant.grantId()+":"+grant.key()+":"+grant.userKey();
    }
    private String clientSecret(Application a){return crypto.open("ms-app:"+a.client(),a.cipher());}
    private Map<String,Object> info(Application a){
        Map<String,Object> result=new HashMap<>();
        result.put("configured",a!=null);result.put("redirectUri",redirect);
        if(a!=null)result.put("clientId",a.client().toString());
        return result;
    }
    public Map<String,Object> configuration(){return info(app());}
    public void configure(String clientId,String secret){
        Actor actor=Actor.current();
        auth.requireFresh();rate.check("ms-config:"+actor.id(),6,60);
        if(clientId==null||!clientId.matches("(?i)[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}")||
            secret==null||!secret.matches("[!-~]{12,512}"))throw fail(400,"APP_INVALID","请检查应用 ID 与客户端密码值。");
        UUID id=UUID.fromString(clientId);
        Application existing=app();
        if(existing!=null&&!id.equals(existing.client())&&Boolean.TRUE.equals(s.db.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM microsoft_link WHERE client_id=?)",Boolean.class,existing.client())))
            throw fail(409,"APP_LINKED","请先断开原应用的邮箱连接。续期密钥时请保留原应用 ID。");
        s.db.update("""
            INSERT INTO microsoft_application(singleton,client_id,secret_cipher) VALUES(true,?,?)
            ON CONFLICT(singleton) DO UPDATE SET client_id=excluded.client_id,secret_cipher=excluded.secret_cipher,updated_at=now()
            """,id,crypto.seal("ms-app:"+id,secret));
        states.clear();cached.clear();
        audit.add(actor.username(),"microsoft.configure","microsoft","success",Map.of());
    }
    public Map<String,Object> listing(MicrosoftDirectory.Listing list){
        var a=app();var owner=Actor.current().id();
        Map<String,Map<String,Object>> links=new HashMap<>();
        if(a!=null)for(var row:s.db.queryForList("""
            SELECT directory_id,account_key,refresh_cipher IS NOT NULL AS active
            FROM microsoft_link WHERE admin_id=? AND client_id=?
            """,owner,a.client()))links.put(String.valueOf(row.get("directory_id")),row);
        var rows=new ArrayList<Map<String,Object>>();
        for(var r:list.items()){
            Map<String,Object> row=s.map(s.encode(r));
            var link=links.get(r.id());
            String state=link==null||!key(r.email()).equals(link.get("account_key"))?"unlinked":
                Boolean.TRUE.equals(link.get("active"))?"connected":"reauth";
            row.put("connection",state);rows.add(row);
        }
        return Map.of("items",rows,"groups",list.groups(),"graph",info(a));
    }
    private Map<String,MicrosoftDirectory.Entry> directory(){
        try{return directory.list().items().stream().collect(Collectors.toMap(MicrosoftDirectory.Entry::id,Function.identity()));}
        catch(SQLException e){throw fail(503,"VAULT_OFFLINE","暂时无法读取邮箱目录。");}
    }
    private static String checked(String id){
        if(id==null||!id.matches("[1-9][0-9]{0,18}"))throw new IllegalArgumentException();
        Long.parseLong(id);return id;
    }
    private Target active(String id){
        checked(id);var row=directory().get(id);
        if(row==null||row.archived())throw fail(409,"VAULT_MISSING","请刷新目录，或先取消归档。");
        return new Target(id,row.email());
    }
    public String start(String id){
        Actor actor=Actor.current();auth.requireFresh();rate.check("ms-link:"+actor.id(),15,60);
        Application a=app();
        if(a==null)throw fail(409,"APP_REQUIRED","请先配置微软应用。");
        var target=active(id);
        states.values().removeIf(v->v.deadline()<now()||v.session().equals(actor.sessionId()));
        if(states.size()>200)throw fail(429,"BUSY","请稍后重试。");
        String state=Crypto.token(),verifier=Crypto.token();
        String challenge=Base64.getUrlEncoder().withoutPadding().encodeToString(Crypto.hash(verifier.getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
        states.put(state,new Pending(actor.sessionId(),id,key(target.email()),a.client(),verifier,now()+600000));
        return MicrosoftGraph.LOGIN+"authorize?"+MicrosoftGraph.form(Map.of(
            "client_id",a.client().toString(),"response_type","code","response_mode","fragment",
            "scope",MicrosoftGraph.SCOPE,"redirect_uri",redirect,"state",state,"login_hint",target.email(),
            "code_challenge_method","S256","code_challenge",challenge));
    }
    static String verifyIdentity(JsonNode user,String address){
        String mail=normalize(user.path("mail").asText("")),upn=normalize(user.path("userPrincipalName").asText(""));
        String id=user.path("id").asText("");
        if(id.isBlank()||id.length()>128||!normalize(address).equals(mail.isEmpty()?upn:mail))
            throw fail(409,"ACCOUNT_MISMATCH","授权账号与所选邮箱不一致，请选择该邮箱的主账号。");
        return id;
    }
    private static String refresh(JsonNode token){return token.path("refresh_token").asText("");}
    private void cache(UUID grant,JsonNode token){
        cached.values().removeIf(v->v.deadline()<=now());
        long seconds=Math.min(300L,token.path("expires_in").asLong(0)-90);
        if(seconds>0&&cached.size()<500)cached.put(grant,new Access(token.get("access_token").asText(),now()+seconds*1000));
    }
    public void finish(String state,String code){
        var actor=Actor.current();rate.check("ms-callback:"+actor.id(),20,60);
        if(state==null||code==null||code.isBlank()||code.length()>16384||state.length()!=43)throw new IllegalArgumentException();
        Pending p=states.get(state);var a=app();
        if(p==null||!p.session().equals(actor.sessionId())||p.deadline()<=now()||a==null||!a.client().equals(p.client())||
           !states.remove(state,p))throw fail(409,"AUTH_EXPIRED","授权已失效，请从该邮箱重新连接。");
        var target=active(p.directoryId());
        if(!p.key().equals(key(target.email())))throw fail(409,"DIRECTORY_CHANGED","目录已变更，请重新选择邮箱。");
        try{
            var token=graph.exchange(Map.of("client_id",a.client().toString(),"client_secret",clientSecret(a),
                "code",code,"code_verifier",p.verifier(),"grant_type","authorization_code",
                "redirect_uri",redirect,"scope",MicrosoftGraph.SCOPE));
            var bearer=token.get("access_token").asText();
            String ident=verifyIdentity(graph.identity(bearer),target.email());
            if(refresh(token).isBlank())throw fail(409,"CONSENT_REQUIRED","未获得持续读取权限，请重新授权。");
            // Verify Inbox access before marking the account connected. No mail body is requested.
            MicrosoftHeaders.parse(graph.headers(bearer,1),1);
            Grant grant=new Grant(UUID.randomUUID(),p.key(),crypto.fingerprint("ms-user:"+ident),null);
            String sealed=crypto.seal(grantPurpose(actor.id(),target.id(),a.client(),grant),refresh(token));
            s.db.update("""
              INSERT INTO microsoft_link(admin_id,directory_id,client_id,account_key,grant_id,graph_user_key,refresh_cipher)
              VALUES(?,?,?,?,?,?,?) ON CONFLICT(admin_id,directory_id,client_id) DO UPDATE SET
              account_key=excluded.account_key,grant_id=excluded.grant_id,graph_user_key=excluded.graph_user_key,
              refresh_cipher=excluded.refresh_cipher,updated_at=now()
              """,actor.id(),Long.valueOf(target.id()),a.client(),grant.key(),grant.grantId(),grant.userKey(),sealed);
            cache(grant.grantId(),token);
            audit.add(actor.username(),"microsoft.link",target.id(),"success",Map.of());
        }catch(MicrosoftGraph.Problem e){
            audit.add(actor.username(),"microsoft.link",target.id(),"failed",Map.of("state",e.status));
            throw fail(409,"MS_AUTH_FAILED",switch(e.status){
                case "app"->"应用配置无效，请检查应用 ID、客户端密码和授权范围。";
                case "throttled"->"微软服务繁忙，请稍后再连接。";
                case "reauth"->"授权失效或收件箱权限不足，请重新连接。";
                default->"无法确认收件箱权限，请稍后重试。";});
        }
    }
    private ReentrantLock lock(UUID owner,String id){return locks[Math.floorMod(Objects.hash(owner,id),locks.length)];}
    public void disconnect(String id){
        var actor=Actor.current();checked(id);auth.requireFresh();
        var l=lock(actor.id(),id);l.lock();
        try{
            var entries=s.db.queryForList("DELETE FROM microsoft_link WHERE admin_id=? AND directory_id=? RETURNING grant_id",
                actor.id(),Long.valueOf(id));
            for(var row:entries){cached.remove(row.get("grant_id"));cooldown.remove(row.get("grant_id"));}
            states.values().removeIf(p->p.session().equals(actor.sessionId())&&p.directoryId().equals(id));
            audit.add(actor.username(),"microsoft.disconnect",id,"success",Map.of());
        }finally{l.unlock();}
    }
    private Grant lookup(UUID owner,Application a,Target t){
        var links=s.db.queryForList("""
            SELECT grant_id,account_key,graph_user_key,refresh_cipher FROM microsoft_link
            WHERE admin_id=? AND directory_id=? AND client_id=? AND account_key=?
            """,owner,Long.valueOf(t.id()),a.client(),key(t.email()));
        if(links.isEmpty())return null;
        var row=links.getFirst();
        return new Grant((UUID)row.get("grant_id"),(String)row.get("account_key"),(String)row.get("graph_user_key"),(String)row.get("refresh_cipher"));
    }
    private String access(UUID owner,Application a,Target t,Grant g){
        Access prev=cached.get(g.grantId());
        if(prev!=null&&prev.deadline()>now())return prev.bearer();
        String purpose=grantPurpose(owner,t.id(),a.client(),g);
        var token=graph.exchange(Map.of("grant_type","refresh_token","client_id",a.client().toString(),
            "client_secret",clientSecret(a),"refresh_token",crypto.open(purpose,g.cipher()),"scope",MicrosoftGraph.SCOPE));
        var bearer=token.get("access_token").asText();
        var profile=graph.identity(bearer);
        String expected;
        try{expected=verifyIdentity(profile,t.email());}
        catch(sbs.astrogate.mail.api.ApiError.Failure e){throw new MicrosoftGraph.Problem("reauth");}
        if(!g.userKey().equals(crypto.fingerprint("ms-user:"+expected)))throw new MicrosoftGraph.Problem("reauth");
        if(!refresh(token).isBlank()&&s.db.update("UPDATE microsoft_link SET refresh_cipher=?,updated_at=now() WHERE grant_id=?",
            crypto.seal(purpose,refresh(token)),g.grantId())!=1)throw new MicrosoftGraph.Problem("reauth");
        cache(g.grantId(),token);
        return bearer;
    }
    private static Folder status(String status){return new Folder(status,List.of());}
    private Folder fetch(UUID owner,Application a,Target t,int count){
        if(a==null)return status("unlinked");
        var l=lock(owner,t.id());
        l.lock();
        try{
            Grant g=lookup(owner,a,t);
            if(g==null)return status("unlinked");
            if(g.cipher()==null)return status("reauth");
            if(cooldown.getOrDefault(g.grantId(),0L)>now())return status("throttled");
            try{
                var mail=MicrosoftHeaders.parse(graph.headers(access(owner,a,t,g),count),count);
                return new Folder(mail.isEmpty()?"empty":"ok",mail);
            }catch(MicrosoftGraph.Problem e){
                if(e.status.equals("reauth")){
                    cached.remove(g.grantId());
                    s.db.update("UPDATE microsoft_link SET refresh_cipher=NULL,updated_at=now() WHERE grant_id=?",g.grantId());
                }else if(e.status.equals("throttled")){
                    cooldown.values().removeIf(v->v<now());cooldown.put(g.grantId(),now()+60000L);
                }
                return status(e.status.equals("app")?"unavailable":e.status);
            }
        }catch(RuntimeException e){return status("unavailable");}
        finally{l.unlock();}
    }
    private static Result latest(String id,Folder f){return new Result(id,f.status(),f.items().isEmpty()?null:f.items().getFirst());}
    public Map<String,Object> recent(List<String> ids){
        var actor=Actor.current();
        if(ids==null||ids.isEmpty()||ids.size()>50||ids.size()!=new HashSet<>(ids).size())throw new IllegalArgumentException();
        ids.forEach(MicrosoftInboxService::checked);
        rate.check("ms-recent:"+actor.id(),45,60);
        var a=app();var rows=directory();
        var pending=new ArrayList<CompletableFuture<Result>>();
        for(var id:ids){
            var row=rows.get(id);
            if(row==null||row.archived()||a==null){
                pending.add(CompletableFuture.completedFuture(latest(id,status("unlinked"))));continue;
            }
            try{
                pending.add(CompletableFuture.supplyAsync(()->latest(id,fetch(actor.id(),a,new Target(id,row.email()),1)),workers)
                    .completeOnTimeout(latest(id,status("unavailable")),22,TimeUnit.SECONDS));
            }catch(RejectedExecutionException e){
                pending.add(CompletableFuture.completedFuture(latest(id,status("throttled"))));
            }
        }
        var result=pending.stream().map(CompletableFuture::join).toList();
        audit.add(actor.username(),"microsoft.recent","microsoft","success",Map.of("count",result.size()));
        return Map.of("items",result);
    }
    public Folder inbox(String id){
        Actor actor=Actor.current();rate.check("ms-inbox:"+actor.id(),20,60);
        var folder=fetch(actor.id(),app(),active(id),20);
        audit.add(actor.username(),"microsoft.inbox",id,"complete",Map.of("state",folder.status()));
        return folder;
    }
}
