package jp.co.translacat.domain.documenttranslation;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.MultipartConfigElement;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.file.Path;

/** 独立した文書プロセスの HTTP、ストレージ、所有者境界を組み立てる。 */
@Import({
        DocumentAccountCleanup.class,
        DocumentDeletionController.class,
        DocumentTranslationConfiguration.class,
        DocumentTranslationController.class,
        DocumentWorkerSecurity.class
})
public class DocumentWorkerConfiguration {

    // workspace を開いて前プロセスの job を無効化する前に実マウントを検査する。
    @Bean
    static BeanFactoryPostProcessor enforceNoSwapBeforeWorkspace() {
        return beans -> beans.getBeanDefinition("documentTransientFiles").setDependsOn("documentNoSwapPolicy");
    }

    // 専用 Linux の保護条件か、起動しないかを workspace を作る前に決める。
    @Bean
    static DocumentNoSwapPolicy documentNoSwapPolicy(
            @Value("${translacat.document-translation.enabled:false}") boolean enabled,
            @Value("${translacat.document-translation.temporary-directory:}") String configured,
            Environment environment) throws IOException {
        if (!enabled || configured.isBlank()
                || !"volatile".equals(environment.getProperty("translacat.document-translation.runtime-profile"))) {
            throw new IllegalStateException("Document worker requires its dedicated volatile workspace");
        }
        return DocumentNoSwapPolicy.verify(Path.of(configured));
    }

    // Core がセッションを判定する。ここでは issuer の署名鍵やアカウント DB を使わない。
    @Bean
    DocumentIdentity documentIdentity(ObjectMapper mapper,
            @Value("${document.identity-url}") String url,
            @Value("${document.identity-api-key}") String apiKey) {
        return new CoreDocumentIdentity(url, apiKey, mapper);
    }

    // Spring の全体 multipart resolver は使わず、認証済みの旧文書ルートだけが getParts を呼ぶ。
    @Bean
    MultipartConfigElement documentServletMultipartLimits() {
        return LegacyDocumentUpload.servletLimits();
    }

    // 文書 DB の owner lock を、受付・job 遷移・退会完了のすべてで共有する。
    @Bean
    DocumentOwnerFence documentOwners(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        return new DocumentOwnerFence(jdbc, new TransactionTemplate(manager));
    }

    // DB 行に現れる前の転送も退会 sweep が待つよう worker と HTTP が同じゲートを使う。
    @Bean
    DocumentOwnerTransfers documentOwnerTransfers() {
        return new DocumentOwnerTransfers();
    }

    // 退会 worker は文書 DB の未完了要求だけを読み、自身の workspace を回収する。
    @Bean
    DocumentWorkspaceDeletionWorker documentWorkspaceDeletionWorker(JdbcTemplate jdbc, DocumentAccountCleanup cleanup,
            DocumentOwnerTransfers transfers) {
        return new DocumentWorkspaceDeletionWorker(jdbc, cleanup, transfers);
    }
}
