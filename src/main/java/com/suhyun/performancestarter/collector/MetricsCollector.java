package com.suhyun.performancestarter.collector;

import com.suhyun.performancestarter.config.PerformanceMonitoringProperties;
import com.suhyun.performancestarter.dto.PerformanceMetric;
import com.suhyun.performancestarter.model.RequestPerMetrics;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 요청별 메트릭 인메모리 저장소.
 *
 * <p><b>상한이 있다.</b> 예전에는 무제한이라, 예외가 한 번도 없어도 요청이 쌓이기만 하면
 * 언젠가 터지는 <i>두 번째 OOM 경로</i>였다. 지금은 최근 {@code performance.monitoring.max-requests}
 * 건만 유지하고 오래된 것부터 버린다.
 *
 * <p>[삭제] {@code metricsByMethod} — 적재만 하고 읽는 코드가 없었다(조회 API가 전부 주석 처리).
 * "쌓기만 하고 읽지 않는 자료구조" 세 곳 중 하나.
 */
@Component
public class MetricsCollector {

    private final MetricsRepository metricsRepository;

    /** 삽입 순서 LinkedHashMap + removeEldestEntry 로 최근 N건만 유지한다. */
    private final Map<String, RequestPerMetrics> metricsByRequest;

    public MetricsCollector(MetricsRepository metricsRepository,
                            PerformanceMonitoringProperties properties) {
        this.metricsRepository = metricsRepository;
        final int maxRequests = Math.max(1, properties.getMaxRequests());
        this.metricsByRequest = Collections.synchronizedMap(
                new LinkedHashMap<>(16, 0.75f, false) {
                    @Override
                    protected boolean removeEldestEntry(Map.Entry<String, RequestPerMetrics> eldest) {
                        return size() > maxRequests;
                    }
                });
    }

    public void save(PerformanceMetric metric) {
        RequestPerMetrics request;
        synchronized (metricsByRequest) {
            request = metricsByRequest.computeIfAbsent(metric.getTraceId(), RequestPerMetrics::new);
        }
        request.addMetric(metric);

        // calledBy == null = 최상위. 저장 순서가 leaf → root 이므로 이 시점에 자식이 전부 들어와 있다.
        if (metric.getCalledBy() == null) {
            request.calculate();
        }
    }

    public List<RequestPerMetrics> getAll() {
        synchronized (metricsByRequest) {
            return List.copyOf(metricsByRequest.values());
        }
    }

    public void clear() {
        synchronized (metricsByRequest) {
            metricsByRequest.clear();
        }
    }
}
