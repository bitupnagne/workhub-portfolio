package com.portfolio.worksystem.mcp;

import java.time.Clock;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * [MCP] 토큰별 호출 제한(분당/일당). 공개 데모에서 AI 클라이언트의 반복 호출이 서버를 점유하지 않게 막는다.
 * 단일 인스턴스 기준 메모리 카운터라 재시작하면 초기화된다.
 */
@Component
public class McpRateLimiter {
    static final int PER_MINUTE = 30;
    static final int PER_DAY = 500;

    private final Clock clock;
    private final ConcurrentMap<Long, Window> windows = new ConcurrentHashMap<>();

    @Autowired
    public McpRateLimiter() {
        this(Clock.systemUTC());
    }

    McpRateLimiter(Clock clock) {
        this.clock = clock;
    }

    public boolean tryAcquire(Long tokenId) {
        long nowMillis = clock.millis();
        Window window = windows.computeIfAbsent(tokenId, id -> new Window());
        synchronized (window) {
            long minute = nowMillis / 60_000L;
            long day = nowMillis / 86_400_000L;
            if (window.minute != minute) { window.minute = minute; window.minuteCount = 0; }
            if (window.day != day) { window.day = day; window.dayCount = 0; }
            if (window.minuteCount >= PER_MINUTE || window.dayCount >= PER_DAY) {
                return false;
            }
            window.minuteCount++;
            window.dayCount++;
            return true;
        }
    }

    private static final class Window {
        long minute = -1;
        long day = -1;
        int minuteCount;
        int dayCount;
    }
}
