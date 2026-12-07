package jp.co.translacat.domain.documenttranslation.worker;

import jp.co.translacat.domain.documenttranslation.application.DocumentAccountCleanup;
import jp.co.translacat.domain.documenttranslation.application.DocumentDeletions;
import jp.co.translacat.domain.documenttranslation.application.DocumentOwnerTransfers;

import org.springframework.scheduling.annotation.Scheduled;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Core が依頼した退会を文書 DB と自分のストレージだけで再実行可能に処理する。 */
public final class DocumentWorkspaceDeletionWorker {
    private final DocumentDeletions deletions;
    private final DocumentAccountCleanup cleanup;
    private final DocumentOwnerTransfers transfers;
    private long cursor;

    // 文書 DB の処理待ち状態と、同じプロセスの転送ゲートを使う。
    public DocumentWorkspaceDeletionWorker(DocumentDeletions deletions, DocumentAccountCleanup cleanup, DocumentOwnerTransfers transfers) {
        this.deletions = deletions;
        this.cleanup = cleanup;
        this.transfers = transfers;
    }

    // 未完了 owner を循環して、リースが開いた owner が後続の回収を止めないようにする。
    @Scheduled(fixedDelay = 3_000, initialDelay = 3_000)
    void reapDeletionWorkspaces() {
        List<Long> owners = deletions.pendingOwners(cursor);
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
                deletions.fenceJobs(owner);
                if (cleanup.discardTransient(owner, deadline)) {
                    deletions.finish(owner);
                }
            } catch (IOException retryLater) {
                // 物理削除を確認できない場合は参照と DELETING 状態を次の sweep へ残す。
            } finally {
                transfer.unlock();
            }
        }
    }
}
