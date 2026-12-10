package jp.co.translacat.domain.documenttranslation.application;

import java.util.Optional;

/** Core が管理する現在のセッションを、文書所有者 ID に解決する境界。 */
public interface DocumentIdentity {
    /**
     * Bearer を検証し、有効なセッションのユーザー ID を返す。
     * @param token Bearer 接頭辞を除いた、受信時の access token
     * @return 署名、セッションまたはアカウントが無効なら empty
     * @throws DocumentIdentityUnavailable Core の応答を信頼できない場合
     */
    Optional<Long> resolve(String token) throws DocumentIdentityUnavailable;
}
