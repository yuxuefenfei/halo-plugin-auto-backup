<script setup lang="ts">
import {
  IconArrowDown,
  IconMore,
  IconRefreshLine,
  IconUpload,
  Toast,
  VAlert,
  VButton,
  VCard,
  VDropdown,
  VDropdownItem,
  VEmpty,
  VLoading,
  VModal,
  VPagination,
  VSpace,
  VTag,
} from "@halo-dev/components";
import axios from "axios";
import { computed, onMounted, onUnmounted, ref } from "vue";
import {
  UPLOAD_EVENTS_URL,
  type UploadLogItem,
  type UploadProgress,
  type UploadStatus,
  type UploadStreamEvent,
  extractErrorMessage,
  listUploadLogs,
  retryUploadLog,
  triggerBackupAndUpload,
} from "@/api/autobackup";

const POLL_INTERVAL_MS = 3000;
const TRIGGER_POLL_WINDOW_MS = 30000;

const loading = ref(false);
const isFetching = ref(false);
const triggering = ref(false);
const retryingName = ref<string | null>(null);

const selectedChannel = ref("");
const selectedStatus = ref("");
const page = ref(1);
const size = ref(20);
const total = ref(0);
const logs = ref<UploadLogItem[]>([]);

const detailModalVisible = ref(false);
const activeLog = ref<UploadLogItem | null>(null);

const SSE_MAX_CONSECUTIVE_ERRORS = 2;

const triggerPollUntil = ref(0);
let pollTimer: number | null = null;
let eventSource: EventSource | null = null;
let sseConsecutiveErrors = 0;
let sseNeedsResync = false;
let fetchSeq = 0;
let pendingSilentRefresh = false;
let unmounted = false;
const sseConnected = ref(false);
const sseDegraded = ref(false);

const hasInProgressLogs = computed(() =>
  logs.value.some((item) => item.status === "PENDING" || item.status === "UPLOADING")
);

const hasPackingLogs = computed(() =>
  logs.value.some((item) => item.status === "PENDING")
);

const channelOptions = [
  { label: "全部", value: "" },
  { label: "百度网盘", value: "BAIDU_NETDISK" },
];

const statusOptions = [
  { label: "全部", value: "" },
  { label: "成功", value: "SUCCESS" },
  { label: "失败", value: "FAILED" },
  { label: "上传中", value: "UPLOADING" },
  { label: "等待中", value: "PENDING" },
];

const selectedChannelLabel = computed(
  () => channelOptions.find((o) => o.value === selectedChannel.value)?.label || "全部"
);

const selectedStatusLabel = computed(
  () => statusOptions.find((o) => o.value === selectedStatus.value)?.label || "全部"
);

function shouldKeepPolling(): boolean {
  if (unmounted || document.hidden) {
    return false;
  }
  // SSE 正常连接时无需轮询；仅在 SSE 降级或尚未连通且存在进行中任务时启用 3 秒静默轮询兜底
  if (sseConnected.value && !sseDegraded.value) {
    return false;
  }
  return hasInProgressLogs.value || Date.now() < triggerPollUntil.value;
}

function stopPolling() {
  if (pollTimer !== null) {
    window.clearInterval(pollTimer);
    pollTimer = null;
  }
}

function syncPolling() {
  if (shouldKeepPolling()) {
    if (pollTimer === null) {
      pollTimer = window.setInterval(() => {
        if (!shouldKeepPolling()) {
          stopPolling();
          return;
        }
        fetchLogs(true);
      }, POLL_INTERVAL_MS);
    }
  } else {
    stopPolling();
  }
}

function closeEventStream() {
  if (eventSource) {
    eventSource.close();
    eventSource = null;
  }
  sseConnected.value = false;
}

function handleUploadStreamEvent(raw: string) {
  let payload: UploadStreamEvent;
  try {
    payload = JSON.parse(raw) as UploadStreamEvent;
  } catch {
    return;
  }
  if (!payload?.type || !payload.logName) {
    return;
  }
  if (payload.type === "PROGRESS" && payload.progress) {
    const idx = logs.value.findIndex((item) => item.name === payload.logName);
    if (idx >= 0) {
      logs.value[idx] = {
        ...logs.value[idx],
        status: "UPLOADING",
        progress: payload.progress,
      };
      if (detailModalVisible.value && activeLog.value?.name === payload.logName) {
        activeLog.value = logs.value[idx];
      }
    } else if (
      page.value === 1 &&
      (!selectedStatus.value || selectedStatus.value === "UPLOADING")
    ) {
      fetchLogs(true);
    }
    return;
  }
  if (
    payload.type === "COMPLETED" &&
    detailModalVisible.value &&
    activeLog.value?.name === payload.logName
  ) {
    activeLog.value = {
      ...activeLog.value,
      status: payload.status,
      progress: null,
    };
  }
  // CREATED 或 COMPLETED 事件拉取最新一页数据以同步完整字段（文件名、耗时、远端路径、错误详情等）
  fetchLogs(true);
}

function connectEventStream() {
  if (document.hidden || typeof EventSource === "undefined") {
    sseDegraded.value = true;
    syncPolling();
    return;
  }
  if (eventSource) {
    return;
  }
  try {
    const es = new EventSource(UPLOAD_EVENTS_URL);
    eventSource = es;

    es.onopen = () => {
      if (unmounted || eventSource !== es) {
        return;
      }
      const shouldResync = sseNeedsResync || sseConsecutiveErrors > 0 || sseDegraded.value;
      sseNeedsResync = false;
      sseConsecutiveErrors = 0;
      sseConnected.value = true;
      sseDegraded.value = false;
      stopPolling();
      if (shouldResync) {
        void fetchLogs(true);
      }
    };

    es.addEventListener("upload-event", (event: MessageEvent) => {
      if (unmounted || eventSource !== es) {
        return;
      }
      sseNeedsResync = false;
      sseConsecutiveErrors = 0;
      sseConnected.value = true;
      sseDegraded.value = false;
      handleUploadStreamEvent(event.data);
    });

    es.onerror = () => {
      if (unmounted || eventSource !== es) {
        return;
      }
      sseNeedsResync = true;
      sseConnected.value = false;
      sseConsecutiveErrors += 1;
      if (
        es.readyState === EventSource.CLOSED ||
        sseConsecutiveErrors >= SSE_MAX_CONSECUTIVE_ERRORS
      ) {
        closeEventStream();
        sseDegraded.value = true;
        syncPolling();
      }
    };
  } catch {
    sseDegraded.value = true;
    syncPolling();
  }
}

function formatProgressText(progress?: UploadProgress | null): string {
  if (!progress) {
    return "";
  }
  if (progress.stage === "UPLOADING_SLICES" && progress.totalParts > 0) {
    return `${progress.message} · ${progress.percent}%`;
  }
  if (progress.stage === "MERGING") {
    return `${progress.message} ${progress.percent}%`;
  }
  return progress.message || `${progress.percent}%`;
}

function handleVisibilityChange() {
  if (document.hidden) {
    closeEventStream();
    stopPolling();
    return;
  }
  sseDegraded.value = false;
  sseConsecutiveErrors = 0;
  connectEventStream();
  fetchLogs(true);
}

async function fetchLogs(silent = false) {
  if (silent && isFetching.value) {
    pendingSilentRefresh = true;
    return;
  }
  pendingSilentRefresh = false;
  const currentSeq = ++fetchSeq;
  isFetching.value = true;
  if (!silent) {
    loading.value = true;
  }
  try {
    let res = await listUploadLogs({
      page: page.value,
      size: size.value,
      channel: selectedChannel.value || undefined,
      status: selectedStatus.value || undefined,
    });
    if (unmounted || currentSeq !== fetchSeq) {
      return;
    }
    if ((res.items || []).length === 0 && (res.total || 0) > 0 && page.value > 1) {
      page.value = Math.max(1, Math.ceil((res.total || 0) / size.value));
      res = await listUploadLogs({
        page: page.value,
        size: size.value,
        channel: selectedChannel.value || undefined,
        status: selectedStatus.value || undefined,
      });
      if (unmounted || currentSeq !== fetchSeq) {
        return;
      }
    }
    logs.value = res.items || [];
    total.value = res.total || 0;
    if (detailModalVisible.value && activeLog.value) {
      const updated = logs.value.find((item) => item.name === activeLog.value?.name);
      if (updated) {
        activeLog.value = updated;
      }
    }
  } catch (err) {
    if (!unmounted && currentSeq === fetchSeq && !silent) {
      Toast.error(extractErrorMessage(err, "加载上传日志失败"));
    }
  } finally {
    if (currentSeq === fetchSeq) {
      isFetching.value = false;
      if (!silent) {
        loading.value = false;
      }
      if (unmounted) {
        stopPolling();
      } else if (pendingSilentRefresh) {
        pendingSilentRefresh = false;
        void fetchLogs(true);
      } else {
        syncPolling();
      }
    }
  }
}

function selectChannel(value: string) {
  selectedChannel.value = value;
  page.value = 1;
  fetchLogs();
}

function selectStatus(value: string) {
  selectedStatus.value = value;
  page.value = 1;
  fetchLogs();
}

function handlePageChange(event: { page: number; size: number }) {
  page.value = event.page;
  size.value = event.size;
  fetchLogs();
}

async function handleTriggerNow() {
  triggering.value = true;
  try {
    const res = await triggerBackupAndUpload();
    Toast.success(res.message || `已触发备份 ${res.backupName}`);
    page.value = 1;
    if (selectedStatus.value && selectedStatus.value !== "PENDING") {
      selectedStatus.value = "";
    }
    triggerPollUntil.value = Date.now() + TRIGGER_POLL_WINDOW_MS;
    await fetchLogs(true);
    syncPolling();
  } catch (err) {
    Toast.error(extractErrorMessage(err, "触发备份并上传失败"));
    if (axios.isAxiosError(err) && err.response?.status === 409) {
      page.value = 1;
      selectedStatus.value = "";
      await fetchLogs(true);
    }
  } finally {
    triggering.value = false;
  }
}

async function handleRetry(item: UploadLogItem) {
  if (retryingName.value) {
    return;
  }
  if (!item.localFileExists) {
    Toast.warning(
      item.backupFilename
        ? "对应本地备份文件已被清理，无法重新上传"
        : "该记录尚未生成本地备份文件，无法重新上传"
    );
    return;
  }
  retryingName.value = item.name;
  try {
    const res = await retryUploadLog(item.name);
    if (detailModalVisible.value && activeLog.value?.name === item.name) {
      activeLog.value = res;
    }
    if (res.status === "UPLOADING" || res.status === "PENDING") {
      Toast.success("已提交重新上传任务，正在后台上传");
    } else if (res.status === "SUCCESS") {
      Toast.success(`重新上传成功：${res.backupFilename}`);
    } else {
      Toast.error(res.errorMessage || "重新上传失败");
    }
    page.value = 1;
    if (selectedStatus.value === "FAILED" || selectedStatus.value === "SUCCESS") {
      selectedStatus.value = "";
    }
    await fetchLogs(true);
  } catch (err) {
    Toast.error(extractErrorMessage(err, "重新上传请求失败"));
  } finally {
    if (retryingName.value === item.name) {
      retryingName.value = null;
    }
  }
}

function openDetail(item: UploadLogItem) {
  activeLog.value = item;
  detailModalVisible.value = true;
}

function displayFilename(item: UploadLogItem): string {
  return item.backupFilename || item.backupName || "-";
}

function formatBytes(bytes?: number | null): string {
  if (!bytes || bytes <= 0) {
    return "0 B";
  }
  const units = ["B", "KB", "MB", "GB", "TB"];
  let value = bytes;
  let idx = 0;
  while (value >= 1024 && idx < units.length - 1) {
    value /= 1024;
    idx += 1;
  }
  return `${value.toFixed(idx === 0 ? 0 : 2)} ${units[idx]}`;
}

function formatFileSize(item: UploadLogItem): string {
  if (item.status === "PENDING" && (!item.fileSize || item.fileSize <= 0)) {
    return "-";
  }
  if (!item.backupFilename && (!item.fileSize || item.fileSize <= 0)) {
    return "-";
  }
  return formatBytes(item.fileSize);
}

function formatDuration(ms?: number | null): string {
  if (ms === null || ms === undefined) {
    return "-";
  }
  if (ms < 1000) {
    return `${ms} ms`;
  }
  return `${(ms / 1000).toFixed(2)} s`;
}

function formatTime(iso?: string | null): string {
  if (!iso) {
    return "-";
  }
  const date = new Date(iso);
  if (Number.isNaN(date.getTime())) {
    return iso;
  }
  return date.toLocaleString();
}

function statusLabel(status: UploadStatus, backupFilename?: string | null): string {
  switch (status) {
    case "SUCCESS":
      return "成功";
    case "FAILED":
      return "失败";
    case "UPLOADING":
      return "上传中";
    case "PENDING":
      return backupFilename ? "等待中" : "等待打包";
    default:
      return status;
  }
}

function statusTheme(status: UploadStatus): "primary" | "danger" | "secondary" | "default" {
  switch (status) {
    case "SUCCESS":
      return "primary";
    case "FAILED":
      return "danger";
    case "UPLOADING":
      return "secondary";
    default:
      return "default";
  }
}

function localArchiveStatusText(item: UploadLogItem): string {
  if (item.status === "PENDING" && !item.backupFilename) {
    return "等待 Halo 打包生成";
  }
  if (!item.backupFilename) {
    return "未生成本地归档";
  }
  return item.localFileExists ? "本地文件仍存在（可重传）" : "本地文件已被清理";
}

onMounted(() => {
  document.addEventListener("visibilitychange", handleVisibilityChange);
  fetchLogs();
  connectEventStream();
});

onUnmounted(() => {
  unmounted = true;
  pendingSilentRefresh = false;
  closeEventStream();
  stopPolling();
  document.removeEventListener("visibilitychange", handleVisibilityChange);
});
</script>

<template>
  <div class="auto-backup-page">
    <VAlert title="自动备份与云存储说明" :closable="false">
      <template #description>
        <ul class="tip-list">
          <li>1. 插件按设定周期自动执行备份，启停或重启插件不会额外触发备份；定时策略可在「插件管理 → 自动备份插件」中配置，如需立即执行可点击下方「立即备份并上传」。</li>
          <li>2. 在插件管理「百度网盘」页签启用并完成授权后，本插件生成的备份将在打包完成后自动流式分片上传至云端。</li>
          <li>3. 远端旧备份仅在当次上传完全成功后按策略安全清理，本地清理也会自动跳过尚在上传中的归档。</li>
        </ul>
      </template>
    </VAlert>

    <VCard :body-class="['!p-0']">
      <template #header>
        <div class="card-toolbar">
          <div class="toolbar-left">
            <VButton
              type="secondary"
              :loading="triggering"
              :disabled="triggering || hasPackingLogs"
              @click="handleTriggerNow"
            >
              <template #icon>
                <IconUpload class="button-svg-icon" />
              </template>
              {{ hasPackingLogs ? "正在打包备份..." : "立即备份并上传" }}
            </VButton>
          </div>

          <VSpace spacing="lg" class="toolbar-right">
            <VDropdown>
              <button
                type="button"
                class="filter-trigger"
                :class="{ 'is-active': !!selectedChannel }"
              >
                <span>渠道：{{ selectedChannelLabel }}</span>
                <IconArrowDown class="caret-icon" />
              </button>
              <template #popper>
                <VDropdownItem
                  v-for="opt in channelOptions"
                  :key="opt.value"
                  :selected="selectedChannel === opt.value"
                  @click="selectChannel(opt.value)"
                >
                  {{ opt.label }}
                </VDropdownItem>
              </template>
            </VDropdown>

            <VDropdown>
              <button
                type="button"
                class="filter-trigger"
                :class="{ 'is-active': !!selectedStatus }"
              >
                <span>状态：{{ selectedStatusLabel }}</span>
                <IconArrowDown class="caret-icon" />
              </button>
              <template #popper>
                <VDropdownItem
                  v-for="opt in statusOptions"
                  :key="opt.value"
                  :selected="selectedStatus === opt.value"
                  @click="selectStatus(opt.value)"
                >
                  {{ opt.label }}
                </VDropdownItem>
              </template>
            </VDropdown>

            <button
              type="button"
              class="icon-action-btn"
              title="刷新列表"
              :disabled="loading"
              @click="fetchLogs()"
            >
              <IconRefreshLine class="refresh-icon" :class="{ 'is-spinning': loading }" />
            </button>
          </VSpace>
        </div>
      </template>

      <VLoading v-if="loading && logs.length === 0" />

      <VEmpty
        v-else-if="logs.length === 0"
        title="暂无云端上传日志"
        message="触发备份并启用云存储渠道后，上传进度与结果会实时记录在此。"
      />

      <div v-else class="table-wrap">
        <table class="logs-table">
          <thead>
            <tr>
              <th>备份文件名</th>
              <th>大小</th>
              <th>存储渠道</th>
              <th>远端路径</th>
              <th>状态</th>
              <th>重试</th>
              <th>耗时</th>
              <th>清理旧文件</th>
              <th>执行时间</th>
              <th class="col-actions">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="item in logs" :key="item.name">
              <td class="mono-cell" :title="displayFilename(item)">
                {{ displayFilename(item) }}
              </td>
              <td>{{ formatFileSize(item) }}</td>
              <td>{{ item.channelDisplayName || item.channel }}</td>
              <td class="path-cell" :title="item.remotePath || ''">
                {{ item.remotePath || "-" }}
              </td>
              <td>
                <div class="status-cell">
                  <VTag :theme="statusTheme(item.status)">
                    {{ statusLabel(item.status, item.backupFilename) }}
                  </VTag>
                  <div v-if="item.status === 'UPLOADING' && item.progress" class="slice-progress">
                    <div class="progress-track">
                      <div
                        class="progress-fill"
                        :style="{ width: `${Math.min(100, Math.max(0, item.progress.percent))}%` }"
                      />
                    </div>
                    <span class="progress-text">{{ formatProgressText(item.progress) }}</span>
                  </div>
                </div>
              </td>
              <td>{{ item.retryCount ?? 0 }}</td>
              <td>{{ formatDuration(item.durationMs) }}</td>
              <td>{{ item.cleanedRemoteCount ?? 0 }}</td>
              <td class="time-cell">{{ formatTime(item.startedAt) }}</td>
              <td class="col-actions">
                <div class="action-cell">
                  <span
                    v-if="item.status === 'FAILED' && !item.localFileExists"
                    class="missing-tip"
                  >
                    {{ item.backupFilename ? "本地文件已清理" : "未生成归档" }}
                  </span>
                  <VDropdown>
                    <button type="button" class="icon-action-btn" title="更多操作">
                      <IconMore />
                    </button>
                    <template #popper>
                      <VDropdownItem @click="openDetail(item)">查看详情</VDropdownItem>
                      <VDropdownItem
                        v-if="item.status === 'FAILED'"
                        :disabled="!item.localFileExists || Boolean(retryingName)"
                        @click="handleRetry(item)"
                      >
                        {{
                          !item.localFileExists
                            ? item.backupFilename
                              ? "重新上传（本地文件已清理）"
                              : "重新上传（未生成归档）"
                            : retryingName === item.name
                              ? "正在重新上传..."
                              : "重新上传"
                        }}
                      </VDropdownItem>
                    </template>
                  </VDropdown>
                </div>
              </td>
            </tr>
          </tbody>
        </table>
      </div>

      <template v-if="total > 0" #footer>
        <div class="pagination-bar">
          <span class="total-text">共 {{ total }} 项数据</span>
          <VPagination
            :page="page"
            :size="size"
            :total="total"
            :size-options="[10, 20, 50]"
            @change="handlePageChange"
          />
        </div>
      </template>
    </VCard>

    <VModal
      v-model:visible="detailModalVisible"
      title="上传任务详情"
      :width="640"
      @close="detailModalVisible = false"
    >
      <div v-if="activeLog" class="detail-grid">
        <div class="detail-row">
          <span class="detail-label">批次号</span>
          <code>{{ activeLog.batchId }}</code>
        </div>
        <div class="detail-row">
          <span class="detail-label">备份名称</span>
          <code>{{ activeLog.backupName }}</code>
        </div>
        <div class="detail-row">
          <span class="detail-label">备份文件</span>
          <code>{{ activeLog.backupFilename || "等待 Halo 打包生成..." }}</code>
        </div>
        <div class="detail-row">
          <span class="detail-label">存储渠道</span>
          <span>{{ activeLog.channelDisplayName || activeLog.channel }}</span>
        </div>
        <div class="detail-row">
          <span class="detail-label">远端路径</span>
          <code>{{ activeLog.remotePath || "-" }}</code>
        </div>
        <div class="detail-row">
          <span class="detail-label">上传状态</span>
          <div class="detail-status-wrap">
            <VTag :theme="statusTheme(activeLog.status)">
              {{ statusLabel(activeLog.status, activeLog.backupFilename) }}
            </VTag>
            <div
              v-if="activeLog.status === 'UPLOADING' && activeLog.progress"
              class="slice-progress detail-progress"
            >
              <div class="progress-track">
                <div
                  class="progress-fill"
                  :style="{ width: `${Math.min(100, Math.max(0, activeLog.progress.percent))}%` }"
                />
              </div>
              <span class="progress-text">{{ formatProgressText(activeLog.progress) }}</span>
            </div>
          </div>
        </div>
        <div class="detail-row">
          <span class="detail-label">文件大小 / 重试次数</span>
          <span>
            {{ formatFileSize(activeLog) }} / 重试 {{ activeLog.retryCount ?? 0 }} 次
          </span>
        </div>
        <div class="detail-row">
          <span class="detail-label">开始 / 结束时间</span>
          <span>
            {{ formatTime(activeLog.startedAt) }} ~ {{ formatTime(activeLog.finishedAt) }}
            （{{ formatDuration(activeLog.durationMs) }}）
          </span>
        </div>
        <div v-if="activeLog.status === 'FAILED'" class="detail-row">
          <span class="detail-label">本地归档状态</span>
          <span>{{ localArchiveStatusText(activeLog) }}</span>
        </div>
        <div v-if="activeLog.errorCode || activeLog.errorMessage" class="detail-error">
          <div class="detail-error-title">
            错误码：<code>{{ activeLog.errorCode || "UNKNOWN" }}</code>
          </div>
          <pre class="detail-error-body">{{ activeLog.errorMessage || "无详细错误信息" }}</pre>
        </div>
      </div>
      <template #footer>
        <VSpace>
          <VButton
            v-if="activeLog?.status === 'FAILED'"
            type="secondary"
            :disabled="!activeLog.localFileExists"
            :loading="retryingName === activeLog.name"
            @click="activeLog && handleRetry(activeLog)"
          >
            重新上传
          </VButton>
          <VButton type="default" @click="detailModalVisible = false">关闭</VButton>
        </VSpace>
      </template>
    </VModal>
  </div>
</template>

<style lang="scss" scoped>
.auto-backup-page {
  padding: 16px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.tip-list {
  margin: 0;
  padding-left: 2px;
  list-style: none;
  font-size: 13px;
  line-height: 1.55;
}

.card-toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  width: 100%;
  padding: 12px 16px;
  box-sizing: border-box;
}

.toolbar-left {
  display: flex;
  align-items: center;
  gap: 8px;
}

.toolbar-right {
  display: flex;
  align-items: center;
}

.button-svg-icon {
  width: 100%;
  height: 100%;
}

.filter-trigger {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 4px 6px;
  border: none;
  background: transparent;
  border-radius: 6px;
  font-size: 14px;
  color: #4b5563;
  cursor: pointer;
  transition: color 0.15s ease, background-color 0.15s ease;

  &:hover {
    color: #111827;
    background: #f3f4f6;
  }

  &.is-active {
    color: #111827;
    font-weight: 500;
  }
}

.caret-icon {
  width: 16px;
  height: 16px;
  color: #6b7280;
}

.icon-action-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 30px;
  height: 30px;
  border: none;
  border-radius: 9999px;
  background: transparent;
  color: #4b5563;
  cursor: pointer;
  transition: color 0.15s ease, background-color 0.15s ease;

  &:hover:not(:disabled) {
    color: #111827;
    background: #f3f4f6;
  }

  &:disabled {
    opacity: 0.5;
    cursor: not-allowed;
  }
}

.refresh-icon {
  width: 17px;
  height: 17px;

  &.is-spinning {
    animation: spin 1s linear infinite;
  }
}

@keyframes spin {
  from {
    transform: rotate(0deg);
  }
  to {
    transform: rotate(360deg);
  }
}

.table-wrap {
  width: 100%;
  overflow-x: auto;
}

.logs-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 13px;

  th,
  td {
    padding: 12px 14px;
    text-align: left;
    border-bottom: 1px solid #f3f4f6;
    white-space: nowrap;
  }

  th {
    font-weight: 500;
    color: #6b7280;
    background: #f9fafb;
  }

  tbody tr:hover {
    background: #f9fafb;
  }
}

.col-actions {
  text-align: right;
}

.mono-cell {
  max-width: 220px;
  overflow: hidden;
  text-overflow: ellipsis;
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
}

.path-cell {
  max-width: 240px;
  overflow: hidden;
  text-overflow: ellipsis;
  color: #4b5563;
}

.time-cell {
  color: #6b7280;
}

.action-cell {
  display: inline-flex;
  align-items: center;
  justify-content: flex-end;
  gap: 8px;
}

.missing-tip {
  font-size: 12px;
  color: #9ca3af;
}

.pagination-bar {
  width: 100%;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.total-text {
  font-size: 13px;
  color: #6b7280;
}

.detail-grid {
  display: flex;
  flex-direction: column;
  gap: 10px;
  font-size: 13px;
}

.detail-row {
  display: flex;
  justify-content: space-between;
  gap: 12px;
  border-bottom: 1px dashed #e5e7eb;
  padding-bottom: 6px;
}

.detail-label {
  color: #6b7280;
  flex-shrink: 0;
}

.detail-error {
  margin-top: 4px;
  padding: 10px 12px;
  background: #fef2f2;
  border: 1px solid #fecaca;
  border-radius: 6px;
}

.detail-error-title {
  font-weight: 600;
  color: #b91c1c;
  margin-bottom: 6px;
}

.detail-error-body {
  margin: 0;
  white-space: pre-wrap;
  word-break: break-word;
  font-size: 12px;
  color: #7f1d1d;
}

.status-cell {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 5px;
}

.detail-status-wrap {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 6px;
  min-width: 0;
  flex: 1;
}

.slice-progress {
  display: flex;
  flex-direction: column;
  gap: 3px;
  width: 132px;
}

.detail-progress {
  width: 240px;
}

.progress-track {
  width: 100%;
  height: 4px;
  background: #e5e7eb;
  border-radius: 9999px;
  overflow: hidden;
}

.progress-fill {
  height: 100%;
  background: #111827;
  border-radius: 9999px;
  transition: width 0.25s ease;
}

.progress-text {
  font-size: 11px;
  color: #6b7280;
  line-height: 1.3;
  white-space: nowrap;
}
</style>
