package cn.wangwenzhu.autobackup.scheduled;

import jakarta.annotation.PreDestroy;
import java.time.Instant;
import javax.annotation.Nonnull;
import org.springframework.scheduling.Trigger;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.ScheduledTask;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;
import org.springframework.scheduling.config.Task;
import org.springframework.scheduling.config.TriggerTask;

public abstract class AbstractReschedulingConfigurer implements SchedulingConfigurer {

    private final Object scheduleLock = new Object();

    private ScheduledTaskRegistrar taskRegistrar;

    private ScheduledTask scheduledTask;

    private volatile boolean immediate;

    public AbstractReschedulingConfigurer(boolean immediate) {
        this.immediate = immediate;
    }

    public abstract Task configureTask();

    @Override
    public void configureTasks(@Nonnull ScheduledTaskRegistrar taskRegistrar) {
        synchronized (scheduleLock) {
            this.taskRegistrar = taskRegistrar;
            Task task = configureTask();
            if (task instanceof TriggerTask target) {
                this.scheduledTask = taskRegistrar.scheduleTriggerTask(wrapTask(target));
            }
        }
    }

    public void rescheduleTask(boolean immediate) {
        synchronized (scheduleLock) {
            if (scheduledTask != null && taskRegistrar != null) {
                Task task = scheduledTask.getTask();
                if (task instanceof TriggerTask target) {
                    cancelTaskLocked();
                    this.immediate = immediate;
                    this.scheduledTask = taskRegistrar.scheduleTriggerTask(target);
                }
            }
        }
    }

    @PreDestroy
    public void destroy() {
        cancelTask();
    }

    private TriggerTask wrapTask(TriggerTask task) {
        return new TriggerTask(() -> {
            if (!immediate) {
                immediate = true;
                return;
            }

            task.getRunnable().run();
        }, triggerContext -> {
            Trigger trigger = task.getTrigger();

            Instant nextExecution = trigger.nextExecution(triggerContext);
            if (nextExecution == null) {
                cancelTask();
            }
            return nextExecution;
        });
    }

    private void cancelTask() {
        synchronized (scheduleLock) {
            cancelTaskLocked();
        }
    }

    private void cancelTaskLocked() {
        if (scheduledTask != null) {
            scheduledTask.cancel();
        }
    }
}
