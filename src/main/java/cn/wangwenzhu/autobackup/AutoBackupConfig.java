package cn.wangwenzhu.autobackup;

import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
public class AutoBackupConfig {

    private String timeUnit;
    private int interval;
    private int maxBackupCount;
    private int maxUploadLogCount = 200;

    public AutoBackupConfig(String timeUnit, int interval, int maxBackupCount) {
        this.timeUnit = timeUnit;
        this.interval = interval;
        this.maxBackupCount = maxBackupCount;
    }
}
