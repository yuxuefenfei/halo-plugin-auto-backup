package cn.wangwenzhu.autobackup.storage;

/**
 * Result returned by a storage provider after uploading a backup archive.
 */
public record StorageUploadResult(
    String remotePath,
    long fileSize
) {
}
