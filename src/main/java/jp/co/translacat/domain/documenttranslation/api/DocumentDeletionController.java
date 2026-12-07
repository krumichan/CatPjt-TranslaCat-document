package jp.co.translacat.domain.documenttranslation.api;

import jp.co.translacat.domain.documenttranslation.application.DocumentOwners;

import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** Core の退会 worker から、再送できる文書削除要求を受け取る内部 REST 境界。 */
@RestController
public final class DocumentDeletionController {
    static final String BASE = "/internal/v1/document/account-deletions";
    private final DocumentOwners owners;

    // Core の workflow 状態を読み込まず文書サービス自身の退会状態を返す。
    DocumentDeletionController(DocumentOwners owners) {
        this.owners = owners;
    }

    /**
     * 新しい文書処理を閉じる。物理削除中は 202 を返し、同じ owner の再送は完了後に 200 を返す。
     * @param owner Core が退会を確定した既存のアカウント ID
     * @return このサービスの削除進行状況
     */
    @PostMapping(BASE + "/{owner}")
    ResponseEntity<DeletionResponse> request(@PathVariable long owner) {
        // 不正なアカウント ID では削除状態を作らず、入力エラーを返す。
        if (owner <= 0) {
            return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).build();
        }

        // 同じ owner の再送は保存済みの状態で判定する。物理削除の完了までは 202 を返す。
        var state = owners.requestDeletion(owner);
        return ResponseEntity.status(state == DocumentOwners.State.DELETED ? 200 : 202)
                .cacheControl(CacheControl.noStore())
                .body(new DeletionResponse(state.name()));
    }

    // Core は一時的な JDBC 障害の後も同じ owner で安全に再試行できる。
    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<Void> unavailable() {
        return ResponseEntity.status(503).cacheControl(CacheControl.noStore()).build();
    }

    record DeletionResponse(String status) {
    }
}
