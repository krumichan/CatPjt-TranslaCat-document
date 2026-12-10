package jp.co.translacat.domain.documenttranslation.api;

import jp.co.translacat.domain.documenttranslation.model.DocumentJobPolicy;
import jp.co.translacat.domain.documenttranslation.model.DocumentTranslationException;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockPart;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LegacyDocumentUploadTest {
    // 旧クライアントのフィールドを文書受付に渡し、元の名前は拡張子の判定だけに使う。
    @Test
    void readsOfficeFormatAndLanguages() throws IOException {
        var request = new MockHttpServletRequest();
        request.addPart(new MockPart("file", "synthetic.Office.DOCX", new byte[] {1}));
        request.addPart(new MockPart("targetLanguage", "ko".getBytes(StandardCharsets.US_ASCII)));
        request.addPart(new MockPart("sourceLanguage", "en".getBytes(StandardCharsets.US_ASCII)));

        var upload = LegacyDocumentUpload.read(request);

        assertEquals("docx", upload.format());
        assertEquals("en", upload.source());
        assertEquals("ko", upload.target());
    }

    // 旧 form の曖昧な二重指定を拒否し、許可サイズでファイル書き込み閾値を超えないことを固定する。
    @Test
    void refusesRepeatedPartsAndDisallowsDiskSpool() {
        var request = new MockHttpServletRequest();
        request.addPart(new MockPart("file", "fixture.docx", new byte[] {1}));
        request.addPart(new MockPart("targetLanguage", "ko".getBytes(StandardCharsets.US_ASCII)));
        request.addPart(new MockPart("targetLanguage", "ja".getBytes(StandardCharsets.US_ASCII)));

        var failure = assertThrows(DocumentTranslationException.class, () -> LegacyDocumentUpload.read(request));
        var limits = LegacyDocumentUpload.servletLimits();

        assertEquals(HttpStatus.BAD_REQUEST, DocumentFailureStatus.from(failure.kind()));
        assertEquals(DocumentJobPolicy.MAX_UPLOAD_BYTES, limits.getMaxFileSize());
        assertTrue(limits.getFileSizeThreshold() >= limits.getMaxRequestSize());
        assertEquals("/proc/self", limits.getLocation());
    }
}
