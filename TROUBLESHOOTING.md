# ThreadLocal 누수로 인한 OOM — 진단 기록

> **이 문서를 처음 읽는 사람(또는 AI 세션)을 위한 요약.**
> 프로젝트 배경, 사건 경위, 원인, 수정 방안, 재현 방법이 전부 들어 있다.
> 개별 개선 항목의 상세와 체크리스트는 [`IMPROVEMENTS.md`](./IMPROVEMENTS.md) 참조.

## 현재 상태

| | |
|---|---|
| **진단** | ✅ 완료 (힙덤프 분석까지) |
| **재현 환경** | ✅ 구축 완료 (`lab/` 디렉터리, `test/lab/` 패키지) |
| **수정 적용** | ✅ 완료 (2026-09). `try/finally` 정리, 정리 기준 통일, SQL 원문 목록 삭제, 저장소 상한 |
| **재측정** | ✅ 같은 조건에서 300건 누적 시 Full GC 직후 힙 243MB → 32MB, 2,000건까지 OOM 없음 |
| **회귀 테스트** | `PerformanceAspectCleanupTest` (수정 전 코드에서는 4건 모두 실패) |
| **체크리스트** | `IMPROVEMENTS.md` 확정 28건 (이번 수정에 포함되지 않은 항목은 남아 있음) |

> 아래 2~5절은 수정 전 시점에 쓴 진단 기록이다. 코드 인용은 당시 상태를 가리킨다.
> 재현용 설정(톰캣 워커 1개, 로컬 DB)은 `application-lab.properties` 로 분리했고 `./gradlew leakLab` 으로 띄울 때만 적용된다.

---

## 1. 프로젝트

Spring Boot용 성능 모니터링 스타터. `@PerformanceMonitoring` 어노테이션 하나로

- 메서드 **호출 트리** (부모–자식 관계)
- 계층별 **순수 실행시간** (self time = 자기 시간 − 자식 시간 합)
- **N+1 쿼리** 자동 탐지
- `/performance` 웹 대시보드 (5초 폴링)

를 제공한다. AOP로 메서드를 감싸고, p6spy로 JDBC를 가로채며, 요청별 상태는 `ThreadLocal`로 유지한다.

### 핵심 구조

```
PerformanceAspect            @Around 로 메서드 감싸기 (1막 준비 → 2막 proceed → 3막 정리)
 ├ TraceRepository           ThreadLocal<String> traceId
 │                           ThreadLocal<Deque<String>> executionStack   ← 부모를 peek() 으로 찾음
 ├ QueryRepository           ThreadLocal<Map<String,QueryStatistics>> statisticsById
 │                           ThreadLocal<Deque<String>> activeMethodIds  ← 쿼리 귀속용 "이름표"
 ├ QueryInterceptor          p6spy JdbcEventListener → 모든 SQL 가로챔
 └ MetricsCollector          traceId 별 인메모리 저장 (ConcurrentHashMap)
```

**설계상 중요한 성질 3가지** (리팩터링 시 깨뜨리면 안 됨)

1. `save()`가 `proceed()` 이후라 저장 순서가 항상 **leaf → root**.
   그래서 `calledBy == null`(최상위) 저장 시점 = **트리 완성 시점**이다.
   → `save()`를 비동기로 돌리면 이 전제가 깨진다.
2. `QueryRepository.addQuery()`가 활성 스택 **전체**를 순회하는 것은 의도된 **중첩 귀속** 설계다.
   덕분에 각 메서드가 자기 스코프 기준으로 쿼리를 집계한다.
3. **N+1은 반복하는 쪽(부모)에서만 보인다.** 리포지토리는 매 호출 쿼리 1개라 정상으로 보인다.
   → README가 "서비스 계층에 붙일 것"을 권하는 근거.

---

## 2. 사건

### 증상

운영 중 `OutOfMemoryError`. 성능을 관측하려고 붙인 도구가 메모리를 소진했다.
추가로, **예외가 발생한 요청 이후의 측정값이 오염**됐다 (아래 4절).

### 원인 — 두 겹

#### ① 정리 코드가 예외 경로에서 스킵된다

`aop/PerformanceAspect.java:43-69` 에 `try/finally`가 없다.

```java
Object result = joinPoint.proceed();   // ← 여기서 예외가 나면
long endTime = System.nanoTime();      // ✗ 아래가 전부 실행되지 않음
...
metricsService.save(...);              // ✗
traceManager.end();                    // ✗  ThreadLocal.remove() 포함
queryManager.end();                    // ✗
```

톰캣은 워커 스레드를 재사용하므로 **한 번 오염되면 그 스레드는 영구히 오염**된다.

연쇄:

```
예외 → traceId 잔류
     → 이후 요청은 isRootCall = false
     → queryManager.end()(= clearAll) 가 영영 호출되지 않음
     → statisticsById 무한 증가 (키가 매번 새 UUID 라 재사용 0)
```

#### ② 읽지 않는 필드가 SQL 원문을 무한 보관한다

`model/QueryStatistics.java:13, 21`

```java
private List<String> queries = new ArrayList<>();
...
queries.add(sql);      // 저장은 하는데
```

**`getQueries()`를 호출하는 코드가 레포 전체에 없다.** N+1 판정에 쓰는 건 `queryPatternCount`뿐이다.

#### 증폭 — O(N²)

정리가 스킵되면 죽은 식별자가 `activeMethodIds` 스택에 남는다.
그런데 `addQuery()`는 스택 **전체**를 순회하므로, N번째 요청은 쿼리 하나를 N곳에 기록한다.

```
901 쿼리/요청 × N(N+1)/2 개 참조

N = 100  →   455만 개
N = 200  → 1,810만 개
N = 400  → 7,220만 개  → -Xmx256m 에서 OOM
```

---

## 3. 힙덤프 분석 결과 (실측)

도구: `jcmd` (추이 관측) → OOM 자동 덤프 → **Eclipse MAT**

### Leak Suspects

```
The thread ... http-nio-8080-exec-1 keeps local variables
with total size 182,326,360 (86.62%) bytes.
The memory is accumulated in one instance of java.util.HashMap$Node[]
which occupies 180,807,448 (85.90%) bytes.
```

### Path to GC Roots (exclude weak/soft references)

```
TaskThread  http-nio-8080-exec-1              182,326,360   86.62%
 └─ threadLocals  ThreadLocalMap              180,815,008   85.90%   ← ThreadLocal 확정
     └─ table  Entry[64]                      180,814,984   85.90%
         ├─ [46] Entry                        180,807,528   85.90%   ★ 범인
         │   └─ value  HashMap                                        = statisticsById
         │        └─ table  HashMap$Node[1024]        458 entries
         │             └─ QueryStatistics
         │                  └─ queries : ArrayList
         ├─ [42] Entry                              4,168    0.00%
         ├─ [40] Entry                              1,568    0.00%
         └─ 나머지 21개                          32 ~ 224    0.00%
```

### 이 데이터에서 읽은 것

| 관측 | 해석 |
|---|---|
| `threadLocals`가 명시적으로 등장 | 스택 지역변수가 아니라 **ThreadLocal**임이 확정. Leak Suspects만으로는 구분 불가했다 |
| 182,326,360 중 180,815,008 | 스레드가 붙든 것의 **99.2%가 ThreadLocal**. 실제 스택은 1.5MB뿐 |
| 정상 ThreadLocal 23개 = 32~4,168 bytes | 같은 스레드의 Spring·Hibernate·Tomcat ThreadLocal은 모두 정상. **우리 것만 180MB (약 4만 배)** → ThreadLocal 사용이 문제가 아니라 **치우지 않은 것**이 문제 |
| 458 entries | 요청 수 × 2 (`LeakLabService`, `TestRepository` 둘 다 `queryMonitoring=true`) → 약 229 요청 |
| 1,441,448 / 961,224 = **1.4996** | `ArrayList` 성장 배수 1.5. 캐패시티 계단(240,097 → 360,145)이 그대로 보인다. **오래된 항목일수록 크다 = 제곱 증식의 서명** |

### 교과서와 다른 점 (중요)

흔히 설명되는 ThreadLocal 누수는 *"ThreadLocal 객체가 GC되어 key만 사라진 stale entry"* 시나리오다.
**이 코드는 그 경우가 아니다.**

- `TraceRepository`/`QueryRepository`의 ThreadLocal은 `private static final`
- 클래스가 살아있는 한 key도 강하게 참조됨 → **약한 참조 안전장치가 작동할 여지가 없음**
- 즉 `remove()`를 직접 부르는 것 외에 값을 치울 방법이 없다

> `static`을 뺀다고 안전해지지 않는다. 실제로 1차 구현(`e24f238`)의 `QueryCounter`는
> `static`이 아닌 싱글턴 빈의 인스턴스 필드였는데도 동일하게 샜다.

---

## 4. 데이터 오염 (부수 피해)

메모리뿐 아니라 **측정값 자체가 틀려진다.** 대시보드에서 육안으로 확인 가능하다.

```
예외 발생 → 스택에 죽은 항목 잔류, traceId 잔류
        → 다음 요청이 그 traceId 를 물려받음        → 여러 요청이 한 트리로 뭉침
        → peek() 이 죽은 항목을 부모로 지목          → calledBy ≠ null
        → "최상위 없음" → calculate() 미실행         → 실행시간이 전부 0
        → depth 가 21, 22, 23... 계속 증가
```

---

## 5. 수정 방안

### 직접 원인

```java
// after
try {
    return joinPoint.proceed();
} finally {
    metricsService.save(...);   // 실패한 호출도 기록 (병목 분석에 필요)
    traceManager.end();         // remove() 까지 반드시 수행
    queryManager.end();
}
```

- **`QueryStatistics.queries` 필드 삭제** — 판정에 필요한 건 `queryPatternCount`뿐
- **정리 기준 통일** — 추적 상태는 "스택이 비면"(`TraceRepository.endTrace`),
  쿼리 상태는 "최상위 플래그"(`isRootCall`)로 서로 다른 기준을 쓰고 있다.
  `362cc0c`에서 추적 쪽만 바꾸고 쿼리 쪽을 안 바꾼 흔적

### 구조적 원인 — "쌓기만 하고 읽지 않는 자료구조"가 3곳

| 대상 | 상태 | 조치 |
|---|---|---|
| `QueryStatistics.queries` | SQL 원문 무한 누적, 호출 0회 | 삭제 |
| `MetricsCollector.metricsByMethod` | 조회 API가 전부 주석 처리됨 | 삭제 |
| `RequestPerMetrics.metricMap` | 생성·적재 후 미사용 | 삭제 |

→ v2 원칙: **읽는 코드를 먼저 쓰고 쌓는 코드를 붙인다.**

### 함께 고칠 것 (별개의 OOM 경로 포함)

- **`MetricsCollector` 상한** — 두 맵 모두 evict가 없다. ThreadLocal과 무관한 **두 번째 OOM 경로**.
  예외가 없어도 시간만 지나면 터진다 → 최근 N건 링버퍼
- **`traceId`를 자르지 말 것** — UUID 8자로 잘라 쓰는데 이 값이 요청을 묶는 **키**다.
  약 6만 건이면 충돌 확률이 유의미해지고 서로 다른 요청이 한 트리로 합쳐진다
- **`Math.max(0, selfTime)` 제거** — 음수는 이중 계측이나 반올림 오차의 신호인데 덮고 있다
- **이중 계측** — `@annotation`과 `@within`을 별개 `@Around`로 두어 둘 다 붙으면 2회 계측.
  포인트컷을 `||`로 합칠 것
- **프록시 대응** — `signature.getDeclaringType()`은 선언 타입을 준다.
  `AopProxyUtils.ultimateTargetClass()` + `AopUtils.getMostSpecificMethod()` 사용
- **동작하지 않는 kill switch** — `enabled=false`가 `PerformanceWebConfig`에만 걸려 있어
  계측·API는 살아 있다. 자동 설정 전체에 조건을 걸 것

상세는 `IMPROVEMENTS.md` 28건 참조.

---

## 6. 재현 방법

### 환경

```bash
# MySQL (Docker)
docker run -d --name perf-mysql -p 3306:3306 \
  -e MYSQL_ROOT_PASSWORD=root -e MYSQL_DATABASE=board \
  -e MYSQL_USER=user -e MYSQL_PASSWORD=1234 mysql:8

# 시드 데이터 — Post 300 × Comment 600 (요청당 쿼리 901개가 나오는 양)
```

### 실행 (JVM 옵션 필수)

```
-Xmx256m
-XX:+HeapDumpOnOutOfMemoryError
-XX:HeapDumpPath=<repo>/lab/dumps
-Xlog:gc:file=<repo>/lab/gc.log:time,uptime
```

`./gradlew leakLab` 로 띄우거나 IntelliJ 실행 구성의 **VM options** 에 넣는다.
(Boot 플러그인이 `apply false`라 `bootRun`이 없다. `build.gradle`에 `leakLab` JavaExec 태스크를 추가해 둠)

### ⚠️ 재현의 핵심 — 워커 스레드를 1개로

```properties
server.tomcat.threads.max=1
```

**이게 없으면 재현되지 않는다.** 누수는 스레드별로 쌓이므로 요청이 여러 워커로 흩어지면
각 스레드의 누적량이 작아진다. 실측:

| 조건 | 결과 |
|---|---|
| 워커 8개에 분산 | 100건당 약 5MB — 선형처럼 보이고 OOM까지 안 감 |
| 워커 1개로 집중 | 같은 요청 수에서 급격히 증가, 수백 건에 OOM |

> **"동시성이 높을수록 이 누수는 느리게 드러난다."** 재현 실패가 곧 문제 없음은 아니다.

### 부하와 덤프

```bash
./lab/hammer.sh leak 400 25      # 25건마다 힙 사용량 출력
./lab/dump.sh 02-before-oom --gc # Full GC 후 덤프 (PID 자동 탐색)
```

- `/lab/leak` — 쿼리 901개 실행 후 예외 (누수 유발)
- `/lab/normal` — 같은 쿼리, 정상 종료 (대조군)
- 대시보드: `http://localhost:8080/performance`

### 실험 코드 위치

```
src/main/java/com/suhyun/performancestarter/test/lab/
  ├ LeakLabService.java      쿼리 → 예외
  └ LeakLabController.java   예외를 잡아 200 응답 (부하 도구 중단 방지)
lab/
  ├ hammer.sh   부하 + 힙 추이
  ├ dump.sh     힙덤프
  └ dumps/      덤프 저장
```

**라이브러리 본체는 수정하지 않았다.** 지금 코드에 실재하는 결함을 그대로 이용한다.

---

## 7. 검증 계획

수정 전 힙덤프(`lab/dumps/`)를 보존해 두었으므로 A/B 비교가 가능하다.

| 확인 항목 | 방법 | 기준 |
|---|---|---|
| 누수 해소 | 동일 부하(400건) 재실행 후 덤프 | Full GC 후 사용량 평탄 |
| 경로 소멸 | MAT **Compare Basket** 으로 수정 전/후 대조 | `threadLocals` 하위 누적 사라짐 |
| 예외 경로 | 예외 발생 후 같은 스레드로 정상 요청 | 새 traceId, depth 1부터 |
| 상한 동작 | 요청 수만 건 전송 | 저장소 크기가 상한에서 멈춤 |

### 기대 효과 (구조적으로 보장되는 값)

| 항목 | before | after |
|---|---|---|
| 요청 종료 후 스레드 잔류 객체 | 요청마다 누적 | 0 (예외 포함) |
| 쿼리 1건 기록 비용 | O(누적 요청 수) | O(호출 깊이) |
| N건 요청 시 메모리 | O(N²) | 상수 |
| 메트릭 저장소 | 무제한 | 최근 N건 |
| `QueryStatistics` 보관 | SQL 원문 전량 | 패턴 카운트만 |

---

## 8. 관련 문서

| 문서 | 내용 |
|---|---|
| `IMPROVEMENTS.md` | 개선 항목 28건 + 수정 순서 제안(4라운드) + 설계 메모 |
| `README.md` | 라이브러리 사용법 (일부 내용이 코드와 불일치 — `IMPROVEMENTS.md #28` 참조) |
| `performance.drawio` | 설계 메모. 페이지 10(왜 Map 대신 ThreadLocal), 11(호출 트리 push/pop), 12(ThreadLocalMap과 "GC 대상 제외") |

### 참고 커밋

| 커밋 | 날짜 | 내용 |
|---|---|---|
| `e24f238` | 2025-12-20 | 1차 구현. `QueryCounter`의 `clear()` 호출부가 주석 처리돼 있었음 — 최초 누수 |
| `21341df` | 2025-12-22 | 1.0.0. `activate/deactivate` 도입으로 정상 경로는 해결, 예외 경로는 잔존 |
| `362cc0c` | 2025-12-22 | 트리 구조 리팩터링. 추적 상태 정리 기준을 플래그 → 스택 empty 로 변경 |
| `86b213f` | 2026-01-03 | README 작성 (마지막 커밋) |
