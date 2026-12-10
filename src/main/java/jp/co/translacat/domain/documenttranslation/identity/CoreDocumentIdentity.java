package jp.co.translacat.domain.documenttranslation.identity;

import jp.co.translacat.domain.documenttranslation.application.DocumentIdentity;
import jp.co.translacat.domain.documenttranslation.application.DocumentIdentityUnavailable;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.channel.ChannelOption;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.Optional;

/** 認証サーバーに元の access token を渡し、文書本体とアカウント DB を転送しない。 */
public final class CoreDocumentIdentity implements DocumentIdentity {
    private static final int MAX_RESPONSE_BYTES = 16 * 1024;

    private final WebClient client;
    private final URI endpoint;
    private final String serviceKey;
    private final ObjectMapper mapper;

    // 証明書とサーバー名を既定の truststore で検証する固定 HTTPS endpoint を構成する。
    public CoreDocumentIdentity(String url, String serviceKey, ObjectMapper mapper) {
        // 認証ヘッダーを送る前提として、認証先を一つの HTTPS URI に制限する。
        endpoint = URI.create(url);
        if (!"https".equals(endpoint.getScheme())
                || endpoint.getHost() == null
                || endpoint.getUserInfo() != null
                || endpoint.getQuery() != null
                || endpoint.getFragment() != null
                || endpoint.getPath().isBlank()
                || serviceKey.isBlank()) {
            throw new IllegalArgumentException("Document identity requires an HTTPS endpoint and service credential");
        }
        this.serviceKey = serviceKey;
        this.mapper = mapper;

        // 認証先の障害時にアップロード処理を待たせ続けない。redirect へ認証を再送しない。
        var transport = HttpClient.create().disableRetry(true).followRedirect(false)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 2_000);
        client = WebClient.builder().clientConnector(new ReactorClientHttpConnector(transport))
                .codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(MAX_RESPONSE_BYTES)).build();
    }

    /** {@inheritDoc} */
    @Override
    public Optional<Long> resolve(String token) {
        // 元の認証情報を固定の認証先へ送り、本文は所有者を判断するためにだけ取得する。
        try {
            return client.get().uri(endpoint).headers(headers -> {
                headers.setBearerAuth(token);
                headers.set("X-API-KEY", serviceKey);
            }).exchangeToMono(response -> {
                // 認証拒否を空の結果とし、障害とは区別する。成功時だけ上限内の本文を解析する。
                int status = response.statusCode().value();
                if (status == 401 || status == 403) {
                    return Mono.just(Optional.<Long>empty());
                }
                if (status != 200) {
                    return Mono.error(new DocumentIdentityUnavailable());
                }
                return response.bodyToMono(byte[].class).map(this::readOwner)
                        .switchIfEmpty(Mono.error(new DocumentIdentityUnavailable()));
            }).block(Duration.ofSeconds(3));
        } catch (RuntimeException unavailable) {
            throw new DocumentIdentityUnavailable();
        }
    }

    // 現在の所有者を示す数値 ID だけ利用し、不正な成功 response は 503 にする。
    private Optional<Long> readOwner(byte[] body) {
        try {
            var identity = mapper.readTree(body);
            if (identity != null
                    && identity.path("userId").isIntegralNumber()
                    && identity.path("userId").canConvertToLong()
                    && identity.path("userId").longValue() > 0) {
                return Optional.of(identity.path("userId").longValue());
            }
        } catch (IOException malformed) {
            throw new DocumentIdentityUnavailable();
        }
        throw new DocumentIdentityUnavailable();
    }
}
