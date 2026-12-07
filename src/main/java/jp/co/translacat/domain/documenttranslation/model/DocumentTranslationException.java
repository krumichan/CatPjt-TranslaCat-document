package jp.co.translacat.domain.documenttranslation.model;

/** 문서 API에서 외부에 공개하는 안정적인 실패 코드다. */
public final class DocumentTranslationException extends RuntimeException {
    private final Kind kind;
    private final String code;

    /** 내부 저장·모델 예외나 파일 내용을 전달하지 않고 공개할 실패만 생성한다. */
    public DocumentTranslationException(Kind kind, String code) {
        super(code);
        this.kind = kind;
        this.code = code;
    }

    public Kind kind() {
        return kind;
    }

    public String code() {
        return code;
    }

    /** 진입점이 전송 계층의 응답으로 매핑하는 실패 유형이다. */
    public enum Kind {
        UNSUPPORTED_FORMAT, INVALID, MISSING, CONFLICT, LIMIT, UNAVAILABLE, EXPIRED,
        TOO_LARGE, TRANSFER_TIMEOUT, METHOD_NOT_ALLOWED, RANGE_NOT_SATISFIABLE, PRECONDITION_FAILED
    }
}
