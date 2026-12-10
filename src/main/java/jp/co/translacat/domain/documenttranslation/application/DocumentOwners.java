package jp.co.translacat.domain.documenttranslation.application;

import java.util.function.Supplier;

/** 文書の受付権限と退会の順番を確定するポート。 */
public interface DocumentOwners {
    /** 退会の受理と直列化し、無効なら操作を実行せず denied を返す。 */
    <T> T whenActive(long owner, T denied, Supplier<T> operation);

    /** 認証された利用者の本文を受信する前に退会状態を検査する。 */
    boolean acceptsRequests(long owner);

    /** Core の退会要求を冪等に受理し、永続化した状態を返す。 */
    State requestDeletion(long owner);

    /** 退会に関する文書サービスの永続状態。 */
    enum State { ACTIVE, DELETING, DELETED }
}
