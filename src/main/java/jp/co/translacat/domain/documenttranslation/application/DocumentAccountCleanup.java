package jp.co.translacat.domain.documenttranslation.application;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

/** 계정 정리에 필요한 파일 삭제를 수행하고 확인된 결과만 저장소에 알린다. */
public final class DocumentAccountCleanup {
    private final DocumentDeletions deletions;
    private final DocumentWorkspace transientFiles;

    /** 저장 파일을 처리하되 소유자 상태와 트랜잭션은 저장 포트를 사용한다. */
    public DocumentAccountCleanup(DocumentDeletions deletions, DocumentWorkspace transientFiles) {
        this.deletions = deletions;
        this.transientFiles = transientFiles;
    }

    // owner가 소유한 로컬 작업 폴더를 정리한다. deadline은 System.nanoTime() 기준이다.
    // 로컬에서 정리할 참조가 모두 없어졌으면 true, 기한이 지났거나 남은 참조가 있으면 false다.
    // 파일 정리 중 IOException이 발생하면 해당 작업의 DB 참조를 지우지 않는다.
    public boolean discardTransient(long owner, long deadline) throws IOException {
        // DB에 등록된 로컬 작업만 대상으로 삼아 다른 계정이나 프로세스의 폴더로 범위가 퍼지지 않게 한다.
        List<UUID> jobs = deletions.localWorkspaces(owner);
        if (jobs.isEmpty()) {
            return true;
        }

        for (UUID job : jobs) {
            if (System.nanoTime() >= deadline) {
                return false;
            }

            // 전송 중인 핸들이 있으면 파일이 남을 수 있으므로 실제 삭제 결과를 다시 확인한다.
            transientFiles.discard(job);
            if (transientFiles.hasWorkspace(job)) {
                continue;
            }

            // 물리 파일이 사라진 다음에만 참조를 지운다. 실패 시 다음 정리에서 다시 발견할 수 있다.
            deletions.forgetWorkspace(owner, job);
        }

        // 일부 작업을 건너뛴 경우가 있으므로 DB에서 남은 참조를 기준으로 완료를 판정한다.
        return deletions.localWorkspaces(owner).isEmpty();
    }
}
