package cn.wangwenzhu.autobackup.storage.baidu;

import java.time.Duration;
import java.time.Instant;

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
