package jp.co.translacat.domain.documenttranslation.api;

import jp.co.translacat.domain.documenttranslation.application.DocumentTranslationService;
import jp.co.translacat.domain.documenttranslation.config.DocumentTranslationCapacity;
import jp.co.translacat.domain.documenttranslation.model.DocumentJob;
import jp.co.translacat.domain.documenttranslation.model.DocumentJobPolicy;
import jp.co.translacat.domain.documenttranslation.model.DocumentTranslationException;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.UUID;
import java.util.concurrent.Semaphore;

/** JWT 사용자에게 문서 작업과 비공개 결과의 HTTP 진입점만 제공한다. */
@RestController
@RequestMapping(DocumentTranslationController.BASE)
@ConditionalOnProperty(name = "translacat.document-translation.enabled", havingValue = "true")
public class DocumentTranslationController {
    static final String BASE = "/api/v1/document-translations";

    private final DocumentTranslationService service;
    private final Clock clock;
    private final Semaphore uploadTransfers;
    private final Semaphore downloadTransfers;

    // 공용 인증 객체는 이 진입점에서만 사용한다.
    public DocumentTranslationController(DocumentTranslationService service, DocumentTranslationCapacity capacity) {
        this.service = service;
        this.clock = Clock.systemUTC();
        this.uploadTransfers = new Semaphore(capacity.uploads());
        this.downloadTransfers = new Semaphore(capacity.downloads());
    }

    /** Office 파일 하나를 요청 본문에서 읽어 소유자의 작업으로 접수한다. */
    @PostMapping(consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<DocumentJobResponse> submit(@AuthenticationPrincipal(expression = "id") Long ownerId,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestParam(name = "format", required = false) String format,
            @RequestParam(name = "sourceLanguage", required = false) String source,
            @RequestParam(name = "targetLanguage", required = false) String target, HttpServletRequest request) {
        // 길이를 생략한 요청도 서비스의 스트리밍 한도를 적용한다.
        if (request.getContentLengthLong() > DocumentJobPolicy.MAX_UPLOAD_BYTES) {
            throw new DocumentTranslationException(DocumentTranslationException.Kind.TOO_LARGE, "FILE_TOO_LARGE");
        }
        if (format == null || target == null || request.getParameterValues("format").length != 1
                || request.getParameterValues("targetLanguage").length != 1
                || source != null && request.getParameterValues("sourceLanguage").length != 1) {
            throw new DocumentTranslationException(DocumentTranslationException.Kind.INVALID, "INVALID_REQUEST");
        }

        return receiveUpload(deadline -> {
            try (var input = request.getInputStream()) {
                return service.submit(ownerId, uuid(idempotencyKey), input, format, source, target, deadline);
            }
        });
    }

    /** 이전 웹·모바일의 multipart 한 건을 읽고 동일한 작업으로 접수한다. */
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<DocumentJobResponse> submitLegacy(@AuthenticationPrincipal(expression = "id") Long ownerId,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            HttpServletRequest request) {
        // 파일 자체의 10MiB 한도는 두 방식이 같고, multipart 헤더 전체에는 별도 한도를 적용한다.
        if (request.getContentLengthLong() > LegacyDocumentUpload.MAX_REQUEST_BYTES) {
            throw new DocumentTranslationException(DocumentTranslationException.Kind.TOO_LARGE, "FILE_TOO_LARGE");
        }

        UUID key = uuid(idempotencyKey);
        return receiveUpload(deadline -> {
            var upload = LegacyDocumentUpload.read(request);
            try (var input = upload.file().getInputStream()) {
                return service.submit(ownerId, key, input, upload.format(), upload.source(), upload.target(), deadline);
            }
        });
    }

    // 업로드 두 방식의 본문 읽기를 같은 슬롯과 단조 시계 기한으로 제한한다.
    // 슬롯이 없거나 I/O가 중단되면 재요청 가능한 서비스 오류로 반환하고 슬롯은 항상 돌려준다.
    private ResponseEntity<DocumentJobResponse> receiveUpload(UploadAction upload) {
        if (!uploadTransfers.tryAcquire()) {
            throw new DocumentTranslationException(DocumentTranslationException.Kind.UNAVAILABLE, "SERVICE_UNAVAILABLE");
        }

        // 슬롯을 확보한 뒤에만 본문 처리 시간을 시작한다. 실패 경로에서도 다음 요청이 슬롯을 쓸 수 있게 한다.
        long deadline = System.nanoTime() + DocumentJobPolicy.TRANSFER_NANOS;
        try {
            return accepted(upload.submit(deadline));
        } catch (IOException disconnected) {
            throw new DocumentTranslationException(DocumentTranslationException.Kind.UNAVAILABLE, "SERVICE_UNAVAILABLE");
        } finally {
            uploadTransfers.release();
        }
    }

    @FunctionalInterface
    private interface UploadAction {
        // 업로드 슬롯의 절대 기한을 사용하고 파싱 또는 연결 오류를 호출자에게 넘긴다.
        DocumentJob submit(long deadline) throws IOException;
    }

    /** 인증한 계정이 소유한 단일 작업의 현재 상태를 반환한다. */
    @GetMapping("/{jobId}")
    public ResponseEntity<DocumentJobResponse> get(@AuthenticationPrincipal(expression = "id") Long ownerId,
            @PathVariable String jobId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(view(service.get(ownerId, uuid(jobId))));
    }

    /**
     * 인증한 계정의 작업에 취소를 요청한다. 취소가 확정됐으면 200, 진행 중이면 202로 현재 상태를 반환한다.
     * 작업 ID와 소유권을 먼저 검증하고, 처리 결과에는 캐시를 금지한다.
     */
    @PostMapping("/{jobId}/cancel")
    public ResponseEntity<DocumentJobResponse> cancel(@AuthenticationPrincipal(expression = "id") Long ownerId,
            @PathVariable String jobId) {
        DocumentJobResponse response = view(service.cancel(ownerId, uuid(jobId)));

        // 요청 유무와 취소 완료는 다르므로 실제 저장 상태를 기준으로 HTTP 상태를 선택한다.
        var status = response.status().equals("CANCELLED") ? HttpStatus.OK : HttpStatus.ACCEPTED;
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(response);
    }

    /**
     * 기존 재시도 요청의 키와 작업 소유권을 검사한 뒤 410을 반환한다. 새 작업을 만들려면 원본을 다시 올려야 한다.
     * 요청 키나 작업에 접근할 수 없다면 해당 검증 오류가 우선한다.
     */
    @PostMapping("/{jobId}/retry")
    public ResponseEntity<DocumentJobResponse> retry(@AuthenticationPrincipal(expression = "id") Long ownerId,
            @PathVariable String jobId, @RequestHeader(name = "Idempotency-Key", required = false) String key) {
        uuid(key);
        service.get(ownerId, uuid(jobId));

        // 소유한 작업에만 원본 재업로드 안내를 반환한다.
        throw new DocumentTranslationException(DocumentTranslationException.Kind.EXPIRED, "FILE_EXPIRED");
    }

    /** 소유자의 첫 전체 GET에 현재 응답용 메모리 사본을 보내고 다시 열 수 없는 파일은 정리한다. */
    @GetMapping("/{jobId}/download")
    public void download(@AuthenticationPrincipal(expression = "id") Long ownerId, @PathVariable String jobId,
            HttpServletRequest request, HttpServletResponse response) {
        // 사전 확인과 부분 요청이 일회 수령 기회를 먼저 사용하지 않도록 한다.
        if (!"GET".equals(request.getMethod())) {
            response.setHeader("Allow", "GET");
            throw new DocumentTranslationException(DocumentTranslationException.Kind.METHOD_NOT_ALLOWED, "INVALID_REQUEST");
        }
        if (request.getHeader("Range") != null) {
            throw new DocumentTranslationException(DocumentTranslationException.Kind.RANGE_NOT_SATISFIABLE, "INVALID_REQUEST");
        }
        if (request.getHeader("If-Match") != null
                || request.getHeader("If-None-Match") != null
                || request.getHeader("If-Modified-Since") != null
                || request.getHeader("If-Unmodified-Since") != null) {
            throw new DocumentTranslationException(DocumentTranslationException.Kind.PRECONDITION_FAILED, "INVALID_REQUEST");
        }

        // 파일 접근을 끝낸 뒤 보내므로 연결이 느려도 파일 사용권이 남지 않는다.
        if (!downloadTransfers.tryAcquire()) {
            throw new DocumentTranslationException(DocumentTranslationException.Kind.UNAVAILABLE, "SERVICE_UNAVAILABLE");
        }

        long deadline = System.nanoTime() + DocumentJobPolicy.TRANSFER_NANOS;
        try {
            var file = service.download(ownerId, uuid(jobId));
            response.setContentType(downloadMime(file.format()));
            response.setContentLengthLong(file.content().length);
            var name = ContentDisposition.attachment().filename(file.fileName(), StandardCharsets.UTF_8).build();
            response.setHeader("Content-Disposition", name.toString());
            response.setHeader("Cache-Control", "private, no-store");
            response.setHeader("Accept-Ranges", "none");
            sendBody(response.getOutputStream(), file.content(), deadline);
            response.flushBuffer();
        } catch (IOException disconnected) {
            if (!response.isCommitted()) {
                response.reset();
                throw new DocumentTranslationException(DocumentTranslationException.Kind.UNAVAILABLE, "SERVICE_UNAVAILABLE");
            }
        } finally {
            downloadTransfers.release();
        }
    }

    // 호출자가 준비한 출력에 바이트를 순서대로 보낸다. deadline은 System.nanoTime() 기준이며,
    // 쓰기 실패나 다음 청크를 보낼 기한이 지난 경우 IOException을 호출자에게 전달한다.
    private static void sendBody(OutputStream output, byte[] content, long deadline) throws IOException {
        int offset = 0;
        while (offset < content.length && System.nanoTime() - deadline < 0) {
            int length = Math.min(64 * 1024, content.length - offset);
            output.write(content, offset, length);
            offset += length;
        }

        // 마지막 쓰기가 끝난 시점도 확인해 전체 전송 제한을 일관되게 적용한다.
        if (System.nanoTime() - deadline >= 0) {
            throw new IOException("Document transfer deadline reached");
        }
    }

    /** 문서 기능이 공개할 실패 코드만 응답으로 변환한다. */
    @ExceptionHandler(DocumentTranslationException.class)
    public ResponseEntity<ErrorResponse> error(DocumentTranslationException failure) {
        return ResponseEntity.status(DocumentFailureStatus.from(failure.kind())).cacheControl(CacheControl.noStore())
                .body(new ErrorResponse(failure.code(), failure.code()));
    }

    /** JDBC 장애를 파일과 SQL 정보가 없는 일시 오류로 반환한다. */
    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<ErrorResponse> persistenceUnavailable() {
        return error(new DocumentTranslationException(DocumentTranslationException.Kind.UNAVAILABLE, "SERVICE_UNAVAILABLE"));
    }

    // 접수 응답은 작업 URL과 같은 JSON 상태를 제공한다.
    private ResponseEntity<DocumentJobResponse> accepted(DocumentJob job) {
        return ResponseEntity.accepted().location(URI.create(BASE + "/" + job.id()))
                .cacheControl(CacheControl.noStore()).body(view(job));
    }

    // 수령한 결과의 성공 메타데이터를 보존하고 수령 가능한 동안만 경로를 공개한다.
    private DocumentJobResponse view(DocumentJob job) {
        // 성공 메타데이터와 현재 결과 수령권을 구분한다. 파일이 아직 수령 가능할 때만 링크를 만든다.
        boolean ready = job.state() == DocumentJob.State.SUCCEEDED
                && DocumentJobPolicy.resultMarker(job.id()).equals(job.outputKey());
        boolean expired = ready && !clock.instant().isBefore(job.expiresAt());
        DocumentJob.State state = expired ? DocumentJob.State.EXPIRED : job.state();
        String downloadPath = ready && !expired
                ? BASE + "/" + job.id() + "/download" : null;
        return new DocumentJobResponse(
                job.id(),
                state.name(),
                job.format(),
                "document." + job.format(),
                job.sourceLanguage(),
                job.targetLanguage(),
                job.completedSegments(),
                job.totalSegments(),
                job.warnings(),
                state == DocumentJob.State.FAILED ? job.errorCode() : null,
                false,
                downloadPath,
                state == DocumentJob.State.SUCCEEDED ? job.outputBytes() : null,
                job.createdAt(),
                job.expiresAt());
    }

    // 서버에서 검증한 Office 형식에 해당하는 다운로드 MIME을 선택한다.
    private static String downloadMime(String format) {
        return switch (format) {
            case "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation";
            case "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            default -> throw new IllegalStateException("Unknown stored document format");
        };
    }

    // 표준 UUID의 축약 표기나 누락값을 성공으로 해석하지 않는다.
    private static UUID uuid(String raw) {
        try {
            if (raw != null) {
                UUID parsed = UUID.fromString(raw);
                if (parsed.toString().equalsIgnoreCase(raw)) {
                    return parsed;
                }
            }
        } catch (IllegalArgumentException malformed) {
            // 모든 UUID 오류는 같은 공개 응답을 사용한다.
        }
        throw new DocumentTranslationException(DocumentTranslationException.Kind.INVALID, "INVALID_REQUEST");
    }

    /** 서버·공급자의 원문을 포함하지 않는 문서 오류다. */
    public record ErrorResponse(String code, String message) {}
}
