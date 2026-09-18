package com.suhyun.performancestarter.aop;

import com.suhyun.performancestarter.aop.manager.QueryManager;
import com.suhyun.performancestarter.aop.utils.MethodInfoExtractor;
import com.suhyun.performancestarter.aop.manager.TraceManager;
import com.suhyun.performancestarter.aop.dto.MethodInfo;
import com.suhyun.performancestarter.aop.dto.TraceInfo;
import com.suhyun.performancestarter.dto.NPlusOneIssue;
import com.suhyun.performancestarter.aop.dto.QueryInfo;
import com.suhyun.performancestarter.model.QueryStatistics;
import com.suhyun.performancestarter.service.MetricsService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

@Aspect
@Component
@RequiredArgsConstructor
@Slf4j
public class PerformanceAspect {
    private final TraceManager traceManager;
    private final MethodInfoExtractor methodInfoExtractor;
    private final MetricsService metricsService;
    private final QueryManager queryManager;


    @Around("@annotation(com.suhyun.performancestarter.annotation.PerformanceMonitoring)")
    public Object measureMethod(ProceedingJoinPoint joinPoint) throws Throwable {
        return measurePerformance(joinPoint);
    }

    @Around("@within(com.suhyun.performancestarter.annotation.PerformanceMonitoring)")
    public Object measureClass(ProceedingJoinPoint joinPoint) throws Throwable {
        return measurePerformance(joinPoint);
    }

    /**
     * 3막 구성: 준비 → proceed → 정리.
     *
     * <p>정리(3막)는 반드시 {@code finally} 에서 수행한다. 과거에는 {@code proceed()} 뒤에
     * 그냥 이어 썼는데, 예외가 나면 {@code ThreadLocal.remove()} 를 포함한 정리가 통째로
     * 스킵됐다. 톰캣은 워커 스레드를 재사용하므로 한 번 오염된 스레드는 영구히 오염된다.
     * 거기에 쿼리 기록이 활성 스택 전체를 순회하는 구조가 겹쳐 O(N²) 로 증식했다.
     */
    private Object measurePerformance(ProceedingJoinPoint joinPoint) throws Throwable {
        TraceInfo traceInfo = traceManager.start();
        MethodInfo methodInfo = methodInfoExtractor.extract(joinPoint);
        if (methodInfo.isQueryMonitoring()) {
            queryManager.activateMonitoring(traceInfo.getExecutionId());
        }

        long startTime = System.nanoTime();
        try {
            return joinPoint.proceed();
        } finally {
            long executionTime = (System.nanoTime() - startTime) / 1_000_000;
            try {
                QueryInfo queryInfo = null;
                if (methodInfo.isQueryMonitoring()) {
                    QueryStatistics stats = queryManager.getStatistics(traceInfo.getExecutionId());
                    if (stats.getTotalQueryCount() > 0) {
                        queryInfo = buildQueryInfo(stats);
                    }
                    queryManager.deactivateMonitoring();
                }
                // 실패한 호출도 기록한다 — 병목 분석에는 예외로 끝난 호출이 오히려 중요하다
                metricsService.save(traceInfo, methodInfo, executionTime, queryInfo);
            } catch (Exception recordingFailure) {
                // 계측 실패가 비즈니스 로직을 무너뜨리면 안 된다. 다만 정리는 아래에서 반드시 한다.
                log.warn("성능 기록 실패 (계측만 건너뛴다)", recordingFailure);
            } finally {
                // 정리 기준 통일: 추적 스택이 비는 시점 = 쿼리 상태를 비우는 시점.
                // 과거에는 쿼리 쪽만 isRootCall 플래그를 봐서 예외 경로에서 기준이 갈라졌다.
                if (traceManager.end()) {
                    queryManager.end();
                }
            }
        }
    }

    private QueryInfo buildQueryInfo(QueryStatistics stats) {
        QueryInfo.QueryInfoBuilder builder = QueryInfo.builder()
                .totalQueryCount(stats.getTotalQueryCount())
                .hasNPlusOne(stats.hasNPlusOne());

        if (stats.hasNPlusOne()) {
            List<Map.Entry<String, Integer>> suspiciousPatterns =
                    stats.getSuspiciousPatterns();

            List<NPlusOneIssue> issues = suspiciousPatterns.stream()
                    .map(entry -> NPlusOneIssue.builder()
                            .pattern(entry.getKey())
                            .count(entry.getValue())
                            .build())
                    .toList();

            builder.nPlusOneIssues(issues);
        }

        return builder.build();
    }

}
