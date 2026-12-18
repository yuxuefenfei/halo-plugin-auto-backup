package cn.wangwenzhu.autobackup.storage;

import java.nio.file.Path;
import java.util.function.Consumer;

/**
 * 多云存储统一上传请求上下文，封装本地文件路径、目标文件名及可选的分片进度回调。
 */
public record UploadRequest(
    Path localFile,
    String remoteFilename,
    Consumer<UploadProgress> progressListener
) {

    public void reportProgress(UploadProgress progress) {
        if (progressListener == null || progress == null) {
            return;
        }
        try {
            progressListener.accept(progress);
        } catch (Exception ignored) {
            // 进度回调异常不影响主上传链路
        }
    }
}
