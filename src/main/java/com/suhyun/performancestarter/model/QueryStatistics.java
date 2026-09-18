package com.suhyun.performancestarter.model;

import lombok.Getter;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Getter
public class QueryStatistics {
    private int totalQueryCount = 0;
    /*
     * [삭제] private List<String> queries — SQL 원문을 전량 보관했으나 읽는 코드가 없었다.
     * N+1 판정에 쓰는 것은 queryPatternCount 뿐이다. 과거 OOM에서 힙의 85%를 차지한 실체.
     */
    private Map<String, Integer> queryPatternCount = new HashMap<>();

    private static final int DEFAULT_MIN_REPEAT_COUNT = 3;
    private static final double DEFAULT_MIN_REPEAT_RATIO = 0.3;

    public void addQuery(String sql){
        totalQueryCount++;
        String pattern = extractPattern(sql);
        queryPatternCount.merge(pattern,1,Integer::sum);
    }

    private String extractPattern(String sql) {
        return sql.replaceAll("\\d+", "?")
                .replaceAll("'[^']*'", "?")
                .replaceAll("\"[^\"]*\"", "?")
                .toLowerCase()
                .trim();
    }

    public boolean hasNPlusOne() {
        return hasNPlusOne(DEFAULT_MIN_REPEAT_COUNT, DEFAULT_MIN_REPEAT_RATIO);
    }

    public boolean hasNPlusOne(int minRepeatCount, double minRepeatRatio) {
        // 쿼리가 너무 적으면 판단 안 함
        if (totalQueryCount < 3) {
            return false;
        }

        for (int count : queryPatternCount.values()) {
            // 절대값 조건 && 비율 조건
            if (count >= minRepeatCount &&
                    count >= totalQueryCount * minRepeatRatio) {
                return true;
            }
        }

        return false;
    }

    public List<Map.Entry<String, Integer>> getSuspiciousPatterns() {
        return queryPatternCount.entrySet().stream()
                .filter(e -> e.getValue() >= DEFAULT_MIN_REPEAT_COUNT ||
                        e.getValue() >= totalQueryCount * DEFAULT_MIN_REPEAT_RATIO)
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .toList();
    }

}
