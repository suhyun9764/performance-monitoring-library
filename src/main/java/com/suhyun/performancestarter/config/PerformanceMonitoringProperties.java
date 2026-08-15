package com.suhyun.performancestarter.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 모니터링 설정.
 *
 * <pre>
 * performance:
 *   monitoring:
 *     enabled: true
 *     max-requests: 500          # 보관할 최근 요청 수 (초과 시 오래된 것부터 제거)
 *     n-plus-one:
 *       min-repeat-count: 3      # 같은 패턴이 몇 회 이상 반복되면 의심
 *       min-repeat-ratio: 0.3    # 그리고 전체 쿼리의 몇 % 이상이어야 하는지
 * </pre>
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "performance.monitoring")
public class PerformanceMonitoringProperties {

    /** 전체 기능 on/off. false 면 계측·대시보드·API 가 모두 등록되지 않는다. */
    private boolean enabled = true;

    /** 메모리에 보관할 최근 요청 수. 초과분은 오래된 것부터 제거된다. */
    private int maxRequests = 500;

    private NPlusOne nPlusOne = new NPlusOne();

    @Getter
    @Setter
    public static class NPlusOne {
        /** 같은 패턴 반복 횟수 임계값. */
        private int minRepeatCount = 3;

        /** 전체 쿼리 대비 비율 임계값 (0.3 = 30%). */
        private double minRepeatRatio = 0.3;

        /** 이보다 쿼리가 적으면 판단하지 않는다. */
        private int minTotalQueryCount = 3;
    }
}
