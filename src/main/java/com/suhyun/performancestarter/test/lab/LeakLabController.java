package com.suhyun.performancestarter.test.lab;

import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 실험용 엔드포인트.
 *
 * <p>서비스에서 던진 예외를 여기서 잡아 200 으로 응답한다.
 * 부하 도구가 에러로 중단되지 않게 하려는 것일 뿐, 누수는 이미 발생한 뒤다.
 * (Aspect 는 서비스 메서드를 감싸고 있으므로, 예외가 그 경계를 통과하는 순간 정리가 스킵된다)
 */
@RestController
@RequestMapping("/lab")
@RequiredArgsConstructor
public class LeakLabController {

    private final LeakLabService leakLabService;

    /** 누수 유발. 예외로 끝난다. */
    @GetMapping("/leak")
    public String leak() {
        try {
            leakLabService.leak();
            return "unreachable";
        } catch (IllegalStateException expected) {
            return "boom";
        }
    }

    /** 대조군. 정상 종료한다. */
    @GetMapping("/normal")
    public String normal() {
        leakLabService.normal();
        return "ok";
    }
}
