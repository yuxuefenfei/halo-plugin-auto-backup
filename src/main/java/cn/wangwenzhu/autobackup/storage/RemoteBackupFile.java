package cn.wangwenzhu.autobackup.storage;

import java.time.Instant;

/**
 * Metadata of a remote backup file returned by a storage provider.
 */
public record RemoteBackupFile(
    String name,
    String path,
    long size,
    Instant modifiedAt
) {
}
