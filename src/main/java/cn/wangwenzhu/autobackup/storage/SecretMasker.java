package cn.wangwenzhu.autobackup.storage;

import java.util.regex.Pattern;

/**
 * Masks sensitive credentials (tokens, secrets) in logs, error messages, and API responses.
 */
public final class SecretMasker {

    private static final Pattern QUERY_SECRET_PATTERN = Pattern.compile(
        "(?i)(access_token|refresh_token|client_secret|secret_key|secretKey|fallbackRefreshToken|token|password)=([^&\\s\"']+)"
    );

    private static final Pattern JSON_SECRET_PATTERN = Pattern.compile(
        "(?i)\"(access_token|refresh_token|client_secret|secret_key|secretKey|fallbackRefreshToken)\"\\s*:\\s*\"([^\"]+)\""
    );

    private SecretMasker() {
    }

    /**
     * Masks a raw secret value for display (e.g. "abcd****wxyz").
     */
    public static String mask(String secret) {
        if (secret == null || secret.isBlank()) {
            return "";
        }
        String trimmed = secret.trim();
        if (trimmed.length() <= 6) {
            return "******";
        }
        int prefixLen = Math.min(4, trimmed.length() / 4);
        int suffixLen = Math.min(4, trimmed.length() / 4);
        return trimmed.substring(0, prefixLen) + "****"
            + trimmed.substring(trimmed.length() - suffixLen);
    }

    /**
     * Sanitizes free-form text (such as HTTP error bodies or exception messages)
     * to prevent tokens or secrets from leaking into logs or persistent storage.
     */
    public static String sanitize(String text) {
        if (text == null || text.isBlank()) {
            return text;
        }
        String masked = QUERY_SECRET_PATTERN.matcher(text).replaceAll("$1=***");
        masked = JSON_SECRET_PATTERN.matcher(masked).replaceAll("\"$1\":\"***\"");
        return masked;
    }
}
