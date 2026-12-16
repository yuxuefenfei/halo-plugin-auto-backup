<script setup lang="ts">
import {
  Toast,
  VAlert,
  VButton,
  VEmpty,
  VLoading,
  VModal,
  VPagination,
  VSpace,
  VTag,
} from "@halo-dev/components";
import { onMounted, ref } from "vue";
import {
  type UploadLogItem,
  type UploadStatus,
  extractErrorMessage,
  listUploadLogs,
  retryUploadLog,
  triggerBackupAndUpload,
} from "@/api/autobackup";

const loading = ref(false);
const triggering = ref(false);
const retryingName = ref<string | null>(null);

const selectedChannel = ref("");
const selectedStatus = ref("");
const page = ref(1);
const size = ref(10);
const total = ref(0);
const logs = ref<UploadLogItem[]>([]);

const detailModalVisible = ref(false);
const activeLog = ref<UploadLogItem | null>(null);

async function fetchLogs() {
  loading.value = true;
  try {
    const res = await listUploadLogs({
      page: page.value,
      size: size.value,
      channel: selectedChannel.value || undefined,
      status: selectedStatus.value || undefined,
    });
    logs.value = res.items || [];
    total.value = res.total || 0;
  } catch (err) {
    Toast.error(extractErrorMessage(err, "加载上传日志失败"));
  } finally {
    loading.value = false;
  }
}

function handleFilterChange() {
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
    setTimeout(() => {
      fetchLogs();
    }, 1500);
  } catch (err) {
    Toast.error(extractErrorMessage(err, "触发备份并上传失败"));
  } finally {
    triggering.value = false;
  }
}

async function handleRetry(item: UploadLogItem) {
  if (!item.localFileExists) {
    Toast.warning("对应本地备份文件已被清理，无法重新上传");
    return;
  }
  retryingName.value = item.name;
  try {
    const res = await retryUploadLog(item.name);
    if (res.status === "SUCCESS") {
      Toast.success(`重新上传成功：${res.backupFilename}`);
    } else {
      Toast.error(res.errorMessage || "重新上传失败");
    }
    await fetchLogs();
  } catch (err) {
    Toast.error(extractErrorMessage(err, "重新上传请求失败"));
  } finally {
    retryingName.value = null;
  }
}

function openDetail(item: UploadLogItem) {
  activeLog.value = item;
  detailModalVisible.value = true;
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

function statusLabel(status: UploadStatus): string {
  switch (status) {
    case "SUCCESS":
      return "成功";
    case "FAILED":
      return "失败";
    case "UPLOADING":
      return "上传中";
    case "PENDING":
      return "等待中";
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

onMounted(() => {
  fetchLogs();
});
</script>

<template>
  <div class="auto-backup-page">
    <VAlert title="自动备份与云存储说明" :closable="false">
      <template #description>
        <ul class="tip-list">
          <li>1. 插件重启或 Halo 进程重启时会触发自动备份，定时策略可在「插件管理 → 自动备份插件」中配置。</li>
          <li>2. 在插件管理「百度网盘」页签启用并完成授权后，本插件生成的备份将在打包完成后自动流式分片上传至云端。</li>
          <li>3. 远端旧备份仅在当次上传完全成功后按策略安全清理，本地清理也会自动跳过尚在上传中的归档。</li>
        </ul>
      </template>
    </VAlert>

    <section class="logs-card">
      <div class="toolbar">
        <div class="filters">
          <select v-model="selectedChannel" class="filter-select" @change="handleFilterChange">
            <option value="">全部存储渠道</option>
            <option value="BAIDU_NETDISK">百度网盘</option>
          </select>

          <select v-model="selectedStatus" class="filter-select" @change="handleFilterChange">
            <option value="">全部状态</option>
            <option value="SUCCESS">成功</option>
            <option value="FAILED">失败</option>
            <option value="UPLOADING">上传中</option>
            <option value="PENDING">等待中</option>
          </select>
        </div>

        <VSpace>
          <VButton type="default" size="sm" :loading="loading" @click="fetchLogs">
            刷新
          </VButton>
          <VButton type="secondary" size="sm" :loading="triggering" @click="handleTriggerNow">
            立即执行一次备份并上传
          </VButton>
        </VSpace>
      </div>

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
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="item in logs" :key="item.name">
              <td class="mono-cell" :title="item.backupFilename">
                {{ item.backupFilename }}
              </td>
              <td>{{ formatBytes(item.fileSize) }}</td>
              <td>{{ item.channelDisplayName || item.channel }}</td>
              <td class="path-cell" :title="item.remotePath || ''">
                {{ item.remotePath || "-" }}
              </td>
              <td>
                <VTag :theme="statusTheme(item.status)">
                  {{ statusLabel(item.status) }}
                </VTag>
              </td>
              <td>{{ item.retryCount ?? 0 }}</td>
              <td>{{ formatDuration(item.durationMs) }}</td>
              <td>{{ item.cleanedRemoteCount ?? 0 }}</td>
              <td class="time-cell">{{ formatTime(item.startedAt) }}</td>
              <td>
                <div class="action-cell">
                  <VButton type="default" size="xs" @click="openDetail(item)">
                    详情
                  </VButton>
                  <VButton
                    v-if="item.status === 'FAILED'"
                    type="secondary"
                    size="xs"
                    :disabled="!item.localFileExists"
                    :loading="retryingName === item.name"
                    :title="
                      item.localFileExists
                        ? '重新上传该备份文件'
                        : '对应本地备份文件已被清理，无法重传'
                    "
                    @click="handleRetry(item)"
                  >
                    重新上传
                  </VButton>
                  <span
                    v-if="item.status === 'FAILED' && !item.localFileExists"
                    class="missing-tip"
                  >
                    本地文件已清理
                  </span>
                </div>
              </td>
            </tr>
          </tbody>
        </table>
      </div>

      <div v-if="total > 0" class="pagination-bar">
        <VPagination
          :page="page"
          :size="size"
          :total="total"
          :size-options="[10, 20, 50]"
          @change="handlePageChange"
        />
      </div>
    </section>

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
          <code>{{ activeLog.backupFilename }}</code>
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
          <VTag :theme="statusTheme(activeLog.status)">
            {{ statusLabel(activeLog.status) }}
          </VTag>
        </div>
        <div class="detail-row">
          <span class="detail-label">文件大小 / 重试次数</span>
          <span>
            {{ formatBytes(activeLog.fileSize) }} / 重试 {{ activeLog.retryCount ?? 0 }} 次
          </span>
        </div>
        <div class="detail-row">
          <span class="detail-label">开始 / 结束时间</span>
          <span>
            {{ formatTime(activeLog.startedAt) }} ~ {{ formatTime(activeLog.finishedAt) }}
            （{{ formatDuration(activeLog.durationMs) }}）
          </span>
        </div>
        <div class="detail-row">
          <span class="detail-label">本地归档状态</span>
          <span>{{ activeLog.localFileExists ? "本地文件仍存在（可重传）" : "本地文件已被清理" }}</span>
        </div>
        <div v-if="activeLog.errorCode || activeLog.errorMessage" class="detail-error">
          <div class="detail-error-title">
            错误码：<code>{{ activeLog.errorCode || "UNKNOWN" }}</code>
          </div>
          <pre class="detail-error-body">{{ activeLog.errorMessage || "无详细错误信息" }}</pre>
        </div>
      </div>
      <template #footer>
        <VButton type="default" @click="detailModalVisible = false">关闭</VButton>
      </template>
    </VModal>
  </div>
</template>

<style lang="scss" scoped>
.auto-backup-page {
  padding: 16px;
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.tip-list {
  margin: 0;
  padding-left: 4px;
  list-style: none;
  line-height: 1.7;
}

.logs-card {
  background: #ffffff;
  border: 1px solid #e5e7eb;
  border-radius: 8px;
  padding: 16px;
}

.toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 14px;
}

.filters {
  display: flex;
  gap: 10px;
  flex-wrap: wrap;
}

.filter-select {
  padding: 6px 10px;
  border: 1px solid #d1d5db;
  border-radius: 6px;
  font-size: 13px;
  background: #ffffff;
  color: #111827;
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
    padding: 10px 8px;
    text-align: left;
    border-bottom: 1px solid #f3f4f6;
    white-space: nowrap;
  }

  th {
    font-weight: 600;
    color: #4b5563;
    background: #f9fafb;
  }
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
  display: flex;
  align-items: center;
  gap: 6px;
}

.missing-tip {
  font-size: 12px;
  color: #9ca3af;
}

.pagination-bar {
  margin-top: 14px;
  display: flex;
  justify-content: flex-end;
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
</style>
