package jp.co.translacat.domain.documenttranslation.application;

import jp.co.translacat.domain.documenttranslation.model.DocumentJob;
import jp.co.translacat.domain.documenttranslation.model.DocumentJobPolicy;
import jp.co.translacat.domain.documenttranslation.model.DocumentTranslationException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** 인증된 문서 작업과 한 번만 수령할 수 있는 로컬 결과를 관리한다. */
public final class DocumentTranslationService {
    private static final Logger LOGGER = LoggerFactory.getLogger(DocumentTranslationService.class);
    private static final Set<String> FORMATS = Set.of("pptx", "docx", "xlsx");
    private static final Set<String> LANGUAGES = Set.of("ja", "ko", "en");

    private final DocumentJobs repository;
    private final DocumentWorkspace files;
    private final DocumentOwners writes;
    private final Clock clock;

    // 파일은 전용 작업 공간에 쓰며 문서 DB의 소유자 잠금으로 퇴회 요청과 순서를 정한다.
    public DocumentTranslationService(DocumentJobs repository, DocumentWorkspace files,
            DocumentOwners writes, Clock clock) {
        this.repository = repository;
        this.files = files;
        this.writes = writes;
        this.clock = clock;
    }

    // 외부 연결에서는 제한된 메모리만 사용하고, 계정 잠금 아래에서 완료된 원본을 접수한다.
    // 인증된 계정 ID와 요청 키, 단조 시계 기준 수신 기한을 받는다. 같은 입력의 재요청은 기존 작업을 반환한다.
    public DocumentJob submit(long owner, UUID key, InputStream input, String format, String source, String target,
            long deadline) {
        // 이미 삭제된 계정과 지원하지 않는 포맷·언어는 본문을 읽거나 작업 ID를 만들기 전에 거절한다.
        requireActive(owner);
        if (format == null || !FORMATS.contains(format)) {
            throw error(DocumentTranslationException.Kind.UNSUPPORTED_FORMAT, "UNSUPPORTED_FORMAT");
        }

        String language = source == null ? "auto" : source;
        if (target == null || !LANGUAGES.contains(target) || !("auto".equals(language) || LANGUAGES.contains(language))
                || target.equals(language)) {
            throw error(DocumentTranslationException.Kind.INVALID, "INVALID_LANGUAGE_PAIR");
        }

        // 연결 중단 또는 계정 삭제 중에는 네트워크 수신이 파일이나 계정 잠금을 보유하지 않는다.
        UUID id = UUID.randomUUID();
        boolean accepted = false;
        try {
            byte[] body = receive(input, deadline);
            String requestShape = requestShape(format, language, target, body.length);
            String fingerprint = HexFormat.of().formatHex(sha256(body));

            // 원본 쓰기·작업 등록과 계정 삭제 승인은 같은 소유자 잠금 아래에서 순서를 정한다.
            DocumentJob persisted = writes.whenActive(owner, null, () -> admit(
                    owner, id, key, format, language, target, body, requestShape, fingerprint));
            if (persisted == null) {
                throw error(DocumentTranslationException.Kind.MISSING, "JOB_NOT_FOUND");
            }

            accepted = id.equals(persisted.id());
            return persisted;
        } catch (IOException unavailable) {
            throw error(DocumentTranslationException.Kind.UNAVAILABLE, "SERVICE_UNAVAILABLE");
        } finally {
            if (!accepted) {
                discardWorkspace(owner, id);
            }
        }
    }

    // 완전히 수신한 입력만 계정이 활성 상태인 같은 트랜잭션에서 파일과 작업으로 등록한다.
    private DocumentJob admit(long owner, UUID id, UUID key, String format, String source, String target,
            byte[] body, String requestShape, String fingerprint) {
        // 같은 요청 키를 먼저 조회한다. 원본 해시까지 같은 요청에서 임시 파일과 대기 작업을 중복 생성하지 않는다.
        Optional<DocumentJob> previous = repository.findByKey(owner, key);
        if (previous.isPresent()) {
            DocumentJob prior = previous.get();
            if (!prior.requestHash().equals(requestShape) || !files.matchesSource(prior.id(), fingerprint)) {
                throw error(DocumentTranslationException.Kind.CONFLICT, "IDEMPOTENCY_KEY_CONFLICT");
            }
            return prior;
        }

        // 디스크 쓰기의 범위는 이미 제한된 바이트 사본 하나이며 네트워크 I/O를 기다리지 않는다.
        try {
            Instant now = clock.instant();
            Instant expiry = now.plusSeconds(DocumentJobPolicy.JOB_SECONDS);
            files.create(id, body.length);
            files.retainUntil(id, expiry);
            try (var lease = files.use(id)) {
                Files.write(files.source(id), body, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                        LinkOption.NOFOLLOW_LINKS);
                files.identifySource(id, fingerprint);
                // 완성된 원본과 해시가 준비된 뒤에만 대기 작업을 등록해 실행기가 불완전한 원본을 열지 않게 한다.
                DocumentJob job = queued(id, owner, key, requestShape, format, source, target, body.length, now, expiry);
                if (!repository.insert(job)) {
                    throw error(DocumentTranslationException.Kind.MISSING, "JOB_NOT_FOUND");
                }
                return job;
            }
        } catch (DuplicateKeyException duplicate) {
            throw error(DocumentTranslationException.Kind.LIMIT, "ACTIVE_JOB_LIMIT");
        } catch (IOException unavailable) {
            throw error(DocumentTranslationException.Kind.UNAVAILABLE, "SERVICE_UNAVAILABLE");
        }
    }

    // 요청자가 소유하고 계정 삭제로 차단되지 않은 작업만 조회한다.
    public DocumentJob get(long owner, UUID id) {
        return repository.findOwned(owner, id)
                .orElseThrow(() -> error(DocumentTranslationException.Kind.MISSING, "JOB_NOT_FOUND"));
    }

    // 대기 작업과 미수령 결과는 즉시 정리하고 실행 중인 작업은 처리기에 취소를 전한다.
    // 호출자는 소유 계정과 작업 ID를 넘긴다. 취소를 요청한 뒤 확정 상태를 조회하고 더 취소할 수 없으면 충돌을 반환한다.
    public DocumentJob cancel(long owner, UUID id) {
        Instant now = clock.instant();
        repository.requestCancel(owner, id, now);
        // 요청 후 확정된 상태에서 원본 표시를 확인한다. 처리기가 아직 취소 중인 경우 작업 공간을 여기서 지우지 않는다.
        DocumentJob current = get(owner, id);
        if (current.state() == DocumentJob.State.CANCELLED) {
            if (DocumentJobPolicy.inputMarker(id).equals(current.inputKey())) {
                discardWorkspace(owner, id);
            }
        } else if (current.state() != DocumentJob.State.CANCELLING || !current.expiresAt().isAfter(now)) {
            throw error(DocumentTranslationException.Kind.CONFLICT, "INVALID_JOB_STATE");
        }
        return current;
    }

    // 소유자가 수령을 확정하면 제한된 응답 메모리로만 가져오고 네트워크 전송 전 파일을 정리한다.
    // 결과를 한 번만 가져갈 수 있다. 만료·이미 수령한 결과는 410, 아직 받을 수 없는 상태는 409를 반환한다.
    public Download download(long owner, UUID id) {
        DocumentJob job = get(owner, id);
        Instant now = clock.instant();
        if (!job.expiresAt().isAfter(now) || job.state() == DocumentJob.State.EXPIRED
                || job.state() == DocumentJob.State.SUCCEEDED && job.outputKey() == null) {
            throw error(DocumentTranslationException.Kind.EXPIRED, "FILE_EXPIRED");
        }
        if (job.state() != DocumentJob.State.SUCCEEDED || !DocumentJobPolicy.resultMarker(id).equals(job.outputKey())
                || job.outputBytes() == null || job.outputBytes() <= 0 || job.outputBytes() > DocumentJobPolicy.MAX_UPLOAD_BYTES) {
            throw error(DocumentTranslationException.Kind.CONFLICT, "INVALID_JOB_STATE");
        }

        // 조회 이후 취소·만료·다른 다운로드가 이겼다면 파일 사용권조차 얻지 않는다.
        if (!repository.claimOutput(owner, id, DocumentJobPolicy.resultMarker(id), clock.instant())) {
            throw error(DocumentTranslationException.Kind.EXPIRED, "FILE_EXPIRED");
        }

        boolean removed = false;
        try {
            requireActive(owner);
            // 메타데이터보다 한 바이트 더 읽어 잘리거나 부풀려진 결과를 모두 감지한다. 정확한 분량만 전송할 수 있다.
            byte[] content;
            try (var stream = files.openResult(id)) {
                content = stream.readNBytes(Math.toIntExact(job.outputBytes() + 1));
                if (content.length != job.outputBytes()) {
                    throw error(DocumentTranslationException.Kind.UNAVAILABLE, "SERVICE_UNAVAILABLE");
                }
            }

            // 실제 작업 공간이 사라졌음을 확인한 경우에만 응답에 바이트를 넘긴다.
            files.discard(id);
            if (files.hasWorkspace(id)) {
                throw new IOException("Document result cleanup did not complete");
            }

            removed = true;
            forgetWorkspace(owner, id);

            // 로컬 복사 중 계정 삭제가 접수되었다면 파일은 지우고 응답은 제공하지 않는다.
            requireActive(owner);
            String fileName = "document." + job.targetLanguage() + "." + job.format();
            return new Download(content, fileName, job.format());
        } catch (NoSuchFileException missing) {
            throw error(DocumentTranslationException.Kind.EXPIRED, "FILE_EXPIRED");
        } catch (IOException unavailable) {
            throw error(DocumentTranslationException.Kind.UNAVAILABLE, "SERVICE_UNAVAILABLE");
        } finally {
            if (!removed) {
                discardWorkspace(owner, id);
            }
        }
    }

    // 일회성 파일 생성 또는 정리가 끝난 작업의 로컬 참조를 없앤다.
    public void discardWorkspace(long owner, UUID id) {
        try {
            files.discard(id);
            if (!files.hasWorkspace(id)) {
                forgetWorkspace(owner, id);
            }
        } catch (IOException unavailable) {
            LOGGER.warn("Document transient cleanup deferred jobId={}", id);
        }
    }

    // 이미 끝난 파일 삭제와 별개로, DB가 잠시 응답하지 않는 경우 메타데이터 정리만 다시 시도한다.
    private void forgetWorkspace(long owner, UUID id) {
        try {
            repository.forgetWorkspace(owner, id, clock.instant());
        } catch (DataAccessException unavailable) {
            LOGGER.warn("Document workspace metadata cleanup deferred jobId={}", id);
        }
    }

    // 선언된 길이와 무관하게 10 MiB 및 수신 기한을 적용하고 소켓 대기 중 작업 파일을 만들지 않는다.
    private static byte[] receive(InputStream input, long deadline) throws IOException {
        var body = new ByteArrayOutputStream();
        byte[] buffer = new byte[64 * 1024];
        while (System.nanoTime() - deadline < 0) {
            int count = input.read(buffer);
            // read가 반환되기까지 기한이 지날 수 있다. 그때는 EOF나 새 바이트를 성공으로 처리하지 않는다.
            if (System.nanoTime() - deadline >= 0) {
                break;
            }
            if (count == -1) {
                if (body.size() == 0) {
                    throw error(DocumentTranslationException.Kind.INVALID, "INVALID_REQUEST");
                }
                return body.toByteArray();
            }
            if (body.size() + count > DocumentJobPolicy.MAX_UPLOAD_BYTES) {
                throw error(DocumentTranslationException.Kind.TOO_LARGE, "FILE_TOO_LARGE");
            }

            body.write(buffer, 0, count);
        }
        throw error(DocumentTranslationException.Kind.TRANSFER_TIMEOUT, "TRANSFER_TIMEOUT");
    }

    // 멱등 충돌 확인에는 문서 내용이나 파일명에 의존하지 않는 요청 형태만 쓴다.
    private static String requestShape(String format, String source, String target, long size) {
        String description = "transient-v1:" + format + ":" + source + ":" + target + ":" + size;
        byte[] digest = sha256(description.getBytes(StandardCharsets.US_ASCII));
        return HexFormat.of().formatHex(digest);
    }

    // 원본 지문과 접수 키의 기존 SHA-256 바이트 계약을 유지한다.
    private static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 is required", unavailable);
        }
    }

    // 신규 작업 행에 사용할 범용 이름과 파일 내용이 없는 임시 작업 식별자를 정의한다.
    private static DocumentJob queued(UUID id, long owner, UUID key, String requestShape, String format,
            String source, String target, long size, Instant now, Instant expiry) {
        return new DocumentJob(id, owner, null, key, requestShape, format, "document." + format, source, target,
                DocumentJob.State.QUEUED, DocumentJobPolicy.inputMarker(id), "0".repeat(64), size, null, null, null, null, 0,
                List.of(), null, null, null, 0, now, expiry);
    }

    // 탈퇴가 진행 중인 계정은 로컬 파일 생성과 수령 모두를 차단한다.
    private void requireActive(long owner) {
        if (!Boolean.TRUE.equals(writes.whenActive(owner, false, () -> true))) {
            throw error(DocumentTranslationException.Kind.MISSING, "JOB_NOT_FOUND");
        }
    }

    private static DocumentTranslationException error(DocumentTranslationException.Kind kind, String code) {
        return new DocumentTranslationException(kind, code);
    }

    /** DB에 재공개할 수 없는 현재 응답의 제한된 메모리 사본이다. */
    public record Download(byte[] content, String fileName, String format) {}
}
