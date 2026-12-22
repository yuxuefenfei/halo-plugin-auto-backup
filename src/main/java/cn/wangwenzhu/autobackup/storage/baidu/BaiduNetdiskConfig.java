package cn.wangwenzhu.autobackup.storage.baidu;

import cn.wangwenzhu.autobackup.storage.RetentionPolicy;
import lombok.Data;

/**
 * 百度网盘存储渠道配置模型（持久化在独立 Halo Secret 中）。
 */
@Data
public class BaiduNetdiskConfig {

    private boolean enabled = false;
    private String appKey = "";
    private String secretKey = "";
    private String appName = "";
    private String remoteDir = "halo-backups";
    private String retentionMode = "NONE";
    private Integer retentionCount = 5;
    private Integer retentionDays = 30;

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
     * 拼接规范化的百度网盘远端基础目录：/apps/{appName}/{remoteDir}。
     */
    public String buildRemoteBaseDir() {
        String cleanAppName = validateAppName(appName);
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

    public static String validateAppName(String value) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        if (trimmed.contains("/") || trimmed.contains("\\") || trimmed.contains("..")) {
            throw new IllegalArgumentException("应用名称（appName）不能包含 '/'、'\\' 或 '..'");
        }
        return trimmed;
    }

    private static String sanitizeSegment(String value) {
        if (value == null) {
            return "";
        }
        return value.trim().replaceAll("^/+|/+$", "");
    }

    public static String validateRemoteDir(String value) {
        return sanitizeSubPath(value);
    }

    private static String sanitizeSubPath(String value) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim().replace("\\", "/");
        trimmed = trimmed.replaceAll("/+", "/");
        String cleaned = trimmed.replaceAll("^/+|/+$", "");
        if (!cleaned.isEmpty()) {
            for (String segment : cleaned.split("/")) {
                if ("..".equals(segment)) {
                    throw new IllegalArgumentException("远端目录不能包含 '..' 路径段");
                }
            }
        }
        return cleaned;
    }
}
