package jp.co.translacat.domain.documenttranslation;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.function.Supplier;

/** 文書 DB 内で受付・応答と Core から届いた退会要求を直列化する。 */
final class DocumentOwnerFence {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    // ロックと退会状態は文書サービスが所有する JDBC トランザクションに限定する。
    DocumentOwnerFence(JdbcTemplate jdbc, TransactionTemplate transactions) {
        this.jdbc = jdbc;
        this.transactions = transactions;
    }

    // 受付前に明示的に適用された文書専用スキーマがあることを確認する。
    void requireSchema() {
        jdbc.queryForList("SELECT owner_id, deletion_state FROM document_owner_fence WHERE 1=0");
    }

    // 現在のトランザクションが終わるまで owner の書き込みと退会要求の順番を保持する。
    boolean lockActive(long owner) {
        return lock(owner) == State.ACTIVE;
    }

    // 同じトランザクションで owner を確認してから job を参照または変更する。
    <T> T whenActive(long owner, T denied, Supplier<T> operation) {
        return transactions.execute(status -> lockActive(owner) ? operation.get() : denied);
    }

    // Core が要求した退会だけを workspace と DB の掃除に進める。
    boolean lockDeletionAccepted(long owner) {
        return lock(owner) != State.ACTIVE;
    }

    // 未登録の owner も同じ主キーで直列化する。再送は現在の進行状態を返す。
    State requestDeletion(long owner) {
        return transactions.execute(status -> {
            State state = lock(owner);
            if (state == State.ACTIVE) {
                jdbc.update("UPDATE document_owner_fence SET deletion_state='DELETING' WHERE owner_id=?", owner);
                return State.DELETING;
            }
            return state;
        });
    }

    // 認証確認済みのリクエストもすでに退会処理中なら本文を読む前に拒否する。
    boolean acceptsRequests(long owner) {
        return jdbc.queryForList("SELECT deletion_state FROM document_owner_fence WHERE owner_id=?",
                String.class, owner).stream().noneMatch(state -> !State.ACTIVE.name().equals(state));
    }

    // 物理ファイルと参照が消えたトランザクションでのみ完了を記録する。
    void completeDeletion(long owner) {
        if (lock(owner) == State.DELETING) {
            jdbc.update("UPDATE document_owner_fence SET deletion_state='DELETED' WHERE owner_id=?", owner);
        }
    }

    // 通常の状態ポーリングで書き込みを行わず、作成は owner をロックする処理に限定する。
    private State lock(long owner) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            throw new IllegalStateException("Document owner fence requires a writable transaction");
        }
        jdbc.update("""
                INSERT INTO document_owner_fence (owner_id, deletion_state) VALUES (?, 'ACTIVE')
                ON DUPLICATE KEY UPDATE owner_id=owner_id
                """, owner);
        String state = jdbc.queryForObject("SELECT deletion_state FROM document_owner_fence WHERE owner_id=? FOR UPDATE",
                String.class, owner);
        return State.valueOf(state);
    }

    enum State {
        ACTIVE, DELETING, DELETED
    }
}
