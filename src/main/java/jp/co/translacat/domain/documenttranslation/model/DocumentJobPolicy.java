package jp.co.translacat.domain.documenttranslation.model;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** 접수·워커·저장소에서 공유하는 작업 기한과 임시 결과의 참조 형식이다. */
public final class DocumentJobPolicy {
    public static final long MAX_UPLOAD_BYTES = 10L * 1024 * 1024;
    public static final long JOB_SECONDS = 180;
    public static final long RESULT_SECONDS = 120;
    public static final long TRANSFER_NANOS = TimeUnit.SECONDS.toNanos(60);

    private DocumentJobPolicy() {}

    /** 업로드가 가리키는 전용 임시 공간을 저장 행에서 식별한다. */
    public static String inputMarker(UUID id) {
        return "ephemeral-" + id;
    }

    /** 수령 가능한 임시 결과와 이전 저장 참조를 구분한다. */
    public static String resultMarker(UUID id) {
        return "ephemeral-result-" + id;
    }

    // 문서 응답에는 공급자나 파일시스템 오류의 원문을 포함하지 않는다.
}
