package io.github.lunasaw.voglander.web.api;
import io.github.lunasaw.voglander.common.util.PasswordUtils;
import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
@Configuration(proxyBeanMethods=false)
public class ScenarioSeed {
    @Bean
    ApplicationRunner prepare287(JdbcTemplate db) {
        return args -> {
            if (!"1".equals(System.getenv("VGL_287_ISOLATED"))) throw new IllegalStateException("offline only");
            String file = db.queryForObject("SELECT file FROM pragma_database_list WHERE name='main'", String.class);
            if (!Path.of(file).toRealPath().startsWith("/runtime/")) throw new IllegalStateException("unexpected db");
            String plain = Files.readString(Path.of("/seed/password"));
            String name = Files.readString(Path.of("/seed/username"));
            db.update("INSERT INTO tb_user (username,password,status) VALUES (?,?,0)",name,PasswordUtils.encode(plain));
            db.update("INSERT INTO tb_menu(id,parent_id,menu_code,menu_name,menu_type,permission) VALUES (11,0,'TestQuery','Query',3,'Test:Query'),(12,0,'TestExport','Export',3,'Test:Export')");
            Files.createFile(Path.of("/runtime/ready287"));
        };
    }
}
