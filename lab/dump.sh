#!/bin/bash
# 힙덤프를 뜬다. PID 를 매번 새로 찾으므로 셸 변수에 의존하지 않는다.
#
#   ./lab/dump.sh 02-after200
#   ./lab/dump.sh 03-after400 --gc     # 뜨기 전에 Full GC 를 한 번 돌린다

NAME=${1:-dump-$(date +%H%M%S)}
DIR="$(cd "$(dirname "$0")" && pwd)/dumps"
mkdir -p "$DIR"

PID=$(jps -l | grep PerformanceStarterApplication | awk '{print $1}')
if [ -z "$PID" ]; then
  echo "❌ 앱이 안 떠 있습니다. IntelliJ 에서 먼저 실행하세요."
  exit 1
fi

if [ "$2" = "--gc" ]; then
  echo "Full GC 실행..."
  jcmd "$PID" GC.run > /dev/null
fi

OUT="$DIR/$NAME.hprof"
if [ -f "$OUT" ]; then
  echo "❌ 이미 있는 파일입니다: $OUT"
  echo "   (jcmd 는 덮어쓰지 않습니다. 다른 이름을 쓰거나 지우세요)"
  exit 1
fi

echo "PID=$PID → $OUT"
jcmd "$PID" GC.heap_dump "$OUT"
jcmd "$PID" GC.heap_info | grep "garbage-first heap"
ls -lh "$OUT"
