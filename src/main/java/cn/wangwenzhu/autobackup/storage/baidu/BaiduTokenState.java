package cn.wangwenzhu.autobackup.storage.baidu;

import java.time.Duration;
import java.time.Instant;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Persisted OAuth 2.0 token state for Baidu Netdisk.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class BaiduTokenState {

    private String accessToken;
    private String refreshToken;
    private Instant expiresAt;
    private Instant updatedAt;
    private String scope;

    public boolean isValidAt(Instant now, Duration refreshAheadWindow) {
        if (accessToken == null || accessToken.isBlank() || expiresAt == null) {
            return false;
        }
        return expiresAt.isAfter(now.plus(refreshAheadWindow));
    }
}
