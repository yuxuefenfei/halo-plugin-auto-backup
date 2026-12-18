package cn.wangwenzhu.autobackup.storage;

/**
 * 内存态上传进度快照，用于通过 SSE 实时推送与列表查询动态拼装（不落库，避免高频写放大）。
 */
public record UploadProgress(
    String stage,
    int completedParts,
    int totalParts,
    long uploadedBytes,
    long totalBytes,
    int percent,
    String message
) {

    public static final String STAGE_HASHING = "HASHING";
    public static final String STAGE_PRECREATE = "PRECREATE";
    public static final String STAGE_UPLOADING_SLICES = "UPLOADING_SLICES";
    public static final String STAGE_MERGING = "MERGING";

    public static UploadProgress hashing(long totalBytes) {
        return new UploadProgress(
            STAGE_HASHING, 0, 0, 0L, Math.max(0L, totalBytes), 0, "计算分片校验中...");
    }

    public static UploadProgress precreate(int totalParts, long totalBytes) {
        return new UploadProgress(
            STAGE_PRECREATE, 0, Math.max(0, totalParts), 0L, Math.max(0L, totalBytes), 2,
            "初始化上传...");
    }

    public static UploadProgress uploadingSlice(
        int completedParts,
        int totalParts,
        long uploadedBytes,
        long totalBytes,
        String message) {
        long safeTotal = Math.max(0L, totalBytes);
        long safeUploaded = Math.min(Math.max(0L, uploadedBytes), safeTotal);
        int pct;
        if (safeTotal > 0) {
            pct = (int) Math.min(98, Math.max(2, Math.round(safeUploaded * 98.0 / safeTotal)));
        } else if (totalParts > 0) {
            pct = (int) Math.min(98, Math.max(2, Math.round(completedParts * 98.0 / totalParts)));
        } else {
            pct = 0;
        }
        return new UploadProgress(
            STAGE_UPLOADING_SLICES,
            Math.max(0, completedParts),
            Math.max(0, totalParts),
            safeUploaded,
            safeTotal,
            pct,
            message
        );
    }

    public static UploadProgress merging(int totalParts, long totalBytes) {
        long safeTotal = Math.max(0L, totalBytes);
        int safeParts = Math.max(0, totalParts);
        return new UploadProgress(
            STAGE_MERGING, safeParts, safeParts, safeTotal, safeTotal, 99, "合并远端文件...");
    }
}
