package io.github.lunasaw.voglander.web.api.vision.plugin.intake;

import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.service.AuthService;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import io.github.lunasaw.voglander.manager.manager.VisionPluginIntakeManager;
import io.github.lunasaw.voglander.repository.vision.VisionPluginIntakeStore;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

class VisionPluginIntakeControllerTest {
    private static final String API="/api/v1/vision/plugin-imports";
    @TempDir Path home;

    @Test void adminOnlyZipReceiveAndNoPublicWorkerReceiptRoute() throws Exception {
        var source=new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:"+home.resolve("api.db"));
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.26-vision-plugin-intake.sql")).execute(source);
        var intake=new VisionPluginIntake(new VisionPluginIntakeManager(new VisionPluginIntakeStore(new JdbcTemplate(source))),
            home.resolve("private"),"site-a","",null,java.time.Clock.systemUTC());
        var auth=(AuthService)Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{AuthService.class},(proxy,method,args) -> {
            if (!"getUserByToken".equals(method.getName())) throw new UnsupportedOperationException(method.getName());
            var user=new UserDTO();user.setId("admin".equals(args[0])?1L:2L);user.setStatus(1);return user;
        });
        var mvc=standaloneSetup(new VisionPluginIntakeController(auth,intake)).build();
        mvc.perform(post(API).contentType("application/zip").content(VisionPluginIntakeTest.ZIP)).andExpect(status().isForbidden());
        mvc.perform(post(API).header("Authorization","Bearer viewer").contentType("application/zip").content(VisionPluginIntakeTest.ZIP))
            .andExpect(status().isForbidden());
        mvc.perform(post(API).header("Authorization","Bearer admin").contentType("application/json").content("{\"url\":\"file:///tmp/x\"}"))
            .andExpect(status().isUnsupportedMediaType());
        var upload=mvc.perform(post(API).header("Authorization","Bearer admin").contentType("application/zip").content(VisionPluginIntakeTest.ZIP))
            .andExpect(status().isAccepted()).andExpect(header().string("Cache-Control","no-store"))
            .andExpect(jsonPath("$.data.state").value("QUARANTINED"))
            .andExpect(jsonPath("$.data.path").doesNotExist()).andReturn();
        var json=new com.fasterxml.jackson.databind.ObjectMapper().readTree(upload.getResponse().getContentAsString());
        String ticket=json.path("data").path("ticket").asText();
        mvc.perform(get(API+"/"+ticket).header("Authorization","Bearer admin")).andExpect(status().isOk())
            .andExpect(jsonPath("$.data.state").value("QUARANTINED"));
        var transport=new VisionPluginValidatorTransport(intake,new com.fasterxml.jackson.databind.ObjectMapper(),
            home.resolve("not-configured.sock"),"site-a",java.time.Duration.ofMillis(100));
        var validation=standaloneSetup(new VisionPluginValidationController(auth,transport)).build();
        validation.perform(post(API+"/"+ticket+"/validate")).andExpect(status().isForbidden());
        validation.perform(post(API+"/"+ticket+"/validate").header("Authorization","Bearer admin")
            .queryParam("url","file:///tmp/example")).andExpect(status().isBadRequest());
        validation.perform(post(API+"/"+ticket+"/validate").header("Authorization","Bearer admin"))
            .andExpect(status().isServiceUnavailable());
        mvc.perform(post(API+"/"+ticket+"/receipt").header("Authorization","Bearer admin").contentType("application/json")
            .content("{}")).andExpect(status().isNotFound());
    }
}
