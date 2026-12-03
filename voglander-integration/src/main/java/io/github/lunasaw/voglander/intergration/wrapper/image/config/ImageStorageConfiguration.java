package io.github.lunasaw.voglander.intergration.wrapper.image.config;

import java.nio.file.Path;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Conditional;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import io.github.lunasaw.voglander.intergration.wrapper.image.storage.MinioImageStorageService;

import io.github.lunasaw.voglander.intergration.wrapper.image.storage.LocalImageStorageService;

/** Registers image configuration and the default local provider. */
@Configuration
@EnableConfigurationProperties(ImageProperties.class)
public class ImageStorageConfiguration {

    @Bean
    @Conditional(LocalImageStorageCondition.class)
    public LocalImageStorageService localImageStorageService(ImageProperties properties) {
        return new LocalImageStorageService(Path.of(properties.getStorage().getLocalRoot()),
            properties.getStorage().getWorkerNode());
    }

    @Bean
    @ConditionalOnProperty(name = "voglander.image.storage.provider", havingValue = "MINIO")
    public MinioImageStorageService minioImageStorageService(ImageProperties properties) {
        var storage = properties.getStorage();
        var minio = storage.getMinio();
        return new MinioImageStorageService(Path.of(storage.getLocalRoot(), "minio-staging"), storage.getWorkerNode(),
            minio.getEndpoint(), minio.getBucket(), minio.getAccessKey(), minio.getSecretKey());
    }
}
