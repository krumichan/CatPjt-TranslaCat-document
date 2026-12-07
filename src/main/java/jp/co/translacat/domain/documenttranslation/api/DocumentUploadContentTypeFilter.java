package jp.co.translacat.domain.documenttranslation.api;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;

import java.io.IOException;

/** 지원하는 접수 형식만 컨트롤러에 넘기고 상태·취소 등에서 multipart 처리를 막는다. */
public final class DocumentUploadContentTypeFilter extends OncePerRequestFilter {

    /** 다른 기능의 서블릿 업로드 계약은 그대로 통과시킨다. */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = UrlPathHelper.defaultInstance.getPathWithinApplication(request);
        return !DocumentTranslationController.BASE.equals(path)
                && !path.startsWith(DocumentTranslationController.BASE + "/");
    }

    /** 바이트 통과 여부는 Content-Type만 확인하며 요청 본문에 접근하지 않는다. */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = UrlPathHelper.defaultInstance.getPathWithinApplication(request);
        String contentType = request.getContentType();
        // 접수 요청과 조회·취소를 먼저 구분한다. 조회 경로에 multipart가 오면 컨테이너에서 본문을 해석하기 전에 거른다.
        boolean submit = "POST".equals(request.getMethod())
                && (DocumentTranslationController.BASE.equals(path)
                    || (DocumentTranslationController.BASE + "/").equals(path));
        if (submit ? isDocumentUpload(contentType) : !isMultipart(contentType)) {
            chain.doFilter(request, response);
            return;
        }

        // 실패 경로에서는 기존 공개 오류를 직접 기록해 업로드 컨트롤러를 호출하지 않는다.
        response.setStatus(HttpServletResponse.SC_UNSUPPORTED_MEDIA_TYPE);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setHeader("Cache-Control", "no-store");
        response.getWriter().write("{\"code\":\"UNSUPPORTED_MEDIA_TYPE\",\"message\":\"UNSUPPORTED_MEDIA_TYPE\"}");
    }

    // 올바른 MIME에 선택적인 매개변수만 허용한다.
    private static boolean isDocumentUpload(String contentType) {
        if (contentType == null) {
            return false;
        }

        try {
            MediaType type = MediaType.parseMediaType(contentType);
            return MediaType.APPLICATION_OCTET_STREAM.includes(type) || MediaType.MULTIPART_FORM_DATA.includes(type);
        } catch (InvalidMediaTypeException invalid) {
            return false;
        }
    }

    // 문서 상태·취소 등 본문이 필요 없는 요청에서도 서블릿 멀티파트 해석을 방지한다.
    private static boolean isMultipart(String contentType) {
        return contentType != null && contentType.stripLeading().regionMatches(true, 0, "multipart/", 0, 10);
    }
}
