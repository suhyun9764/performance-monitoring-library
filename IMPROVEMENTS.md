# 개선 사항 기록

코드를 단계별로 읽으면서 발견한 것들을 쌓아두는 파일.
**읽기를 다 끝낸 뒤** 우선순위대로 수정한다. 읽는 도중에는 고치지 않는다.

## 읽기 진행 상황

- [x] **1단계. 입구** — 어노테이션과 AOP 진입 (`PerformanceMonitoring`, `PerformanceAspect` 포인트컷)
- [x] **2단계. 본체** — `measurePerformance()` 흐름 (1막 준비 / 2막 실행 / 3막 정리)
- [x] **3단계. 호출 트리** — ThreadLocal 스택 (`TraceManager`, `TraceRepository`)
- [x] **4단계. 정보 추출** — 계층·URL 판정 (`MethodInfoExtractor`, `LayerDetector`, `UrlExtractor`)
- [x] **5단계. 쿼리 수집** — p6spy와 N+1 판정 (`QueryInterceptor`, `QueryRepository`, `QueryStatistics`)
- [x] **6단계. 저장·계산** — self time (`MetricsServiceImpl`, `MetricsCollector`, `RequestPerMetrics`)
- [x] **7단계. 대시보드** — 컨트롤러·정적 리소스·스레드풀 모니터 · **읽기 완료**

---

# 수정 순서 제안

읽기 7단계 완료. 확정 항목 **28건**. 의존 관계를 고려한 순서.

## 1라운드 — 안 터지게 (OOM 경로 닫기)

| 항목 | 내용 |
|---|---|
| `#2` | `try/finally`로 정리 보장 — **여기부터.** 나머지 누수의 증폭기 |
| `#3` `#5` | `#2`와 한 덩어리. 정리 기준 통일 + `pop()` 방어 |
| `#11` | `QueryStatistics.queries` 삭제 — 과거 OOM의 실체 |
| `#15` `#16` | `MetricsCollector` 상한 + `metricsByMethod` 살릴지 버릴지 결정 |
| `#4` `#18` | `#15`에 상한을 걸면 traceId 충돌 구간에 도달하지 않아 함께 완화됨 |

**이 라운드가 끝나면 OOM 경로가 전부 닫힌다.** 여기까지가 최우선.

> 💡 고치기 **전에** 재현부터 해두면 A/B 비교가 가능하다.
> 예외를 던지는 엔드포인트 + 작은 `-Xmx` + `-XX:+HeapDumpOnOutOfMemoryError`.

## 2라운드 — 데이터가 거짓말하지 않게

| 항목 | 내용 |
|---|---|
| `#1` | `@Around` 하나로 합쳐 이중 계측 제거 |
| `#7` | `ultimateTargetClass()` — `TestRepository`의 `@Override` 우회 제거로 검증 |
| `#12` | N+1 판정/리포트 기준 통일, 임계값 설정화, `ratio` 추가 |
| `#19` | `max(0, ...)`이 덮는 이상 징후를 감지 가능하게 |
| `#8` | 표시용 이름과 식별용 키 분리 (`#4`와 같은 성격) |

## 3라운드 — 정리와 구조

`#17` `#20` `#21` `#22` `#6` `#27` — 죽은 코드 삭제, 원자적 연산, 불변성, 시각 기록

## 4라운드 — 배포할 거라면

`#23` `#24` `#25` `#26` `#28` — 킬스위치, 인증, 스레드풀 지표, 응답 DTO, 패키징

## 기능 확장 (별도 판단)

`#14` — p6spy 종료 훅으로 전환하면 **쿼리별 소요시간**이 들어온다.
"가장 느린 쿼리 Top N"이 열리는데, 성능 도구로서 지금 가장 큰 공백.

---

# 확정된 개선 사항

## #1. `@Around`가 두 개로 나뉘어 이중 계측된다

| | |
|---|---|
| **위치** | `aop/PerformanceAspect.java:33-41` |
| **발견** | 1단계 |
| **우선순위** | 높음 (사용자가 정상적인 사용법으로 바로 밟음) |
| **상태** | [ ] 미수정 |

### 현재 코드

```java
@Around("@annotation(com.suhyun.performancestarter.annotation.PerformanceMonitoring)")
public Object measureMethod(ProceedingJoinPoint joinPoint) throws Throwable {
    return measurePerformance(joinPoint);
}

@Around("@within(com.suhyun.performancestarter.annotation.PerformanceMonitoring)")
public Object measureClass(ProceedingJoinPoint joinPoint) throws Throwable {
    return measurePerformance(joinPoint);
}
```

### 문제

두 어드바이스가 하는 일이 완전히 같은데 따로 등록돼 있다.
그래서 클래스와 메서드에 **둘 다** 붙으면 두 어드바이스가 겹쳐서 적용된다.

| 사용자가 붙인 위치 | `@annotation` | `@within` | 현재 | 합쳤을 때 |
|---|---|---|---|---|
| 메서드에만 | O | X | 1번 실행 ✅ | 1번 실행 ✅ |
| 클래스에만 | X | O | 1번 실행 ✅ | 1번 실행 ✅ |
| **둘 다** | O | O | **2번 실행** ❌ | 1번 실행 ✅ |

메서드/클래스 각각 붙이는 **두 사용 방식을 지원하는 건 맞는 판단**이었다.
다만 그건 포인트컷 *조건*이 두 개라는 뜻이지, *어드바이스*가 두 개여야 한다는 뜻은 아니다.

### 증상

`measurePerformance()`가 두 번 돌면서 `executionId`가 두 개 발급된다.
트리에 같은 메서드가 부모-자식으로 두 번 뜨고, 바깥쪽은 self time이 0이 된다.

```
UserService.find()      85ms  (self 0ms)   ← 껍데기 노드
└─ UserService.find()   85ms  (self 68ms)  ← 진짜
```

총 시간이 2배가 되지는 않아서(바깥이 안쪽을 품고 있으므로) 눈치채기 애매하다.
대신 트리 깊이가 한 겹 늘고, 노드 수가 부풀려진다.

### 지금 안 드러나는 이유

`test` 패키지가 전부 클래스 레벨에만 붙여놨다.

- `TestController` — 클래스 레벨
- `TestServiceImpl`, `TestService2` — 클래스 레벨
- `TestRepository`, `TestRepository2`, `TestJdbcRepositoryImpl` — 클래스/인터페이스 레벨

→ 재현하려면 클래스 레벨이 붙은 클래스의 **메서드에도** 하나 더 붙여보면 된다.

### 이게 특히 문제인 이유

지원하려던 사용법이 정확히 이 3번 케이스다.

```java
@Service
@PerformanceMonitoring                            // 클래스 전체는 시간만
public class UserService {

    @PerformanceMonitoring(queryMonitoring = true) // 이 메서드만 쿼리까지
    public List<User> findAllWithPosts() { ... }
}
```

그리고 **이미 이 케이스를 전제한 코드가 존재한다.** `aop/utils/MethodInfoExtractor.java:39-53`:

```java
private boolean extractQueryMonitoring(Method method, Class<?> targetClass) {
    PerformanceMonitoring methodAnnotation = method.getAnnotation(PerformanceMonitoring.class);
    if (methodAnnotation != null) {
        return methodAnnotation.queryMonitoring();      // ① 메서드 것 우선
    }
    PerformanceMonitoring classAnnotation = targetClass.getAnnotation(PerformanceMonitoring.class);
    if (classAnnotation != null) {
        return classAnnotation.queryMonitoring();       // ② 없으면 클래스 것
    }
    return false;
}
```

"메서드 걸 먼저 보고 없으면 클래스 걸 본다" = 둘 다 붙을 수 있다는 전제.
**우선순위 로직은 3번 케이스를 지원하는데, 어드바이스는 3번 케이스에서 두 번 돈다.** 불일치.

### 수정안

포인트컷에 이름을 붙이고 `||`로 합친다.

```java
@Pointcut("@annotation(com.suhyun.performancestarter.annotation.PerformanceMonitoring)")
private void methodAnnotated() {}

@Pointcut("@within(com.suhyun.performancestarter.annotation.PerformanceMonitoring)")
private void classAnnotated() {}

@Around("methodAnnotated() || classAnnotated()")
public Object measure(ProceedingJoinPoint joinPoint) throws Throwable {
    return measurePerformance(joinPoint);
}
```

이름을 붙여두면 나중에 조건을 더할 때 이어붙이기 쉽다.
(예: 특정 패키지로 제한 → `&& within(com.myapp..*)`)

### 검증 방법

클래스와 메서드에 동시에 붙인 대상을 하나 만들고 호출한다.

- 수정 전: 트리에 같은 메서드가 2개 (하나는 self 0ms)
- 수정 후: 1개

### 참고 — 나누는 게 맞는 경우

두 경우의 **동작이 실제로 달라져야** 할 때는 나누는 게 맞다.

- 클래스 레벨은 `public`만, 메서드 레벨은 명시했으니 `protected`도 잡는다
- 클래스 레벨은 샘플링, 메서드 레벨은 항상 측정
- 클래스 레벨은 트리에서 접어두고 메서드 레벨만 펼친다

지금은 둘 다 `measurePerformance(joinPoint)` 한 줄이라 분기가 없다.

---

## #2. `try/finally`가 없어 예외 시 정리가 통째로 스킵된다

| | |
|---|---|
| **위치** | `aop/PerformanceAspect.java:43-69` |
| **발견** | 2단계 |
| **우선순위** | **최고** (한 번 발생하면 그 워커 스레드가 영구 오염) |
| **상태** | [ ] 미수정 |

### 문제

`measurePerformance()`는 **여는 것과 닫는 것의 짝**으로 되어 있다.

| 여는 쪽 (1막) | 닫는 쪽 (3막) |
|---|---|
| `traceManager.start()` | `traceManager.end()` |
| `queryManager.activateMonitoring()` | `queryManager.deactivateMonitoring()` |
| (요청 시작 = `isRootCall`) | `queryManager.end()` |

그런데 `joinPoint.proceed()`가 예외를 던지면 **3막 전체가 실행되지 않는다.**
여는 건 다 해놓고 닫는 걸 하나도 안 한다.

```java
long startTime = System.nanoTime();
Object result = joinPoint.proceed();   // ← 여기서 던지면
long endTime = System.nanoTime();      // ✗
...
traceManager.end();                    // ✗  스택에 executionId 잔류, traceId 잔류
queryManager.deactivateMonitoring();   // ✗  이름표 잔류
queryManager.end();                    // ✗  쿼리 저장소 청소 안 됨
```

### 왜 치명적인가

톰캣은 워커 스레드를 재사용한다. 한 번 오염되면 **그 스레드가 처리하는 이후 모든 요청**이 영향을 받는다.

1. `traceId`가 안 지워짐 → 다음 요청이 남의 `traceId`를 물려받음
2. `executionStack`이 안 비워짐 → 이후 모든 호출이 `calledBy != null`
   → **루트가 영영 안 나옴** → 트리 계산(`calculate()`)이 다시는 실행되지 않음
3. `#3`과 겹치면 쿼리 저장소가 그 스레드에서 무한 증가

### 수정 방향

3막을 `finally`로 옮긴다. 다만 `executionTime` 계산과 `save()`까지 `finally`에 넣을지,
정리(`end`, `deactivate`)만 넣을지는 결정이 필요하다.

- 예외로 끝난 호출도 **측정값으로 남길 것인가?** (실패한 요청의 소요시간도 병목 분석엔 유용하다)
- 남긴다면 실패 여부를 필드로 구분해야 리포트가 왜곡되지 않는다

### 검증 방법

일부러 예외를 던지는 엔드포인트를 만들고 호출한 뒤, **같은 스레드로 정상 요청**을 보낸다.

- 수정 전: 두 번째 요청의 `traceId`가 첫 번째와 같거나 `depth`가 1에서 시작하지 않음
- 수정 후: 두 번째 요청이 깨끗한 상태로 시작

---

## #3. 정리 트리거가 두 곳에서 서로 다른 기준을 쓴다

| | |
|---|---|
| **위치** | `aop/PerformanceAspect.java:65-67` |
| **발견** | 2단계 |
| **우선순위** | 높음 (`#2`와 겹치면 누수로 증폭) |
| **상태** | [ ] 미수정 |

### 문제

```java
traceManager.end();                  // ← "스택이 비면 정리" 방식 (TraceRepository.endTrace)
if(traceInfo.isRootCall())
    queryManager.end();              // ← "내가 루트다" 플래그 방식
```

`362cc0c`(트리 구조 리팩터링)에서 `TraceRepository`의 정리 기준을
`isRootCall` 플래그 → 스택 empty로 바꿨는데, **쿼리 쪽은 옛 방식 그대로 남았다.**

### `#2`와 겹칠 때의 연쇄

```
예외 발생 → traceId 잔류
        → 다음 요청은 traceId가 이미 있으므로 isRootCall = false
        → queryManager.end() 가 영영 호출되지 않음
        → statisticsById 맵이 그 스레드에서 무한 증가
```

`statisticsById`의 키는 매번 새로 발급되는 `executionId`라 재사용되지 않는다. 계속 쌓이기만 한다.

### 수정 방향

정리 기준을 한쪽으로 통일한다. 두 저장소가 같은 생명주기(요청 단위)를 가지므로
기준도 하나여야 한다.

## #4. `traceId`를 8자로 잘라 써서 요청이 섞일 수 있다

| | |
|---|---|
| **위치** | `aop/repository/TraceRepository.java:16` |
| **발견** | 3단계 |
| **우선순위** | 중간 (오래 켜둘수록 확률 상승, 조용히 틀린 데이터가 나옴) |
| **상태** | [ ] 미수정 |

### 문제

```java
String id = UUID.randomUUID().toString().substring(0, 8);
```

16진수 8자 = 경우의 수 약 **43억**(16^8). 생일 문제 때문에 **약 6만 건**이 쌓이면
충돌 확률이 유의미해진다.

그런데 `traceId`는 단순 표시용이 아니라 **요청을 묶는 키**로 쓰인다.

```java
// collector/MetricsCollector.java:22-23
if(!metricsByRequest.containsKey(traceId)) metricsByRequest.put(traceId, new RequestPerMetrics(traceId));
metricsByRequest.get(traceId).addMetric(metric);
```

게다가 이 맵은 비워지지 않는다(`#6단계 백로그` 참조). 따라서 오래 켜두면
**서로 다른 두 요청의 메트릭이 한 트리로 합쳐져** 보일 수 있다.
에러가 아니라 **조용히 잘못된 트리**가 나오는 형태라 더 나쁘다.

### 수정 방향

- 저장소 키로 쓰는 값은 자르지 않는다 (표시용으로만 짧게 보여주는 건 대시보드에서 처리)
- 또는 저장소에 상한을 둬서 충돌 가능 구간에 도달하지 않게 한다 (6단계 항목과 함께 해결)

---

## #5. `pop()` 전에 스택이 비었는지 확인하지 않는다

| | |
|---|---|
| **위치** | `aop/repository/TraceRepository.java:59` |
| **발견** | 3단계 |
| **우선순위** | 낮음 (`#2` 수정 시 함께) |
| **상태** | [ ] 미수정 |

```java
public static void endTrace() {
    executionStack.get().pop();       // 비어 있으면 NoSuchElementException
    ...
}
```

`ArrayDeque.pop()`은 비어 있으면 예외를 던진다. 정상 흐름에선 push/pop 짝이 맞아 문제없지만,
`#2`로 짝이 어긋난 상태에서는 안전하지 않다. `#2`를 고치면서 방어 코드를 같이 넣는다.

---

## #6. 리팩터링 잔재 주석 정리

| | |
|---|---|
| **위치** | `aop/repository/TraceRepository.java:40-56` |
| **발견** | 3단계 |
| **우선순위** | 낮음 |
| **상태** | [ ] 미수정 |

`decreaseDepth()`, `getCurrentDepth()`가 주석으로 남아 있다. `362cc0c`에서
depth 카운터 → 스택으로 옮길 때의 중간 스냅샷. 히스토리는 git에 있으므로 삭제.

---

## #7. `getDeclaringType()`이 선언 타입을 반환해 상속 메서드에서 계층 판정이 깨진다

| | |
|---|---|
| **위치** | `aop/utils/MethodInfoExtractor.java:22` |
| **발견** | 4단계 |
| **우선순위** | 높음 (이미 우회 코드를 넣어가며 겪은 문제) |
| **상태** | [ ] 미수정 |

### 문제

```java
Class<?> targetClass = signature.getDeclaringType();   // "선언된" 타입
```

상속받은 인터페이스 메서드는 **부모 인터페이스**가 잡힌다. 그러면 자식에 붙인
`@Repository` / `@PerformanceMonitoring`이 보이지 않아 `Layer.UNKNOWN`,
`queryMonitoring = false`가 된다.

### 이미 우회 코드가 들어가 있다

```java
// test/repository/TestRepository.java
@Repository
@PerformanceMonitoring(queryMonitoring = true)
public interface TestRepository extends JpaRepository<Post,Long> {
    @Override
    List<Post> findAll();  // ← 직접 선언!      ← 이 주석이 증거
    ...
}
```

`findAll()`은 `JpaRepository`가 물려주는 메서드다. 그냥 두면 `getDeclaringType()`이
`JpaRepository`/`CrudRepository`를 반환해 어노테이션이 안 보인다.
그래서 `@Override`로 **다시 선언해서** 선언 타입을 `TestRepository`로 끌어온 것.

즉 **증상을 우회한 상태**이고 원인은 그대로 남아 있다.
라이브러리 사용자에게 "리포지토리 메서드를 전부 재선언하라"고 요구할 수는 없다.

### `BeanCheckController`의 정체

`test/controller/BeanCheckController.java`가 **이 문제를 디버깅하려고 만든 도구**다.
확인하는 항목이 정확히 이 문제의 진단 지표들이다.

- `isProxy` — 프록시로 감싸졌나
- `interfaces` — 어떤 인터페이스를 구현하나
- `hasPerformanceMonitoring` — 인터페이스에서 어노테이션이 보이나
- `advisors` — AOP 어드바이저가 실제로 붙었나

### 수정 방향

선언 타입이 아니라 **실제 대상 객체의 클래스**를 본다.

```java
Class<?> targetClass = AopProxyUtils.ultimateTargetClass(joinPoint.getTarget());
Method method = AopUtils.getMostSpecificMethod(signature.getMethod(), targetClass);
```

- `ultimateTargetClass()` — 프록시를 벗겨 진짜 클래스를 얻는다
- `getMostSpecificMethod()` — 인터페이스 메서드 대신 구현체 메서드를 찾는다

### 검증 방법

`TestRepository`에서 `@Override List<Post> findAll();` 재선언을 **지운다.**

- 수정 전: 계층이 `UNKNOWN`으로 찍히거나 쿼리 모니터링이 꺼진다
- 수정 후: 재선언 없이도 `REPOSITORY`로 정상 판정

---

## #8. `getSimpleName()`이라 패키지가 다른 동명 클래스가 섞인다

| | |
|---|---|
| **위치** | `aop/utils/MethodInfoExtractor.java:31` |
| **발견** | 4단계 |
| **우선순위** | 중간 |
| **상태** | [ ] 미수정 |

```java
.className(targetClass.getSimpleName())   // "UserService"
```

`com.a.UserService`와 `com.b.UserService`가 구분되지 않는다.
`MetricsCollector`가 `className + "." + methodName`을 키로 쓰므로(`collector/MetricsCollector.java:27`)
서로 다른 클래스의 통계가 한 바구니에 섞인다.

표시는 짧게 하되 **키는 FQCN**으로 두는 방식이 안전하다. `#4`(traceId 자르기)와 같은 성격의 문제.

---

## #9. UrlExtractor가 매핑 어노테이션을 하드코딩으로 6번 검사한다

| | |
|---|---|
| **위치** | `aop/utils/UrlExtractor.java:27-66` |
| **발견** | 4단계 |
| **우선순위** | 중간 |
| **상태** | [ ] 미수정 |

### 문제 1 — 커스텀 매핑 어노테이션을 못 잡는다

`@GetMapping` 등은 내부에 `@RequestMapping`을 메타 어노테이션으로 달고 있다.
지금은 6종을 이름으로 직접 검사하므로, 아래 같은 커스텀 어노테이션은 URL이 `null`이 된다.

```java
@GetMapping("/health")
public @interface HealthCheck { }
```

스프링 유틸 한 줄로 대체 가능하다.

```java
RequestMapping merged = AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class);
```

### 문제 2 — 항상 첫 번째만 본다

```java
String httpMethod = mapping.method().length > 0 ? mapping.method()[0].name() : "GET";
```

- `@RequestMapping(method = {GET, POST})` → GET만 기록
- `@GetMapping({"/a", "/b"})` → `/a`만 기록
- `@RequestMapping("/x")` (method 미지정) → 실제로는 모든 메서드 허용인데 `"GET"`으로 찍힘

---

## #10. `isAnnotationPresent`라 커스텀 스테레오타입을 못 잡는다

| | |
|---|---|
| **위치** | `aop/utils/LayerDetector.java:14-27` |
| **발견** | 4단계 |
| **우선순위** | 낮음 |
| **상태** | [ ] 미수정 |

`isAnnotationPresent`는 **직접 붙은 어노테이션만** 본다.
`@Service`를 메타로 갖는 커스텀 어노테이션은 `UNKNOWN`이 된다.

```java
@Service
public @interface DomainService { }
```

`AnnotatedElementUtils.hasAnnotation()`을 쓰면 메타 어노테이션까지 따라간다.
`#9`와 같은 계열의 문제 — **스프링의 어노테이션 유틸을 쓰지 않고 직접 검사**해서 생긴다.

---

## #11. `queries` 리스트가 SQL 원문을 쌓는데 아무도 읽지 않는다

| | |
|---|---|
| **위치** | `model/QueryStatistics.java:13, 21` |
| **발견** | 5단계 |
| **우선순위** | **최고** (과거 OOM의 실체) |
| **상태** | [ ] 미수정 |

```java
private List<String> queries = new ArrayList<>();

public void addQuery(String sql){
    totalQueryCount++;
    queries.add(sql);                    // ← SQL 원문 저장
    queryPatternCount.merge(extractPattern(sql), 1, Integer::sum);
}
```

`getQueries()`를 호출하는 곳이 레포 전체에 없다. N+1 판정에 쓰는 건 `queryPatternCount`뿐이다.
**쓰지 않을 SQL 원문을 계속 쌓고 있다.**

`e24f238` 시절엔 이 객체가 `ThreadLocal`에 담긴 채 정리되지 않아서, 스레드가 평생 실행한
모든 SQL이 누적됐다. 그게 과거 OOM의 실체.

### 수정 방향

필드를 삭제한다. 만약 "최근 실행된 쿼리 목록"을 화면에 보여줄 계획이 있다면
**상한을 둔 형태**(최근 N개 링버퍼)로 다시 설계한다. 무제한 누적은 안 된다.

---

## #12. N+1 판정과 리포트 목록의 기준이 다르다

| | |
|---|---|
| **위치** | `model/QueryStatistics.java:38-61` |
| **발견** | 5단계 |
| **우선순위** | 높음 (잘못된 진단이 화면에 뜬다) |
| **상태** | [ ] 미수정 |

```java
// 판정 — AND
if (count >= DEFAULT_MIN_REPEAT_COUNT && count >= totalQueryCount * DEFAULT_MIN_REPEAT_RATIO)

// 리포트 목록 — OR
.filter(e -> e.getValue() >= DEFAULT_MIN_REPEAT_COUNT || e.getValue() >= totalQueryCount * DEFAULT_MIN_REPEAT_RATIO)
```

`hasNPlusOne()`은 엄격하게 판정하는데 목록은 느슨하게 뽑는다.
→ 쿼리 100개 중 3번만 반복된 패턴이 "N+1 이슈"로 화면에 올라온다.

### 함께 볼 것

- **기준값이 하드코딩**이고 사용자가 조정할 수 없다. README는 "5회 이상"인데 코드는 `3`
- **`ratio`가 계산되지 않는다.** README 예시 JSON엔 `"ratio": 71.6`이 있는데
  `dto/NPlusOneIssue`엔 `pattern`, `count`뿐. 몇 %인지가 가장 중요한 정보인데 빠져 있다

### 수정 방향

판정 기준을 한 곳에서만 정의하고, 판정과 목록이 **같은 조건**을 쓰게 한다.
기준값은 설정 프로퍼티로 뺀다.

---

## #13. 패턴 정규화가 과하게/부족하게 뭉갠다

| | |
|---|---|
| **위치** | `model/QueryStatistics.java:26-32` |
| **발견** | 5단계 |
| **우선순위** | 중간 (오탐·미탐 요인) |
| **상태** | [ ] 미수정 |

```java
return sql.replaceAll("\\d+", "?")   // 숫자를 전부 ?로
        .replaceAll("'[^']*'", "?")
        .replaceAll("\"[^\"]*\"", "?")
        .toLowerCase().trim();
```

### 과하게 뭉개는 쪽

`\d+`가 숫자를 전부 바꾸므로 Hibernate 별칭까지 영향을 받는다.

```
select ... from post p1_0 where p1_0.id=?
  → select ... from post p?_? where p?_?.id=?
```

### 부족하게 뭉개는 쪽

`IN` 절 크기가 다르면 같은 쿼리인데 다른 패턴으로 센다. → **N+1 미탐**

```
where id in (?, ?)       ┐ 논리적으로 같은 쿼리인데
where id in (?, ?, ?)    ┘ 패턴이 달라 따로 집계됨
```

---

## #14. 실행 "전" 훅만 써서 쿼리 소요시간을 얻지 못한다

| | |
|---|---|
| **위치** | `aop/QueryInterceptor.java:18` |
| **발견** | 5단계 |
| **우선순위** | 중간 (기능 확장 — 성능 도구로서 핵심 정보 누락) |
| **상태** | [ ] 미수정 |

```java
public void onBeforeAnyExecute(StatementInformation statementInformation)
```

실행 **전** 훅이라 다음을 알 수 없다.

- 쿼리가 **몇 ms 걸렸는지** (개수만 알고 시간은 모름)
- 쿼리가 **성공했는지 실패했는지** (실패한 쿼리도 성공처럼 집계)

p6spy에는 종료 훅이 있고, 소요시간과 예외를 함께 준다.

```java
public void onAfterAnyExecute(StatementInformation info, long timeElapsedNanos, SQLException e)
```

성능 모니터링 도구인데 "이 쿼리가 느리다"를 못 짚는 건 큰 공백이다.
훅만 바꾸면 **가장 느린 쿼리 Top N** 같은 기능이 열린다.

---

## #15. `MetricsCollector`의 두 맵이 비워지지 않는다

| | |
|---|---|
| **위치** | `collector/MetricsCollector.java:17-18` |
| **발견** | 6단계 |
| **우선순위** | **최고** (ThreadLocal과 무관한 두 번째 OOM 경로) |
| **상태** | [ ] 미수정 |

```java
private final Map<String, RequestPerMetrics> metricsByRequest = new ConcurrentHashMap<>();
private final Map<String, List<PerformanceMetric>> metricsByMethod = new ConcurrentHashMap<>();
```

evict가 없다. `clear()`는 수동 API(`/performance/api/clear`)뿐이다.

```
요청 1건 = RequestPerMetrics 1개 + PerformanceMetric N개
        + metricsByMethod 에 N개 추가
```

**예외가 안 나도 시간만 지나면 터진다.** `#2`(ThreadLocal 누수)와 완전히 별개의 경로.

### 수정 방향

- 최근 N건만 유지하는 링버퍼, 또는 TTL 기반 만료
- 상한을 설정 프로퍼티로 노출
- `#4`(traceId 8자 충돌)도 상한을 두면 충돌 가능 구간에 도달하지 않아 함께 완화된다

---

## #16. `metricsByMethod`는 쌓기만 하고 읽는 곳이 없다

| | |
|---|---|
| **위치** | `collector/MetricsCollector.java:18, 27-28` |
| **발견** | 6단계 |
| **우선순위** | 높음 |
| **상태** | [ ] 미수정 |

```java
metricsByMethod.computeIfAbsent(key, k -> new CopyOnWriteArrayList<>()).add(metric);
```

호출마다 계속 추가되는데 **조회 API가 하나도 없다.** 관련 메서드가 전부 주석 처리돼 있다.

```java
//    public List<PerformanceMetric> getByMethod(String className, String methodName) {
//    public Map<String, Double> getAverageByMethod() {
//    public List<PerformanceMetric> getSlowestMethods(int count) {
```

### 판단이 필요하다

두 갈래다. 어느 쪽이든 지금 상태(쌓기만)는 안 된다.

- **살린다** → 메서드별 통계 API를 구현하고 상한을 건다 (`#15`와 함께)
- **버린다** → 필드와 주석 코드를 삭제한다

`#11`(`queries` 리스트), `#17`(`metricMap`)과 **같은 패턴**이다 — 만들어 채우는데 아무도 안 읽음.
이 레포의 반복되는 습관이므로 v2에서는 "읽는 코드부터 쓰고 쌓는 코드를 붙인다"로 순서를 뒤집을 것.

---

## #17. `calculate()`의 `metricMap`이 사용되지 않는다

| | |
|---|---|
| **위치** | `model/RequestPerMetrics.java:33-36` |
| **발견** | 6단계 |
| **우선순위** | 낮음 (요청마다 낭비되는 할당) |
| **상태** | [ ] 미수정 |

```java
Map<String, PerformanceMetric> metricMap = new HashMap<>();
for (PerformanceMetric metric : metrics) {
    metricMap.put(metric.getExecutionId(), metric);
}
// 이후 metricMap 을 읽는 코드가 없다
```

이어지는 로직은 `childrenMap`과 `metrics`만 사용한다. 통째로 삭제 가능.

---

## #18. `totalExecutionTime`에 리셋이 없다

| | |
|---|---|
| **위치** | `model/RequestPerMetrics.java:59` |
| **발견** | 6단계 |
| **우선순위** | 중간 (`#4`와 함께 발현) |
| **상태** | [ ] 미수정 |

```java
this.totalExecutionTime += metric.getSelfExecutionTime();   // += 만 있고 = 0 이 없음
```

`calculate()`가 두 번 실행되면 값이 두 배가 된다. 보통은 요청당 한 번이라 드러나지 않지만,
**`#4`(traceId 8자 충돌)가 나면 정확히 이 상황**이 된다.

```
traceId 충돌 → 같은 RequestPerMetrics 에 다른 요청 메트릭이 추가됨
           → 그 요청의 root 저장 시 calculate() 재실행
           → 트리도 섞이고 totalExecutionTime 도 누적
```

`calculate()` 시작에서 `totalExecutionTime = 0`으로 초기화하면 방어된다. `#4`와 묶어서 처리.

---

## #19. `Math.max(0, selfTime)`이 이상 징후를 덮는다

| | |
|---|---|
| **위치** | `model/RequestPerMetrics.java:58` |
| **발견** | 6단계 |
| **우선순위** | 중간 (버그를 숨기는 코드) |
| **상태** | [ ] 미수정 |

self time이 음수라는 건 **"자식 시간 합 > 부모 시간"**이라는 뜻이고, 정상이면 나올 수 없다.
원인은 보통 둘 중 하나다.

- **`#1` 이중 계측** — 같은 메서드가 부모-자식으로 두 번 잡힘
- **ms 정수 절삭** — 자식 여럿의 반올림 오차가 누적돼 부모를 넘김

`max(0, ...)`으로 덮으면 이상이 있어도 조용히 0으로 표시된다. **경고 로그를 남기거나
`hasAnomaly` 같은 플래그를 세워** 감지 가능하게 만들 것.

> 단, 자식이 **병렬 실행**(`@Async`, `parallelStream`)이면 정상적으로도 음수가 나온다.
> 이건 구조적 한계이므로 문서화 대상(아래 참조).

---

## #20. 저장 후에도 값이 바뀐다 — `selfExecutionTime`

| | |
|---|---|
| **위치** | `dto/PerformanceMetric.java:24-25` |
| **발견** | 6단계 |
| **우선순위** | 낮음 |
| **상태** | [ ] 미수정 |

```java
@Setter
private long selfExecutionTime;
```

다른 필드는 모두 불변인데 이것만 가변이다. 저장이 끝난 뒤 `calculate()`가 값을 채운다.
`CopyOnWriteArrayList`가 리스트는 보호하지만 **객체 내부는 보호하지 않으므로**,
대시보드가 조회하는 도중 `selfExecutionTime`이 아직 `0`인 상태를 볼 수 있다.

계산을 끝낸 뒤 새 객체로 만들어 교체하는 방식이면 이 틈이 사라진다.

---

## #21. `timestamp`가 시작 시각이 아니라 끝난 시각이다

| | |
|---|---|
| **위치** | `service/MetricsServiceImpl.java:56` |
| **발견** | 6단계 |
| **우선순위** | 낮음 |
| **상태** | [ ] 미수정 |

```java
.timestamp(LocalDateTime.now())   // save() 시점 = 메서드가 "끝난" 시각
```

저장 순서가 leaf→root라 **시간순 정렬 시 안쪽 메서드가 먼저** 나온다.

```
Repository  10:00:00.168   ← 먼저 찍힘
Service     10:00:00.185
Controller  10:00:00.253   ← 실제로는 가장 먼저 시작했는데 마지막
```

타임라인/간트 형태로 보여주려면 **시작 시각과 종료 시각을 함께** 기록해야 한다.
`#14`(쿼리 소요시간)와 묶으면 "요청 하나의 시간축" 뷰가 가능해진다.

---

## #22. `save()`가 원자적이지 않다

| | |
|---|---|
| **위치** | `collector/MetricsCollector.java:22-25` |
| **발견** | 6단계 |
| **우선순위** | 낮음 |
| **상태** | [ ] 미수정 |

```java
if(!metricsByRequest.containsKey(traceId)) metricsByRequest.put(traceId, new RequestPerMetrics(traceId));
metricsByRequest.get(traceId).addMetric(metric);
if(metric.getCalledBy()==null)
    metricsByRequest.get(traceId).calculate();
```

`containsKey` → `put` → `get` → `get`이 별개 연산이라 `ConcurrentHashMap`의 이점이 사라진다.

```java
RequestPerMetrics request = metricsByRequest.computeIfAbsent(traceId, RequestPerMetrics::new);
request.addMetric(metric);
if (metric.getCalledBy() == null) request.calculate();
```

---

## #23. `enabled=false`가 계측도 API도 끄지 못한다

| | |
|---|---|
| **위치** | `config/PerformanceWebConfig.java:10` |
| **발견** | 7단계 |
| **우선순위** | **최고** (문서가 안내하는 안전장치가 작동하지 않음) |
| **상태** | [ ] 미수정 |

README는 프로덕션에서 이 설정으로 끄라고 안내한다.

```yaml
performance:
  monitoring:
    enabled: false
```

그런데 `@ConditionalOnProperty`가 `PerformanceWebConfig`에만 붙어 있다.

| 컴포넌트 | `enabled=false` 일 때 |
|---|---|
| `PerformanceWebConfig` (정적 파일) | 꺼짐 |
| `PerformanceDashboardController` | **살아있음** |
| `PerformanceAspect` (계측) | **살아있음** |
| `QueryInterceptor` | **살아있음** |

HTML 페이지만 안 뜨고 **API는 그대로 응답하며 계측 오버헤드도 그대로**다.

### 수정 방향

자동 설정 클래스 레벨에 조건을 걸어 관련 빈이 통째로 등록되지 않게 한다.
`#26`(패키징)과 함께 처리.

---

## #24. 대시보드 API에 인증이 없고 SQL 원문이 노출된다

| | |
|---|---|
| **위치** | `controller/PerformanceDashboardController.java` |
| **발견** | 7단계 |
| **우선순위** | 높음 |
| **상태** | [ ] 미수정 |

`GET /performance/api/metrics` 응답에 실행된 SQL, URL, 클래스명, 메서드명이 전부 담긴다.
인증 장치가 없다.

### 함께 볼 것 — `/api/clear`가 GET이다

```java
@GetMapping("/api/clear")
public Map<String, String> clearMetrics() { return metricsService.clear(); }
```

상태를 바꾸는데 GET이다. 아래 한 줄로 남의 메트릭이 지워진다.

```html
<img src="http://그서버/performance/api/clear">
```

브라우저 프리페치나 크롤러가 우연히 지울 수도 있다. → POST/DELETE로 변경.

### 수정 방향

- 경로를 설정 프로퍼티로 노출 (`/performance` 하드코딩 제거 — 사용자 앱과 충돌 가능)
- 상태 변경 API는 POST/DELETE
- README에 시큐리티 연동 예시 추가

---

## #25. 스레드 풀 지표를 신뢰할 수 없다

| | |
|---|---|
| **위치** | `monitor/TomcatThreadPoolMonitor.java:51-80` |
| **발견** | 7단계 |
| **우선순위** | 높음 (틀린 숫자가 판단을 뒤집는다) |
| **상태** | [ ] 미수정 |

### 문제 1 — 최대값이 하드코딩

```java
return new TomcatThreadPoolStats(
        runnableThreads, httpThreads,
        200,        // 최대 스레드
        runnableThreads,
        8192        // 최대 커넥션
);
```

`server.tomcat.threads.max=50`으로 설정해도 화면엔 200이 뜬다.
**"50개 중 45개 사용 중"(위험)이 "200개 중 45개"(여유)로 보인다.**
설정값(`ServerProperties`)이나 톰캣 MBean(`Catalina:type=ThreadPool,*`)에서 읽어야 한다.

### 문제 2 — HTTP 스레드 판별이 너무 넓다

```java
|| (lower.contains("thread") && lower.contains("-"))
```

```
pool-1-thread-1                    → "thread" + "-"  → HTTP로 집계됨
ForkJoinPool.commonPool-worker-1   → "worker"        → HTTP로 집계됨
```

무관한 스레드가 섞여 숫자가 부풀려진다.

### 문제 3 — fallback이 지표를 왜곡한다

```java
if (httpThreads == 0) {
    httpThreads = threadCount;   // 전체 스레드 수를 HTTP 스레드로
```

못 찾았으면 `0` 또는 "측정 불가"여야 한다. 전체 숫자를 대신 넣으면 거짓말이 된다.

### 문제 4 — 스레드를 하나씩 조회한다

`getThreadInfo(threadId)`를 루프로 부른다. `getThreadInfo(long[])`로 한 번에 가능하고,
fallback 경로에서는 전체를 두 번 순회한다.

---

## #26. `/api/metrics`가 쌓인 전부를 반환하고 순서도 무작위다

| | |
|---|---|
| **위치** | `controller/PerformanceDashboardController.java:24`, `collector/MetricsCollector.java:32` |
| **발견** | 7단계 |
| **우선순위** | 중간 (`#15`와 곱해짐) |
| **상태** | [ ] 미수정 |

```java
return metricsByRequest.values().stream().toList();
```

- **전부 반환** — `#15`(무한 증가)와 곱해져, 10만 건이 쌓이면 5초마다 10만 건을 직렬화한다.
  페이지네이션도 개수 제한도 없다
- **순서 무보장** — `ConcurrentHashMap.values()`는 순서를 보장하지 않는다.
  "가장 최근 요청"이 목록 어디에 있을지 알 수 없다

### 함께 볼 것 — 내부 모델이 그대로 API 계약이 된다

`RequestPerMetrics`, `PerformanceMetric`을 직렬화해 그대로 내보낸다.
필드명 하나만 바꿔도 프론트가 깨진다. 응답 DTO를 분리할 것.

---

## #27. 죽은 파일 정리 — `backup.html`, `ThreadPoolStatsResponse`

| | |
|---|---|
| **위치** | `static/performance/backup.html`, `dto/ThreadPoolStatsResponse.java` |
| **발견** | 7단계 |
| **우선순위** | 낮음 |
| **상태** | [ ] 미수정 |

- `backup.html`이 `index.html`(925줄)과 완전 중복이고, 정적 리소스라
  **`/performance/backup.html`로 실제 접근된다**
- `ThreadPoolStatsResponse`는 어디서도 쓰이지 않는다 (컨트롤러는 `TomcatThreadPoolStats` 반환)

---

# 설계 메모 (버그는 아니지만 알아둘 것)

## `TraceManager`의 위임 계층이 형식적이다

```java
public TraceInfo start(){ return TraceRepository.getTrace(); }
public void end(){ TraceRepository.endTrace(); }
```

보통 이런 계층은 구현 교체나 테스트 대역을 위해 두는데, `TraceRepository`가 `static`이라
실제로는 교체할 수 없다. 지금은 "Aspect가 저장 방식을 몰라도 되게" 하는 정도의 의미.
진짜 교체 가능하게 하려면 인터페이스 + 인스턴스 메서드로 가야 한다.

## 트리 완성 시점을 데이터 구조가 알려주는 구조 — 잘 설계된 부분

```java
if(metric.getCalledBy() == null)      // 부모가 없다 = 최상위
    metricsByRequest.get(traceId).calculate();
```

`save()`가 `proceed()` **이후**에 호출되므로 저장 순서는 항상 leaf → root다.

```
Repository 끝 → save (calledBy = B)     계산 안 함
Service    끝 → save (calledBy = A)     계산 안 함
Controller 끝 → save (calledBy = null)  ★ 이 시점엔 모든 자식이 이미 저장됨
```

**"최상위가 끝났다 = 그 아래 전부 끝났다"**를 이용해, 별도 완료 신호나 타이머 없이
계산 시점을 잡는다. 리팩터링 시 `save()`를 비동기로 돌리거나 순서를 바꾸면
**이 전제가 깨진다.** (과거 `saveAsync`가 있었던 흔적이 있으므로 특히 주의)

## 중첩 귀속은 잘 설계된 부분이다 — 건드리지 말 것

`QueryRepository.addQuery()`가 활성 스택 **전체**를 순회하는 건 의도된 설계다.

```
Service.test()        qm=true → push A     스택 [A]
  Repository.findAll()  qm=true → push B   스택 [B, A]
      SQL 실행 → B에도 A에도 기록
```

각 메서드가 **자기 스코프에서 나간 쿼리**를 집계하게 된다.
그리고 이것이 README의 다음 안내를 설명한다.

> `Repository`에서 직접 사용할 경우 `N+1` 탐지 확률이 낮아질 가능성이 있습니다.

N+1은 **반복하는 쪽(부모)에서만 보이기 때문**이다. 리포지토리는 매번 쿼리를 하나씩만
낸 것이라 정상으로 보인다.

```
Service    A       = 301개  ← 여기서만 N+1이 보임
Repository B₁~B₃₀₀ = 각 1개  ← 리포지토리만 보면 정상
```

리팩터링 시 이 동작을 깨뜨리지 않도록 주의. 다만 순회 비용이 O(깊이)이고,
`#2`로 스택이 안 비워지면 죽은 이름표까지 순회하며 **제곱으로 증식**한다.

## p6spy 리스너는 어떻게 호출되는가

`QueryInterceptor`는 어디서도 직접 호출되지 않는다.
`p6spy-spring-boot-starter`(datasource-decorator)가 스프링 컨텍스트에서
`JdbcEventListener` 타입 빈을 찾아 자동 등록해준다. `@Component`만 붙이면 연결된다.

Aspect(이름표 걸기)와 p6spy 훅(쿼리 기록)은 **서로를 전혀 모르는데**,
같은 스레드에서 실행되기 때문에 ThreadLocal로 이어진다. ThreadLocal의 전형적 활용.

## `isRootCall`과 "스택이 비었다"는 서로 다른 판정 기준이다

- `isRootCall` → **traceId가 없었나**로 판정 (`TraceRepository.getTrace()`)
- 정리 → **스택이 비었나**로 판정 (`TraceRepository.endTrace()`)

정상 흐름에선 일치하지만 어긋나면 갈라진다. `#3`의 뿌리.
수정 시 판정 기준을 하나로 정하고 그 하나만 쓰도록.

---

# 백로그 — 아직 안 읽은 구간에서 미리 발견한 것

전체 훑어보기에서 나온 것들. 해당 단계에 도달하면 자세히 확인하고 위쪽 "확정된 개선 사항"으로 옮긴다.

## `#2` 수정 시 함께 볼 것

- [ ] `deactivateMonitoring()`이 `if` 블록 안에 있어서, 통계를 꺼내는 도중 예외가 나면
      이름표(pop)가 남는다 → `PerformanceAspect.java:56-62`
- [ ] `getStatistics()`가 없을 때마다 `new QueryStatistics()`를 새로 만든다.
      불변 EMPTY 상수로 대체 가능 → `aop/repository/QueryRepository.java:38`

## 문서화 대상

- [ ] **관측자 효과**: 자식의 1막·3막 오버헤드가 부모의 `proceed()` 안에서 발생하므로
      부모 시간에 계측 비용이 섞인다. 트리가 깊을수록 위쪽이 부풀려진다. 버그는 아니지만
      README에 한계로 명시 → `PerformanceAspect.java:50-53`
- [ ] **프록시 한계**: `private` 메서드와 자기호출(self-invocation)은 계측되지 않는다.
      `TestServiceImpl.test()` → `get()`이 그 예 (트리에서 통째로 빠짐)
- [ ] **병렬 자식은 self time이 음수가 된다.** 자식 시간을 순차 합산하므로
      `@Async`·`parallelStream`으로 자식이 동시에 돌면 합이 부모를 넘는다. 구조적 한계
- [ ] **N+1은 반복하는 쪽에서만 보인다.** Repository에 붙이면 각 호출이 쿼리 1개라 정상으로
      보인다. Service 계층 권장 이유를 README에 근거와 함께 설명할 것

## 우선순위 판단 필요 — 시간 단위

- [ ] ns를 ms로 정수 나눗셈해서 1ms 미만 메서드가 전부 `0`이 된다. self time 계산 시
      오차가 누적되고 `#19`의 `Math.max(0, ...)`로 덮인다. 마이크로초 저장 후 표시할 때
      변환하는 방식 검토 → `PerformanceAspect.java:53`

## #28. 스타터로서의 패키징 (읽기 범위 밖 — 별도 묶음)

| | |
|---|---|
| **우선순위** | 배포할 계획이라면 **최고**, 개인용이면 낮음 |
| **상태** | [ ] 미수정 |

- [ ] **라이브러리 jar에 `application.properties`가 포함된다.** DB 비밀번호와
      `ddl-auto=update`가 같이 실려가고, 소비자 클래스패스에 같은 이름이 둘이 되어
      해석 순서에 따라 남의 DB에 `ddl-auto=update`가 걸릴 수 있다
- [ ] **의존성이 전부 런타임 전파된다.** web·JPA·actuator·p6spy·MySQL 드라이버.
      JPA 안 쓰는 프로젝트에 붙이면 기동 실패하고, p6spy가 소비자 DataSource를 강제로 감싼다.
      `compileOnly` + `@ConditionalOnClass`로 전환
- [ ] **`AutoConfiguration`이 `@ComponentScan`이라** 소비자가 빈을 교체하거나 조건부로 끌 수 없다.
      `@Bean` 명시 등록 + `@ConditionalOnMissingBean`으로. `#23`도 여기서 함께 해결
- [ ] `bootJar` 끄고 `jar` 켜기. `test` 패키지를 별도 데모 모듈이나 `src/test`로 분리
- [ ] 죽은 코드 정리: `AsyncExecutor`(전체 주석), `MetricsRepository`, `MetricsInfo`,
      `MetricsDto`, `AsyncThreadPoolStats`, `MetricsService.createMetric()`, 주석 처리된 테스트 2개
- [ ] README 수정: `./mvnw` 안내하는데 Maven 래퍼 없음, MIT 배지 있는데 `LICENSE` 파일 없음,
      "비동기 저장 지원"이라 써 있는데 미구현, N+1 기준 "5회"인데 코드는 3
