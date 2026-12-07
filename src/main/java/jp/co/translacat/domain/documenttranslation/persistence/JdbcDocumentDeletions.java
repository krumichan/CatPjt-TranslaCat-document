package jp.co.translacat.domain.documenttranslation.persistence;

import jp.co.translacat.domain.documenttranslation.application.DocumentDeletions;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;

/** 계정 삭제 상태와 작업 참조를 같은 JDBC 트랜잭션으로 보존한다. */
public final class JdbcDocumentDeletions implements DocumentDeletions {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final DocumentOwnerFence accounts;

    /** 퇴회와 작업 갱신에 동일한 DB의 잠금을 사용한다. */
    public JdbcDocumentDeletions(JdbcTemplate jdbc, PlatformTransactionManager manager, DocumentOwnerFence accounts) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(manager);
        this.accounts = accounts;
    }

    // 탈퇴 상태를 잠근 상태에서 기존 작업과 재접수를 분리하고, 열린 작업 임대를 차단한다.
    @Override
    public void fenceJobs(long owner) {
        transactions.executeWithoutResult(status -> {
            // 탈퇴 접수 행이 잠긴 상태에서 임대를 무효화해야 기존 워커가 취소한 작업을 다시 완료할 수 없다.
            requireDeletion(owner);
            jdbc.update("""
                    UPDATE document_translation_job
                    SET status='CANCELLED', lease_token=NULL, lease_until=NULL,
                        updated_at=UTC_TIMESTAMP(6), finished_at=UTC_TIMESTAMP(6)
                    WHERE owner_id=? AND status IN ('QUEUED','VALIDATING','TRANSLATING','REPACKING','CANCELLING')
                    """, owner);
        });
    }

    @Override
    public List<Long> pendingOwners(long cursor) {
        return jdbc.queryForList("""
                SELECT owner_id FROM document_owner_fence
                WHERE deletion_state='DELETING' AND owner_id>? ORDER BY owner_id LIMIT 8
                """, Long.class, cursor);
    }

    @Override
    public void forgetWorkspace(long owner, UUID job) {
        transactions.executeWithoutResult(status -> {
            requireDeletion(owner);
            jdbc.update("""
                    UPDATE document_translation_job SET input_key=NULL, output_key=NULL, output_sha256=NULL
                    WHERE owner_id=? AND id=? AND input_key=CONCAT('ephemeral-', id)
                    """, owner, job.toString());
        });
    }

    // 삭제가 접수된 owner의 저장 파일·쓰기 기록·배치가 모두 정리되면 DB 작업과 완료 상태를 갱신한다.
    // 남은 참조가 있으면 상태를 보존해 다음 정리가 이어지게 한다.
    @Override
    public void finish(long owner) {
        transactions.executeWithoutResult(status -> {
            requireDeletion(owner);

            // 소유자 상태가 잠긴 동안 모든 저장 참조를 확인해야 완료 판정과 새 쓰기가 엇갈리지 않는다.
            Integer pending = jdbc.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM document_translation_job
                            WHERE owner_id=? AND (input_key IS NOT NULL OR output_key IS NOT NULL))
                        OR EXISTS(SELECT 1 FROM document_translation_object_write WHERE owner_id=?)
                        OR EXISTS(SELECT 1 FROM document_translation_batch batch
                            JOIN document_translation_job job ON job.id=batch.job_id WHERE job.owner_id=?)
                    """, Integer.class, owner, owner, owner);

            // 잔여 작업이 없는 경우에만 Core가 완료를 읽을 수 있도록 같은 트랜잭션에서 확정한다.
            if (Integer.valueOf(0).equals(pending)) {
                jdbc.update("DELETE FROM document_translation_job WHERE owner_id=?", owner);
                accounts.completeDeletion(owner);
            }
        });
    }

    // DB의 확인된 계정 소유 관계에서만 실제 로컬 작업 폴더 ID를 얻는다.
    @Override
    public List<UUID> localWorkspaces(long owner) {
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
