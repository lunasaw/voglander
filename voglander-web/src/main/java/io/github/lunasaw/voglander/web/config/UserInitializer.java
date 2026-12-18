package io.github.lunasaw.voglander.web.config;

import io.github.lunasaw.voglander.manager.manager.UserManager;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;

/**
 * 用户初始化器
 * 系统启动时自动创建默认管理员账户
 *
 * @author luna
 */
@Slf4j
@Component
public class UserInitializer implements CommandLineRunner {

    @org.springframework.beans.factory.annotation.Value("${voglander.bootstrap.admin-password:}")
    private String initialPassword;

    @Autowired
    private UserManager userManager;

    @Override
    public void run(String... args) throws Exception {
        try {
            userManager.initializeDefaultAdmin(initialPassword);
        } catch (Exception e) {
            if (initialPassword != null && !initialPassword.isEmpty()) {
                throw new IllegalStateException("无法初始化管理员账户", e);
            }
            log.error("初始化默认管理员账户时发生错误", e);
        }
    }
}
