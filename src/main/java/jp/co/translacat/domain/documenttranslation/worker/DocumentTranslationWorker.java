package jp.co.translacat.domain.documenttranslation.worker;

import jp.co.translacat.domain.documenttranslation.application.DocumentJobs;
import jp.co.translacat.domain.documenttranslation.application.DocumentWorkspace;
import jp.co.translacat.domain.documenttranslation.config.DocumentTranslationCapacity;
import jp.co.translacat.domain.documenttranslation.model.DocumentJob;
import jp.co.translacat.domain.documenttranslation.model.DocumentJobPolicy;

import jp.co.translacat.domain.documenttranslation.format.DocumentFormatPort;
import jp.co.translacat.domain.documenttranslation.translation.DocumentTranslationGateway;
import jp.co.translacat.domain.documenttranslation.translation.DocumentTranslationGateway.Batch;
import jp.co.translacat.domain.documenttranslation.translation.DocumentTranslationGateway.Failure;
import jp.co.translacat.domain.documenttranslation.translation.DocumentTranslationGateway.Reason;
import jp.co.translacat.domain.documenttranslation.translation.DocumentTranslationGateway.RepairPlan;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/** 문서 접수와 번역을 실행 풀, 리스, 전체 마감으로 격리한다. */
public final class DocumentTranslationWorker implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(DocumentTranslationWorker.class);
    private static final int EFFECTIVE_BATCH_CONCURRENCY = 2;
    private static final int UNITS_PER_BATCH = 32;
    private static final int CHARACTERS_PER_BATCH = 4_000;
    private static final int WORKSPACE_CLEANUP_PAGE_SIZE = 64;

    private final DocumentJobs repository;
    private final DocumentWorkspace files;
    private final DocumentFormatPort formats;
    private final DocumentTranslationGateway translator;
    private final Clock clock;
    private final ExecutorService executor;
    private final ExecutorService batchExecutor;
    private final ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor();
    private final ExecutorService maintenance = Executors.newSingleThreadExecutor();
    private final AtomicBoolean cleaning = new AtomicBoolean();
    private final Semaphore slots;
    private UUID workspaceCleanupCursor;

    // 각 포트를 모듈의 작업 처리 흐름으로 연결한다.
    public DocumentTranslationWorker(DocumentJobs repository, DocumentWorkspace files,
            DocumentFormatPort formats, DocumentTranslationGateway translator, Clock clock, DocumentTranslationCapacity capacity) {
        // 같은 처리 한도에서 문서별 작업 풀과 번역 배치 풀을 만든다.
        int workers = capacity.workers();
        this.executor = Executors.newFixedThreadPool(workers);
        this.batchExecutor = Executors.newFixedThreadPool(workers * EFFECTIVE_BATCH_CONCURRENCY);
        this.slots = new Semaphore(workers);

        this.repository = repository;
        this.files = files;
        this.formats = formats;
        this.translator = translator;
        this.clock = clock;
    }

    /** 공유 스케줄러에서 업무 처리를 기다리지 않고 비어 있는 실행 슬롯에 넘긴다. */
    @Scheduled(fixedDelay = 1000)
    public void dispatch() {
        // 만료 상태를 먼저 갱신한다. 실행 슬롯을 얻은 경우에만 작업 행을 확보하고 제출하지 못한 슬롯은 돌려준다.
        repository.sweep(clock.instant());
        while (slots.tryAcquire()) {
            boolean submitted = false;
            try {
                var claimed = repository.claim(clock.instant());
                if (claimed.isEmpty()) {
                    return;
                }

                executor.submit(() -> execute(claimed.get()));
                submitted = true;
            } finally {
                if (!submitted) {
                    slots.release();
                }
            }
        }
    }

    /** 만료 파일을 회수하고 실제로 사라진 작업 공간의 DB 참조를 정리한다. */
    @Scheduled(fixedDelay = 5_000, initialDelay = 5_000)
    public void cleanExpired() {
        // 로컬 파일 삭제가 다른 업무의 공용 스케줄을 막지 않도록 한다.
        if (cleaning.compareAndSet(false, true)) {
            maintenance.submit(() -> {
                try {
                    cleanWorkspaces(clock.instant());
                } finally {
                    cleaning.set(false);
                }
            });
        }
    }

    // 단일 정리 실행기에서 로컬 삭제를 먼저 재시도한 뒤 DB 참조를 한 페이지씩 대조한다.
    public void cleanWorkspaces(Instant now) {
        // DB가 응답하지 않아도 로컬 파일의 만료 기한을 적용한다.
        try {
            files.reap(now);
        } catch (IOException unavailable) {
            LOGGER.warn("Document transient cleanup deferred");
        }

        // 삭제가 지연된 행이 뒤의 작업을 막지 않도록 한 순회가 끝날 때까지 다음 ID로 진행한다.
        List<DocumentJobs.WorkspaceCleanup> candidates;
        try {
            candidates = repository.findWorkspaceCleanup(workspaceCleanupCursor, WORKSPACE_CLEANUP_PAGE_SIZE);
        } catch (DataAccessException unavailable) {
            LOGGER.warn("Document workspace metadata scan deferred");
            return;
        }
        for (var candidate : candidates) {
            // 수령권이 이미 확보된 결과는 파일을 열기 전일 수 있으므로 부재만 확인한다.
            boolean discardAllowed = candidate.state() != DocumentJob.State.SUCCEEDED;
            if (confirmWorkspaceRemoved(candidate.id(), discardAllowed)) {
                forgetWorkspace(candidate.ownerId(), candidate.id(), now);
            }
        }
        workspaceCleanupCursor = candidates.size() == WORKSPACE_CLEANUP_PAGE_SIZE
                ? candidates.getLast().id() : null;
    }

    /** 파일 참조가 모두 정리된 상태 행을 보존 기한 이후에 회수한다. */
    @Scheduled(fixedDelay = 60_000, initialDelay = 30_000)
    public void cleanMetadata() {
        repository.removeOldMetadata(clock.instant());
    }

    // 현재 시도에서 사용한 임대와 로컬 사본을 종료 상태와 함께 정리한다.
    private void execute(DocumentJob job) {
        // 문서 I/O와 번역을 시작하기 전에 임대 갱신을 예약한다. 처리 종료 후에는 갱신을 멈추고 취소·파일 상태를 정리한다.
        var pulse = heartbeat.scheduleAtFixedRate(() -> renew(job), 10, 10, TimeUnit.SECONDS);
        boolean published = false;
        try {
            translate(job);
            published = true;
        } catch (JobFailure failure) {
            repository.fail(job, failure.code, clock.instant());
            LOGGER.info("Document job failed jobId={} code={}", job.id(), failure.code);
        } catch (LostLease superseded) {
            // 다른 시도가 인계했거나 취소된 작업에는 더 이상 쓰지 않는다.
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException failed) {
            repository.fail(job, "WORKER_UNAVAILABLE", clock.instant());
            LOGGER.warn("Document worker stopped jobId={} kind={}", job.id(), failed.getClass().getSimpleName());
        } finally {
            pulse.cancel(false);
            try {
                // 발행하지 못한 파일을 먼저 회수하고, 취소까지 확정된 뒤 참조를 정리한다.
                boolean removed = !published && confirmWorkspaceRemoved(job.id(), true);
                Instant now = clock.instant();
                repository.completeCancel(job, now);
                if (removed) {
                    forgetWorkspace(job.ownerId(), job.id(), now);
                }
            } finally {
                slots.release();
            }
        }
    }

    // 임대 저장이 잠시 실패해도 다음 갱신 기회를 두며 저장소가 최종 쓰기를 검증한다.
    private void renew(DocumentJob job) {
        try {
            repository.renew(job, clock.instant());
        } catch (RuntimeException unavailable) {
            LOGGER.warn("Document lease heartbeat failed jobId={}", job.id());
        }
    }

    // 검사·번역·재구성은 작업 DB의 클레임 트랜잭션 밖에서 처리한다.
    private void translate(DocumentJob job) throws IOException, InterruptedException {
        // 작업이 지금도 같은 시도에 속하는지 검증한다. 취소 또는 임대 상실 후에는 잠겨 있던 원본도 열지 않는다.
        if (!repository.canRun(job, DocumentJob.State.VALIDATING, clock.instant())) {
            throw new LostLease();
        }

        long bytes;
        List<DocumentJob.Warning> outputWarnings;
        try (var lease = files.use(job.id())) {
            // 업로드 때 만들어진 같은 작업의 원본만 읽고 검사한다.
            Path source = files.source(job.id());
            if (Files.size(source) != job.inputBytes()) {
                throw new JobFailure("WORKER_UNAVAILABLE");
            }

            DocumentFormatPort.Plan plan = read(job, source);
            List<List<DocumentFormatPort.Segment>> batches = split(plan.segments());
            int total = plan.segments().size();
            String model = job.modelRevision();
            advance(job, DocumentJob.State.TRANSLATING, total, 0, model);

            // 번역 조각의 검증과 선택 재시도는 현재 작업의 메모리에서만 수행한다.
            var completed = processBatches(job, batches, total, model);

            // 재패키징과 무결성 확인을 마치면 응답용 결과를 공개하기 전에 원본을 지운다.
            advance(job, DocumentJob.State.REPACKING, total, total, completed.model());
            Path output = files.result(job.id());
            try {
                outputWarnings = warnings(plan.warnings(), formats.write(plan, completed.translatedPieces(), output));
            } catch (IOException invalid) {
                throw new JobFailure("OUTPUT_INTEGRITY_FAILED");
            }
            bytes = Files.size(output);
            files.deleteSource(job.id());
        }

        // 성공 응답을 조회하는 순간에는 더 이상 원본 또는 결과를 쓰는 처리 사용권이 없다.
        publish(job, bytes, outputWarnings);
    }

    // 검사기의 실패 범위를 작업 오류로 변환하고 대상이 빈 파일도 안내한다.
    private DocumentFormatPort.Plan read(DocumentJob job, Path source) {
        try {
            DocumentFormatPort.Plan plan = formats.read(source, job.format());
            // 검사에 성공했더라도 번역할 본문이 없으면 배치 접수를 시작하지 않는다.
            if (plan.segments().isEmpty()) {
                throw new JobFailure("NO_TRANSLATABLE_TEXT");
            }
            return plan;
        } catch (DocumentFormatPort.Rejected rejected) {
            throw new JobFailure(rejected.reason().name());
        } catch (IOException malformed) {
            throw new JobFailure("INVALID_PACKAGE");
        }
    }

    // 문맥을 보존하는 세그먼트를 최대 개수 또는 입력 문자 수에서 나눈다.
    private static List<List<DocumentFormatPort.Segment>> split(List<DocumentFormatPort.Segment> segments) {
        if (segments.size() > 2_000) {
            throw new JobFailure(DocumentFormatPort.Rejection.DOCUMENT_SEGMENT_LIMIT.name());
        }

        var batches = new ArrayList<List<DocumentFormatPort.Segment>>();
        var current = new ArrayList<DocumentFormatPort.Segment>();
        int documentsCharacters = 0;
        int batchCharacters = 0;
        for (var segment : segments) {
            int length = segment.pieces().stream()
                    .mapToInt(piece -> piece.text().codePointCount(0, piece.text().length())).sum();
            documentsCharacters += length;
            if (length > 2_000) {
                throw new JobFailure(DocumentFormatPort.Rejection.DOCUMENT_UNIT_TEXT_LIMIT.name());
            }
            if (documentsCharacters > 30_000) {
                throw new JobFailure(DocumentFormatPort.Rejection.DOCUMENT_TEXT_LIMIT.name());
            }
            // 현재 조각을 추가하기 전에 한도를 가른다. 세그먼트 한 개를 임의로 나누지 않고 문서 순서를 유지한다.
            if (!current.isEmpty()
                    && (current.size() == UNITS_PER_BATCH || batchCharacters + length > CHARACTERS_PER_BATCH)) {
                batches.add(List.copyOf(current));
                current.clear();
                batchCharacters = 0;
            }
            current.add(segment);
            batchCharacters += length;
        }
        if (!current.isEmpty()) {
            batches.add(List.copyOf(current));
        }
        return batches;
    }

    // 문서 내부의 두 배치까지 병행하며 결과와 진행 상태는 원래 순서로 합친다.
    private Batch processBatches(DocumentJob job, List<List<DocumentFormatPort.Segment>> batches, int total,
            String revision) throws IOException, InterruptedException {
        var inFlight = new ArrayDeque<Future<Batch>>();
        var translated = new LinkedHashMap<String, String>();
        String model = revision;
        int completed = 0;
        int next = 0;
        try {
            while (next < Math.min(batches.size(), EFFECTIVE_BATCH_CONCURRENCY)) {
                inFlight.addLast(submitBatch(job, next, batches.get(next)));
                next++;
            }

            // 먼저 제출한 배치부터 소비해 완료 순서가 달라도 조각의 순서와 진행 수가 일정하게 전진하도록 한다.
            for (int index = 0; index < batches.size(); index++) {
                Batch result = await(inFlight.getFirst());
                inFlight.removeFirst();
                if (model != null && !model.equals(result.model())) {
                    throw new JobFailure("TRANSLATION_UNAVAILABLE");
                }

                // 같은 모델 버전의 결과만 합친다. 진행 기록이 성공한 뒤 새 배치를 넣어 취소된 작업의 추가 호출을 줄인다.
                model = result.model();
                translated.putAll(result.translatedPieces());
                completed += batches.get(index).size();
                advance(job, DocumentJob.State.TRANSLATING, total, completed, model);
                if (next < batches.size()) {
                    inFlight.addLast(submitBatch(job, next, batches.get(next)));
                    next++;
                }
            }
        } finally {
            inFlight.forEach(future -> future.cancel(true));
        }
        return new Batch(translated, model);
    }

    // 외부 번역 호출은 작업 스레드와 별도의 고정 슬롯을 사용한다.
    private Future<Batch> submitBatch(DocumentJob job, int index, List<DocumentFormatPort.Segment> segments) {
        return batchExecutor.submit(() -> batch(job, index, segments));
    }

    // 병렬 실행에서 작업 실패와 인터럽트를 호출자에게 그대로 전달한다.
    private static Batch await(Future<Batch> pending) throws IOException, InterruptedException {
        try {
            return pending.get();
        } catch (ExecutionException failed) {
            // 실행기 래퍼의 실패를 벗겨 작업 오류와 인터럽트를 처리하는 상위 정책까지 전달한다.
            Throwable cause = failed.getCause();
            if (cause instanceof IOException unavailable) {
                throw unavailable;
            }
            if (cause instanceof InterruptedException interrupted) {
                throw interrupted;
            }
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IOException("Document translation batch did not complete");
        }
    }

    // 현재 리스를 확인한 후 이 배치의 원문과 결과를 메모리 내 처리로 제한한다.
    private Batch batch(DocumentJob job, int number, List<DocumentFormatPort.Segment> units)
            throws InterruptedException {
        checkRunning(job);
        return call(job, number, units);
    }

    // 작업의 원래 마감과 현재 리스 안에서 배치를 번역한다. 재시도 가능한 실패만 한 번 더 요청한다.
    // 부분 번역이 유효하면 거절된 세그먼트만 다시 요청하고, 기한·리스 실패는 호출자에게 전달한다.
    private Batch call(DocumentJob job, int number, List<DocumentFormatPort.Segment> units)
            throws InterruptedException {
        Instant deadline = job.createdAt().plusSeconds(DocumentJobPolicy.JOB_SECONDS);
        String code = "TRANSLATION_UNAVAILABLE";
        RepairPlan repair = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            if (!clock.instant().isBefore(deadline)) {
                throw new JobFailure("TRANSLATION_TIMEOUT");
            }

            // 대기나 재시도 사이에 취소될 수 있으므로 공급자 요청 직전에 리스가 여전히 유효한지 확인한다.
            checkRunning(job);
            try {
                List<DocumentFormatPort.Segment> requested = repair == null ? units : repair.rejected();
                Batch translated = translator.translate(
                        job.id(),
                        number,
                        job.sourceLanguage(),
                        job.targetLanguage(),
                        requested,
                        deadline);
                if (repair != null) {
                    translated = mergeRepair(units, repair, translated);
                }
                return translated;
            } catch (Failure unavailable) {
                code = unavailable.reason() == Reason.TIMEOUT
                        ? "TRANSLATION_TIMEOUT" : "TRANSLATION_UNAVAILABLE";

                // 공급자가 제시한 대기 시간과 남은 기한이 모두 맞는 경우에만 재시도를 예약한다.
                Duration delay = unavailable.retryAfter() == null ? Duration.ofMillis(300) : unavailable.retryAfter();
                boolean retry = attempt == 0
                        && unavailable.retryable()
                        && clock.instant().plus(delay).isBefore(deadline);
                if (!retry) {
                    throw new JobFailure(code);
                }

                repair = unavailable.repairPlan();
                Thread.sleep(delay);
            } catch (IOException unavailable) {
                if (attempt == 0) {
                    Thread.sleep(300);
                }
            }
        }
        throw new JobFailure(clock.instant().isBefore(deadline) ? code : "TRANSLATION_TIMEOUT");
    }

    // 같은 모델과 빠짐없는 조각을 확인해 일부만 번역된 배치가 결과로 가지 않게 한다.
    private static Batch mergeRepair(List<DocumentFormatPort.Segment> original, RepairPlan plan, Batch repaired)
            throws Failure {
        if (!plan.accepted().model().equals(repaired.model())) {
            throw new Failure(Reason.CONFIGURATION, Duration.ZERO);
        }

        // 실패한 조각의 ID 집합과 보정 응답을 먼저 대조해, 허용한 범위를 벗어난 결과를 합치지 않는다.
        var expected = plan.rejected().stream()
                .flatMap(segment -> segment.pieces().stream())
                .map(DocumentFormatPort.Piece::id)
                .collect(Collectors.toSet());
        if (!expected.equals(repaired.translatedPieces().keySet())) {
            throw new Failure(Reason.INVALID_RESPONSE, Duration.ZERO);
        }

        // 성공 결과를 유지하고, 보정 응답이 같은 ID를 다시 쓰려고 하면 실패를 반환한다.
        var complete = new LinkedHashMap<>(plan.accepted().translatedPieces());
        for (var entry : repaired.translatedPieces().entrySet()) {
            if (complete.putIfAbsent(entry.getKey(), entry.getValue()) != null) {
                throw new Failure(Reason.INVALID_RESPONSE, Duration.ZERO);
            }
        }

        // 원래 요청의 전체 ID를 마지막에 확인해야 누락된 조각 없이 한 배치가 완성됐다고 판단할 수 있다.
        var originalIds = original.stream()
                .flatMap(segment -> segment.pieces().stream())
                .map(DocumentFormatPort.Piece::id)
                .collect(Collectors.toSet());
        if (!originalIds.equals(complete.keySet())) {
            throw new Failure(Reason.INVALID_RESPONSE, Duration.ZERO);
        }
        return new Batch(complete, repaired.model());
    }

    // 취소 또는 소유자 교체가 끝난 뒤 새 AI 요청을 시작하지 않는다.
    private void checkRunning(DocumentJob job) {
        if (!repository.canTranslate(job, clock.instant())) {
            throw new LostLease();
        }
    }

    // 유효한 기한과 리스에서 진행도를 저장한다. 마감이 지났으면 작업 시간 초과, 상태를 갱신하지 못했으면 리스 상실로 종료한다.
    private void advance(DocumentJob job, DocumentJob.State stage, int total, int completed, String model) {
        Instant now = clock.instant();
        if (!now.isBefore(job.createdAt().plusSeconds(DocumentJobPolicy.JOB_SECONDS))) {
            throw new JobFailure("TRANSLATION_TIMEOUT");
        }

        // 남은 시간이 있어도 현재 처리권이 확인되어야 진행을 공개한다.
        if (!repository.progress(job, stage, total, completed, model, now)) {
            throw new LostLease();
        }
    }

    // 원본이 사라진 뒤 일회 수령 기한을 설정하고 현재 리스로 결과를 공개한다.
    private void publish(DocumentJob job, long bytes, List<DocumentJob.Warning> warnings) throws IOException {
        if (bytes <= 0) {
            throw new JobFailure("OUTPUT_INTEGRITY_FAILED");
        }

        Instant now = clock.instant();
        if (!now.isBefore(job.createdAt().plusSeconds(DocumentJobPolicy.JOB_SECONDS))) {
            throw new JobFailure("TRANSLATION_TIMEOUT");
        }

        // 다운로드할 수 있는 상태를 기록하기 전에 파일 보관 기한을 설정해, 성공 조회가 돌아왔을 때 읽을 수 있게 한다.
        files.retainUntil(job.id(), now.plusSeconds(DocumentJobPolicy.RESULT_SECONDS));
        if (!repository.succeed(job, DocumentJobPolicy.resultMarker(job.id()), bytes, warnings, now)) {
            throw new LostLease();
        }
    }

    // 지울 수 있는 작업의 파일 회수를 시도한다. 작업 공간이 실제로 없는 경우만 true를 반환한다.
    // 사용 중이거나 I/O가 실패하면 호출자가 DB 참조를 보존하고 다음 순회에서 확인한다.
    private boolean confirmWorkspaceRemoved(UUID jobId, boolean discardAllowed) {
        try {
            if (discardAllowed) {
                files.discard(jobId);
            }

            // 삭제 요청만으로는 열린 파일의 사용권이 끝났다고 볼 수 없으므로 실제 경로의 상태를 확인한다.
            return !files.hasWorkspace(jobId);
        } catch (IOException unavailable) {
            LOGGER.warn("Document transient cleanup deferred jobId={}", jobId);
            return false;
        }
    }

    // DB가 잠시 응답하지 않으면 작업 행을 그대로 두어 다음 순회에서 다시 확인한다.
    private void forgetWorkspace(long ownerId, UUID jobId, Instant now) {
        try {
            repository.forgetWorkspace(ownerId, jobId, now);
        } catch (DataAccessException unavailable) {
            LOGGER.warn("Document workspace metadata cleanup deferred jobId={}", jobId);
        }
    }

    // 문서 내부 위치는 지속 저장하지 않고 사용자에게 경고 종류와 발생 횟수만 전달한다.
    private static List<DocumentJob.Warning> warnings(List<DocumentFormatPort.Warning> extraction,
            List<DocumentFormatPort.Warning> writing) {
        Map<String, List<DocumentFormatPort.Warning>> byCode = java.util.stream.Stream.concat(
                extraction.stream(), writing.stream()).distinct().collect(Collectors.groupingBy(
                        DocumentFormatPort.Warning::code, LinkedHashMap::new, Collectors.toList()));
        return byCode.entrySet().stream().map(entry -> new DocumentJob.Warning(entry.getKey(),
                entry.getValue().size(), List.of())).toList();
    }

    /** 애플리케이션 종료 시 워커와 리스 스레드에 정지 신호를 보낸다. */
    @Override
    public void close() {
        executor.shutdownNow();
        batchExecutor.shutdownNow();

        // 새 배치를 먼저 멈추고 이어서 리스 연장 및 만료 정리를 담당하는 실행기를 중지한다.
        heartbeat.shutdownNow();
        maintenance.shutdownNow();
    }

    private static final class LostLease extends RuntimeException {}

    private static final class JobFailure extends RuntimeException {
        private final String code;

        // 실제 파일이나 공급자 메시지가 포함되지 않는 작업 코드를 저장한다.
        private JobFailure(String code) {
            this.code = code;
        }
    }
}
