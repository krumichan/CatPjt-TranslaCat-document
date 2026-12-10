package jp.co.translacatdocument;

import jp.co.translacat.domain.documenttranslation.config.DocumentWorkerConfiguration;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;

import java.util.Map;

/** 문서 전용 컨테이너에서 명시한 웹과 JDBC 모듈만 시작한다. */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@EnableWebSecurity
@Import(DocumentWorkerConfiguration.class)
@ImportAutoConfiguration({
        PropertyPlaceholderAutoConfiguration.class,
        ServletWebServerFactoryAutoConfiguration.class,
        DispatcherServletAutoConfiguration.class,
        WebMvcAutoConfiguration.class,
        HttpMessageConvertersAutoConfiguration.class,
        JacksonAutoConfiguration.class,
        DataSourceAutoConfiguration.class,
        DataSourceTransactionManagerAutoConfiguration.class,
        JdbcTemplateAutoConfiguration.class
})
public class DocumentWorkerApplication {

    /**
     * 문서 전용 프로퍼티와 기존 DB 인증 설정으로 독립 프로세스를 시작한다.
     *
     * @param args 문서 컨테이너에 공급한 Spring Boot 인자
     */
    public static void main(String[] args) {
        var application = new SpringApplication(DocumentWorkerApplication.class);
        // Spring의 외부 설정을 읽기 전에 문서 워커 전용 설정 이름을 기본값으로 등록한다.
        application.setDefaultProperties(Map.of(
                "spring.config.name", "document-worker",
                "spring.main.banner-mode", "off",
                "spring.main.log-startup-info", "false"
        ));
        application.run(args);
    }
}
