package cn.wangwenzhu.autobackup.storage;

/**
 * Unified exception thrown by cloud storage providers.
 * Carries structured retryability and token-expiration flags so the orchestrator
 * can handle retries and credential refreshes uniformly.
 */
public class StorageException extends RuntimeException {

    private final String errorCode;
    private final boolean retryable;
    private final boolean tokenExpired;

    public StorageException(String errorCode, String message, boolean retryable,
        boolean tokenExpired) {
        super(SecretMasker.sanitize(message));
        this.errorCode = errorCode;
        this.retryable = retryable;
        this.tokenExpired = tokenExpired;
    }

    public StorageException(String errorCode, String message, boolean retryable,
        boolean tokenExpired, Throwable cause) {
        super(SecretMasker.sanitize(message), cause);
        this.errorCode = errorCode;
        this.retryable = retryable;
        this.tokenExpired = tokenExpired;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public boolean isRetryable() {
        return retryable;
    }

    public boolean isTokenExpired() {
        return tokenExpired;
    }

    public static StorageException nonRetryable(String errorCode, String message) {
        return new StorageException(errorCode, message, false, false);
    }

    public static StorageException retryable(String errorCode, String message, Throwable cause) {
        return new StorageException(errorCode, message, true, false, cause);
    }

    public static StorageException tokenExpired(String errorCode, String message) {
        return new StorageException(errorCode, message, false, true);
    }
}
