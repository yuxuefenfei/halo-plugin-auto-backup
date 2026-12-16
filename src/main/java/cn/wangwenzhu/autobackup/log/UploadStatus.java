package cn.wangwenzhu.autobackup.log;

/**
 * Lifecycle state of a single channel upload task.
 */
public enum UploadStatus {
    PENDING,
    UPLOADING,
    SUCCESS,
    FAILED
}
