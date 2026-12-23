package cn.wangwenzhu.autobackup.storage.baidu;

import cn.wangwenzhu.autobackup.AutoBackupConfiguration;
import cn.wangwenzhu.autobackup.storage.RemoteBackupFile;
import cn.wangwenzhu.autobackup.storage.SecretMasker;
import cn.wangwenzhu.autobackup.storage.StorageException;
import cn.wangwenzhu.autobackup.storage.StorageUploadResult;
import cn.wangwenzhu.autobackup.storage.UploadProgress;
import java.util.function.Consumer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.util.UriComponentsBuilder;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 纯 Java 响应式百度网盘开放平台 REST 客户端（xpan / pcs）。
 * 按 4MB 切片流式执行 precreate -> locateupload -> superfile2 -> create，
 * 支持动态上传节点选路、单片独立重试与节点轮换，避免大备份整包读入堆内存或单片波动导致整文件重传。
 */
@Slf4j
@Component
public class BaiduNetdiskClient {

    public static final String DEFAULT_PAN_BASE_URL = "https://pan.baidu.com";
    public static final String DEFAULT_PCS_BASE_URL = "https://d.pcs.baidu.com";
    public static final int CHUNK_SIZE_BYTES = 4 * 1024 * 1024; // 4 MiB
    public static final int DEFAULT_MAX_SLICE_RETRIES = 3;
    public static final Duration DEFAULT_SLICE_RETRY_BACKOFF = Duration.ofSeconds(1);

    private static final String LOCATE_UPLOAD_APP_ID = "250528";
    private static final int MAX_ERROR_BODY_CHARS = 300;
    private static final Set<Integer> TOKEN_EXPIRED_CODES = Set.of(-6, 110, 111, 31023, 42000);
    private static final Set<Integer> RETRYABLE_CODES =
        Set.of(-1, 31034, 31061, 31360, 500, 502, 503, 504);

    private final WebClient webClient;
    private final ObjectMapper objectMapper;
    private final String panBaseUrl;
    private final String pcsBaseUrl;
    private final int chunkSizeBytes;
    private final int maxSliceRetries;
    private final Duration sliceRetryBackoff;

    @Autowired
    public BaiduNetdiskClient(
        @Qualifier(AutoBackupConfiguration.BAIDU_WEB_CLIENT_BEAN) WebClient webClient,
        @Qualifier(AutoBackupConfiguration.OBJECT_MAPPER_BEAN) ObjectMapper objectMapper) {
        this(webClient, objectMapper, DEFAULT_PAN_BASE_URL, DEFAULT_PCS_BASE_URL,
            CHUNK_SIZE_BYTES, DEFAULT_MAX_SLICE_RETRIES, DEFAULT_SLICE_RETRY_BACKOFF);
    }

    public BaiduNetdiskClient(WebClient webClient, ObjectMapper objectMapper, String panBaseUrl,
        String pcsBaseUrl, int chunkSizeBytes, int maxSliceRetries, Duration sliceRetryBackoff) {
        this.webClient = webClient;
        this.objectMapper = objectMapper;
        this.panBaseUrl = panBaseUrl.replaceAll("/+$", "");
        this.pcsBaseUrl = pcsBaseUrl.replaceAll("/+$", "");
        this.chunkSizeBytes = chunkSizeBytes > 0 ? chunkSizeBytes : CHUNK_SIZE_BYTES;
        this.maxSliceRetries = Math.max(0, maxSliceRetries);
        this.sliceRetryBackoff = sliceRetryBackoff != null && !sliceRetryBackoff.isNegative()
            ? sliceRetryBackoff : DEFAULT_SLICE_RETRY_BACKOFF;
    }

    public record UserInfo(String baiduName, String netdiskName, int vipType) {
    }

    private record PrecreateResult(String uploadId, int returnType, String rapidPath) {
    }

    /**
     * 查询百度网盘账号信息，用于在连通性测试中验证 access_token 是否真实有效。
     */
    public Mono<UserInfo> getUserInfo(String accessToken) {
        URI uri = UriComponentsBuilder.fromUriString(panBaseUrl + "/rest/2.0/xpan/nas")
            .queryParam("method", "uinfo")
            .queryParam("access_token", "{access_token}")
            .encode()
            .buildAndExpand(Map.of("access_token", accessToken))
            .toUri();

        return exchangeJson(webClient.get().uri(uri), "uinfo")
            .map(node -> new UserInfo(
                node.path("baidu_name").asText(""),
                node.path("netdisk_name").asText(""),
                node.path("vip_type").asInt(0)
            ));
    }

    /**
     * 执行百度网盘流式分片上传：
     * 1) 在 boundedElastic 线程流式计算各 4MB 分片 MD5；
     * 2) 调用 precreate（若命中秒传 return_type=2 则直接返回）；
     * 3) 调用 locateupload 获取就近上传节点列表（失败时自动回退到默认 PCS 域名）；
     * 4) 顺序调用 superfile2 上传分片，单片异常时独立退避重试并轮换节点；
     * 5) 调用 create 合并为最终文件。
     */
    public Mono<StorageUploadResult> uploadFileChunked(String accessToken, Path localFile,
        String remotePath, Consumer<UploadProgress> progressListener) {
        Consumer<UploadProgress> listener = progressListener != null ? progressListener : ignored -> { };
        return Mono.fromCallable(() -> {
                long rawSize = Files.isRegularFile(localFile) ? Files.size(localFile) : 0L;
                notifyProgress(listener, UploadProgress.hashing(rawSize));
                return computeFileMetadataAndBlockMd5s(localFile);
            })
            .subscribeOn(Schedulers.boundedElastic())
            .flatMap(plan -> {
                int totalParts = plan.blockMd5s().size();
                notifyProgress(listener, UploadProgress.precreate(totalParts, plan.fileSize()));
                return precreate(accessToken, remotePath, plan.fileSize(), plan.blockMd5s())
                    .flatMap(pre -> {
                        if (pre.returnType() == 2) {
                            String finalPath = pre.rapidPath() != null && !pre.rapidPath().isBlank()
                                ? pre.rapidPath() : remotePath;
                            log.info("Baidu Netdisk rapid upload matched for {}", finalPath);
                            return Mono.just(new StorageUploadResult(finalPath, plan.fileSize()));
                        }
                        return locateUploadServers(accessToken, remotePath, pre.uploadId())
                            .flatMap(uploadHosts -> uploadAllSlices(
                                accessToken, localFile, remotePath, pre.uploadId(),
                                plan.fileSize(), plan.blockMd5s(), uploadHosts, listener))
                            .then(Mono.defer(() -> {
                                notifyProgress(listener,
                                    UploadProgress.merging(totalParts, plan.fileSize()));
                                return createFile(accessToken, remotePath, plan.fileSize(),
                                    pre.uploadId(), plan.blockMd5s());
                            }));
                    });
            });
    }

    private static void notifyProgress(Consumer<UploadProgress> listener, UploadProgress progress) {
        try {
            listener.accept(progress);
        } catch (Exception ignored) {
            // 进度回调异常不影响主上传链路
        }
    }

    /**
     * 列举目标目录下的文件。首次上传前远端目录尚不存在时百度会返回 errno=-9，这里视为空列表而非异常。
     */
    public Mono<List<RemoteBackupFile>> listFiles(String accessToken, String remoteDir) {
        URI uri = UriComponentsBuilder.fromUriString(panBaseUrl + "/rest/2.0/xpan/file")
            .queryParam("method", "list")
            .queryParam("access_token", "{access_token}")
            .queryParam("dir", "{dir}")
            .queryParam("order", "time")
            .queryParam("desc", 1)
            .queryParam("limit", 1000)
            .encode()
            .buildAndExpand(Map.of(
                "access_token", accessToken,
                "dir", remoteDir
            ))
            .toUri();

        return exchangeJson(webClient.get().uri(uri), "list", true)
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
     * 调用百度网盘 filemanager 同步删除接口移除指定的远端旧备份文件。
     */
    public Mono<Void> deleteFile(String accessToken, String remotePath) {
        URI uri = UriComponentsBuilder.fromUriString(panBaseUrl + "/rest/2.0/xpan/file")
            .queryParam("method", "filemanager")
            .queryParam("access_token", "{access_token}")
            .queryParam("opera", "delete")
            .encode()
            .buildAndExpand(Map.of("access_token", accessToken))
            .toUri();

        String filelistJson = toJsonArray(List.of(remotePath));
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("async", "0");
        form.add("filelist", filelistJson);

        return exchangeJson(
            webClient.post()
                .uri(uri)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(BodyInserters.fromFormData(form)),
            "filemanager:delete"
        )
            .doOnNext(node -> {
                JsonNode info = node.path("info");
                if (info.isArray()) {
                    for (JsonNode item : info) {
                        if (item.path("errno").asInt(0) != 0) {
                            checkBaiduErrno(item, "filemanager:delete");
                        }
                    }
                }
            })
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
            .queryParam("access_token", "{access_token}")
            .encode()
            .buildAndExpand(Map.of("access_token", accessToken))
            .toUri();

        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("path", remotePath);
        form.add("size", String.valueOf(fileSize));
        form.add("isdir", "0");
        form.add("autoinit", "1");
        form.add("rtype", "3");
        form.add("block_list", toJsonArray(blockMd5s));

        return exchangeJson(
            webClient.post()
                .uri(uri)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(BodyInserters.fromFormData(form)),
            "precreate"
        )
            .map(node -> {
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

    /**
     * 调用百度 PCS locateupload 获取官方分配的就近上传节点列表（优先 HTTPS 节点），
     * 避免直连默认入口域名 d.pcs.baidu.com 在慢上行或跨区链路下频繁出现 500 网关超时。
     */
    private Mono<List<String>> locateUploadServers(String accessToken, String remotePath,
        String uploadId) {
        URI uri = UriComponentsBuilder.fromUriString(pcsBaseUrl + "/rest/2.0/pcs/file")
            .queryParam("method", "locateupload")
            .queryParam("appid", LOCATE_UPLOAD_APP_ID)
            .queryParam("access_token", "{access_token}")
            .queryParam("path", "{path}")
            .queryParam("uploadid", "{uploadid}")
            .queryParam("upload_version", "2.0")
            .encode()
            .buildAndExpand(Map.of(
                "access_token", accessToken,
                "path", remotePath,
                "uploadid", uploadId
            ))
            .toUri();

        return exchangeJson(webClient.get().uri(uri), "locateupload", true)
            .map(this::extractUploadHosts)
            .doOnNext(hosts -> log.info("Baidu locateupload resolved {} candidate host(s): {}",
                hosts.size(), hosts))
            .onErrorResume(err -> {
                log.warn("Baidu locateupload failed, falling back to {}: {}",
                    pcsBaseUrl, SecretMasker.sanitize(err.getMessage()));
                return Mono.just(List.of(pcsBaseUrl));
            });
    }

    List<String> extractUploadHosts(JsonNode node) {
        LinkedHashSet<String> hosts = new LinkedHashSet<>();
        if (node != null) {
            addHttpsServers(node.path("servers"), hosts);
            addHttpsServers(node.path("bak_servers"), hosts);
            String host = node.path("host").asText("").trim();
            if (!host.isBlank()) {
                String normalized = host.startsWith("http://") || host.startsWith("https://")
                    ? host : "https://" + host;
                hosts.add(normalized.replaceAll("/+$", ""));
            }
        }
        hosts.add(pcsBaseUrl);
        return List.copyOf(hosts);
    }

    private static void addHttpsServers(JsonNode arrayNode, LinkedHashSet<String> target) {
        if (!arrayNode.isArray()) {
            return;
        }
        for (JsonNode item : arrayNode) {
            String server = item.path("server").asText("").trim();
            if (server.startsWith("https://")) {
                target.add(server.replaceAll("/+$", ""));
            }
        }
    }

    private Mono<Void> uploadAllSlices(String accessToken, Path localFile, String remotePath,
        String uploadId, long fileSize, List<String> blockMd5s, List<String> uploadHosts,
        Consumer<UploadProgress> progressListener) {
        String filename = localFile.getFileName().toString();
        int totalParts = blockMd5s.size();
        List<String> effectiveHosts = uploadHosts == null || uploadHosts.isEmpty()
            ? List.of(pcsBaseUrl) : uploadHosts;
        AtomicInteger preferredHostIdx = new AtomicInteger(0);
        notifyProgress(progressListener, UploadProgress.uploadingSlice(
            0, totalParts, 0L, fileSize, String.format("已传 0/%d 片", totalParts)));
        return Flux.range(0, totalParts)
            .concatMap(partSeq -> Mono.fromCallable(() -> readSliceBytes(localFile, partSeq, fileSize))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(sliceBytes -> uploadSingleSliceWithRetry(
                    accessToken, filename, remotePath, uploadId, partSeq, totalParts,
                    fileSize, sliceBytes, blockMd5s.get(partSeq), effectiveHosts,
                    preferredHostIdx, 0, progressListener)
                    .doOnSuccess(ignored -> {
                        int completed = partSeq + 1;
                        long uploaded = Math.min(fileSize, (long) completed * chunkSizeBytes);
                        notifyProgress(progressListener, UploadProgress.uploadingSlice(
                            completed, totalParts, uploaded, fileSize,
                            String.format("已传 %d/%d 片", completed, totalParts)));
                    })))
            .then();
    }

    private Mono<Void> uploadSingleSliceWithRetry(String accessToken, String filename,
        String remotePath, String uploadId, int partSeq, int totalParts, long fileSize,
        byte[] sliceBytes, String expectedMd5, List<String> uploadHosts,
        AtomicInteger preferredHostIdx, int attempt,
        Consumer<UploadProgress> progressListener) {
        int hostIndex = Math.floorMod(preferredHostIdx.get() + attempt, uploadHosts.size());
        String targetHost = uploadHosts.get(hostIndex);
        return uploadSingleSlice(accessToken, targetHost, filename, remotePath, uploadId,
            partSeq, sliceBytes, expectedMd5)
            .doOnSuccess(ignored -> preferredHostIdx.set(hostIndex))
            .onErrorResume(err -> {
                if (attempt < maxSliceRetries && isSliceRetryable(err)) {
                    int nextAttempt = attempt + 1;
                    long delayMs = sliceRetryBackoff.toMillis() * (1L << attempt);
                    String nextHost = uploadHosts.get(
                        Math.floorMod(preferredHostIdx.get() + nextAttempt, uploadHosts.size()));
                    log.warn("Baidu superfile2 slice retry partSeq={} attempt={}/{} "
                            + "failedHost={} nextHost={} delayMs={} reason={}",
                        partSeq, nextAttempt, maxSliceRetries, targetHost, nextHost,
                        delayMs, SecretMasker.sanitize(err.getMessage()));
                    long uploadedSoFar = Math.min(fileSize, (long) partSeq * chunkSizeBytes);
                    notifyProgress(progressListener, UploadProgress.uploadingSlice(
                        partSeq, totalParts, uploadedSoFar, fileSize,
                        String.format("分片 %d 重试中 (%d/%d)",
                            partSeq + 1, nextAttempt, maxSliceRetries)));
                    Mono<Void> delayed = delayMs > 0
                        ? Mono.delay(Duration.ofMillis(delayMs)).then()
                        : Mono.empty();
                    return delayed.then(Mono.defer(() -> uploadSingleSliceWithRetry(
                        accessToken, filename, remotePath, uploadId, partSeq, totalParts,
                        fileSize, sliceBytes, expectedMd5, uploadHosts, preferredHostIdx,
                        nextAttempt, progressListener)));
                }
                return Mono.error(err);
            });
    }

    private static boolean isSliceRetryable(Throwable err) {
        if (err instanceof StorageException se) {
            return se.isRetryable();
        }
        return err instanceof WebClientRequestException
            || err instanceof IOException
            || err instanceof TimeoutException;
    }

    private Mono<Void> uploadSingleSlice(String accessToken, String uploadBaseUrl,
        String filename, String remotePath, String uploadId, int partSeq,
        byte[] sliceBytes, String expectedMd5) {
        // 使用模板变量编码，确保 path 中的 '/' 以及 uploadid 中可能出现的 '+'/'=' 被正确百分号编码
        URI uri = UriComponentsBuilder.fromUriString(uploadBaseUrl + "/rest/2.0/pcs/superfile2")
            .queryParam("method", "upload")
            .queryParam("access_token", "{access_token}")
            .queryParam("type", "tmpfile")
            .queryParam("path", "{path}")
            .queryParam("uploadid", "{uploadid}")
            .queryParam("partseq", partSeq)
            .encode()
            .buildAndExpand(Map.of(
                "access_token", accessToken,
                "path", remotePath,
                "uploadid", uploadId
            ))
            .toUri();

        // 百度 PCS superfile2 网关严格禁止 Transfer-Encoding: chunked（会返回 HTTP 403 / 31211），
        // 而 WebClient 的 BodyInserters.fromMultipartData 会走流式分块传输且不计算 Content-Length。
        // 单片固定 <= 4MiB，直接拼装定长 multipart byte[] 并显式携带 Content-Length 即可彻底规避。
        String boundary = "----HaloAutoBackup" + UUID.randomUUID().toString().replace("-", "");
        byte[] multipartPayload = buildMultipartFilePayload(
            boundary, filename + ".part" + partSeq, sliceBytes);
        MediaType multipartType = MediaType.parseMediaType(
            "multipart/form-data; boundary=" + boundary);

        String apiName = "superfile2:part" + partSeq;
        return exchangeJson(
            webClient.post()
                .uri(uri)
                .contentType(multipartType)
                .contentLength(multipartPayload.length)
                .bodyValue(multipartPayload),
            apiName
        )
            .doOnNext(node -> {
                String returnedMd5 = node.path("md5").asText("");
                if (!returnedMd5.isBlank()
                    && !returnedMd5.equalsIgnoreCase(expectedMd5)) {
                    throw StorageException.retryable("BAIDU_SLICE_MD5_MISMATCH",
                        String.format("分片 %d MD5 校验不一致 (expected=%s, actual=%s)",
                            partSeq, expectedMd5, returnedMd5), null);
                }
            })
            .then();
    }

    private static byte[] buildMultipartFilePayload(String boundary, String partFilename,
        byte[] fileBytes) {
        String safeFilename = partFilename.replaceAll("[\\r\\n\"]", "_");
        String header = "--" + boundary + "\r\n"
            + "Content-Disposition: form-data; name=\"file\"; filename=\"" + safeFilename + "\"\r\n"
            + "Content-Type: application/octet-stream\r\n\r\n";
        String footer = "\r\n--" + boundary + "--\r\n";

        byte[] headerBytes = header.getBytes(StandardCharsets.UTF_8);
        byte[] footerBytes = footer.getBytes(StandardCharsets.UTF_8);
        byte[] payload = new byte[headerBytes.length + fileBytes.length + footerBytes.length];
        System.arraycopy(headerBytes, 0, payload, 0, headerBytes.length);
        System.arraycopy(fileBytes, 0, payload, headerBytes.length, fileBytes.length);
        System.arraycopy(footerBytes, 0, payload, headerBytes.length + fileBytes.length,
            footerBytes.length);
        return payload;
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
                    throw new IOException("备份文件在分片读取期间发生截断或长度变化: "
                        + localFile.getFileName());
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
            .queryParam("access_token", "{access_token}")
            .encode()
            .buildAndExpand(Map.of("access_token", accessToken))
            .toUri();

        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("path", remotePath);
        form.add("size", String.valueOf(fileSize));
        form.add("isdir", "0");
        form.add("rtype", "3");
        form.add("uploadid", uploadId);
        form.add("block_list", toJsonArray(blockMd5s));

        return exchangeJson(
            webClient.post()
                .uri(uri)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(BodyInserters.fromFormData(form)),
            "create"
        )
            .map(node -> {
                String finalPath = node.path("path").asText(remotePath);
                long finalSize = node.path("size").asLong(fileSize);
                return new StorageUploadResult(finalPath, finalSize);
            });
    }

    private Mono<JsonNode> exchangeJson(WebClient.RequestHeadersSpec<?> request, String apiName) {
        return exchangeJson(request, apiName, false);
    }

    /**
     * 统一读取百度接口响应体，避免非 2xx HTTP 状态码直接被 WebClient 吞掉 JSON 中的 error_code/error_msg，
     * 从而保留完整排障信息并正确识别 401/403 响应体里的 Token 过期错误码。
     */
    private Mono<JsonNode> exchangeJson(WebClient.RequestHeadersSpec<?> request, String apiName,
        boolean allowNonZeroJsonOn2xx) {
        return request.exchangeToMono(response -> {
            int statusCode = response.statusCode().value();
            return response.bodyToMono(String.class)
                .defaultIfEmpty("")
                .map(body -> {
                    if (statusCode >= 400) {
                        JsonNode errorNode = tryParseJson(body);
                        if (errorNode != null && hasNonZeroBaiduCode(errorNode)) {
                            checkBaiduErrno(errorNode, apiName);
                        }
                        String sanitizedBody = truncateAndSanitize(body);
                        String message = sanitizedBody.isBlank()
                            ? String.format("百度网盘 %s 返回 HTTP %d", apiName, statusCode)
                            : String.format("百度网盘 %s 返回 HTTP %d: %s",
                                apiName, statusCode, sanitizedBody);
                        String code = "HTTP_" + statusCode;
                        if (statusCode == 429 || statusCode >= 500) {
                            throw StorageException.retryable(code, message, null);
                        }
                        throw StorageException.nonRetryable(code, message);
                    }
                    JsonNode node = parseJson(body, apiName);
                    if (!allowNonZeroJsonOn2xx) {
                        checkBaiduErrno(node, apiName);
                    }
                    return node;
                });
        });
    }

    private JsonNode tryParseJson(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readTree(body);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static boolean hasNonZeroBaiduCode(JsonNode node) {
        return (node.has("errno") && node.path("errno").asInt(0) != 0)
            || (node.has("error_code") && node.path("error_code").asInt(0) != 0);
    }

    private static String truncateAndSanitize(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String sanitized = SecretMasker.sanitize(raw.trim());
        if (sanitized.length() <= MAX_ERROR_BODY_CHARS) {
            return sanitized;
        }
        return sanitized.substring(0, MAX_ERROR_BODY_CHARS) + "...";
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
