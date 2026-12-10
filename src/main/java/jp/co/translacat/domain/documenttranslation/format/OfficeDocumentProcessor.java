package jp.co.translacat.domain.documenttranslation.format;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 허용된 번역 텍스트와 해당 표시 속성을 대체 사본에 반영하고 Office 패키지를 다시 검사한다. */
public final class OfficeDocumentProcessor implements DocumentFormatPort {
    /**
     * 지정한 Office 사본을 검사하고, 같은 입력에서 번역 조각을 다시 찾는 데 필요한 계획을 반환한다.
     * 지원하지 않는 형식이나 패키지 구조는 IOException으로 전달한다.
     */
    @Override
    public Plan read(Path source, String extension) throws IOException {
        OfficePackageInspector.Inspection inspection = OfficePackageInspector.inspect(source, extension);
        String format = extension.toLowerCase(Locale.ROOT);

        // 다시 열었을 때 같은 원본과 같은 조각을 확인할 수 있도록 해시와 읽기 결과를 저장한다.
        byte[] sourceDigest = digest(source);
        try (OfficeParts parts = new OfficeParts(source)) {
            OfficeTextPlan plan = analyze(parts, format, inspection.mainPart());
            return new Snapshot(source.toAbsolutePath(), format, sourceDigest, plan.segments(), plan.warnings());
        }
    }

    /**
     * 현재 원본과 일치하는 계획 및 번역 조각을 별도 출력 사본에 반영하고 검수 경고를 반환한다.
     * 원본·조각 위치·결과의 패키지 검사가 실패하면 최종 출력 경로로 옮기기 전에 IOException을 던진다.
     */
    @Override
    public List<Warning> write(Plan plan, Map<String, String> translatedPieces, Path output) throws IOException {
        if (!(plan instanceof Snapshot snapshot)
                || output == null
                || !Arrays.equals(snapshot.digest(), digest(snapshot.source()))) {
            throw new IOException("Office translation plan does not match the source");
        }

        Path destination = output.toAbsolutePath().normalize();
        if (snapshot.source().normalize().equals(destination)
                || Files.exists(destination) && Files.isSameFile(snapshot.source(), destination)) {
            throw new IOException("Office translation output must differ from the source");
        }

        // 작업자의 출력 위치에 완성되지 않은 파일을 공개하지 않도록 같은 디렉터리의 사본을 사용한다.
        Path staged = Files.createTempFile(destination.getParent(), ".office-output-", ".zip");
        try {
            OfficePackageInspector.Inspection original = OfficePackageInspector.inspect(snapshot.source(),
                    snapshot.format());

            // 번역을 적용하기 전에 같은 위치와 경고가 다시 계산되는지 확인한다. 바뀐 원본의 노드에 결과를 쓰지 않는다.
            List<Warning> warnings;
            try (OfficeParts parts = new OfficeParts(snapshot.source())) {
                OfficeTextPlan current = analyze(parts, snapshot.format(), original.mainPart());
                if (!current.segments().equals(snapshot.segments()) || !current.warnings().equals(snapshot.warnings())) {
                    throw new IOException("Office translation coordinates changed");
                }

                // 원본 대신 스테이징 파일에만 쓴다. 전체 패키지 검사가 끝날 때까지 최종 경로에 파일을 두지 않는다.
                warnings = current.apply(translatedPieces);
                parts.write(staged);
            }

            // 주 파트와 항목 수가 같고 재열기 검사를 통과한 사본만 최종 경로로 전달한다.
            OfficePackageInspector.Inspection result = OfficePackageInspector.inspect(staged, snapshot.format());
            if (!original.equals(result)) {
                throw new IOException("Office package identity changed");
            }

            // 가능한 경우 한 번의 이동으로 공개하고, 같은 파일 시스템이 원자 이동을 지원하지 않으면 일반 교체를 사용한다.
            try {
                Files.move(staged, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException exception) {
                Files.move(staged, destination, StandardCopyOption.REPLACE_EXISTING);
            }
            return warnings;
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    // 패키지 관계 정책을 적용하고 확장자에 맞는 허용된 위치만 찾는다.
    private static OfficeTextPlan analyze(OfficeParts parts, String format, String main) throws IOException {
        parts.validateRelationships();

        // 관계를 먼저 확인해, 각 형식의 수집기가 패키지 안의 허용된 구조만 방문하게 한다.
        OfficeTextPlan plan = new OfficeTextPlan();
        switch (format) {
            case "docx" -> WordText.collect(parts, plan, main);
            case "pptx" -> SlideText.collect(parts, plan, main);
            case "xlsx" -> WorkbookText.collect(parts, plan, main);
            default -> throw new IOException("Unsupported Office file extension");
        }
        return plan;
    }

    // 공급자 응답을 기다리는 동안 원본이 바뀌었는지 확인할 수 있도록 압축 파일을 해시한다.
    private static byte[] digest(Path source) throws IOException {
        final MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("JDK SHA-256 unavailable", exception);
        }

        // 해시 처리 중에도 다시 크기를 확인해 최초 검사 후 크게 바뀐 파일을 계속 읽지 않는다.
        try (var input = Files.newInputStream(source)) {
            byte[] buffer = new byte[16 * 1024];
            int count;
            long read = 0;
            while ((count = input.read(buffer)) != -1) {
                read += count;
                if (read > 10L * 1024 * 1024) {
                    throw new IOException("Office package compressed size is out of bounds");
                }

                digest.update(buffer, 0, count);
            }
        }
        return digest.digest();
    }

    private record Snapshot(Path source, String format, byte[] digest, List<Segment> segments,
                            List<Warning> warnings) implements Plan {
    }
}
