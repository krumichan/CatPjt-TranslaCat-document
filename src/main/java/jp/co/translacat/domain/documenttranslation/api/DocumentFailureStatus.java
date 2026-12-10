package jp.co.translacat.domain.documenttranslation.api;

import jp.co.translacat.domain.documenttranslation.model.DocumentTranslationException;

import org.springframework.http.HttpStatus;

/** 문서 작업의 실패 유형을 기존 REST 상태로 매핑한다. */
final class DocumentFailureStatus {
    private DocumentFailureStatus() {}

    // 상태와 공개 오류 코드를 독립적으로 보존한다.
    static HttpStatus from(DocumentTranslationException.Kind kind) {
        return switch (kind) {
            case UNSUPPORTED_FORMAT -> HttpStatus.UNSUPPORTED_MEDIA_TYPE;
            case INVALID -> HttpStatus.BAD_REQUEST;
            case MISSING -> HttpStatus.NOT_FOUND;
            case CONFLICT -> HttpStatus.CONFLICT;
            case LIMIT -> HttpStatus.TOO_MANY_REQUESTS;
            case UNAVAILABLE -> HttpStatus.SERVICE_UNAVAILABLE;
            case EXPIRED -> HttpStatus.GONE;
            case TOO_LARGE -> HttpStatus.PAYLOAD_TOO_LARGE;
            case TRANSFER_TIMEOUT -> HttpStatus.REQUEST_TIMEOUT;
            case METHOD_NOT_ALLOWED -> HttpStatus.METHOD_NOT_ALLOWED;
            case RANGE_NOT_SATISFIABLE -> HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE;
            case PRECONDITION_FAILED -> HttpStatus.PRECONDITION_FAILED;
        };
    }
}
