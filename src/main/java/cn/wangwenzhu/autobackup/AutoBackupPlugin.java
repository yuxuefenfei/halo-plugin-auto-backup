package cn.wangwenzhu.autobackup;

import cn.wangwenzhu.autobackup.log.BackupUploadLog;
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
 * Plugin main class managing lifecycle and custom Extension schema registration.
 */
@Slf4j
@EnableScheduling
@Component
public class AutoBackupPlugin extends BasePlugin {

    private final SchemeManager schemeManager;

    public AutoBackupPlugin(PluginContext pluginContext, SchemeManager schemeManager) {
        super(pluginContext);
        this.schemeManager = schemeManager;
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
    }

    @Override
    public void stop() {
        schemeManager.fetch(Scheme.buildFromType(BackupUploadLog.class).groupVersionKind())
            .ifPresent(schemeManager::unregister);
        log.info("AutoBackupPlugin stopped and BackupUploadLog scheme unregistered.");
    }
}
