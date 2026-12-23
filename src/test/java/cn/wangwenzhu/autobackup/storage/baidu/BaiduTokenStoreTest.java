package cn.wangwenzhu.autobackup.storage.baidu;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Secret;

class BaiduTokenStoreTest {

    private ReactiveExtensionClient client;
    private BaiduTokenStore store;

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        store = new BaiduTokenStore(client);
    }

    @Test
    void load_fallsBackToDataBytesWhenStringDataIsNull() {
        Instant expiresAt = Instant.parse("2026-12-30T00:00:00Z");
        Instant updatedAt = Instant.parse("2026-12-23T00:00:00Z");

        Secret secret = new Secret();
        secret.setStringData(null);
        secret.setData(Map.of(
            "accessToken", "at-bytes".getBytes(StandardCharsets.UTF_8),
            "refreshToken", "rt-bytes".getBytes(StandardCharsets.UTF_8),
            "expiresAt", expiresAt.toString().getBytes(StandardCharsets.UTF_8),
            "updatedAt", updatedAt.toString().getBytes(StandardCharsets.UTF_8),
            "scope", "basic,netdisk".getBytes(StandardCharsets.UTF_8)
        ));

        when(client.fetch(eq(Secret.class), eq(BaiduTokenStore.SECRET_NAME)))
            .thenReturn(Mono.just(secret));

        StepVerifier.create(store.load())
            .assertNext(state -> {
                assertThat(state.accessToken()).isEqualTo("at-bytes");
                assertThat(state.refreshToken()).isEqualTo("rt-bytes");
                assertThat(state.expiresAt()).isEqualTo(expiresAt);
                assertThat(state.updatedAt()).isEqualTo(updatedAt);
                assertThat(state.scope()).isEqualTo("basic,netdisk");
            })
            .verifyComplete();
    }

    @Test
    void save_createsSecretWhenAbsentAndUpdatesWhenPresent() {
        BaiduTokenState state = new BaiduTokenState(
            "at-1", "rt-1",
            Instant.parse("2026-12-30T00:00:00Z"),
            Instant.parse("2026-12-23T00:00:00Z"),
            "basic,netdisk");

        when(client.fetch(eq(Secret.class), eq(BaiduTokenStore.SECRET_NAME)))
            .thenReturn(Mono.empty());
        when(client.create(any(Secret.class)))
            .thenAnswer(inv -> Mono.just(inv.getArgument(0)));

        StepVerifier.create(store.save(state))
            .expectNext(state)
            .verifyComplete();
        verify(client).create(any(Secret.class));

        Secret existing = new Secret();
        Metadata meta = new Metadata();
        meta.setName(BaiduTokenStore.SECRET_NAME);
        existing.setMetadata(meta);
        when(client.fetch(eq(Secret.class), eq(BaiduTokenStore.SECRET_NAME)))
            .thenReturn(Mono.just(existing));
        when(client.update(any(Secret.class)))
            .thenAnswer(inv -> Mono.just(inv.getArgument(0)));

        StepVerifier.create(store.save(state))
            .expectNext(state)
            .verifyComplete();
        verify(client).update(existing);
    }

    @Test
    void clear_deletesSecretWhenPresent() {
        Secret existing = new Secret();
        Metadata meta = new Metadata();
        meta.setName(BaiduTokenStore.SECRET_NAME);
        existing.setMetadata(meta);

        when(client.fetch(eq(Secret.class), eq(BaiduTokenStore.SECRET_NAME)))
            .thenReturn(Mono.just(existing));
        when(client.delete(existing)).thenReturn(Mono.just(existing));

        StepVerifier.create(store.clear())
            .verifyComplete();

        verify(client).delete(existing);
    }
}
