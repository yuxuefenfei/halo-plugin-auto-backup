package cn.wangwenzhu.autobackup.log;

import cn.wangwenzhu.autobackup.storage.StorageChannelType;
import java.time.Instant;
import lombok.Data;
import lombok.EqualsAndHashCode;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/**
 * Halo native Extension recording every remote cloud backup upload execution.
 */
@Data
@EqualsAndHashCode(callSuper = true)
@GVK(
    group = "autobackup.wangwenzhu.cn",
    version = "v1alpha1",
    kind = "BackupUploadLog",
    plural = "backupuploadlogs",
    singular = "backupuploadlog"
)
public class BackupUploadLog extends AbstractExtension {

    private Spec spec = new Spec();

    @Data
    public static class Spec {
        private String batchId;
        private String backupName;
        private String backupFilename;
        private Long fileSize;
        private StorageChannelType channel;
        private String remotePath;
        private UploadStatus status;
        private Integer retryCount = 0;
        private Instant startedAt;
        private Instant finishedAt;
        private Long durationMs;
        private String errorCode;
        private String errorMessage;
        private Integer cleanedRemoteCount = 0;
    }
}
