package com.suhyun.performancestarter.aop.manager;

import com.suhyun.performancestarter.aop.dto.TraceInfo;
import com.suhyun.performancestarter.aop.repository.TraceRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.UUID;

@Component
@Slf4j
public class TraceManager {

    public TraceInfo start(){
        return TraceRepository.getTrace();
    }

    /** @return 추적이 완전히 끝났는지 (스택이 비었는지). 쿼리 상태 정리 트리거로 쓴다. */
    public boolean end(){
       return TraceRepository.endTrace();
    }
}
