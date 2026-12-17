package cn.wangwenzhu.autobackup.storage.baidu;

import java.time.Duration;
import java.time.Instant;

/**
 * 百度网盘 OAuth 2.0 持久化 Token 快照。使用不可变 record 避免多线程共享刷新结果时状态被意外篡改。
 */
public record BaiduTokenState(
    String accessToken,
    String refreshToken,
    Instant expiresAt,
    Instant updatedAt,
    String scope
) {

    public boolean isValidAt(Instant now, Duration refreshAheadWindow) {
        if (accessToken == null || accessToken.isBlank() || expiresAt == null) {
            return false;
        }
        return expiresAt.isAfter(now.plus(refreshAheadWindow));
    }
}
