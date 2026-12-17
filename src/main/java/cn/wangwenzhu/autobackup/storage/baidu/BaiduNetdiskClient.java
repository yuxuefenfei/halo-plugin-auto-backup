package cn.wangwenzhu.autobackup.storage.baidu;

import cn.wangwenzhu.autobackup.storage.RemoteBackupFile;
import cn.wangwenzhu.autobackup.storage.SecretMasker;
import cn.wangwenzhu.autobackup.storage.StorageException;
import cn.wangwenzhu.autobackup.storage.StorageUploadResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.util.UriComponentsBuilder;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Pure Java reactive REST client for Baidu Netdisk Open Platform (xpan / pcs).
 * Implements streaming 4MB chunked upload (precreate -> superfile2 -> create)
 * without loading the full archive into JVM heap memory.
 */
@Slf4j
@Component
public class BaiduNetdiskClient {

    public static final String DEFAULT_PAN_BASE_URL = "https://pan.baidu.com";
    public static final String DEFAULT_PCS_BASE_URL = "https://d.pcs.baidu.com";
    public static final int CHUNK_SIZE_BYTES = 4 * 1024 * 1024; // 4 MiB

    private static final Set<Integer> TOKEN_EXPIRED_CODES = Set.of(-6, 110, 111, 31023, 42000);
    private static final Set<Integer> RETRYABLE_CODES =
        Set.of(-1, 31034, 31061, 31360, 500, 502, 503, 504);

    private final WebClient webClient;
    private final ObjectMapper objectMapper;
    private final String panBaseUrl;
    private final String pcsBaseUrl;
    private final int chunkSizeBytes;

    @Autowired
    public BaiduNetdiskClient() {
        this(createDefaultWebClient(), DEFAULT_PAN_BASE_URL, DEFAULT_PCS_BASE_URL,
            CHUNK_SIZE_BYTES);
    }

    public BaiduNetdiskClient(WebClient webClient, String panBaseUrl, String pcsBaseUrl,
        int chunkSizeBytes) {
        this.webClient = webClient;
        this.objectMapper = new ObjectMapper();
        this.panBaseUrl = panBaseUrl.replaceAll("/+$", "");
        this.pcsBaseUrl = pcsBaseUrl.replaceAll("/+$", "");
        this.chunkSizeBytes = chunkSizeBytes > 0 ? chunkSizeBytes : CHUNK_SIZE_BYTES;
    }

    private static WebClient createDefaultWebClient() {
        ExchangeStrategies strategies = ExchangeStrategies.builder()
            .codecs(cfg -> cfg.defaultCodecs().maxInMemorySize(2 * 1024 * 1024))
            .build();
        return WebClient.builder()
            .defaultHeader("User-Agent", "pan.baidu.com")
            .exchangeStrategies(strategies)
            .build();
    }

    public record UserInfo(String baiduName, String netdiskName, int vipType) {
    }

    private record PrecreateResult(String uploadId, int returnType, String rapidPath) {
    }

    /**
     * Queries Baidu Netdisk user profile to verify access_token validity.
     */
    public Mono<UserInfo> getUserInfo(String accessToken) {
        URI uri = UriComponentsBuilder.fromUriString(panBaseUrl + "/rest/2.0/xpan/nas")
            .queryParam("method", "uinfo")
            .queryParam("access_token", accessToken)
            .build()
            .encode()
            .toUri();

        return webClient.get()
            .uri(uri)
            .retrieve()
            .bodyToMono(String.class)
            .map(body -> parseJson(body, "uinfo"))
            .map(node -> {
                checkBaiduErrno(node, "uinfo");
                return new UserInfo(
                    node.path("baidu_name").asText(""),
                    node.path("netdisk_name").asText(""),
                    node.path("vip_type").asInt(0)
                );
            });
    }

    /**
     * Executes Baidu Netdisk 3-step streaming chunked upload:
     * 1) Stream file in 4MB slices on boundedElastic to compute block MD5 list
     * 2) precreate
     * 3) superfile2 (sequential 4MB slice upload + returned MD5 verification)
     * 4) create (merge slices)
     */
    public Mono<StorageUploadResult> uploadFileChunked(String accessToken, Path localFile,
        String remotePath) {
        return Mono.fromCallable(() -> computeFileMetadataAndBlockMd5s(localFile))
            .subscribeOn(Schedulers.boundedElastic())
            .flatMap(plan -> precreate(accessToken, remotePath, plan.fileSize(), plan.blockMd5s())
                .flatMap(pre -> {
                    if (pre.returnType() == 2) {
                        String finalPath = pre.rapidPath() != null && !pre.rapidPath().isBlank()
                            ? pre.rapidPath() : remotePath;
                        log.info("Baidu Netdisk rapid upload matched for {}", finalPath);
                        return Mono.just(new StorageUploadResult(finalPath, plan.fileSize()));
                    }
                    return uploadAllSlices(accessToken, localFile, remotePath, pre.uploadId(),
                        plan.fileSize(), plan.blockMd5s())
                        .then(createFile(accessToken, remotePath, plan.fileSize(),
                            pre.uploadId(), plan.blockMd5s()));
                }));
    }

    /**
     * Lists files under a Baidu Netdisk directory.
     * Treats errno -9 (directory does not exist yet) as an empty list.
     */
    public Mono<List<RemoteBackupFile>> listFiles(String accessToken, String remoteDir) {
        URI uri = UriComponentsBuilder.fromUriString(panBaseUrl + "/rest/2.0/xpan/file")
            .queryParam("method", "list")
            .queryParam("access_token", accessToken)
            .queryParam("dir", remoteDir)
            .queryParam("order", "time")
            .queryParam("desc", 1)
            .queryParam("limit", 1000)
            .build()
            .encode()
            .toUri();

        return webClient.get()
            .uri(uri)
            .retrieve()
            .bodyToMono(String.class)
            .map(body -> parseJson(body, "list"))
            .map(node -> {
                int errno = node.path("errno").asInt(0);
                if (errno == -9) {
                    return List.<RemoteBackupFile>of();
                }
                checkBaiduErrno(node, "list");
                List<RemoteBackupFile> results = new ArrayList<>();
                JsonNode listNode = node.path("list");
                if (listNode.isArray()) {
                    for (JsonNode item : listNode) {
                        if (item.path("isdir").asInt(0) == 1) {
                            continue;
                        }
                        String name = item.path("server_filename").asText("");
                        String path = item.path("path").asText("");
                        long size = item.path("size").asLong(0L);
                        long mtimeSec = item.path("server_mtime").asLong(
                            item.path("local_mtime").asLong(0L));
                        Instant modifiedAt = mtimeSec > 0
                            ? Instant.ofEpochSecond(mtimeSec) : Instant.EPOCH;
                        results.add(new RemoteBackupFile(name, path, size, modifiedAt));
                    }
                }
                return results;
            });
    }

    /**
     * Deletes a remote file via Baidu Netdisk filemanager API.
     */
    public Mono<Void> deleteFile(String accessToken, String remotePath) {
        URI uri = UriComponentsBuilder.fromUriString(panBaseUrl + "/rest/2.0/xpan/file")
            .queryParam("method", "filemanager")
            .queryParam("access_token", accessToken)
            .queryParam("opera", "delete")
            .build()
            .encode()
            .toUri();

        String filelistJson = toJsonArray(List.of(remotePath));
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("async", "0");
        form.add("filelist", filelistJson);

        return webClient.post()
            .uri(uri)
            .contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .body(BodyInserters.fromFormData(form))
            .retrieve()
            .bodyToMono(String.class)
            .map(body -> parseJson(body, "filemanager:delete"))
            .doOnNext(node -> checkBaiduErrno(node, "filemanager:delete"))
            .then();
    }

    private record UploadPlan(long fileSize, List<String> blockMd5s) {
    }

    UploadPlan computeFileMetadataAndBlockMd5s(Path localFile) throws IOException {
        long fileSize = Files.size(localFile);
        if (fileSize <= 0) {
            throw StorageException.nonRetryable("EMPTY_BACKUP_FILE",
                "备份文件为空，无法上传: " + localFile.getFileName());
        }
        List<String> md5List = new ArrayList<>();
        byte[] buffer = new byte[Math.min(chunkSizeBytes, 64 * 1024)];
        try (InputStream in = Files.newInputStream(localFile, StandardOpenOption.READ)) {
            long remainingFile = fileSize;
            while (remainingFile > 0) {
                long sliceTarget = Math.min(chunkSizeBytes, remainingFile);
                MessageDigest md5 = newMd5Digest();
                long sliceRead = 0;
                while (sliceRead < sliceTarget) {
                    int toRead = (int) Math.min(buffer.length, sliceTarget - sliceRead);
                    int n = in.read(buffer, 0, toRead);
                    if (n < 0) {
                        break;
                    }
                    md5.update(buffer, 0, n);
                    sliceRead += n;
                }
                md5List.add(HexFormat.of().formatHex(md5.digest()));
                remainingFile -= sliceRead;
                if (sliceRead == 0) {
                    break;
                }
            }
        }
        return new UploadPlan(fileSize, md5List);
    }

    private Mono<PrecreateResult> precreate(String accessToken, String remotePath, long fileSize,
        List<String> blockMd5s) {
        URI uri = UriComponentsBuilder.fromUriString(panBaseUrl + "/rest/2.0/xpan/file")
            .queryParam("method", "precreate")
            .queryParam("access_token", accessToken)
            .build()
            .encode()
            .toUri();

        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("path", remotePath);
        form.add("size", String.valueOf(fileSize));
        form.add("isdir", "0");
        form.add("autoinit", "1");
        form.add("rtype", "3");
        form.add("block_list", toJsonArray(blockMd5s));

        return webClient.post()
            .uri(uri)
            .contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .body(BodyInserters.fromFormData(form))
            .retrieve()
            .bodyToMono(String.class)
            .map(body -> parseJson(body, "precreate"))
            .map(node -> {
                checkBaiduErrno(node, "precreate");
                int returnType = node.path("return_type").asInt(1);
                String uploadId = node.path("uploadid").asText("");
                String rapidPath = node.path("path").asText(remotePath);
                if (returnType != 2 && uploadId.isBlank()) {
                    throw StorageException.nonRetryable("BAIDU_PRECREATE_NO_UPLOAD_ID",
                        "百度网盘 precreate 未返回有效的 uploadid");
                }
                return new PrecreateResult(uploadId, returnType, rapidPath);
            });
    }

    private Mono<Void> uploadAllSlices(String accessToken, Path localFile, String remotePath,
        String uploadId, long fileSize, List<String> blockMd5s) {
        String filename = localFile.getFileName().toString();
        return Flux.range(0, blockMd5s.size())
            .concatMap(partSeq -> uploadSingleSlice(
                accessToken, localFile, filename, remotePath, uploadId,
                partSeq, fileSize, blockMd5s.get(partSeq)))
            .then();
    }

    private Mono<Void> uploadSingleSlice(String accessToken, Path localFile, String filename,
        String remotePath, String uploadId, int partSeq, long fileSize, String expectedMd5) {

        return Mono.fromCallable(() -> readSliceBytes(localFile, partSeq, fileSize))
            .subscribeOn(Schedulers.boundedElastic())
            .flatMap(sliceBytes -> {
                URI uri = UriComponentsBuilder.fromUriString(pcsBaseUrl + "/rest/2.0/pcs/superfile2")
                    .queryParam("method", "upload")
                    .queryParam("access_token", accessToken)
                    .queryParam("type", "tmpfile")
                    .queryParam("path", remotePath)
                    .queryParam("uploadid", uploadId)
                    .queryParam("partseq", partSeq)
                    .build()
                    .encode()
                    .toUri();

                MultipartBodyBuilder builder = new MultipartBodyBuilder();
                builder.part("file", new ByteArrayResource(sliceBytes) {
                    @Override
                    public String getFilename() {
                        return filename + ".part" + partSeq;
                    }
                }).contentType(MediaType.APPLICATION_OCTET_STREAM);

                return webClient.post()
                    .uri(uri)
                    .contentType(MediaType.MULTIPART_FORM_DATA)
                    .body(BodyInserters.fromMultipartData(builder.build()))
                    .retrieve()
                    .bodyToMono(String.class)
                    .map(body -> parseJson(body, "superfile2:part" + partSeq))
                    .doOnNext(node -> {
                        checkBaiduErrno(node, "superfile2:part" + partSeq);
                        String returnedMd5 = node.path("md5").asText("");
                        if (!returnedMd5.isBlank()
                            && !returnedMd5.equalsIgnoreCase(expectedMd5)) {
                            throw StorageException.retryable("BAIDU_SLICE_MD5_MISMATCH",
                                String.format("分片 %d MD5 校验不一致 (expected=%s, actual=%s)",
                                    partSeq, expectedMd5, returnedMd5), null);
                        }
                    })
                    .then();
            });
    }

    private byte[] readSliceBytes(Path localFile, int partSeq, long fileSize) throws IOException {
        long offset = (long) partSeq * chunkSizeBytes;
        int length = (int) Math.min(chunkSizeBytes, fileSize - offset);
        byte[] slice = new byte[length];
        try (FileChannel channel = FileChannel.open(localFile, StandardOpenOption.READ)) {
            ByteBuffer buf = ByteBuffer.wrap(slice);
            long pos = offset;
            while (buf.hasRemaining()) {
                int read = channel.read(buf, pos);
                if (read < 0) {
                    break;
                }
                pos += read;
            }
        }
        return slice;
    }

    private Mono<StorageUploadResult> createFile(String accessToken, String remotePath,
        long fileSize, String uploadId, List<String> blockMd5s) {
        URI uri = UriComponentsBuilder.fromUriString(panBaseUrl + "/rest/2.0/xpan/file")
            .queryParam("method", "create")
            .queryParam("access_token", accessToken)
            .build()
            .encode()
            .toUri();

        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("path", remotePath);
        form.add("size", String.valueOf(fileSize));
        form.add("isdir", "0");
        form.add("rtype", "3");
        form.add("uploadid", uploadId);
        form.add("block_list", toJsonArray(blockMd5s));

        return webClient.post()
            .uri(uri)
            .contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .body(BodyInserters.fromFormData(form))
            .retrieve()
            .bodyToMono(String.class)
            .map(body -> parseJson(body, "create"))
            .map(node -> {
                checkBaiduErrno(node, "create");
                String finalPath = node.path("path").asText(remotePath);
                long finalSize = node.path("size").asLong(fileSize);
                return new StorageUploadResult(finalPath, finalSize);
            });
    }

    private JsonNode parseJson(String body, String apiName) {
        try {
            return objectMapper.readTree(body);
        } catch (Exception e) {
            throw StorageException.retryable("BAIDU_INVALID_JSON",
                "解析百度网盘接口 " + apiName + " 响应 JSON 失败: "
                    + SecretMasker.sanitize(e.getMessage()), e);
        }
    }

    private void checkBaiduErrno(JsonNode node, String apiName) {
        if (node == null) {
            throw StorageException.retryable("BAIDU_EMPTY_RESPONSE",
                "百度网盘接口 " + apiName + " 返回空响应", null);
        }
        int code = 0;
        if (node.has("errno")) {
            code = node.path("errno").asInt(0);
        } else if (node.has("error_code")) {
            code = node.path("error_code").asInt(0);
        }
        if (code == 0) {
            return;
        }
        String rawMsg = node.path("errmsg").asText(
            node.path("error_msg").asText("百度网盘接口调用失败"));
        String sanitized = SecretMasker.sanitize(rawMsg);
        String errorCode = "BAIDU_" + code;
        String detail = String.format("百度网盘 %s 返回错误码 %d: %s", apiName, code, sanitized);

        if (TOKEN_EXPIRED_CODES.contains(code)) {
            throw StorageException.tokenExpired(errorCode, detail);
        }
        if (RETRYABLE_CODES.contains(code)) {
            throw StorageException.retryable(errorCode, detail, null);
        }
        throw StorageException.nonRetryable(errorCode, detail);
    }

    private String toJsonArray(List<String> items) {
        try {
            return objectMapper.writeValueAsString(items);
        } catch (Exception e) {
            throw StorageException.nonRetryable("JSON_SERIALIZE_ERROR",
                "序列化请求参数失败: " + e.getMessage());
        }
    }

    private static MessageDigest newMd5Digest() {
        try {
            return MessageDigest.getInstance("MD5");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 algorithm unavailable", e);
        }
    }
}
