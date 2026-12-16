package cn.wangwenzhu.autobackup.storage.baidu;

import static org.assertj.core.api.Assertions.assertThat;

import cn.wangwenzhu.autobackup.storage.RemoteBackupFile;
import cn.wangwenzhu.autobackup.storage.StorageException;
import cn.wangwenzhu.autobackup.storage.StorageUploadResult;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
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
            baseUrl,
            baseUrl,
            BaiduNetdiskClient.CHUNK_SIZE_BYTES
        );
    }

    @AfterEach
    void tearDown() throws IOException {
        mockServer.shutdown();
    }

    @Test
    void uploadFileChunked_over4Mb_executesThreeStepFlowAndVerifiesSliceMd5() throws Exception {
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

        // 1. precreate response
        mockServer.enqueue(jsonResponse("{\"errno\":0,\"return_type\":1,\"uploadid\":\"up-999\"}"));
        // 2. superfile2 responses for 3 slices
        mockServer.enqueue(jsonResponse("{\"md5\":\"" + md5Part0 + "\"}"));
        mockServer.enqueue(jsonResponse("{\"md5\":\"" + md5Part1 + "\"}"));
        mockServer.enqueue(jsonResponse("{\"md5\":\"" + md5Part2 + "\"}"));
        // 3. create response
        mockServer.enqueue(jsonResponse(
            "{\"errno\":0,\"path\":\"" + remotePath + "\",\"size\":" + totalSize + "}"));

        StepVerifier.create(client.uploadFileChunked("tok-123", file, remotePath))
            .assertNext((StorageUploadResult res) -> {
                assertThat(res.remotePath()).isEqualTo(remotePath);
                assertThat(res.fileSize()).isEqualTo(totalSize);
            })
            .verifyComplete();

        assertThat(mockServer.getRequestCount()).isEqualTo(5);

        RecordedRequest precreateReq = mockServer.takeRequest();
        assertThat(precreateReq.getPath()).contains("method=precreate");
        String precreateBody = precreateReq.getBody().readUtf8();
        assertThat(precreateBody).contains(md5Part0).contains(md5Part1).contains(md5Part2);

        RecordedRequest sliceReq0 = mockServer.takeRequest();
        assertThat(sliceReq0.getPath()).contains("superfile2").contains("partseq=0")
            .contains("uploadid=up-999");

        RecordedRequest sliceReq1 = mockServer.takeRequest();
        assertThat(sliceReq1.getPath()).contains("superfile2").contains("partseq=1");

        RecordedRequest sliceReq2 = mockServer.takeRequest();
        assertThat(sliceReq2.getPath()).contains("superfile2").contains("partseq=2");

        RecordedRequest createReq = mockServer.takeRequest();
        assertThat(createReq.getPath()).contains("method=create");
        String createBody = createReq.getBody().readUtf8();
        assertThat(createBody).contains("uploadid=up-999")
            .contains(md5Part0).contains(md5Part1).contains(md5Part2);
    }

    @Test
    void uploadFileChunked_md5MismatchThrowsRetryableStorageException() throws Exception {
        Path file = tempDir.resolve("halo-backup-small.zip");
        Files.write(file, "hello-backup-content".getBytes());

        mockServer.enqueue(jsonResponse("{\"errno\":0,\"return_type\":1,\"uploadid\":\"up-1\"}"));
        mockServer.enqueue(jsonResponse("{\"md5\":\"00000000000000000000000000000000\"}"));

        StepVerifier.create(client.uploadFileChunked("tok-123", file, "/apps/demo/a.zip"))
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
