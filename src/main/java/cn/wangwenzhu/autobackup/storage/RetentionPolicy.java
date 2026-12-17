package cn.wangwenzhu.autobackup.storage;

/**
 * 远端备份保留策略值对象。通过紧凑构造器统一兜底非法参数，避免编排器在各分支重复判空或校验负数。
 */
public record RetentionPolicy(RetentionMode mode, int maxCount, int maxDays) {

    public RetentionPolicy {
        mode = mode != null ? mode : RetentionMode.NONE;
        maxCount = Math.max(0, maxCount);
        maxDays = Math.max(0, maxDays);
    }

    public enum RetentionMode {
        NONE,
        COUNT,
        DAYS
    }

    public static RetentionPolicy none() {
        return new RetentionPolicy(RetentionMode.NONE, 0, 0);
    }

    public static RetentionPolicy byCount(int maxCount) {
        return new RetentionPolicy(RetentionMode.COUNT, Math.max(1, maxCount), 0);
    }

    public static RetentionPolicy byDays(int maxDays) {
        return new RetentionPolicy(RetentionMode.DAYS, 0, Math.max(1, maxDays));
    }
}
