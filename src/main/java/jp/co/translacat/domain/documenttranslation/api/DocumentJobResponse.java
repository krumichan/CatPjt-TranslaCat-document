package jp.co.translacat.domain.documenttranslation.api;

import jp.co.translacat.domain.documenttranslation.model.DocumentJob;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 신규 접수와 조회에서 공통으로 사용하는 작업 상태다. */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record DocumentJobResponse(UUID jobId, String status, String format, String fileName, String sourceLanguage,
        String targetLanguage, int completedSegments, Integer totalSegments, List<DocumentJob.Warning> warnings,
        String errorCode, boolean retryable, String downloadPath, Long outputSizeBytes,
        Instant createdAt, Instant expiresAt) {}
