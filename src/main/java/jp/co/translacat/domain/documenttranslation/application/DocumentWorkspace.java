package jp.co.translacat.domain.documenttranslation.application;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.Instant;
import java.util.UUID;

/** 文書本体を保持する作業領域。呼び出し側は物理削除できた後に DB の参照を解放する。 */
public interface DocumentWorkspace {
    /** 指定サイズの入力を受け取るディレクトリを確保する。未確保時は例外を返す。 */
    Path create(UUID job, long inputBytes) throws IOException;

    /** 保持中のリースの下で Office 処理に渡す入力ファイルを解決する。 */
    Path source(UUID job) throws IOException;

    /** 保持中のリースの下で Office 再パック先を解決する。 */
    Path result(UUID job) throws IOException;

    /** 変換後のダウンロードが原本を参照しない段階で原本を削除する。 */
    void deleteSource(UUID job) throws IOException;

    /** 同じ受付 key を再送した場合にだけ使う揮発性の原本指紋を記録する。 */
    void identifySource(UUID job, String digest) throws IOException;

    /** 同じ原本が保持されている間だけ再送を判断できる。 */
    boolean matchesSource(UUID job, String digest);

    /** 結果または原本が使用可能でいられる期限を更新する。 */
    void retainUntil(UUID job, Instant expiresAt) throws IOException;

    /** 呼び出し側がリースを閉じるまで物理削除を延期する。 */
    Lease use(UUID job) throws IOException;

    /** 作業領域を回収対象にする。リースがあれば最後の解放まで待つ。 */
    void discard(UUID job) throws IOException;

    /** 回収が済むまで true を返し、DB 参照の先行解放を防ぐ。 */
    boolean hasWorkspace(UUID job) throws IOException;

    /** 完成結果の read lease を開く。呼び出し側はストリームを必ず閉じる。 */
    InputStream openResult(UUID job) throws IOException;

    /** 期限切れや延期された物理削除を進める。 */
    void reap(Instant now) throws IOException;

    /** ファイルが読み書きされている間だけ保持する作業領域の参照。 */
    interface Lease extends AutoCloseable {
        /** 参照を解放し、延期していた掃除を進める。 */
        @Override
        void close();
    }
}
