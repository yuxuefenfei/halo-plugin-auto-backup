package cn.wangwenzhu.autobackup;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Objects;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import run.halo.app.plugin.PluginConfigUpdatedEvent;

@Slf4j
@Component
public class AutoBackupConfigListener {

    private final AutoBackupTask autoBackupTask;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public AutoBackupConfigListener(AutoBackupTask autoBackupTask) {
        this.autoBackupTask = autoBackupTask;
    }

    @EventListener
    public void onConfigUpdated(PluginConfigUpdatedEvent event) {
        AutoBackupConfig newConfig = parseBaseConfig(event.getNewConfig().get("base"));
        AutoBackupConfig oldConfig = parseBaseConfig(event.getOldConfig().get("base"));

        if (!Objects.equals(newConfig, oldConfig)) {
            log.info("AutoBackup plugin base config updated, rescheduling task");
            autoBackupTask.rescheduleTask(false);
        }
    }

    private AutoBackupConfig parseBaseConfig(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        try {
            return objectMapper.treeToValue(node, AutoBackupConfig.class);
        } catch (Exception e) {
            log.warn("Failed to parse AutoBackupConfig from plugin config event: {}",
                e.getMessage());
            return null;
        }
    }
}
