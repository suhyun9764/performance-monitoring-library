package com.suhyun.performancestarter.test.lab;

import com.suhyun.performancestarter.annotation.PerformanceMonitoring;
import com.suhyun.performancestarter.test.entity.Comment;
import com.suhyun.performancestarter.test.entity.Post;
import com.suhyun.performancestarter.test.repository.TestRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * OOM 재현 실험용 서비스.
 *
 * <p>라이브러리 코드는 전혀 수정하지 않는다. 지금 코드에 이미 존재하는
 * "예외 발생 시 PerformanceAspect 의 3막(정리)이 통째로 스킵되는" 결함(#2)을
 * 그대로 이용한다.
 *
 * <p>leak() 은 쿼리를 잔뜩 발생시킨 뒤 예외를 던지고,
 * normal() 은 같은 쿼리를 발생시키되 정상 종료한다. 둘의 힙 증가를 비교한다.
 */
@Service
@PerformanceMonitoring(queryMonitoring = true)
@RequiredArgsConstructor
public class LeakLabService {

    private final TestRepository testRepository;

    /** 쿼리 → 예외. Aspect 의 정리 코드가 실행되지 않는다. */
    @Transactional(readOnly = true)
    public void leak() {
        touchAll();
        throw new IllegalStateException("의도적 예외 - Aspect 정리 스킵 유발");
    }

    /** 대조군. 같은 쿼리를 내고 정상 종료한다. */
    @Transactional(readOnly = true)
    public void normal() {
        touchAll();
    }

    /** N+1 을 일으켜 요청당 쿼리 수를 늘린다. */
    private void touchAll() {
        List<Post> posts = testRepository.findAll();
        for (Post post : posts) {
            for (Comment comment : post.getComments()) {
                comment.getContent();
            }
        }
    }
}
