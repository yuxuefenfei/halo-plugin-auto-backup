package cn.wangwenzhu.autobackup.storage;

/**
 * Result of testing connectivity and directory permissions for a storage channel.
 */
public record ConnectionTestResult(
    boolean success,
    String message,
    String remoteDirectory,
    String accountInfo
) {
}
