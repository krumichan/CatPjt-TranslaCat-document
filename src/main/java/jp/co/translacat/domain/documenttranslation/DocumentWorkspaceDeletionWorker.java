package jp.co.translacat.domain.documenttranslation;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Core が依頼した退会を文書 DB と自分のストレージだけで再実行可能に処理する。 */
final class DocumentWorkspaceDeletionWorker {
    private final JdbcTemplate jdbc;
    private final DocumentAccountCleanup cleanup;
    private final DocumentOwnerTransfers transfers;
    private long cursor;

    // 文書 DB の処理待ち状態と、同じプロセスの転送ゲートを使う。
    DocumentWorkspaceDeletionWorker(JdbcTemplate jdbc, DocumentAccountCleanup cleanup, DocumentOwnerTransfers transfers) {
        this.jdbc = jdbc;
        this.cleanup = cleanup;
        this.transfers = transfers;
    }

    // 未完了 owner を循環して、リースが開いた owner が後続の回収を止めないようにする。
    @Scheduled(fixedDelay = 3_000, initialDelay = 3_000)
    void reapDeletionWorkspaces() {
        List<Long> owners = jdbc.queryForList("""
                SELECT owner_id FROM document_owner_fence
                WHERE deletion_state='DELETING' AND owner_id>? ORDER BY owner_id LIMIT 8
                """, Long.class, cursor);
        if (owners.isEmpty()) {
            cursor = 0;
            return;
        }

        // 回収前に job のリースを無効にする。DB に出ていない途中の転送も終了を待つ。
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        for (long owner : owners) {
            if (System.nanoTime() >= deadline) {
                return;
            }
            cursor = owner;
            var transfer = transfers.deletion(owner);
            if (!transfer.tryLock()) {
                continue;
            }
            try {
                cleanup.fenceJobs(owner);
                if (cleanup.discardTransient(owner, deadline)) {
                    cleanup.finish(owner);
                }
            } catch (IOException retryLater) {
                // 物理削除を確認できない場合は参照と DELETING 状態を次の sweep へ残す。
            } finally {
                transfer.unlock();
            }
        }
    }
}