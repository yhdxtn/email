package sbs.astrogate.mail.api;

import java.sql.SQLException;
import java.util.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import sbs.astrogate.mail.security.Actor;
import sbs.astrogate.mail.security.RateLimiter;
import sbs.astrogate.mail.service.Audit;
import sbs.astrogate.mail.service.MicrosoftDirectory;
import sbs.astrogate.mail.service.MicrosoftInboxService;
import static sbs.astrogate.mail.api.ApiError.fail;

@RestController
@RequestMapping("/api/v1/console/microsoft")
@PreAuthorize("hasAnyRole('Owner','MailAdmin')")
public class MicrosoftController {
    private final MicrosoftDirectory directory;
    private final Audit audit;
    private final RateLimiter rate;
    private final MicrosoftInboxService inbox;
    public MicrosoftController(MicrosoftDirectory directory,Audit audit,RateLimiter rate,MicrosoftInboxService inbox){
        this.inbox=inbox;
        this.directory=directory;
        this.audit=audit;
        this.rate=rate;
    }
    public record Change(String action,List<String> ids,String group) {}
    @GetMapping
    public Map<String,Object> list(){
        var a=Actor.current();
        rate.check("vault-list:"+a.id(),90,60);
        try{
            var result=directory.list();
            audit.add(a.username(),"vault.list","microsoft","success",Map.of("count",result.items().size()));
            return inbox.listing(result);
        }catch(SQLException e){
            throw fail(503,"VAULT_OFFLINE","暂时无法连接微软邮箱目录，请稍后重试。");
        }
    }
    @PostMapping("/organize")
    public Map<String,Object> organize(@RequestBody Change change){
        var a=Actor.current();
        var ids=MicrosoftDirectory.check(change.action(),change.ids(),change.group());
        rate.check("vault-edit:"+a.id(),45,60);
        String action="vault."+change.action();
        String batch=UUID.randomUUID().toString();
        var details=Map.of("count",ids.size());
        audit.add(a.username(),action,batch,"requested",details);
        try{
            directory.organize(change.action(),ids,change.group());
            audit.add(a.username(),action,batch,"success",details);
            return Map.of("count",ids.size());
        }catch(SQLException|ApiError.Failure e){
            audit.add(a.username(),action,batch,"failed",details);
            if(e instanceof ApiError.Failure f)throw f;
            throw fail(503,"VAULT_EDIT_FAILED","目录更新未确认，请刷新后检查。");
        }
    }
    public record AppInput(String clientId,String secret) {
        @Override public String toString(){return "[redacted]";}
    }
    public record ReturnInput(String state,String code) {
        @Override public String toString(){return "[redacted]";}
    }
    public record Single(String id){}
    public record Multiple(List<String> ids){}
    @GetMapping("/app")
    @PreAuthorize("hasRole('Owner')")
    public Map<String,Object> app(){return inbox.configuration();}
    @PostMapping("/app")
    @PreAuthorize("hasRole('Owner')")
    public Map<String,Object> save(@RequestBody AppInput input){
        inbox.configure(input.clientId(),input.secret());
        return inbox.configuration();
    }
    @PostMapping("/link")
    public Map<String,String> start(@RequestBody Single item){
        return Map.of("url",inbox.start(item.id()));
    }
    @PostMapping("/callback")
    public Map<String,Boolean> callback(@RequestBody ReturnInput input){
        inbox.finish(input.state(),input.code());return Map.of("ok",true);
    }
    @PostMapping("/disconnect")
    public Map<String,Boolean> disconnect(@RequestBody Single item){
        inbox.disconnect(item.id());return Map.of("ok",true);
    }
    @PostMapping("/recent")
    public Map<String,Object> recent(@RequestBody Multiple req){return inbox.recent(req.ids());}
    @PostMapping("/inbox")
    public MicrosoftInboxService.Folder inbox(@RequestBody Single item){return inbox.inbox(item.id());}
}
