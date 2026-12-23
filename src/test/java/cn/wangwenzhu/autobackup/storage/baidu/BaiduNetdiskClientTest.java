package cn.wangwenzhu.autobackup.storage.baidu;

import static org.assertj.core.api.Assertions.assertThat;

import cn.wangwenzhu.autobackup.AutoBackupConfiguration;
import cn.wangwenzhu.autobackup.storage.RemoteBackupFile;
import cn.wangwenzhu.autobackup.storage.StorageException;
import cn.wangwenzhu.autobackup.storage.StorageUploadResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.test.StepVerifier;

class BaiduNetdiskClientTest {

    private MockWebServer mockServer;
    private BaiduNetdiskClient client;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() throws IOException {
        mockServer = new MockWebServer();
        mockServer.start();
        String baseUrl = mockServer.url("").toString();
        client = new BaiduNetdiskClient(
            WebClient.builder().build(),
            new AutoBackupConfiguration().autoBackupObjectMapper(),
            baseUrl,
            baseUrl,
            BaiduNetdiskClient.CHUNK_SIZE_BYTES,
            2,
            Duration.ofMillis(10)
        );
    }

    @AfterEach
    void tearDown() throws IOException {
        mockServer.shutdown();
    }

    @Test
    void uploadFileChunked_over4Mb_executesLocateUploadAndVerifiesSliceMd5() throws Exception {
        // Create a 9MB + 123B file -> 3 slices: 4MB, 4MB, 1MB + 123B
        int slice1Len = 4 * 1024 * 1024;
        int slice2Len = 4 * 1024 * 1024;
        int slice3Len = 1024 * 1024 + 123;
        byte[] part0 = filledBytes(slice1Len, (byte) 0x11);
        byte[] part1 = filledBytes(slice2Len, (byte) 0x22);
        byte[] part2 = filledBytes(slice3Len, (byte) 0x33);

        Path file = tempDir.resolve("halo-backup-2026-12-16.zip");
        try (var out = Files.newOutputStream(file)) {
            out.write(part0);
            out.write(part1);
            out.write(part2);
        }

        String md5Part0 = md5Hex(part0);
        String md5Part1 = md5Hex(part1);
        String md5Part2 = md5Hex(part2);
        long totalSize = (long) slice1Len + slice2Len + slice3Len;
        String remotePath = "/apps/halo-auto-backup/halo-backups/halo-backup-2026-12-16.zip";

        // 1. precreate response (include '+' and '=' in uploadid to verify query encoding)
        mockServer.enqueue(jsonResponse("{\"errno\":0,\"return_type\":1,\"uploadid\":\"P1-abc+def==\"}"));
        // 2. locateupload response (empty servers -> falls back cleanly to mockServer baseUrl)
        mockServer.enqueue(jsonResponse("{\"error_code\":0,\"servers\":[]}"));
        // 3. superfile2 responses for 3 slices
        mockServer.enqueue(jsonResponse("{\"md5\":\"" + md5Part0 + "\"}"));
        mockServer.enqueue(jsonResponse("{\"md5\":\"" + md5Part1 + "\"}"));
        mockServer.enqueue(jsonResponse("{\"md5\":\"" + md5Part2 + "\"}"));
        // 4. create response
        mockServer.enqueue(jsonResponse(
            "{\"errno\":0,\"path\":\"" + remotePath + "\",\"size\":" + totalSize + "}"));

        StepVerifier.create(client.uploadFileChunked("tok-123", file, remotePath, null))
            .assertNext((StorageUploadResult res) -> {
                assertThat(res.remotePath()).isEqualTo(remotePath);
                assertThat(res.fileSize()).isEqualTo(totalSize);
            })
            .verifyComplete();

        assertThat(mockServer.getRequestCount()).isEqualTo(6);

        RecordedRequest precreateReq = mockServer.takeRequest();
        assertThat(precreateReq.getPath()).contains("method=precreate");
        String precreateBody = precreateReq.getBody().readUtf8();
        assertThat(precreateBody).contains(md5Part0).contains(md5Part1).contains(md5Part2);

        RecordedRequest locateReq = mockServer.takeRequest();
        assertThat(locateReq.getPath())
            .contains("method=locateupload")
            .contains("upload_version=2.0")
            .contains("uploadid=P1-abc%2Bdef%3D%3D");

        RecordedRequest sliceReq0 = mockServer.takeRequest();
        assertThat(sliceReq0.getPath())
            .contains("superfile2")
            .contains("partseq=0")
            .contains("uploadid=P1-abc%2Bdef%3D%3D")
            .contains("path=%2Fapps%2Fhalo-auto-backup%2Fhalo-backups%2Fhalo-backup-2026-12-16.zip");
        // Verify fixed-length multipart payload (Baidu PCS rejects Transfer-Encoding: chunked with HTTP 403 / 31211)
        assertThat(sliceReq0.getHeader("Transfer-Encoding")).isNull();
        assertThat(sliceReq0.getHeader("Content-Length")).isNotNull();
        assertThat(Long.parseLong(sliceReq0.getHeader("Content-Length"))).isGreaterThan(slice1Len);
        assertThat(sliceReq0.getHeader("Content-Type")).startsWith("multipart/form-data;").contains("boundary=");

        RecordedRequest sliceReq1 = mockServer.takeRequest();
        assertThat(sliceReq1.getPath()).contains("superfile2").contains("partseq=1");
        assertThat(sliceReq1.getHeader("Transfer-Encoding")).isNull();

        RecordedRequest sliceReq2 = mockServer.takeRequest();
        assertThat(sliceReq2.getPath()).contains("superfile2").contains("partseq=2");
        assertThat(sliceReq2.getHeader("Transfer-Encoding")).isNull();

        RecordedRequest createReq = mockServer.takeRequest();
        assertThat(createReq.getPath()).contains("method=create");
        String createBody = createReq.getBody().readUtf8();
        assertThat(createBody).contains("uploadid=P1-abc%2Bdef%3D%3D")
            .contains(md5Part0).contains(md5Part1).contains(md5Part2);
    }

    @Test
    void uploadFileChunked_transientHttp500OnSliceRetriesOnlyFailedSlice() throws Exception {
        // Use small chunk size (10 bytes) -> 25 bytes = 3 slices (10, 10, 5)
        String baseUrl = mockServer.url("").toString();
        BaiduNetdiskClient smallChunkClient = new BaiduNetdiskClient(
            WebClient.builder().build(), new AutoBackupConfiguration().autoBackupObjectMapper(), baseUrl, baseUrl, 10, 2, Duration.ofMillis(10));

        byte[] content = "0123456789abcdefghij12345".getBytes();
        Path file = tempDir.resolve("halo-backup-retry-slice.zip");
        Files.write(file, content);

        String md5Part0 = md5Hex("0123456789".getBytes());
        String md5Part1 = md5Hex("abcdefghij".getBytes());
        String md5Part2 = md5Hex("12345".getBytes());
        String remotePath = "/apps/demo/halo-backup-retry-slice.zip";

        // 1. precreate
        mockServer.enqueue(jsonResponse("{\"errno\":0,\"return_type\":1,\"uploadid\":\"up-slice\"}"));
        // 2. locateupload fails -> should gracefully fall back to baseUrl
        mockServer.enqueue(new MockResponse().setResponseCode(500));
        // 3. part0 succeeds
        mockServer.enqueue(jsonResponse("{\"md5\":\"" + md5Part0 + "\"}"));
        // 4. part1 fails once with empty HTTP 500, then succeeds on slice retry
        mockServer.enqueue(new MockResponse().setResponseCode(500));
        mockServer.enqueue(jsonResponse("{\"md5\":\"" + md5Part1 + "\"}"));
        // 5. part2 succeeds
        mockServer.enqueue(jsonResponse("{\"md5\":\"" + md5Part2 + "\"}"));
        // 6. create succeeds
        mockServer.enqueue(jsonResponse(
            "{\"errno\":0,\"path\":\"" + remotePath + "\",\"size\":" + content.length + "}"));

        StepVerifier.create(smallChunkClient.uploadFileChunked("tok-123", file, remotePath, null))
            .assertNext(res -> {
                assertThat(res.remotePath()).isEqualTo(remotePath);
                assertThat(res.fileSize()).isEqualTo(content.length);
            })
            .verifyComplete();

        assertThat(mockServer.getRequestCount()).isEqualTo(7);
        assertThat(mockServer.takeRequest().getPath()).contains("method=precreate");
        assertThat(mockServer.takeRequest().getPath()).contains("method=locateupload");
        assertThat(mockServer.takeRequest().getPath()).contains("partseq=0");
        assertThat(mockServer.takeRequest().getPath()).contains("partseq=1");
        assertThat(mockServer.takeRequest().getPath()).contains("partseq=1");
        assertThat(mockServer.takeRequest().getPath()).contains("partseq=2");
        assertThat(mockServer.takeRequest().getPath()).contains("method=create");
    }

    @Test
    void uploadFileChunked_remembersHealthyFallbackHostForSubsequentSlices() throws Exception {
        MockWebServer badServer = new MockWebServer();
        badServer.start();
        try {
            String goodBaseUrl = mockServer.url("").toString();
            String badBaseUrl = badServer.url("").toString().replaceAll("/+$", "");
            BaiduNetdiskClient smallChunkClient = new BaiduNetdiskClient(
                WebClient.builder().build(),
                new AutoBackupConfiguration().autoBackupObjectMapper(),
                goodBaseUrl,
                goodBaseUrl,
                10,
                2,
                Duration.ofMillis(10));

            byte[] content = "0123456789abcde".getBytes();
            Path file = tempDir.resolve("halo-backup-sticky-host.zip");
            Files.write(file, content);

            String md5Part0 = md5Hex("0123456789".getBytes());
            String md5Part1 = md5Hex("abcde".getBytes());
            String remotePath = "/apps/demo/halo-backup-sticky-host.zip";

            // Bad primary host returns HTTP 500
            badServer.enqueue(new MockResponse().setResponseCode(500));

            // 1. precreate on goodBaseUrl
            mockServer.enqueue(jsonResponse("{\"errno\":0,\"return_type\":1,\"uploadid\":\"up-sticky\"}"));
            // 2. locateupload returns badBaseUrl first, fallback goodBaseUrl second
            mockServer.enqueue(jsonResponse("{\"error_code\":0,\"host\":\"" + badBaseUrl + "\"}"));
            // 3. part0 failover to goodBaseUrl
            mockServer.enqueue(jsonResponse("{\"md5\":\"" + md5Part0 + "\"}"));
            // 4. part1 should go directly to goodBaseUrl without hitting badServer again
            mockServer.enqueue(jsonResponse("{\"md5\":\"" + md5Part1 + "\"}"));
            // 5. create succeeds
            mockServer.enqueue(jsonResponse(
                "{\"errno\":0,\"path\":\"" + remotePath + "\",\"size\":" + content.length + "}"));

            StepVerifier.create(smallChunkClient.uploadFileChunked("tok-123", file, remotePath, null))
                .assertNext(res -> {
                    assertThat(res.remotePath()).isEqualTo(remotePath);
                    assertThat(res.fileSize()).isEqualTo(content.length);
                })
                .verifyComplete();

            assertThat(badServer.getRequestCount()).isEqualTo(1);
            assertThat(mockServer.getRequestCount()).isEqualTo(5);
        } finally {
            badServer.shutdown();
        }
    }

    @Test
    void extractUploadHosts_prefersHttpsServersAndAppendsFallback() throws Exception {
        String sampleLocateJson = """
            {
              "bak_servers": [{"server": "https://c.pcs.baidu.com"}],
              "host": "c.pcs.baidu.com",
              "servers": [
                {"server": "https://c10.pcs.baidu.com"},
                {"server": "https://c9.pcs.baidu.com"},
                {"server": "http://c10.pcs.baidu.com"}
              ]
            }
            """;
        var node = new ObjectMapper().readTree(sampleLocateJson);
        List<String> hosts = client.extractUploadHosts(node);
        assertThat(hosts).startsWith(
            "https://c10.pcs.baidu.com",
            "https://c9.pcs.baidu.com",
            "https://c.pcs.baidu.com"
        );
        assertThat(hosts).noneMatch(h -> h.startsWith("http://c10."));
    }

    @Test
    void uploadFileChunked_http403WithBaiduErrorJsonPreservesErrorCodeAndMessage() throws Exception {
        Path file = tempDir.resolve("halo-backup-403.zip");
        Files.write(file, "hello-backup-content".getBytes());

        mockServer.enqueue(jsonResponse("{\"errno\":0,\"return_type\":1,\"uploadid\":\"up-403\"}"));
        mockServer.enqueue(jsonResponse("{\"error_code\":0,\"servers\":[]}"));
        mockServer.enqueue(new MockResponse()
            .setResponseCode(403)
            .addHeader("Content-Type", "text/json")
            .setBody("{\"error_code\":31211,\"error_msg\":\"superfile2 upload request, transfer-encoding can't be chunked!\"}"));

        StepVerifier.create(client.uploadFileChunked("tok-123", file, "/apps/demo/a.zip", null))
            .expectErrorSatisfies(err -> {
                assertThat(err).isInstanceOf(StorageException.class);
                StorageException se = (StorageException) err;
                assertThat(se.getErrorCode()).isEqualTo("BAIDU_31211");
                assertThat(se.getMessage()).contains("31211").contains("transfer-encoding");
            })
            .verify();
    }

    @Test
    void uploadFileChunked_http401WithTokenExpiredJsonMapsToTokenExpired() throws Exception {
        Path file = tempDir.resolve("halo-backup-401.zip");
        Files.write(file, "hello-backup-content".getBytes());

        mockServer.enqueue(jsonResponse("{\"errno\":0,\"return_type\":1,\"uploadid\":\"up-401\"}"));
        mockServer.enqueue(jsonResponse("{\"error_code\":0,\"servers\":[]}"));
        mockServer.enqueue(new MockResponse()
            .setResponseCode(401)
            .addHeader("Content-Type", "application/json")
            .setBody("{\"error_code\":111,\"error_msg\":\"Access token expired\"}"));

        StepVerifier.create(client.uploadFileChunked("tok-123", file, "/apps/demo/a.zip", null))
            .expectErrorSatisfies(err -> {
                assertThat(err).isInstanceOf(StorageException.class);
                StorageException se = (StorageException) err;
                assertThat(se.isTokenExpired()).isTrue();
                assertThat(se.getErrorCode()).isEqualTo("BAIDU_111");
            })
            .verify();
    }

    @Test
    void uploadFileChunked_md5MismatchThrowsRetryableStorageException() throws Exception {
        Path file = tempDir.resolve("halo-backup-small.zip");
        Files.write(file, "hello-backup-content".getBytes());

        mockServer.enqueue(jsonResponse("{\"errno\":0,\"return_type\":1,\"uploadid\":\"up-1\"}"));
        mockServer.enqueue(jsonResponse("{\"error_code\":0,\"servers\":[]}"));
        // 1 initial attempt + 2 slice retries = 3 responses
        mockServer.enqueue(jsonResponse("{\"md5\":\"00000000000000000000000000000000\"}"));
        mockServer.enqueue(jsonResponse("{\"md5\":\"00000000000000000000000000000000\"}"));
        mockServer.enqueue(jsonResponse("{\"md5\":\"00000000000000000000000000000000\"}"));

        StepVerifier.create(client.uploadFileChunked("tok-123", file, "/apps/demo/a.zip", null))
            .expectErrorSatisfies(err -> {
                assertThat(err).isInstanceOf(StorageException.class);
                StorageException se = (StorageException) err;
                assertThat(se.getErrorCode()).isEqualTo("BAIDU_SLICE_MD5_MISMATCH");
                assertThat(se.isRetryable()).isTrue();
            })
            .verify();
    }

    @Test
    void listFiles_directoryNotFoundErrnoMinus9ReturnsEmptyList() {
        mockServer.enqueue(jsonResponse("{\"errno\":-9,\"errmsg\":\"file does not exist\"}"));

        StepVerifier.create(client.listFiles("tok-123", "/apps/demo/halo-backups"))
            .assertNext((List<RemoteBackupFile> list) -> assertThat(list).isEmpty())
            .verifyComplete();
    }

    @Test
    void tokenExpiredErrno111MapsToTokenExpiredStorageException() {
        mockServer.enqueue(jsonResponse("{\"errno\":111,\"errmsg\":\"Access token expired\"}"));

        StepVerifier.create(client.getUserInfo("expired-token"))
            .expectErrorSatisfies(err -> {
                assertThat(err).isInstanceOf(StorageException.class);
                StorageException se = (StorageException) err;
                assertThat(se.isTokenExpired()).isTrue();
                assertThat(se.getErrorCode()).isEqualTo("BAIDU_111");
            })
            .verify();
    }

    @Test
    void deleteFile_throwsWhenInfoArrayContainsNonZeroErrno() {
        mockServer.enqueue(jsonResponse(
            "{\"errno\":0,\"info\":[{\"errno\":31034,\"path\":\"/apps/demo/old.zip\"}]}"));

        StepVerifier.create(client.deleteFile("tok-123", "/apps/demo/old.zip"))
            .expectErrorSatisfies(err -> {
                assertThat(err).isInstanceOf(StorageException.class);
                StorageException se = (StorageException) err;
                assertThat(se.getErrorCode()).isEqualTo("BAIDU_31034");
                assertThat(se.isRetryable()).isTrue();
            })
            .verify();
    }

    private static MockResponse jsonResponse(String json) {
        return new MockResponse()
            .addHeader("Content-Type", "application/json")
            .setBody(json);
    }

    private static byte[] filledBytes(int len, byte value) {
        byte[] arr = new byte[len];
        java.util.Arrays.fill(arr, value);
        return arr;
    }

    private static String md5Hex(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("MD5");
        return HexFormat.of().formatHex(md.digest(data));
    }
}
