package jp.co.translacat.domain.documenttranslation.application;

import jp.co.translacat.domain.documenttranslation.model.DocumentJob;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 所有者の境界、実行権、結果の一回受取りを保存する文書仕事ポート。 */
public interface DocumentJobs {
    /** 同じ利用者が送った既存の再送キーを調べる。 */
    Optional<DocumentJob> findByKey(long ownerId, UUID key);

    /** 利用者と仕事 ID が一致する行だけを返す。 */
    Optional<DocumentJob> findOwned(long ownerId, UUID id);

    /** 所有者が受付可能な間に、割当済みの仕事を永続化する。 */
    boolean insert(DocumentJob job);

    /** 処理可能な一件を取得し、変更ごとに必要な実行権を付与する。 */
    Optional<DocumentJob> claim(Instant now);

    /** 現在の実行権を再確認してから工程と進捗を記録する。 */
    boolean progress(DocumentJob job, DocumentJob.State stage, int total, int completed, String model, Instant now);

    /** 現在の所有者だけが実行権を延長できる。 */
    boolean renew(DocumentJob job, Instant now);

    /** 同じ実行権で翻訳を続行できるかを検査する。 */
    boolean canTranslate(DocumentJob job, Instant now);

    /** 現在の工程で所有者と実行権が有効か検査する。 */
    boolean canRun(DocumentJob job, DocumentJob.State stage, Instant now);

    /** 確定した結果と警告を、実行権が有効な場合だけ公開する。 */
    boolean succeed(DocumentJob job, String key, long bytes, List<DocumentJob.Warning> warnings, Instant now);

    /** 有効な一回分の結果受け取りを原子的に確保する。 */
    boolean claimOutput(long ownerId, UUID id, String expectedOutputKey, Instant now);

    /** 同じ実行権に失敗と公開コードを保存する。 */
    void fail(DocumentJob job, String errorCode, Instant now);

    /** 本人の仕事に停止要求を永続化する。 */
    boolean requestCancel(long ownerId, UUID id, Instant now);

    /** 回収した取消処理に終了状態を記録する。 */
    void completeCancel(DocumentJob job, Instant now);

    /** 期限切れの仕事、実行権と結果を見直す。 */
    void sweep(Instant now);

    /** 再起動で使えなくなった一時作業領域への参照を無効化する。 */
    void invalidateEphemeralJobs(Instant now);

    /** 旧ストレージの仕事が新規処理に混ざらないよう隔離する。 */
    void fenceLegacyJobs(Instant now);

    /** 残った一時フォルダの清掃候補を安定順で返す。 */
    List<WorkspaceCleanup> findWorkspaceCleanup(UUID afterId, int limit);

    /** 削除確認済みの作業領域への参照だけを解除する。 */
    void forgetWorkspace(long ownerId, UUID id, Instant now);

    /** 保管期間の過ぎた最終状態を整理する。 */
    void removeOldMetadata(Instant now);

    /** 物理作業領域を検査してから別取引で参照を解除するための候補。 */
    record WorkspaceCleanup(UUID id, long ownerId, DocumentJob.State state) {}
}
