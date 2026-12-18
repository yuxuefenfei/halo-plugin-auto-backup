package cn.wangwenzhu.autobackup.storage;

import static org.assertj.core.api.Assertions.assertThat;

import cn.wangwenzhu.autobackup.log.UploadStatus;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import reactor.test.StepVerifier;

class UploadProgressHubTest {

    @Test
    void publishLifecycle_emitsSseEventsAndClearsSnapshotOnComplete() {
        UploadProgressHub hub = new UploadProgressHub();
        String logName = "upload-log-demo";

        StepVerifier.create(hub.subscribe().take(4))
            .assertNext(sse -> assertThat(sse.comment()).isEqualTo("connected"))
            .then(() -> {
                hub.publishCreated(logName, UploadStatus.UPLOADING);
                hub.publishProgress(logName, UploadProgress.uploadingSlice(
                    2, 5, 8L * 1024 * 1024, 20L * 1024 * 1024, "已传 2/5 片"));
                assertThat(hub.getProgress(logName)).isNotNull();
                assertThat(hub.getProgress(logName).completedParts()).isEqualTo(2);
                hub.publishCompleted(logName, UploadStatus.SUCCESS);
            })
            .assertNext(sse -> {
                assertThat(sse.event()).isEqualTo("upload-event");
                assertThat(sse.data()).isNotNull();
                assertThat(sse.data().type()).isEqualTo(UploadProgressHub.EVENT_CREATED);
                assertThat(sse.data().logName()).isEqualTo(logName);
            })
            .assertNext(sse -> {
                assertThat(sse.data()).isNotNull();
                assertThat(sse.data().type()).isEqualTo(UploadProgressHub.EVENT_PROGRESS);
                assertThat(sse.data().progress().completedParts()).isEqualTo(2);
                assertThat(sse.data().progress().totalParts()).isEqualTo(5);
            })
            .assertNext(sse -> {
                assertThat(sse.data()).isNotNull();
                assertThat(sse.data().type()).isEqualTo(UploadProgressHub.EVENT_COMPLETED);
                assertThat(sse.data().status()).isEqualTo(UploadStatus.SUCCESS);
            })
            .expectComplete()
            .verify(Duration.ofSeconds(3));

        assertThat(hub.getProgress(logName)).isNull();
    }
}
