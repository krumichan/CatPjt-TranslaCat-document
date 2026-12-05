package jp.co.translacat.domain.documenttranslation;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

/** 계정 삭제에서 문서 작업의 공개를 차단하고 도메인 저장소의 객체와 기록을 삭제한다. */
@Component
final class DocumentAccountCleanup {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final DocumentOwnerFence accounts;
    private final DocumentWorkspace transientFiles;

    // Core BE が確定した退会状態を参照し、このサービスで開いた作業領域を回収する。
    DocumentAccountCleanup(JdbcTemplate jdbc, PlatformTransactionManager manager, DocumentOwnerFence accounts,
            DocumentWorkspace transientFiles) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(manager);
        this.accounts = accounts;
        this.transientFiles = transientFiles;
    }

    // 탈퇴 상태를 잠근 상태에서 기존 작업과 재접수를 분리하고, 열린 작업 임대를 차단한다.
    void fenceJobs(long owner) {
        transactions.executeWithoutResult(status -> {
            requireDeletion(owner);
            jdbc.update("""
                    UPDATE document_translation_job
                    SET status='CANCELLED', lease_token=NULL, lease_until=NULL,
                        updated_at=UTC_TIMESTAMP(6), finished_at=UTC_TIMESTAMP(6)
                    WHERE owner_id=? AND status IN ('QUEUED','VALIDATING','TRANSLATING','REPACKING','CANCELLING')
                    """, owner);
        });
    }

    // 소유 프로세스에서만 실제 파일을 지운다. 전송 중이면 다음 회수까지 참조를 보존한다.
    boolean discardTransient(long owner, long deadline) throws IOException {
        List<UUID> jobs = localWorkspaces(owner);
        if (jobs.isEmpty()) {
            return true;
        }
        for (UUID job : jobs) {
            if (System.nanoTime() >= deadline) {
                return false;
            }
            transientFiles.discard(job);
            if (transientFiles.hasWorkspace(job)) {
                continue;
            }
            transactions.executeWithoutResult(status -> {
                requireDeletion(owner);
                jdbc.update("""
                        UPDATE document_translation_job SET input_key=NULL, output_key=NULL, output_sha256=NULL
                        WHERE owner_id=? AND id=? AND input_key=CONCAT('ephemeral-', id)
                        """, owner, job.toString());
            });
        }
        return localWorkspaces(owner).isEmpty();
    }

    // 物理ファイルの参照が全て消えた場合にだけ行を消し、Core に完了を返せる状態へ進める。
    void finish(long owner) {
        transactions.executeWithoutResult(status -> {
            requireDeletion(owner);
            Integer pending = jdbc.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM document_translation_job
                            WHERE owner_id=? AND (input_key IS NOT NULL OR output_key IS NOT NULL))
                        OR EXISTS(SELECT 1 FROM document_translation_object_write WHERE owner_id=?)
                        OR EXISTS(SELECT 1 FROM document_translation_batch batch
                            JOIN document_translation_job job ON job.id=batch.job_id WHERE job.owner_id=?)
                    """, Integer.class, owner, owner, owner);
            if (Integer.valueOf(0).equals(pending)) {
                jdbc.update("DELETE FROM document_translation_job WHERE owner_id=?", owner);
                accounts.completeDeletion(owner);
            }
        });
    }

    // DB의 확인된 계정 소유 관계에서만 실제 로컬 작업 폴더 ID를 얻는다.
    private List<UUID> localWorkspaces(long owner) {
        return jdbc.query("""
                SELECT id FROM document_translation_job
                WHERE owner_id=? AND input_key=CONCAT('ephemeral-', id) ORDER BY id LIMIT 40
                """, (row, index) -> UUID.fromString(row.getString(1)), owner);
    }

    // 삭제가 접수되지 않은 계정의 파일은 정리 요청이 와도 지우지 않는다.
    private void requireDeletion(long owner) {
        if (!accounts.lockDeletionAccepted(owner)) {
            throw new IllegalStateException("Document cleanup requires an accepted account deletion");
        }
    }

}
