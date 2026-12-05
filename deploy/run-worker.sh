#!/bin/sh
set -eu

# コアとヒープをファイルへ出力しない。JVM の一時ファイルは別の noswap mount に置く。
ulimit -c 0
exec java -Xms24m "-Xmx${DOCUMENT_JAVA_HEAP:-120m}" -XX:+UseSerialGC -XX:ActiveProcessorCount=2 \
    -XX:-HeapDumpOnOutOfMemoryError -XX:-CreateCoredumpOnCrash -XX:ErrorFile=/dev/null \
    "-Djava.io.tmpdir=${DOCUMENT_JVM_TMPDIR:-/docwork-tmp}" \
    -jar "${DOCUMENT_JAR_PATH:-/app/translacat-document.jar}" "$@"
