package com.suhyun.performancestarter.aop.repository;

import com.suhyun.performancestarter.aop.dto.TraceInfo;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.UUID;

public class TraceRepository {

    private static final ThreadLocal<String> traceId = new ThreadLocal<>();
    private static final ThreadLocal<Deque<String>> executionStack =
            ThreadLocal.withInitial(ArrayDeque::new);

    private static String startTrace() {
        String id = UUID.randomUUID().toString().substring(0, 8);
        traceId.set(id);
        return id;
    }

    public static TraceInfo getTrace() {
        String id = traceId.get();
        boolean isRootCall = false;
        if (id == null) {
            id = startTrace();
            isRootCall = true;
        }
        String executionId = UUID.randomUUID().toString();
        String parentExecutionId = executionStack.get().peek();
        executionStack.get().push(executionId);
        return TraceInfo.builder()
                .traceId(id)
                .depth(executionStack.get().size()) // 필요하면)
                .isRootCall(isRootCall)
                .calledBy(parentExecutionId)
                .executionId(executionId)
                .build();
    }

//    public static int increaseDepth() {
//        int current = depth.get();
//        depth.set(current + 1);
//        return current;
//    }

//    public static void decreaseDepth() {
//        executionStack.get().pop();
//        if (executionStack.get().isEmpty()) {
//            traceId.remove();
//            executionStack.remove();
//        }
//    }

//    public static int getCurrentDepth() {
//        return depth.get();
//    }

    /**
     * 현재 실행을 스택에서 제거한다.
     *
     * @return 이 호출로 추적이 완전히 끝났는지 (= 스택이 비었는지).
     *         호출측은 이 값을 정리 트리거로 쓴다. 과거에는 {@code isRootCall} 플래그를
     *         따로 썼는데, 예외 경로에서 두 기준이 갈라져 쿼리 상태만 영영 남는 일이 있었다.
     */
    public static boolean endTrace() {
        Deque<String> stack = executionStack.get();
        if (!stack.isEmpty()) {   // 정리가 한 번 어긋나도 pop() 이 터지지 않도록 방어
            stack.pop();
        }
        if (stack.isEmpty()) {
            traceId.remove();
            executionStack.remove();
            return true;
        }
        return false;
    }
}