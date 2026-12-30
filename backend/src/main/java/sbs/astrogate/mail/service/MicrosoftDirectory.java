package sbs.astrogate.mail.service;

import java.sql.*;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.TimeUnit;
import java.util.*;
import org.springframework.stereotype.Service;
import sbs.astrogate.mail.core.Config;
import static sbs.astrogate.mail.api.ApiError.fail;

/** Separate MySQL connection; no access to mailbox secrets or mail content is needed. */
@Service
public class MicrosoftDirectory {
    private static final String OPTIONS =
          "?sslMode=VERIFY_IDENTITY&allowLoadLocalInfile=false&allowMultiQueries=false"
        + "&connectTimeout=5500&socketTimeout=15000&useLocalSessionState=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"
        + "&useServerPrepStmts=true&rewriteBatchedStatements=false&characterEncoding=UTF-8";
    private static final String FILTER =
        "LOWER(SUBSTRING_INDEX(m.email,'@',-1)) IN ('outlook.com','hotmail.com','live.com','msn.com','outlook.cn','hotmail.co.uk')";
    private static final String READ = """
        SELECT m.id, m.email,
               CASE WHEN m.recovery_email IS NOT NULL AND LENGTH(m.recovery_email)>0 THEN 1 ELSE 0 END AS has_recovery,
               UNIX_TIMESTAMP(m.created_at) AS created, UNIX_TIMESTAMP(m.updated_at) AS modified,
               COALESCE(d.starred,0) AS starred, COALESCE(d.archived,0) AS archived, g.name AS group_name
          FROM mailboxes m LEFT JOIN mailbox_details d ON d.mailbox_id=m.id
          LEFT JOIN mailbox_groups g ON g.id=d.group_id
         WHERE """ + " " + FILTER + " ORDER BY m.id DESC LIMIT 10001";
    public record Entry(String id, String email, boolean recoveryConfigured, long createdAt,
                        long updatedAt, boolean starred, boolean archived, String groupName) {}
    public record Listing(List<Entry> items, List<String> groups) {}
    private HikariDataSource pool;
    private Listing cached;
    private long validUntil;
    static String jdbcUrl(String host, String port, String database) {
        if (!host.matches("[a-zA-Z0-9](?:[a-zA-Z0-9.-]{0,251}[a-zA-Z0-9])?")
                || host.contains("..") || !port.matches("[1-9][0-9]{0,4}")
                || Integer.parseInt(port) > 65535 || !database.matches("[a-zA-Z0-9_]{1,64}"))
            throw fail(503,"VAULT_NOT_CONFIGURED","请检查微软邮箱目录的连接配置。");
        return "jdbc:mysql://" + host + ":" + port + "/" + database + OPTIONS;
    }

    private synchronized HikariDataSource dataSource(){
        if(pool!=null)return pool;
        String host=Config.env("MAILVAULT_HOST", "");
        String user=Config.env("MAILVAULT_USER", "");
        if(host.isBlank() || user.isBlank()) throw fail(503,"VAULT_NOT_CONFIGURED","微软邮箱目录还未配置连接。");
        String pass=Config.secret("MAILVAULT_PASSWORD");
        if(pass.isBlank()) throw fail(503,"VAULT_NOT_CONFIGURED","微软邮箱目录还未配置连接。");
        HikariConfig config=new HikariConfig();
        config.setPoolName("MicrosoftDirectory");
        config.setJdbcUrl(jdbcUrl(host, Config.env("MAILVAULT_PORT", "3306"),
                Config.env("MAILVAULT_DATABASE", "mailvault")));
        config.setUsername(user);
        config.setPassword(pass);
        config.setMaximumPoolSize(3);
        config.setMinimumIdle(0);
        config.setConnectionTimeout(18000);
        config.setValidationTimeout(5000);
        config.setInitializationFailTimeout(-1);
        config.setIdleTimeout(150000);
        config.setMaxLifetime(600000);
        pool=new HikariDataSource(config);
        return pool;
    }
    private Connection open() throws SQLException {return dataSource().getConnection();}
    @PreDestroy public synchronized void close(){
        if(pool!=null)pool.close();
        cached=null;
    }
    private synchronized void invalidate(){cached=null;}
    // Shared directory metadata only. Consent is always resolved for the active administrator.
    public synchronized Listing list() throws SQLException {
        if(cached==null||System.nanoTime()-validUntil>=0){
            cached=read();
            validUntil=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);
        }
        return cached;
    }

    private Listing read() throws SQLException {
        try (Connection c=open()) {
            c.setReadOnly(true);
            List<Entry> rows=new ArrayList<>();
            List<String> groups=new ArrayList<>();
            try(Statement st=c.createStatement()){
                st.setQueryTimeout(12);
                try(ResultSet r=st.executeQuery(READ)){
                    while(r.next()) rows.add(new Entry(r.getString("id"), r.getString("email"),
                        r.getBoolean("has_recovery"),r.getLong("created")*1000,r.getLong("modified")*1000,
                        r.getBoolean("starred"),r.getBoolean("archived"),r.getString("group_name")));
                }
                if(rows.size()>10000) throw fail(409,"VAULT_TOO_LARGE","目录超过一万条，请先开启服务端分页。");
                try(ResultSet r=st.executeQuery("SELECT name FROM mailbox_groups ORDER BY name")) {
                    while(r.next()) groups.add(r.getString(1));
                }
            }
            return new Listing(List.copyOf(rows),List.copyOf(groups));
        }
    }

    public static List<Long> check(String action,List<String> ids,String group) {
        if(action==null||!Set.of("star","unstar","archive","restore","group").contains(action)
            ||ids==null||ids.isEmpty()||ids.size()>100)throw new IllegalArgumentException();
        if(action.equals("group")) {
            if(group==null || !group.equals(group.strip()) || group.length()>64 || group.codePoints().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException();
        } else if(group!=null) throw new IllegalArgumentException();
        var numbers=new TreeSet<Long>();
        for(String id:ids) {
            if(id==null||!id.matches("[1-9][0-9]{0,18}")||!numbers.add(Long.valueOf(id)))throw new IllegalArgumentException();
        }
        return List.copyOf(numbers);
    }

    private Long getGroup(Connection c,String group) throws SQLException {
        if(group.isEmpty())return null;
        try(var st=c.prepareStatement("INSERT INTO mailbox_groups(name,color) VALUES(?, '#087F7B') ON DUPLICATE KEY UPDATE id=id")){
            st.setString(1,group);
            st.executeUpdate();
        }
        try(var st=c.prepareStatement("SELECT id FROM mailbox_groups WHERE name=?")){
            st.setString(1,group);
            try(var rs=st.executeQuery()){if(!rs.next())throw new SQLException();return rs.getLong(1);}
        }
    }

    public void organize(String action,List<Long> ids,String group) throws SQLException {
        String col=switch(action){
            case "star","unstar" -> "starred";
            case "archive","restore" -> "archived";
            case "group" -> "group_id";
            default -> throw new IllegalArgumentException();
        };
        try(Connection c=open()){
            c.setAutoCommit(false);
            try{
                var marks=String.join(",",Collections.nCopies(ids.size(),"?"));
                try(var st=c.prepareStatement("SELECT m.id FROM mailboxes m WHERE "+FILTER+" AND m.id IN ("+marks+") ORDER BY m.id FOR UPDATE")){
                    for(int i=0;i<ids.size();i++)st.setLong(i+1,ids.get(i));
                    int n=0;
                    try(var r=st.executeQuery()){while(r.next())n++;}
                    if(n!=ids.size())throw fail(409,"VAULT_MISSING","有账号已变更，请刷新列表。");
                }
                Long value;
                if(action.equals("group"))value=getGroup(c,group);
                else value=Set.of("star","archive").contains(action)?1L:0L;
                String sql="INSERT INTO mailbox_details(mailbox_id,"+col+") "
                    +"SELECT id,? FROM mailboxes WHERE id IN ("+marks+") ON DUPLICATE KEY UPDATE "+col+"=?";
                try(var st=c.prepareStatement(sql)){
                    st.setObject(1,value,Types.BIGINT);
                    for(int i=0;i<ids.size();i++)st.setLong(i+2,ids.get(i));
                    st.setObject(ids.size()+2,value,Types.BIGINT);
                    st.executeUpdate();
                }
                c.commit();
            }catch(SQLException|RuntimeException e){c.rollback();throw e;}
        }finally{invalidate();}
    }
}
