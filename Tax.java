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

/**
 * Сервер локального реестра «Сверка». Принимает HTTP-запросы браузера, проверяет права и обращается к PostgreSQL через JDBC. Запись обрабатывается в транзакции. См. {@link Start} для запуска в Windows.
 */
public class Tax {
    /**
     * Адрес JDBC из DB_URL. При прямом запуске без переменной используется база tax.
     */
    static final String url=System.getenv().getOrDefault("DB_URL","jdbc:postgresql://localhost:5432/tax");
    /**
     * Роль, которой разрешена смена прав других пользователей.
     */
    static final String admin="Администратор";
    /**
     * Источник случайных байтов для соли пароля и идентификатора сеанса.
     */
    static final SecureRandom rng=new SecureRandom();
    /**
     * Сеанс авторизованного пользователя. Роль читается из базы при каждом запросе.
     * @param user идентификатор accounts.id
     * @param until время окончания сеанса в миллисекундах от начала эпохи Unix
     */
    record Session(int user,long until){}
    /**
     * Связывает значение cookie sid с сеансом. При остановке процесса все сеансы теряются.
     */
    static final Map<String,Session> sessions=new ConcurrentHashMap<>();
    /**
     * Формирует непрогнозируемое значение из 32 случайных байтов.
     * @return 64 шестнадцатеричных символа
     */
    static String token(){
        byte[] bytes=new byte[32];
        rng.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }
    /**
     * Вычисляет PBKDF2 с HMAC-SHA256 за 210 000 итераций. При проверке используется сохранённая соль.
     * @param pass введённый пароль
     * @param salt индивидуальная соль
     * @return соль и производный ключ через двоеточие
     * @throws Exception если криптографический провайдер не смог получить ключ
     */
    static String hash(String pass,String salt) throws Exception {
        var key=new PBEKeySpec(pass.toCharArray(),salt.getBytes(UTF_8),210000,256);
        return salt+":"+HexFormat.of().formatHex(
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(key).getEncoded());
    }
    /**
     * Привязывает значения к позициям ? подготовленного SQL-запроса. Имена таблиц и полей определяются отдельно в коде.
     * @param db соединение текущего запроса
     * @param sql текст SQL с параметрами
     * @param args значения в порядке подстановки
     * @return подготовленный запрос, который закрывает вызывающий метод
     * @throws SQLException при ошибке подготовки или привязки
     */
    static PreparedStatement statement(Connection db,String sql,Object... args) throws SQLException {
        var s=db.prepareStatement(sql);
        for(int i=0;i<args.length;i++) s.setObject(i+1,args[i]);
        return s;
    }
    /**
     * Выполняет изменение одной записи. Нулевое число строк может означать, что запись уже удалили.
     * @param db соединение текущей транзакции
     * @param sql команда изменения
     * @param args значения параметров
     * @throws SQLException при ошибке базы
     * @throws IllegalArgumentException если число изменённых строк отличается от единицы
     */
    static void change(Connection db,String sql,Object... args) throws SQLException {
        try(var s=statement(db,sql,args)){
            check(s.executeUpdate()==1,"Запись отсутствует. Обновите страницу.");
        }
    }
    /**
     * Читает первый столбец первой строки. При чтении реестра этот столбец содержит весь JSON-ответ.
     * @param db текущее соединение
     * @param sql параметризованный запрос
     * @param args значения параметров
     * @return значение столбца или пустая строка при отсутствии строк
     * @throws SQLException при ошибке запроса
     */
    static String one(Connection db,String sql,Object... args) throws SQLException {
        try(var s=statement(db,sql,args);var r=s.executeQuery()){
            return r.next()?r.getString(1):"";
        }
    }
    /**
     * Прерывает операцию при нарушении условия.
     * @param ok результат проверки
     * @param message сообщение для формы
     * @throws IllegalArgumentException если условие ложно
     */
    static void check(boolean ok,String message){
        if(!ok) throw new IllegalArgumentException(message);
    }
    /**
     * Извлекает обязательное поле и убирает пробелы по краям.
     * @param p поля запроса
     * @param name имя поля
     * @return непустое значение
     * @throws IllegalArgumentException если значение отсутствует или пусто
     */
    static String field(Properties p,String name){
        String value=p.getProperty(name,"").strip();
        check(!value.isBlank(),"Заполните все поля");
        return value;
    }
    /**
     * Проверяет логин и длину пароля, создаёт соль и добавляет аккаунт. При самостоятельной регистрации сервер назначает роль читателя.
     * @param db соединение с базой
     * @param login логин пользователя
     * @param password введённый пароль
     * @param role роль, выбранная сервером
     * @throws Exception при ошибке проверки, формирования ключа или вставки
     */
    static void account(Connection db,String login,String password,String role) throws Exception {
        check(login.matches("[a-z][a-z0-9_]{2,31}"),"Логин — от 3 до 32 латинских букв, цифр или _, первая буква");
        check(password.length()>=8 && password.length()<=100,"Пароль должен содержать 8–100 символов");
        change(db,"INSERT INTO accounts(login,secret,role) VALUES (?,?,?)",login,hash(password,token()),role);
    }
    /**
     * Подключается к PostgreSQL по адресу {@link #url} с учётными данными из DB_USER и DB_PASSWORD.
     * @return открытое соединение JDBC
     * @throws SQLException если подключение не удалось
     */
    static Connection connect() throws SQLException {
        return DriverManager.getConnection(url,System.getenv().getOrDefault("DB_USER","postgres"),
            System.getenv().getOrDefault("DB_PASSWORD",""));
    }
    /**
     * Создаёт схему, при отсутствии пользователей загружает учебные записи и запускает HTTP-сервер на 127.0.0.1:8080. Рабочая папка должна содержать SQL-файлы и index.html.
     * @param args аргументы не используются
     * @throws Exception при ошибке инициализации базы, чтения файлов или запуска сервера
     */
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
    /**
     * Кодирует ответ в UTF-8 и запрещает его кеширование.
     * @param x обмен с клиентом
     * @param status HTTP-код ответа
     * @param type тип содержимого
     * @param data тело ответа
     * @throws Exception при ошибке передачи
     */
    static void send(HttpExchange x,int status,String type,String data) throws Exception {
        var bytes=data.getBytes(UTF_8);
        x.getResponseHeaders().set("Content-Type",type+"; charset=utf-8");
        x.getResponseHeaders().set("Cache-Control","no-store");
        x.sendResponseHeaders(status,bytes.length);
        x.getResponseBody().write(bytes);
    }
    /**
     * Обслуживает корневую страницу и POST /api. Для API проверяет метод, Host, X-Tax и размер тела. Фиксирует транзакцию после успешного выполнения {@link #api}. При ошибке до фиксации соединение закрывается без commit. Ошибкам ввода, прав и SQL соответствуют коды 400, 403 и 409.
     * @param x входящий HTTP-обмен
     * @throws java.io.IOException если не удалось завершить отправку ответа
     */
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
    /**
     * Обрабатывает операции login, register, logout, read, save, delete и role. После входа выдаёт cookie sid на сеанс с серверным сроком восемь часов. Проверяет полномочия по accounts. Перед изменением реестра блокирует таблицы charges и payments. После сохранения проверяет в ledger отсутствие отрицательного остатка.
     * @param db соединение с отключённой автоматической фиксацией
     * @param p данные формы, включая операцию op
     * @param x HTTP-обмен для работы с cookie
     * @return данные реестра или пустой объект JSON
     * @throws SecurityException при отсутствии прав или сеанса
     * @throws Exception при недопустимых данных, ошибке JDBC или проверки пароля
     */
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
