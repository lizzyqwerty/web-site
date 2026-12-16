import com.sun.net.httpserver.*;
import java.net.*;
import java.nio.file.*;
import java.security.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import javax.crypto.*;
import javax.crypto.spec.*;
import static java.nio.charset.StandardCharsets.UTF_8;

public class Tax {
    static final String url=System.getenv().getOrDefault("DB_URL","jdbc:postgresql://localhost:5432/tax");
    static final String admin="Администратор";
    static final SecureRandom rng=new SecureRandom();
    record Session(int user,long until){}
    static final Map<String,Session> sessions=new ConcurrentHashMap<>();
    static String token(){
        byte[] bytes=new byte[32];
        rng.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }
    static String hash(String pass,String salt) throws Exception {
        var key=new PBEKeySpec(pass.toCharArray(),salt.getBytes(UTF_8),210000,256);
        return salt+":"+HexFormat.of().formatHex(
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(key).getEncoded());
    }
    static PreparedStatement statement(Connection db,String sql,Object... args) throws SQLException {
        var s=db.prepareStatement(sql);
        for(int i=0;i<args.length;i++) s.setObject(i+1,args[i]);
        return s;
    }
    static void change(Connection db,String sql,Object... args) throws SQLException {
        try(var s=statement(db,sql,args)){
            check(s.executeUpdate()==1,"Запись отсутствует. Обновите страницу.");
        }
    }
    static String one(Connection db,String sql,Object... args) throws SQLException {
        try(var s=statement(db,sql,args);var r=s.executeQuery()){
            return r.next()?r.getString(1):"";
        }
    }
    static void check(boolean ok,String message){
        if(!ok) throw new IllegalArgumentException(message);
    }
    static String field(Properties p,String name){
        String value=p.getProperty(name,"").strip();
        check(!value.isBlank(),"Заполните все поля");
        return value;
    }
    static void account(Connection db,String login,String password,String role) throws Exception {
        check(login.matches("[a-z][a-z0-9_]{2,31}"),"Логин — от 3 до 32 латинских букв, цифр или _, первая буква");
        check(password.length()>=8 && password.length()<=100,"Пароль должен содержать 8–100 символов");
        change(db,"INSERT INTO accounts(login,secret,role) VALUES (?,?,?)",login,hash(password,token()),role);
    }
    static Connection connect() throws SQLException {
        return DriverManager.getConnection(url,System.getenv().getOrDefault("DB_USER","postgres"),
            System.getenv().getOrDefault("DB_PASSWORD",""));
    }
    public static void main(String[] args) throws Exception {
        try(var db=connect(); var s=db.createStatement()){
            db.setAutoCommit(false);
            s.execute(Files.readString(Path.of("schema.sql")));
            if(one(db,"SELECT count(*) FROM accounts").equals("0")){
                account(db,"admin","Demo2026!",admin);
                account(db,"buh","Demo2026!","Бухгалтер");
                account(db,"guest","Demo2026!","Читатель");
                s.execute(Files.readString(Path.of("demo.sql")));
            }
            db.commit();
        }
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",8080),0);
        server.createContext("/",Tax::handle);
        server.setExecutor(Executors.newFixedThreadPool(8));
        server.start();
        System.out.println("http://127.0.0.1:8080");
    }
    static void send(HttpExchange x,int status,String type,String data) throws Exception {
        var bytes=data.getBytes(UTF_8);
        x.getResponseHeaders().set("Content-Type",type+"; charset=utf-8");
        x.getResponseHeaders().set("Cache-Control","no-store");
        x.sendResponseHeaders(status,bytes.length);
        x.getResponseBody().write(bytes);
    }
    static void handle(HttpExchange x) throws java.io.IOException {
        try {
            try {
                String path=x.getRequestURI().getPath();
                if(path.equals("/")){
                    send(x,200,"text/html",Files.readString(Path.of("index.html")));
                    return;
                }
                if(!path.equals("/api")){send(x,404,"text/plain","Страница не найдена");return;}
                var headers=x.getRequestHeaders();
                if(!x.getRequestMethod().equals("POST") || !"1".equals(headers.getFirst("X-Tax"))
                    || !"127.0.0.1:8080".equals(headers.getFirst("Host"))) throw new SecurityException();
                var body=x.getRequestBody().readNBytes(16385);
                check(body.length<16385,"Слишком большой запрос");
                var p=new Properties();
                for(String pair:new String(body,UTF_8).split("&")){
                    var parts=pair.split("=",2);
                    if(parts.length==2)p.setProperty(parts[0],URLDecoder.decode(parts[1],UTF_8));
                }
                try(var db=connect()){
                    db.setAutoCommit(false);
                    String result=api(db,p,x);
                    db.commit();
                    send(x,200,"application/json",result);
                }
            }catch(SecurityException e){send(x,403,"text/plain","Доступ запрещён. Проверьте роль или войдите снова.");}
            catch(IllegalArgumentException e){send(x,400,"text/plain",e.getMessage());}
            catch(SQLException e){
                String msg=switch(String.valueOf(e.getSQLState())){
                    case "23505" -> "Такая запись уже существует. Проверьте уникальные поля.";
                    case "23503" -> "Проверьте связанные записи. Удалите зависимые строки первыми.";
                    default -> "Не удалось выполнить операцию. Проверьте данные и соединение с БД.";
                };
                send(x,409,"text/plain",msg);
            }
        }catch(Exception e){e.printStackTrace();x.sendResponseHeaders(500,-1);}
        finally{x.close();}
    }
    static String api(Connection db,Properties p,HttpExchange x) throws Exception {
        String op=field(p,"op");
        long now=System.currentTimeMillis();
        sessions.values().removeIf(s->s.until<=now);
        String sid=Arrays.stream(Objects.toString(x.getRequestHeaders().getFirst("Cookie"),"").split("; *"))
            .filter(c->c.startsWith("sid=")).map(c->c.substring(4)).findFirst().orElse("");
        if(op.equals("logout")){sessions.remove(sid);return "{}";}
        if(op.equals("login")||op.equals("register")){
            String login=field(p,"login").toLowerCase(Locale.ROOT), pass=field(p,"password");
            if(op.equals("register"))account(db,login,pass,"Читатель");
            String stored=one(db,"SELECT secret FROM accounts WHERE login=?",login);
            check(!stored.isEmpty() && MessageDigest.isEqual(stored.getBytes(UTF_8),
                hash(pass,stored.split(":")[0]).getBytes(UTF_8)),"Неверный логин или пароль");
            sessions.remove(sid);
            sid=token();
            int id=Integer.parseInt(one(db,"SELECT id FROM accounts WHERE login=?",login));
            sessions.put(sid,new Session(id,now+28800000));
            x.getResponseHeaders().set("Set-Cookie","sid="+sid+"; HttpOnly; SameSite=Strict; Path=/");
            op="read";
        }
        var session=sessions.get(sid);
        if(session==null)throw new SecurityException();
        int uid=session.user;
        String role=one(db,"SELECT role FROM accounts WHERE id=?",uid);
        if(role.isEmpty())throw new SecurityException();
        if(op.equals("read")){
            String users=admin.equals(role)?"(SELECT json_agg(u) FROM (SELECT id,login,role FROM accounts ORDER BY id) u)":"null";
            return one(db,"""
                SELECT json_build_object('me',(SELECT json_build_object('id',id,'login',login,'role',role)
                  FROM accounts WHERE id=?),'today',current_date,'count',(SELECT count(*) FROM accounts),
                  'firms',(SELECT json_agg(f ORDER BY id) FROM firms f),
                  'charges',(SELECT json_agg(l ORDER BY id) FROM ledger l),
                  'payments',(SELECT json_agg(p ORDER BY id) FROM payments p),'users',
                """+users+")",uid);
        }
        if(role.equals("Читатель"))throw new SecurityException();
        int id=Integer.parseInt(p.getProperty("id","0"));
        if(op.equals("role")){
            if(!admin.equals(role)||id==uid)throw new SecurityException();
            change(db,"UPDATE accounts SET role=? WHERE id=?",field(p,"role"),id);
            return "{}";
        }
        String table=field(p,"table");
        check(Set.of("firms","charges","payments").contains(table),"Неизвестный раздел");
        try(var s=db.createStatement()){
            s.execute("LOCK TABLE charges,payments IN SHARE ROW EXCLUSIVE MODE");
        }
        if(op.equals("delete"))change(db,"DELETE FROM "+table+" WHERE id=?",id);
        else {
            check(op.equals("save"),"Неизвестная операция");
            String[] fields=switch(table){
                case "firms" -> new String[]{"name","code"};
                case "charges" -> new String[]{"firm","tax","period","due","amount"};
                default -> new String[]{"charge","paid_on","amount","receipt"};
            };
            var values=new ArrayList<Object>();
            for(String key:fields){
                String v=field(p,key);
                values.add(switch(key){
                    case "firm","charge" -> Integer.valueOf(v);
                    case "due","paid_on" -> {
                        check(v.matches("20[0-9]{2}-[0-9]{2}-[0-9]{2}"),"Укажите дату в 2000–2099 гг.");
                        try{yield java.sql.Date.valueOf(java.time.LocalDate.parse(v));}
                        catch(java.time.DateTimeException e){throw new IllegalArgumentException("Проверьте дату");}
                    }
                    case "amount" -> {
                        check(v.matches("[0-9]{1,12}([.][0-9]{1,2})?") && new java.math.BigDecimal(v).signum()>0,
                            "Введите положительную сумму с точностью до копеек");
                        yield new java.math.BigDecimal(v);
                    }
                    default -> v;
                });
            }
            String columns=String.join(",",fields);
            String marks=String.join(",",Collections.nCopies(fields.length,"?"));
            String sql="INSERT INTO "+table+"("+columns+") VALUES ("+marks+")";
            if(id!=0){
                sql="UPDATE "+table+" SET ("+columns+")=("+marks+") WHERE id=?";
                values.add(id);
            }
            change(db,sql,values.toArray());
            check(one(db,"SELECT count(*) FROM ledger WHERE balance<0").equals("0"),
                "Платежи превышают начисление. Проверьте остаток.");
        }
        return "{}";
    }
}
