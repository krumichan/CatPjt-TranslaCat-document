package jp.co.translacat.domain.documenttranslation.application;

import java.util.List;
import java.util.UUID;

/** 受理済みのアカウント退会とファイル清掃をつなぐ永続化ポート。 */
public interface DocumentDeletions {
    /** 未完了の所有者をカーソルから昇順に返す。 */
    List<Long> pendingOwners(long cursor);
    /** 所有者のロック中に既存の全実行権を取り消す。 */
    void fenceJobs(long owner);
    /** 指定所有者の DB 上に残っているローカル作業を返す。 */
    List<UUID> localWorkspaces(long owner);
    /** 物理削除を確認した後だけ指定作業への参照を解放する。 */
    void forgetWorkspace(long owner, UUID job);
    /** 参照がすべて消えた場合に限って同じ取引内で退会を完了する。 */
    void finish(long owner);
}
