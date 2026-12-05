#!/bin/sh
set -eu

# cgroup v2 namespace 内の実値を確認してから HTTPS listener を開始する。
group=$(sed -n 's/^0::\///p' /proc/self/cgroup)
case "$group" in
    *..*|*[!a-zA-Z0-9._/-]*) exit 1 ;;
esac
cgroup="/sys/fs/cgroup/$group"
limit=$(cat "$cgroup/memory.max")
case "$limit" in
    ''|0|*[!0-9]*) exit 1 ;;
esac
test "$(cat "$cgroup/memory.swap.max")" = 0
test "$(cat "$cgroup/memory.swap.current")" = 0

# 本文の一時ファイル置き場は書き込み不能な bind mount を要求する。
awk '
    $5 == "/spool" { options[$1]=$6; covered[$2]=1 }
    END {
        for (mount in options) {
            if (!(mount in covered)) {
                active++
                readOnly=(options[mount] ~ /^ro(,|$)/)
            }
        }
        exit !(active == 1 && readOnly)
    }
' /proc/self/mountinfo
ulimit -c 0
exec nginx -g 'daemon off;'
