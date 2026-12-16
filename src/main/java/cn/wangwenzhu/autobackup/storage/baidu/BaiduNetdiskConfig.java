package cn.wangwenzhu.autobackup.storage.baidu;

import cn.wangwenzhu.autobackup.storage.RetentionPolicy;
import lombok.Data;

/**
 * User configuration model for the Baidu Netdisk storage channel (settings group: baiduNetdisk).
 */
@Data
public class BaiduNetdiskConfig {

    public static final String SETTINGS_GROUP = "baiduNetdisk";

    private boolean enabled = false;
    private String appKey = "";
    private String secretKey = "";
    private String appName = "";
    private String remoteDir = "halo-backups";
    private String retentionMode = "NONE";
    private Integer retentionCount = 5;
    private Integer retentionDays = 30;
    private String fallbackRefreshToken = "";

    public RetentionPolicy toRetentionPolicy() {
        if ("COUNT".equalsIgnoreCase(retentionMode)) {
            int count = retentionCount != null && retentionCount > 0 ? retentionCount : 5;
            return RetentionPolicy.byCount(count);
        }
        if ("DAYS".equalsIgnoreCase(retentionMode)) {
            int days = retentionDays != null && retentionDays > 0 ? retentionDays : 30;
            return RetentionPolicy.byDays(days);
        }
        return RetentionPolicy.none();
    }

    /**
     * Builds the normalized Baidu Netdisk target directory: /apps/{appName}/{remoteDir}.
     */
    public String buildRemoteBaseDir() {
        String cleanAppName = sanitizeSegment(appName);
        if (cleanAppName.isEmpty()) {
            throw new IllegalArgumentException("未配置百度网盘开放平台应用名称（appName）");
        }
        StringBuilder sb = new StringBuilder("/apps/").append(cleanAppName);
        String cleanSubDir = sanitizeSubPath(remoteDir);
        if (!cleanSubDir.isEmpty()) {
            sb.append('/').append(cleanSubDir);
        }
        return sb.toString();
    }

    public String buildRemoteFilePath(String filename) {
        return buildRemoteBaseDir() + "/" + sanitizeSegment(filename);
    }

    private static String sanitizeSegment(String value) {
        if (value == null) {
            return "";
        }
        return value.trim().replaceAll("^/+|/+$", "");
    }

    private static String sanitizeSubPath(String value) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim().replace("\\", "/");
        trimmed = trimmed.replaceAll("/+", "/");
        return trimmed.replaceAll("^/+|/+$", "");
    }
}
