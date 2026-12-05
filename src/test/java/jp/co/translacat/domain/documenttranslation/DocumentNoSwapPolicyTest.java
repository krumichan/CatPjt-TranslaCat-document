package jp.co.translacat.domain.documenttranslation;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DocumentNoSwapPolicyTest {
    // 같은 경로를 덮는 최상단 마운트가 스왑 가능하면 아래의 보호된 마운트로 검사를 통과할 수 없다.
    @Test
    void checksTheExposedMountOnly() {
        String workspace = "/docwork";
        String backing = "90 88 0:32 / /docwork rw,nosuid - tmpfs tmpfs rw,size=4096k";
        String protectedMount = "91 90 0:33 / /docwork rw,nosuid - tmpfs tmpfs rw,size=32768k,noswap";
        String swappableOverlay = "92 91 0:34 / /docwork rw,nosuid - tmpfs tmpfs rw,size=32768k";

        assertTrue(DocumentNoSwapPolicy.isEffectiveNoSwapMount(List.of(backing, protectedMount), workspace));
        assertFalse(DocumentNoSwapPolicy.isEffectiveNoSwapMount(
                List.of(backing, protectedMount, swappableOverlay), workspace));
    }


    /** 실제 프로세스의 unified cgroup 경로를 일반 및 부모 제한 실행에 같은 방식으로 해석한다. */
    @Test
    void readsUnifiedProcessCgroup() {
        assertEquals(Path.of("/sys/fs/cgroup"), DocumentNoSwapPolicy.currentCgroup(List.of("0::/")));
        assertEquals(Path.of("/sys/fs/cgroup/document"),
                DocumentNoSwapPolicy.currentCgroup(List.of("0::/document")));
        assertThrows(IllegalStateException.class, () -> DocumentNoSwapPolicy.currentCgroup(List.of("2:memory:/")));
        assertThrows(IllegalStateException.class, () -> DocumentNoSwapPolicy.currentCgroup(List.of("0::/../main")));
    }

    /** 파일시스템 이름과 실제 noswap 플래그가 같은 전용 mount 지점에 있어야 한다. */
    @Test
    void rejectsParentAndSwappableMounts() {
        // 준비: 같은 mount 지점에 대한 플래그 유무 및 다른 디렉터리까지 구분한다.
        String workspace = "/docwork";
        String mount = "104 88 0:32 / /docwork rw,nosuid,nodev,noexec - tmpfs tmpfs rw,size=32768k,noswap";

        // 검증: tmpfs 이름만 같거나 mount 대상이 다르면 파일 접수를 허용하지 않는다.
        assertTrue(DocumentNoSwapPolicy.isNoSwapMount(mount, workspace));
        assertFalse(DocumentNoSwapPolicy.isNoSwapMount(mount.replace(",noswap", ""), workspace));
        assertFalse(DocumentNoSwapPolicy.isNoSwapMount(mount.replace("tmpfs", "overlay"), workspace));
        assertFalse(DocumentNoSwapPolicy.isNoSwapMount(mount, workspace + "/subfolder"));
    }
}
