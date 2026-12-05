package jp.co.translacat.domain.documenttranslation;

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
final class DocumentNoSwapPolicy {

    private DocumentNoSwapPolicy() {
    }

    // private cgroup v2 및 noswap tmpfs가 준비되어야 파일 접수를 시작할 수 있다.
    static DocumentNoSwapPolicy verify(Path workspace) throws IOException {
        if (!"Linux".equals(System.getProperty("os.name"))) {
            throw new IllegalStateException("Document worker requires Linux cgroup v2");
        }

        Path cgroup = currentCgroup(Files.readAllLines(Path.of("/proc/self/cgroup")));
        String limit = Files.readString(cgroup.resolve("memory.max")).trim();
        if (!"0".equals(Files.readString(cgroup.resolve("memory.swap.max")).trim())
                || !"0".equals(Files.readString(cgroup.resolve("memory.swap.current")).trim())
                || !limit.matches("[1-9][0-9]*")) {
            throw new IllegalStateException("Document worker cgroup requires finite RAM and zero swap");
        }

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
        Path relative = Path.of(hierarchy.getFirst().substring(4));
        if (relative.isAbsolute() || relative.startsWith("..") || !relative.normalize().equals(relative)) {
            throw new IllegalStateException("Invalid document worker cgroup path");
        }
        return Path.of("/sys/fs/cgroup").resolve(relative);
    }

    // mountinfo의 실제 tmpfs 옵션과 디렉터리 모드를 확인하며 상위 경로 대체를 거부한다.
    private static void requirePrivateMount(Path path, List<String> mounts) throws IOException {
        if (!path.isAbsolute() || path.getParent() == null || !path.equals(path.toRealPath())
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
        String[] mount = sections[0].split(" ", 6);
        String[] fs = sections[1].split(" ", 3);
        return mount.length >= 5 && fs.length == 3
                && "/".equals(mount[3]) && path.equals(mount[4])
                && "tmpfs".equals(fs[0]) && Arrays.asList(fs[2].split(",")).contains("noswap");
    }
}
