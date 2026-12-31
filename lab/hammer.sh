#!/bin/bash
# 부하를 걸면서 힙 사용량을 기록한다.
#
#   ./lab/hammer.sh leak    200    25
#                   경로    총요청  배치크기
#
# 커넥션을 재사용하도록 curl 에 URL 을 여러 개 한 번에 넘긴다.
# → 같은 톰캣 스레드로 몰려서 스레드별 누수가 빠르게 쌓인다.

ENDPOINT=${1:-leak}
TOTAL=${2:-200}
BATCH=${3:-25}

PID=$(jps -l | grep PerformanceStarterApplication | awk '{print $1}')
if [ -z "$PID" ]; then echo "앱이 안 떠 있습니다. ./gradlew leakLab 먼저 실행하세요."; exit 1; fi

URL="http://localhost:8080/lab/$ENDPOINT"
echo "PID=$PID  endpoint=/lab/$ENDPOINT  total=$TOTAL  batch=$BATCH"
printf "\n%8s %14s %14s\n" "요청수" "힙사용(MB)" "FullGC후(MB)"
printf "%8s %14s %14s\n" "------" "----------" "-----------"

sent=0
while [ $sent -lt $TOTAL ]; do
  # 배치 하나를 커넥션 재사용으로 전송
  # (-o /dev/null 은 첫 URL 에만 적용되므로 리다이렉트로 통째로 버린다)
  urls=""
  for _ in $(seq 1 $BATCH); do urls="$urls $URL"; done
  curl -s $urls > /dev/null 2>&1
  sent=$((sent + BATCH))

  used=$(jcmd $PID GC.heap_info 2>/dev/null | grep "garbage-first heap" | sed -E 's/.*used ([0-9]+)K.*/\1/')
  jcmd $PID GC.run > /dev/null 2>&1
  after=$(jcmd $PID GC.heap_info 2>/dev/null | grep "garbage-first heap" | sed -E 's/.*used ([0-9]+)K.*/\1/')

  printf "%8s %14s %14s\n" "$sent" "$((used/1024))" "$((after/1024))"
done
