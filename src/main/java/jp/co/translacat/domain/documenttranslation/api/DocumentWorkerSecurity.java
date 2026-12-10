package jp.co.translacat.domain.documenttranslation.api;

import jp.co.translacat.domain.documenttranslation.application.DocumentIdentity;
import jp.co.translacat.domain.documenttranslation.application.DocumentIdentityUnavailable;
import jp.co.translacat.domain.documenttranslation.application.DocumentOwnerTransfers;
import jp.co.translacat.domain.documenttranslation.application.DocumentOwners;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Optional;

/** 公開文書 API と内部退会 API に、それぞれの認証を適用する。 */
public class DocumentWorkerSecurity {
    private static final String PUBLIC_BASE = DocumentTranslationController.BASE;

    // 公開 API は Core の現行セッション、内部退会は専用サービス資格情報を要求する。
    @Bean
    SecurityFilterChain documentSecurity(HttpSecurity http, DocumentIdentity identity, DocumentOwners owners,
            DocumentOwnerTransfers transfers, @Value("${cors.allowed-origin:}") List<String> origins,
            @Value("${document.deletion-api-key}") String deletionKey) throws Exception {
        if (deletionKey.isBlank()) {
            throw new IllegalStateException("Document account deletion requires a service credential");
        }

        byte[] serviceCredential = deletionKey.getBytes(StandardCharsets.UTF_8);
        var cors = publicCors(origins);

        // Spring は文書本体を読む前の filter で所有者を確定し、内部キーを公開 API に流用しない。
        return http.cors(config -> config.configurationSource(cors))
                .csrf(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .sessionManagement(config -> config.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(config -> config.authenticationEntryPoint(
                        (request, response, failure) -> respond(response, HttpServletResponse.SC_UNAUTHORIZED)))
                .authorizeHttpRequests(request -> request
                        .requestMatchers(HttpMethod.POST, DocumentDeletionController.BASE + "/*")
                        .access((authentication, context) -> new AuthorizationDecision(
                                acceptsInternalKey(context.getRequest(), serviceCredential)))
                        .requestMatchers(PUBLIC_BASE, PUBLIC_BASE + "/**").authenticated()
                        .anyRequest().denyAll())
                .addFilterBefore(new DocumentAccessFilter(identity, owners, transfers),
                        UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(new DocumentUploadContentTypeFilter(), DocumentAccessFilter.class)
                .build();
    }

    // 明示的な HTTPS origin からの公開文書要求だけに CORS を返す。
    private static UrlBasedCorsConfigurationSource publicCors(List<String> origins) {
        for (String origin : origins) {
            URI uri = URI.create(origin);
            if (!"https".equals(uri.getScheme())
                    || uri.getHost() == null
                    || uri.getUserInfo() != null
                    || !uri.getPath().isEmpty()
                    || uri.getQuery() != null
                    || uri.getFragment() != null) {
                throw new IllegalStateException("Document CORS requires an exact HTTPS origin");
            }
        }

        // 設定の origin をすべて検証してから公開ルートにだけ CORS を登録する。内部退会のパスには適用しない。
        var cors = new CorsConfiguration();
        cors.setAllowedOrigins(origins);
        cors.setAllowedMethods(List.of("GET", "POST", "HEAD", "OPTIONS"));
        cors.setAllowedHeaders(List.of("Authorization", "Content-Type", "Idempotency-Key", "Range"));
        cors.setExposedHeaders(List.of("Retry-After", "Content-Disposition", "Location"));
        cors.setAllowCredentials(false);
        var paths = new UrlBasedCorsConfigurationSource();
        paths.registerCorsConfiguration(PUBLIC_BASE, cors);
        paths.registerCorsConfiguration(PUBLIC_BASE + "/**", cors);
        return paths;
    }

    // 退会キーを Bearer や owner ID から推定しない。固定値と比較する。
    private static boolean acceptsInternalKey(HttpServletRequest request, byte[] serviceCredential) {
        String actual = request.getHeader("X-API-KEY");
        return actual != null && MessageDigest.isEqual(serviceCredential, actual.getBytes(StandardCharsets.UTF_8));
    }

    // 認証先障害と無効なセッションを別の状態で返す。
    private static void respond(HttpServletResponse response, int status) {
        response.setHeader("Cache-Control", "no-store");
        if (status == HttpServletResponse.SC_SERVICE_UNAVAILABLE) {
            response.setHeader("Retry-After", "2");
        }
        response.setStatus(status);
    }

    /** 文書コントローラーが参照する、Core が確定した owner ID。 */
    public record DocumentPrincipal(Long id) {
        /** MVC の owner 式が参照する、検証済み ID を返す。 */
        public Long getId() {
            return id;
        }
    }

    private static final class DocumentAccessFilter extends OncePerRequestFilter {
        private final DocumentIdentity identity;
        private final DocumentOwners owners;
        private final DocumentOwnerTransfers transfers;

        // フィルターはセッション確認と文書 DB の退会ゲートだけを使用する。
        private DocumentAccessFilter(DocumentIdentity identity, DocumentOwners owners,
                DocumentOwnerTransfers transfers) {
            this.identity = identity;
            this.owners = owners;
            this.transfers = transfers;
        }

        /** {@inheritDoc} */
        @Override
        protected boolean shouldNotFilter(HttpServletRequest request) {
            String path = request.getRequestURI();
            return !(path.equals(PUBLIC_BASE) || path.startsWith(PUBLIC_BASE + "/"));
        }

        /** {@inheritDoc} */
        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            // 認証エラーではコントローラーに進まず、リクエスト body の読み取りを始めない。
            String header = request.getHeader("Authorization");
            Optional<Long> owner;
            try {
                owner = header != null && header.startsWith("Bearer ") && header.length() > 7
                        ? identity.resolve(header.substring(7)) : Optional.empty();
            } catch (DocumentIdentityUnavailable unavailable) {
                respond(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE);
                return;
            }
            if (owner.isEmpty()) {
                respond(response, HttpServletResponse.SC_UNAUTHORIZED);
                return;
            }

            // Core 確認と HTTP 受け入れの間に退会した場合、文書 DB のフェンスが勝つ。
            long ownerId = owner.get();
            var transfer = transfers.request(ownerId);
            transfer.lock();
            try {
                if (!owners.acceptsRequests(ownerId)) {
                    respond(response, HttpServletResponse.SC_UNAUTHORIZED);
                    return;
                }

                SecurityContextHolder.getContext().setAuthentication(
                        new UsernamePasswordAuthenticationToken(new DocumentPrincipal(ownerId), null, List.of()));
                chain.doFilter(request, response);
            } catch (DataAccessException unavailable) {
                if (response.isCommitted()) {
                    throw unavailable;
                }

                respond(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            } finally {
                transfer.unlock();
            }
        }
    }
}
