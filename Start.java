import java.sql.*;
import java.nio.file.*;
import java.awt.Desktop;
import java.net.URI;
public class Start {
    public static void main(String[] args) throws Exception {
        String base="jdbc:postgresql://127.0.0.1:"+System.getenv().getOrDefault("PGPORT","5432")+"/";
        String db="sverka_demo";
        String user="postgres";
        String password=System.getenv("DB_PASSWORD");
        if(password==null){
            System.out.println("Введите пароль пользователя postgres (при вводе символы скрыты).");
            password=new String(System.console().readPassword());
        }
        try(var c=DriverManager.getConnection(base+"postgres",user,password);var s=c.createStatement()){
            try(var r=s.executeQuery("SELECT 1 FROM pg_database WHERE datname='sverka_demo'")){
                if(!r.next()) s.executeUpdate("CREATE DATABASE sverka_demo");
            }
        }
        var pb=new ProcessBuilder("java","-cp","pg.jar","Tax.java").inheritIO();
        pb.environment().put("DB_PASSWORD",password);
        pb.environment().put("DB_USER",user);
        pb.environment().put("DB_URL",base+db);
        var app=pb.start();
        Runtime.getRuntime().addShutdownHook(new Thread(app::destroy));
        URI address=URI.create("http://127.0.0.1:8080/");
        for(int i=0;i<80 && app.isAlive();i++){
            Thread.sleep(250);
            try(var stream=address.toURL().openStream()){
                if(!new String(stream.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8).contains("Сверка"))continue;
                System.out.println("Откройте "+address+"  Остановка: Ctrl+C");
                if(Desktop.isDesktopSupported())Desktop.getDesktop().browse(address);
                break;
            }catch(Exception e){ }
        }
        System.exit(app.waitFor());
    }
}
