package cn.wangwenzhu.autobackup.storage;

/**
 * Supported remote cloud storage channels.
 */
public enum StorageChannelType {

    BAIDU_NETDISK("百度网盘");

    private final String displayName;

    StorageChannelType(String displayName) {
        this.displayName = displayName;
    }

    public String getDisplayName() {
        return displayName;
    }
}
