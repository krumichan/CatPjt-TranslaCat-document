# TranslaCat Document

DOCX·PPTX·XLSX 번역 작업을 전용 HTTPS 입구로 받습니다. Core에서 세션을 확인하고, 문서 작업·취소·만료·다운로드 상태는 전용 DB가 소유합니다.

- 기술 스택 Java 21 · Spring Boot · MySQL

## 로컬 실행

```sh
./gradlew --no-daemon test bootJar
```

`.env.example`과 `schema/`에 설정과 스키마가 있습니다. Linux cgroup v2에서 `deploy/run-worker.sh`와 `deploy/run-edge.sh`를 사용합니다. 작업 공간에는 소유권이 제한된 무스왑 tmpfs와 메모리 한도가 필요합니다. 개발·검증에는 합성 데이터와 전용 자격을 사용합니다.

## 검증 상태

맥미니의 격리 환경에서 Office 3종 업로드·다운로드와 정리, 취소, 무스왑 동작을 확인했습니다. 도쿄 운영 이전은 Linux amd64 12GB와 실제 공급자·저장소 검증을 통과한 뒤 진행합니다.

[TranslaCat 공통 문서](https://github.com/KrumiChan/CatPjt-TranslaCat-docs)
