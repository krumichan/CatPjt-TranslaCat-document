package jp.co.translacat.domain.documenttranslation.workspace;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/** 전용 프로세스의 요청 및 임시 파일이 스왑될 수 있는 설정이면 시작을 막는다. */
public final class DocumentNoSwapPolicy {

    private DocumentNoSwapPolicy() {
    }

    // private cgroup v2 및 noswap tmpfs가 준비되어야 파일 접수를 시작할 수 있다.
    public static DocumentNoSwapPolicy verify(Path workspace) throws IOException {
        if (!"Linux".equals(System.getProperty("os.name"))) {
            throw new IllegalStateException("Document worker requires Linux cgroup v2");
        }

        // 실제 프로세스의 cgroup을 확인한다. 메모리 상한과 현재·허용 스왑을 확인한 뒤 파일 마운트를 검사한다.
        Path cgroup = currentCgroup(Files.readAllLines(Path.of("/proc/self/cgroup")));
        String limit = Files.readString(cgroup.resolve("memory.max")).trim();
        if (!"0".equals(Files.readString(cgroup.resolve("memory.swap.max")).trim())
                || !"0".equals(Files.readString(cgroup.resolve("memory.swap.current")).trim())
                || !limit.matches("[1-9][0-9]*")) {
            throw new IllegalStateException("Document worker cgroup requires finite RAM and zero swap");
        }

        // 업무 파일과 JVM 임시 파일은 별도 마운트에 머물러야 한다. 둘 다 검사를 통과한 뒤 정책 객체를 반환한다.
        List<String> mounts = Files.readAllLines(Path.of("/proc/self/mountinfo"));
        Path jvmTemp = Path.of(System.getProperty("java.io.tmpdir"));
        if (workspace.equals(jvmTemp)) {
            throw new IllegalStateException("Document workspace and JVM temp require distinct mounts");
        }

        requirePrivateMount(workspace, mounts);
        requirePrivateMount(jvmTemp, mounts);
        return new DocumentNoSwapPolicy();
    }

    // 별도 네임스페이스 루트와 제한된 부모 아래의 전용 자식 모두 실제 현재 프로세스에서 해석한다.
    static Path currentCgroup(List<String> hierarchy) {
        if (hierarchy.size() != 1 || !hierarchy.getFirst().matches("0::/[a-zA-Z0-9._/-]*")) {
            throw new IllegalStateException("Document worker requires one unified cgroup");
        }

        // 경로를 cgroup 루트에 붙이기 전에 절대 경로나 상위 디렉터리 이동 가능성을 거른다.
        Path relative = Path.of(hierarchy.getFirst().substring(4));
        if (relative.isAbsolute() || relative.startsWith("..") || !relative.normalize().equals(relative)) {
            throw new IllegalStateException("Invalid document worker cgroup path");
        }
        return Path.of("/sys/fs/cgroup").resolve(relative);
    }

    // 현재 런타임만 쓸 수 있는 정확한 경로와 실제 tmpfs 마운트를 모두 요구한다.
    // 디렉터리 상태를 읽지 못하면 I/O 예외, 정책과 다르면 구성 오류로 시작을 중단한다.
    private static void requirePrivateMount(Path path, List<String> mounts) throws IOException {
        // 실제 경로와 접근 가능 여부를 확인한 다음, 마지막에 이 위치에 노출된 마운트가 스왑 금지인지 확인한다.
        if (!path.isAbsolute()
                || path.getParent() == null
                || !path.equals(path.toRealPath())
                || !path.toString().matches("/[a-zA-Z0-9._/-]+")
                || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                || !Files.isWritable(path)
                || !Files.getOwner(path, LinkOption.NOFOLLOW_LINKS).getName().equals(System.getProperty("user.name"))
                || ((Number) Files.getAttribute(path, "unix:uid", LinkOption.NOFOLLOW_LINKS)).longValue() == 0
                || !Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS)
                            .equals(PosixFilePermissions.fromString("rwx------"))
                || !isEffectiveNoSwapMount(mounts, path.toString())) {
            throw new IllegalStateException("Document worker requires dedicated 0700 noswap tmpfs mounts");
        }
    }

    // 같은 위치에 마운트가 겹치면 다른 마운트의 부모로 덮인 항목을 제외하고 실제 사용하는 최상단만 검사한다.
    static boolean isEffectiveNoSwapMount(List<String> mounts, String path) {
        List<String[]> records = mounts.stream()
                .map(line -> line.split(" ", 6))
                .filter(record -> record.length == 6 && path.equals(record[4]))
                .toList();

        // 같은 경로의 마운트끼리 부모 ID를 맞춘다. 덮인 레코드를 먼저 제거해야 실제 접근할 마운트 하나를 검증할 수 있다.
        Set<String> covered = records.stream().map(record -> record[1]).collect(Collectors.toSet());
        List<String[]> active = records.stream().filter(record -> !covered.contains(record[0])).toList();
        return active.size() == 1 && isNoSwapMount(String.join(" ", active.getFirst()), path);
    }

    // 요청에 노출되는 Linux mountinfo 레코드에서 타입과 superblock 옵션을 함께 고정한다.
    static boolean isNoSwapMount(String line, String path) {
        String[] sections = line.split(" - ", 2);
        if (sections.length != 2) {
            return false;
        }

        // 마운트 위치·루트는 앞부분을 읽고, 파일시스템 종류와 noswap은 구분자 뒤 옵션을 검사한다.
        String[] mount = sections[0].split(" ", 6);
        String[] fs = sections[1].split(" ", 3);
        return mount.length >= 5 && fs.length == 3
                && "/".equals(mount[3]) && path.equals(mount[4])
                && "tmpfs".equals(fs[0]) && Arrays.asList(fs[2].split(",")).contains("noswap");
    }
}
