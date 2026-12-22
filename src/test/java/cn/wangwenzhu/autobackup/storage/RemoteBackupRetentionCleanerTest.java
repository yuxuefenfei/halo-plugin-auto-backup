package cn.wangwenzhu.autobackup.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

class RemoteBackupRetentionCleanerTest {

    @Test
    void cleanup_returnsZeroWhenRetentionPolicyLoadFails() {
        BackupStorageProvider provider = mock(BackupStorageProvider.class);
        when(provider.channelType()).thenReturn(StorageChannelType.BAIDU_NETDISK);
        when(provider.getRetentionPolicy())
            .thenReturn(Mono.error(new IllegalStateException("secret read failed")));

        RemoteBackupRetentionCleaner cleaner = new RemoteBackupRetentionCleaner();
        Integer cleaned = cleaner.cleanup(provider, "halo-backup-2026.zip").block();

        assertThat(cleaned).isZero();
    }
}
