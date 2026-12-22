package cn.wangwenzhu.autobackup.storage;

import static org.assertj.core.api.Assertions.assertThat;

import cn.wangwenzhu.autobackup.log.UploadStatus;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import reactor.test.StepVerifier;

class UploadProgressHubTest {

    @Test
    void publishLifecycle_emitsDomainEventsAndClearsSnapshotOnComplete() {
        UploadProgressHub hub = new UploadProgressHub();
        String logName = "upload-log-demo";

        StepVerifier.create(hub.subscribe().take(3))
            .then(() -> {
                hub.publishCreated(logName, UploadStatus.UPLOADING);
                hub.publishProgress(logName, UploadProgress.uploadingSlice(
                    2, 5, 8L * 1024 * 1024, 20L * 1024 * 1024, "已传 2/5 片"));
                assertThat(hub.getProgress(logName)).isNotNull();
                assertThat(hub.getProgress(logName).completedParts()).isEqualTo(2);
                hub.publishCompleted(logName, UploadStatus.SUCCESS);
            })
            .assertNext(event -> {
                assertThat(event.type()).isEqualTo(UploadProgressHub.EVENT_CREATED);
                assertThat(event.logName()).isEqualTo(logName);
                assertThat(event.status()).isEqualTo(UploadStatus.UPLOADING);
            })
            .assertNext(event -> {
                assertThat(event.type()).isEqualTo(UploadProgressHub.EVENT_PROGRESS);
                assertThat(event.progress()).isNotNull();
                assertThat(event.progress().completedParts()).isEqualTo(2);
                assertThat(event.progress().totalParts()).isEqualTo(5);
            })
            .assertNext(event -> {
                assertThat(event.type()).isEqualTo(UploadProgressHub.EVENT_COMPLETED);
                assertThat(event.status()).isEqualTo(UploadStatus.SUCCESS);
            })
            .expectComplete()
            .verify(Duration.ofSeconds(3));

        assertThat(hub.getProgress(logName)).isNull();
    }

    @Test
    void shutdown_completesSubscribersAndClearsProgressSnapshots() {
        UploadProgressHub hub = new UploadProgressHub();
        hub.publishProgress("upload-log-1", UploadProgress.hashing(1024L));

        StepVerifier.create(hub.subscribe())
            .then(hub::shutdown)
            .expectComplete()
            .verify(Duration.ofSeconds(3));

        assertThat(hub.getProgress("upload-log-1")).isNull();
    }
}
