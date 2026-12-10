package jp.co.translacat.domain.documenttranslation.api;

import jp.co.translacat.domain.documenttranslation.model.DocumentJobPolicy;
import jp.co.translacat.domain.documenttranslation.model.DocumentTranslationException;

import jakarta.servlet.MultipartConfigElement;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.Part;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 旧 Web・モバイルの multipart form を現行の文書受付へ変換する。 */
public record LegacyDocumentUpload(Part file, String format, String source, String target) {
    static final long MAX_REQUEST_BYTES = 12L * 1024 * 1024;
    private static final Set<String> FIELDS = Set.of("file", "sourceLanguage", "targetLanguage");
    private static final int MAX_LANGUAGE_BYTES = 16;

    // 保持閾値は全体の上限以上にし、万一のファイル書き込み先には生成できない procfs を指定する。
    public static MultipartConfigElement servletLimits() {
        return new MultipartConfigElement("/proc/self", DocumentJobPolicy.MAX_UPLOAD_BYTES,
                MAX_REQUEST_BYTES, Math.toIntExact(MAX_REQUEST_BYTES));
    }

    // 認証と受付 semaphore を取得してから一度だけ解析し、古いファイル名は形式判定にだけ使う。
    static LegacyDocumentUpload read(HttpServletRequest request) throws IOException {
        Map<String, Part> parts = new HashMap<>();
        try {
            for (Part part : request.getParts()) {
                if (!FIELDS.contains(part.getName()) || parts.putIfAbsent(part.getName(), part) != null) {
                    throw invalid();
                }
            }
        } catch (IllegalStateException tooLarge) {
            throw new DocumentTranslationException(DocumentTranslationException.Kind.TOO_LARGE, "FILE_TOO_LARGE");
        } catch (ServletException malformed) {
            throw invalid();
        }

        // 正規化した拡張子だけを渡す。元の名前は DB、作業パス、応答に使用しない。
        Part file = parts.get("file");
        if (file == null || file.getSubmittedFileName() == null || !parts.containsKey("targetLanguage")) {
            throw invalid();
        }

        String name = file.getSubmittedFileName();
        int dot = name.lastIndexOf('.');
        String format = dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
        return new LegacyDocumentUpload(file, format, language(parts.get("sourceLanguage")),
                language(parts.get("targetLanguage")));
    }

    // 言語欄はファイルではない短い ASCII 値だけ受け入れる。実際の言語の組合せは service が検証する。
    private static String language(Part part) throws IOException {
        if (part == null) {
            return null;
        }
        if (part.getSubmittedFileName() != null || part.getSize() > MAX_LANGUAGE_BYTES) {
            throw invalid();
        }

        try (var input = part.getInputStream()) {
            return new String(input.readNBytes(MAX_LANGUAGE_BYTES + 1), StandardCharsets.US_ASCII);
        }
    }

    // 形の合わない form は既存の公開コードで報告する。
    private static DocumentTranslationException invalid() {
        return new DocumentTranslationException(DocumentTranslationException.Kind.INVALID, "INVALID_REQUEST");
    }
}
