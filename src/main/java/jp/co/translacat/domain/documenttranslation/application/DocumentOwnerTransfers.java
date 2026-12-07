package jp.co.translacat.domain.documenttranslation.application;

import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.stream.IntStream;

/** DB 登録前のアップロードも含め、退会完了が同じ owner の HTTP 転送を追い越さないようにする。 */
public final class DocumentOwnerTransfers {
    private final ReentrantReadWriteLock[] locks = IntStream.range(0, 64)
            .mapToObj(index -> new ReentrantReadWriteLock(true)).toArray(ReentrantReadWriteLock[]::new);

    // owner の request は認証のネットワーク待ちが終わった後にこの共有ゲートを取得する。
    public Lock request(long owner) {
        return stripe(owner).readLock();
    }

    // 退会 worker は tryLock で旧転送の終了を確認する。取れなければ次の sweep に回す。
    public Lock deletion(long owner) {
        return stripe(owner).writeLock();
    }

    // 休眠アカウントの数に応じてメモリが増えないよう固定数のゲートを使用する。
    private ReentrantReadWriteLock stripe(long owner) {
        return locks[Math.floorMod(Long.hashCode(owner), locks.length)];
    }
}
