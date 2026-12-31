package com.suhyun.performancestarter.aop;

import com.suhyun.performancestarter.annotation.PerformanceMonitoring;
import com.suhyun.performancestarter.aop.dto.MethodInfo;
import com.suhyun.performancestarter.aop.dto.TraceInfo;
import com.suhyun.performancestarter.aop.manager.QueryManager;
import com.suhyun.performancestarter.aop.manager.TraceManager;
import com.suhyun.performancestarter.aop.repository.QueryRepository;
import com.suhyun.performancestarter.aop.repository.TraceRepository;
import com.suhyun.performancestarter.aop.utils.MethodInfoExtractor;
import com.suhyun.performancestarter.service.MetricsService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 예외로 끝난 호출 뒤에도 스레드에 추적·쿼리 상태가 남지 않는지 확인한다.
 *
 * <p>과거에는 정리 코드가 {@code proceed()} 뒤에 그냥 이어져 있어, 예외가 나면
 * {@code ThreadLocal.remove()} 가 실행되지 않았다. 톰캣은 워커 스레드를 재사용하므로
 * 그 상태가 다음 요청으로 넘어가 쌓였고, 결국 OOM 으로 이어졌다.
 * 스프링 컨텍스트와 DB 없이, 같은 스레드에서 호출을 이어 가며 검증한다.
 */
class PerformanceAspectCleanupTest {

    private MetricsService metricsService;
    private Target proxy;

    @BeforeEach
    void setUp() {
        metricsService = mock(MetricsService.class);
        MethodInfoExtractor extractor = mock(MethodInfoExtractor.class);
        when(extractor.extract(any())).thenReturn(MethodInfo.builder()
                .className("Target").methodName("call").layer("SERVICE").queryMonitoring(true).build());

        PerformanceAspect aspect = new PerformanceAspect(new TraceManager(), extractor, metricsService, new QueryManager());
        AspectJProxyFactory factory = new AspectJProxyFactory(new Target());
        factory.addAspect(aspect);
        proxy = factory.getProxy();
    }

    @AfterEach
    void tearDown() {
        // 테스트가 실패해도 다음 테스트로 스레드 상태가 넘어가지 않게 한다
        while (!TraceRepository.endTrace()) {
            // 스택이 빌 때까지 비운다
        }
        QueryRepository.clearAll();
    }

    @Test
    void 예외로_끝난_호출_뒤에도_같은_스레드의_추적_상태가_비워진다() {
        assertThatThrownBy(() -> proxy.fail()).isInstanceOf(IllegalStateException.class);

        // 같은 스레드에서 새 추적을 시작하면 처음부터 다시 시작해야 한다
        TraceInfo next = TraceRepository.getTrace();
        assertThat(next.isRootCall()).isTrue();
        assertThat(next.getDepth()).isEqualTo(1);
        assertThat(next.getCalledBy()).isNull();
    }

    @Test
    void 예외로_끝난_호출이_쌓은_쿼리_통계가_스레드에_남지_않는다() {
        assertThatThrownBy(() -> proxy.fail()).isInstanceOf(IllegalStateException.class);

        ArgumentCaptor<TraceInfo> saved = ArgumentCaptor.forClass(TraceInfo.class);
        verify(metricsService).save(saved.capture(), any(), anyLong(), any());
        String failedExecutionId = saved.getValue().getExecutionId();

        // 실패한 호출의 통계가 지워졌고, 활성 목록도 비어 있어 새 쿼리가 그 호출에 붙지 않는다
        QueryRepository.addQuery("select 1");
        assertThat(QueryRepository.getStatistics(failedExecutionId).getTotalQueryCount()).isZero();
    }

    @Test
    void 예외가_반복돼도_추적_깊이가_누적되지_않는다() {
        for (int i = 0; i < 100; i++) {
            assertThatThrownBy(() -> proxy.fail()).isInstanceOf(IllegalStateException.class);
        }

        ArgumentCaptor<TraceInfo> saved = ArgumentCaptor.forClass(TraceInfo.class);
        verify(metricsService, times(100)).save(saved.capture(), any(), anyLong(), any());
        assertThat(saved.getAllValues()).allSatisfy(info -> {
            assertThat(info.getDepth()).isEqualTo(1);
            assertThat(info.isRootCall()).isTrue();
        });
    }

    @Test
    void 기록_저장이_실패해도_정리는_수행되고_원래_결과를_돌려준다() {
        doThrow(new RuntimeException("저장 실패")).when(metricsService).save(any(), any(), anyLong(), any());

        assertThat(proxy.ok()).isEqualTo("ok");

        TraceInfo next = TraceRepository.getTrace();
        assertThat(next.isRootCall()).isTrue();
        assertThat(next.getDepth()).isEqualTo(1);
    }

    @PerformanceMonitoring(queryMonitoring = true)
    static class Target {
        String ok() {
            QueryRepository.addQuery("select * from post where id = 1");
            return "ok";
        }

        void fail() {
            QueryRepository.addQuery("select * from post where id = 1");
            throw new IllegalStateException("의도적 예외");
        }
    }
}
