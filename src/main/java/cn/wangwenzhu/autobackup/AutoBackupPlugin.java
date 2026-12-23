package cn.wangwenzhu.autobackup;

import cn.wangwenzhu.autobackup.log.BackupUploadLog;
import cn.wangwenzhu.autobackup.storage.BackupUploadOrchestrator;
import cn.wangwenzhu.autobackup.storage.UploadLogRecoveryService;
import cn.wangwenzhu.autobackup.storage.UploadProgressHub;
import java.time.Instant;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.stereotype.Component;
import run.halo.app.extension.Scheme;
import run.halo.app.extension.SchemeManager;
import run.halo.app.extension.index.IndexSpecs;
import run.halo.app.plugin.BasePlugin;
import run.halo.app.plugin.PluginContext;

/**
 * 插件入口，负责在启停时注册和注销自定义 Extension（上传日志）及其查询索引，
 * 并在启动就绪后执行一次遗留中断任务的自愈收口。
 */
@Slf4j
@EnableScheduling
@Component
public class AutoBackupPlugin extends BasePlugin {

    private final SchemeManager schemeManager;
    private final UploadLogRecoveryService uploadLogRecoveryService;
    private final BackupUploadOrchestrator uploadOrchestrator;
    private final UploadProgressHub uploadProgressHub;
    private final AutoBackupTask autoBackupTask;

    public AutoBackupPlugin(PluginContext pluginContext, SchemeManager schemeManager,
        UploadLogRecoveryService uploadLogRecoveryService,
        BackupUploadOrchestrator uploadOrchestrator,
        UploadProgressHub uploadProgressHub,
        AutoBackupTask autoBackupTask) {
        super(pluginContext);
        this.schemeManager = schemeManager;
        this.uploadLogRecoveryService = uploadLogRecoveryService;
        this.uploadOrchestrator = uploadOrchestrator;
        this.uploadProgressHub = uploadProgressHub;
        this.autoBackupTask = autoBackupTask;
    }

    @Override
    public void start() {
        schemeManager.register(BackupUploadLog.class, indexSpecs -> {
            indexSpecs.add(IndexSpecs.<BackupUploadLog, String>single("spec.channel", String.class)
                .indexFunc(item -> item.getSpec() != null && item.getSpec().getChannel() != null
                    ? item.getSpec().getChannel().name() : null));
            indexSpecs.add(IndexSpecs.<BackupUploadLog, String>single("spec.status", String.class)
                .indexFunc(item -> item.getSpec() != null && item.getSpec().getStatus() != null
                    ? item.getSpec().getStatus().name() : null));
            indexSpecs.add(IndexSpecs.<BackupUploadLog, String>single("spec.backupName", String.class)
                .indexFunc(item -> item.getSpec() != null
                    ? item.getSpec().getBackupName() : null));
            indexSpecs.add(IndexSpecs.<BackupUploadLog, Instant>single("spec.startedAt", Instant.class)
                .indexFunc(item -> item.getSpec() != null
                    ? item.getSpec().getStartedAt() : null));
        });
        log.info("AutoBackupPlugin started and BackupUploadLog scheme registered.");
        uploadLogRecoveryService.recoverInterruptedLogsAsync();
    }

    @Override
    public void stop() {
        autoBackupTask.destroy();
        uploadOrchestrator.shutdown();
        uploadProgressHub.shutdown();
        schemeManager.fetch(Scheme.buildFromType(BackupUploadLog.class).groupVersionKind())
            .ifPresent(schemeManager::unregister);
        log.info("AutoBackupPlugin stopped and BackupUploadLog scheme unregistered.");
    }
}
